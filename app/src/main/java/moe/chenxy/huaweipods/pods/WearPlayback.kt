package moe.chenxy.huaweipods.pods

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.util.Log

internal class WearPause<T>(val token: T, private val pausedAt: Long) {
    fun isRecent(now: Long) = now - pausedAt in 0L..30_000L

    fun canResume(current: T, now: Long, lastUpdate: Long, playing: Boolean): Boolean =
        token == current && !playing && isRecent(now) && lastUpdate <= now &&
            lastUpdate - pausedAt in 0L..2_000L
}

/** Uses the existing ColorOS wear poll and routes. Never send a global PLAY key. */
internal class WearPlayback {
    private val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
    @Volatile private var pending: WearPause<MediaSession.Token>? = null

    fun clear() { pending = null }

    fun waiting() = pending?.isRecent(SystemClock.elapsedRealtime()) == true

    private fun AudioManager.outputsTo(address: String): Boolean = mode == AudioManager.MODE_NORMAL &&
        getAudioDevicesForAttributes(media).singleOrNull()?.let {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && address.equals(it.address, true)
        } == true

    private fun MediaController.local() =
        playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL

    fun pause(context: Context, address: String) {
        clear()
        runCatching {
            val audio = context.getSystemService(AudioManager::class.java) ?: return
            if (!audio.isMusicActive || !audio.outputsTo(address)) return
            val player = context.getSystemService(MediaSessionManager::class.java)?.getActiveSessions(null)
                ?.singleOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: return
            if (!player.local()) return
            val request = WearPause(player.sessionToken, SystemClock.elapsedRealtime())
            player.transportControls.pause()
            pending = request
        }.onFailure { Log.w("HuaweiPods-Wear", "Cannot pause media session", it) }
    }

    fun resumeAction(context: Context, address: String): Runnable? {
        val request = pending ?: return null
        return Runnable {
            if (pending !== request) return@Runnable
            clear()
            runCatching {
                val audio = context.getSystemService(AudioManager::class.java) ?: return@Runnable
                if (!audio.outputsTo(address)) return@Runnable
                val player = context.getSystemService(MediaSessionManager::class.java)?.getActiveSessions(null)
                    ?.firstOrNull() ?: return@Runnable
                val state = player.playbackState ?: return@Runnable
                if (player.local() && state.state == PlaybackState.STATE_PAUSED &&
                    request.canResume(player.sessionToken, SystemClock.elapsedRealtime(),
                        state.lastPositionUpdateTime, audio.isMusicActive)
                ) player.transportControls.play()
            }.onFailure { Log.w("HuaweiPods-Wear", "Cannot resume media session", it) }
        }
    }
}
