package moe.chenxy.huaweipods.hook

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.MainActivity
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.pods.decodeHuaweiDeviceRouteFromBroadcast
import moe.chenxy.huaweipods.pods.displayName
import moe.chenxy.huaweipods.pods.encodeHuaweiDeviceRouteForBroadcast
import moe.chenxy.huaweipods.pods.isSupported
import moe.chenxy.huaweipods.pods.resolveHuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.supportsAnc
import moe.chenxy.huaweipods.pods.supportsSpatialAudio
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.addHuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast

/**
 * Integrates supported Huawei headsets into ColorOS 17 Control Center's expanded volume slider page
 * (`com.oplus.systemui.qs.slider.detail.*`), replacing Melody ContentProvider lookups/writes ONLY
 * when the active media device resolves to a supported Huawei headset route.
 */
internal object ColorOsSystemUiVolumeDetailHook : HookContext() {
    private const val TAG = "HuaweiPods-SysUiVol"
    private const val BLUETOOTH_PACKAGE = "com.android.bluetooth"
    private const val EARPHONE_CONTROLLER_CLASS =
        "com.oplus.systemui.qs.slider.detail.data.EarphoneController"
    private const val ACTIVE_DEVICE_CLASS =
        "com.oplus.systemui.qs.slider.detail.data.EarphoneController\$ActiveDevice"
    private const val EARPHONE_CALLBACK_CLASS =
        "com.oplus.systemui.qs.slider.detail.data.EarphoneController\$Callback"
    private const val SLIDER_TILE_REPO_CLASS =
        "com.oplus.systemui.qs.slider.detail.data.OplusQsSliderDetailTileRepository"
    private const val LOCAL_MEDIA_REPO_CLASS =
        "com.oplus.systemui.qs.slider.detail.data.OplusQsLocalMediaDeviceRepository"
    private const val VOLUME_TILE_CONTROLLER_CLASS =
        "com.oplus.systemui.qs.slider.detail.data.OplusQsVolumeDetailTileController"
    private const val NOISE_TILE_CLASS =
        "com.oplus.systemui.qs.slider.detail.tile.volume.NoiseReductionDetailTile"
    private const val SPATIAL_TILE_CLASS =
        "com.oplus.systemui.qs.slider.detail.tile.volume.SpatialAudioDetailTile"
    private const val BLUETOOTH_MEDIA_DEVICE_CLASS =
        "com.android.settingslib.media.BluetoothMediaDevice"
    private const val VOLUME_DETAIL_TYPE = 2
    private const val EXTRA_STATE_CACHED = "state_cached"
    private const val CONNECTION_RECHECK_MS = 3_500L
    private const val MODE_STALE_AFTER_MS = 5_000L
    private const val WRITE_VERIFY_DELAY_MS = 2_800L
    private const val FEATURE_ANC = "anc"
    private const val FEATURE_SPATIAL = "spatial"
    private val connectionRechecks = ConcurrentHashMap<String, Runnable>()
    private val writeVerifications = ConcurrentHashMap<String, Runnable>()

    private val lifecycleLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val store = ColorOsVolumeDetailStateStore()
    private val controllers = WeakHashMap<Any, Unit>()
    private val mediaRepositories = WeakHashMap<Any, Unit>()
    private val lastRefreshRequestMs = ConcurrentHashMap<String, Long>()
    private val loggedOnce = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var receiver: BroadcastReceiver? = null
    @Volatile
    private var snapshotSeeded = false
    @Volatile
    private var stopped = false

    override fun onHook() {
        stopped = false
        val controllerClass = runCatching {
            findClass(EARPHONE_CONTROLLER_CLASS)
        }.onFailure { error ->
            if (error is ClassNotFoundException || error is LinkageError) {
                Log.i(TAG, "ColorOS 17 volume detail classes unavailable; skipping hook")
            } else {
                Log.w(TAG, "Volume detail class probe failed", error)
            }
        }.getOrNull() ?: return

        runCatching { hookApplicationAttach() }
            .onFailure { Log.w(TAG, "Volume detail application attach hook failed", it) }
        currentApplicationOrNull()?.let(::ensureAttached)

        runCatching { hookMediaRepositories() }
            .onFailure { Log.w(TAG, "LocalMediaDeviceRepository hook unavailable", it) }
        runCatching { hookEarphoneController(controllerClass) }
            .onFailure { Log.w(TAG, "EarphoneController hook failed", it) }
        runCatching { hookLongClickTiles() }
            .onFailure { Log.w(TAG, "Volume detail tile long-click hook failed", it) }
        runCatching { hookVolumeDetailExpansion() }
            .onFailure { Log.w(TAG, "Volume detail expansion hook unavailable", it) }

        Log.i(TAG, "ColorOS 17 volume detail hooks installed")
    }

    override fun onClose() {
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
        val registeredContext: Context?
        val registeredReceiver: BroadcastReceiver?
        synchronized(lifecycleLock) {
            registeredContext = appContext
            registeredReceiver = receiver
            receiver = null
            appContext = null
            snapshotSeeded = false
        }
        if (registeredContext != null && registeredReceiver != null) {
            runCatching { registeredContext.unregisterReceiver(registeredReceiver) }
                .onFailure { error ->
                    if (error !is IllegalArgumentException) {
                        Log.w(TAG, "Failed to unregister volume detail receiver", error)
                    }
                }
        }
        val controllerSnapshot = synchronized(controllers) { controllers.keys.toList() }
        controllerSnapshot.forEach { controller ->
            postOnControllerHandler(controller) {
                runCatching {
                    val active = getActiveDevice(controller)
                    if (isManagedHuaweiActiveDevice(active)) {
                        setActiveDevice(controller, null)
                        setEarStateMask(controller, 0)
                    }
                }
            }
        }
        synchronized(controllers) { controllers.clear() }
        synchronized(mediaRepositories) { mediaRepositories.clear() }
        connectionRechecks.clear()
        writeVerifications.clear()
        lastRefreshRequestMs.clear()
        store.clear()
    }

