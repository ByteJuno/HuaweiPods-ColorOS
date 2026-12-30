package moe.chenxy.huaweipods.l2hc

/** Driven by the existing HVS playback monitor. A write never confirms the link rate. */
internal class HvsRateGuard {
    private var target: String? = null
    private var confirmed = false
    private var attempts = 0
    private var nextCheckMs = 0L

    @Synchronized
    fun reset(address: String? = null) {
        target = address
        confirmed = false
        attempts = 0
        nextCheckMs = 0L
    }

    @Synchronized
    fun isConfirmed(address: String?): Boolean = confirmed && target.equals(address, ignoreCase = true)

    @Synchronized
    fun observe(address: String, rateHz: Int): Boolean {
        if (!target.equals(address, ignoreCase = true)) return false
        val ready = rateHz == L2hcConstants.SAMPLE_RATE_48K
        if (ready == confirmed) return false
        confirmed = ready
        attempts = 0
        nextCheckMs = 0L
        return true
    }

    @Synchronized
    fun shouldRead(address: String, nowMs: Long, playbackStarted: Boolean = false): Boolean {
        if (!target.equals(address, ignoreCase = true)) return false
        // Playback may have resumed at a different rate without a codec callback.
        if (confirmed) return playbackStarted
        if (playbackStarted && nextCheckMs == Long.MAX_VALUE) reset(address)
        return nowMs >= nextCheckMs
    }

    enum class Action { REQUEST, WAIT, EXHAUSTED }

    @Synchronized
    fun afterRead(address: String, nowMs: Long, canRequest: Boolean): Action {
        if (!shouldRead(address, nowMs)) return Action.WAIT
        if (attempts >= MAX_ATTEMPTS) {
            nextCheckMs = Long.MAX_VALUE
            return Action.EXHAUSTED
        }
        nextCheckMs = nowMs + CHECK_INTERVAL_MS
        attempts++
        return if (canRequest) Action.REQUEST else Action.WAIT
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val CHECK_INTERVAL_MS = 1_200L
    }
}
