package org.velo.android.engine

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import core.BagSource
import java.io.Closeable
import java.io.EOFException
import java.io.FileDescriptor
import java.io.IOException

/**
 * Android [BagSource] backed by POSIX `pread(2)` ([Os.pread]).
 *
 * Unlike NIO `FileChannel` (`InterruptibleChannel`), `pread` is positional (lock-free across
 * threads) and never closes the underlying [FileDescriptor] when a calling thread is
 * interrupted (e.g. pressing Stop while reading) — keeping the archive intact for concurrent
 * actors and subsequent re-runs.
 */
class PreadBagSource(
    private val fd: FileDescriptor,
    private val baseOffset: Long,
    override val length: Long,
    private val owner: Closeable,
) : BagSource {

    init {
        require(baseOffset >= 0L && length >= 0L) {
            "Invalid bag range: baseOffset=$baseOffset length=$length"
        }
    }

    override fun readAt(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset > this.length - length) {
            throw EOFException("Bag read out of bounds: offset=$offset length=$length total=${this.length}")
        }
        if (length == 0) return ByteArray(0)
        val out = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val n = try {
                Os.pread(fd, out, filled, length - filled, baseOffset + offset + filled)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                throw IOException("pread failed at offset ${baseOffset + offset + filled}: ${e.message}", e)
            }
            if (n <= 0) {
                throw EOFException("Unexpected EOF reading bag at offset ${baseOffset + offset + filled}")
            }
            filled += n
        }
        return out
    }

    override fun close() {
        owner.close()
    }
}
