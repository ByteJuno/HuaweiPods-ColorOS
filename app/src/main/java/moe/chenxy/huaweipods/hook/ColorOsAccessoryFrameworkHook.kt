package moe.chenxy.huaweipods.hook

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RelativeLayout
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.config.PodImageProvider
import moe.chenxy.huaweipods.smartaudio.PodAnimationMediaSource
import moe.chenxy.huaweipods.smartaudio.PodAnimationPlaylist
import moe.chenxy.huaweipods.smartaudio.SmartAudioImageCache
import moe.chenxy.huaweipods.ui.components.PodAnimationView
import moe.chenxy.huaweipods.utils.ModuleResourceResolver
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import java.util.WeakHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal fun shouldSuppressColorOsPopupClose(
    isHuaweiPodsCard: Boolean,
    isUserClickInProgress: Boolean,
    automaticCloseAlreadySuppressed: Boolean,
): Boolean = isHuaweiPodsCard &&
    !isUserClickInProgress &&
    !automaticCloseAlreadySuppressed

/** Keeps HuaweiPods' explicitly marked headset card visible in ColorOS Quick Connect. */
object ColorOsAccessoryFrameworkHook : HookContext() {
    private const val DIALOG_ACTIVITY =
        "com.oplus.pantaconnect.appcore.devicediscovery.ui.DialogActivity"
    private const val USER_CLOSE_WINDOW_MS = 3_000L

    /**
     * 弹窗数据的 protobuf 外层类：ColorOS 17（快速设备连接 17.6.x）保留了原名，
     * ColorOS 16.1（17.4.x）被混淆为 `fd.c`。
     */
    private val POPUP_BASE_VIEW_DATA_CLASSES = listOf(
        "com.oplus.pantaconnect.data.BaseViewData",
        "fd.c",
        "kl.c",
    )
    private val automaticCloseSuppressed = WeakHashMap<Any, Boolean>()
    private val lastUserTouchElapsed = WeakHashMap<Any, Long>()
    private val latestPopupCards = WeakHashMap<Any, PopupCard>()
    private val attachedAnimations = WeakHashMap<ImageView, AttachedPopupAnimation>()
    private val attachedAnimationCount = AtomicInteger(0)
    private val animationExecutorLock = Any()
    @Volatile
    private var animationExecutor: ExecutorService? = null
    private val userClickDepth = ThreadLocal<Int>()
    private val registrationLock = Any()
    @Volatile
    private var receiverRegistered = false
    @Volatile
    private var handshakeReceiver: BroadcastReceiver? = null
    @Volatile
    private var accessoryContext: Context? = null
    @Volatile
    private var popupImageFileName: String? = null
    @Volatile
    private var popupFallbackDrawableName: String? = null
    @Volatile
    private var popupDeviceAddress: String? = null
    @Volatile
    private var popupDeviceRoute: String? = null

