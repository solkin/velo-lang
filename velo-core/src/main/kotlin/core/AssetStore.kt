package core

import java.io.File
import java.io.IOException

/**
 * Host-side read-only provider for a program's bundled assets (files under `assets/`).
 *
 * Implementations must be thread-safe: a Velo program may read assets from the main
 * execution thread or from spawned actors.
 */
interface AssetStore {
    fun exists(path: String): Boolean
    fun size(path: String): Int
    fun list(dir: String): Array<String>
    fun readText(path: String): String
    fun readBytes(path: String): ByteArray
}

/** Normalize a guest asset path (non-empty relative POSIX path, no traversal). */
internal fun normalizeAssetPath(raw: String): String {
    val trimmed = raw.trimStart('/')
    if (trimmed != raw) throw IllegalArgumentException("Asset path must be relative: '$raw'")
    BagFormat.validatePath(raw)
    return raw
}

/** Normalize a guest asset directory (`""` for root, or a relative POSIX path). */
internal fun normalizeAssetDir(raw: String): String {
    if (raw.isEmpty() || raw == ".") return ""
    val stripped = raw.trimEnd('/')
    if (stripped.isEmpty()) throw IllegalArgumentException("Asset directory must be relative: '$raw'")
    BagFormat.validatePath(stripped)
    return stripped
}

/** Store with no assets (used when running a standalone `.vbc` with no bundle). */
object EmptyAssetStore : AssetStore {
    override fun exists(path: String): Boolean {
        normalizeAssetPath(path)
        return false
    }

    override fun size(path: String): Int {
        normalizeAssetPath(path)
        throw IOException("Asset not found: $path")
    }

    override fun list(dir: String): Array<String> {
        normalizeAssetDir(dir)
        return emptyArray()
    }

    override fun readText(path: String): String {
        normalizeAssetPath(path)
        throw IOException("Asset not found: $path")
    }

    override fun readBytes(path: String): ByteArray {
        normalizeAssetPath(path)
        throw IOException("Asset not found: $path")
    }
}

/** [AssetStore] backed by the `assets/` subtree of an open [BagReader]. */
class BagAssetStore(
    private val reader: BagReader,
    private val prefix: String = VeloBundle.ASSETS_PREFIX,
) : AssetStore {

    private fun fullPath(path: String): String = prefix + normalizeAssetPath(path)

    override fun exists(path: String): Boolean = reader.exists(fullPath(path))

    override fun size(path: String): Int {
        val e = reader.entry(fullPath(path)) ?: throw IOException("Asset not found: $path")
        return if (e.size > Int.MAX_VALUE) Int.MAX_VALUE else e.size.toInt()
    }

    override fun list(dir: String): Array<String> {
        val rel = normalizeAssetDir(dir)
        val rootPrefix = prefix.trimEnd('/')
        val fullDir = when {
            rootPrefix.isEmpty() -> rel
            rel.isEmpty() -> rootPrefix
            else -> "$rootPrefix/$rel"
        }
        return reader.list(fullDir).toTypedArray()
    }

    override fun readText(path: String): String = reader.readText(fullPath(path))

    override fun readBytes(path: String): ByteArray = reader.readBytes(fullPath(path))
}

/** [AssetStore] backed by a local host directory (used by CLI when running unpacked `.vel`/`.vbc`). */
class DirAssetStore(private val root: File) : AssetStore {

    private val canonicalRoot: File? by lazy {
        if (root.isDirectory) root.canonicalFile else null
    }

    private fun resolveFile(path: String): File {
        val rel = normalizeAssetPath(path)
        val base = canonicalRoot ?: throw IOException("Asset not found: $path")
        val target = File(base, rel).canonicalFile
        val basePath = base.path
        if (target.path != basePath && !target.path.startsWith(basePath + File.separator)) {
            throw IllegalArgumentException("Asset path escapes root: '$path'")
        }
        return target
    }

    override fun exists(path: String): Boolean {
        val rel = normalizeAssetPath(path)
        val base = canonicalRoot ?: return false
        val target = File(base, rel).canonicalFile
        val basePath = base.path
        if (target.path != basePath && !target.path.startsWith(basePath + File.separator)) return false
        return target.isFile
    }

    override fun size(path: String): Int {
        val file = resolveFile(path)
        if (!file.isFile) throw IOException("Asset not found: $path")
        val len = file.length()
        return if (len > Int.MAX_VALUE) Int.MAX_VALUE else len.toInt()
    }

    override fun list(dir: String): Array<String> {
        val rel = normalizeAssetDir(dir)
        val base = canonicalRoot ?: return emptyArray()
        val target = if (rel.isEmpty()) base else File(base, rel).canonicalFile
        val basePath = base.path
        if (target.path != basePath && !target.path.startsWith(basePath + File.separator)) {
            throw IllegalArgumentException("Asset directory escapes root: '$dir'")
        }
        if (!target.isDirectory) return emptyArray()
        return (target.list() ?: emptyArray()).sortedArray()
    }

    override fun readText(path: String): String {
        val file = resolveFile(path)
        if (!file.isFile) throw IOException("Asset not found: $path")
        return file.readText(Charsets.UTF_8)
    }

    override fun readBytes(path: String): ByteArray {
        val file = resolveFile(path)
        if (!file.isFile) throw IOException("Asset not found: $path")
        return file.readBytes()
    }
}

/**
 * Per-run binding of the active [AssetStore].
 *
 * Uses [InheritableThreadLocal] so threads spawned directly from a run inherit it;
 * fixed actor thread pools should also install the captured store around task execution
 * (or let guest code construct `Assets` once on the main thread).
 */
object AssetBinding {
    private val local = InheritableThreadLocal<AssetStore?>()

    fun current(): AssetStore = local.get() ?: EmptyAssetStore

    fun set(store: AssetStore) {
        local.set(store)
    }

    fun remove() {
        local.remove()
    }

    inline fun <T> withStore(store: AssetStore, block: () -> T): T {
        val prev = currentOrNull()
        set(store)
        return try {
            block()
        } finally {
            if (prev != null) set(prev) else remove()
        }
    }

    @PublishedApi
    internal fun currentOrNull(): AssetStore? = local.get()
}

/**
 * The standard Velo `Assets` native: read-only access to the running program's bundled
 * assets (`assets/` inside a `.bag` package, or a sibling `assets/` directory in CLI dev mode).
 *
 * Shared across CLI, Android and any other JVM host so the Velo contract stays identical
 * everywhere with zero signature drift.
 */
class VeloAssets {
    private val store: AssetStore = AssetBinding.current()

    fun exists(path: String): Boolean = store.exists(path)

    fun size(path: String): Int = store.size(path)

    fun list(dir: String): Array<String> = store.list(dir)

    fun readText(path: String): String = store.readText(path)

    fun readBytes(path: String): ByteArray = store.readBytes(path)
}
