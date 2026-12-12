package io.github.tunlezah.roadguard.recording

import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Closes the clip being recorded when the process is about to die of an uncaught exception.
 *
 * An MP4 is only playable once its index has been written at the end. A crash anywhere in the
 * process -- the map, the gallery, a bug in the UI -- used to take the recorder down with the clip
 * still open, so the minutes leading up to the crash were lost along with it. Android's own
 * uncaught-exception handler kills the process at once; this one runs first, asks the recorder to
 * finalise ([RecordingController.finalizeForCrash]), and then hands the exception on unchanged.
 *
 * Only exceptions in Kotlin or Java code arrive here. A native crash or a kill by the system ends
 * the process without running any handler at all; start-up reconciliation deals with those clips.
 *
 * The rules a handler in a dying process has to keep:
 *
 * * **Always delegate.** The previous handler is what reports the crash and ends the process.
 *   Whatever happens here, it is called, with the original thread and exception.
 * * **Never throw, never hang.** The finaliser is bounded by [TIMEOUT_MS] and anything it throws is
 *   swallowed. Android allows a crashing app only a few seconds before it is killed regardless.
 * * **Never build anything.** The controller is reached only if it already exists; creating the
 *   dependency graph in a dying process would only add a second failure to the first.
 * * **No re-entry.** A second uncaught exception while one is being handled -- from the finaliser's
 *   own work, or another thread crashing at the same moment -- goes straight to the previous
 *   handler instead of waiting its turn behind a finaliser that may be what is failing.
 */
object CrashFinalizer {

    /** How long a crash waits for the open clip to finalise; a clip normally closes in well under a second. */
    const val TIMEOUT_MS = 2_500L

    private const val TAG = "RoadguardCrash"

    /**
     * Chains a finalising handler in front of the current default handler.
     *
     * @param controllerProvider returns the recording controller if it already exists, and null
     *   otherwise. It must not create one.
     */
    fun install(controllerProvider: () -> RecordingController?) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(
            Handler(previous, TIMEOUT_MS) { timeoutMs ->
                if (controllerProvider()?.finalizeForCrash(timeoutMs) == true) {
                    Log.i(TAG, "the clip being recorded was closed before the crash")
                }
            },
        )
    }

    /**
     * The handler itself, separate from [install] so it can be tested without touching the
     * process-wide default.
     *
     * @param finalize closes whatever is being recorded, waiting up to the given milliseconds.
     */
    internal class Handler(
        private val previous: Thread.UncaughtExceptionHandler?,
        private val timeoutMs: Long,
        private val finalize: (timeoutMs: Long) -> Unit,
    ) : Thread.UncaughtExceptionHandler {

        private val handling = AtomicBoolean(false)

        override fun uncaughtException(thread: Thread, error: Throwable) {
            if (handling.compareAndSet(false, true)) {
                try {
                    finalize(timeoutMs)
                } catch (failure: Throwable) {
                    runCatching { Log.e(TAG, "could not close the clip before the crash", failure) }
                } finally {
                    handling.set(false)
                }
            }
            delegate(thread, error)
        }

        private fun delegate(thread: Thread, error: Throwable) {
            try {
                if (previous != null) {
                    previous.uncaughtException(thread, error)
                } else {
                    // What the runtime would have done with no handler installed. Not the thread
                    // group: it would look up the default handler, which is this one.
                    System.err.println("Exception in thread \"${thread.name}\"")
                    error.printStackTrace()
                }
            } catch (ignored: Throwable) {
                // The runtime ignores anything an uncaught-exception handler throws; so does this.
            }
        }
    }
}
