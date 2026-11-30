package io.github.tunlezah.roadguard.reminder

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * The reminder sound, checked as numbers rather than by ear: gentle (well below full scale, no
 * clicks), short, three distinct dings at a moderate pitch.
 */
class ChimeSynthTest {

    private val spec = ChimeSynth.Spec()
    private val pcm = ChimeSynth.sequence(spec)
    private val rate = ChimeSynth.SAMPLE_RATE

    private fun window(fromMs: Int, toMs: Int): List<Short> = pcm.slice(fromMs * rate / 1_000 until toMs * rate / 1_000)

    private fun rms(samples: List<Short>): Double = sqrt(samples.sumOf { it.toDouble() * it } / samples.size)

    @Test
    fun `the sequence lasts about two seconds`() {
        val expectedMs = (spec.dings - 1) * spec.spacingMs + spec.dingMs
        assertThat(pcm.size).isEqualTo(expectedMs * rate / 1_000)
        assertThat(ChimeSynth.durationMs(spec)).isEqualTo(expectedMs.toLong())
        assertThat(ChimeSynth.durationMs(spec)).isIn(1_500L..3_000L)
    }

    @Test
    fun `it peaks at the configured level, far below full scale, and never clips`() {
        val peak = pcm.maxOf { abs(it.toInt()) }
        assertThat(peak.toDouble()).isWithin(2.0).of(spec.peak * Short.MAX_VALUE)
        assertThat(peak).isLessThan(Short.MAX_VALUE / 2)
    }

    @Test
    fun `it starts and ends in silence, so it cannot click`() {
        assertThat(pcm.first()).isEqualTo(0.toShort())
        val peak = pcm.maxOf { abs(it.toInt()) }
        assertThat(abs(pcm.last().toInt())).isLessThan(peak / 100)
        // The first millisecond rises gently rather than jumping.
        assertThat(window(0, 1).maxOf { abs(it.toInt()) }).isLessThan(peak / 4)
    }

    @Test
    fun `three dings, each louder at its start than just before it`() {
        assertThat(spec.dings).isEqualTo(3)
        for (index in 1 until spec.dings) {
            val onset = index * spec.spacingMs
            val before = rms(window(onset - 60, onset - 10))
            val after = rms(window(onset + 10, onset + 60))
            assertThat(after).isGreaterThan(before * 3)
        }
    }

    @Test
    fun `each ding dies away rather than holding a tone`() {
        val early = rms(window(20, 70))
        val late = rms(window(spec.spacingMs - 120, spec.spacingMs - 70))
        assertThat(late).isLessThan(early / 4)
    }

    @Test
    fun `the pitch is the configured moderate one, not a piercing alarm band`() {
        val ding = window(10, 210).map { it.toDouble() }
        val atPitch = goertzel(ding, spec.frequencyHz)
        val alarmBand = goertzel(ding, 3_100.0)
        assertThat(atPitch).isGreaterThan(alarmBand * 50)
        assertThat(spec.frequencyHz).isAtLeast(500.0)
        assertThat(spec.frequencyHz).isAtMost(1_200.0)
    }

    @Test
    fun `the same spec always makes the same sound`() {
        assertThat(ChimeSynth.sequence(spec).contentEquals(pcm)).isTrue()
    }

    /** Power at one frequency, the standard Goertzel recurrence. */
    private fun goertzel(samples: List<Double>, frequency: Double): Double {
        val coefficient = 2 * cos(2 * PI * frequency / rate)
        var previous = 0.0
        var beforePrevious = 0.0
        for (sample in samples) {
            val current = sample + coefficient * previous - beforePrevious
            beforePrevious = previous
            previous = current
        }
        return previous * previous + beforePrevious * beforePrevious - coefficient * previous * beforePrevious
    }
}
