package integration

import Audio
import Sound
import compiler.VeloCompiler
import core.BagReader
import core.BagWriter
import core.Bytecode
import core.NativeRegistry
import core.VeloAssets
import core.VeloBundle
import main as cliMain
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class AssetsBagTest {

    class ByteConsumer {
        fun checksum(bytes: ByteArray): Int {
            var sum = 0
            for (b in bytes) sum += (b.toInt() and 0xFF)
            return sum
        }
    }

    @Test
    fun assetsAndByteArrayFastPathWorkOnVmAndVm3() {
        val source = """
            Assets assets = new Assets();
            ByteConsumer consumer = new ByteConsumer();
            array[byte] raw = assets.readBytes("bin/sample.dat");
            int sum = consumer.checksum(raw);
            str txt = assets.readText("hello.txt");
            bool missing = assets.exists("main.vbc");
            Terminal term = new Terminal();
            term.print(txt.con(":").con(sum.str()).con(":").con(missing.str()));
        """.trimIndent()

        val velFile = File.createTempFile("velo-assets-test", ".vel").apply { writeText(source) }
        try {
            val outVm1 = StringBuilder()
            val outVm3 = StringBuilder()

            val compileRegistry = NativeRegistry()
                .register("Terminal", CaptureTerminal::class)
                .register("Assets", VeloAssets::class)
                .register("ByteConsumer", ByteConsumer::class)

            val compiled = VeloCompiler(compileRegistry).compile(velFile.absolutePath)
                ?: error("compilation failed")
            val vbcBytes = ByteArrayOutputStream().also { baos ->
                DataOutputStream(baos).use { Bytecode.write(compiled, it) }
            }.toByteArray()

            val bagBytes = ByteArrayOutputStream().also { baos ->
                BagWriter.write(
                    mapOf(
                        VeloBundle.ENTRY_MAIN to vbcBytes,
                        "assets/hello.txt" to "velo".toByteArray(),
                        "assets/bin/sample.dat" to byteArrayOf(10, 20, 30, 0xFF.toByte()),
                    ),
                    baos,
                )
            }.toByteArray()

            BagReader.open(bagBytes).use { bag ->
                val loaded = VeloBundle.readMainProgram(bag)
                val store = VeloBundle.assetStore(bag)
                val runRegistry = NativeRegistry()
                    .register("Terminal", CaptureTerminal::class)
                    .register("Assets", VeloAssets::class) { VeloAssets.create(store) }
                    .register("ByteConsumer", ByteConsumer::class)

                CaptureTerminal.sink = outVm1
                vm.VeloRuntime(runRegistry).run(loaded)

                CaptureTerminal.sink = outVm3
                vm3.VeloRuntime(runRegistry).run(loaded)
            }

            assertEquals("velo:315:false", outVm1.toString())
            assertEquals("velo:315:false", outVm3.toString())
        } finally {
            velFile.delete()
        }
    }

    @Test
    fun audioLoadsWavFromBagAndRejectsCorruptBytes() {
        val source = """
            Assets assets = new Assets();
            Audio audio = new Audio();
            Terminal term = new Terminal();

            Sound sfx = audio.sound(assets.readBytes("sfx/beep.wav"));
            Sound bgm = audio.music(assets.readBytes("sfx/beep.wav"));
            audio.volume(70);
            sfx.volume(80).loop(false);
            bgm.volume(50).loop(true);
            bool before = bgm.isPlaying();
            audio.stopAll();
            sfx.dispose();
            bgm.dispose();

            bool caughtBad = false;
            try {
                audio.sound(assets.readBytes("sfx/bad.bin"));
            } catch (Error e) {
                caughtBad = true;
            };
            term.print(before.str().con(":").con(caughtBad.str()));
        """.trimIndent()

        val velFile = File.createTempFile("velo-audio-test", ".vel").apply { writeText(source) }
        try {
            val registry = NativeRegistry()
                .register("Terminal", CaptureTerminal::class)
                .register("Assets", VeloAssets::class)
                .register(Audio::class)
                .register(Sound::class)

            val compiled = VeloCompiler(registry).compile(velFile.absolutePath)
                ?: error("compilation failed")
            val vbcBytes = ByteArrayOutputStream().also { baos ->
                DataOutputStream(baos).use { Bytecode.write(compiled, it) }
            }.toByteArray()

            val bagBytes = ByteArrayOutputStream().also { baos ->
                BagWriter.write(
                    mapOf(
                        VeloBundle.ENTRY_MAIN to vbcBytes,
                        "assets/sfx/beep.wav" to silentWavBytes(sampleRate = 8000, samples = 80),
                        "assets/sfx/bad.bin" to byteArrayOf(1, 2, 3, 4),
                    ),
                    baos,
                )
            }.toByteArray()

            val outVm1 = StringBuilder()
            val outVm3 = StringBuilder()
            BagReader.open(bagBytes).use { bag ->
                val loaded = VeloBundle.readMainProgram(bag)
                val store = VeloBundle.assetStore(bag)
                val runRegistry = NativeRegistry()
                    .register("Terminal", CaptureTerminal::class)
                    .register("Assets", VeloAssets::class) { VeloAssets.create(store) }
                    .register(Audio::class)
                    .register(Sound::class)

                CaptureTerminal.sink = outVm1
                vm.VeloRuntime(runRegistry).run(loaded)

                CaptureTerminal.sink = outVm3
                vm3.VeloRuntime(runRegistry).run(loaded)
            }

            assertEquals("false:true", outVm1.toString())
            assertEquals("false:true", outVm3.toString())

            // Verify no internal Kotlin methods leak into the native Velo surface.
            assertEquals(setOf("sound", "music", "volume", "stopAll"), registry.descriptor("Audio")!!.methods.keys)
            assertEquals(
                setOf("play", "pause", "stop", "loop", "volume", "isPlaying", "dispose"),
                registry.descriptor("Sound")!!.methods.keys,
            )
            assertEquals(
                setOf("exists", "size", "list", "readText", "readBytes"),
                registry.descriptor("Assets")!!.methods.keys,
            )
        } finally {
            velFile.delete()
        }
    }

    @Test
    fun cliRepackPreservesAssetsAndMetaFromSourceBag() {
        val dir = Files.createTempDirectory("velo-cli-repack").toFile()
        val isolated = Files.createTempDirectory("velo-cli-repack-out").toFile()
        try {
            val assets = File(dir, "assets").apply { mkdirs() }
            File(assets, "note.txt").writeText("kept-in-bag")
            File(dir, "meta.json").writeText("""{"id":"repack-test"}""")
            val vel = File(dir, "program.vel").apply {
                writeText("Terminal t = new Terminal(); Assets a = new Assets(); t.print(a.readText(\"note.txt\"));")
            }

            val firstBag = File(isolated, "app.bag")
            val copiedBag = File(isolated, "copy.bag")
            cliMain(arrayOf(vel.absolutePath, firstBag.absolutePath))
            // `isolated` has no assets/ or meta.json on disk; repacking must preserve entries from app.bag.
            cliMain(arrayOf(firstBag.absolutePath, copiedBag.absolutePath))

            assertContentEquals(firstBag.readBytes(), copiedBag.readBytes())
            BagReader.open(copiedBag).use { bag ->
                assertEquals("""{"id":"repack-test"}""", bag.readText(VeloBundle.ENTRY_META))
                assertEquals("kept-in-bag", bag.readText("assets/note.txt"))
            }
        } finally {
            dir.deleteRecursively()
            isolated.deleteRecursively()
        }
    }

    private fun silentWavBytes(sampleRate: Int, samples: Int): ByteArray {
        val dataSize = samples * 2 // 16-bit mono PCM
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1) // PCM format
        buf.putShort(1) // mono
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2) // byte rate
        buf.putShort(2) // block align
        buf.putShort(16) // bits per sample
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        return buf.array()
    }

    class CaptureTerminal {
        fun print(s: String) {
            sink.append(s)
        }

        companion object {
            var sink: StringBuilder = StringBuilder()
        }
    }
}
