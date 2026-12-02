package core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.StandardOpenOption

/** Metadata for one file stored inside a `.bag` archive. */
data class BagEntry(
    val path: String,
    val flags: Int,
    val offset: Long,
    val size: Long,
)

/** Random-access byte source backing a [BagReader]. Implementations must be thread-safe for [readAt]. */
interface BagSource : Closeable {
    val length: Long
    fun readAt(offset: Long, length: Int): ByteArray
}

/** In-memory [BagSource] over a raw byte array. */
class ByteArrayBagSource(private val bytes: ByteArray) : BagSource {
    override val length: Long get() = bytes.size.toLong()

    override fun readAt(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset > bytes.size - length) {
            throw EOFException("Bag read out of bounds: offset=$offset length=$length total=${bytes.size}")
        }
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
    }

    override fun close() {}
}

/**
 * Random-access [BagSource] over a [FileChannel] (supports plain files, Android
 * `ParcelFileDescriptor` and APK `AssetFileDescriptor` sub-ranges via [baseOffset]/[length]).
 */
class FileChannelBagSource(
    private val channel: FileChannel,
    private val baseOffset: Long = 0L,
    override val length: Long = channel.size() - baseOffset,
    private val owner: Closeable = channel,
) : BagSource {
    override fun readAt(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset > this.length - length) {
            throw EOFException("Bag read out of bounds: offset=$offset length=$length total=${this.length}")
        }
        if (length == 0) return ByteArray(0)
        val out = ByteArray(length)
        val buf = ByteBuffer.wrap(out)
        var pos = baseOffset + offset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n < 0) throw EOFException("Unexpected EOF reading bag at offset $pos")
            pos += n
        }
        return out
    }

    override fun close() {
        owner.close()
    }
}

/** One input file to pack into a `.bag` archive. */
class BagInput(
    val path: String,
    val size: Long,
    val openStream: () -> InputStream,
) {
    init {
        require(size >= 0L) { "Bag entry '$path' has negative size $size" }
    }
}

/** Format constants and path rules shared by [BagReader] and [BagWriter] (see `spec/velo-bag.yaml`). */
object BagFormat {
    const val MAGIC: Int = 0x56424147 // ASCII "VBAG"
    const val VERSION_MAJOR: Int = 1
    const val VERSION_MINOR: Int = 0
    const val HEADER_SIZE: Int = 12
    const val MIN_ENTRY_SIZE: Int = 20 // u16 pathLen + >=1 byte path + u8 flags + u64 offset + u64 size
    const val PAYLOAD_ALIGN: Long = 8L
    const val FLAG_RAW: Int = 0

    /** True if [header] starts with the 4-byte `.bag` magic (`"VBAG"`). */
    fun isBag(header: ByteArray): Boolean =
        header.size >= 4 &&
            header[0] == 0x56.toByte() &&
            header[1] == 0x42.toByte() &&
            header[2] == 0x41.toByte() &&
            header[3] == 0x47.toByte()

    /** True if [file] begins with the `.bag` magic. */
    fun isBag(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        val magic = ByteArray(4)
        FileInputStream(file).use { input ->
            if (input.read(magic) != 4) return false
        }
        return isBag(magic)
    }

