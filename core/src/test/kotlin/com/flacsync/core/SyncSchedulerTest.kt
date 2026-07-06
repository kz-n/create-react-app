package com.flacsync.core

import com.flacsync.core.SyncScheduler.Correction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncSchedulerTest {

    @Test
    fun `master start time includes the lead`() {
        val nowLocal = 10_000_000L
        val offset = 2_000_000L
        val master = SyncScheduler.scheduleStartMasterMicros(nowLocal, offset)
        assertEquals(nowLocal + offset + SyncScheduler.START_LEAD_MICROS, master)
    }

    @Test
    fun `local start converts master time and compensates output latency`() {
        // Master says: start at master time 100s. Our clock is 2s behind master
        // (offset = +2s), and our Bluetooth buds add 200ms latency, so audio
        // must be fed into the player 200ms early.
        val local = SyncScheduler.localStartMicros(
            masterStartMicros = 100_000_000,
            offsetMicros = 2_000_000,
            outputLatencyMs = 200,
        )
        assertEquals(100_000_000 - 2_000_000 - 200_000, local)
    }

    @Test
    fun `wired device with zero latency starts exactly at converted master time`() {
        val local = SyncScheduler.localStartMicros(50_000_000, -1_500_000, 0)
        assertEquals(51_500_000, local)
    }

    @Test
    fun `two devices with different latencies hear audio at the same instant`() {
        val masterStart = 200_000_000L
        // Device A: clock offset +1s, Bluetooth 250ms.
        val startA = SyncScheduler.localStartMicros(masterStart, 1_000_000, 250)
        // Device B: clock offset -3s, wired 0ms.
        val startB = SyncScheduler.localStartMicros(masterStart, -3_000_000, 0)
        // Convert both starts back to master time and add each device's latency:
        // the moment sound reaches the ear must be identical.
        val earA = (startA + 1_000_000) + 250_000
        val earB = (startB + -3_000_000) + 0
        assertEquals(earA, earB)
        assertEquals(masterStart, earA)
    }

    @Test
    fun `expected position advances one ms per ms`() {
        val masterStart = 100_000_000L
        val startPos = 30_000L
        // 5.5 seconds after the local start instant:
        val localStart = SyncScheduler.localStartMicros(masterStart, 0, 0)
        val pos = SyncScheduler.expectedPositionMs(
            masterStart, startPos, localStart + 5_500_000, 0, 0
        )
        assertEquals(35_500, pos)
    }

    @Test
    fun `expected position is negative before the scheduled start`() {
        val pos = SyncScheduler.expectedPositionMs(
            masterStartMicros = 100_000_000,
            startPositionMs = 0,
            nowLocalMicros = 98_000_000,
            offsetMicros = 0,
            outputLatencyMs = 0,
        )
        assertTrue(pos < 0)
    }

    @Test
    fun `drift inside the deadband is left alone`() {
        assertEquals(Correction.None, SyncScheduler.correction(10_000, 10_000))
        assertEquals(Correction.None, SyncScheduler.correction(10_030, 10_000))
        assertEquals(Correction.None, SyncScheduler.correction(9_970, 10_000))
    }

    @Test
    fun `moderate drift gets a gentle speed nudge`() {
        // We are 100ms behind: speed up.
        val behind = SyncScheduler.correction(10_100, 10_000)
        assertTrue(behind is Correction.Nudge)
        behind as Correction.Nudge
        assertEquals(1.02f, behind.speed)
        assertEquals(5_000, behind.durationMs) // 100ms / 0.02

        // We are 100ms ahead: slow down.
        val ahead = SyncScheduler.correction(9_900, 10_000)
        assertTrue(ahead is Correction.Nudge)
        ahead as Correction.Nudge
        assertEquals(0.98f, ahead.speed)
    }

    @Test
    fun `large drift forces a reseek to the expected position`() {
        val c = SyncScheduler.correction(15_000, 10_000)
        assertEquals(Correction.Reseek(15_000), c)
        val c2 = SyncScheduler.correction(10_000, 15_000)
        assertEquals(Correction.Reseek(10_000), c2)
    }

    @Test
    fun `correction boundaries are exact`() {
        // Exactly at deadband -> none; just above -> nudge.
        assertEquals(Correction.None, SyncScheduler.correction(10_000 + SyncScheduler.DRIFT_DEADBAND_MS, 10_000))
        assertTrue(SyncScheduler.correction(10_001 + SyncScheduler.DRIFT_DEADBAND_MS, 10_000) is Correction.Nudge)
        // Exactly at nudge limit -> nudge; just above -> reseek.
        assertTrue(SyncScheduler.correction(10_000 + SyncScheduler.DRIFT_NUDGE_LIMIT_MS, 10_000) is Correction.Nudge)
        assertTrue(SyncScheduler.correction(10_001 + SyncScheduler.DRIFT_NUDGE_LIMIT_MS, 10_000) is Correction.Reseek)
    }
}
