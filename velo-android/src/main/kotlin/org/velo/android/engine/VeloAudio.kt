package org.velo.android.engine

import android.media.MediaPlayer
import android.media.SoundPool

/**
 * Host implementation of the Velo `Audio` native (registered under `"Audio"`).
 * Mirrors the CLI's `Audio` surface one-for-one.
 *
 * The run's [AndroidAudioSession] is injected explicitly via `NativeRegistry.register("Audio", VeloAudio::class) { VeloAudio.create(session) }`
 * so both main and actor threads share it without ThreadLocals.
 */
class VeloAudio {

    @Volatile
    private var boundSession: AndroidAudioSession? = null

    private fun session(): AndroidAudioSession =
        boundSession ?: error("Audio native used outside a Velo run")

    fun sound(bytes: ByteArray): VeloSound = session().loadSfx(bytes)

    fun music(bytes: ByteArray): VeloSound = session().loadMusic(bytes)

    fun volume(percent: Int): VeloAudio = apply { session().setMasterVolume(percent) }

    fun stopAll() = session().stopAll()

    companion object {
        fun create(session: AndroidAudioSession): VeloAudio = VeloAudio().apply { boundSession = session }
    }
}

/**
 * Host implementation of the Velo `Sound` native (registered under `"Sound"`).
 * Wraps either a [SoundPool] sample (low-latency polyphonic SFX) or a [MediaPlayer]
 * (long music track). Mirrors the CLI's `Sound` surface one-for-one.
 */
class VeloSound {

    private val lock = Any()
    private var session: AndroidAudioSession? = null
    private var pool: SoundPool? = null
    private var sampleId: Int = 0
    private var player: MediaPlayer? = null

    private var looping: Boolean = false
    private var localVolume: Float = 1.0f
    private var disposed: Boolean = false

    // Bounded history of active SFX stream IDs so stop/pause/volume affect all overlapping voices.
    private val streamIds = ArrayDeque<Int>()
    private var sfxPaused: Boolean = false

    fun play(): VeloSound = apply {
        synchronized(lock) {
            if (disposed) return@apply
            val vol = effectiveVolume()
            val mp = player
            if (mp != null) {
                mp.setVolume(vol, vol)
                mp.isLooping = looping
                if (!mp.isPlaying) mp.start()
                return@apply
            }
            val sp = pool ?: return@apply
            if (sfxPaused && streamIds.isNotEmpty()) {
                for (id in streamIds) {
                    sp.resume(id)
                    sp.setVolume(id, vol, vol)
                }
                sfxPaused = false
            } else {
                val loopFlag = if (looping) -1 else 0
                val streamId = sp.play(sampleId, vol, vol, 1, loopFlag, 1.0f)
                if (streamId != 0) {
                    if (streamIds.size >= AndroidAudioSession.MAX_SFX_STREAMS) streamIds.removeFirst()
                    streamIds.addLast(streamId)
                    sfxPaused = false
                }
            }
        }
    }

    fun pause(): VeloSound = apply {
        synchronized(lock) {
            if (disposed) return@apply
            val mp = player
            if (mp != null) {
                if (mp.isPlaying) mp.pause()
                return@apply
            }
            val sp = pool ?: return@apply
            if (streamIds.isNotEmpty()) {
                for (id in streamIds) sp.pause(id)
                sfxPaused = true
            }
        }
    }

    fun stop(): VeloSound = apply {
        synchronized(lock) {
            if (disposed) return@apply
            val mp = player
            if (mp != null) {
                // Pause + rewind instead of MediaPlayer.stop() so a subsequent play()
                // works immediately without re-preparing.
                if (mp.isPlaying) mp.pause()
                runCatching { mp.seekTo(0) }
                return@apply
            }
            val sp = pool ?: return@apply
            for (id in streamIds) sp.stop(id)
            streamIds.clear()
            sfxPaused = false
        }
    }

    fun loop(on: Boolean): VeloSound = apply {
        synchronized(lock) {
            looping = on
            if (disposed) return@apply
            player?.isLooping = on
            val sp = pool
            if (sp != null) {
                val loopFlag = if (on) -1 else 0
                for (id in streamIds) sp.setLoop(id, loopFlag)
            }
        }
    }

    fun volume(percent: Int): VeloSound = apply {
        synchronized(lock) {
            localVolume = percent.coerceIn(0, 100) / 100.0f
            applyVolumeLocked()
        }
    }

    fun isPlaying(): Boolean = synchronized(lock) {
        if (disposed) return@synchronized false
        val mp = player
        if (mp != null) mp.isPlaying
        else looping && streamIds.isNotEmpty() && !sfxPaused
    }

    fun dispose() {
        disposeInternal(unloadFromPool = true)
    }

    @JvmSynthetic
    internal fun applyVolume() {
        synchronized(lock) { applyVolumeLocked() }
    }

    @JvmSynthetic
    internal fun pauseForLifecycle(): Boolean = synchronized(lock) {
        val mp = player
        if (!disposed && mp != null && mp.isPlaying) {
            mp.pause()
            true
        } else {
            false
        }
    }

    @JvmSynthetic
    internal fun resumeFromLifecycle() {
        synchronized(lock) {
            val mp = player
            if (!disposed && mp != null && !mp.isPlaying) {
                mp.start()
            }
        }
    }

    @JvmSynthetic
    internal fun disposeInternal(unloadFromPool: Boolean) {
        val s: AndroidAudioSession?
        synchronized(lock) {
            if (disposed) return
            disposed = true
            s = session
            session = null
            player?.let { mp ->
                runCatching { if (mp.isPlaying) mp.pause() }
                runCatching { mp.release() }
            }
            player = null
            val sp = pool
            if (sp != null) {
                for (id in streamIds) runCatching { sp.stop(id) }
                if (unloadFromPool && sampleId != 0) runCatching { sp.unload(sampleId) }
            }
            pool = null
            sampleId = 0
            streamIds.clear()
            sfxPaused = false
        }
        if (unloadFromPool) s?.detach(this)
    }

    private fun applyVolumeLocked() {
        if (disposed) return
        val vol = effectiveVolume()
        player?.setVolume(vol, vol)
        val sp = pool
        if (sp != null) {
            for (id in streamIds) sp.setVolume(id, vol, vol)
        }
    }

    private fun effectiveVolume(): Float =
        (localVolume * (session?.masterGain() ?: 1.0f)).coerceIn(0.0f, 1.0f)

    companion object {
        @JvmSynthetic
        internal fun makeSfx(session: AndroidAudioSession, pool: SoundPool, sampleId: Int): VeloSound =
            VeloSound().apply {
                this.session = session
                this.pool = pool
                this.sampleId = sampleId
            }

        @JvmSynthetic
        internal fun makeMusic(session: AndroidAudioSession, player: MediaPlayer): VeloSound =
            VeloSound().apply {
                this.session = session
                this.player = player
            }
    }
}
