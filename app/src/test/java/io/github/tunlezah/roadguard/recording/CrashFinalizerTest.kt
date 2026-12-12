package io.github.tunlezah.roadguard.recording

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Pins down [CrashFinalizer.Handler], the uncaught-exception handler that closes the clip being
 * recorded before a crash ends the process.
 *
 * Its one non-negotiable duty is to hand every crash on to the handler that was there before it:
 * that is what reports the crash and ends the process. A handler that swallowed a crash, threw, or
 * hung would leave a dead app looking alive. Closing the clip is a bonus it attempts on the way.
 */
class CrashFinalizerTest {

    private class Previous : Thread.UncaughtExceptionHandler {
        val seen = mutableListOf<Pair<Thread, Throwable>>()

        @Synchronized
        override fun uncaughtException(thread: Thread, error: Throwable) {
            seen += thread to error
        }
    }

    @Test
    fun `a crash closes the clip and is then passed on unchanged`() {
        val previous = Previous()
        val timeouts = mutableListOf<Long>()
        val handler = CrashFinalizer.Handler(previous, CrashFinalizer.TIMEOUT_MS) { timeouts += it }
        val crash = IllegalStateException("boom")

        handler.uncaughtException(Thread.currentThread(), crash)

        assertThat(timeouts).containsExactly(CrashFinalizer.TIMEOUT_MS)
        assertThat(previous.seen).containsExactly(Thread.currentThread() to crash)
    }

    @Test
    fun `a finaliser that throws still lets the crash through`() {
        val previous = Previous()
        val handler = CrashFinalizer.Handler(previous, CrashFinalizer.TIMEOUT_MS) {
            throw IllegalStateException("the recorder is in no state to stop")
        }
        val crash = RuntimeException("original")

        handler.uncaughtException(Thread.currentThread(), crash)

        assertThat(previous.seen.single().second).isSameInstanceAs(crash)
    }

    @Test
    fun `a finaliser that fails with an Error still lets the crash through`() {
        val previous = Previous()
        val handler = CrashFinalizer.Handler(previous, CrashFinalizer.TIMEOUT_MS) { throw OutOfMemoryError("no room") }
        val crash = RuntimeException("original")

        handler.uncaughtException(Thread.currentThread(), crash)

        assertThat(previous.seen.single().second).isSameInstanceAs(crash)
    }

    @Test
    fun `a crash inside the handler goes straight to the previous handler`() {
        val previous = Previous()
        var finalizations = 0
        lateinit var handler: CrashFinalizer.Handler
        val second = IllegalStateException("second")
        handler = CrashFinalizer.Handler(previous, CrashFinalizer.TIMEOUT_MS) {
            finalizations++
            handler.uncaughtException(Thread.currentThread(), second)
        }
        val first = IllegalStateException("first")

        handler.uncaughtException(Thread.currentThread(), first)

        assertThat(finalizations).isEqualTo(1)
        assertThat(previous.seen.map { it.second }).containsExactly(second, first).inOrder()
    }

    @Test
    fun `a second thread crashing during finalisation is not held up behind it`() {
        val previous = Previous()
        val finalizing = CountDownLatch(1)
        val release = CountDownLatch(1)
        var finalizations = 0
        val handler = CrashFinalizer.Handler(previous, CrashFinalizer.TIMEOUT_MS) {
            finalizations++
            finalizing.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val first = IllegalStateException("first")
        val crashing = Thread { handler.uncaughtException(Thread.currentThread(), first) }
        crashing.start()
        assertThat(finalizing.await(5, TimeUnit.SECONDS)).isTrue()

        val second = IllegalStateException("second")
        handler.uncaughtException(Thread.currentThread(), second)
        // Passed on at once, while the first is still finalising.
        assertThat(previous.seen.map { it.second }).containsExactly(second)

        release.countDown()
        crashing.join(5_000)
        assertThat(finalizations).isEqualTo(1)
        assertThat(previous.seen.map { it.second }).containsExactly(second, first).inOrder()
    }

    @Test
    fun `later crashes are finalised again once the first has been handled`() {
        val previous = Previous()
        var finalizations = 0
        val handler = CrashFinalizer.Handler(previous, CrashFinalizer.TIMEOUT_MS) { finalizations++ }

        handler.uncaughtException(Thread.currentThread(), RuntimeException("one"))
        handler.uncaughtException(Thread.currentThread(), RuntimeException("two"))

        assertThat(finalizations).isEqualTo(2)
        assertThat(previous.seen).hasSize(2)
    }

    @Test
    fun `a previous handler that throws does not make this one throw`() {
        val handler = CrashFinalizer.Handler(
            previous = { _, _ -> throw IllegalStateException("the previous handler failed") },
            timeoutMs = CrashFinalizer.TIMEOUT_MS,
        ) {}

        handler.uncaughtException(Thread.currentThread(), RuntimeException("crash"))
        // Reaching here is the assertion.
    }

    @Test
    fun `with no previous handler the crash is still reported and nothing throws`() {
        var finalizations = 0
        val handler = CrashFinalizer.Handler(previous = null, timeoutMs = CrashFinalizer.TIMEOUT_MS) { finalizations++ }

        handler.uncaughtException(Thread.currentThread(), RuntimeException("crash"))

        assertThat(finalizations).isEqualTo(1)
    }

    @Test
    fun `the crash wait stays inside the few seconds Android allows a dying app`() {
        assertThat(CrashFinalizer.TIMEOUT_MS).isAtLeast(1_000L)
        assertThat(CrashFinalizer.TIMEOUT_MS).isAtMost(3_000L)
    }
}
