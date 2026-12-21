package moe.chenxy.huaweipods.config

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.HuaweiPodsApp
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.hook.ColorOsWidgetIconSpec
import moe.chenxy.huaweipods.pods.HuaweiDeviceInfoRoutePolicy
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.smartaudio.OfficialImageIdentityBridge
import moe.chenxy.huaweipods.smartaudio.OfficialPodAnimationCache
import moe.chenxy.huaweipods.smartaudio.SmartAudioImageCache
import moe.chenxy.huaweipods.smartaudio.SmartAudioResourceIdentityPolicy
import moe.chenxy.huaweipods.utils.PodImageLoader
import java.io.File

class PodImageProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") throw SecurityException("Pod images are read-only")
        val context = context ?: return null
        val callingPackages = resolveCallingPackages(context)
        if (uri.pathSegments.firstOrNull() == "device") {
            if (!PodImageProviderAccessPolicy.mayOpenPresentationImage(callingPackages, isSystemCaller(context))) {
                throw SecurityException("Caller is not permitted to open HuaweiPods presentation image")
            }
            val request = PodPresentationImagePolicy.parse(uri.pathSegments) ?: return null
            return presentationImage(context, request)?.let {
                ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY)
            }
        }
        if (uri.pathSegments.firstOrNull() == "animation") {
            if (!PodImageProviderAccessPolicy.mayOpenImage(callingPackages)) {
                throw SecurityException("Caller is not an active HuaweiPods animation scope")
            }
            val segments = uri.pathSegments
            if (segments.size != 4) return null
            val file = OfficialPodAnimationCache.openVerifiedVideoFile(
                context = context,
                modelId = segments[1],
                subModelId = segments[2],
                slot = segments[3],
            ) ?: return null
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        if (!PodImageProviderAccessPolicy.mayOpenImage(callingPackages)) {
            throw SecurityException("Caller is not an active HuaweiPods image scope")
        }
        val fileName = uri.lastPathSegment ?: return null
        val prefs = context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
        val allowedNames = PodImagePrefs.load(prefs).flatMap { earphone ->
            PodImageResource.entries.mapNotNull { resource ->
                earphone.imagePath(resource)?.let { File(it).name }
            } + PodImageResource.entries.mapNotNull { resource ->
                earphone.cloudImagePath(resource)?.let { File(it).name }
            }
        }.toSet()
        if (fileName !in allowedNames) return null
        val dir = PodImagePrefs.imageDir(context)
        val file = File(dir, fileName).canonicalFile
        if (!file.path.startsWith(dir.canonicalPath) || !file.isFile) return null
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** Use the same exact device and priority as the app; a host cannot select an arbitrary file. */
    private fun presentationImage(context: Context, request: PodPresentationImagePolicy.Request): File? {
        val prefs = context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
        val record = PodImagePrefs.find(prefs, request.address)
        val imageDir = PodImagePrefs.imageDir(context).canonicalFile
        PodPresentationImagePolicy.candidatePaths(request, record).forEach { path ->
            val image = File(imageDir, File(path).name).canonicalFile
            if (image.parentFile == imageDir && image.isFile) return image
        }
        // Copy only the known drawable's bytes, never its APK file descriptor/offset.
        return synchronized(presentationImageLock) {
            val directory = File(context.cacheDir, "device_space_images").apply { mkdirs() }
            val image = File(directory, "${request.route.name}.img")
            if (!image.isFile || image.lastModified() < BuildConfig.BUILD_TIMESTAMP) {
                val temporary = File.createTempFile("image-", ".tmp", directory)
                try {
                    val drawable = PodImageLoader.modelFallbackResId(
                        request.route, PodImageResource.BOX, R.drawable.img_box,
                    )
                    context.resources.openRawResource(drawable).use { input ->
                        temporary.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (!temporary.renameTo(image)) return@synchronized null
                } finally {
                    temporary.delete()
                }
            }
            image
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == PROVIDER_METHOD_RESOLVE_ANIMATION) {
            return resolveAnimation(extras)
        }
        if (method != SmartAudioImageCache.PROVIDER_METHOD_RECORD_IDENTITY) {
            return super.call(method, arg, extras)
        }
        val context = context ?: return Bundle().apply { putBoolean("accepted", false) }
        if (!PodImageProviderAccessPolicy.maySubmitOfficialImageIdentity(resolveCallingPackage(context))) {
            return Bundle().apply { putBoolean("accepted", false) }
        }
        val identity = SmartAudioResourceIdentityPolicy.normalize(
            address = extras?.getString(SmartAudioImageCache.EXTRA_ADDRESS),
            modelId = extras?.getString(SmartAudioImageCache.EXTRA_MODEL_ID),
            subModelId = extras?.getString(SmartAudioImageCache.EXTRA_SUB_MODEL_ID),
        )
        val prefs = context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
        val verifiedRoute = identity?.modelId?.let(HuaweiDeviceInfoRoutePolicy::routeForModelId)
        val identityVerified = identity != null && verifiedRoute != null
        val routeBound = if (identity != null && verifiedRoute != null) {
            runCatching {
                DeviceRoutePrefs.bindIfAbsent(
                    prefs = prefs,
                    service = HuaweiPodsApp.xposedService,
                    address = identity.address,
                    route = verifiedRoute,
                ) && DeviceRoutePrefs.find(prefs, identity.address) == verifiedRoute
            }.getOrDefault(false)
        } else {
            false
        }
        val imageScheduled = identity?.let { confirmedIdentity ->
            runCatching { SmartAudioImageCache.request(context, confirmedIdentity) }
                .getOrDefault(false)
        } == true
        return Bundle().apply {
            // 保留旧调用方语义：accepted 只表示图片任务已就绪或已调度。
            putBoolean("accepted", imageScheduled)
            putBoolean(OfficialImageIdentityBridge.RESULT_IDENTITY_VERIFIED, identityVerified)
            putBoolean(OfficialImageIdentityBridge.RESULT_ROUTE_BOUND, routeBound)
            putBoolean(OfficialImageIdentityBridge.RESULT_IMAGE_SCHEDULED, imageScheduled)
        }
    }

    private fun resolveAnimation(extras: Bundle?): Bundle {
        val unavailable = Bundle().apply { putBoolean(RESULT_ANIMATION_READY, false) }
        val context = context ?: return unavailable
        if (!PodImageProviderAccessPolicy.mayOpenImage(resolveCallingPackages(context))) {
            return unavailable
        }
        val address = extras?.getString(EXTRA_ADDRESS)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return unavailable
        val routeName = extras.getString(EXTRA_ROUTE)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return unavailable
        val route = runCatching { HuaweiDeviceRoute.valueOf(routeName) }.getOrNull()
            ?.takeIf { it != HuaweiDeviceRoute.UNSUPPORTED }
            ?: return unavailable
        val dark = extras.getBoolean(EXTRA_DARK, false)
        val prefs = context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
        if (!PodImagePrefs.find(prefs, address)?.boxImagePath.isNullOrBlank()) {
            return unavailable
        }
        val identity = OfficialPodAnimationCache.resolveIdentityForRoute(prefs, address, route)
            ?: return unavailable
        if (!OfficialPodAnimationCache.isReady(context, identity)) {
            runCatching { SmartAudioImageCache.request(context, identity) }
        }
        val descriptor = OfficialPodAnimationCache.loadDescriptor(context, identity, dark)
            ?: return unavailable
        fun animationUri(slot: String): String = Uri.Builder()
            .scheme("content")
            .authority(PodImagePrefs.AUTHORITY)
            .appendPath("animation")
            .appendPath(descriptor.modelId)
            .appendPath(descriptor.subModelId)
            .appendPath(slot)
            .build()
            .toString()
        val sessionKey = "${descriptor.modelId}_${descriptor.subModelId}_${descriptor.openingSlot}_${descriptor.loopSlot.orEmpty()}_$dark"
        return Bundle().apply {
            putBoolean(RESULT_ANIMATION_READY, true)
            putString(RESULT_SESSION_KEY, sessionKey)
            putString(RESULT_OPENING_URI, animationUri(descriptor.openingSlot))
            descriptor.loopSlot?.let { putString(RESULT_LOOP_URI, animationUri(it)) }
            putBoolean(RESULT_TRANSPARENT, descriptor.transparent)
            putFloat(RESULT_BOUNDS_LEFT, descriptor.contentBounds.left)
            putFloat(RESULT_BOUNDS_TOP, descriptor.contentBounds.top)
            putFloat(RESULT_BOUNDS_RIGHT, descriptor.contentBounds.right)
            putFloat(RESULT_BOUNDS_BOTTOM, descriptor.contentBounds.bottom)
        }
    }

    override fun getType(uri: Uri): String {
        val context = context ?: return "image/*"
        if (uri.pathSegments.firstOrNull() == "animation") {
            val segments = uri.pathSegments
            if (segments.size == 4) {
                val callingPackages = resolveCallingPackages(context)
                if (PodImageProviderAccessPolicy.mayOpenImage(callingPackages) &&
                    OfficialPodAnimationCache.openVerifiedVideoFile(
                        context = context,
                        modelId = segments[1],
                        subModelId = segments[2],
                        slot = segments[3],
                    ) != null
                ) {
                    return "video/mp4"
                }
            }
            return "application/octet-stream"
        }
        if (uri.pathSegments.firstOrNull() == "device") {
            val callingPackages = resolveCallingPackages(context)
            if (!PodImageProviderAccessPolicy.mayOpenPresentationImage(callingPackages, isSystemCaller(context))) {
                return "image/png"
            }
            val request = PodPresentationImagePolicy.parse(uri.pathSegments) ?: return "image/png"
            val file = presentationImage(context, request) ?: return "image/png"
            return runCatching {
                val header = ByteArray(12)
                val read = file.inputStream().use { it.read(header) }
                ColorOsWidgetIconSpec.detectImageMimeType(header, read)
            }.getOrDefault("image/png")
        }
        return "image/*"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private fun resolveCallingPackage(context: Context): String? =
        runCatching { callingPackage }.getOrNull() ?: context.packageManager
            .getPackagesForUid(android.os.Binder.getCallingUid())
            ?.singleOrNull()

    private fun resolveCallingPackages(context: Context): Set<String> = buildSet {
        runCatching { callingPackage }.getOrNull()?.let(::add)
        context.packageManager.getPackagesForUid(Binder.getCallingUid())
            ?.forEach(::add)
    }

    private fun isSystemCaller(context: Context): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.SYSTEM_UID || uid == Process.myUid()) return true
        val packages = context.packageManager.getPackagesForUid(uid) ?: return false
        return packages.any { pkg ->
            runCatching {
                val flags = context.packageManager.getApplicationInfo(pkg, 0).flags
                (flags and ApplicationInfo.FLAG_SYSTEM) != 0
            }.getOrDefault(false)
        }
    }

    companion object {
        private val presentationImageLock = Any()
        const val PROVIDER_METHOD_RESOLVE_ANIMATION = "resolve_pod_animation"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_ROUTE = "route"
        const val EXTRA_DARK = "dark"
        const val RESULT_ANIMATION_READY = "ready"
        const val RESULT_SESSION_KEY = "session_key"
        const val RESULT_OPENING_URI = "opening_uri"
        const val RESULT_LOOP_URI = "loop_uri"
        const val RESULT_TRANSPARENT = "transparent"
        const val RESULT_BOUNDS_LEFT = "bounds_left"
        const val RESULT_BOUNDS_TOP = "bounds_top"
        const val RESULT_BOUNDS_RIGHT = "bounds_right"
        const val RESULT_BOUNDS_BOTTOM = "bounds_bottom"
    }
}
