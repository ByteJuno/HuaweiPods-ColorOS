package moe.chenxy.huaweipods.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorOsA2dpRemovalTest {
    private class Service(val result: Boolean?) {
        var receivedStopAudio: Boolean? = null

        fun removeActiveDevice(stopAudio: Boolean): Boolean? {
            receivedStopAudio = stopAudio
            return result
        }
    }

    @Test
    fun speakerHandoffKeepsAudioPlaying() {
        val service = Service(true)
        assertTrue(requestA2dpRemoval(service, suppressNoisyIntent = true))
        assertEquals(false, service.receivedStopAudio)
    }

    @Test
    fun pauseModeStillStopsAudio() {
        val service = Service(true)
        assertTrue(requestA2dpRemoval(service, suppressNoisyIntent = false))
        assertEquals(true, service.receivedStopAudio)
    }

    @Test
    fun negativeAndMissingResultsRequireFallback() {
        assertFalse(requestA2dpRemoval(Service(false), suppressNoisyIntent = true))
        assertFalse(requestA2dpRemoval(Service(null), suppressNoisyIntent = true))
    }
}
