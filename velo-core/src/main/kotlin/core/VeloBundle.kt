package core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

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

    private val IGNORED_ASSET_SEGMENTS: Set<String> = setOf(
        ".ds_store",
        "thumbs.db",
        "desktop.ini",
        "__macosx",
    )

    /** True if any segment of [relativePath] is an OS/file-manager metadata artifact. */
    fun isIgnoredAsset(relativePath: String): Boolean {
        var start = 0
        while (start <= relativePath.length) {
            val slash = relativePath.indexOf('/', start)
            val end = if (slash < 0) relativePath.length else slash
            val seg = relativePath.substring(start, end)
            if (seg.startsWith("._") || seg.lowercase(Locale.ROOT) in IGNORED_ASSET_SEGMENTS) {
                return true
            }
            if (slash < 0) break
            start = slash + 1
        }
        return false
    }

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
        val canonicalSource = sourceDir.canonicalFile
        val meta = File(canonicalSource, ENTRY_META)
        val metaPath = meta.toPath()
        if (Files.exists(metaPath, LinkOption.NOFOLLOW_LINKS)) {
            val canonicalMeta = BagWriter.validateInputFile(metaPath, canonicalSource, ENTRY_META)
            if (canonicalMeta != null && canonicalMeta != outFile.canonicalFile) {
                entries.add(BagInput(ENTRY_META, Files.size(metaPath)) { Files.newInputStream(metaPath) })
            }
        }
        val assetsDir = File(canonicalSource, "assets")
        val assetsPath = assetsDir.toPath()
        if (Files.exists(assetsPath, LinkOption.NOFOLLOW_LINKS)) {
            BagWriter.validateInputFile(assetsPath, canonicalSource, "assets")
        }
        entries.addAll(
            BagWriter.collectDirectory(
                dir = assetsDir,
                prefix = ASSETS_PREFIX,
                exclude = outFile,
                include = { !isIgnoredAsset(it) },
            ),
        )
        BagWriter.write(entries, outFile)
    }

    /** Repack every entry from an existing [bag] into [outFile], preserving bytecode, metadata and assets. */
    fun repack(bag: BagReader, outFile: File) {
        val inputs = bag.entries.map { entry ->
            BagInput(entry.path, entry.size) { bag.openStream(entry) }
        }
        BagWriter.write(inputs, outFile)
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
