package core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
    fun randomAccessFileSubRangeReadsEmbeddedBag() {
        val bagBytes = ByteArrayOutputStream().also {
            BagWriter.write(mapOf("main.vbc" to byteArrayOf(9, 8, 7), "assets/a.txt" to "ok".toByteArray()), it)
        }.toByteArray()

        val temp = File.createTempFile("velo-bag-subrange", ".bin")
        try {
            val prefix = ByteArray(123) { 0x42 }
            val suffix = ByteArray(45) { 0x11 }
            temp.writeBytes(prefix + bagBytes + suffix)

            val raf = RandomAccessFile(temp, "r")
            val source = RandomAccessFileBagSource(raf, baseOffset = prefix.size.toLong(), length = bagBytes.size.toLong())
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
            val assets = VeloAssets.create(store)
            assertTrue(assets.exists("hello.txt"))
            assertEquals(5, assets.size("hello.txt"))
            assertEquals("world", assets.readText("hello.txt"))
            assertContentEquals(byteArrayOf(10, 20, 30), assets.readBytes("sub/bin.dat"))
            assertEquals(listOf("hello.txt", "sub"), assets.list("").toList())
            assertEquals(listOf("bin.dat"), assets.list("sub").toList())
            assertFailsWith<IllegalArgumentException> { assets.exists("../escape") }

            // NativeDescriptor introspection check for VeloAssets (plain & factory registration)
            val registry = NativeRegistry().register("Assets", VeloAssets::class) { VeloAssets.create(store) }
            val desc = registry.descriptor("Assets")
            assertNotNull(desc)
            assertEquals(setOf("exists", "size", "list", "readText", "readBytes"), desc.methods.keys)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun collectDirectoryRejectsEscapingAndDirectorySymlinks() {
        val outer = Files.createTempDirectory("velo-bag-sym-outer").toFile()
        val assets = File(outer, "assets").apply { mkdirs() }
        val secret = File(outer, "secret.txt").apply { writeText("top-secret") }
        val okFile = File(assets, "ok.txt").apply { writeText("ok") }
        try {
            // Escaping file symlink must be rejected.
            val escapeLink = File(assets, "leak.txt").toPath()
            Files.createSymbolicLink(escapeLink, secret.toPath())
            assertFailsWith<IllegalArgumentException> {
                BagWriter.collectDirectory(assets, VeloBundle.ASSETS_PREFIX)
            }
            Files.delete(escapeLink)

            // Directory symlink must be rejected (prevents cycles and escapes).
            val subDir = File(assets, "sub").apply { mkdirs() }
            val dirLink = File(assets, "sub-link").toPath()
            Files.createSymbolicLink(dirLink, subDir.toPath())
            assertFailsWith<IllegalArgumentException> {
                BagWriter.collectDirectory(assets, VeloBundle.ASSETS_PREFIX)
            }
            Files.delete(dirLink)

            // Regular file (and in-root file symlink) pack cleanly.
            val inRootLink = File(assets, "alias.txt").toPath()
            Files.createSymbolicLink(inRootLink, okFile.toPath())
            val collected = BagWriter.collectDirectory(assets, VeloBundle.ASSETS_PREFIX).map { it.path }.sorted()
            assertEquals(listOf("assets/alias.txt", "assets/ok.txt"), collected)
        } finally {
            outer.deleteRecursively()
        }
    }

    @Test
    fun packIntoAssetsDirSkipsOutputAndPreservesRebuildIntegrity() {
        val project = Files.createTempDirectory("velo-bag-self-out").toFile()
        val assets = File(project, "assets").apply { mkdirs() }
        try {
            File(assets, "sprite.bin").writeBytes(byteArrayOf(1, 2, 3))
            File(project, "meta.json").writeText("""{"id":"demo"}""")
            val outBag = File(assets, "out.bag")
            val program = SerializedProgram(natives = emptyList(), frames = emptyList())

            // First build writes assets/out.bag; second build must not pack out.bag into itself or fail.
            VeloBundle.pack(program, project, outBag)
            VeloBundle.pack(program, project, outBag)

            BagReader.open(outBag).use { bag ->
                assertEquals(listOf("assets/sprite.bin", "main.vbc", "meta.json"), bag.entries.map { it.path })
                assertContentEquals(byteArrayOf(1, 2, 3), bag.readBytes("assets/sprite.bin"))
                assertEquals("""{"id":"demo"}""", bag.readText("meta.json"))
            }
        } finally {
            project.deleteRecursively()
        }
    }

    @Test
    fun repackPreservesAllEntriesIncludingInPlace() {
        val dir = Files.createTempDirectory("velo-bag-repack").toFile()
        try {
            val src = File(dir, "app.bag")
            val copy = File(dir, "copy.bag")
            BagWriter.write(
                mapOf(
                    VeloBundle.ENTRY_MAIN to byteArrayOf(0x5e, 0x10, 13, 3),
                    VeloBundle.ENTRY_META to """{"id":"app"}""".toByteArray(),
                    "assets/a.txt" to "alpha".toByteArray(),
                    "assets/sub/b.bin" to byteArrayOf(9, 8, 7),
                ),
                src,
            )

            BagReader.open(src).use { bag -> VeloBundle.repack(bag, copy) }
            assertContentEquals(src.readBytes(), copy.readBytes())

            // In-place repack into the same file must succeed atomically without data loss.
            val before = src.readBytes()
            BagReader.open(src).use { bag -> VeloBundle.repack(bag, src) }
            assertContentEquals(before, src.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun closeDefersClosingSourceUntilInFlightReadsFinish() {
        val raw = ByteArrayOutputStream().also {
            BagWriter.write(mapOf("assets/a.txt" to "payload".toByteArray()), it)
        }.toByteArray()

        val enteredRead = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val closes = AtomicInteger(0)
        val blockingSource = object : BagSource {
            private val delegate = ByteArrayBagSource(raw)
            override val length: Long get() = delegate.length
            override fun readAt(offset: Long, length: Int): ByteArray {
                // Only block on payload reads (after header/TOC open).
                if (length == 7) {
                    enteredRead.countDown()
                    assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                }
                if (closes.get() > 0) throw IOException("Source closed during active read")
                return delegate.readAt(offset, length)
            }
            override fun close() {
                closes.incrementAndGet()
            }
        }

        val reader = BagReader.open(blockingSource)
        val result = AtomicReference<String>()
        val error = AtomicReference<Throwable>()
        val t = Thread {
            try {
                result.set(reader.readText("assets/a.txt"))
            } catch (e: Throwable) {
                error.set(e)
            }
        }
        t.start()
        assertTrue(enteredRead.await(5, TimeUnit.SECONDS))

        // Close while the background read is mid-flight: source must NOT close yet,
        // and any NEW read/stream started after close() must be rejected immediately.
        reader.close()
        assertEquals(0, closes.get())
        assertFailsWith<IOException> { reader.readBytes("assets/a.txt") }
        assertFailsWith<IOException> { reader.openStream(reader.entry("assets/a.txt")!!) }

        allowFinish.countDown()
        t.join(5000)

        assertNull(error.get())
        assertEquals("payload", result.get())
        assertEquals(1, closes.get())
        assertFailsWith<IOException> { reader.readBytes("assets/a.txt") }
    }

    @Test
    fun interruptedThreadReadingFileBagDoesNotCloseSharedArchive() {
        val temp = File.createTempFile("velo-bag-interrupt", ".bag")
        try {
            BagWriter.write(mapOf("assets/a.txt" to "still-alive".toByteArray()), temp)
            BagReader.open(temp).use { reader ->
                // Simulate reading on an interrupted thread (e.g. Stop pressed during read).
                val readFromInterrupted = AtomicReference<String>()
                val worker = Thread {
                    Thread.currentThread().interrupt()
                    readFromInterrupted.set(reader.readText("assets/a.txt"))
                }
                worker.start()
                worker.join(5000)
                assertEquals("still-alive", readFromInterrupted.get())

                // Subsequent reads on a fresh thread (e.g. "Run again") must still succeed.
                assertEquals("still-alive", reader.readText("assets/a.txt"))
            }
        } finally {
            temp.delete()
        }
    }

    @Test
    fun packRejectsEscapingMetaJsonAndAssetsSymlinks() {
        val outer = Files.createTempDirectory("velo-bag-meta-sym").toFile()
        val project = File(outer, "project").apply { mkdirs() }
        val secret = File(outer, "secret.json").apply { writeText("""{"secret":true}""") }
        val outsideDir = File(outer, "outside").apply {
            mkdirs()
            File(this, "leak.txt").writeText("leak")
        }
        try {
            val program = SerializedProgram(natives = emptyList(), frames = emptyList())
            val metaLink = File(project, VeloBundle.ENTRY_META).toPath()
            Files.createSymbolicLink(metaLink, secret.toPath())
            assertFailsWith<IllegalArgumentException> {
                VeloBundle.pack(program, project, File(outer, "out.bag"))
            }
            Files.delete(metaLink)

            val assetsLink = File(project, "assets").toPath()
            Files.createSymbolicLink(assetsLink, outsideDir.toPath())
            assertFailsWith<IllegalArgumentException> {
                VeloBundle.pack(program, project, File(outer, "out.bag"))
            }
        } finally {
            outer.deleteRecursively()
        }
    }

    @Test
    fun bagListOrderMatchesDirAssetStore() {
        val project = Files.createTempDirectory("velo-bag-list-order").toFile()
        val assets = File(project, "assets").apply { mkdirs() }
        try {
            File(assets, "a").mkdirs()
            File(assets, "a/child.txt").writeText("1")
            File(assets, "a-b.txt").writeText("2")
            File(assets, "a.txt").writeText("3")
            File(assets, "b.txt").writeText("4")

            val dirOrder = DirAssetStore(assets).list("").toList()
            val outBag = File(project, "out.bag")
            VeloBundle.pack(SerializedProgram(emptyList(), emptyList()), project, outBag)
            val bagOrder = BagReader.open(outBag).use { VeloBundle.assetStore(it).list("").toList() }

            assertEquals(listOf("a", "a-b.txt", "a.txt", "b.txt"), dirOrder)
            assertEquals(dirOrder, bagOrder)
        } finally {
            project.deleteRecursively()
        }
    }

    @Test
    fun collectDirectoryAppliesIncludeFilter() {
        val dir = Files.createTempDirectory("velo-bag-filter").toFile()
        try {
            File(dir, "sub").mkdirs()
            File(dir, "keep.txt").writeText("yes")
            File(dir, "skip.tmp").writeText("no")
            File(dir, "sub/keep2.txt").writeText("yes2")
            File(dir, "sub/skip2.tmp").writeText("no2")

            val collected = BagWriter.collectDirectory(
                dir = dir,
                prefix = VeloBundle.ASSETS_PREFIX,
                include = { !it.endsWith(".tmp") },
            ).map { it.path }.sorted()

            assertEquals(listOf("assets/keep.txt", "assets/sub/keep2.txt"), collected)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun packSkipsOsMetadataFilesInAssets() {
        val project = Files.createTempDirectory("velo-bag-os-junk").toFile()
        val assets = File(project, "assets").apply { mkdirs() }
        try {
            File(assets, "textures").mkdirs()
            File(assets, "__MACOSX/textures").mkdirs()
            File(assets, ".DS_Store").writeBytes(byteArrayOf(1, 2, 3))
            File(assets, "textures/.DS_Store").writeBytes(byteArrayOf(4, 5, 6))
            File(assets, "textures/._hero.webp").writeBytes(byteArrayOf(7, 8))
            File(assets, "Thumbs.db").writeBytes(byteArrayOf(9))
            File(assets, "textures/Desktop.ini").writeText("[.ShellClassInfo]")
            File(assets, "__MACOSX/textures/hero.webp").writeBytes(byteArrayOf(10))
            File(assets, "textures/hero.webp").writeBytes(byteArrayOf(11, 12))
            File(assets, ".keep").writeText("ok")

            val outBag = File(project, "out.bag")
            VeloBundle.pack(SerializedProgram(emptyList(), emptyList()), project, outBag)

            BagReader.open(outBag).use { bag ->
                assertEquals(
                    listOf("assets/.keep", "assets/textures/hero.webp", "main.vbc"),
                    bag.entries.map { it.path },
                )
            }
        } finally {
            project.deleteRecursively()
        }
    }
}
