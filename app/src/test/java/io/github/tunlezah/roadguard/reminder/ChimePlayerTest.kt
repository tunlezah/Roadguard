package io.github.tunlezah.roadguard.reminder

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The chime player: one sequence at a time, audio focus held only while it plays, and every
 * output released -- whether the sequence finishes, is stopped, or loses focus. Virtual time, so
 * nothing here waits for real seconds.
 */
class ChimePlayerTest {

    private class FakeOutput : ChimeOutput {
        var started = 0
        var stopped = 0
        var released = 0
        var startSucceeds = true
        override fun start(): Boolean {
            started++
            return startSucceeds
        }

        override fun stop() {
            stopped++
        }

        override fun release() {
            released++
        }
    }

    private class FakeOutputs : ChimeOutputFactory {
        val made = mutableListOf<FakeOutput>()
        var available = true
        var startSucceeds = true
        override fun create(samples: ShortArray, sampleRate: Int): ChimeOutput? {
            if (!available) return null
            return FakeOutput().also {
                it.startSucceeds = startSucceeds
                made += it
            }
        }
    }

    private class FakeFocus : AudioFocusGate {
        var grant = true
        var held = 0
        var acquired = 0
        var onLost: (() -> Unit)? = null
        override fun acquire(onLost: () -> Unit): Boolean {
            if (!grant) return false
            acquired++
            held++
            this.onLost = onLost
            return true
        }

        override fun release() {
            held--
        }
    }

    private val outputs = FakeOutputs()
    private val focus = FakeFocus()

    /** A one-second sequence, so the arithmetic is easy to follow. */
    private fun TestScope.player() = ChimePlayer(
        scope = backgroundScope,
        outputs = outputs,
        focus = focus,
        samples = { ShortArray(ChimeSynth.SAMPLE_RATE) },
    )

    @Test
    fun `a sequence plays and is released once it has finished`() = runTest {
        val player = player()
        assertThat(player.play()).isEqualTo(ChimeOutcome.Started)
        assertThat(player.isPlaying).isTrue()
        assertThat(focus.held).isEqualTo(1)

        advanceTimeBy(player.sequenceMs + ChimePlayer.RELEASE_GRACE_MS + 1)
        runCurrent()

        val output = outputs.made.single()
        assertThat(output.started).isEqualTo(1)
        assertThat(output.released).isEqualTo(1)
        assertThat(player.isPlaying).isFalse()
        assertThat(focus.held).isEqualTo(0)
    }

    @Test
    fun `a request while a sequence plays is dropped, so sequences never overlap`() = runTest {
        val player = player()
        player.play()
        advanceTimeBy(300)
        assertThat(player.play()).isEqualTo(ChimeOutcome.AlreadyPlaying)
        assertThat(player.play()).isEqualTo(ChimeOutcome.AlreadyPlaying)
        assertThat(outputs.made).hasSize(1)
        assertThat(focus.acquired).isEqualTo(1)
    }

    @Test
    fun `after one sequence finishes the next may play`() = runTest {
        val player = player()
        player.play()
        advanceTimeBy(player.sequenceMs + ChimePlayer.RELEASE_GRACE_MS + 1)
        runCurrent()
        assertThat(player.play()).isEqualTo(ChimeOutcome.Started)
        assertThat(outputs.made).hasSize(2)
        assertThat(outputs.made.first().released).isEqualTo(1)
    }

    @Test
    fun `stop ends a sequence at once and releases everything`() = runTest {
        val player = player()
        player.play()
        advanceTimeBy(200)
        player.stop()
        val output = outputs.made.single()
        assertThat(output.stopped).isEqualTo(1)
        assertThat(output.released).isEqualTo(1)
        assertThat(focus.held).isEqualTo(0)
        // The finishing timer was cancelled: nothing is released twice.
        advanceTimeBy(5_000)
        runCurrent()
        assertThat(output.released).isEqualTo(1)
    }

    @Test
    fun `stop with nothing playing is harmless`() = runTest {
        val player = player()
        player.stop()
        player.stop()
        assertThat(outputs.made).isEmpty()
        assertThat(focus.held).isEqualTo(0)
    }

    @Test
    fun `without audio focus nothing plays and nothing is created`() = runTest {
        focus.grant = false
        val player = player()
        assertThat(player.play()).isEqualTo(ChimeOutcome.NoAudioFocus)
        assertThat(outputs.made).isEmpty()
        assertThat(player.isPlaying).isFalse()
    }

    @Test
    fun `losing focus mid-sequence -- a call coming in -- stops it`() = runTest {
        val player = player()
        player.play()
        focus.onLost!!.invoke()
        assertThat(player.isPlaying).isFalse()
        assertThat(outputs.made.single().released).isEqualTo(1)
        assertThat(focus.held).isEqualTo(0)
    }

    @Test
    fun `an output that cannot be made gives focus back`() = runTest {
        outputs.available = false
        val player = player()
        assertThat(player.play()).isEqualTo(ChimeOutcome.Unavailable)
        assertThat(focus.held).isEqualTo(0)
    }

    @Test
    fun `an output that will not start is released and gives focus back`() = runTest {
        outputs.startSucceeds = false
        val player = player()
        assertThat(player.play()).isEqualTo(ChimeOutcome.Unavailable)
        assertThat(outputs.made.single().released).isEqualTo(1)
        assertThat(focus.held).isEqualTo(0)
        assertThat(player.isPlaying).isFalse()
    }

    @Test
    fun `the sound is not synthesised until it is first needed`() = runTest {
        var made = 0
        val player = ChimePlayer(backgroundScope, outputs, focus, samples = {
            made++
            ShortArray(ChimeSynth.SAMPLE_RATE)
        })
        assertThat(made).isEqualTo(0)
        player.play()
        player.stop()
        player.play()
        assertThat(made).isEqualTo(1)
    }

    @Test
    fun `the default sequence is the synthesised chime`() = runTest {
        val player = ChimePlayer(backgroundScope, outputs, focus)
        assertThat(player.sequenceMs).isEqualTo(ChimeSynth.durationMs())
    }
}