    /** Validate a normalized relative POSIX path (no leading/trailing `/`, `.`/`..`, `\`, NUL). */
    fun validatePath(path: String): ByteArray {
        require(path.isNotEmpty()) { "Bag path must not be empty" }
        require(!path.startsWith('/') && !path.endsWith('/')) {
            "Bag path must not start or end with '/': '$path'"
        }
        require(!path.contains('\\') && !path.contains('\u0000')) {
            "Bag path contains illegal character: '$path'"
        }
        var start = 0
        while (start <= path.length) {
            val slash = path.indexOf('/', start)
            val end = if (slash < 0) path.length else slash
            val segLen = end - start
            require(segLen > 0) { "Bag path contains empty segment ('//'): '$path'" }
            if ((segLen == 1 && path[start] == '.') ||
                (segLen == 2 && path[start] == '.' && path[start + 1] == '.')
            ) {
                throw IllegalArgumentException("Bag path must not contain '.' or '..': '$path'")
            }
            if (slash < 0) break
            start = slash + 1
        }
        val bytes = path.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 0xFFFF) { "Bag path exceeds 65535 UTF-8 bytes: '$path'" }
        return bytes
    }

    /** Decode strict UTF-8 (rejects malformed byte sequences). */
    fun decodeStrictUtf8(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw IOException("Invalid UTF-8 path in bag TOC", e)
        }
    }

    /** Unsigned lexicographic byte comparison (matches `spec/velo-bag.yaml` TOC order). */
    fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }
}

/**
 * Lazy random-access reader for `.bag` archives (`spec/velo-bag.yaml`).
 *
 * Reads and validates only the header + sorted TOC on [open]; entry payloads are read
 * on demand from [source] via O(log N) binary search. Thread-safe once opened.
 */
