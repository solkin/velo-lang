import compiler.VeloCompiler
import core.Bytecode
import core.NativeRegistry
import core.VeloBundle
import ui.registerUiStubs
import java.io.File

/**
 * Build-time compiler entry point for the `velo-android` sample task — knows the Android
 * UI natives in addition to the standard pool, without an Android SDK on the classpath.
 *
 *   CompileMainKt <program.vel> <out.vbc | out.bag>
 *
 * When the output path ends with `.bag`, packs the compiled `main.vbc` together with
 * any sibling `meta.json` and `assets/` directory into a single `.bag` bundle.
 *
 * The registry is the standard CLI pool (`registerDefaults`) plus the pure-JVM
 * UI signature stubs so `Ui`/`Widget`/`Bitmap` calls type-check. The resulting
 * bytecode links against the real Material3 implementations on device. Lives here, not in
 * the CLI, so the command-line tool never advertises UI it can't draw.
 */
fun main(args: Array<String>) {
    require(args.size == 2) { "usage: CompileMainKt <program.vel> <out.vbc | out.bag>" }
    val (input, output) = args

    val natives = NativeRegistry()
        .registerDefaults()
        .registerUiStubs()
        .register(ui.Colors::class)
        .register(ui.Icons::class)
        .register(ui.TextStyles::class)

    val program = VeloCompiler(natives).compile(input)
        ?: error("compilation failed for $input")

    val outFile = File(output)
    if (output.endsWith(".bag")) {
        VeloBundle.pack(program, File(input).absoluteFile.parentFile, outFile)
    } else {
        Bytecode.write(program, outFile)
    }
}
