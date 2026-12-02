package org.velo.android.engine

import core.AssetBinding
import core.AssetStore
import core.BagReader
import core.Bytecode
import core.EmptyAssetStore
import core.NativeRegistry
import core.SerializedProgram
import core.VeloAssets
import core.VeloBundle
import org.velo.android.engine.ui.UiBinding
import org.velo.android.engine.ui.UiHost
import org.velo.android.engine.ui.registerUiNatives
import vm3.RunStats
import vm3.VeloRuntime
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File

/** A loaded program ready to run (either a standalone `.vbc` or a `.bag` bundle). */
class ProgramSource(
    val bytecode: ByteArray,
    val assets: AssetStore = EmptyAssetStore,
    private val backing: Closeable? = null,
) : Closeable {
    override fun close() {
        backing?.close()
    }

    companion object {
        /** Build a [ProgramSource] taking ownership of [bag]; closes [bag] if reading `main.vbc` fails. */
        fun fromBag(bag: BagReader): ProgramSource = try {
            ProgramSource(VeloBundle.readMainBytecode(bag), VeloBundle.assetStore(bag), bag)
        } catch (t: Throwable) {
            runCatching { bag.close() }
            throw t
        }
    }
}

/**
 * One terminal run of a compiled Velo program.
 *
 * Loads a `.vbc` (optionally backed by an [AssetStore] from a `.bag` bundle) and runs
 * it to completion on a dedicated background thread, with its `Terminal`, `Assets` and
 * `Ui` natives bound to this session. [stop] cancels a waiting `input()` and interrupts
 * the run.
 */
class VeloTerminalSession(
    private val onOutput: (String) -> Unit,
    private val onFinished: (Throwable?, RunStats?) -> Unit,
    private val uiHost: UiHost? = null,
    cacheDir: File = File(System.getProperty("java.io.tmpdir") ?: "/tmp"),
) {
    val stdin = HostStdin()

    private val binding = TerminalBinding(onOutput, stdin)
    private val audioSession = AndroidAudioSession(cacheDir)
    private var thread: Thread? = null
    @Volatile private var stopped = false

    /** Start running [source]. Returns immediately; runs on a worker thread. */
    fun start(source: ProgramSource) {
        start(source.bytecode, source.assets)
    }

    /** Start running [bytecode] (raw `.vbc`) with [assets]. Returns immediately; runs on a worker thread. */
    fun start(bytecode: ByteArray, assets: AssetStore = EmptyAssetStore) {
        val program = readProgram(bytecode)
        val worker = Thread({ run(program, assets) }, "velo-run")
        thread = worker
        worker.start()
    }

    private fun run(program: SerializedProgram, assets: AssetStore) {
        AndroidTerminal.current.set(binding)
        AssetBinding.set(assets)
        AudioBinding.set(audioSession)
        uiHost?.let { UiBinding.current.set(UiBinding(it)) }
        var failure: Throwable? = null
        var stats: RunStats? = null
        try {
            val natives = NativeRegistry()
                .register("Terminal", AndroidTerminal::class)
                .register("Time", VeloTime::class)
                .register("FileSystem", VeloFileSystem::class)
                .register("Http", VeloHttp::class)
                .register("Socket", VeloSocket::class)
                .register("Assets", VeloAssets::class)
                .register("Audio", VeloAudio::class)
                .register("Sound", VeloSound::class)
                .registerUiNatives()
                .register("Colors", org.velo.android.engine.ui.Colors::class)
                .register("Icons", org.velo.android.engine.ui.Icons::class)
                .register("TextStyles", org.velo.android.engine.ui.TextStyles::class)
            stats = VeloRuntime(natives)
                .actorPlacement { AndroidActorDispatcherFactory(assetStore = assets, audioSession = audioSession) }
                .run(program) { loop ->
                    // Let the UI host keep this loop alive while screens are shown.
                    uiHost?.attachLoop(loop)
                }
        } catch (e: InterruptedException) {
            // Stopped by the user — not a failure.
        } catch (e: Throwable) {
            if (!stopped) failure = e
        } finally {
            audioSession.release()
            AndroidTerminal.current.remove()
            AssetBinding.remove()
            AudioBinding.remove()
            UiBinding.current.remove()
            onFinished(failure, stats)
        }
    }

    /** Pause active audio when the hosting activity moves to the background. */
    fun pauseAudio() = audioSession.pauseAll()

    /** Resume audio paused by [pauseAudio]. */
    fun resumeAudio() = audioSession.resumeAll()

    /** Feed a line the user submitted (the newline is added for the guest). */
    fun submitInput(text: String) = stdin.submitLine(text)

    /** Signal end-of-input (Ctrl-D): pending reads drain, then the guest sees EOF. */
    fun endInput() = stdin.signalEof()

    /** Stop the run: unblock a read-waiting guest, release audio and interrupt the worker. */
    fun stop() {
        stopped = true
        audioSession.release()
        stdin.cancel()
        thread?.interrupt()
    }

    private fun readProgram(bytecode: ByteArray): SerializedProgram =
        DataInputStream(ByteArrayInputStream(bytecode)).use { Bytecode.read(it) }
}
