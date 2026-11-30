package io.github.tunlezah.roadguard.reminder

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What became of a request to play the reminder. */
enum class ChimeOutcome {
    Started,

    /** A sequence was still playing, so this request was dropped: sequences never overlap. */
    AlreadyPlaying,

    /** Another app holds the audio -- a phone call, typically -- so the reminder kept quiet. */
    NoAudioFocus,

    /** The audio output could not be created or started. */
    Unavailable,
}

/** The reminder's sound, as the monitor sees it. */
interface ReminderSound {

    /** Plays one reminder sequence, unless one is already playing. */
    fun play(): ChimeOutcome

    /** Stops any sequence at once and releases everything it held. Safe to call at any time. */
    fun stop()
}

/** One playable copy of the sequence. Created per sequence and released after it. */
interface ChimeOutput {
    /** @return false when playback could not start. */
    fun start(): Boolean
    fun stop()
    fun release()
}

/** Makes a [ChimeOutput] for some PCM, or null when the platform cannot. */
fun interface ChimeOutputFactory {
    fun create(samples: ShortArray, sampleRate: Int): ChimeOutput?
}

/** Audio focus: asked for before each sequence and given back after it. */
interface AudioFocusGate {
    /**
     * @param onLost called if focus is taken away mid-sequence, so the chime stops for a call.
     * @return true when the sequence may play.
     */
    fun acquire(onLost: () -> Unit): Boolean
    fun release()
}

/**
 * Plays the reminder chime, one sequence at a time, and releases everything after each.
 *
 * ### Nothing is held between reminders
 *
 * Each sequence gets its own output, created when it starts and released when it ends -- by
 * finishing, by [stop], or by losing audio focus. Between reminders Roadguard holds no audio track
 * and no audio focus, so a minute's silence costs nothing and an app that wants the audio is never
 * blocked by a reminder that is not playing.
 *
 * ### Never two at once
 *
 * A request while a sequence is playing is dropped ([ChimeOutcome.AlreadyPlaying]), so however the
 * monitor is driven -- overlapping places, a burst of updates -- two sequences can never sound over
 * each other.
 *
 * ### Polite with other audio
 *
 * Focus is requested as transient and duckable, the way a navigation prompt asks for it: music
 * dips for two seconds rather than stopping. If focus is refused -- during a call, for instance --
 * the sequence is skipped rather than played over the top, and the next interval tries again.
 *
 * Thread-safe: the monitor, the finishing timer and the platform's focus callback may all call in.
 * Free of Android itself; [AudioTrackChimeOutputs] and [SystemAudioFocusGate] adapt the platform.
 */
class ChimePlayer(
    private val scope: CoroutineScope,
    private val outputs: ChimeOutputFactory,
    private val focus: AudioFocusGate,
    /**
     * The sequence to play. A function, so the two seconds of PCM are synthesised on first use --
     * on the monitor's thread, when a chime is first due -- rather than when the recording service
     * builds the player on the main thread.
     */
    samples: () -> ShortArray = { ChimeSynth.sequence() },
    private val sampleRate: Int = ChimeSynth.SAMPLE_RATE,
) : ReminderSound {

    private val pcm: ShortArray by lazy(samples)

    private val lock = Any()
    private var output: ChimeOutput? = null
    private var finishing: Job? = null

    /** How long one sequence plays before it is released. */
    val sequenceMs: Long get() = pcm.size * 1_000L / sampleRate

    val isPlaying: Boolean get() = synchronized(lock) { output != null }

    override fun play(): ChimeOutcome = synchronized(lock) {
        if (output != null) return ChimeOutcome.AlreadyPlaying
        if (!focus.acquire(onLost = ::stop)) return ChimeOutcome.NoAudioFocus
        val created = runCatching { outputs.create(pcm, sampleRate) }.getOrNull()
        if (created == null) {
            focus.release()
            return ChimeOutcome.Unavailable
        }
        if (!runCatching { created.start() }.getOrDefault(false)) {
            runCatching { created.release() }
            focus.release()
            return ChimeOutcome.Unavailable
        }
        output = created
        finishing = scope.launch {
            delay(sequenceMs + RELEASE_GRACE_MS)
            finish(created)
        }
        ChimeOutcome.Started
    }

    override fun stop() {
        synchronized(lock) {
            finishing?.cancel()
            finishing = null
            output?.let(::finish)
        }
    }

    /** Ends [which], if it is still the one playing: stops it, releases it, gives focus back. */
    private fun finish(which: ChimeOutput) = synchronized(lock) {
        if (output !== which) return
        output = null
        finishing = null
        runCatching { which.stop() }
        runCatching { which.release() }
        focus.release()
    }

    companion object {
        /** Released this long after the last sample, so the output's own buffer has drained. */
        const val RELEASE_GRACE_MS: Long = 250L
    }
}
