package moe.chenxy.huaweipods.pods

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearPauseTest {
    private val pause = WearPause("original", 10_000L)

    @Test
    fun resumesOnlyTheOriginalIdlePlayerWithinThirtySeconds() {
        assertTrue(pause.canResume("original", 40_000L, 10_005L, false))
        assertFalse(pause.canResume("original", 40_001L, 10_005L, false))
        assertFalse(pause.canResume("other", 14_000L, 10_005L, false))
        assertFalse(pause.canResume("original", 14_000L, 10_005L, true))
    }

    @Test
    fun rejectsAnEarlierOrUnrelatedManualPause() {
        assertFalse(pause.canResume("original", 14_000L, 9_999L, false))
        assertTrue(pause.canResume("original", 14_000L, 12_000L, false))
        assertFalse(pause.canResume("original", 14_000L, 12_001L, false))
    }
}
