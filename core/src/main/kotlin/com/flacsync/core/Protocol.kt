package com.flacsync.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Wire protocol between two FlacSync peers.
 *
 * Every frame is: [1 byte type][4 bytes big-endian payload length][payload].
 * All timestamps are microseconds on a *monotonic* clock (never wall time).
 * The peer that accepted the TCP connection (the server) is the clock master;
 * "master time" below always means the master's monotonic clock.
 */
object Protocol {
    const val VERSION = 1
    const val MAX_FRAME_BYTES = 1 shl 20 // 1 MiB, chunks are far smaller
    const val CHUNK_BYTES = 64 * 1024
    const val SHA256_BYTES = 32
}

sealed class Msg {
    /** First message from each side after connecting. */
    data class Hello(val protocolVersion: Int, val deviceName: String) : Msg()

    /** Clock sync request. [t0] = sender's local time when the ping left. */
    data class ClockPing(val pingId: Long, val t0: Long) : Msg()

    /**
     * Clock sync reply. [t1] = responder's time on receipt of the ping,
     * [t2] = responder's time when this pong was sent.
     */
    data class ClockPong(val pingId: Long, val t0: Long, val t1: Long, val t2: Long) : Msg()

    /** Announces an upcoming file transfer. [sha256] is of the whole file. */
    data class FileOffer(
        val transferId: Long,
        val fileName: String,
        val sizeBytes: Long,
        val sha256: ByteArray,
    ) : Msg() {
        override fun equals(other: Any?): Boolean =
            other is FileOffer && other.transferId == transferId && other.fileName == fileName &&
                other.sizeBytes == sizeBytes && other.sha256.contentEquals(sha256)

        override fun hashCode(): Int = transferId.hashCode()
    }

    /** Receiver is ready; sender may start streaming chunks. */
    data class FileAccept(val transferId: Long) : Msg()

    /** One chunk of file data, sent in order. */
    data class FileChunk(val transferId: Long, val data: ByteArray) : Msg() {
        override fun equals(other: Any?): Boolean =
            other is FileChunk && other.transferId == transferId && other.data.contentEquals(data)

        override fun hashCode(): Int = transferId.hashCode()
    }

    /** Sender finished streaming all chunks. */
    data class FileDone(val transferId: Long) : Msg()

    /** Receiver verified the hash and has the complete file. */
    data class FileReady(val transferId: Long) : Msg()

    /**
     * Start (or seek during) playback of a previously transferred track.
     * Playback of [trackId] must start from [positionMs] exactly when the
     * master clock reads [masterStartMicros].
     */
    data class Play(val trackId: Long, val positionMs: Long, val masterStartMicros: Long) : Msg()

    /** Pause playback, freezing at [positionMs]. */
    data class Pause(val positionMs: Long) : Msg()

    /** Stop playback and clear the current track. */
    data class Stop(val dummy: Int = 0) : Msg()

    /** Fatal session error; both sides drop current activity. */
    data class Error(val message: String) : Msg()
}

private object Type {
    const val HELLO: Byte = 1
    const val CLOCK_PING: Byte = 2
    const val CLOCK_PONG: Byte = 3
    const val FILE_OFFER: Byte = 4
    const val FILE_ACCEPT: Byte = 5
    const val FILE_CHUNK: Byte = 6
    const val FILE_DONE: Byte = 7
    const val FILE_READY: Byte = 8
    const val PLAY: Byte = 9
    const val PAUSE: Byte = 10
    const val STOP: Byte = 11
    const val ERROR: Byte = 12
}

class ProtocolException(message: String) : IOException(message)

/** Encodes messages to / decodes messages from a stream. Not thread-safe. */
object MsgCodec {

