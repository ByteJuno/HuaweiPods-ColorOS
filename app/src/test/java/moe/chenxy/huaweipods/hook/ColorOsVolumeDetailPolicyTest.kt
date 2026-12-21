package moe.chenxy.huaweipods.hook

import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.NoiseControlMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorOsVolumeDetailPolicyTest {
    @Test
    fun `connection recheck and expansion revalidate known modes without duplicate reads`() {
        assertFalse(shouldRefreshVolumeMode(false, true, null, null, 100L))
        assertTrue(shouldRefreshVolumeMode(false, false, null, null, 100L))
        assertTrue(shouldRefreshVolumeMode(true, true, null, 100L, 3_500L))
        assertFalse(shouldRefreshVolumeMode(true, true, null, 3_500L, 3_510L))
        assertFalse(shouldRefreshVolumeMode(true, true, 3_000L, null, 3_500L))
        assertTrue(shouldRefreshVolumeMode(true, true, 3_000L, null, 5_500L))
    }

    @Test
    fun `stale reads revalidate and unconfirmed writes are verified`() {
        assertFalse(shouldRefreshStaleVolumeMode(5_000L, null, null, 6_000L))
        assertTrue(shouldRefreshStaleVolumeMode(1_000L, null, null, 6_100L))
        assertTrue(shouldRefreshStaleVolumeMode(null, null, null, 100L))
        assertFalse(shouldRefreshStaleVolumeMode(1_000L, null, 4_000L, 6_000L))
        assertFalse(shouldRefreshStaleVolumeMode(1_000L, 5_000L, null, 6_000L))
        assertTrue(shouldRefreshStaleVolumeMode(1_000L, 5_000L, null, 7_600L))

        assertFalse(needsWriteVerification(3_000L, 2_000L))
        assertTrue(needsWriteVerification(1_000L, 2_000L))
        assertTrue(needsWriteVerification(null, 2_000L))
    }

    // 17.99.02.1020 has refreshSupportType but no refreshWearState.
    private class Controller17 {
        fun refreshSupportType() = Unit
        fun getNoiseReductionMode(address: String) = address.length
        fun setSpatialAudioType(device: Any, code: Int) = Unit
    }

    @Test
    fun `missing wear hook does not prevent installing support and mode hooks`() {
        val installed = mutableListOf<String>()
        fun install(name: String, vararg types: Class<*>) =
            installVolumeDetailMethod(Controller17::class.java, name, *types) { installed += it.name }
        assertTrue(install("refreshWearState").exceptionOrNull() is NoSuchMethodException)
        install("refreshSupportType")
        install("getNoiseReductionMode", String::class.java)
        install("setSpatialAudioType", Any::class.java, Int::class.javaPrimitiveType!!)
        assertEquals(listOf("refreshSupportType", "getNoiseReductionMode", "setSpatialAudioType"), installed)
    }

    @Test
    fun `7i supports survive reopening and repair missing Melody entries without forcing other models`() {
        val expected = colorOsVolumeSupportMap(HuaweiDeviceRoute.HUAWEI_FREEBUDS7I)
        val support = LinkedHashMap(expected)
        assertFalse(restoreVolumeSupport(support, expected))
        support.remove("noise")
        support.remove("spatial")
        assertTrue(restoreVolumeSupport(support, expected))
        assertEquals(listOf(1, 5, 2), support["noise"])
        assertEquals(listOf(0, 1, 2), support["spatial"])
        assertFalse(restoreVolumeSupport(support, expected))
        restoreVolumeSupport(support, colorOsVolumeSupportMap(HuaweiDeviceRoute.HUAWEI_FREECLIP2))
        assertEquals(setOf("spatial"), support.keys)
    }

    @Test
    fun `unregister preserves managed active device only when callbacks empty and active media matches`() {
        val addr = "AA:BB:CC:DD:EE:FF"
        assertTrue(
            shouldPreserveManagedActiveDeviceOnUnregister(
                callbacksWillBeEmpty = true,
                activeAddress = addr,
                activeMediaHuaweiAddress = "aa:bb:cc:dd:ee:ff",
            ),
        )
        assertFalse(
            shouldPreserveManagedActiveDeviceOnUnregister(
                callbacksWillBeEmpty = false,
                activeAddress = addr,
                activeMediaHuaweiAddress = addr,
            ),
        )
        assertFalse(
            shouldPreserveManagedActiveDeviceOnUnregister(
                callbacksWillBeEmpty = true,
                activeAddress = addr,
                activeMediaHuaweiAddress = null,
            ),
        )
        assertFalse(
            shouldPreserveManagedActiveDeviceOnUnregister(
                callbacksWillBeEmpty = true,
                activeAddress = addr,
                activeMediaHuaweiAddress = "11:22:33:44:55:66",
            ),
        )
        assertFalse(
            shouldPreserveManagedActiveDeviceOnUnregister(
                callbacksWillBeEmpty = true,
                activeAddress = " ",
                activeMediaHuaweiAddress = addr,
            ),
        )
    }

    @Test
    fun `support codes match verified model capabilities`() {
        assertEquals(
            listOf(1, 5, 2),
            colorOsVolumeNoiseSupportCodes(HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5),
        )
        assertEquals(
            listOf(0, 1, 2),
            colorOsVolumeSpatialSupportCodes(HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5),
        )
        assertEquals(
            setOf("noise", "spatial"),
            colorOsVolumeSupportMap(HuaweiDeviceRoute.HUAWEI_FREEBUDS7).keys,
        )
        assertEquals(
            setOf("noise", "spatial"),
            colorOsVolumeSupportMap(HuaweiDeviceRoute.HUAWEI_FREEBUDS7I).keys,
        )
        assertEquals(
            setOf("spatial"),
            colorOsVolumeSupportMap(HuaweiDeviceRoute.HUAWEI_FREECLIP2).keys,
        )
        assertEquals(
            listOf(1, 5),
            colorOsVolumeNoiseSupportCodes(HuaweiDeviceRoute.HUAWEI_FREEBUDS5),
        )
        assertEquals(
            setOf("noise"),
            colorOsVolumeSupportMap(HuaweiDeviceRoute.HUAWEI_FREEBUDS5).keys,
        )
        assertTrue(colorOsVolumeSupportMap(HuaweiDeviceRoute.HUAWEI_FREECLIP).isEmpty())
    }

    @Test
    fun `noise and spatial codes roundtrip cleanly including adaptive fallback`() {
        assertEquals(1, noiseModeToColorOsCode(NoiseControlMode.OFF))
        assertEquals(5, noiseModeToColorOsCode(NoiseControlMode.NOISE_CANCELLATION))
        assertEquals(2, noiseModeToColorOsCode(NoiseControlMode.TRANSPARENCY))
        assertEquals(1, noiseModeToColorOsCode(null))

        assertEquals(NoiseControlMode.OFF, colorOsCodeToNoiseMode(1))
        assertEquals(NoiseControlMode.TRANSPARENCY, colorOsCodeToNoiseMode(2))
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, colorOsCodeToNoiseMode(5))
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, colorOsCodeToNoiseMode(10))
        assertNull(colorOsCodeToNoiseMode(99))

        assertEquals(0, spatialModeToColorOsCode(FreeClip2SpatialAudioMode.OFF))
        assertEquals(1, spatialModeToColorOsCode(FreeClip2SpatialAudioMode.FIXED))
        assertEquals(2, spatialModeToColorOsCode(FreeClip2SpatialAudioMode.HEAD_TRACKING))
        assertEquals(0, spatialModeToColorOsCode(null))

        assertEquals(FreeClip2SpatialAudioMode.OFF, colorOsCodeToSpatialMode(0))
        assertEquals(FreeClip2SpatialAudioMode.FIXED, colorOsCodeToSpatialMode(1))
        assertEquals(FreeClip2SpatialAudioMode.HEAD_TRACKING, colorOsCodeToSpatialMode(2))
        assertNull(colorOsCodeToSpatialMode(-1))
    }

    @Test
    fun `wear state bitmask handles inEar charging and unknown states`() {
        assertEquals(0, colorOsVolumeEarStateMask(true, false, true, false, inEar = false))
        assertEquals(0, colorOsVolumeEarStateMask(true, true, true, true, inEar = null))
        assertEquals(2, colorOsVolumeEarStateMask(true, false, true, true, inEar = null))
        assertEquals(1, colorOsVolumeEarStateMask(true, true, true, false, inEar = null))
        assertEquals(3, colorOsVolumeEarStateMask(true, false, true, false, inEar = true))
        assertEquals(3, colorOsVolumeEarStateMask(null, null, null, null, inEar = null))
    }

    @Test
    fun `state store manages optimistic writes confirmations snapshot and disconnect`() {
        val store = ColorOsVolumeDetailStateStore(optimisticWriteWindowMs = 2_500L)
        val addr = "AA:BB:CC:DD:EE:FF"

        store.onConnected(addr, "FreeBuds Pro 5", HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5)
        store.recordOptimisticAncWrite(addr, null, null, NoiseControlMode.NOISE_CANCELLATION, nowMs = 1_000L)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, store.get(addr)?.ancMode)

        // Cached status inside the optimistic write window must not clobber optimistic UI state.
        val cachedIgnored = store.onAncChanged(
            address = addr,
            displayName = null,
            route = null,
            mode = NoiseControlMode.OFF,
            cached = true,
            nowMs = 2_000L,
        )
        assertFalse(cachedIgnored.ancChanged)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, store.get(addr)?.ancMode)

        // Uncached real confirmation / rejection must roll back immediately.
        val freshRollback = store.onAncChanged(
            address = addr,
            displayName = null,
            route = null,
            mode = NoiseControlMode.TRANSPARENCY,
            cached = false,
            nowMs = 2_200L,
        )
        assertTrue(freshRollback.ancChanged)
        assertEquals(NoiseControlMode.TRANSPARENCY, store.get(addr)?.ancMode)
        assertEquals(2_200L, store.get(addr)?.ancConfirmedAtMs)

        // Spatial update & wear state update.
        val spatialDelta = store.onSpatialChanged(
            addr, null, null, FreeClip2SpatialAudioMode.HEAD_TRACKING, nowMs = 2_300L,
        )
        assertTrue(spatialDelta.spatialChanged)
        assertEquals(FreeClip2SpatialAudioMode.HEAD_TRACKING, store.get(addr)?.spatialMode)
        assertEquals(2_300L, store.get(addr)?.spatialConfirmedAtMs)

        // Cached spatial echo must neither overwrite an optimistic write nor advance confirmation time.
        store.recordOptimisticSpatialWrite(
            addr, null, null, FreeClip2SpatialAudioMode.FIXED, nowMs = 2_400L,
        )
        val cachedSpatial = store.onSpatialChanged(
            addr, null, null, FreeClip2SpatialAudioMode.HEAD_TRACKING, nowMs = 2_500L, cached = true,
        )
        assertFalse(cachedSpatial.spatialChanged)
        assertEquals(FreeClip2SpatialAudioMode.FIXED, store.get(addr)?.spatialMode)
        assertEquals(2_300L, store.get(addr)?.spatialConfirmedAtMs)

        // Real uncached confirmation updates both spatialMode and spatialConfirmedAtMs.
        val confirmedSpatial = store.onSpatialChanged(
            addr, null, null, FreeClip2SpatialAudioMode.OFF, nowMs = 2_600L, cached = false,
        )
        assertTrue(confirmedSpatial.spatialChanged)
        assertEquals(FreeClip2SpatialAudioMode.OFF, store.get(addr)?.spatialMode)
        assertEquals(2_600L, store.get(addr)?.spatialConfirmedAtMs)

        val wearDelta = store.onBattery(
            address = addr,
            displayName = null,
            route = null,
            leftConnected = true,
            leftCharging = true,
            rightConnected = true,
            rightCharging = true,
            inEar = false,
        )
        assertTrue(wearDelta.wearChanged)
        assertEquals(0, store.get(addr)?.earStateMask())

        // Disconnect removes state and blocks stale snapshot resurrection.
        assertTrue(store.onDisconnected(addr))
        assertNull(store.get(addr))
        store.seedSnapshot(
            listOf(ColorOsPodBattery(addr, 90, true, 90, true, 80, true, "FreeBuds Pro 5")),
        ) { _, _ -> HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5 }
        assertNull(store.get(addr))
    }
}
