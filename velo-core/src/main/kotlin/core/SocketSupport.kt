package core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket as JSocket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Tracks a single optional callback slot with strict 1:1 [VeloFunction.retain]
 * / [VeloFunction.release] pairing (defensive against backends whose retain/release
 * is not internally idempotent).
 */
internal class CallbackSlot {
    var fn: VeloFunction? = null
    private var retained = false

    fun set(newFn: VeloFunction, retainNow: Boolean) {
        release()
        fn = newFn
        if (retainNow) {
            newFn.retain()
            retained = true
        }
    }

    fun ensureRetained() {
        val f = fn ?: return
        if (!retained) {
            f.retain()
            retained = true
        }
    }

    fun release() {
        val f = fn
        if (f != null && retained) {
            retained = false
            runCatching { f.release() }
        }
    }
}

internal fun connectTcpSocket(raw: JSocket, host: String, port: Int, timeoutMs: Int) {
    val addr = InetSocketAddress(host, port)
    if (timeoutMs > 0) {
        raw.connect(addr, timeoutMs)
        raw.soTimeout = timeoutMs
    } else {
        raw.connect(addr)
    }
}

/**
 * Wrap an already-connected [raw] TCP socket in TLS with mandatory HTTPS hostname
 * verification and SNI (skipped for IPv4/IPv6 literals per RFC 6066).
 */
internal fun upgradeSocketToTls(
    raw: JSocket,
    serverName: String,
    timeoutMs: Int,
    factory: SSLSocketFactory,
): SSLSocket {
    val ssl = factory.createSocket(raw, serverName, raw.port, true) as SSLSocket
    if (timeoutMs > 0) ssl.soTimeout = timeoutMs
    val params = ssl.sslParameters
    params.endpointIdentificationAlgorithm = "HTTPS"
    if (!isIpLiteral(serverName)) {
        runCatching { SNIHostName(serverName) }.getOrNull()?.let { sni ->
            params.serverNames = listOf(sni)
        }
    }
    ssl.sslParameters = params
    ssl.startHandshake()
    return ssl
}

internal fun isIpLiteral(host: String): Boolean {
    if (host.contains(':')) return true // IPv6 literal
    val parts = host.split('.')
    return parts.size == 4 && parts.all { p ->
        p.isNotEmpty() && p.length <= 3 && p.all { it in '0'..'9' } && p.toInt() in 0..255
    }
}

/**
 * Single shared byte buffer for synchronous socket reads (`readLine`, `read`, `readBytes`).
 *
 * Unlike `BufferedReader` + `BufferedInputStream`:
 *  - Text and binary reads draw from the exact same buffer, so headers followed by binary
 *    payloads in one TCP packet never lose bytes.
 *  - `readLine()` returns immediately on bare `\r` without blocking for a following byte,
 *    and skips a trailing `\n` on the next read if it arrives later (`\r\n` split across packets).
 *  - `read(size)` preserves leading bytes of an incomplete multi-byte UTF-8 sequence across
 *    `SocketTimeoutException` so the next `read()` completes the character cleanly.
 *  - `available()` reads volatile counters without acquiring any monitor held by `read()`.
 */
internal class SocketInputBuffer(private val raw: InputStream) {

    private val buf = ByteArray(8192)
    @Volatile private var pos = 0
    @Volatile private var limit = 0
    private var skipLF = false
    private val utf8Carry = ByteArray(4)
    @Volatile private var utf8CarryLen = 0

    fun available(): Int {
        if (skipLF) {
            if (pos < limit) {
                if (buf[pos] == '\n'.code.toByte()) pos++
                skipLF = false
            } else {
                val rawAvail = runCatching { raw.available() }.getOrDefault(0)
                if (rawAvail > 0) {
                    val toRead = minOf(rawAvail, buf.size)
                    val n = runCatching { raw.read(buf, 0, toRead) }.getOrDefault(0)
                    if (n > 0) {
                        pos = if (buf[0] == '\n'.code.toByte()) 1 else 0
                        limit = n
                        skipLF = false
                    }
                }
            }
        }
        val buffered = (limit - pos).coerceAtLeast(0) + utf8CarryLen
        return buffered + runCatching { raw.available() }.getOrDefault(0)
    }

    fun readBytes(size: Int): ByteArray {
        if (size <= 0) return ByteArray(0)
        if (!consumePendingLF()) return ByteArray(0)

        if (utf8CarryLen > 0) {
            val n = minOf(size, utf8CarryLen)
            val out = utf8Carry.copyOf(n)
            val rem = utf8CarryLen - n
            if (rem > 0) System.arraycopy(utf8Carry, n, utf8Carry, 0, rem)
            utf8CarryLen = rem
            return out
        }

        val avail = limit - pos
        if (avail > 0) {
            val n = minOf(size, avail)
            val out = buf.copyOfRange(pos, pos + n)
            pos += n
            return out
        }

        val out = ByteArray(size)
        val n = raw.read(out, 0, size)
        return if (n > 0) out.copyOf(n) else ByteArray(0)
    }

