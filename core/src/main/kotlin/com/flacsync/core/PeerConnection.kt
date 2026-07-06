package com.flacsync.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * A live session with the other device: owns the reader thread, a write lock,
 * periodic clock-sync pings, and dispatch of incoming messages.
 *
 * Transport-agnostic (works over any stream pair) so it is fully testable
 * without real sockets. The app layer supplies TCP socket streams.
 *
 * @param isClockMaster the side that accepted the TCP connection is the
 *   master; it answers pings but never sends them and its offset is 0.
 * @param nowMicros monotonic clock source (SystemClock.elapsedRealtimeNanos/1000
 *   on Android, System.nanoTime()/1000 in tests).
 */
class PeerConnection(
    private val input: InputStream,
    private val output: OutputStream,
    val isClockMaster: Boolean,
    private val deviceName: String,
    private val nowMicros: () -> Long = { System.nanoTime() / 1000 },
    private val pingIntervalMs: Long = 1_000,
    private val executor: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { r ->
        Thread(r, "flacsync-conn").apply { isDaemon = true }
    },
) {
    interface Listener {
        fun onHello(peerName: String) {}
        fun onClockSyncUpdated(offsetMicros: Long, rttMicros: Long) {}
        fun onFileOffer(offer: Msg.FileOffer) {}
        fun onFileAccept(transferId: Long) {}
        fun onFileChunk(chunk: Msg.FileChunk) {}
        fun onFileDone(transferId: Long) {}
        fun onFileReady(transferId: Long) {}
        fun onPlay(msg: Msg.Play) {}
        fun onPause(positionMs: Long) {}
        fun onStop() {}
        fun onError(message: String) {}
        fun onDisconnected(reason: String) {}
    }

    val clockSync = ClockSync()

    @Volatile
    var peerName: String? = null
        private set

    @Volatile
    private var listener: Listener? = null

    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    private val nextPingId = AtomicLong(1)
    private val pendingPings = HashMap<Long, Long>() // pingId -> t0
    private var pingTask: ScheduledFuture<*>? = null
    private var readerThread: Thread? = null

    /**
     * Effective offset for converting master time to local time.
     * The master's own offset is 0 by definition.
     */
    fun offsetMicros(): Long? = if (isClockMaster) 0L else clockSync.offsetMicros()

    fun isClockSynced(): Boolean = isClockMaster || clockSync.isSynced

    fun start(listener: Listener) {
        this.listener = listener
        send(Msg.Hello(Protocol.VERSION, deviceName))
        readerThread = Thread({ readLoop() }, "flacsync-reader").apply {
            isDaemon = true
            start()
        }
        if (!isClockMaster) {
            pingTask = executor.scheduleWithFixedDelay(
                { sendPing() }, 0, pingIntervalMs, TimeUnit.MILLISECONDS
            )
        }
    }

    /** Thread-safe frame writer used for everything, including file chunks. */
    fun send(msg: Msg) {
        try {
            synchronized(writeLock) { MsgCodec.write(output, msg) }
        } catch (e: IOException) {
            close("write failed: ${e.message}")
        }
    }

    fun close(reason: String = "closed") {
        if (!closed.compareAndSet(false, true)) return
        pingTask?.cancel(false)
        try {
            input.close()
        } catch (_: IOException) {
        }
        try {
            output.close()
        } catch (_: IOException) {
        }
        listener?.onDisconnected(reason)
    }

    val isClosed: Boolean get() = closed.get()

    private fun sendPing() {
        val id = nextPingId.getAndIncrement()
        val t0 = nowMicros()
        synchronized(pendingPings) {
            pendingPings[id] = t0
            // Drop stale entries from pings that never got answered.
            if (pendingPings.size > 16) {
                val oldest = pendingPings.keys.minOrNull()
                if (oldest != null && oldest != id) pendingPings.remove(oldest)
            }
        }
        send(Msg.ClockPing(id, t0))
    }

    private fun readLoop() {
        try {
            while (!closed.get()) {
                dispatch(MsgCodec.read(input))
            }
        } catch (e: IOException) {
            close(if (e is java.io.EOFException) "peer disconnected" else "read failed: ${e.message}")
        }
    }

    private fun dispatch(msg: Msg) {
        val l = listener ?: return
        when (msg) {
            is Msg.Hello -> {
                peerName = msg.deviceName
                l.onHello(msg.deviceName)
            }
            is Msg.ClockPing -> {
                // We are the master: timestamp receipt and reply immediately.
                val t1 = nowMicros()
                send(Msg.ClockPong(msg.pingId, msg.t0, t1, nowMicros()))
            }
            is Msg.ClockPong -> {
                val t3 = nowMicros()
                val t0 = synchronized(pendingPings) { pendingPings.remove(msg.pingId) } ?: return
                // Sanity: the echoed t0 must match what we sent.
                if (t0 != msg.t0) return
                val sample = clockSync.addExchange(msg.t0, msg.t1, msg.t2, t3) ?: return
                val offset = clockSync.offsetMicros() ?: return
                l.onClockSyncUpdated(offset, sample.rttMicros)
            }
            is Msg.FileOffer -> l.onFileOffer(msg)
            is Msg.FileAccept -> l.onFileAccept(msg.transferId)
            is Msg.FileChunk -> l.onFileChunk(msg)
            is Msg.FileDone -> l.onFileDone(msg.transferId)
            is Msg.FileReady -> l.onFileReady(msg.transferId)
            is Msg.Play -> l.onPlay(msg)
            is Msg.Pause -> l.onPause(msg.positionMs)
            is Msg.Stop -> l.onStop()
            is Msg.Error -> l.onError(msg.message)
        }
    }
}
