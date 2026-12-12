package io.github.tunlezah.roadguard.recording

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Pins down [runSupervised], which keeps the recorder's collectors running.
 *
 * Two promises, pulling opposite ways: a collector that fails is brought back, so one bug in one
 * handler cannot silently stop the recorder reacting to the battery or a stall; and a collector
 * that fails every time it starts is *not* brought back forever, because that is a loop burning
 * the battery to write the same stack trace. Cancellation, meanwhile, must pass straight through,
 * or stopping a session would leave collectors running behind it.
 */
class SupervisedCollectorTest {

    private class RecordingLog : SupervisedCollector.Log {
        val restarts = mutableListOf<String>()
        val gaveUp = mutableListOf<Pair<String, Int>>()
        override fun restarting(name: String, failure: Throwable) {
            restarts += name
        }

        override fun gaveUp(name: String, restarts: Int, failure: Throwable) {
            gaveUp += name to restarts
        }
    }

    private fun TestScope.supervise(log: RecordingLog, block: suspend () -> Unit) = launch {
        runSupervised("test", now = { currentTime }, log = log, block = block)
    }

    @Test
    fun `a collector that fails once is restarted after a second and carries on`() = runTest {
        val log = RecordingLog()
        var starts = 0
        val job = supervise(log) {
            starts++
            if (starts == 1) throw IllegalStateException("first run fails")
            awaitCancellation()
        }

        runCurrent()
        assertThat(starts).isEqualTo(1)
        advanceTimeBy(SupervisedCollector.RESTART_DELAY_MS - 1)
        runCurrent()
        assertThat(starts).isEqualTo(1)
        advanceTimeBy(1)
        runCurrent()
        assertThat(starts).isEqualTo(2)
        assertThat(job.isActive).isTrue()
        assertThat(log.restarts).containsExactly("test")
        assertThat(log.gaveUp).isEmpty()

        job.cancel()
    }

    @Test
    fun `a collector that always fails stops after five restarts and does not spin`() = runTest {
        val log = RecordingLog()
        var starts = 0
        val job = supervise(log) {
            starts++
            throw IllegalStateException("always")
        }

        advanceUntilIdle()

        // The first run plus five restarts, then it stays down.
        assertThat(starts).isEqualTo(1 + SupervisedCollector.MAX_RESTARTS)
        assertThat(log.restarts).hasSize(SupervisedCollector.MAX_RESTARTS)
        assertThat(log.gaveUp).containsExactly("test" to SupervisedCollector.MAX_RESTARTS)
        assertThat(job.isCompleted).isTrue()
        // And the restarts were spaced, not back to back.
        assertThat(currentTime).isEqualTo(SupervisedCollector.MAX_RESTARTS * SupervisedCollector.RESTART_DELAY_MS)
    }

    @Test
    fun `failures spread out over more than a minute keep being restarted`() = runTest {
        val log = RecordingLog()
        var starts = 0
        val job = supervise(log) {
            starts++
            // Runs for twenty seconds, then fails: three a minute, inside the budget forever.
            delay(20_000)
            throw IllegalStateException("now and then")
        }

        advanceTimeBy(30 * 60_000L)
        runCurrent()

        assertThat(log.gaveUp).isEmpty()
        assertThat(starts).isGreaterThan(60)
        assertThat(job.isActive).isTrue()
        job.cancel()
    }

    @Test
    fun `the budget is a sliding minute, so a burst long ago does not count`() = runTest {
        val log = RecordingLog()
        var starts = 0
        val job = supervise(log) {
            starts++
            // Five quick failures, then a long healthy run that fails too, then four more quick
            // ones: ten restarts, never more than five inside one minute.
            if (starts == 6) delay(5 * 60_000L)
            if (starts <= 10) throw IllegalStateException("burst")
            awaitCancellation()
        }

        advanceUntilIdle()

        assertThat(log.gaveUp).isEmpty()
        assertThat(log.restarts).hasSize(10)
        assertThat(starts).isEqualTo(11)
        assertThat(job.isActive).isTrue()
        job.cancel()
    }

    @Test
    fun `cancelling the supervisor stops the collector and is never restarted`() = runTest {
        val log = RecordingLog()
        var starts = 0
        var cancelled = false
        val job = supervise(log) {
            starts++
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        runCurrent()

        job.cancel()
        advanceUntilIdle()

        assertThat(cancelled).isTrue()
        assertThat(job.isCancelled).isTrue()
        assertThat(starts).isEqualTo(1)
        assertThat(log.restarts).isEmpty()
    }

    @Test
    fun `cancellation thrown from inside the collector is passed on, not restarted`() = runTest {
        val log = RecordingLog()
        var starts = 0
        val job = supervise(log) {
            starts++
            throw CancellationException("gone")
        }

        advanceUntilIdle()

        assertThat(starts).isEqualTo(1)
        assertThat(log.restarts).isEmpty()
        assertThat(job.isCancelled).isTrue()
    }

    @Test
    fun `a collector that finishes is finished`() = runTest {
        val log = RecordingLog()
        var starts = 0
        val job = supervise(log) { starts++ }

        advanceUntilIdle()

        assertThat(starts).isEqualTo(1)
        assertThat(job.isCompleted).isTrue()
        assertThat(log.restarts).isEmpty()
    }
}