    override fun onHook() {
        hookPopupImageResources()
        hookPopupAnimationViews()
        hookUserClicks()
        runCatching {
            val activityClass = findClass(DIALOG_ACTIVITY)
            runCatching {
                val onCreate = activityClass.getDeclaredMethod("onCreate", Bundle::class.java).apply {
                    isAccessible = true
                }
                hookBefore(onCreate) {
                    val activity = instance ?: return@hookBefore
                    applyPopupCardIntent(activity, activityIntent(activity), resetIfAbsent = true)
                }
            }.onFailure {
                Log.w("HuaweiPods", "ColorOS Quick Connect image marker hook unavailable", it)
            }
            runCatching {
                val onNewIntent = activityClass.getDeclaredMethod("onNewIntent", Intent::class.java).apply {
                    isAccessible = true
                }
                hookBefore(onNewIntent) {
                    val activity = instance ?: return@hookBefore
                    applyPopupCardIntent(
                        activity,
                        args.firstOrNull() as? Intent,
                        resetIfAbsent = false,
                    )
                }
            }.onFailure {
                Log.w("HuaweiPods", "ColorOS Quick Connect onNewIntent hook unavailable", it)
            }
            runCatching {
                val onDestroy = activityClass.getDeclaredMethod("onDestroy").apply {
                    isAccessible = true
                }
                hookBefore(onDestroy) {
                    val activity = instance ?: return@hookBefore
                    releasePopupAnimationsForActivity(activity)
                }
            }.onFailure {
                Log.w("HuaweiPods", "ColorOS Quick Connect onDestroy animation cleanup unavailable", it)
            }
            runCatching {
                val dispatchTouchEvent = activityClass.getMethod(
                    "dispatchTouchEvent",
                    MotionEvent::class.java,
                ).apply { isAccessible = true }
                hookBefore(dispatchTouchEvent) {
                    val activity = instance ?: return@hookBefore
                    val event = args.firstOrNull() as? MotionEvent ?: return@hookBefore
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        synchronized(lastUserTouchElapsed) {
                            lastUserTouchElapsed[activity] = SystemClock.elapsedRealtime()
                        }
                    }
                }
            }.onFailure {
                Log.w("HuaweiPods", "ColorOS Quick Connect touch tracking unavailable", it)
            }
            val finishDialog = findPopupFinishMethod(activityClass)
            hookBefore(finishDialog) {
                val activity = args.firstOrNull() ?: return@hookBefore
                if (!isHuaweiPodsCard(readPopupCard(activity))) return@hookBefore
                val now = SystemClock.elapsedRealtime()
                val lastTouch = synchronized(lastUserTouchElapsed) {
                    lastUserTouchElapsed[activity]
                }
                val touchAge = lastTouch?.let { now - it }
                val isRecentUserTouch = touchAge != null && touchAge in 0..USER_CLOSE_WINDOW_MS
                val isUserClickInProgress = (userClickDepth.get() ?: 0) > 0 || isRecentUserTouch
                val wasAutomaticCloseAlreadySuppressed = synchronized(automaticCloseSuppressed) {
                    automaticCloseSuppressed[activity] == true
                }
                if (shouldSuppressColorOsPopupClose(
                        isHuaweiPodsCard = true,
                        isUserClickInProgress = isUserClickInProgress,
                        automaticCloseAlreadySuppressed = wasAutomaticCloseAlreadySuppressed,
                    )
                ) {
                    synchronized(automaticCloseSuppressed) {
                        automaticCloseSuppressed[activity] = true
                    }
                    result = null
                    Log.i("HuaweiPods", "Suppressed ColorOS automatic headset card close")
                } else if (isUserClickInProgress) {
                    synchronized(lastUserTouchElapsed) {
                        lastUserTouchElapsed.remove(activity)
                    }
                    Log.i(
                        "HuaweiPods",
                        "Allowed ColorOS headset card close after user action (touchAgeMs=$touchAge)",
                    )
                }
            }
        }.onFailure {
            Log.w("HuaweiPods", "ColorOS Quick Connect close guard unavailable", it)
        }

