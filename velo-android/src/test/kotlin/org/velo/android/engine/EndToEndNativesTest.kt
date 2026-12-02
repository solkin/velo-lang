package org.velo.android.engine

import compiler.VeloCompiler
import core.AssetBinding
import core.BagReader
import core.BagWriter
import core.Bytecode
import core.NativeRegistry
import core.VeloAssets
import core.VeloBundle
import org.junit.Assert.assertEquals
import org.junit.Test
import vm3.VeloRuntime
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

/**
 * End-to-end host test: compiles a `.vel` program that exercises Terminal + Time +
 * FileSystem against the app's natives, then runs it on [VeloRuntime] with the same
 * registry — exactly the path a file-picked `.vbc` takes on the device, minus Android.
 * Proves the natives both link and execute, not just that they introspect.
 */
class EndToEndNativesTest {

    private fun registry() = NativeRegistry()
        .register("Terminal", AndroidTerminal::class)
        .register("Time", VeloTime::class)
        .register("FileSystem", VeloFileSystem::class)
        .register("Http", VeloHttp::class)
        .register("Socket", VeloSocket::class)
        .register("Assets", VeloAssets::class)

    @Test
    fun runsProgramUsingTerminalAndFileSystem() {
        val dataFile = File.createTempFile("velo-e2e", ".txt").apply { delete() }
        val path = dataFile.absolutePath.replace("\\", "\\\\")

        val source = """
            Terminal term = new Terminal();
            FileSystem fs = new FileSystem();
            Time time = new Time();
            time.sleep(1);
            fs.write("$path", "hello-velo");
            term.print(fs.read("$path"));
        """.trimIndent()

        val velFile = File.createTempFile("velo-e2e", ".vel").apply { writeText(source) }

        try {
            val registry = registry()
            val program = VeloCompiler(registry).compile(velFile.absolutePath)
                ?: error("compilation failed")

            val output = StringBuilder()
            val binding = TerminalBinding(onOutput = { output.append(it) }, stdin = HostStdin())
            AndroidTerminal.current.set(binding)
            try {
                VeloRuntime(registry).run(program)
            } finally {
                AndroidTerminal.current.remove()
            }

            assertEquals("hello-velo", output.toString())
        } finally {
            velFile.delete()
            dataFile.delete()
        }
    }

    @Test
    fun runsBagBundleWithAssetsFromMainAndActorThreads() {
        val source = """
            Terminal term = new Terminal();
            Assets assets = new Assets();

            actor class Loader() {
                func readHeader() int {
                    Assets a = new Assets();
                    array[byte] raw = a.readBytes("sprites/tile.bin");
                    return raw.len() * 100 + raw[0].int();
                };
            };

            term.print(assets.exists("text/greeting.txt").str());
            term.print("|");
            term.print(assets.readText("text/greeting.txt"));
            term.print("|");
            term.print(assets.list("").len().str());
            term.print("|");
            actor[Loader] loader = new Loader();
            int code = await async loader.readHeader();
            term.print(code.str());
        """.trimIndent()

        val velFile = File.createTempFile("velo-bag-e2e", ".vel").apply { writeText(source) }
        try {
            val registry = registry()
            val compiled = VeloCompiler(registry).compile(velFile.absolutePath)
                ?: error("compilation failed")
            val vbcBytes = ByteArrayOutputStream().also { baos ->
                DataOutputStream(baos).use { Bytecode.write(compiled, it) }
            }.toByteArray()

            val bagBytes = ByteArrayOutputStream().also { baos ->
                BagWriter.write(
                    mapOf(
                        VeloBundle.ENTRY_MAIN to vbcBytes,
                        "assets/text/greeting.txt" to "hi-bag".toByteArray(),
                        "assets/sprites/tile.bin" to byteArrayOf(7, 8, 9),
                    ),
                    baos,
                )
            }.toByteArray()

            val output = StringBuilder()
            BagReader.open(bagBytes).use { bag ->
                val loaded = VeloBundle.readMainProgram(bag)
                val store = VeloBundle.assetStore(bag)
                val binding = TerminalBinding(onOutput = { output.append(it) }, stdin = HostStdin())
                AndroidTerminal.current.set(binding)
                AssetBinding.set(store)
                try {
                    VeloRuntime(registry)
                        .actorPlacement { AndroidActorDispatcherFactory(parallelism = 1, assetStore = store) }
                        .run(loaded)
                } finally {
                    AndroidTerminal.current.remove()
                    AssetBinding.remove()
                }
            }

            assertEquals("true|hi-bag|2|307", output.toString())
        } finally {
            velFile.delete()
        }
    }
}
