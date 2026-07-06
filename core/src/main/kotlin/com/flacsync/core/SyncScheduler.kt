package com.flacsync.core

import kotlin.math.abs

/**
 * Pure playback-synchronisation math. Owns no threads and no player: the app
 * layer feeds it times and applies the decisions it returns.
 *
 * All *master* times are on the master peer's monotonic clock; *local* times
 * are on this device's monotonic clock. Conversion uses the ClockSync offset
 * (master = local + offset).
 */
object SyncScheduler {

    /** How far in the future a Play command schedules its start. Must comfortably
     *  cover command delivery + player prepare on both devices. */
    const val START_LEAD_MICROS: Long = 1_500_000

    /** Drift below this is inaudible; leave playback alone. */
    const val DRIFT_DEADBAND_MS: Long = 30

    /** Drift below this is corrected smoothly by resampling; above it we hard-seek. */
    const val DRIFT_NUDGE_LIMIT_MS: Long = 250

    /** Rate used while nudging. 2% is inaudible for the second or two it lasts. */
    const val NUDGE_RATE = 0.02

    sealed class Correction {
        /** In sync; do nothing. */
        object None : Correction()

        /**
         * Play at [speed] for roughly [durationMs], then return to 1.0x.
         * Speed > 1 means we are behind and must catch up.
         */
        data class Nudge(val speed: Float, val durationMs: Long) : Correction()

        /** Too far out; hard-seek to [targetPositionMs]. */
        data class Reseek(val targetPositionMs: Long) : Correction()
    }

    /**
     * Local monotonic time (micros) at which the audio must *hit the ear* ...
     * minus this device's output latency, i.e. when the player must start.
     *
     * [outputLatencyMs] is the estimated delay between player start and sound
     * reaching the ear (Bluetooth codec + buffer latency; ~0 for wired).
     */
    fun localStartMicros(masterStartMicros: Long, offsetMicros: Long, outputLatencyMs: Long): Long =
        masterStartMicros - offsetMicros - outputLatencyMs * 1000

    /**
     * Where the track should currently be, given that position [startPositionMs]
     * was scheduled for master time [masterStartMicros].
     * Returns a negative value if the start is still in the future.
     */
    fun expectedPositionMs(
        masterStartMicros: Long,
        startPositionMs: Long,
        nowLocalMicros: Long,
        offsetMicros: Long,
        outputLatencyMs: Long,
    ): Long {
        val localStart = localStartMicros(masterStartMicros, offsetMicros, outputLatencyMs)
        return startPositionMs + (nowLocalMicros - localStart) / 1000
    }

    /**
     * Decide how to correct the difference between where playback *is* and
     * where it *should* be. Positive drift = we are behind (must speed up).
     */
    fun correction(expectedPositionMs: Long, actualPositionMs: Long): Correction {
        val driftMs = expectedPositionMs - actualPositionMs
        val magnitude = abs(driftMs)
        return when {
            magnitude <= DRIFT_DEADBAND_MS -> Correction.None
            magnitude <= DRIFT_NUDGE_LIMIT_MS -> {
                val speed = if (driftMs > 0) (1.0 + NUDGE_RATE) else (1.0 - NUDGE_RATE)
                // time to absorb the drift at the given rate: drift / |rate delta|
                val durationMs = (magnitude / NUDGE_RATE).toLong()
                Correction.Nudge(speed.toFloat(), durationMs)
            }
            else -> Correction.Reseek(expectedPositionMs)
        }
    }

    /**
     * Master time for a Play command issued now. [nowLocalMicros] is the
     * issuing device's clock; [offsetMicros] converts it to master time
     * (0 when the issuer *is* the master).
     */
    fun scheduleStartMasterMicros(nowLocalMicros: Long, offsetMicros: Long): Long =
        nowLocalMicros + offsetMicros + START_LEAD_MICROS
}