class BagReader private constructor(
    private val source: BagSource,
    val entries: List<BagEntry>,
    private val pathBytes: List<ByteArray>,
) : Closeable {

    fun entry(path: String): BagEntry? {
        val idx = indexOf(path.toByteArray(Charsets.UTF_8))
        return if (idx >= 0) entries[idx] else null
    }

    fun exists(path: String): Boolean = entry(path) != null

    fun readBytes(path: String): ByteArray {
        val e = entry(path) ?: throw IOException("Bag entry not found: $path")
        return readBytes(e)
    }

    fun readBytes(entry: BagEntry): ByteArray {
        if (entry.size > Int.MAX_VALUE.toLong()) {
            throw IOException("Bag entry '${entry.path}' is too large (${entry.size} bytes)")
        }
        return source.readAt(entry.offset, entry.size.toInt())
    }

    fun readText(path: String): String = readBytes(path).toString(Charsets.UTF_8)

    /** Direct children (file and subdirectory names) under [dir] (`""` for root), deduplicated and sorted. */
    fun list(dir: String): List<String> {
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        var i = lowerBound(prefix.toByteArray(Charsets.UTF_8))
        val result = ArrayList<String>()
        var lastAdded: String? = null
        while (i < entries.size) {
            val path = entries[i].path
            if (!path.startsWith(prefix)) break
            val slash = path.indexOf('/', prefix.length)
            val child = if (slash < 0) path.substring(prefix.length) else path.substring(prefix.length, slash)
            if (child != lastAdded) {
                result.add(child)
                lastAdded = child
            }
            i++
        }
        return result
    }

    private fun indexOf(key: ByteArray): Int {
        var lo = 0
        var hi = pathBytes.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = BagFormat.compareUnsigned(pathBytes[mid], key)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun lowerBound(key: ByteArray): Int {
        var lo = 0
        var hi = pathBytes.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (BagFormat.compareUnsigned(pathBytes[mid], key) < 0) lo = mid + 1 else hi = mid
        }
        return lo
    }

    override fun close() {
        source.close()
    }

    companion object {

        fun open(file: File): BagReader {
            val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
            return open(FileChannelBagSource(channel))
        }

        fun open(bytes: ByteArray): BagReader = open(ByteArrayBagSource(bytes))

        fun open(source: BagSource): BagReader {
            try {
                val entryCount = readAndValidateHeader(source)
                val tocStream = SourceInputStream(source, BagFormat.HEADER_SIZE.toLong())
                val data = DataInputStream(BufferedInputStream(tocStream, 8192))
                val entries = ArrayList<BagEntry>(entryCount)
                val rawPaths = ArrayList<ByteArray>(entryCount)
                var prevPath: ByteArray? = null
                var tocEnd = BagFormat.HEADER_SIZE.toLong()

                for (i in 0 until entryCount) {
                    val pathLen = data.readUnsignedShort()
                    if (pathLen == 0) throw IOException("Empty path in bag TOC entry #$i")
                    val pBytes = ByteArray(pathLen)
                    data.readFully(pBytes)
                    val path = BagFormat.decodeStrictUtf8(pBytes)
                    try {
                        BagFormat.validatePath(path)
                    } catch (e: IllegalArgumentException) {
                        throw IOException(e.message, e)
                    }
                    if (prevPath != null && BagFormat.compareUnsigned(prevPath, pBytes) >= 0) {
                        throw IOException("Bag TOC is not strictly sorted at '$path'")
                    }
                    prevPath = pBytes

                    val entryFlags = data.readUnsignedByte()
                    if (entryFlags != BagFormat.FLAG_RAW) {
                        throw IOException("Unsupported bag entry flags $entryFlags for '$path'")
                    }
                    val offset = data.readLong()
                    val size = data.readLong()
                    entries.add(BagEntry(path, entryFlags, offset, size))
                    rawPaths.add(pBytes)
                    tocEnd += 2L + pathLen + 1L + 8L + 8L
                }

                for (e in entries) {
                    if (e.offset < tocEnd || e.size < 0L || e.offset > source.length || e.size > source.length - e.offset) {
                        throw IOException(
                            "Bag entry '${e.path}' out of bounds: offset=${e.offset} size=${e.size} " +
                                "tocEnd=$tocEnd fileLen=${source.length}"
                        )
                    }
                }
                return BagReader(source, entries, rawPaths)
            } catch (t: Throwable) {
                runCatching { source.close() }
                throw t
            }
        }

        private fun readAndValidateHeader(source: BagSource): Int {
            if (source.length < BagFormat.HEADER_SIZE) {
                throw IOException("Truncated bag header (${source.length} bytes)")
            }
            val header = DataInputStream(source.readAt(0L, BagFormat.HEADER_SIZE).inputStream())
            val magic = header.readInt()
            if (magic != BagFormat.MAGIC) {
                throw IOException("Invalid bag magic: 0x${magic.toUInt().toString(16)}")
            }
            val major = header.readUnsignedByte()
            if (major != BagFormat.VERSION_MAJOR) {
                throw IOException("Unsupported bag version: $major (expected ${BagFormat.VERSION_MAJOR})")
            }
            header.readUnsignedByte() // versionMinor — accepted for forward compatibility
            val flags = header.readUnsignedShort()
            if (flags != 0) {
                throw IOException("Unsupported bag header flags: 0x${flags.toString(16)}")
            }
            val entryCount = header.readInt()
            if (entryCount < 0) {
                throw IOException("Invalid bag entry count: $entryCount")
            }
            val maxPossibleEntries = (source.length - BagFormat.HEADER_SIZE) / BagFormat.MIN_ENTRY_SIZE
            if (entryCount.toLong() > maxPossibleEntries) {
                throw IOException("Bag entry count ($entryCount) exceeds archive size (${source.length} bytes)")
            }
            return entryCount
        }
    }
}

/** Deterministic writer for `.bag` archives (`spec/velo-bag.yaml`). */
object BagWriter {

    private const val COPY_BUFFER_SIZE = 16 * 1024

    fun write(entries: Map<String, ByteArray>, file: File) {
        val inputs = entries.map { (path, bytes) -> BagInput(path, bytes.size.toLong()) { bytes.inputStream() } }
        write(inputs, file)
    }

    fun write(entries: Map<String, ByteArray>, out: OutputStream) {
        val inputs = entries.map { (path, bytes) -> BagInput(path, bytes.size.toLong()) { bytes.inputStream() } }
        write(inputs, out)
    }

    fun write(inputs: List<BagInput>, file: File) {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { fos ->
            BufferedOutputStream(fos, COPY_BUFFER_SIZE).use { bos ->
                write(inputs, bos)
            }
        }
    }

