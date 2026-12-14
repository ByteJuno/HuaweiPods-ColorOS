package moe.chenxy.huaweipods.config

import moe.chenxy.huaweipods.config.ConfigManager.normalizedL2hcBitrateKbps
import moe.chenxy.huaweipods.l2hc.L2hcConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigL2hcPolicyTest {
    @Test
    fun appConfigDefaultsEnableL2hcAdaptive48k() {
        val defaults = AppConfig()
        assertTrue(defaults.l2hcEnabled)
        assertEquals(L2hcConstants.BITRATE_ADAPTIVE, defaults.l2hcBitrateKbps)
        assertFalse(defaults.l2hcSampleRate96k)
    }

    @Test
    fun normalizedL2hcBitrateAcceptsValidTiersAndFallsBackOnUnknown() {
        assertEquals(L2hcConstants.BITRATE_ADAPTIVE, 0.normalizedL2hcBitrateKbps())
        assertEquals(L2hcConstants.BITRATE_320, 320.normalizedL2hcBitrateKbps())
        assertEquals(L2hcConstants.BITRATE_640, 640.normalizedL2hcBitrateKbps())
        assertEquals(L2hcConstants.BITRATE_960, 960.normalizedL2hcBitrateKbps())
        assertEquals(L2hcConstants.BITRATE_ADAPTIVE, (-1).normalizedL2hcBitrateKbps())
        assertEquals(L2hcConstants.BITRATE_ADAPTIVE, 192.normalizedL2hcBitrateKbps())
        assertEquals(L2hcConstants.BITRATE_ADAPTIVE, 9999.normalizedL2hcBitrateKbps())
    }
}
