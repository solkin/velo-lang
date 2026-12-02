package core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BagTest {

    @Test
    fun roundTripAndDeterministicLayout() {
        val entriesA = linkedMapOf(
            "assets/sprites/hero.png" to byteArrayOf(1, 2, 3, 4, 5),
            "main.vbc" to byteArrayOf(0x5e, 0x10, 13, 3),
            "assets/levels/01.txt" to "hello\nworld".toByteArray(),
            "assets/empty.bin" to ByteArray(0),
            "assets/привет/файл.txt" to "utf8".toByteArray(),
        )
        val entriesB = linkedMapOf(
            "assets/empty.bin" to ByteArray(0),
            "assets/привет/файл.txt" to "utf8".toByteArray(),
            "main.vbc" to byteArrayOf(0x5e, 0x10, 13, 3),
            "assets/levels/01.txt" to "hello\nworld".toByteArray(),
            "assets/sprites/hero.png" to byteArrayOf(1, 2, 3, 4, 5),
        )

        val outA = ByteArrayOutputStream().also { BagWriter.write(entriesA, it) }.toByteArray()
        val outB = ByteArrayOutputStream().also { BagWriter.write(entriesB, it) }.toByteArray()
        assertContentEquals(outA, outB)
        assertTrue(BagFormat.isBag(outA))

        BagReader.open(outA).use { reader ->
            assertEquals(5, reader.entries.size)
            for (e in reader.entries) {
                assertEquals(0L, e.offset % BagFormat.PAYLOAD_ALIGN, "payload offset should be 8-byte aligned")
            }
            assertContentEquals(byteArrayOf(0x5e, 0x10, 13, 3), reader.readBytes("main.vbc"))
            assertEquals("hello\nworld", reader.readText("assets/levels/01.txt"))
            assertEquals("utf8", reader.readText("assets/привет/файл.txt"))
            assertContentEquals(ByteArray(0), reader.readBytes("assets/empty.bin"))
            assertNull(reader.entry("missing"))

            assertEquals(listOf("assets", "main.vbc"), reader.list(""))
            assertEquals(listOf("empty.bin", "levels", "sprites", "привет"), reader.list("assets"))
            assertEquals(listOf("hero.png"), reader.list("assets/sprites"))
            assertEquals(emptyList(), reader.list("nonexistent"))
        }
    }

    @Test
    fun fileChannelSubRangeReadsEmbeddedBag() {
        val bagBytes = ByteArrayOutputStream().also {
            BagWriter.write(mapOf("main.vbc" to byteArrayOf(9, 8, 7), "assets/a.txt" to "ok".toByteArray()), it)
        }.toByteArray()

        val temp = File.createTempFile("velo-bag-subrange", ".bin")
        try {
            val prefix = ByteArray(123) { 0x42 }
            val suffix = ByteArray(45) { 0x11 }
            temp.writeBytes(prefix + bagBytes + suffix)

            val channel = FileChannel.open(temp.toPath(), StandardOpenOption.READ)
            val source = FileChannelBagSource(channel, baseOffset = prefix.size.toLong(), length = bagBytes.size.toLong())
            BagReader.open(source).use { reader ->
                assertContentEquals(byteArrayOf(9, 8, 7), reader.readBytes("main.vbc"))
                assertEquals("ok", reader.readText("assets/a.txt"))
            }
        } finally {
            temp.delete()
        }
    }

    @Test
    fun emptyBagIsValid() {
        val bytes = ByteArrayOutputStream().also { BagWriter.write(emptyMap(), it) }.toByteArray()
        assertEquals(BagFormat.HEADER_SIZE, bytes.size)
        BagReader.open(bytes).use { reader ->
            assertEquals(0, reader.entries.size)
            assertEquals(emptyList(), reader.list(""))
            assertFalse(reader.exists("anything"))
        }
    }

    @Test
    fun writerRejectsInvalidAndDuplicatePaths() {
        val badPaths = listOf("", "/abs", "dir/", "a//b", ".", "..", "a/../b", "a/./b", "a\\b", "a\u0000b")
        for (p in badPaths) {
            assertFailsWith<IllegalArgumentException>("should reject '$p'") {
                BagWriter.write(mapOf(p to ByteArray(0)), ByteArrayOutputStream())
            }
        }
        assertFailsWith<IllegalArgumentException> {
            BagWriter.write(
                listOf(
                    BagInput("dup.txt", 1) { byteArrayOf(1).inputStream() },
                    BagInput("dup.txt", 1) { byteArrayOf(2).inputStream() },
                ),
                ByteArrayOutputStream(),
            )
        }
    }

    @Test
    fun readerRejectsCorruptOrMaliciousBags() {
        // Bad magic
        assertFailsWith<IOException> { BagReader.open(byteArrayOf(0x5e, 0x10, 13, 3, 0, 0, 0, 0, 0, 0, 0, 0)) }
        // Truncated header
        assertFailsWith<IOException> { BagReader.open(byteArrayOf(0x56, 0x42, 0x41, 0x47)) }

        // Huge entryCount claiming more entries than bytes available
        val hugeCount = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(BagFormat.MAGIC)
                writeByte(1); writeByte(0); writeShort(0)
                writeInt(1_000_000)
            }
        }.toByteArray()
        assertFailsWith<IOException> { BagReader.open(hugeCount) }

        // Unsorted TOC
        val unsorted = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(BagFormat.MAGIC)
                writeByte(1); writeByte(0); writeShort(0)
                writeInt(2)
                writeShort(1); writeBytes("b"); writeByte(0); writeLong(60); writeLong(0)
                writeShort(1); writeBytes("a"); writeByte(0); writeLong(60); writeLong(0)
            }
        }.toByteArray()
        assertFailsWith<IOException> { BagReader.open(unsorted) }

        // Offset + size overflow
        val overflow = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(BagFormat.MAGIC)
                writeByte(1); writeByte(0); writeShort(0)
                writeInt(1)
                writeShort(1); writeBytes("a"); writeByte(0)
                writeLong(Long.MAX_VALUE - 5)
                writeLong(100)
            }
        }.toByteArray()
        assertFailsWith<IOException> { BagReader.open(overflow) }

        // Unknown entry flags
        val badFlags = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(BagFormat.MAGIC)
                writeByte(1); writeByte(0); writeShort(0)
                writeInt(1)
                writeShort(1); writeBytes("a"); writeByte(1)
                writeLong(40); writeLong(0)
            }
        }.toByteArray()
        assertFailsWith<IOException> { BagReader.open(badFlags) }
    }

    @Test
    fun bagAssetStoreIsolatesAssetsSubtree() {
        val bagBytes = ByteArrayOutputStream().also {
            BagWriter.write(
                mapOf(
                    VeloBundle.ENTRY_MAIN to byteArrayOf(1, 2, 3),
                    VeloBundle.ENTRY_META to "{}".toByteArray(),
                    "assets/data.txt" to "secret".toByteArray(),
                    "assets/sprites/hero.png" to byteArrayOf(7, 8, 9),
                ),
                it,
            )
        }.toByteArray()

        BagReader.open(bagBytes).use { reader ->
            val store = VeloBundle.assetStore(reader)
            assertTrue(store.exists("data.txt"))
            assertFalse(store.exists("main.vbc"))
            assertFalse(store.exists("meta.json"))
            assertEquals(6, store.size("data.txt"))
            assertEquals("secret", store.readText("data.txt"))
            assertContentEquals(byteArrayOf(7, 8, 9), store.readBytes("sprites/hero.png"))
            assertEquals(listOf("data.txt", "sprites"), store.list("").toList())
            assertEquals(listOf("hero.png"), store.list("sprites").toList())
            assertFailsWith<IllegalArgumentException> { store.exists("../main.vbc") }
            assertFailsWith<IllegalArgumentException> { store.readBytes("/data.txt") }
        }
    }

    @Test
    fun dirAssetStoreAndVeloAssetsBinding() {
        val dir = Files.createTempDirectory("velo-dir-assets").toFile()
        try {
            File(dir, "sub").mkdirs()
            File(dir, "hello.txt").writeText("world")
            File(dir, "sub/bin.dat").writeBytes(byteArrayOf(10, 20, 30))

            val store = DirAssetStore(dir)
            AssetBinding.withStore(store) {
                val assets = VeloAssets()
                assertTrue(assets.exists("hello.txt"))
                assertEquals(5, assets.size("hello.txt"))
                assertEquals("world", assets.readText("hello.txt"))
                assertContentEquals(byteArrayOf(10, 20, 30), assets.readBytes("sub/bin.dat"))
                assertEquals(listOf("hello.txt", "sub"), assets.list("").toList())
                assertEquals(listOf("bin.dat"), assets.list("sub").toList())
                assertFailsWith<IllegalArgumentException> { assets.exists("../escape") }
            }

            // NativeDescriptor introspection check for VeloAssets
            val registry = NativeRegistry().register("Assets", VeloAssets::class)
            assertNotNull(registry.descriptor("Assets"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
