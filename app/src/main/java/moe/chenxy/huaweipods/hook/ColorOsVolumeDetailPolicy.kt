package moe.chenxy.huaweipods.hook

import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.pods.displayName
import moe.chenxy.huaweipods.pods.isSupported
import moe.chenxy.huaweipods.pods.supportsAnc
import moe.chenxy.huaweipods.pods.supportsSpatialAudio
import moe.chenxy.huaweipods.pods.supportsTransparency

internal const val COLOR_OS_NOISE_OFF = 1
internal const val COLOR_OS_NOISE_TRANSPARENCY = 2
internal const val COLOR_OS_NOISE_ANC = 5
internal const val COLOR_OS_NOISE_ADAPTIVE = 10

internal const val COLOR_OS_SPATIAL_OFF = 0
internal const val COLOR_OS_SPATIAL_FIXED = 1
internal const val COLOR_OS_SPATIAL_HEAD_TRACKING = 2

internal const val COLOR_OS_SUPPORT_KEY_NOISE = "noise"
internal const val COLOR_OS_SUPPORT_KEY_SPATIAL = "spatial"

internal fun colorOsVolumeNoiseSupportCodes(route: HuaweiDeviceRoute): List<Int> {
    if (!route.supportsAnc) return emptyList()
    return if (route.supportsTransparency) {
        listOf(COLOR_OS_NOISE_OFF, COLOR_OS_NOISE_ANC, COLOR_OS_NOISE_TRANSPARENCY)
    } else {
        listOf(COLOR_OS_NOISE_OFF, COLOR_OS_NOISE_ANC)
    }
}

internal fun colorOsVolumeSpatialSupportCodes(route: HuaweiDeviceRoute): List<Int> {
    if (!route.supportsSpatialAudio) return emptyList()
    return listOf(COLOR_OS_SPATIAL_OFF, COLOR_OS_SPATIAL_FIXED, COLOR_OS_SPATIAL_HEAD_TRACKING)
}

internal fun colorOsVolumeSupportMap(route: HuaweiDeviceRoute): LinkedHashMap<String, List<Int>> =
    linkedMapOf<String, List<Int>>().apply {
        val noiseCodes = colorOsVolumeNoiseSupportCodes(route)
        if (noiseCodes.size > 1) put(COLOR_OS_SUPPORT_KEY_NOISE, noiseCodes)
        val spatialCodes = colorOsVolumeSpatialSupportCodes(route)
        if (spatialCodes.size > 1) put(COLOR_OS_SUPPORT_KEY_SPATIAL, spatialCodes)
    }

/** Repair the two managed keys in place: never expose a temporarily empty map to isAvailable(). */
internal fun restoreVolumeSupport(
    current: MutableMap<String, List<Int>>,
    expected: Map<String, List<Int>>,
): Boolean {
    var changed = false
    for (key in listOf(COLOR_OS_SUPPORT_KEY_NOISE, COLOR_OS_SUPPORT_KEY_SPATIAL)) {
        val codes = expected[key]
        if (current[key] == codes) continue
        if (codes == null) current.remove(key) else current[key] = codes
        changed = true
    }
    return changed
}

/**
 * Determines whether `EarphoneController.unregisterCallback` should keep `activeDevice`
 * instead of clearing it to `null` when the last tile callback unregisters on dialog dismiss.
 */
internal fun shouldPreserveManagedActiveDeviceOnUnregister(
    callbacksWillBeEmpty: Boolean,
    activeAddress: String?,
    activeMediaHuaweiAddress: String?,
): Boolean =
    callbacksWillBeEmpty &&
        !activeAddress.isNullOrBlank() &&
        !activeMediaHuaweiAddress.isNullOrBlank() &&
        activeAddress.equals(activeMediaHuaweiAddress, ignoreCase = true)

