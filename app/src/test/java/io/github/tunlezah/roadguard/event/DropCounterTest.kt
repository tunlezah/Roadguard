package io.github.tunlezah.roadguard.event

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Pins down how [EventSensorSource] accounts for samples it could not deliver: every one counted,
 * and a log line for the first and then once per hundred, so a stuck collector shows up without a
 * line per sample.
 */
class DropCounterTest {

    @Test
    fun `every drop is counted`() {
        val counter = DropCounter()
        repeat(250) { counter.record() }
        assertThat(counter.count).isEqualTo(250L)
    }

    @Test
    fun `the first drop is logged, then one in every hundred`() {
        val counter = DropCounter()
        val logged = (1..350).filter { counter.record() }
        assertThat(logged).containsExactly(1, 101, 201, 301).inOrder()
    }

    @Test
    fun `nothing is counted until something is dropped`() {
        assertThat(DropCounter().count).isEqualTo(0L)
    }

    @Test
    fun `the buffer holds several seconds of the fastest stream`() {
        // 100 Hz is what the event mode asks for; anything under a few seconds is a rollover's worth.
        val secondsAt100Hz = EventSensorSource.SAMPLE_BUFFER / 100
        assertThat(secondsAt100Hz).isAtLeast(10)
    }
}
