import java.io.ByteArrayInputStream
import java.util.Collections
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.FloatControl
import javax.sound.sampled.LineEvent
import kotlin.math.log10

/**
 * Host `Audio` native for the CLI (standard JVM `javax.sound.sampled`, zero extra
 * dependencies). Mirrors the Android `VeloAudio` surface one-for-one so compiled
 * `.vbc`/`.bag` programs link identically on both hosts.
 */
class Audio {

    @Volatile
    private var masterVolume: Float = 1.0f
    private val sounds = Collections.synchronizedSet(HashSet<Sound>())

    init {
        CliAudioLifecycle.track(this)
    }

    /** Decode a short sound effect (WAV/AIFF/AU on desktop JVM) for low-latency polyphonic playback. */
    fun sound(bytes: ByteArray): Sound {
        val pcm = decodePcm(bytes)
        val s = Sound.makeSfx(this, pcm.first, pcm.second)
        sounds.add(s)
        return s
    }

    /** Decode a longer track / background music clip with pause/resume/loop support. */
    fun music(bytes: ByteArray): Sound {
        val pcm = decodePcm(bytes)
        val s = Sound.makeMusic(this, pcm.first, pcm.second)
        sounds.add(s)
        return s
    }

    /** Set master volume (0..100), updating any currently playing sounds immediately. */
    fun volume(percent: Int): Audio = apply {
        masterVolume = percent.coerceIn(0, 100) / 100.0f
        synchronized(sounds) {
            for (s in sounds) s.applyVolume()
        }
    }

    /** Stop every active sound created through this audio handle. */
    fun stopAll() {
        synchronized(sounds) {
            for (s in sounds.toList()) s.stop()
        }
    }

    @JvmSynthetic
    internal fun masterGain(): Float = masterVolume

    @JvmSynthetic
    internal fun detach(sound: Sound) {
        sounds.remove(sound)
    }

    @JvmSynthetic
    internal fun releaseAll() {
        val snapshot = synchronized(sounds) { sounds.toList().also { sounds.clear() } }
        for (s in snapshot) s.dispose()
    }

    private fun decodePcm(bytes: ByteArray): Pair<AudioFormat, ByteArray> {
        require(bytes.isNotEmpty()) { "Audio data is empty" }
        val raw = AudioSystem.getAudioInputStream(ByteArrayInputStream(bytes))
        raw.use { src ->
            val base = src.format
            val target = AudioFormat(
                AudioFormat.Encoding.PCM_SIGNED,
                base.sampleRate,
                16,
                base.channels,
                base.channels * 2,
                base.sampleRate,
                false,
            )
            val stream = if (base.matches(target)) src else AudioSystem.getAudioInputStream(target, src)
            stream.use { pcmStream ->
                return target to pcmStream.readAllBytes()
            }
        }
    }
}

/** Tracks CLI [Audio] handles so `Main` closes every JVM `Clip` on program exit. */
internal object CliAudioLifecycle {
    private val instances = Collections.synchronizedSet(HashSet<Audio>())

    fun track(audio: Audio) {
        instances.add(audio)
    }

    fun releaseAll() {
        val snapshot = synchronized(instances) { instances.toList().also { instances.clear() } }
        for (a in snapshot) a.releaseAll()
    }
}

/**
 * A decoded sound handle returned by [Audio.sound] or [Audio.music] — registered as the
 * Velo native `Sound`.
 *
 * Programs never construct this directly; the public no-arg constructor exists only for
 * the native binder.
 */
class Sound {

    private var owner: Audio? = null
    private var format: AudioFormat? = null
    private var pcm: ByteArray? = null
    private var isMusic: Boolean = false

    private var looping: Boolean = false
    private var localVolume: Float = 1.0f
    private var disposed: Boolean = false

    // Music keeps a single reusable Clip; SFX tracks active & paused overlapping clips.
    private val lock = Any()
    private var musicClip: Clip? = null
    private var pausedPosition: Long = 0L
    private val activeClips = HashSet<Clip>()
    private val pausedSfxClips = HashMap<Clip, Long>()