internal fun noiseModeToColorOsCode(mode: NoiseControlMode?): Int = when (mode) {
    NoiseControlMode.NOISE_CANCELLATION -> COLOR_OS_NOISE_ANC
    NoiseControlMode.TRANSPARENCY -> COLOR_OS_NOISE_TRANSPARENCY
    else -> COLOR_OS_NOISE_OFF
}

internal fun colorOsCodeToNoiseMode(code: Int): NoiseControlMode? = when (code) {
    COLOR_OS_NOISE_OFF -> NoiseControlMode.OFF
    COLOR_OS_NOISE_TRANSPARENCY -> NoiseControlMode.TRANSPARENCY
    COLOR_OS_NOISE_ANC, COLOR_OS_NOISE_ADAPTIVE -> NoiseControlMode.NOISE_CANCELLATION
    else -> null
}

internal fun spatialModeToColorOsCode(mode: FreeClip2SpatialAudioMode?): Int = when (mode) {
    FreeClip2SpatialAudioMode.FIXED -> COLOR_OS_SPATIAL_FIXED
    FreeClip2SpatialAudioMode.HEAD_TRACKING -> COLOR_OS_SPATIAL_HEAD_TRACKING
    else -> COLOR_OS_SPATIAL_OFF
}

internal fun colorOsCodeToSpatialMode(code: Int): FreeClip2SpatialAudioMode? = when (code) {
    COLOR_OS_SPATIAL_OFF -> FreeClip2SpatialAudioMode.OFF
    COLOR_OS_SPATIAL_FIXED -> FreeClip2SpatialAudioMode.FIXED
    COLOR_OS_SPATIAL_HEAD_TRACKING -> FreeClip2SpatialAudioMode.HEAD_TRACKING
    else -> null
}

/**
 * Computes ColorOS `EarphoneController.earState` bitmask (`2` = left worn, `1` = right worn).
 *
 * `NoiseReductionDetailTile.isAvailable()` hides the tile whenever `earState == 0`.
 * When earbud connection/charging states have not arrived yet, default to `3` (active headset)
 * unless `inEar == false` or both connected earbuds are charging inside the case.
 */
internal fun colorOsVolumeEarStateMask(
    leftConnected: Boolean?,
    leftCharging: Boolean?,
    rightConnected: Boolean?,
    rightCharging: Boolean?,
    inEar: Boolean?,
): Int {
    if (inEar == false) return 0
    if (leftConnected != true && rightConnected != true) return 3
    val leftOutOfCase = if (leftConnected == true && leftCharging != true) 2 else 0
    val rightOutOfCase = if (rightConnected == true && rightCharging != true) 1 else 0
    return leftOutOfCase or rightOutOfCase
}

internal data class ColorOsVolumeDetailDeviceState(
    val address: String,
    val displayName: String,
    val route: HuaweiDeviceRoute,
    val ancMode: NoiseControlMode? = null,
    val spatialMode: FreeClip2SpatialAudioMode? = null,
    val leftConnected: Boolean? = null,
    val leftCharging: Boolean? = null,
    val rightConnected: Boolean? = null,
    val rightCharging: Boolean? = null,
    val inEar: Boolean? = null,
    val lastAncWriteMs: Long? = null,
    val lastSpatialWriteMs: Long? = null,
    /** 最近一次真机回读/写入确认的本地时间（乐观写入不算）。 */
    val ancConfirmedAtMs: Long? = null,
    val spatialConfirmedAtMs: Long? = null,
) {
    fun earStateMask(): Int = colorOsVolumeEarStateMask(
        leftConnected = leftConnected,
        leftCharging = leftCharging,
        rightConnected = rightConnected,
        rightCharging = rightCharging,
        inEar = inEar,
    )
}

internal data class ColorOsVolumeDetailDelta(
    val deviceChanged: Boolean = false,
    val ancChanged: Boolean = false,
    val spatialChanged: Boolean = false,
    val wearChanged: Boolean = false,
)

