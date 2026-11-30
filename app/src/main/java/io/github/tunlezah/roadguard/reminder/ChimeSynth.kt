package io.github.tunlezah.roadguard.reminder

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The reminder sound: three soft electronic dings, in the manner of a car's seatbelt reminder.
 *
 * ### Why it is synthesised
 *
 * Generated here as 16-bit PCM rather than shipped as a recording, so there is no binary asset to
 * license, the exact shape of the sound is reviewable in code, and its properties -- how loud it
 * peaks, that it starts and ends in silence, how long it lasts -- are unit tested rather than
 * judged by ear once.
 *
 * ### Why it sounds the way it does
 *
 *  * **A bell-like ding, not a beep.** Each ding is a sine at [Spec.frequencyHz] with a quieter
 *    octave above it, both dying away exponentially after a soft 8 ms attack. A beep -- a tone that
 *    starts and stops at full level -- is what alarms are made of; a decaying tone reads as a chime.
 *  * **Moderate pitch.** 880 Hz (A5) carries in a car and through a pocket without the piercing
 *    quality of the 2-4 kHz band that smoke alarms and reversing beepers use on purpose.
 *  * **Well short of full scale.** The peak is [Spec.peak] of the maximum, about 10 dB of headroom:
 *    audible at the driver's own media volume, never the loudest thing the phone can make.
 *  * **Short.** Three dings, about two seconds, then silence until the next interval. No speech.
 */
object ChimeSynth {

    const val SAMPLE_RATE: Int = 24_000

    /**
     * @param frequencyHz the ding's fundamental.
     * @param dings how many dings in one sequence.
     * @param spacingMs from the start of one ding to the start of the next.
     * @param dingMs how long each ding rings before it is faded to silence.
     * @param peak the loudest sample, as a fraction of full scale.
     */
    data class Spec(
        val frequencyHz: Double = 880.0,
        val dings: Int = 3,
        val spacingMs: Int = 750,
        val dingMs: Int = 700,
        val peak: Double = 0.32,
        val attackMs: Double = 8.0,
        val decaySeconds: Double = 0.18,
        val overtoneLevel: Double = 0.22,
        val fadeOutMs: Double = 40.0,
    ) {
        init {
            require(dings >= 1) { "at least one ding" }
            require(peak > 0.0 && peak <= 1.0) { "peak must be within (0, 1]" }
            require(dingMs > fadeOutMs + attackMs) { "a ding must be longer than its attack and fade" }
        }

        /** The whole sequence's length, in samples at [SAMPLE_RATE]. */
        val totalSamples: Int get() = samplesFor((dings - 1) * spacingMs + dingMs)
    }

    /** One reminder sequence as mono 16-bit PCM at [SAMPLE_RATE]. */
    fun sequence(spec: Spec = Spec()): ShortArray {
        val ding = ding(spec)
        val mix = DoubleArray(spec.totalSamples)
        for (index in 0 until spec.dings) {
            val offset = samplesFor(index * spec.spacingMs)
            for (sample in ding.indices) {
                val at = offset + sample
                if (at < mix.size) mix[at] += ding[sample]
            }
        }
        // Normalise the whole sequence, so overlapping tails can never push it past the peak.
        val loudest = mix.maxOf { abs(it) }.takeIf { it > 0.0 } ?: 1.0
        val scale = spec.peak * Short.MAX_VALUE / loudest
        return ShortArray(mix.size) { (mix[it] * scale).roundToInt().coerceIn(-Short.MAX_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort() }
    }

    /** How long a sequence lasts, in milliseconds. */
    fun durationMs(spec: Spec = Spec()): Long = spec.totalSamples * 1_000L / SAMPLE_RATE

    /** One ding, unscaled. */
    private fun ding(spec: Spec): DoubleArray {
        val length = samplesFor(spec.dingMs)
        val attack = spec.attackMs / 1_000.0
        val fadeStart = (spec.dingMs - spec.fadeOutMs) / 1_000.0
        val fade = spec.fadeOutMs / 1_000.0
        return DoubleArray(length) { index ->
            val t = index.toDouble() / SAMPLE_RATE
            // Raised-cosine attack: no click at the start.
            val rise = if (t < attack) 0.5 - 0.5 * cos(PI * t / attack) else 1.0
            // Raised-cosine fade to exactly zero: no click at the end either.
            val fall = if (t > fadeStart) 0.5 + 0.5 * cos(PI * ((t - fadeStart) / fade).coerceAtMost(1.0)) else 1.0
            val fundamental = sin(2 * PI * spec.frequencyHz * t) * exp(-t / spec.decaySeconds)
            // The octave dies away twice as fast, so the ding starts bright and ends pure.
            val overtone = spec.overtoneLevel * sin(4 * PI * spec.frequencyHz * t) * exp(-2 * t / spec.decaySeconds)
            rise * fall * (fundamental + overtone)
        }
    }

    private fun samplesFor(ms: Int): Int = (ms.toLong() * SAMPLE_RATE / 1_000L).toInt()
}
