import compiler.VeloCompiler
import core.AssetStore
import core.BagFormat
import core.BagReader
import core.Bytecode
import core.DirAssetStore
import core.NativeRegistry
import core.SerializedProgram
import core.SocketSession
import core.VeloAssets
import core.VeloBundle
import core.VeloSocket
import vm.VeloRuntime
import java.io.File

/**
 * The Velo command line:
 *
 *   velo program.vel              compile and run (with sibling `assets/` if present)
 *   velo program.vel out.vbc      compile to bytecode
 *   velo program.vel out.bag      compile and pack with sibling `meta.json` & `assets/`
 *   velo program.vbc              run pre-compiled bytecode
 *   velo app.bag                  run a `.bag` bundle
 *   velo app.bag copy.bag         repack a `.bag` bundle preserving all assets and metadata
 */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        println("Usage: velo <program.vel | program.vbc | app.bag> [out.vbc | out.bag]")
        return
    }
    val path = args[0]
    val out = args.getOrNull(1)
    val inputFile = File(path)

    val natives = NativeRegistry().registerDefaults()

    var sourceBag: BagReader? = null
    try {
        val loadedPair: Pair<SerializedProgram, AssetStore> = when {
            path.endsWith(".vel") -> {
                val compiled = VeloCompiler(natives).compile(path) ?: return
                val assetsDir = File(inputFile.absoluteFile.parentFile, "assets")
                compiled to DirAssetStore(assetsDir)
            }
            path.endsWith(".bag") || BagFormat.isBag(inputFile) -> {
                val reader = BagReader.open(inputFile)
                sourceBag = reader
                val loaded = VeloBundle.readMainProgram(reader)
                println("Bag read: ${reader.entries.size} entries, ${loaded.frames.size} frames / ${inputFile.length()} bytes")
                loaded to VeloBundle.assetStore(reader)
            }
            path.endsWith(".vbc") -> {
                val loaded = Bytecode.read(inputFile).also { p ->
                    println("Bytecode read: ${p.frames.size} frames, ${p.natives.size} native refs / ${inputFile.length()} bytes")
                }
                val assetsDir = File(inputFile.absoluteFile.parentFile, "assets")
                loaded to DirAssetStore(assetsDir)
            }
            else -> {
                println("Unsupported file type: $path")
                return
            }
        }
        val (program, assets) = loadedPair

        if (out != null) {
            val outFile = File(out)
            if (out.endsWith(".bag")) {
                val existingBag = sourceBag
                if (existingBag != null) {
                    VeloBundle.repack(existingBag, outFile)
                } else {
                    VeloBundle.pack(program, inputFile.absoluteFile.parentFile, outFile)
                }
                println("Bag written: ${outFile.length()} bytes")
            } else {
                Bytecode.write(program, outFile)
                println("Bytecode written: ${outFile.length()} bytes")
            }
        } else {
            println()
            val socketSession = SocketSession()
            natives.register("Assets", VeloAssets::class) { VeloAssets.create(assets) }
            natives.register("Socket", VeloSocket::class) { VeloSocket.create(socketSession) }
            try {
                VeloRuntime(natives).run(program)
            } catch (ex: Throwable) {
                // The VM already printed a diagnostic dump; surface a terse status
                // and a non-zero exit so scripts and CI see the failure.
                System.err.println("Program failed: ${ex.message ?: ex}")
                kotlin.system.exitProcess(1)
            } finally {
                socketSession.closeAll()
                CliAudioLifecycle.releaseAll()
            }
        }
    } finally {
        sourceBag?.close()
    }
}