internal fun shouldRefreshVolumeMode(
    revalidate: Boolean,
    known: Boolean,
    lastWriteMs: Long?,
    lastRequestMs: Long?,
    nowMs: Long,
): Boolean {
    if (known && !revalidate) return false
    if (lastWriteMs != null && nowMs - lastWriteMs < ColorOsVolumeDetailStateStore.DEFAULT_OPTIMISTIC_WRITE_WINDOW_MS) {
        return false
    }
    return lastRequestMs == null || nowMs - lastRequestMs >= 3_000L
}

/**
 * 读取路径的新鲜度判定：显示值太旧且近期没查过才补发查询。
 * 乐观写入窗口内不查，避免把用户刚选的目标盖回旧值。
 */
internal fun shouldRefreshStaleVolumeMode(
    confirmedAtMs: Long?,
    lastWriteMs: Long?,
    lastRequestMs: Long?,
    nowMs: Long,
    freshForMs: Long = 5_000L,
): Boolean {
    if (lastWriteMs != null && nowMs - lastWriteMs < ColorOsVolumeDetailStateStore.DEFAULT_OPTIMISTIC_WRITE_WINDOW_MS) {
        return false
    }
    if (confirmedAtMs != null && nowMs - confirmedAtMs < freshForMs) return false
    return lastRequestMs == null || nowMs - lastRequestMs >= 3_000L
}

/** 写入后是否还没收到任何一次回读确认。 */
internal fun needsWriteVerification(confirmedAtMs: Long?, writeRequestedAtMs: Long): Boolean =
    confirmedAtMs == null || confirmedAtMs < writeRequestedAtMs

