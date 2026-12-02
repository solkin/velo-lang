package org.velo.android.engine

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.SoundPool
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Per-run audio resources owned by a [VeloTerminalSession]: one shared [SoundPool] for
 * low-latency polyphonic SFX plus tracked [MediaPlayer] handles for longer tracks.
 *
 * Thread-safe: guest code may load and trigger audio from the main worker thread or
 * from spawned actors. [release] stops and frees every player when the session stops
 * or finishes, and rejects concurrent in-flight loads so nothing leaks past shutdown.
 */
class AndroidAudioSession(private val cacheDir: File) {

    private val lock = Any()
    private val loadLock = Any()

    @Volatile
    private var released = false

    @Volatile
    private var masterVolume: Float = 1.0f

    private var soundPool: SoundPool? = null
    private val pendingLoads = HashMap<Int, LoadWaiter>()
    private val completedLoads = HashMap<Int, Int>()
    private val sounds = Collections.synchronizedSet(HashSet<VeloSound>())
    private val pausedByLifecycle = HashSet<VeloSound>()

    internal fun masterGain(): Float = masterVolume

    internal fun setMasterVolume(percent: Int) {
        masterVolume = percent.coerceIn(0, 100) / 100.0f
        val snapshot = synchronized(sounds) { sounds.toList() }
        for (s in snapshot) s.applyVolume()
    }

    internal fun loadSfx(bytes: ByteArray): VeloSound {
        check(!released) { "Audio session is closed" }
        require(bytes.isNotEmpty()) { "Audio data is empty" }
        val pool = ensureSoundPool()
        cacheDir.mkdirs()
        val tmp = File.createTempFile("velo-sfx-", ".bin", cacheDir)
        try {
            tmp.writeBytes(bytes)
            val waiter = LoadWaiter()
            val sampleId: Int
            synchronized(loadLock) {
                check(!released) { "Audio session is closed" }
                sampleId = pool.load(tmp.absolutePath, 1)
                if (sampleId == 0) {
                    throw IllegalArgumentException("Failed to load sound (${bytes.size} bytes)")
                }
                val already = completedLoads.remove(sampleId)
                if (already != null) waiter.complete(already) else pendingLoads[sampleId] = waiter
            }
            val status = waiter.await(LOAD_TIMEOUT_MS)
            if (status != 0) {
                synchronized(loadLock) { pendingLoads.remove(sampleId) }
                runCatching { pool.unload(sampleId) }
                throw IllegalArgumentException(
                    if (status == LoadWaiter.TIMED_OUT) "Timed out decoding sound (${bytes.size} bytes)"
                    else "Failed to decode sound (status=$status, ${bytes.size} bytes)"
                )
            }
            val sound = VeloSound.makeSfx(this, pool, sampleId)
            synchronized(lock) {
                if (released) {
                    sound.disposeInternal(unloadFromPool = false)
                    throw IllegalStateException("Audio session is closed")
                }
                sounds.add(sound)
            }
            return sound
        } finally {
            tmp.delete()
        }
    }

    internal fun loadMusic(bytes: ByteArray): VeloSound {
        check(!released) { "Audio session is closed" }
        require(bytes.isNotEmpty()) { "Audio data is empty" }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(attrs)
            mp.setDataSource(ByteArrayMediaDataSource(bytes.copyOf()))
            mp.prepare()
        } catch (t: Throwable) {
            runCatching { mp.release() }
            throw IllegalArgumentException("Failed to decode music (${bytes.size} bytes): ${t.message}", t)
        }
        val sound = VeloSound.makeMusic(this, mp)
        synchronized(lock) {
            if (released) {
                runCatching { mp.release() }
                throw IllegalStateException("Audio session is closed")
            }
            sounds.add(sound)
        }
        return sound
    }

    internal fun stopAll() {
        val snapshot = synchronized(sounds) { sounds.toList() }
        for (s in snapshot) s.stop()
    }

    internal fun detach(sound: VeloSound) {
        sounds.remove(sound)
        synchronized(lock) { pausedByLifecycle.remove(sound) }
    }

    /** Pause all playing audio when the hosting activity moves to the background. */
    fun pauseAll() {
        synchronized(lock) {
            if (released) return
            soundPool?.autoPause()
            pausedByLifecycle.clear()
            val snapshot = synchronized(sounds) { sounds.toList() }
            for (s in snapshot) {
                if (s.pauseForLifecycle()) pausedByLifecycle.add(s)
            }
        }
    }

    /** Resume audio that was playing before [pauseAll]. */
    fun resumeAll() {
        synchronized(lock) {
            if (released) return
            soundPool?.autoResume()
            for (s in pausedByLifecycle) s.resumeFromLifecycle()
            pausedByLifecycle.clear()
        }
    }

    /** Stop and release every audio resource owned by this session. Idempotent. */
    fun release() {
        val poolToRelease: SoundPool?
        val soundsToDispose: List<VeloSound>
        synchronized(lock) {
            if (released) return
            released = true
            pausedByLifecycle.clear()
            poolToRelease = soundPool
            soundPool = null
            synchronized(sounds) {
                soundsToDispose = sounds.toList()
                sounds.clear()
            }
        }
        synchronized(loadLock) {
            for (w in pendingLoads.values) w.complete(-1)
            pendingLoads.clear()
            completedLoads.clear()
        }
        for (s in soundsToDispose) s.disposeInternal(unloadFromPool = false)
        runCatching { poolToRelease?.release() }
    }

    private fun ensureSoundPool(): SoundPool = synchronized(lock) {
        check(!released) { "Audio session is closed" }
        soundPool ?: SoundPool.Builder()
            .setMaxStreams(MAX_SFX_STREAMS)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .build()
            .also { pool ->
                pool.setOnLoadCompleteListener { _, sampleId, status ->
                    synchronized(loadLock) {
                        val waiter = pendingLoads.remove(sampleId)
                        if (waiter != null) waiter.complete(status)
                        else completedLoads[sampleId] = status
                    }
                }
                soundPool = pool
            }
    }

    private class LoadWaiter {
        private val latch = CountDownLatch(1)
        @Volatile private var result: Int = TIMED_OUT

        fun complete(status: Int) {
            result = status
            latch.countDown()
        }

        fun await(timeoutMs: Long): Int {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return result
        }

        companion object {
            const val TIMED_OUT = Int.MIN_VALUE
        }
    }

    internal companion object {
        const val MAX_SFX_STREAMS = 16
        const val LOAD_TIMEOUT_MS = 5_000L
    }
}

/** Per-run binding of the active [AndroidAudioSession], propagated across worker & actor threads. */
object AudioBinding {
    private val local = InheritableThreadLocal<AndroidAudioSession?>()

    fun current(): AndroidAudioSession? = local.get()

    fun set(session: AndroidAudioSession) {
        local.set(session)
    }

    fun remove() {
        local.remove()
    }

    inline fun <T> withSession(session: AndroidAudioSession?, block: () -> T): T {
        val prev = current()
        if (session != null) set(session) else remove()
        return try {
            block()
        } finally {
            if (prev != null) set(prev) else remove()
        }
    }
}

/** In-memory [MediaDataSource] for [MediaPlayer] — avoids temp files for music tracks. */
internal class ByteArrayMediaDataSource(private val data: ByteArray) : MediaDataSource() {

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0L || position >= data.size) return -1
        val pos = position.toInt()
        val toRead = minOf(size, data.size - pos)
        System.arraycopy(data, pos, buffer, offset, toRead)
        return toRead
    }

    override fun getSize(): Long = data.size.toLong()

    override fun close() {}
}
