package io.github.tunlezah.roadguard.recording

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Runs one of the recorder's long-lived collectors so that a failure in it cannot quietly end it.
 *
 * The controller watches settings, heat, power, the camera, location, orientation, its own tick and
 * the watchdog, each in a collector of its own. They used to be plain children of one job, so an
 * exception escaping any of them cancelled all ten: the recorder kept writing the clip it had, but
 * nothing would roll it over, react to the battery or notice a stall again until the service was
 * restarted. A bug in one handler must cost that handler a second, not the whole supervision.
 *
 * So an exception is logged and [block] is started again after [restartDelayMs]. A collector that
 * keeps failing is not allowed to spin: once it has been restarted [maxRestarts] times within
 * [windowMs] it stays down, and says so as an error, because by then the failure is not transient
 * and restarting it is only burning the battery to produce the same stack trace.
 *
 * [CancellationException] is never caught: cancelling supervision -- a stop, a detach -- must stop
 * every collector at once. Neither is an [Error]: that says the runtime itself is in trouble, and
 * it goes on to the scope's own handler like any other failure there. A [block] that simply
 * returns is finished and is not restarted.
 *
 * @param now a monotonic clock in milliseconds; injected so the restart budget is unit tested.
 */
internal suspend fun runSupervised(
    name: String,
    restartDelayMs: Long = SupervisedCollector.RESTART_DELAY_MS,
    maxRestarts: Int = SupervisedCollector.MAX_RESTARTS,
    windowMs: Long = SupervisedCollector.WINDOW_MS,
    now: () -> Long = SystemClock::elapsedRealtime,
    log: SupervisedCollector.Log = SupervisedCollector.AndroidLog,
    block: suspend () -> Unit,
) {
    val restarts = ArrayDeque<Long>()
    while (true) {
        try {
            block()
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val at = now()
            while (restarts.isNotEmpty() && at - restarts.first() >= windowMs) restarts.removeFirst()
            if (restarts.size >= maxRestarts) {
                log.gaveUp(name, restarts.size, failure)
                return
            }
            restarts.addLast(at)
            log.restarting(name, failure)
        }
        delay(restartDelayMs)
    }
}

/** Tuning and logging for [runSupervised]. */
internal object SupervisedCollector {

    /** Long enough that a failure caused by a passing condition has a chance to clear. */
    const val RESTART_DELAY_MS = 1_000L

    /** Restarts allowed within [WINDOW_MS] before a collector is left down. */
    const val MAX_RESTARTS = 5

    const val WINDOW_MS = 60_000L

    /** Where [runSupervised] reports; an interface only so tests can see what it said. */
    interface Log {
        fun restarting(name: String, failure: Throwable)
        fun gaveUp(name: String, restarts: Int, failure: Throwable)
    }

    object AndroidLog : Log {
        private const val TAG = "RoadguardSupervision"

        override fun restarting(name: String, failure: Throwable) {
            android.util.Log.w(TAG, "the $name collector failed; restarting it", failure)
        }

        override fun gaveUp(name: String, restarts: Int, failure: Throwable) {
            android.util.Log.e(
                TAG,
                "the $name collector failed again after $restarts restarts within a minute; leaving it stopped",
                failure,
            )
        }
    }
}
