package com.flacsync.core

/**
 * NTP-style clock offset estimator between this device's monotonic clock and
 * the master's monotonic clock.
 *
 * For each ping/pong exchange we know:
 *   t0 = our time when the ping left
 *   t1 = master's time when the ping arrived
 *   t2 = master's time when the pong left
 *   t3 = our time when the pong arrived
 *
 * offset = ((t1 - t0) + (t2 - t3)) / 2     (master = local + offset)
 * rtt    = (t3 - t0) - (t2 - t1)
 *
 * Samples taken while the network is congested have inflated RTT and an
 * unreliable offset, so the estimate is the median offset of the lowest-RTT
 * samples in a sliding window.
 *
 * Thread-safe.
 */
class ClockSync(
    private val windowSize: Int = 64,
    private val bestSamples: Int = 8,
    /** Above this RTT a sample is considered worthless even as a fallback. */
    private val maxUsableRttMicros: Long = 500_000,
) {
    data class Sample(val offsetMicros: Long, val rttMicros: Long)

    private val samples = ArrayDeque<Sample>()
    private val lock = Any()

    /** Feed one completed ping/pong exchange. Returns the computed sample or null if unusable. */
    fun addExchange(t0: Long, t1: Long, t2: Long, t3: Long): Sample? {
        val rtt = (t3 - t0) - (t2 - t1)
        if (rtt < 0 || rtt > maxUsableRttMicros) return null
        val offset = ((t1 - t0) + (t2 - t3)) / 2
        val sample = Sample(offset, rtt)
        synchronized(lock) {
            samples.addLast(sample)
            while (samples.size > windowSize) samples.removeFirst()
        }
        return sample
    }

    /** Number of usable samples currently in the window. */
    val sampleCount: Int get() = synchronized(lock) { samples.size }

    /** True once the estimate is trustworthy enough to schedule playback. */
    val isSynced: Boolean get() = synchronized(lock) { samples.size >= MIN_SAMPLES }

    /**
     * Best current estimate of (masterTime - localTime) in microseconds,
     * or null if there are no samples at all.
     */
    fun offsetMicros(): Long? = synchronized(lock) {
        if (samples.isEmpty()) return null
        val best = samples.sortedBy { it.rttMicros }.take(bestSamples)
        val offsets = best.map { it.offsetMicros }.sorted()
        val mid = offsets.size / 2
        return if (offsets.size % 2 == 1) offsets[mid] else (offsets[mid - 1] + offsets[mid]) / 2
    }

    /** RTT of the best sample in the window (microseconds), or null. */
    fun bestRttMicros(): Long? = synchronized(lock) { samples.minOfOrNull { it.rttMicros } }

    /** Convert a master-clock timestamp to this device's local clock. */
    fun masterToLocal(masterMicros: Long): Long? = offsetMicros()?.let { masterMicros - it }

    /** Convert a local-clock timestamp to master time. */
    fun localToMaster(localMicros: Long): Long? = offsetMicros()?.let { localMicros + it }

    fun reset() = synchronized(lock) { samples.clear() }

    companion object {
        const val MIN_SAMPLES = 5
    }
}
