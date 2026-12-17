package moe.chenxy.huaweipods.l2hc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class L2hcAutoSelectPolicyTest {
    @Test
    fun `target codec priority never exceeds system CODEC_PRIORITY_HIGHEST`() {
        assertEquals(L2HC_CODEC_PRIORITY_HIGHEST - 1, l2hcTargetCodecPriority(forAutoSelect = true))
        assertEquals(L2HC_CODEC_PRIORITY_HIGHEST, l2hcTargetCodecPriority(forAutoSelect = false))
        assertTrue(l2hcTargetCodecPriority(forAutoSelect = true) < L2HC_CODEC_PRIORITY_HIGHEST)
        assertTrue(l2hcTargetCodecPriority(forAutoSelect = false) <= L2HC_CODEC_PRIORITY_HIGHEST)
    }

    @Test
    fun `external non-L2HC preference suppresses auto-L2HC per device until L2HC system-default or disconnect`() {
        val policy = L2hcAutoSelectPolicy()
        val addrA = "AA:BB:CC:DD:EE:01"
        val addrB = "AA:BB:CC:DD:EE:02"

        // Manual switch to AAC (codecType = 1) suppresses only that device.
        policy.onExternalCodecPreference(
            address = addrA,
            codecType = 1,
            hasExtendedCodecType = false,
            isL2hc = false,
        )
        assertTrue(policy.isSuppressed(addrA))
        assertTrue(policy.isSuppressed(addrA.lowercase()))
        assertFalse(policy.isSuppressed(addrB))

        // Manual switch back to L2HC clears suppression.
        policy.onExternalCodecPreference(
            address = addrA,
            codecType = L2hcConstants.CODEC_INDEX,
            hasExtendedCodecType = true,
            isL2hc = true,
        )
        assertFalse(policy.isSuppressed(addrA))

        // Manual switch to SBC suppresses again, then System Default clears it.
        policy.onExternalCodecPreference(
            address = addrA,
            codecType = 0,
            hasExtendedCodecType = false,
            isL2hc = false,
        )
        assertTrue(policy.isSuppressed(addrA))
        policy.onExternalCodecPreference(
            address = addrA,
            codecType = L2HC_SOURCE_CODEC_TYPE_INVALID,
            hasExtendedCodecType = false,
            isL2hc = false,
        )
        assertFalse(policy.isSuppressed(addrA))

        // Disconnect and clearAll clean up suppression.
        policy.onExternalCodecPreference(addrA, codecType = 1, hasExtendedCodecType = false, isL2hc = false)
        policy.onExternalCodecPreference(addrB, codecType = 1, hasExtendedCodecType = false, isL2hc = false)
        policy.onDisconnected(addrA.lowercase())
        assertFalse(policy.isSuppressed(addrA))
        assertTrue(policy.isSuppressed(addrB))
        policy.clearAll()
        assertFalse(policy.isSuppressed(addrB))
    }

    @Test
    fun `disabled L2HC skips loading native and Java codec hooks`() {
        assertFalse(shouldLoadL2hcHooks(false))
        assertTrue(shouldLoadL2hcHooks(true))
    }
}