        hookAfter(
            Application::class.java.getDeclaredMethod("attach", Context::class.java).apply {
                isAccessible = true
            },
        ) {
            (args[0] as? Context)?.let(::registerHostHandshake)
        }
        // API 102 热重载不会重放 Application.attach()；新代直接用当前 Application 恢复握手。
        currentApplicationOrNull()?.let(::registerHostHandshake)
    }

    override fun onClose() {
        synchronized(registrationLock) {
            val receiver = handshakeReceiver
            val context = accessoryContext
            if (receiver != null && context != null) {
                runCatching { context.unregisterReceiver(receiver) }
            }
            handshakeReceiver = null
            receiverRegistered = false
        }
        accessoryContext = null
        popupImageFileName = null
        popupFallbackDrawableName = null
        popupDeviceAddress = null
        popupDeviceRoute = null
        releaseAllPopupAnimations()
        synchronized(animationExecutorLock) {
            animationExecutor?.shutdownNow()
            animationExecutor = null
        }
        synchronized(automaticCloseSuppressed) { automaticCloseSuppressed.clear() }
        synchronized(lastUserTouchElapsed) { lastUserTouchElapsed.clear() }
        synchronized(latestPopupCards) { latestPopupCards.clear() }
    }

    /** Marks close callbacks reached synchronously from a real ColorOS view click. */
    private fun hookUserClicks() {
        val performClick = View::class.java.getDeclaredMethod("performClick").apply {
            isAccessible = true
        }
        hookBefore(performClick) {
            val view = instance as? View
            val activity = view?.context?.findActivity()
            val resourceName = view?.id?.takeIf { it != View.NO_ID }?.let { id ->
                runCatching { view.resources.getResourceEntryName(id) }.getOrNull()
            }
            if (
                activity?.javaClass?.name == DIALOG_ACTIVITY &&
                resourceName in setOf("button_single_big", "button_close") &&
                isHuaweiPodsCard(readPopupCard(activity))
            ) {
                synchronized(lastUserTouchElapsed) {
                    lastUserTouchElapsed.remove(activity)
                }
                activity.finish()
                result = true
                Log.i("HuaweiPods", "Closed ColorOS headset card from $resourceName")
                return@hookBefore
            }
            userClickDepth.set((userClickDepth.get() ?: 0) + 1)
        }
        hookAfter(performClick) {
            val nextDepth = (userClickDepth.get() ?: 1) - 1
            if (nextDepth <= 0) userClickDepth.remove() else userClickDepth.set(nextDepth)
        }
    }

    private fun Context.findActivity(): Activity? {
        var current: Context? = this
        while (current is ContextWrapper) {
            if (current is Activity) return current
            val next = current.baseContext
            if (next === current) break
            current = next
        }
        return current as? Activity
    }

    /**
     * 自动关闭卡片的静态入口 `static void x(DialogActivity)`：16.1 名为 `h`，17.6 名为 `g`。
     * 名称随混淆变化，按签名定位；出现多个候选时放弃，避免拦截到其他逻辑。
     */
    internal fun findPopupFinishMethod(activityClass: Class<*>): java.lang.reflect.Method {
        val candidates = activityClass.declaredMethods.filter { method ->
            java.lang.reflect.Modifier.isStatic(method.modifiers) &&
                method.returnType == Void.TYPE &&
                method.parameterTypes.contentEquals(arrayOf(activityClass))
        }
        return candidates.singleOrNull()?.apply { isAccessible = true }
            ?: throw NoSuchMethodException(
                "static void (DialogActivity) candidates=${candidates.map { it.name }}",
            )
    }

    internal data class PopupCard(val packageName: String?, val title: String?)

    private fun activityIntent(activity: Any): Intent? =
        (activity as? Activity)?.intent
            ?: runCatching { activity.javaClass.getMethod("getIntent").invoke(activity) as? Intent }
                .getOrNull()

    private fun applyPopupCardIntent(activity: Any, intent: Intent?, resetIfAbsent: Boolean) {
        if (accessoryContext == null && activity is Context) {
            accessoryContext = activity.applicationContext ?: activity
        }
        val hasBaseViewData = intent?.getBundleExtra("intent_bundle")?.getByteArray("base_view_data") != null
        if (!hasBaseViewData && !resetIfAbsent) return
        // 每次弹窗都重新判定标记：上一次华为卡片留下的文件名/内置图不能串到
        // 本次其它厂商的卡片上（图片替换按资源 id 命中，不看卡片身份）。
        popupImageFileName = null
        popupFallbackDrawableName = null
        popupDeviceAddress = null
        popupDeviceRoute = null
        val card = readPopupCardFromIntent(intent)
        synchronized(latestPopupCards) {
            if (card != null) {
                latestPopupCards[activity] = card
            } else {
                latestPopupCards.remove(activity)
            }
        }
        if (isHuaweiPodsCard(card)) {
            popupImageFileName =
                ColorOsAccessoryPopupBridge.popupImageFileNameFromMarker(card?.packageName)
            popupFallbackDrawableName =
                ColorOsAccessoryPopupBridge.popupFallbackDrawableFromMarker(card?.packageName)
            popupDeviceAddress =
                ColorOsAccessoryPopupBridge.popupDeviceAddressFromMarker(card?.packageName)
            popupDeviceRoute =
                ColorOsAccessoryPopupBridge.popupDeviceRouteFromMarker(card?.packageName)
        }
    }

    private fun readPopupCard(activity: Any): PopupCard? {
        synchronized(latestPopupCards) { latestPopupCards[activity] }?.let { return it }
        return readPopupCardFromIntent(activityIntent(activity))
    }

    private fun readPopupCardFromIntent(intent: Intent?): PopupCard? {
        val outer = intent?.getBundleExtra("intent_bundle") ?: return null
        val bytes = outer.getByteArray("base_view_data") ?: return null
        parsePopupCardFromBaseViewData(bytes)?.let { return it }
        return readPopupCardByReflection(bytes)
    }

    private fun readPopupCardByReflection(bytes: ByteArray): PopupCard? = runCatching {
        val baseClass = POPUP_BASE_VIEW_DATA_CLASSES.firstNotNullOfOrNull { name ->
            runCatching { findClass(name) }.getOrNull()
        } ?: return@runCatching null
        val base = baseClass.getMethod("parseFrom", ByteArray::class.java)
            .invoke(null, bytes)
        val plugin = baseClass.getMethod("getPluginViewData").invoke(base)
            ?: return@runCatching null
        val packageName = plugin.javaClass.getMethod("getPackageName").invoke(plugin) as? String
        val title = plugin.javaClass.getMethod("getDialogTitle").invoke(plugin) as? String
        PopupCard(packageName, title)
    }.getOrNull()

    /**
     * 直接按 protobuf wire format 解析 `BaseViewData`（field 4 -> `PluginViewData` 的 field 1/4），
     * 避免 ColorOS 各版本对 PantaConnect 数据类进行 R8 混淆后反射类名/getter 失效。
     */
    internal fun parsePopupCardFromBaseViewData(bytes: ByteArray): PopupCard? {
        val reader = ProtoWireReader(bytes)
        var sawPluginViewData = false
        var pluginCard: PopupCard? = null
        while (reader.hasRemaining()) {
            val tag = reader.readTag() ?: return null
            val rawField = tag ushr 3
            if (rawField <= 0L || rawField > Int.MAX_VALUE) return null
            val fieldNumber = rawField.toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNumber == 4 && wireType == 2) {
                val range = reader.readLengthDelimitedRange() ?: return null
                val parsed = parsePluginViewData(bytes, range.first, range.last) ?: return null
                sawPluginViewData = true
                pluginCard = parsed
            } else if (!reader.skipField(wireType)) {
                return null
            }
        }
        return if (sawPluginViewData) pluginCard else null
    }

    private fun parsePluginViewData(bytes: ByteArray, start: Int, end: Int): PopupCard? {
        val reader = ProtoWireReader(bytes, start, end)
        var packageName: String? = null
        var title: String? = null
        while (reader.hasRemaining()) {
            val tag = reader.readTag() ?: return null
            val rawField = tag ushr 3
            if (rawField <= 0L || rawField > Int.MAX_VALUE) return null
            val fieldNumber = rawField.toInt()
            val wireType = (tag and 0x7L).toInt()
            when {
                fieldNumber == 1 && wireType == 2 -> {
                    val range = reader.readLengthDelimitedRange() ?: return null
                    packageName = String(bytes, range.first, range.last - range.first, Charsets.UTF_8)
                }
                fieldNumber == 4 && wireType == 2 -> {
                    val range = reader.readLengthDelimitedRange() ?: return null
                    title = String(bytes, range.first, range.last - range.first, Charsets.UTF_8)
                }
                else -> if (!reader.skipField(wireType)) return null
            }
        }
        return PopupCard(packageName, title)
    }

    private class ProtoWireReader(
        private val bytes: ByteArray,
        private var offset: Int = 0,
        private val end: Int = bytes.size,
    ) {
        fun hasRemaining(): Boolean = offset < end

        fun readTag(): Long? = readVarint()

        fun readLengthDelimitedRange(): IntPair? {
            val length = readVarint() ?: return null
            if (length < 0L || length > (end - offset).toLong()) return null
            val start = offset
            offset += length.toInt()
            return IntPair(start, offset)
        }

        fun skipField(wireType: Int): Boolean = when (wireType) {
            0 -> readVarint() != null
            1 -> skipFixed(8)
            2 -> readLengthDelimitedRange() != null
            5 -> skipFixed(4)
            else -> false
        }

        private fun skipFixed(count: Int): Boolean {
            if (count > end - offset) return false
            offset += count
            return true
        }

        private fun readVarint(): Long? {
            var result = 0L
            var shift = 0
            while (offset < end && shift < 64) {
                val value = bytes[offset++].toInt() and 0xFF
                result = result or ((value and 0x7F).toLong() shl shift)
                if ((value and 0x80) == 0) return result
                shift += 7
            }
            return null
        }
    }

    private data class IntPair(val first: Int, val last: Int)

    private fun isHuaweiPodsCard(card: PopupCard?): Boolean =
        ColorOsAccessoryPopupBridge.isHuaweiPodsMarker(card?.packageName)

    private fun registerHostHandshake(sourceContext: Context) {
        val context = sourceContext.applicationContext ?: sourceContext
        accessoryContext = context
        synchronized(registrationLock) {
            if (receiverRegistered) return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context?, intent: Intent?) {
                    if (intent?.action == HuaweiPodsAction.ACTION_COLOROS_POPUP_HOST_PROBE) {
                        sendReady(context)
                    }
                }
            }
            runCatching {
                context.registerReceiver(
                    receiver,
                    IntentFilter(HuaweiPodsAction.ACTION_COLOROS_POPUP_HOST_PROBE),
                    "android.permission.BLUETOOTH_PRIVILEGED",
                    null,
                    Context.RECEIVER_EXPORTED,
                )
            }.onSuccess {
                handshakeReceiver = receiver
                receiverRegistered = true
                sendReady(context)
            }.onFailure {
                Log.w("HuaweiPods", "ColorOS popup host handshake registration failed", it)
            }
        }
    }

    private fun sendReady(context: Context) {
        context.sendBroadcast(
            Intent(HuaweiPodsAction.ACTION_COLOROS_POPUP_HOST_READY).apply {
                setPackage("com.android.bluetooth")
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            },
        )
    }

    private fun hookPopupImageResources() {
        listOf(
            runCatching {
                Resources::class.java.getDeclaredMethod(
                    "getDrawable",
                    Int::class.javaPrimitiveType,
                )
            }.getOrNull(),
            runCatching {
                Resources::class.java.getDeclaredMethod(
                    "getDrawable",
                    Int::class.javaPrimitiveType,
                    Resources.Theme::class.java,
                )
            }.getOrNull(),
        ).filterNotNull().forEach { method ->
            hookBefore(method) {
                val resourceId = args.firstOrNull() as? Int ?: return@hookBefore
                if (resourceId != ColorOsAccessoryPopupBridge.POPUP_IMAGE_DRAWABLE_ID) {
                    return@hookBefore
                }
                loadHuaweiPodsPopupDrawable(instance as? Resources)?.let { result = it }
            }
        }
    }

    private class HuaweiPopupImageDrawable(
        resources: Resources,
        bitmap: Bitmap,
        val deviceAddress: String?,
        val deviceRoute: String?,
    ) : BitmapDrawable(resources, bitmap)

    private class AttachedPopupAnimation(
        val requestKey: String,
        val imageView: ImageView,
        var animationView: PodAnimationView? = null,
        var pendingPlaylist: PodAnimationPlaylist? = null,
        var attachListener: View.OnAttachStateChangeListener? = null,
        @Volatile var released: Boolean = false,
        @Volatile var ready: Boolean = false,
        @Volatile var failed: Boolean = false,
    )

    private fun hookPopupAnimationViews() {
        runCatching {
            val setImageDrawable = ImageView::class.java.getDeclaredMethod(
                "setImageDrawable",
                Drawable::class.java,
            ).apply { isAccessible = true }
            hookAfter(setImageDrawable) {
                val imageView = instance as? ImageView ?: return@hookAfter
                val drawable = args.firstOrNull() as? Drawable
                if (drawable !is HuaweiPopupImageDrawable) {
                    if (attachedAnimationCount.get() == 0) return@hookAfter
                    val stale = synchronized(attachedAnimations) {
                        if (attachedAnimations.containsKey(imageView)) {
                            attachedAnimations.remove(imageView)
                        } else {
                            null
                        }
                    } ?: return@hookAfter
                    attachedAnimationCount.decrementAndGet()
                    disposeAttachedAnimation(stale)
                    return@hookAfter
                }
                attachPopupAnimation(imageView, drawable)
            }
        }.onFailure {
            Log.w("HuaweiPods-animation", "ColorOS popup animation view hook unavailable", it)
        }
    }

    private fun attachPopupAnimation(imageView: ImageView, drawable: HuaweiPopupImageDrawable) {
        val address = drawable.deviceAddress ?: return
        val route = drawable.deviceRoute ?: return
        val dark = (imageView.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val requestKey = "$address|$route|$dark"
        val existing = synchronized(attachedAnimations) { attachedAnimations[imageView] }
        if (existing != null && !existing.released && existing.requestKey == requestKey) {
            if (existing.ready) imageView.alpha = 0f
            return
        }
        if (existing != null) {
            removeAndDisposeAttachedAnimation(imageView, existing)
        }
        val entry = AttachedPopupAnimation(requestKey = requestKey, imageView = imageView)
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                val pending = entry.pendingPlaylist ?: return
                if (entry.released || !isCurrentAttachedAnimation(imageView, entry) || entry.animationView != null) {
                    return
                }
                entry.pendingPlaylist = null
                mountPopupAnimationView(imageView, entry, pending)
            }
            override fun onViewDetachedFromWindow(view: View) {
                removeAndDisposeAttachedAnimation(imageView, entry)
            }
        }
        entry.attachListener = listener
        imageView.addOnAttachStateChangeListener(listener)
        synchronized(attachedAnimations) {
            attachedAnimations[imageView] = entry
        }
        attachedAnimationCount.incrementAndGet()

        val resolver = (imageView.context.applicationContext ?: imageView.context).contentResolver
        val extras = Bundle().apply {
            putString(PodImageProvider.EXTRA_ADDRESS, address)
            putString(PodImageProvider.EXTRA_ROUTE, route)
            putBoolean(PodImageProvider.EXTRA_DARK, dark)
        }
        runCatching {
            obtainAnimationExecutor().execute {
                val playlist = resolvePopupAnimationPlaylist(resolver, extras)
                imageView.post {
                    if (entry.released || !isCurrentAttachedAnimation(imageView, entry)) {
                        return@post
                    }
                    if (playlist == null) {
                        entry.failed = true
                        return@post
                    }
                    if (imageView.isAttachedToWindow) {
                        mountPopupAnimationView(imageView, entry, playlist)
                    } else {
                        entry.pendingPlaylist = playlist
                    }
                }
            }
        }.onFailure {
            entry.failed = true
            Log.w("HuaweiPods-animation", "Failed to schedule ColorOS popup animation", it)
        }
    }

    private fun resolvePopupAnimationPlaylist(
        resolver: android.content.ContentResolver,
        extras: Bundle,
    ): PodAnimationPlaylist? = runCatching {
        val response = resolver.call(
            SmartAudioImageCache.providerUri,
            PodImageProvider.PROVIDER_METHOD_RESOLVE_ANIMATION,
            null,
            extras,
        ) ?: return@runCatching null
        if (!response.getBoolean(PodImageProvider.RESULT_ANIMATION_READY, false)) {
            return@runCatching null
        }
        val openingUri = response.getString(PodImageProvider.RESULT_OPENING_URI)
            ?.takeIf(String::isNotBlank)
            ?.let(Uri::parse)
            ?: return@runCatching null
        val loopUri = response.getString(PodImageProvider.RESULT_LOOP_URI)
            ?.takeIf(String::isNotBlank)
            ?.let(Uri::parse)
        val transparent = response.getBoolean(PodImageProvider.RESULT_TRANSPARENT, true)
        val bounds = RectF(
            response.getFloat(PodImageProvider.RESULT_BOUNDS_LEFT, 0f).coerceIn(0f, 1f),
            response.getFloat(PodImageProvider.RESULT_BOUNDS_TOP, 0f).coerceIn(0f, 1f),
            response.getFloat(PodImageProvider.RESULT_BOUNDS_RIGHT, 1f).coerceIn(0f, 1f),
            response.getFloat(PodImageProvider.RESULT_BOUNDS_BOTTOM, 1f).coerceIn(0f, 1f),
        )
        val safeBounds = if (bounds.left < bounds.right && bounds.top < bounds.bottom) bounds
        else RectF(0f, 0f, 1f, 1f)
        PodAnimationPlaylist(
            opening = PodAnimationMediaSource.ContentUri(openingUri),
            loop = loopUri?.let(PodAnimationMediaSource::ContentUri),
            transparent = transparent,
            contentBounds = safeBounds,
        )
    }.onFailure {
        Log.w("HuaweiPods-animation", "Unable to resolve ColorOS popup animation", it)
    }.getOrNull()

    private fun mountPopupAnimationView(
        imageView: ImageView,
        entry: AttachedPopupAnimation,
        playlist: PodAnimationPlaylist,
    ) {
        val parent = imageView.parent as? ViewGroup ?: run {
            entry.failed = true
            return
        }
        val layoutParams = when {
            parent is RelativeLayout && imageView.id != View.NO_ID -> {
                val density = imageView.resources.displayMetrics.density
                val marginPx = (16f * density).toInt()
                val maxWidthPx = (268f * density).toInt()
                val containerWidth = if (parent.width > 0) parent.width else imageView.resources.displayMetrics.widthPixels
                val availableWidthPx = (containerWidth - marginPx * 2).coerceAtLeast(imageView.width)
                val widthPx = minOf(maxWidthPx, availableWidthPx).coerceAtLeast(imageView.width)
                RelativeLayout.LayoutParams(widthPx, 0).apply {
                    addRule(RelativeLayout.ALIGN_TOP, imageView.id)
                    addRule(RelativeLayout.ALIGN_BOTTOM, imageView.id)
                    addRule(RelativeLayout.CENTER_HORIZONTAL)
                }
            }
            parent is FrameLayout -> imageView.layoutParams
            else -> {
                entry.failed = true
                return
            }
        }
        val animationView = PodAnimationView(
            context = imageView.context,
            playlist = playlist,
            onReady = {
                if (!entry.released && isCurrentAttachedAnimation(imageView, entry)) {
                    entry.ready = true
                    imageView.alpha = 0f
                    Log.i("HuaweiPods-animation", "ColorOS popup animation ready key=${entry.requestKey}")
                }
            },
            onFailure = {
                if (!entry.released && isCurrentAttachedAnimation(imageView, entry)) {
                    entry.failed = true
                    imageView.alpha = 1f
                    entry.animationView?.let { view ->
                        view.release()
                        (view.parent as? ViewGroup)?.removeView(view)
                    }
                    entry.animationView = null
                }
            },
        ).apply {
            isClickable = false
            isFocusable = false
            if (!playlist.transparent) {
                val radiusPx = 16f * imageView.resources.displayMetrics.density
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                    }
                }
                clipToOutline = true
            }
        }
        entry.animationView = animationView
        val targetIndex = (parent.indexOfChild(imageView) + 1).coerceIn(0, parent.childCount)
        parent.addView(animationView, targetIndex, layoutParams)
        animationView.setPlaying(true)
    }

    private fun isCurrentAttachedAnimation(imageView: ImageView, entry: AttachedPopupAnimation): Boolean =
        synchronized(attachedAnimations) { attachedAnimations[imageView] === entry }

    private fun removeAndDisposeAttachedAnimation(imageView: ImageView, entry: AttachedPopupAnimation) {
        val removed = synchronized(attachedAnimations) {
            if (attachedAnimations[imageView] === entry) {
                attachedAnimations.remove(imageView)
                true
            } else {
                false
            }
        }
        if (removed) attachedAnimationCount.decrementAndGet()
        disposeAttachedAnimation(entry)
    }

    private fun releasePopupAnimationsForActivity(activity: Any) {
        val entries = synchronized(attachedAnimations) {
            val matched = attachedAnimations.entries.filter { (view, _) ->
                view.context.findActivity() === activity
            }
            matched.forEach { (view, _) ->
                attachedAnimations.remove(view)
                attachedAnimationCount.decrementAndGet()
            }
            matched.map { it.value }
        }
        entries.forEach(::disposeAttachedAnimation)
    }

    private fun releaseAllPopupAnimations() {
        val entries = synchronized(attachedAnimations) {
            val all = attachedAnimations.values.toList()
            attachedAnimations.clear()
            attachedAnimationCount.set(0)
            all
        }
        entries.forEach(::disposeAttachedAnimation)
    }

    private fun disposeAttachedAnimation(entry: AttachedPopupAnimation) {
        if (entry.released) return
        entry.released = true
        val cleanup = Runnable {
            entry.pendingPlaylist = null
            entry.attachListener?.let { entry.imageView.removeOnAttachStateChangeListener(it) }
            entry.attachListener = null
            entry.animationView?.let { view ->
                runCatching { view.release() }
                runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            }
            entry.animationView = null
            entry.imageView.alpha = 1f
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanup.run()
        } else {
            Handler(Looper.getMainLooper()).post(cleanup)
        }
    }

    private fun obtainAnimationExecutor(): ExecutorService = synchronized(animationExecutorLock) {
        animationExecutor?.takeUnless { it.isShutdown } ?: Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "HuaweiPods-popup-anim-resolver").apply { isDaemon = true }
        }.also { animationExecutor = it }
    }

    private fun loadHuaweiPodsPopupDrawable(resources: Resources?): Drawable? {
        val context = accessoryContext ?: return null
        val targetResources = resources ?: context.resources
        val address = popupDeviceAddress
        val route = popupDeviceRoute
        val fileName = popupImageFileName
        if (fileName != null) {
            val cachedImage = runCatching {
                context.contentResolver.openInputStream(
                    Uri.Builder()
                        .scheme("content")
                        .authority("${BuildConfig.APPLICATION_ID}.podimages")
                        .appendPath(fileName)
                        .build(),
                )?.use(BitmapFactory::decodeStream)
            }.onFailure {
                Log.w("HuaweiPods", "ColorOS popup cached image unavailable; using bundled image", it)
            }.getOrNull()
            if (cachedImage != null) {
                return HuaweiPopupImageDrawable(targetResources, cachedImage, address, route)
            }
        }
        return runCatching {
            val moduleResources = ModuleResourceResolver.resources(context)
                ?: return@runCatching null
            // 型号专属内置图由蓝牙进程按已识别的机型写入卡片标记；未知机型使用通用耳机图。
            val modelDrawable = popupFallbackDrawableName
                ?.let { moduleResources.getIdentifier(it, "drawable", BuildConfig.APPLICATION_ID) }
                ?.takeIf { it != 0 }
            val bitmap = BitmapFactory.decodeResource(moduleResources, modelDrawable ?: R.drawable.img_box)
                ?: return@runCatching null
            HuaweiPopupImageDrawable(targetResources, bitmap, address, route)
        }.onFailure {
            Log.w("HuaweiPods", "ColorOS popup bundled headset image unavailable", it)
        }.getOrNull()
    }
}
