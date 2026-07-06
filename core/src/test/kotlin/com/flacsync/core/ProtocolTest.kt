package com.flacsync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import kotlin.random.Random

class ProtocolTest {

    private fun roundTrip(msg: Msg): Msg {
        val out = ByteArrayOutputStream()
        MsgCodec.write(out, msg)
        return MsgCodec.read(ByteArrayInputStream(out.toByteArray()))
    }

    @Test
    fun `all message types round-trip exactly`() {
        val sha = ByteArray(32) { it.toByte() }
        val messages = listOf(
            Msg.Hello(Protocol.VERSION, "Nico's Phone éü世"),
            Msg.ClockPing(42, 123_456_789L),
            Msg.ClockPong(42, 1L, 2L, 3L),
            Msg.FileOffer(7, "song.flac", 123_456_789L, sha),
            Msg.FileAccept(7),
            Msg.FileChunk(7, Random(1).nextBytes(65536)),
            Msg.FileChunk(7, ByteArray(0)),
            Msg.FileDone(7),
            Msg.FileReady(7),
            Msg.Play(7, 30_000, 999_999_999_999L),
            Msg.Pause(45_500),
            Msg.Stop(),
            Msg.Error("hash mismatch"),
        )
        for (m in messages) {
            assertEquals("round-trip of ${m::class.simpleName}", m, roundTrip(m))
        }
    }

    @Test
    fun `negative and extreme timestamps survive`() {
        val m = Msg.Play(Long.MAX_VALUE, -1, Long.MIN_VALUE)
        assertEquals(m, roundTrip(m))
    }

    @Test
    fun `multiple frames on one stream are read in order`() {
        val out = ByteArrayOutputStream()
        MsgCodec.write(out, Msg.Pause(1))
        MsgCodec.write(out, Msg.Pause(2))
        MsgCodec.write(out, Msg.Stop())
        val input = ByteArrayInputStream(out.toByteArray())
        assertEquals(Msg.Pause(1), MsgCodec.read(input))
        assertEquals(Msg.Pause(2), MsgCodec.read(input))
        assertEquals(Msg.Stop(), MsgCodec.read(input))
        assertThrows(EOFException::class.java) { MsgCodec.read(input) }
    }

    @Test
    fun `truncated frame throws EOF not garbage`() {
        val out = ByteArrayOutputStream()
        MsgCodec.write(out, Msg.FileChunk(1, ByteArray(1000)))
        val bytes = out.toByteArray().copyOf(500)
        assertThrows(EOFException::class.java) { MsgCodec.read(ByteArrayInputStream(bytes)) }
    }

    @Test
    fun `oversized frame length is rejected`() {
        // type=FILE_CHUNK, length = 512 MiB
        val header = byteArrayOf(6, 0x20, 0, 0, 0)
        assertThrows(ProtocolException::class.java) {
            MsgCodec.read(ByteArrayInputStream(header + ByteArray(64)))
        }
    }

    @Test
    fun `unknown message type is rejected`() {
        val header = byteArrayOf(99, 0, 0, 0, 0)
        assertThrows(ProtocolException::class.java) {
            MsgCodec.read(ByteArrayInputStream(header))
        }
    }

    @Test
    fun `file offer requires 32-byte hash`() {
        assertThrows(IllegalArgumentException::class.java) {
            MsgCodec.write(ByteArrayOutputStream(), Msg.FileOffer(1, "x", 1, ByteArray(16)))
        }
    }

    @Test
    fun `chunk of max size round-trips`() {
        val m = Msg.FileChunk(1, Random(2).nextBytes(Protocol.CHUNK_BYTES))
        assertEquals(m, roundTrip(m))
        assertTrue(Protocol.CHUNK_BYTES + 8 < Protocol.MAX_FRAME_BYTES)
    }
}