    fun play(): Sound = apply {
        synchronized(lock) {
            if (disposed) return@apply
            val fmt = format ?: return@apply
            val data = pcm ?: return@apply
            if (isMusic) {
                val clip = musicClip ?: AudioSystem.getClip().also { c ->
                    c.open(fmt, data, 0, data.size)
                    musicClip = c
                }
                setClipGain(clip, effectiveVolume())
                clip.microsecondPosition = pausedPosition.coerceIn(0L, clip.microsecondLength)
                pausedPosition = 0L
                if (looping) clip.loop(Clip.LOOP_CONTINUOUSLY) else clip.start()
            } else if (pausedSfxClips.isNotEmpty()) {
                val gain = effectiveVolume()
                for ((clip, pos) in pausedSfxClips.entries.toList()) {
                    pausedSfxClips.remove(clip)
                    setClipGain(clip, gain)
                    clip.microsecondPosition = pos.coerceIn(0L, clip.microsecondLength)
                    if (looping) clip.loop(Clip.LOOP_CONTINUOUSLY) else clip.start()
                }
            } else {
                val clip = AudioSystem.getClip()
                clip.open(fmt, data, 0, data.size)
                setClipGain(clip, effectiveVolume())
                activeClips.add(clip)
                clip.addLineListener { ev ->
                    if (ev.type == LineEvent.Type.STOP) {
                        val shouldClose = synchronized(lock) {
                            !pausedSfxClips.containsKey(clip) && activeClips.remove(clip)
                        }
                        if (shouldClose) runCatching { clip.close() }
                    }
                }
                if (looping) clip.loop(Clip.LOOP_CONTINUOUSLY) else clip.start()
            }
        }
    }

    fun pause(): Sound = apply {
        synchronized(lock) {
            if (isMusic) {
                val clip = musicClip ?: return@apply
                if (clip.isRunning) {
                    pausedPosition = clip.microsecondPosition
                    clip.stop()
                }
            } else {
                for (clip in activeClips.toList()) {
                    if (clip.isRunning) {
                        pausedSfxClips[clip] = clip.microsecondPosition
                        clip.stop()
                    }
                }
            }
        }
    }

    fun stop(): Sound = apply {
        synchronized(lock) {
            if (isMusic) {
                pausedPosition = 0L
                musicClip?.let { clip ->
                    clip.stop()
                    clip.microsecondPosition = 0L
                }
            } else {
                val toClose = activeClips.toList()
                activeClips.clear()
                pausedSfxClips.clear()
                for (clip in toClose) {
                    runCatching { clip.stop() }
                    runCatching { clip.close() }
                }
            }
        }
    }

    fun loop(on: Boolean): Sound = apply {
        synchronized(lock) {
            looping = on
            if (isMusic) {
                val clip = musicClip
                if (clip != null && clip.isRunning) {
                    clip.loop(if (on) Clip.LOOP_CONTINUOUSLY else 0)
                }
            }
        }
    }

    fun volume(percent: Int): Sound = apply {
        synchronized(lock) {
            localVolume = percent.coerceIn(0, 100) / 100.0f
            applyVolumeLocked()
        }
    }

    fun isPlaying(): Boolean = synchronized(lock) {
        if (isMusic) musicClip?.isRunning == true
        else activeClips.any { it.isRunning }
    }

    fun dispose() {
        synchronized(lock) {
            disposed = true
            pausedPosition = 0L
            musicClip?.let {
                runCatching { it.stop() }
                runCatching { it.close() }
            }
            musicClip = null
            pausedSfxClips.clear()
            for (clip in activeClips) {
                runCatching { clip.stop() }
                runCatching { clip.close() }
            }
            activeClips.clear()
            format = null
            pcm = null
        }
        owner?.detach(this)
        owner = null
    }

    @JvmSynthetic
    internal fun applyVolume() {
        synchronized(lock) { applyVolumeLocked() }
    }

    private fun applyVolumeLocked() {
        val gain = effectiveVolume()
        musicClip?.let { setClipGain(it, gain) }
        for (clip in activeClips) setClipGain(clip, gain)
    }

    private fun effectiveVolume(): Float = (localVolume * (owner?.masterGain() ?: 1.0f)).coerceIn(0.0f, 1.0f)

    private fun setClipGain(clip: Clip, linear: Float) {
        if (!clip.isControlSupported(FloatControl.Type.MASTER_GAIN)) return
        val ctrl = clip.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
        val db = if (linear <= 0.0001f) ctrl.minimum else (20.0 * log10(linear.toDouble())).toFloat()
        ctrl.value = db.coerceIn(ctrl.minimum, ctrl.maximum)
    }

    companion object {
        @JvmSynthetic
        internal fun makeSfx(owner: Audio, format: AudioFormat, pcm: ByteArray): Sound = Sound().apply {
            this.owner = owner
            this.format = format
            this.pcm = pcm
            this.isMusic = false
        }

        @JvmSynthetic
        internal fun makeMusic(owner: Audio, format: AudioFormat, pcm: ByteArray): Sound = Sound().apply {
            this.owner = owner
            this.format = format
            this.pcm = pcm
            this.isMusic = true
        }
    }
}
