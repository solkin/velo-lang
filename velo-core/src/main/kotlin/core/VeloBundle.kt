package core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream

/**
 * Velo package conventions layered on top of the generic `.bag` archive ([BagReader]/[BagWriter]).
 *
 * Standard layout inside a runnable `.bag` package:
 *   - `main.vbc`   — default entry-point bytecode (additional `.vbc` modules can sit beside it later)
 *   - `meta.json`  — optional metadata (id, name, description, interactive, optional `"main"` override)
 *   - `assets/...` — read-only program assets exposed through the Velo `Assets` native
 */
object VeloBundle {
    const val ENTRY_MAIN: String = "main.vbc"
    const val ENTRY_META: String = "meta.json"
    const val ASSETS_PREFIX: String = "assets/"

    /**
     * Pack a compiled [program] as `main.vbc` together with optional sibling `meta.json`
     * and `assets/` directory under [sourceDir] into [outFile].
     */
    fun pack(program: SerializedProgram, sourceDir: File, outFile: File) {
        val vbcBytes = ByteArrayOutputStream().also { baos ->
            DataOutputStream(baos).use { Bytecode.write(program, it) }
        }.toByteArray()
        val entries = ArrayList<BagInput>()
        entries.add(BagInput(ENTRY_MAIN, vbcBytes.size.toLong()) { vbcBytes.inputStream() })
        val meta = File(sourceDir, ENTRY_META)
        if (meta.isFile) {
            entries.add(BagInput(ENTRY_META, meta.length()) { FileInputStream(meta) })
        }
        entries.addAll(BagWriter.collectDirectory(File(sourceDir, "assets"), ASSETS_PREFIX))
        BagWriter.write(entries, outFile)
    }

    /** Raw bytecode bytes of the bundle's entry point (`main.vbc` by default). */
    fun readMainBytecode(bag: BagReader, entryPath: String = ENTRY_MAIN): ByteArray =
        bag.readBytes(entryPath)

    /** Deserialize the bundle's entry-point [SerializedProgram]. */
    fun readMainProgram(bag: BagReader, entryPath: String = ENTRY_MAIN): SerializedProgram {
        val vbc = readMainBytecode(bag, entryPath)
        return DataInputStream(ByteArrayInputStream(vbc)).use { Bytecode.read(it) }
    }

    /** Read-only [AssetStore] scoped to the bundle's `assets/` subtree. */
    fun assetStore(bag: BagReader): AssetStore = BagAssetStore(bag, ASSETS_PREFIX)
}
