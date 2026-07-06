package com.flacsync.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.flacsync.core.SyncScheduler
import java.io.File

/**
 * Wraps Media3 ExoPlayer with schedule-at-master-time semantics and a drift
 * correction loop. FLAC decoding is handled by the platform's built-in
 * extractor/decoder via ExoPlayer.
 *
 * All methods must be called on the main thread.
 */
class PlayerEngine(
    context: Context,
    /** Monotonic microseconds, same time base the sync session uses. */
    private val nowMicros: () -> Long = { SystemClock.elapsedRealtimeNanos() / 1000 },
) {
    interface Listener {
        fun onPlaybackTick(positionMs: Long, durationMs: Long, isPlaying: Boolean, lastDriftMs: Long)
        fun onTrackEnded()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val player: ExoPlayer = ExoPlayer.Builder(context)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .build()
        .apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
        }

    var listener: Listener? = null

    // Parameters of the currently scheduled/playing segment.
    private var masterStartMicros = 0L
    private var startPositionMs = 0L
    private var offsetMicros = 0L
    private var outputLatencyMs = 0L
    private var scheduled = false
    private var nudgeEndUptimeMs = 0L
    private var lastDriftMs = 0L

    private val startRunnable = Runnable {
        player.play()
        scheduled = false
    }

    private val driftLoop = object : Runnable {
        override fun run() {
            correctDrift()
            publishTick()
            handler.postDelayed(this, DRIFT_CHECK_INTERVAL_MS)
        }
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    stopDriftLoop()
                    listener?.onTrackEnded()
                }
            }
        })
    }

    /**
     * Prepare [file] and start playing [positionMs] exactly when the master
     * clock reads [masterStartMicros] (compensating clock offset and this
     * device's output latency). If that instant is already in the past —
     * e.g. we joined late — start immediately at the correspondingly advanced
     * position so both devices still line up.
     */
    fun schedulePlay(
        file: File,
        positionMs: Long,
        masterStartMicros: Long,
        offsetMicros: Long,
        outputLatencyMs: Long,
    ) {
        cancelPendingStart()
        this.masterStartMicros = masterStartMicros
        this.startPositionMs = positionMs
        this.offsetMicros = offsetMicros
        this.outputLatencyMs = outputLatencyMs

        val localStart = SyncScheduler.localStartMicros(masterStartMicros, offsetMicros, outputLatencyMs)
        val delayMs = (localStart - nowMicros()) / 1000

        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        player.playWhenReady = false
        player.prepare()

        if (delayMs <= 0) {
            val compensated = positionMs - delayMs // delayMs is negative: skip ahead
            Log.i(TAG, "Late start by ${-delayMs}ms, seeking to $compensated")
            player.seekTo(compensated)
            player.play()
        } else {
            player.seekTo(positionMs)
            scheduled = true
            handler.postDelayed(startRunnable, delayMs)
            Log.i(TAG, "Playback scheduled in ${delayMs}ms at $positionMs")
        }
        startDriftLoop()
    }

    /**
     * Apply a changed latency setting. If playback is live the drift loop
     * sees the shifted expected position and pulls the audio to the new
     * alignment via a nudge or reseek.
     */
    fun updateOutputLatency(newLatencyMs: Long) {
        outputLatencyMs = newLatencyMs
    }

    fun pause() {
        cancelPendingStart()
        stopDriftLoop()
        player.pause()
        player.setPlaybackSpeed(1f)
        publishTick()
    }

    /** Position to freeze at when the local user hits pause. */
    fun currentPositionMs(): Long = player.currentPosition

    fun seekPaused(positionMs: Long) {
        player.seekTo(positionMs)
        publishTick()
    }

    fun stop() {
        cancelPendingStart()
        stopDriftLoop()
        player.stop()
        player.clearMediaItems()
        publishTick()
    }

    fun durationMs(): Long = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L

    fun isPlayingOrScheduled(): Boolean = player.isPlaying || scheduled

    fun release() {
        cancelPendingStart()
        stopDriftLoop()
        player.release()
    }

    private fun correctDrift() {
        if (!player.isPlaying) return
        val nowUptime = SystemClock.uptimeMillis()
        if (nowUptime < nudgeEndUptimeMs) return // let the current nudge finish
        if (player.playbackParameters.speed != 1f) player.setPlaybackSpeed(1f)

        val expected = SyncScheduler.expectedPositionMs(
            masterStartMicros, startPositionMs, nowMicros(), offsetMicros, outputLatencyMs,
        )
        if (expected < 0) return // start instant not reached yet
        val actual = player.currentPosition
        lastDriftMs = expected - actual
        when (val c = SyncScheduler.correction(expected, actual)) {
            is SyncScheduler.Correction.None -> Unit
            is SyncScheduler.Correction.Nudge -> {
                player.setPlaybackSpeed(c.speed)
                nudgeEndUptimeMs = nowUptime + c.durationMs.coerceAtMost(MAX_NUDGE_MS)
            }
            is SyncScheduler.Correction.Reseek -> {
                Log.i(TAG, "Reseek: drift=${lastDriftMs}ms")
                // Aim slightly ahead to absorb the seek's own processing time.
                player.seekTo(c.targetPositionMs + RESEEK_LEAD_MS)
            }
        }
    }

    private fun publishTick() {
        listener?.onPlaybackTick(player.currentPosition, durationMs(), player.isPlaying || scheduled, lastDriftMs)
    }

    private fun startDriftLoop() {
        handler.removeCallbacks(driftLoop)
        handler.postDelayed(driftLoop, DRIFT_CHECK_INTERVAL_MS)
    }

    private fun stopDriftLoop() {
        handler.removeCallbacks(driftLoop)
        nudgeEndUptimeMs = 0
    }

    private fun cancelPendingStart() {
        handler.removeCallbacks(startRunnable)
        scheduled = false
    }

    companion object {
        private const val TAG = "FlacSyncPlayer"
        private const val DRIFT_CHECK_INTERVAL_MS = 500L
        private const val MAX_NUDGE_MS = 3_000L
        private const val RESEEK_LEAD_MS = 40L
    }
}
