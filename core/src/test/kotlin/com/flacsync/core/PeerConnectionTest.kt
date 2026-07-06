package com.flacsync.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

/**
 * End-to-end session tests over real loopback TCP: two PeerConnections with
 * deliberately skewed monotonic clocks discover each other's Hello, converge
 * on the clock offset, transfer a file bit-perfectly and dispatch transport
 * control messages.
 */
class PeerConnectionTest {

    private lateinit var serverSocket: ServerSocket
    private lateinit var masterSock: Socket
    private lateinit var clientSock: Socket
    private lateinit var master: PeerConnection
    private lateinit var client: PeerConnection

    /** Client clock reads 7 s *behind* the master's. */
    private val skewMicros = 7_000_000L
    private fun masterNow() = System.nanoTime() / 1000
    private fun clientNow() = System.nanoTime() / 1000 - skewMicros

    private open class RecordingListener : PeerConnection.Listener {
        val helloLatch = CountDownLatch(1)
        val syncLatch = CountDownLatch(ClockSync.MIN_SAMPLES)
        val events = ConcurrentLinkedQueue<String>()
        var peer: String? = null

        override fun onHello(peerName: String) {
            peer = peerName
            helloLatch.countDown()
        }

        override fun onClockSyncUpdated(offsetMicros: Long, rttMicros: Long) {
            syncLatch.countDown()
        }

        override fun onPlay(msg: Msg.Play) { events.add("play:${msg.trackId}:${msg.positionMs}:${msg.masterStartMicros}") }
        override fun onPause(positionMs: Long) { events.add("pause:$positionMs") }
        override fun onStop() { events.add("stop") }
        override fun onError(message: String) { events.add("error:$message") }
        override fun onDisconnected(reason: String) { events.add("disconnected") }
    }

    @Before
    fun connect() {
        serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val accepted = ArrayBlockingQueueOf<Socket>()
        Thread { accepted.put(serverSocket.accept()) }.start()
        clientSock = Socket(InetAddress.getLoopbackAddress(), serverSocket.localPort)
        masterSock = accepted.take()
        clientSock.tcpNoDelay = true
        masterSock.tcpNoDelay = true
        master = PeerConnection(
            masterSock.getInputStream(), masterSock.getOutputStream(),
            isClockMaster = true, deviceName = "MasterPhone",
            nowMicros = ::masterNow, pingIntervalMs = 20,
        )
        client = PeerConnection(
            clientSock.getInputStream(), clientSock.getOutputStream(),
            isClockMaster = false, deviceName = "ClientPhone",
            nowMicros = ::clientNow, pingIntervalMs = 20,
        )
    }

    @After
    fun tearDown() {
        client.close()
        master.close()
        serverSocket.close()
    }

    @Test
    fun `hello exchange identifies both peers`() {
        val ml = RecordingListener()
        val cl = RecordingListener()
        master.start(ml)
        client.start(cl)
        assertTrue(ml.helloLatch.await(5, TimeUnit.SECONDS))
        assertTrue(cl.helloLatch.await(5, TimeUnit.SECONDS))
        assertEquals("ClientPhone", ml.peer)
        assertEquals("MasterPhone", cl.peer)
    }

    @Test
    fun `client converges on the true clock offset over loopback`() {
        val cl = RecordingListener()
        master.start(RecordingListener())
        client.start(cl)
        assertTrue("clock sync did not converge", cl.syncLatch.await(10, TimeUnit.SECONDS))
        assertTrue(client.isClockSynced())
        val offset = client.offsetMicros()
        assertNotNull(offset)
        // Client is 7s behind, so master = client + 7s: offset must be ~+7s.
        // Loopback RTT is tens of microseconds; allow 5ms of slack for CI noise.
        assertTrue(
            "offset $offset should be within 5ms of $skewMicros",
            abs(offset!! - skewMicros) < 5_000,
        )
        // Master's own offset is 0 by definition.
        assertEquals(0L, master.offsetMicros())
        assertTrue(master.isClockSynced())
    }