    fun write(out: OutputStream, msg: Msg) {
        val payload = java.io.ByteArrayOutputStream()
        val d = DataOutputStream(payload)
        val type: Byte = when (msg) {
            is Msg.Hello -> {
                d.writeInt(msg.protocolVersion); d.writeUTF(msg.deviceName); Type.HELLO
            }
            is Msg.ClockPing -> {
                d.writeLong(msg.pingId); d.writeLong(msg.t0); Type.CLOCK_PING
            }
            is Msg.ClockPong -> {
                d.writeLong(msg.pingId); d.writeLong(msg.t0); d.writeLong(msg.t1); d.writeLong(msg.t2)
                Type.CLOCK_PONG
            }
            is Msg.FileOffer -> {
                require(msg.sha256.size == Protocol.SHA256_BYTES) { "sha256 must be 32 bytes" }
                d.writeLong(msg.transferId); d.writeUTF(msg.fileName); d.writeLong(msg.sizeBytes)
                d.write(msg.sha256)
                Type.FILE_OFFER
            }
            is Msg.FileAccept -> {
                d.writeLong(msg.transferId); Type.FILE_ACCEPT
            }
            is Msg.FileChunk -> {
                d.writeLong(msg.transferId); d.write(msg.data); Type.FILE_CHUNK
            }
            is Msg.FileDone -> {
                d.writeLong(msg.transferId); Type.FILE_DONE
            }
            is Msg.FileReady -> {
                d.writeLong(msg.transferId); Type.FILE_READY
            }
            is Msg.Play -> {
                d.writeLong(msg.trackId); d.writeLong(msg.positionMs); d.writeLong(msg.masterStartMicros)
                Type.PLAY
            }
            is Msg.Pause -> {
                d.writeLong(msg.positionMs); Type.PAUSE
            }
            is Msg.Stop -> Type.STOP
            is Msg.Error -> {
                d.writeUTF(msg.message); Type.ERROR
            }
        }
        d.flush()
        val bytes = payload.toByteArray()
        val header = ByteArray(5)
        header[0] = type
        header[1] = (bytes.size ushr 24).toByte()
        header[2] = (bytes.size ushr 16).toByte()
        header[3] = (bytes.size ushr 8).toByte()
        header[4] = bytes.size.toByte()
        // Single write so concurrent writers (guarded by the caller's lock)
        // never interleave header and payload.
        out.write(header + bytes)
        out.flush()
    }

    /** Blocks until a full frame is available. Throws [EOFException] on clean close. */
    fun read(input: InputStream): Msg {
        val header = ByteArray(5)
        readFully(input, header)
        val type = header[0]
        val len = ((header[1].toInt() and 0xFF) shl 24) or
            ((header[2].toInt() and 0xFF) shl 16) or
            ((header[3].toInt() and 0xFF) shl 8) or
            (header[4].toInt() and 0xFF)
        if (len < 0 || len > Protocol.MAX_FRAME_BYTES) {
            throw ProtocolException("Bad frame length $len")
        }
        val payload = ByteArray(len)
        readFully(input, payload)
        val d = DataInputStream(payload.inputStream())
        return when (type) {
            Type.HELLO -> Msg.Hello(d.readInt(), d.readUTF())
            Type.CLOCK_PING -> Msg.ClockPing(d.readLong(), d.readLong())
            Type.CLOCK_PONG -> Msg.ClockPong(d.readLong(), d.readLong(), d.readLong(), d.readLong())
            Type.FILE_OFFER -> {
                val id = d.readLong()
                val name = d.readUTF()
                val size = d.readLong()
                val sha = ByteArray(Protocol.SHA256_BYTES)
                d.readFully(sha)
                Msg.FileOffer(id, name, size, sha)
            }
            Type.FILE_ACCEPT -> Msg.FileAccept(d.readLong())
            Type.FILE_CHUNK -> {
                val id = d.readLong()
                val data = ByteArray(len - 8)
                d.readFully(data)
                Msg.FileChunk(id, data)
            }
            Type.FILE_DONE -> Msg.FileDone(d.readLong())
            Type.FILE_READY -> Msg.FileReady(d.readLong())
            Type.PLAY -> Msg.Play(d.readLong(), d.readLong(), d.readLong())
            Type.PAUSE -> Msg.Pause(d.readLong())
            Type.STOP -> Msg.Stop()
            Type.ERROR -> Msg.Error(d.readUTF())
            else -> throw ProtocolException("Unknown message type $type")
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("Stream closed mid-frame ($off/${buf.size} bytes)")
            off += n
        }
    }
}
