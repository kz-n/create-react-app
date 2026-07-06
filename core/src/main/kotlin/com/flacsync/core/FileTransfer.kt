package com.flacsync.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Helpers for hashing and streaming files as protocol chunks. */
object FileTransfer {

    fun sha256(input: InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(Protocol.CHUNK_BYTES)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
        return digest.digest()
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /**
     * Stream [input] as FileChunk frames via [send]. Returns bytes sent.
     * [send] is expected to be the connection's thread-safe message writer.
     */
    fun sendChunks(
        transferId: Long,
        input: InputStream,
        send: (Msg) -> Unit,
        onProgress: (bytesSent: Long) -> Unit = {},
    ): Long {
        val buf = ByteArray(Protocol.CHUNK_BYTES)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            send(Msg.FileChunk(transferId, buf.copyOf(n)))
            total += n
            onProgress(total)
        }
        send(Msg.FileDone(transferId))
        return total
    }
}

/**
 * Receiver-side assembly of one incoming transfer. Feed it chunks as they
 * arrive; it writes them to [out] while hashing incrementally.
 */
class IncomingFile(
    val transferId: Long,
    val fileName: String,
    val expectedSize: Long,
    private val expectedSha256: ByteArray,
    private val out: OutputStream,
) {
    private val digest = MessageDigest.getInstance("SHA-256")
    var bytesReceived: Long = 0
        private set

    fun onChunk(data: ByteArray) {
        bytesReceived += data.size
        if (bytesReceived > expectedSize) {
            throw IOException("Transfer $transferId overran expected size $expectedSize")
        }
        digest.update(data)
        out.write(data)
    }

    /** Call on FileDone. Closes [out]. Throws if size or hash don't match. */
    fun finish() {
        out.flush()
        out.close()
        if (bytesReceived != expectedSize) {
            throw IOException("Transfer $transferId incomplete: $bytesReceived/$expectedSize bytes")
        }
        val actual = digest.digest()
        if (!actual.contentEquals(expectedSha256)) {
            throw IOException(
                "Transfer $transferId hash mismatch: " +
                    "expected ${FileTransfer.hex(expectedSha256)} got ${FileTransfer.hex(actual)}"
            )
        }
    }

    fun abort() {
        try {
            out.close()
        } catch (_: IOException) {
        }
    }
}
