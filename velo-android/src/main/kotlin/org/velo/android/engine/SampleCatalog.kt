package org.velo.android.engine

import android.content.res.AssetManager
import core.BagReader
import core.FileChannelBagSource
import core.VeloBundle
import org.json.JSONObject
import java.io.Closeable
import java.io.FileInputStream
import java.io.IOException

/** A bundled demo, described by its `meta.json` and backed by a compiled `<id>.bag`. */
data class SampleInfo(
    val id: String,
    val name: String,
    val description: String,
    val interactive: Boolean,
)

/**
 * The bundled samples, read from the app's `assets/samples/<id>.bag` packages (built
 * by the `compileVeloSamples` Gradle task: each `.bag` holds `main.vbc`, `meta.json`,
 * and any `assets/...` files). The `.vel` sources never ship.
 */
class SampleCatalog(private val assets: AssetManager) {

    fun samples(): List<SampleInfo> =
        ids().mapNotNull { id -> readMeta(id) }

    /**
     * Open the `.bag` package for [id]. Uses `openFd` for zero-copy lazy access when
     * stored uncompressed (`noCompress += "bag"`), falling back to stream read otherwise.
     */
    fun openBag(id: String): BagReader {
        val path = "samples/$id.bag"
        val afd = try {
            assets.openFd(path)
        } catch (_: IOException) {
            null
        }
        if (afd != null) {
            return try {
                val fis = FileInputStream(afd.fileDescriptor)
                val owner = Closeable {
                    runCatching { fis.close() }
                    afd.close()
                }
                val source = FileChannelBagSource(
                    channel = fis.channel,
                    baseOffset = afd.startOffset,
                    length = afd.declaredLength,
                    owner = owner,
                )
                BagReader.open(source)
            } catch (t: Throwable) {
                runCatching { afd.close() }
                throw t
            }
        }
        val bytes = assets.open(path).use { it.readBytes() }
        return BagReader.open(bytes)
    }

    private fun ids(): List<String> =
        (assets.list("samples") ?: emptyArray())
            .filter { it.endsWith(".bag") }
            .map { it.removeSuffix(".bag") }
            .sorted()

    private fun readMeta(id: String): SampleInfo? {
        val text = try {
            openBag(id).use { bag ->
                if (!bag.exists(VeloBundle.ENTRY_META)) return null
                bag.readText(VeloBundle.ENTRY_META)
            }
        } catch (_: IOException) {
            return null
        }
        val json = JSONObject(text)
        return SampleInfo(
            id = json.optString("id", id),
            name = json.optString("name", id),
            description = json.optString("description", ""),
            interactive = json.optBoolean("interactive", false),
        )
    }
}