    fun readLine(): String {
        if (!consumePendingLF()) return ""
        val out = ByteArrayOutputStream()
        if (utf8CarryLen > 0) {
            out.write(utf8Carry, 0, utf8CarryLen)
            utf8CarryLen = 0
        }
        while (true) {
            val b = readByte()
            if (b == -1) break
            if (b == '\n'.code) break
            if (b == '\r'.code) {
                if (pos < limit) {
                    if (buf[pos] == '\n'.code.toByte()) pos++
                } else {
                    // Do not block waiting for a possible '\n'; skip it on the next read if it arrives.
                    skipLF = true
                }
                break
            }
            out.write(b)
        }
        return if (out.size() == 0) "" else out.toString(Charsets.UTF_8.name())
    }

    fun readChars(maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (!consumePendingLF()) return ""

        val out = ByteArrayOutputStream()
        var chars = 0

        while (chars < maxChars) {
            if (utf8CarryLen == 0) {
                val buffered = limit - pos
                if (chars > 0 && buffered <= 0) break

                // Peek lead byte when already buffered so we don't start a multi-byte sequence
                // that would either overflow maxChars (surrogate pair) or block after we already
                // have characters to return.
                if (buffered > 0) {
                    val lead = buf[pos].toInt() and 0xFF
                    val seqLen = utf8SequenceLength(lead)
                    val charUnits = if (seqLen == 4) 2 else 1
                    if (chars > 0 && (chars + charUnits > maxChars || buffered < seqLen)) break
                }

                val b0 = readByte()
                if (b0 == -1) break
                val seqLen = utf8SequenceLength(b0)
                if (seqLen == 1) {
                    out.write(b0)
                    chars += 1
                    continue
                }
                utf8Carry[0] = b0.toByte()
                utf8CarryLen = 1
            }

            // Complete the in-progress multi-byte UTF-8 sequence in utf8Carry.
            // Any SocketTimeoutException here leaves utf8Carry intact for the next read().
            val expectedLen = utf8SequenceLength(utf8Carry[0].toInt() and 0xFF)
            var eof = false
            var invalid = false
            while (utf8CarryLen < expectedLen) {
                val next = readByte()
                if (next == -1) {
                    eof = true
                    break
                }
                if ((next and 0xC0) != 0x80) {
                    // Not a continuation byte: leave it for the next character.
                    pos--
                    invalid = true
                    break
                }
                utf8Carry[utf8CarryLen++] = next.toByte()
            }
            out.write(utf8Carry, 0, utf8CarryLen)
            val charUnits = if (!eof && !invalid && expectedLen == 4) 2 else 1
            utf8CarryLen = 0
            chars += charUnits
            if (eof) break
        }

        return if (out.size() == 0) "" else out.toString(Charsets.UTF_8.name())
    }

    /**
     * Hand off any buffered bytes (and pending `\r\n` skip state) to a non-synchronized
     * stream for the background callback reader so `available()` never contends on `read()`.
     */
    fun detachForPush(): HandoffInputStream {
        if (skipLF && pos < limit && buf[pos] == '\n'.code.toByte()) {
            pos++
            skipLF = false
        }
        val n = (limit - pos).coerceAtLeast(0)
        val prefix = ByteArray(utf8CarryLen + n)
        if (utf8CarryLen > 0) {
            System.arraycopy(utf8Carry, 0, prefix, 0, utf8CarryLen)
            utf8CarryLen = 0
        }
        if (n > 0) {
            System.arraycopy(buf, pos, prefix, prefix.size - n, n)
            pos = limit
        }
        val pendingSkip = skipLF
        skipLF = false
        return HandoffInputStream(prefix, pendingSkip, raw)
    }

    private fun consumePendingLF(): Boolean {
        if (!skipLF) return true
        val b = readByte()
        skipLF = false
        if (b == -1) return false
        if (b != '\n'.code) {
            pos--
        }
        return true
    }

    private fun readByte(): Int {
        if (pos >= limit) {
            val n = raw.read(buf, 0, buf.size)
            if (n <= 0) return -1
            pos = 0
            limit = n
        }
        return buf[pos++].toInt() and 0xFF
    }

    companion object {
        private fun utf8SequenceLength(leadByte: Int): Int = when {
            (leadByte and 0x80) == 0 -> 1
            (leadByte and 0xE0) == 0xC0 -> 2
            (leadByte and 0xF0) == 0xE0 -> 3
            (leadByte and 0xF8) == 0xF0 -> 4
            else -> 1
        }
    }
}

/**
 * Lock-free prefix + raw [InputStream] used by the callback reader thread after
 * transitioning from synchronous reads. Exposes non-blocking [bufferedAvailable]
 * so `Socket.available()` never blocks while the reader thread is inside `read()`.
 */
internal class HandoffInputStream(
    private val prefix: ByteArray,
    private var skipLeadingLF: Boolean,
    private val raw: InputStream,
) : InputStream() {

    @Volatile private var prefixPos = 0

    fun bufferedAvailable(): Int = (prefix.size - prefixPos).coerceAtLeast(0)

    override fun available(): Int =
        bufferedAvailable() + runCatching { raw.available() }.getOrDefault(0)

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n == -1) -1 else single[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (prefixPos < prefix.size) {
            val n = minOf(len, prefix.size - prefixPos)
            System.arraycopy(prefix, prefixPos, b, off, n)
            prefixPos += n
            return n
        }
        if (skipLeadingLF) {
            val first = raw.read()
            skipLeadingLF = false
            if (first == -1) return -1
            if (first != '\n'.code) {
                b[off] = first.toByte()
                return 1
            }
        }
        return raw.read(b, off, len)
    }
}