    private fun hookApplicationAttach() {
        val attachMethod = Application::class.java.getDeclaredMethod("attach", Context::class.java)
            .apply { isAccessible = true }
        hookAfter(attachMethod) {
            if (stopped) return@hookAfter
            (instance as? Application)?.let(::ensureAttached)
        }
    }

    private fun ensureAttached(context: Context) {
        if (stopped) return
        val hostContext = context.applicationContext ?: context
        synchronized(lifecycleLock) {
            if (stopped) return
            if (appContext == null) appContext = hostContext
            if (receiver != null) return
            val broadcastReceiver = object : BroadcastReceiver() {
                override fun onReceive(recvContext: Context, intent: Intent) {
                    if (stopped) return
                    val trusted = runCatching {
                        recvContext.packageManager.getPackagesForUid(sentFromUid)?.any { sender ->
                            HuaweiPodsBroadcastTrustPolicy.shouldAcceptSystemUiStateBroadcast(
                                intent.action,
                                sender,
                            )
                        } == true
                    }.getOrDefault(false)
                    if (!trusted) return
                    handleStateBroadcast(intent)
                }
            }
            val filter = IntentFilter().apply {
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_CONNECTED)
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_DISCONNECTED)
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED)
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_ANC_CHANGED)
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_CHANGED)
            }
            runCatching {
                hostContext.registerReceiver(broadcastReceiver, filter, Context.RECEIVER_EXPORTED)
                receiver = broadcastReceiver
            }.onFailure {
                Log.w(TAG, "Failed to register volume detail state receiver", it)
            }
        }
        seedSnapshotOnce(hostContext)
    }

    private fun seedSnapshotOnce(context: Context) {
        synchronized(lifecycleLock) {
            if (stopped || snapshotSeeded) return
            snapshotSeeded = true
        }
        runCatching {
            val pods = ColorOsBatterySnapshot.loadAll(context)
            store.seedSnapshot(pods) { address, name -> resolveHuaweiDeviceRoute(address, name) }
        }.onFailure {
            Log.w(TAG, "Snapshot seed failed", it)
        }
    }

    private fun hookMediaRepositories() {
        val repoClass = findClass(LOCAL_MEDIA_REPO_CLASS)
        repoClass.declaredConstructors.forEach { ctor ->
            ctor.isAccessible = true
            hookConstructorAfter(ctor) {
                if (stopped) return@hookConstructorAfter
                instance?.let { repo -> synchronized(mediaRepositories) { mediaRepositories[repo] = Unit } }
            }
        }
        runCatching {
            val startMethod = repoClass.getDeclaredMethod("startCollectMediaDevice")
                .apply { isAccessible = true }
            hookAfter(startMethod) {
                if (stopped) return@hookAfter
                instance?.let { repo -> synchronized(mediaRepositories) { mediaRepositories[repo] = Unit } }
            }
        }
        runCatching {
            val updateMethod = repoClass.getDeclaredMethod("updateMediaDevice")
                .apply { isAccessible = true }
            hookAfter(updateMethod) {
                if (stopped) return@hookAfter
                instance?.let { repo -> synchronized(mediaRepositories) { mediaRepositories[repo] = Unit } }
            }
        }
        runCatching {
            val tileCtrlClass = findClass(VOLUME_TILE_CONTROLLER_CLASS)
            tileCtrlClass.declaredConstructors.forEach { ctor ->
                ctor.isAccessible = true
                hookConstructorAfter(ctor) {
                    if (stopped) return@hookConstructorAfter
                    val ctrl = instance ?: return@hookConstructorAfter
                    runCatching {
                        ctrl.field("earphoneController").get(ctrl)?.let(::trackController)
                        ctrl.field("localMediaDeviceRepository").get(ctrl)?.let { repo ->
                            synchronized(mediaRepositories) { mediaRepositories[repo] = Unit }
                        }
                    }
                }
            }
        }
    }

    private fun hookEarphoneController(controllerClass: Class<*>) {
        controllerClass.declaredConstructors.forEach { ctor ->
            ctor.isAccessible = true
            hookConstructorAfter(ctor) {
                if (stopped) return@hookConstructorAfter
                val controller = instance ?: return@hookConstructorAfter
                trackController(controller)
                (args.firstOrNull() as? Context ?: controllerContext(controller))?.let(::ensureAttached)
            }
        }

        val activeDeviceClass = findClass(ACTIVE_DEVICE_CLASS)
        val intType = Int::class.javaPrimitiveType!!
        // ColorOS 17 variants do not all have refreshWearState. A missing method must
        // not abort installation of the independent mode readers and writers below.
        fun before(name: String, vararg types: Class<*>, block: HookParam.() -> Unit) {
            installVolumeDetailMethod(controllerClass, name, *types) { hookBefore(it, block) }
                .onFailure { error ->
                    if (error is NoSuchMethodException &&
                        name in setOf("refreshWearState", "refreshSupportType", "unregisterCallback")
                    ) {
                        Log.i(TAG, "Optional EarphoneController.$name unavailable")
                    } else {
                        Log.w(TAG, "Unable to hook EarphoneController.$name", error)
                    }
                }
        }

        before("refreshActiveDevice") {
            if (stopped) return@before
            val controller = instance ?: return@before
            trackController(controller)
            val ctx = controllerContext(controller) ?: appContext
            if (ctx != null) ensureAttached(ctx)
            val resolved = resolveActiveMediaHuaweiDevice(ctx) ?: return@before
            syncHuaweiControllerState(
                controller = controller,
                resolved = resolved,
                delta = ColorOsVolumeDetailDelta(deviceChanged = true, wearChanged = true),
            )
            requestModes(ctx, resolved, revalidate = false)
            result = null
        }

        // 17.99.02.1020 calls this immediately after refreshActiveDevice. Melody's getType
        // removes the support key *before* looking it up, even if it has no row for this headset.
        before("refreshSupportType") {
            if (stopped) return@before
            val controller = instance ?: return@before
            trackController(controller)
            val target = resolveManagedHuaweiFromActiveDevice(getActiveDevice(controller)) ?: return@before
            syncHuaweiControllerState(controller, target, ColorOsVolumeDetailDelta(wearChanged = true))
            result = null
        }

        runCatching { findClass(EARPHONE_CALLBACK_CLASS) }.getOrNull()?.let { callbackClass ->
            before("unregisterCallback", callbackClass) {
                if (stopped) return@before
                val controller = instance ?: return@before
                trackController(controller)
                val callback = args.getOrNull(0)
                val active = getActiveDevice(controller)
                if (!isManagedHuaweiActiveDevice(active)) return@before
                val activeAddr = activeAddress(active) ?: return@before
                val ctx = controllerContext(controller) ?: appContext
                val mediaTarget = resolveActiveMediaHuaweiDevice(ctx)
                @Suppress("UNCHECKED_CAST")
                val callbacks = runCatching {
                    controller.field("callbacks").get(controller) as? MutableSet<Any?>
                }.getOrNull() ?: return@before
                val willBeEmpty = callbacks.isEmpty() ||
                    (callbacks.size == 1 && callback != null && callbacks.contains(callback))
                if (!shouldPreserveManagedActiveDeviceOnUnregister(
                        callbacksWillBeEmpty = willBeEmpty,
                        activeAddress = activeAddr,
                        activeMediaHuaweiAddress = mediaTarget?.address,
                    )
                ) {
                    return@before
                }
                if (callback != null) {
                    runCatching { callbacks.remove(callback) }
                }
                if (callbacks.isEmpty() && ctx != null) {
                    runCatching {
                        val observer = controller.field("contentObserver")
                            .get(controller) as? android.database.ContentObserver
                        if (observer != null) ctx.contentResolver.unregisterContentObserver(observer)
                    }
                }
                result = null
            }
        }

        before("refreshWearState") {
            if (stopped) return@before
            val controller = instance ?: return@before
            trackController(controller)
            val active = getActiveDevice(controller)
            if (!isManagedHuaweiActiveDevice(active)) return@before
            val address = activeAddress(active) ?: return@before
            setEarStateMask(controller, store.get(address)?.earStateMask() ?: 3)
            result = null
        }

        before("observeWearState", activeDeviceClass, intType) {
            if (stopped) return@before
            if (isManagedHuaweiActiveDevice(args.getOrNull(0))) {
                result = null
            }
        }

        before("getNoiseReductionMode", String::class.java) {
            if (stopped) return@before
            val controller = instance ?: return@before
            trackController(controller)
            val address = args.getOrNull(0) as? String ?: return@before
            val target = resolveManagedHuaweiByAddress(address, controller) ?: return@before
            syncActiveDeviceSupportKey(
                controller = controller,
                address = target.address,
                key = COLOR_OS_SUPPORT_KEY_NOISE,
                codes = colorOsVolumeNoiseSupportCodes(target.route),
            )
            result = noiseModeToColorOsCode(store.get(target.address)?.ancMode)
            refreshModeIfStale(controller, target, FEATURE_ANC)
        }

        before("getSpatialAudioType", String::class.java) {
            if (stopped) return@before
            val controller = instance ?: return@before
            trackController(controller)
            val address = args.getOrNull(0) as? String ?: return@before
            val target = resolveManagedHuaweiByAddress(address, controller) ?: return@before
            syncActiveDeviceSupportKey(
                controller = controller,
                address = target.address,
                key = COLOR_OS_SUPPORT_KEY_SPATIAL,
                codes = colorOsVolumeSpatialSupportCodes(target.route),
            )
            result = spatialModeToColorOsCode(store.get(target.address)?.spatialMode)
            refreshModeIfStale(controller, target, FEATURE_SPATIAL)
        }

        before("setNoiseReductionMode", activeDeviceClass, intType) {
            if (stopped) return@before
            val controller = instance ?: return@before
            trackController(controller)
            val active = args.getOrNull(0) ?: return@before
            val target = resolveManagedHuaweiFromActiveDevice(active) ?: return@before
            val code = args.getOrNull(1) as? Int ?: return@before
            val mode = colorOsCodeToNoiseMode(code) ?: run {
                result = null
                return@before
            }
            val nowMs = SystemClock.elapsedRealtime()
            store.recordOptimisticAncWrite(
                address = target.address,
                displayName = target.displayName,
                route = target.route,
                mode = mode,
                nowMs = nowMs,
            )
            postOnControllerHandler(controller) {
                notifyCallbacks(controller, noiseChanged = true)
            }
            val ctx = controllerContext(controller) ?: appContext
            if (ctx != null) {
                dispatchControlBroadcast(
                    context = ctx,
                    action = HuaweiPodsAction.ACTION_ANC_SELECT,
                    address = target.address,
                    route = target.route,
                ) {
                    putExtra("status", mode.broadcastStatus)
                }
            }
            scheduleWriteVerification(controller, target, FEATURE_ANC, nowMs)
            result = null
        }

        before("setSpatialAudioType", activeDeviceClass, intType) {
            if (stopped) return@before
            val controller = instance ?: return@before
            trackController(controller)
            val active = args.getOrNull(0) ?: return@before
            val target = resolveManagedHuaweiFromActiveDevice(active) ?: return@before
            val code = args.getOrNull(1) as? Int ?: return@before
            val mode = colorOsCodeToSpatialMode(code) ?: run {
                result = null
                return@before
            }
            // 7i reports its actual mode after the write. A lost broadcast or a failed
            // transaction must never leave a speculative selection in the tile store.
            val nowMs = SystemClock.elapsedRealtime()
            if (target.route != HuaweiDeviceRoute.HUAWEI_FREEBUDS7I) {
                store.recordOptimisticSpatialWrite(
                    address = target.address,
                    displayName = target.displayName,
                    route = target.route,
                    mode = mode,
                    nowMs = nowMs,
                )
                postOnControllerHandler(controller) {
                    notifyCallbacks(controller, spatialChanged = true)
                }
            }
            val ctx = controllerContext(controller) ?: appContext
            if (ctx != null) {
                dispatchControlBroadcast(
                    context = ctx,
                    action = HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_SET,
                    address = target.address,
                    route = target.route,
                ) {
                    putExtra(HuaweiPodsAction.EXTRA_HUAWEI_SPATIAL_MODE, mode.extraValue)
                }
            }
            scheduleWriteVerification(controller, target, FEATURE_SPATIAL, nowMs)
            result = null
        }
    }

    private fun hookLongClickTiles() {
        for (className in listOf(NOISE_TILE_CLASS, SPATIAL_TILE_CLASS)) {
            val tileClass = runCatching { findClass(className) }.getOrNull() ?: continue
            val method = runCatching {
                tileClass.getDeclaredMethod("getLongClickIntent").apply { isAccessible = true }
            }.getOrNull() ?: continue
            hookBefore(method) {
                if (stopped) return@hookBefore
                val tile = instance ?: return@hookBefore
                val controller = runCatching { tile.field("earphoneController").get(tile) }.getOrNull()
                    ?: return@hookBefore
                trackController(controller)
                val active = getActiveDevice(controller) ?: return@hookBefore
                val target = resolveManagedHuaweiFromActiveDevice(active) ?: return@hookBefore
                result = Intent().apply {
                    setClassName(BuildConfig.APPLICATION_ID, "moe.chenxy.huaweipods.MainActivity")
                    putExtra(MainActivity.EXTRA_NAVIGATE_PAGE, MainActivity.PAGE_EARPHONE_DETAIL)
                    putExtra(MainActivity.EXTRA_DEVICE_ADDRESS, target.address)
                    putExtra(MainActivity.EXTRA_DEVICE_NAME, target.displayName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            }
        }
    }

    private fun hookVolumeDetailExpansion() {
        for (className in listOf(NOISE_TILE_CLASS, SPATIAL_TILE_CLASS)) {
            val tileClass = runCatching { findClass(className) }.getOrNull() ?: continue
            tileClass.declaredConstructors.forEach { ctor ->
                ctor.isAccessible = true
                hookConstructorAfter(ctor) {
                    if (stopped) return@hookConstructorAfter
                    val tile = instance ?: return@hookConstructorAfter
                    val controller = runCatching { tile.field("earphoneController").get(tile) }.getOrNull()
                        ?: return@hookConstructorAfter
                    trackController(controller)
                    ensureControllerSyncedBeforeAvailability(controller)
                }
            }
        }

        val repoClass = runCatching { findClass(SLIDER_TILE_REPO_CLASS) }.getOrNull() ?: return
        val createTilesMethod = runCatching {
            repoClass.getDeclaredMethod("createTiles", Int::class.javaPrimitiveType!!).apply { isAccessible = true }
        }.getOrNull() ?: return
        hookBefore(createTilesMethod) {
            if (stopped) return@hookBefore
            if ((args.getOrNull(0) as? Int) != VOLUME_DETAIL_TYPE) return@hookBefore
            val snapshot = synchronized(controllers) { controllers.keys.toList() }
            snapshot.forEach(::ensureControllerSyncedBeforeAvailability)
        }
    }

    private fun ensureControllerSyncedBeforeAvailability(controller: Any) {
        val ctx = controllerContext(controller) ?: appContext
        if (ctx != null) ensureAttached(ctx)
        val resolved = resolveActiveMediaHuaweiDevice(ctx) ?: return
        val expectedSupport = colorOsVolumeSupportMap(resolved.route)
        val earMask = store.get(resolved.address)?.earStateMask() ?: 3
        val currentActive = getActiveDevice(controller)
        if (currentActive != null && sameActiveDevice(currentActive, resolved.address, resolved.displayName)) {
            @Suppress("UNCHECKED_CAST")
            val existingSupport = runCatching {
                currentActive.method("getSupportType").invoke(currentActive) as? MutableMap<String, List<Int>>
            }.getOrNull()
            if (existingSupport != null) {
                restoreVolumeSupport(existingSupport, expectedSupport)
            }
            setEarStateMask(controller, earMask)
            requestModes(ctx, resolved, revalidate = true)
            return
        }
        val newDevice = createActiveDevice(resolved.displayName, resolved.address, expectedSupport)
            ?: return
        if (currentActive != null && !isManagedHuaweiActiveDevice(currentActive)) {
            postOnControllerHandler(controller) {
                runCatching {
                    val activeDeviceClass = findClass(ACTIVE_DEVICE_CLASS)
                    controller.method("observeWearState", activeDeviceClass, Int::class.javaPrimitiveType!!)
                        .invoke(controller, currentActive, 0)
                }
            }
        }
        setEarStateMask(controller, earMask)
        runCatching {
            controller.field("activeDevice").set(controller, newDevice)
        }.onFailure { error ->
            if (loggedOnce.add("set-active-device-field-error:${error.javaClass.name}")) {
                Log.w(TAG, "Unable to set EarphoneController.activeDevice directly", error)
            }
        }
        postOnControllerHandler(controller) {
            if (!stopped) notifyCallbacks(controller, deviceChanged = true)
        }
        requestModes(ctx, resolved, revalidate = true)
    }

    private fun handleStateBroadcast(intent: Intent) {
        runCatching {
            intent.setExtrasClassLoader(ColorOsSystemUiVolumeDetailHook::class.java.classLoader)
            val address = intent.getStringExtra("address")?.trim()?.takeIf(String::isNotBlank)
                ?: return@runCatching
            val normalizedAddress = address.uppercase()
            val name = intent.getStringExtra(HuaweiPodsAction.EXTRA_DEVICE_DISPLAY_NAME)
                ?.takeIf(String::isNotBlank)
                ?: intent.getStringExtra("device_name")?.takeIf(String::isNotBlank)
            val route = decodeHuaweiDeviceRouteFromBroadcast(
                intent.getStringExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE),
            )?.takeIf { it.isSupported }
                ?: resolveHuaweiDeviceRoute(normalizedAddress, name).takeIf { it.isSupported }

            when (HuaweiPodsAction.canonical(intent.action)) {
                HuaweiPodsAction.ACTION_PODS_DISCONNECTED -> {
                    connectionRechecks.remove(normalizedAddress)?.let { mainHandler.removeCallbacks(it) }
                    cancelWriteVerification(FEATURE_ANC, normalizedAddress)
                    cancelWriteVerification(FEATURE_SPATIAL, normalizedAddress)
                    store.onDisconnected(normalizedAddress)
                    lastRefreshRequestMs.remove("anc:$normalizedAddress")
                    lastRefreshRequestMs.remove("spatial:$normalizedAddress")
                    syncDisconnectedToControllers(normalizedAddress)
                }
                HuaweiPodsAction.ACTION_PODS_CONNECTED -> {
                    val resolvedRoute = route ?: return@runCatching
                    val delta = store.onConnected(normalizedAddress, name, resolvedRoute)
                    // Bluetooth already queries at connect. Recheck once after the profile settles.
                    val recheck = object : Runnable {
                        override fun run() {
                            connectionRechecks.remove(normalizedAddress, this)
                            if (stopped) return
                            val state = store.get(normalizedAddress) ?: return
                            val target = ResolvedHuaweiMediaDevice(state.address, state.displayName, state.route)
                            requestModes(appContext, target, revalidate = true)
                        }
                    }
                    if (connectionRechecks.putIfAbsent(normalizedAddress, recheck) == null) {
                        mainHandler.postDelayed(recheck, CONNECTION_RECHECK_MS)
                    }
                    syncStoreUpdateToControllers(normalizedAddress, delta)
                }
                HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED -> {
                    val inEar = if (intent.hasExtra("in_ear")) {
                        intent.getBooleanExtra("in_ear", false)
                    } else {
                        null
                    }
                    val delta = store.onBattery(
                        address = normalizedAddress,
                        displayName = name,
                        route = route,
                        leftConnected = intent.getBooleanExtra("left_connected", false),
                        leftCharging = intent.getBooleanExtra("left_charging", false),
                        rightConnected = intent.getBooleanExtra("right_connected", false),
                        rightCharging = intent.getBooleanExtra("right_charging", false),
                        inEar = inEar,
                    )
                    syncStoreUpdateToControllers(normalizedAddress, delta)
                }
                HuaweiPodsAction.ACTION_PODS_ANC_CHANGED -> {
                    val mode = NoiseControlMode.fromBroadcastStatus(
                        intent.getIntExtra("status", NoiseControlMode.UNKNOWN.broadcastStatus),
                    )
                    val cached = intent.getBooleanExtra(EXTRA_STATE_CACHED, false)
                    val delta = store.onAncChanged(
                        address = normalizedAddress,
                        displayName = name,
                        route = route,
                        mode = mode,
                        cached = cached,
                        nowMs = SystemClock.elapsedRealtime(),
                    )
                    syncStoreUpdateToControllers(normalizedAddress, delta)
                }
                HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_CHANGED -> {
                    val mode = FreeClip2SpatialAudioMode.fromExtraValue(
                        intent.getStringExtra(HuaweiPodsAction.EXTRA_HUAWEI_SPATIAL_MODE),
                    ) ?: return@runCatching
                    val cached = intent.getBooleanExtra(EXTRA_STATE_CACHED, false)
                    val delta = store.onSpatialChanged(
                        address = normalizedAddress,
                        displayName = name,
                        route = route,
                        mode = mode,
                        nowMs = SystemClock.elapsedRealtime(),
                        cached = cached,
                    )
                    syncStoreUpdateToControllers(normalizedAddress, delta)
                }
            }
        }.onFailure { error ->
            if (loggedOnce.add("broadcast-error:${error.javaClass.name}")) {
                Log.w(TAG, "Volume detail state broadcast handling failed", error)
            }
        }
    }

    private fun syncDisconnectedToControllers(address: String) {
        val snapshot = synchronized(controllers) { controllers.keys.toList() }
        snapshot.forEach { controller ->
            postOnControllerHandler(controller) {
                if (stopped) return@postOnControllerHandler
                val active = getActiveDevice(controller)
                if (active != null && activeAddress(active)?.equals(address, ignoreCase = true) == true) {
                    setActiveDevice(controller, null)
                    setEarStateMask(controller, 0)
                }
            }
        }
    }

    private fun syncStoreUpdateToControllers(address: String, delta: ColorOsVolumeDetailDelta) {
        if (!delta.deviceChanged && !delta.ancChanged && !delta.spatialChanged && !delta.wearChanged) {
            return
        }
        val snapshot = synchronized(controllers) { controllers.keys.toList() }
        snapshot.forEach { controller ->
            postOnControllerHandler(controller) {
                if (stopped) return@postOnControllerHandler
                val ctx = controllerContext(controller) ?: appContext
                val mediaTarget = resolveActiveMediaHuaweiDevice(ctx) ?: return@postOnControllerHandler
                if (!mediaTarget.address.equals(address, ignoreCase = true)) return@postOnControllerHandler
                syncHuaweiControllerState(controller, mediaTarget, delta)
            }
        }
    }

    private fun syncHuaweiControllerState(
        controller: Any,
        resolved: ResolvedHuaweiMediaDevice,
        delta: ColorOsVolumeDetailDelta,
    ) {
        val state = store.get(resolved.address)
        val earMask = state?.earStateMask() ?: 3
        val currentActive = getActiveDevice(controller)
        val newSupportMap = colorOsVolumeSupportMap(resolved.route)
        if (currentActive == null || !sameActiveDevice(currentActive, resolved.address, resolved.displayName)) {
            setEarStateMask(controller, earMask)
            val newDevice = createActiveDevice(resolved.displayName, resolved.address, newSupportMap)
                ?: return
            setActiveDevice(controller, newDevice)
            if (delta.ancChanged) notifyCallbacks(controller, noiseChanged = true)
            if (delta.spatialChanged) notifyCallbacks(controller, spatialChanged = true)
            return
        }
        var activeChanged = delta.deviceChanged
        @Suppress("UNCHECKED_CAST")
        val existingSupport = runCatching {
            currentActive.method("getSupportType").invoke(currentActive) as? MutableMap<String, List<Int>>
        }.getOrNull()
        if (existingSupport != null && restoreVolumeSupport(existingSupport, newSupportMap)) {
            activeChanged = true
        }
        if (delta.wearChanged || activeChanged) {
            setEarStateMask(controller, earMask)
        }
        if (activeChanged || delta.ancChanged || delta.spatialChanged) {
            notifyCallbacks(
                controller = controller,
                deviceChanged = activeChanged,
                noiseChanged = delta.ancChanged,
                spatialChanged = delta.spatialChanged,
            )
        }
    }

    private fun syncActiveDeviceSupportKey(
        controller: Any,
        address: String,
        key: String,
        codes: List<Int>,
    ) {
        val currentActive = getActiveDevice(controller) ?: return
        if (activeAddress(currentActive)?.equals(address, ignoreCase = true) != true) return
        @Suppress("UNCHECKED_CAST")
        val supportMap = runCatching {
            currentActive.method("getSupportType").invoke(currentActive) as? MutableMap<String, List<Int>>
        }.getOrNull() ?: return
        if (codes.size > 1) {
            if (supportMap[key] != codes) supportMap[key] = codes
        } else {
            supportMap.remove(key)
        }
    }

    private fun requestModes(context: Context?, resolved: ResolvedHuaweiMediaDevice, revalidate: Boolean) {
        val hostContext = context ?: return
        val existing = store.get(resolved.address)
        val now = SystemClock.elapsedRealtime()
        if (resolved.route.supportsAnc) {
            val key = "$FEATURE_ANC:${resolved.address}"
            if (shouldRefreshVolumeMode(
                    revalidate, existing?.ancMode != null, existing?.lastAncWriteMs,
                    lastRefreshRequestMs[key], now,
                )
            ) {
                lastRefreshRequestMs[key] = now
                dispatchModeRefresh(hostContext, resolved, FEATURE_ANC, force = revalidate)
            }
        }
        if (resolved.route.supportsSpatialAudio) {
            val key = "$FEATURE_SPATIAL:${resolved.address}"
            if (shouldRefreshVolumeMode(
                    revalidate, existing?.spatialMode != null, existing?.lastSpatialWriteMs,
                    lastRefreshRequestMs[key], now,
                )
            ) {
                lastRefreshRequestMs[key] = now
                dispatchModeRefresh(hostContext, resolved, FEATURE_SPATIAL, force = revalidate)
            }
        }
    }

    /**
     * 读取显示值时检查新鲜度：缓存超过 [MODE_STALE_AFTER_MS] 没有收到真机回读，
     * 就补发一次查询，让广播回来后经 notifyCallbacks 把界面校正到耳机实际状态。
     */
    private fun refreshModeIfStale(controller: Any, resolved: ResolvedHuaweiMediaDevice, feature: String) {
        if (feature == FEATURE_ANC && !resolved.route.supportsAnc) return
        if (feature == FEATURE_SPATIAL && !resolved.route.supportsSpatialAudio) return
        val existing = store.get(resolved.address)
        val now = SystemClock.elapsedRealtime()
        val key = "$feature:${resolved.address}"
        val confirmedAt = if (feature == FEATURE_ANC) existing?.ancConfirmedAtMs else existing?.spatialConfirmedAtMs
        val lastWriteMs = if (feature == FEATURE_ANC) existing?.lastAncWriteMs else existing?.lastSpatialWriteMs
        if (!shouldRefreshStaleVolumeMode(confirmedAt, lastWriteMs, lastRefreshRequestMs[key], now, MODE_STALE_AFTER_MS)) {
            return
        }
        val hostContext = controllerContext(controller) ?: appContext ?: return
        lastRefreshRequestMs[key] = now
        dispatchModeRefresh(hostContext, resolved, feature, force = false)
    }

    /** 用户刚切换后如果没等到回读确认（广播丢失或写入静默失败），乐观窗口结束后回读一次纠正界面。 */
    private fun scheduleWriteVerification(
        controller: Any,
        resolved: ResolvedHuaweiMediaDevice,
        feature: String,
        writeRequestedAtMs: Long,
    ) {
        val key = "$feature:${resolved.address}"
        val controllerRef = WeakReference(controller)
        val runnable = object : Runnable {
            override fun run() {
                writeVerifications.remove(key, this)
                if (stopped || store.isDisconnected(resolved.address)) return
                val existing = store.get(resolved.address)
                val confirmedAt = if (feature == FEATURE_ANC) existing?.ancConfirmedAtMs else existing?.spatialConfirmedAtMs
                if (!needsWriteVerification(confirmedAt, writeRequestedAtMs)) return
                val hostContext = controllerRef.get()?.let(::controllerContext) ?: appContext ?: return
                lastRefreshRequestMs[key] = SystemClock.elapsedRealtime()
                dispatchModeRefresh(hostContext, resolved, feature, force = true)
            }
        }
        writeVerifications.put(key, runnable)?.let { mainHandler.removeCallbacks(it) }
        mainHandler.postDelayed(runnable, WRITE_VERIFY_DELAY_MS)
    }

    private fun cancelWriteVerification(feature: String, address: String) {
        writeVerifications.remove("$feature:$address")?.let { mainHandler.removeCallbacks(it) }
    }

    private fun dispatchModeRefresh(
        context: Context,
        resolved: ResolvedHuaweiMediaDevice,
        feature: String,
        force: Boolean,
    ) {
        val action = if (feature == FEATURE_ANC) {
            HuaweiPodsAction.ACTION_HUAWEI_ANC_REFRESH
        } else {
            HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_REFRESH
        }
        dispatchControlBroadcast(
            context = context,
            action = action,
            address = resolved.address,
            route = resolved.route,
        ) {
            if (feature == FEATURE_SPATIAL && force) putExtra("force", true)
        }
    }

    private fun dispatchControlBroadcast(
        context: Context,
        action: String,
        address: String,
        route: HuaweiDeviceRoute,
        fill: Intent.() -> Unit = {},
    ) {
        runCatching {
            context.sendIdentitySharingBroadcast(Intent(action).apply {
                setPackage(BLUETOOTH_PACKAGE)
                putExtra("address", address)
                encodeHuaweiDeviceRouteForBroadcast(route)?.let {
                    putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, it)
                }
                fill()
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            })
        }.onFailure { error ->
            if (loggedOnce.add("dispatch-error:$action")) {
                Log.w(TAG, "Failed to dispatch control broadcast action=$action", error)
            }
        }
    }

    private fun resolveActiveMediaHuaweiDevice(context: Context?): ResolvedHuaweiMediaDevice? {
        val repos = synchronized(mediaRepositories) { mediaRepositories.keys.toList() }
        for (repo in repos) {
            val lmm = runCatching { repo.method("getLocalMediaManager").invoke(repo) }.getOrNull()
                ?: continue
            val currentDevice = runCatching {
                lmm.method("getCurrentConnectedDevice").invoke(lmm)
            }.getOrNull() ?: continue
            if (!isBluetoothMediaDevice(currentDevice)) {
                return null
            }
            val cachedDevice = runCatching {
                currentDevice.method("getCachedDevice").invoke(currentDevice)
            }.getOrNull() ?: continue
            val address = runCatching {
                cachedDevice.method("getAddress").invoke(cachedDevice) as? String
            }.getOrNull()?.trim()?.takeIf(String::isNotBlank)?.uppercase() ?: continue
            val deviceName = runCatching {
                cachedDevice.method("getName").invoke(cachedDevice) as? String
            }.getOrNull()?.takeIf(String::isNotBlank)
            val route = store.get(address)?.route?.takeIf { it.isSupported }
                ?: resolveHuaweiDeviceRoute(address, deviceName).takeIf { it.isSupported }
                ?: return null
            val displayName = store.get(address)?.displayName
                ?: deviceName
                ?: route.displayName
            return ResolvedHuaweiMediaDevice(address = address, displayName = displayName, route = route)
        }

        // Fallback when LocalMediaDeviceRepository is not yet captured or reports null transiently.
        val audioManager = context?.getSystemService(AudioManager::class.java) ?: return null
        val mediaAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val routedOutputs = runCatching {
            (audioManager.method("getDevicesForAttributes", AudioAttributes::class.java)
                .invoke(audioManager, mediaAttributes) as? Collection<*>)
                ?.filterIsInstance<AudioDeviceInfo>()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (routedOutputs != null) {
            return resolveHuaweiAudioOutput(routedOutputs)
        }

        val activeOutputs = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        }.getOrNull().orEmpty().asList()
        return resolveHuaweiAudioOutput(activeOutputs)
    }

    private fun resolveHuaweiAudioOutput(outputs: List<AudioDeviceInfo>): ResolvedHuaweiMediaDevice? {
        for (info in outputs) {
            if (info.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                info.type != AudioDeviceInfo.TYPE_BLE_HEADSET
            ) continue
            val address = runCatching { info.address }.getOrNull()
                ?.trim()?.takeIf(String::isNotBlank)?.uppercase() ?: continue
            val deviceName = info.productName?.toString()?.takeIf(String::isNotBlank)
            val route = store.get(address)?.route?.takeIf { it.isSupported }
                ?: resolveHuaweiDeviceRoute(address, deviceName).takeIf { it.isSupported }
                ?: continue
            val displayName = store.get(address)?.displayName
                ?: deviceName
                ?: route.displayName
            return ResolvedHuaweiMediaDevice(address = address, displayName = displayName, route = route)
        }
        return null
    }

    private fun isBluetoothMediaDevice(mediaDevice: Any): Boolean {
        var cls: Class<*>? = mediaDevice.javaClass
        while (cls != null) {
            if (cls.name == BLUETOOTH_MEDIA_DEVICE_CLASS) return true
            cls = cls.superclass
        }
        return false
    }

    private fun resolveManagedHuaweiByAddress(
        address: String,
        controller: Any,
    ): ResolvedHuaweiMediaDevice? {
        val normalized = address.trim().takeIf(String::isNotBlank)?.uppercase() ?: return null
        val storeEntry = store.get(normalized)
        if (storeEntry != null && storeEntry.route.isSupported) {
            return ResolvedHuaweiMediaDevice(
                address = storeEntry.address,
                displayName = storeEntry.displayName,
                route = storeEntry.route,
            )
        }
        val active = getActiveDevice(controller)
        val activeName = if (active != null && activeAddress(active)?.equals(normalized, ignoreCase = true) == true) {
            activeName(active)
        } else {
            null
        }
        val route = resolveHuaweiDeviceRoute(normalized, activeName).takeIf { it.isSupported }
            ?: return null
        return ResolvedHuaweiMediaDevice(
            address = normalized,
            displayName = activeName ?: route.displayName,
            route = route,
        )
    }

    private fun resolveManagedHuaweiFromActiveDevice(active: Any?): ResolvedHuaweiMediaDevice? {
        val address = activeAddress(active)?.uppercase() ?: return null
        val storeEntry = store.get(address)
        if (storeEntry != null && storeEntry.route.isSupported) {
            return ResolvedHuaweiMediaDevice(
                address = storeEntry.address,
                displayName = storeEntry.displayName,
                route = storeEntry.route,
            )
        }
        val name = activeName(active)
        val route = resolveHuaweiDeviceRoute(address, name).takeIf { it.isSupported } ?: return null
        return ResolvedHuaweiMediaDevice(
            address = address,
            displayName = name ?: route.displayName,
            route = route,
        )
    }

    private fun isManagedHuaweiActiveDevice(active: Any?): Boolean =
        resolveManagedHuaweiFromActiveDevice(active) != null

    private fun sameActiveDevice(active: Any, address: String, displayName: String): Boolean =
        activeAddress(active)?.equals(address, ignoreCase = true) == true &&
            activeName(active) == displayName

    private fun trackController(controller: Any) {
        synchronized(controllers) {
            controllers[controller] = Unit
        }
    }

    private fun controllerContext(controller: Any): Context? =
        runCatching { controller.field("context").get(controller) as? Context }.getOrNull()

    private fun postOnControllerHandler(controller: Any, action: () -> Unit) {
        val handler = runCatching { controller.field("handler").get(controller) as? Handler }.getOrNull()
            ?: mainHandler
        if (Looper.myLooper() == handler.looper) {
            action()
        } else {
            val weakRef = WeakReference(controller)
            handler.post {
                if (weakRef.get() != null) action()
            }
        }
    }

    private fun getActiveDevice(controller: Any): Any? =
        runCatching { controller.method("getActiveDevice").invoke(controller) }.getOrNull()

    private fun setActiveDevice(controller: Any, activeDevice: Any?) {
        runCatching {
            val activeDeviceClass = findClass(ACTIVE_DEVICE_CLASS)
            controller.method("setActiveDevice", activeDeviceClass).invoke(controller, activeDevice)
        }.onFailure { error ->
            if (loggedOnce.add("set-active-device-error:${error.javaClass.name}")) {
                Log.w(TAG, "EarphoneController.setActiveDevice failed", error)
            }
        }
    }

    private fun createActiveDevice(
        name: String,
        address: String,
        supportType: Map<String, List<Int>>,
    ): Any? = runCatching {
        val activeDeviceClass = findClass(ACTIVE_DEVICE_CLASS)
        val ctor = activeDeviceClass.getDeclaredConstructor(
            String::class.java,
            String::class.java,
            Map::class.java,
        ).apply { isAccessible = true }
        ctor.newInstance(name, address, supportType)
    }.onFailure { error ->
        if (loggedOnce.add("create-active-device-error:${error.javaClass.name}")) {
            Log.w(TAG, "Unable to instantiate ActiveDevice", error)
        }
    }.getOrNull()

    private fun setEarStateMask(controller: Any, mask: Int) {
        runCatching {
            val flow = controller.field("_earState").get(controller) ?: return
            flow.method("setValue", Any::class.java).invoke(flow, mask)
        }.onFailure { error ->
            if (loggedOnce.add("set-ear-state-error:${error.javaClass.name}")) {
                Log.w(TAG, "Unable to update EarphoneController._earState", error)
            }
        }
    }

    private fun notifyCallbacks(
        controller: Any,
        deviceChanged: Boolean = false,
        noiseChanged: Boolean = false,
        spatialChanged: Boolean = false,
    ) {
        val snapshot = snapshotCallbacks(controller)
        snapshot.forEach { callback ->
            if (callback == null) return@forEach
            if (deviceChanged) {
                runCatching { callback.method("onActiveDeviceChanged").invoke(callback) }
            }
            if (spatialChanged) {
                runCatching { callback.method("onSpatialAudioTypeChanged").invoke(callback) }
            }
            if (noiseChanged) {
                runCatching { callback.method("onNoiseReductionTypeChanged").invoke(callback) }
            }
        }
    }

    private fun snapshotCallbacks(controller: Any): List<Any?> {
        repeat(2) {
            try {
                return (controller.field("callbacks").get(controller) as? Set<*>)?.toList().orEmpty()
            } catch (_: ConcurrentModificationException) {
                // Retry once if another SystemUI thread mutates callbacks concurrently.
            } catch (_: Throwable) {
                return emptyList()
            }
        }
        return emptyList()
    }

    private fun activeAddress(active: Any?): String? =
        active?.let { runCatching { it.method("getAddress").invoke(it) as? String }.getOrNull() }

    private fun activeName(active: Any?): String? =
        active?.let { runCatching { it.method("getName").invoke(it) as? String }.getOrNull() }

    private fun Any.field(name: String): Field {
        var type: Class<*>? = javaClass
        while (type != null) {
            runCatching { return type.getDeclaredField(name).apply { isAccessible = true } }
            type = type.superclass
        }
        throw NoSuchFieldException(name)
    }

    private fun Any.method(name: String, vararg parameterTypes: Class<*>): Method {
        var type: Class<*>? = javaClass
        while (type != null) {
            runCatching {
                return type.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
            }
            type = type.superclass
        }
        throw NoSuchMethodException(name)
    }

    private data class ResolvedHuaweiMediaDevice(
        val address: String,
        val displayName: String,
        val route: HuaweiDeviceRoute,
    )
}

internal fun installVolumeDetailMethod(
    controllerClass: Class<*>,
    name: String,
    vararg types: Class<*>,
    install: (Method) -> Unit,
): Result<Unit> = runCatching {
    install(controllerClass.getDeclaredMethod(name, *types).apply { isAccessible = true })
}