    @Test
    fun `play pause stop round-trip in both directions`() {
        val ml = RecordingListener()
        val cl = RecordingListener()
        master.start(ml)
        client.start(cl)
        assertTrue(ml.helloLatch.await(5, TimeUnit.SECONDS))

        master.send(Msg.Play(5, 1000, 123456))
        master.send(Msg.Pause(2000))
        client.send(Msg.Stop())

        waitUntil { cl.events.size >= 2 && ml.events.isNotEmpty() }
        assertEquals(listOf("play:5:1000:123456", "pause:2000"), cl.events.toList())
        assertEquals(listOf("stop"), ml.events.toList())
    }

    @Test
    fun `full file transfer over the wire is bit-perfect`() {
        val payload = Random(11).nextBytes(Protocol.CHUNK_BYTES * 5 + 999)
        val sha = FileTransfer.sha256(payload.inputStream())

        val received = ByteArrayOutputStream()
        var incoming: IncomingFile? = null
        val done = CountDownLatch(1)
        val accepted = CountDownLatch(1)
        val ready = CountDownLatch(1)

        val ml = object : RecordingListener() {
            override fun onFileAccept(transferId: Long) { accepted.countDown() }
            override fun onFileReady(transferId: Long) { ready.countDown() }
        }
        val cl = object : RecordingListener() {
            override fun onFileOffer(offer: Msg.FileOffer) {
                incoming = IncomingFile(offer.transferId, offer.fileName, offer.sizeBytes, offer.sha256, received)
                client.send(Msg.FileAccept(offer.transferId))
            }
            override fun onFileChunk(chunk: Msg.FileChunk) { incoming!!.onChunk(chunk.data) }
            override fun onFileDone(transferId: Long) {
                incoming!!.finish() // throws on corruption
                client.send(Msg.FileReady(transferId))
                done.countDown()
            }
        }
        master.start(ml)
        client.start(cl)

        master.send(Msg.FileOffer(77, "album.flac", payload.size.toLong(), sha))
        assertTrue("receiver never accepted", accepted.await(5, TimeUnit.SECONDS))
        FileTransfer.sendChunks(77, payload.inputStream(), master::send)
        assertTrue("transfer did not complete", done.await(10, TimeUnit.SECONDS))
        assertTrue("sender never saw FileReady", ready.await(5, TimeUnit.SECONDS))
        assertTrue(payload.contentEquals(received.toByteArray()))
    }

    @Test
    fun `clock sync keeps working while a large transfer saturates the link`() {
        // Chunks are ~64KB frames on the same TCP stream as pings; sync must
        // survive (RTT filtering discards head-of-line-blocked samples).
        val cl = RecordingListener()
        val clRx = object : RecordingListener() {
            var received = 0L
            val done = CountDownLatch(1)
            override fun onFileChunk(chunk: Msg.FileChunk) { received += chunk.data.size }
            override fun onFileDone(transferId: Long) { done.countDown() }
        }
        master.start(clRx) // master receives the file this time
        client.start(cl)

        val payload = Random(13).nextBytes(4 * 1024 * 1024)
        FileTransfer.sendChunks(5, payload.inputStream(), client::send)
        assertTrue(clRx.done.await(20, TimeUnit.SECONDS))
        assertEquals(payload.size.toLong(), clRx.received)

        assertTrue("sync lost during transfer", cl.syncLatch.await(10, TimeUnit.SECONDS))
        val offset = client.offsetMicros()!!
        assertTrue("offset $offset degraded", abs(offset - skewMicros) < 10_000)
    }

    @Test
    fun `closing one side notifies the other`() {
        val ml = RecordingListener()
        val cl = RecordingListener()
        master.start(ml)
        client.start(cl)
        assertTrue(ml.helloLatch.await(5, TimeUnit.SECONDS))
        client.close("user quit")
        waitUntil { ml.events.contains("disconnected") }
        assertTrue(master.isClosed || ml.events.contains("disconnected"))
    }

    private fun waitUntil(timeoutMs: Long = 5000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", cond())
    }
}

/** Tiny typed helper (java.util.concurrent's generics via a function). */
private class ArrayBlockingQueueOf<T> {
    private val q = java.util.concurrent.ArrayBlockingQueue<T>(1)
    fun put(t: T) = q.put(t)
    fun take(): T = q.take()
}
