package org.velo.android.engine

import core.AssetStore
import core.BagReader
import core.Bytecode
import core.EmptyAssetStore
import core.NativeRegistry
import core.SerializedProgram
import core.SocketSession
import core.VeloAssets
import core.VeloBundle
import core.VeloSocket
import org.velo.android.engine.ui.UiBinding
import org.velo.android.engine.ui.UiHost
import org.velo.android.engine.ui.registerUiNatives
import vm3.RunStats
import vm3.VeloRuntime
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A loaded program ready to run (either a standalone `.vbc` or a `.bag` bundle).
 *
 * Reference-counted so the owner (`TerminalActivity`) can call [close] on destroy without
 * closing the underlying [BagReader] / backing source out from under a still-unwinding
 * [VeloTerminalSession] worker or actor thread: the backing resource closes only once
 * both the owner and every active run have released it.
 */
class ProgramSource(
    val bytecode: ByteArray,
    val assets: AssetStore = EmptyAssetStore,
    private val backing: Closeable? = null,
) : Closeable {

    private val refs = AtomicInteger(1)
    private val ownerClosed = AtomicBoolean(false)

    /** Acquire a reference for an active run; returns `false` if already closed. */
    fun retain(): Boolean {
        while (true) {
            val cur = refs.get()
            if (cur <= 0) return false
            if (refs.compareAndSet(cur, cur + 1)) return true
        }
    }

    /** Release one run reference, closing [backing] once the last reference drops. */
    fun release() {
        if (refs.decrementAndGet() == 0) {
            backing?.close()
        }
    }

    /** Release the owner's reference (idempotent). */
    override fun close() {
        if (ownerClosed.compareAndSet(false, true)) {
            release()
        }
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
 * Loads a `.vbc` (optionally backed by a [ProgramSource] from a `.bag` bundle) and runs
 * it to completion on a dedicated background thread, injecting per-run `Assets` and
 * `Audio` dependencies explicitly through [NativeRegistry] factories. [stop] cancels a
 * waiting `input()`, releases audio and interrupts the run.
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
    private val socketSession = SocketSession()
    @Volatile private var thread: Thread? = null
    @Volatile private var stopped = false

    /** Start running [source], retaining its backing archive until the run finishes. */
    fun start(source: ProgramSource) {
        if (stopped || !source.retain()) return
        val program = try {
            readProgram(source.bytecode)
        } catch (t: Throwable) {
            source.release()
            throw t
        }
        val worker = Thread({
            try {
                run(program, source.assets, source)
            } finally {
                source.release()
            }
        }, "velo-run")
        thread = worker
        worker.start()
        if (stopped) worker.interrupt()
    }

    /** Start running [bytecode] (raw `.vbc`) with [assets]. Returns immediately; runs on a worker thread. */
    fun start(bytecode: ByteArray, assets: AssetStore = EmptyAssetStore) {
        if (stopped) return
        val program = readProgram(bytecode)
        val worker = Thread({ run(program, assets, null) }, "velo-run")
        thread = worker
        worker.start()
        if (stopped) worker.interrupt()
    }

    private fun run(program: SerializedProgram, assets: AssetStore, source: ProgramSource?) {
        AndroidTerminal.current.set(binding)
        uiHost?.let { UiBinding.current.set(UiBinding(it)) }
        var failure: Throwable? = null
        var stats: RunStats? = null
        try {
            val natives = NativeRegistry()
                .register("Terminal", AndroidTerminal::class)
                .register("Time", VeloTime::class)
                .register("FileSystem", VeloFileSystem::class)
                .register("Http", VeloHttp::class)
                .register("Socket", VeloSocket::class) { VeloSocket.create(socketSession) }
                .register("Assets", VeloAssets::class) { VeloAssets.create(assets) }
                .register("Audio", VeloAudio::class) { VeloAudio.create(audioSession) }
                .register("Sound", VeloSound::class)
                .registerUiNatives()
                .register("Colors", org.velo.android.engine.ui.Colors::class)
                .register("Icons", org.velo.android.engine.ui.Icons::class)
                .register("TextStyles", org.velo.android.engine.ui.TextStyles::class)
            stats = VeloRuntime(natives)
                .actorPlacement {
                    // Retain [source] until every actor pool thread finishes so stopping the
                    // main thread or closing the Activity never closes the `.bag` under a
                    // still-running actor read.
                    val releaseSource: (() -> Unit)? = if (source != null) {
                        if (!source.retain()) throw InterruptedException()
                        source::release
                    } else {
                        null
                    }
                    try {
                        AndroidActorDispatcherFactory(onTerminated = releaseSource)
                    } catch (t: Throwable) {
                        releaseSource?.invoke()
                        throw t
                    }
                }
                .run(program) { loop ->
                    // Let the UI host keep this loop alive while screens are shown.
                    uiHost?.attachLoop(loop)
                }
        } catch (e: InterruptedException) {
            // Stopped by the user — not a failure.
        } catch (e: Throwable) {
            if (!stopped) failure = e
        } finally {
            socketSession.closeAll()
            audioSession.release()
            AndroidTerminal.current.remove()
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

    /** Stop the run: unblock a read-waiting guest, close sockets, release audio and interrupt the worker. */
    fun stop() {
        stopped = true
        socketSession.closeAll()
        audioSession.release()
        stdin.cancel()
        thread?.interrupt()
    }

    private fun readProgram(bytecode: ByteArray): SerializedProgram =
        DataInputStream(ByteArrayInputStream(bytecode)).use { Bytecode.read(it) }
}
