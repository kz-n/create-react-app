package com.flacsync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * Simulates two devices whose monotonic clocks differ by a fixed skew and a
 * network with configurable jitter, then checks the estimator recovers the
 * true offset.
 */
class ClockSyncTest {

    /** Runs [n] ping/pong exchanges through [sync] and returns the estimate. */
    private fun simulate(
        sync: ClockSync,
        n: Int,
        skewMicros: Long,
        random: Random,
        baseDelayMicros: Long = 1_000,
        jitterMicros: Long = 3_000,
        spikeEvery: Int = 0,
        spikeMicros: Long = 200_000,
    ): Long? {
        var localNow = 1_000_000L
        for (i in 1..n) {
            val upDelay = baseDelayMicros + random.nextLong(jitterMicros) +
                if (spikeEvery > 0 && i % spikeEvery == 0) spikeMicros else 0
            val downDelay = baseDelayMicros + random.nextLong(jitterMicros)
            val t0 = localNow
            val t1 = t0 + upDelay + skewMicros // master clock = local + skew
            val t2 = t1 + 50 // processing time on master
            val t3 = t0 + upDelay + 50 + downDelay
            sync.addExchange(t0, t1, t2, t3)
            localNow += 1_000_000
        }
        return sync.offsetMicros()
    }

    @Test
    fun `recovers positive skew within one millisecond on a quiet network`() {
        val sync = ClockSync()
        val offset = simulate(sync, 30, skewMicros = 5_000_000, random = Random(42))!!
        assertTrue("offset $offset should be within 1ms of 5s", abs(offset - 5_000_000) < 1_000)
        assertTrue(sync.isSynced)
    }

    @Test
    fun `recovers negative skew`() {
        val offset = simulate(ClockSync(), 30, skewMicros = -3_000_000, random = Random(7))!!
        assertTrue("offset $offset", abs(offset - -3_000_000) < 1_000)
    }

    @Test
    fun `congestion spikes do not poison the estimate`() {
        // Every 3rd packet suffers a 200ms delay spike in one direction, which
        // skews that sample's offset by ~100ms. RTT filtering must reject them.
        val offset = simulate(
            ClockSync(), 60, skewMicros = 1_000_000, random = Random(9),
            spikeEvery = 3,
        )!!
        assertTrue("offset $offset should be within 2ms of 1s", abs(offset - 1_000_000) < 2_000)
    }

    @Test
    fun `not synced until minimum samples arrive`() {
        val sync = ClockSync()
        assertNull(sync.offsetMicros())
        assertFalse(sync.isSynced)
        simulate(sync, ClockSync.MIN_SAMPLES - 1, 0, Random(1))
        assertFalse(sync.isSynced)
        simulate(sync, 1, 0, Random(2))
        assertTrue(sync.isSynced)
    }

    @Test
    fun `unusable samples are rejected`() {
        val sync = ClockSync()
        // Negative RTT (t3 earlier than physically possible) -> corrupt.
        assertNull(sync.addExchange(t0 = 1000, t1 = 2000, t2 = 2100, t3 = 900))
        // Massive RTT above the usability ceiling.
        assertNull(sync.addExchange(t0 = 0, t1 = 300_000, t2 = 300_100, t3 = 700_000))
        assertEquals(0, sync.sampleCount)
    }

    @Test
    fun `window slides and adapts to changed skew`() {
        val sync = ClockSync(windowSize = 16, bestSamples = 4)
        simulate(sync, 16, skewMicros = 1_000_000, random = Random(3))
        // Device clock jumped (e.g. reconnect after long sleep): new skew.
        simulate(sync, 16, skewMicros = 8_000_000, random = Random(4))
        val offset = sync.offsetMicros()!!
        assertTrue("offset $offset should track the new skew", abs(offset - 8_000_000) < 2_000)
    }

    @Test
    fun `master and local conversions are inverses`() {
        val sync = ClockSync()
        simulate(sync, 10, skewMicros = 2_500_000, random = Random(5), jitterMicros = 1)
        val master = 42_000_000L
        val local = sync.masterToLocal(master)!!
        assertEquals(master, sync.localToMaster(local)!!)
    }

    @Test
    fun `reset clears state`() {
        val sync = ClockSync()
        simulate(sync, 10, 0, Random(6))
        sync.reset()
        assertNull(sync.offsetMicros())
        assertFalse(sync.isSynced)
    }
}