internal class ColorOsVolumeDetailStateStore(
    private val optimisticWriteWindowMs: Long = DEFAULT_OPTIMISTIC_WRITE_WINDOW_MS,
) {
    private val states = linkedMapOf<String, ColorOsVolumeDetailDeviceState>()
    private val disconnectedAddresses = mutableSetOf<String>()

    @Synchronized
    fun get(address: String?): ColorOsVolumeDetailDeviceState? {
        val key = normalizeAddress(address) ?: return null
        return states[key]
    }

    @Synchronized
    fun activeManagedAddresses(): Set<String> = states.keys.toSet()

    @Synchronized
    fun isDisconnected(address: String): Boolean {
        val key = normalizeAddress(address) ?: return false
        return key in disconnectedAddresses
    }

    @Synchronized
    fun seedSnapshot(
        pods: List<ColorOsPodBattery>,
        routeResolver: (String, String?) -> HuaweiDeviceRoute,
    ) {
        pods.forEach { pod ->
            val key = normalizeAddress(pod.address) ?: return@forEach
            if (key in disconnectedAddresses || key in states) return@forEach
            val route = routeResolver(key, pod.name)
            if (!route.isSupported) return@forEach
            states[key] = ColorOsVolumeDetailDeviceState(
                address = key,
                displayName = pod.name?.takeIf(String::isNotBlank) ?: route.displayName,
                route = route,
                leftConnected = pod.leftConnected,
                rightConnected = pod.rightConnected,
            )
        }
    }

    @Synchronized
    fun onConnected(
        address: String,
        displayName: String?,
        route: HuaweiDeviceRoute,
    ): ColorOsVolumeDetailDelta {
        val key = normalizeAddress(address) ?: return ColorOsVolumeDetailDelta()
        if (!route.isSupported) return ColorOsVolumeDetailDelta()
        disconnectedAddresses.remove(key)
        val existing = states[key]
        val resolvedName = displayName?.takeIf(String::isNotBlank)
            ?: existing?.displayName
            ?: route.displayName
        val updated = existing?.copy(displayName = resolvedName, route = route)
            ?: ColorOsVolumeDetailDeviceState(
                address = key,
                displayName = resolvedName,
                route = route,
            )
        states[key] = updated
        val changed = existing == null ||
            existing.displayName != updated.displayName ||
            existing.route != updated.route
        return ColorOsVolumeDetailDelta(deviceChanged = changed)
    }

    @Synchronized
    fun onBattery(
        address: String,
        displayName: String?,
        route: HuaweiDeviceRoute?,
        leftConnected: Boolean,
        leftCharging: Boolean,
        rightConnected: Boolean,
        rightCharging: Boolean,
        inEar: Boolean?,
    ): ColorOsVolumeDetailDelta {
        val key = normalizeAddress(address) ?: return ColorOsVolumeDetailDelta()
        disconnectedAddresses.remove(key)
        val existing = states[key]
        val resolvedRoute = route?.takeIf { it.isSupported } ?: existing?.route ?: return ColorOsVolumeDetailDelta()
        val resolvedName = displayName?.takeIf(String::isNotBlank)
            ?: existing?.displayName
            ?: resolvedRoute.displayName
        val updated = (existing ?: ColorOsVolumeDetailDeviceState(key, resolvedName, resolvedRoute)).copy(
            displayName = resolvedName,
            route = resolvedRoute,
            leftConnected = leftConnected,
            leftCharging = leftCharging,
            rightConnected = rightConnected,
            rightCharging = rightCharging,
            inEar = inEar ?: existing?.inEar,
        )
        states[key] = updated
        return ColorOsVolumeDetailDelta(
            deviceChanged = existing == null ||
                existing.displayName != updated.displayName ||
                existing.route != updated.route,
            wearChanged = existing == null || existing.earStateMask() != updated.earStateMask(),
        )
    }

    @Synchronized
    fun onAncChanged(
        address: String,
        displayName: String?,
        route: HuaweiDeviceRoute?,
        mode: NoiseControlMode,
        cached: Boolean,
        nowMs: Long,
    ): ColorOsVolumeDetailDelta {
        if (!mode.let { it == NoiseControlMode.OFF || it == NoiseControlMode.NOISE_CANCELLATION || it == NoiseControlMode.TRANSPARENCY }) {
            return ColorOsVolumeDetailDelta()
        }
        val key = normalizeAddress(address) ?: return ColorOsVolumeDetailDelta()
        disconnectedAddresses.remove(key)
        val existing = states[key]
        val resolvedRoute = route?.takeIf { it.isSupported } ?: existing?.route ?: return ColorOsVolumeDetailDelta()
        if (cached && existing?.lastAncWriteMs != null &&
            nowMs - existing.lastAncWriteMs in 0 until optimisticWriteWindowMs
        ) {
            return ColorOsVolumeDetailDelta()
        }
        val resolvedName = displayName?.takeIf(String::isNotBlank)
            ?: existing?.displayName
            ?: resolvedRoute.displayName
        val updated = (existing ?: ColorOsVolumeDetailDeviceState(key, resolvedName, resolvedRoute)).copy(
            displayName = resolvedName,
            route = resolvedRoute,
            ancMode = mode,
            lastAncWriteMs = if (cached) existing?.lastAncWriteMs else null,
            ancConfirmedAtMs = if (cached) existing?.ancConfirmedAtMs else nowMs,
        )
        states[key] = updated
        return ColorOsVolumeDetailDelta(
            deviceChanged = existing == null ||
                existing.displayName != updated.displayName ||
                existing.route != updated.route,
            ancChanged = existing?.ancMode != mode,
        )
    }

    @Synchronized
    fun onSpatialChanged(
        address: String,
        displayName: String?,
        route: HuaweiDeviceRoute?,
        mode: FreeClip2SpatialAudioMode,
        nowMs: Long,
        cached: Boolean = false,
    ): ColorOsVolumeDetailDelta {
        val key = normalizeAddress(address) ?: return ColorOsVolumeDetailDelta()
        disconnectedAddresses.remove(key)
        val existing = states[key]
        val resolvedRoute = route?.takeIf { it.isSupported } ?: existing?.route ?: return ColorOsVolumeDetailDelta()
        if (cached && existing?.lastSpatialWriteMs != null &&
            nowMs - existing.lastSpatialWriteMs in 0 until optimisticWriteWindowMs
        ) {
            return ColorOsVolumeDetailDelta()
        }
        val resolvedName = displayName?.takeIf(String::isNotBlank)
            ?: existing?.displayName
            ?: resolvedRoute.displayName
        val updated = (existing ?: ColorOsVolumeDetailDeviceState(key, resolvedName, resolvedRoute)).copy(
            displayName = resolvedName,
            route = resolvedRoute,
            spatialMode = mode,
            lastSpatialWriteMs = if (cached) existing?.lastSpatialWriteMs else null,
            spatialConfirmedAtMs = if (cached) existing?.spatialConfirmedAtMs else nowMs,
        )
        states[key] = updated
        return ColorOsVolumeDetailDelta(
            deviceChanged = existing == null ||
                existing.displayName != updated.displayName ||
                existing.route != updated.route,
            spatialChanged = existing?.spatialMode != mode,
        )
    }

    @Synchronized
    fun recordOptimisticAncWrite(
        address: String,
        displayName: String?,
        route: HuaweiDeviceRoute?,
        mode: NoiseControlMode,
        nowMs: Long,
    ): ColorOsVolumeDetailDelta {
        val key = normalizeAddress(address) ?: return ColorOsVolumeDetailDelta()
        disconnectedAddresses.remove(key)
        val existing = states[key]
        val resolvedRoute = route?.takeIf { it.isSupported } ?: existing?.route ?: return ColorOsVolumeDetailDelta()
        val resolvedName = displayName?.takeIf(String::isNotBlank)
            ?: existing?.displayName
            ?: resolvedRoute.displayName
        val updated = (existing ?: ColorOsVolumeDetailDeviceState(key, resolvedName, resolvedRoute)).copy(
            displayName = resolvedName,
            route = resolvedRoute,
            ancMode = mode,
            lastAncWriteMs = nowMs,
        )
        states[key] = updated
        return ColorOsVolumeDetailDelta(ancChanged = existing?.ancMode != mode)
    }

    @Synchronized
    fun recordOptimisticSpatialWrite(
        address: String,
        displayName: String?,
        route: HuaweiDeviceRoute?,
        mode: FreeClip2SpatialAudioMode,
        nowMs: Long,
    ): ColorOsVolumeDetailDelta {
        val key = normalizeAddress(address) ?: return ColorOsVolumeDetailDelta()
        disconnectedAddresses.remove(key)
        val existing = states[key]
        val resolvedRoute = route?.takeIf { it.isSupported } ?: existing?.route ?: return ColorOsVolumeDetailDelta()
        val resolvedName = displayName?.takeIf(String::isNotBlank)
            ?: existing?.displayName
            ?: resolvedRoute.displayName
        val updated = (existing ?: ColorOsVolumeDetailDeviceState(key, resolvedName, resolvedRoute)).copy(
            displayName = resolvedName,
            route = resolvedRoute,
            spatialMode = mode,
            lastSpatialWriteMs = nowMs,
        )
        states[key] = updated
        return ColorOsVolumeDetailDelta(spatialChanged = existing?.spatialMode != mode)
    }

    @Synchronized
    fun onDisconnected(address: String?): Boolean {
        val key = normalizeAddress(address)
        if (key == null) {
            val hadAny = states.isNotEmpty()
            states.clear()
            return hadAny
        }
        disconnectedAddresses += key
        return states.remove(key) != null
    }

    @Synchronized
    fun clear() {
        states.clear()
        disconnectedAddresses.clear()
    }

    private fun normalizeAddress(address: String?): String? =
        address?.trim()?.takeIf(String::isNotBlank)?.uppercase()

    companion object {
        const val DEFAULT_OPTIMISTIC_WRITE_WINDOW_MS = 2_500L
    }
}
