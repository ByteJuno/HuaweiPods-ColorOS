package moe.chenxy.huaweipods.l2hc

import moe.chenxy.huaweipods.l2hc.HvsRateGuard.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HvsRateGuardTest {
    private val guard = HvsRateGuard().apply { reset("AA") }

    @Test
    fun repeated96kCallbacksDoNotResetTheRetryBudget() {
        for (time in listOf(0L, 1200L, 2400L)) {
            assertTrue(guard.shouldRead("AA", time))
            assertEquals(Action.REQUEST, guard.afterRead("AA", time, canRequest = true))
            assertFalse(guard.observe("AA", 96000))
            assertFalse(guard.shouldRead("AA", time + 1199))
            assertFalse(guard.isConfirmed("AA"))
        }
        assertEquals(Action.EXHAUSTED, guard.afterRead("AA", 3600, canRequest = true))
        assertFalse(guard.shouldRead("AA", 10000))
        // A delayed success is still authoritative after the last verification.
        assertTrue(guard.observe("AA", 48000))
        assertTrue(guard.isConfirmed("aa"))
    }

    @Test
    fun onlyConfirmed48kStopsCorrectionAndRateDriftRearmsIt() {
        assertFalse(guard.observe("AA", 0))
        assertEquals(Action.REQUEST, guard.afterRead("AA", 0, canRequest = true))
        assertTrue(guard.observe("AA", 48000))
        assertFalse(guard.shouldRead("AA", 1200))
        assertEquals(Action.WAIT, guard.afterRead("AA", 1200, canRequest = true))
        assertTrue(guard.observe("AA", 96000))
        assertFalse(guard.isConfirmed("AA"))
        assertTrue(guard.shouldRead("AA", 1200))
    }

    @Test
    fun changingModeOrDeviceAndDisablingInvalidateOldConfirmations() {
        guard.observe("AA", 48000)
        guard.reset("AA")
        assertFalse(guard.isConfirmed("AA"))
        assertTrue(guard.shouldRead("AA", 0))
        guard.reset("BB")
        assertFalse(guard.observe("AA", 48000))
        assertEquals(Action.WAIT, guard.afterRead("AA", 0, canRequest = true))
        assertTrue(guard.observe("BB", 48000))
        guard.reset()
        assertFalse(guard.isConfirmed("BB"))
        assertFalse(guard.shouldRead("BB", 1500))
    }

    @Test
    fun unavailableRouteWaitsWithoutWritingUntilPlaybackResumes() {
        for (time in listOf(0L, 1200L, 2400L)) {
            assertEquals(Action.WAIT, guard.afterRead("AA", time, canRequest = false))
        }
        assertEquals(Action.EXHAUSTED, guard.afterRead("AA", 3600, canRequest = false))
        assertFalse(guard.shouldRead("BB", 5000, playbackStarted = true))
        assertFalse(guard.shouldRead("AA", 5000))
        assertTrue(guard.shouldRead("AA", 5000, playbackStarted = true))
        assertEquals(Action.REQUEST, guard.afterRead("AA", 5000, canRequest = true))
        assertFalse(guard.shouldRead("AA", 5001, playbackStarted = true))
    }

    @Test
    fun newPlaybackChecksPreviouslyConfirmedRateWithoutConstantPolling() {
        guard.observe("AA", 48000)
        assertFalse(guard.shouldRead("AA", 100))
        assertTrue(guard.shouldRead("AA", 200, playbackStarted = true))
        assertFalse(guard.shouldRead("AA", 400))
        assertTrue(guard.observe("AA", 96000))
        assertEquals(Action.REQUEST, guard.afterRead("AA", 400, canRequest = true))
    }
}
