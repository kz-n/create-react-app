package com.flacsync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.random.Random

class FileTransferTest {

    private fun transfer(payload: ByteArray, corrupt: Boolean = false, truncate: Boolean = false): ByteArray {
        val sha = FileTransfer.sha256(ByteArrayInputStream(payload))
        val sent = mutableListOf<Msg>()
        FileTransfer.sendChunks(1, ByteArrayInputStream(payload), { sent.add(it) })

        val out = ByteArrayOutputStream()
        val incoming = IncomingFile(1, "t.flac", payload.size.toLong(), sha, out)
        var chunks = sent.filterIsInstance<Msg.FileChunk>()
        if (truncate && chunks.isNotEmpty()) chunks = chunks.dropLast(1)
        chunks.forEachIndexed { i, c ->
            val data = if (corrupt && i == 0 && c.data.isNotEmpty()) {
                c.data.clone().also { it[0] = (it[0] + 1).toByte() }
            } else c.data
            incoming.onChunk(data)
        }
        incoming.finish()
        return out.toByteArray()
    }

    @Test
    fun `multi-chunk file arrives bit-perfect`() {
        // 3.5 chunks worth of data, like a small FLAC.
        val payload = Random(1).nextBytes(Protocol.CHUNK_BYTES * 3 + 12345)
        val received = transfer(payload)
        assertTrue(payload.contentEquals(received))
    }

    @Test
    fun `empty file transfers cleanly`() {
        assertEquals(0, transfer(ByteArray(0)).size)
    }

    @Test
    fun `sender emits FileDone last and reports progress`() {
        val payload = Random(2).nextBytes(200_000)
        val sent = mutableListOf<Msg>()
        val progress = mutableListOf<Long>()
        val total = FileTransfer.sendChunks(9, ByteArrayInputStream(payload), { sent.add(it) }, { progress.add(it) })
        assertEquals(payload.size.toLong(), total)
        assertEquals(Msg.FileDone(9), sent.last())
        assertEquals(payload.size.toLong(), progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun `corrupted chunk is detected by hash check`() {
        val payload = Random(3).nextBytes(100_000)
        val e = assertThrows(IOException::class.java) { transfer(payload, corrupt = true) }
        assertTrue(e.message!!.contains("hash mismatch"))
    }

    @Test
    fun `missing chunk is detected by size check`() {
        val payload = Random(4).nextBytes(Protocol.CHUNK_BYTES * 2)
        val e = assertThrows(IOException::class.java) { transfer(payload, truncate = true) }
        assertTrue(e.message!!.contains("incomplete"))
    }

    @Test
    fun `oversized transfer is rejected immediately`() {
        val incoming = IncomingFile(1, "t.flac", 10, ByteArray(32), ByteArrayOutputStream())
        assertThrows(IOException::class.java) { incoming.onChunk(ByteArray(11)) }
    }

    @Test
    fun `sha256 matches a known vector`() {
        // sha256("abc")
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            FileTransfer.hex(FileTransfer.sha256(ByteArrayInputStream("abc".toByteArray()))),
        )
    }
}