    fun write(inputs: List<BagInput>, out: OutputStream) {
        class Prepared(val input: BagInput, val pathBytes: ByteArray)

        val sorted = inputs
            .map { Prepared(it, BagFormat.validatePath(it.path)) }
            .sortedWith { a, b -> BagFormat.compareUnsigned(a.pathBytes, b.pathBytes) }

        for (i in 1 until sorted.size) {
            if (BagFormat.compareUnsigned(sorted[i - 1].pathBytes, sorted[i].pathBytes) == 0) {
                throw IllegalArgumentException("Duplicate bag entry path: '${sorted[i].input.path}'")
            }
        }

        var tocSize = BagFormat.HEADER_SIZE.toLong()
        for (p in sorted) tocSize += 2L + p.pathBytes.size + 1L + 8L + 8L

        val offsets = LongArray(sorted.size)
        var cursor = alignUp(tocSize, BagFormat.PAYLOAD_ALIGN)
        for (i in sorted.indices) {
            offsets[i] = cursor
            cursor = alignUp(cursor + sorted[i].input.size, BagFormat.PAYLOAD_ALIGN)
        }

        val data = DataOutputStream(out)
        data.writeInt(BagFormat.MAGIC)
        data.writeByte(BagFormat.VERSION_MAJOR)
        data.writeByte(BagFormat.VERSION_MINOR)
        data.writeShort(0) // flags
        data.writeInt(sorted.size)

        for (i in sorted.indices) {
            val p = sorted[i]
            data.writeShort(p.pathBytes.size)
            data.write(p.pathBytes)
            data.writeByte(BagFormat.FLAG_RAW)
            data.writeLong(offsets[i])
            data.writeLong(p.input.size)
        }

        var written = tocSize
        val buf = ByteArray(COPY_BUFFER_SIZE)
        for (i in sorted.indices) {
            val pad = (offsets[i] - written).toInt()
            for (k in 0 until pad) data.writeByte(0)
            written += pad

            val entry = sorted[i].input
            var remaining = entry.size
            entry.openStream().use { stream ->
                while (remaining > 0L) {
                    val want = minOf(remaining, buf.size.toLong()).toInt()
                    val n = stream.read(buf, 0, want)
                    if (n < 0) {
                        throw IOException("Bag input '${entry.path}' shorter than declared size ${entry.size}")
                    }
                    data.write(buf, 0, n)
                    remaining -= n
                    written += n
                }
            }
        }
        data.flush()
    }

    /** Collect every regular file under [dir] into [BagInput] entries prefixed with [prefix]. */
    fun collectDirectory(dir: File, prefix: String = ""): List<BagInput> {
        if (!dir.isDirectory) return emptyList()
        val rootPath = dir.toPath()
        val result = ArrayList<BagInput>()
        dir.walkTopDown().filter { it.isFile }.forEach { file ->
            val rel = rootPath.relativize(file.toPath()).toString().replace(File.separatorChar, '/')
            val fullPath = if (prefix.isEmpty()) rel else "$prefix$rel"
            result.add(BagInput(fullPath, file.length()) { FileInputStream(file) })
        }
        return result
    }

    private fun alignUp(value: Long, align: Long): Long {
        val rem = value % align
        return if (rem == 0L) value else value + (align - rem)
    }
}

/** Sequential [InputStream] adapter over a [BagSource], used only while parsing the TOC. */
private class SourceInputStream(
    private val source: BagSource,
    private var pos: Long,
) : InputStream() {
    override fun read(): Int {
        if (pos >= source.length) return -1
        val b = source.readAt(pos, 1)[0]
        pos += 1
        return b.toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val remaining = source.length - pos
        if (remaining <= 0L) return -1
        val toRead = minOf(len.toLong(), remaining).toInt()
        val chunk = source.readAt(pos, toRead)
        System.arraycopy(chunk, 0, b, off, toRead)
        pos += toRead
        return toRead
    }
}
