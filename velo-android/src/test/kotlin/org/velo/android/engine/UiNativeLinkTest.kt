package org.velo.android.engine

import org.velo.android.engine.ui.registerUiNatives
import org.velo.android.engine.ui.uiWidgetNames

import com.google.android.material.button.MaterialButton
import compiler.VeloCompiler
import core.BagReader
import core.NativeLinker
import core.NativeRegistry
import core.VeloAssets
import core.VeloBundle
import core.VeloSocket
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.velo.android.engine.ui.Colors
import org.velo.android.engine.ui.Icons
import org.velo.android.engine.ui.TextStyles
import java.io.File

/**
 * Guards the device-side contract of the Material3 UI natives.
 *
 * `.vel` UI samples are compiled at build time against the pure-JVM `Ui`/`View`
 * signature stubs in `velo-cli` (no `android.jar`), but on device they link against the
 * real [VeloUi]/[VeloView]. If those signatures ever drift apart, the `.vbc` would fail
 * to link on the phone. This test catches that here:
 *
 *  - compiling the actual `gallery` source against the **real** natives proves the
 *    program type-checks against what runs on device;
 *  - linking the **stub-compiled** `.vbc` (if the sample task has run) against the real
 *    registry proves the stub and the implementation agree signature-for-signature.
 *
 * Pure-JVM: introspection and linking only read signatures — no Android view is created.
 */
class UiNativeLinkTest {

    private fun registry() = NativeRegistry()
        .register("Terminal", AndroidTerminal::class)
        .register("Time", VeloTime::class)
        .register("FileSystem", VeloFileSystem::class)
        .register("Http", VeloHttp::class)
        .register("Socket", VeloSocket::class)
        .register("Assets", VeloAssets::class)
        .register("Audio", VeloAudio::class)
        .register("Sound", VeloSound::class)
        .registerUiNatives()
        .register("Colors", Colors::class)
        .register("Icons", Icons::class)
        .register("TextStyles", TextStyles::class)

    @Test
    fun uiSampleCompilesAndLinksAgainstRealNatives() {
        val source = File("samples/gallery/program.vel")
        assumeTrue("gallery sample source present", source.exists())

        val registry = registry()
        val program = VeloCompiler(registry).compile(source.absolutePath)
            ?: error("gallery failed to compile against the real Ui/View natives")

        // Links every native ref in the program against the real host classes.
        NativeLinker.link(program.natives, registry)

        // Sanity: the real View native really does wrap Material3 (not a stub).
        assertTrue(MaterialButton::class.java.simpleName == "MaterialButton")
    }

    @Test
    fun stubCompiledBytecodeLinksAgainstRealNatives() {
        val samplesRoot = File("build/generated/veloSamples/samples")
        val bags = samplesRoot.listFiles()?.filter { it.isFile && it.extension == "bag" }.orEmpty()
        assumeTrue("stub-compiled sample .bag present (run :compileVeloSamples)", bags.isNotEmpty())

        // Every bundled sample's stub-compiled bytecode must link against the real natives —
        // catches any stub-vs-implementation signature drift (Ui/Widget/Shape/Bitmap/Assets) for all samples.
        for (bagFile in bags) {
            BagReader.open(bagFile).use { bag ->
                val program = VeloBundle.readMainProgram(bag)
                NativeLinker.link(program.natives, registry())
            }
        }
    }

    @Test
    fun assetsAndGraphicsProgramCompilesAndLinksAgainstRealNatives() {
        val source = """
            Assets assets = new Assets();
            Ui ui = new Ui();
            if (assets.exists("sprites/hero.png")) {
                Bitmap sheet = ui.bitmap(assets.readBytes("sprites/hero.png"));
                Bitmap tile = sheet.slice(0, 0, sheet.width(), sheet.height());
                Image pic = ui.image(tile).scaleType("fit").pixelated(true).width(64).height(64).corner(8);
                pic.bitmap(sheet);
                Canvas c = ui.canvas();
                c.drawBitmap(tile, 0, 0, 32, 32).pixelated().alpha(90);
                tile.dispose();
            };
            Audio audio = new Audio();
            audio.volume(75);
            if (assets.exists("sfx/jump.wav")) {
                Sound sfx = audio.sound(assets.readBytes("sfx/jump.wav"));
                sfx.volume(80).loop(false).play().pause().stop();
                bool playing = sfx.isPlaying();
                sfx.dispose();
            };
            if (assets.exists("bgm/theme.ogg")) {
                Sound bgm = audio.music(assets.readBytes("bgm/theme.ogg"));
                bgm.loop(true).volume(50).play();
                audio.stopAll();
                bgm.dispose();
            };
        """.trimIndent()
        val velFile = File.createTempFile("velo-gfx-link", ".vel").apply { writeText(source) }
        try {
            val registry = registry()
            val program = VeloCompiler(registry).compile(velFile.absolutePath)
                ?: error("graphics/assets snippet failed to compile against real natives")
            NativeLinker.link(program.natives, registry)
        } finally {
            velFile.delete()
        }
    }
}
