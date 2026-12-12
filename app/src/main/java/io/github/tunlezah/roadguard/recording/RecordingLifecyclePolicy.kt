package io.github.tunlezah.roadguard.recording

import io.github.tunlezah.roadguard.settings.PowerConnectedAction

/**
 * When the recording service may stand itself down.
 *
 * A `camera`-typed foreground service keeps the process important and, once promoted from a
 * visible Activity, keeps the process's while-in-use camera grant. That is exactly what recording
 * needs -- and exactly what must *end* when recording does. A service that lingers after Stop is a
 * process that still holds the camera grant, still runs the sensor, thermal and tick loops, and can
 * still be told to record again by a power event, which is how a phone that was stopped keeps
 * recording in the background. So the service stops itself the moment a session is over.
 *
 * Pure, so the one rule that decides whether a stopped recorder leaves a foreground service behind
 * is unit tested rather than discovered on a phone.
 */
object ServiceStandDown {

    /**
     * Whether the service should leave the foreground and stop.
     *
     * @param sessionActive a user- or policy-started session is still running (starting, recording
     *   or reconnecting). Never stand down under one.
     * @param holdsWakeLock a clip is still being finalised, or the recorder still needs the CPU.
     *   Standing down here would drop the wake lock before the last MP4 has its closing index.
     * @param armed true once a session has actually run this service instance, or the user has
     *   asked to stop. Without it, the idle state a freshly started service passes through before
     *   its first segment would stop the service before it ever recorded.
     */
    fun shouldStandDown(sessionActive: Boolean, holdsWakeLock: Boolean, armed: Boolean): Boolean =
        armed && !sessionActive && !holdsWakeLock
}

/**
 * Whether Roadguard may start recording on its own, without the driver pressing Record.
 *
 * Two automatic triggers exist -- opening the app, and vehicle power being connected -- and both
 * must yield to one thing: an explicit Stop. A driver who stops recording has said they are done;
 * re-arming on the next app open or the next time the phone sees power turns Stop into a suggestion.
 * So a manual Stop latches ([SessionJournal.wasUserStopped]) and both automatic triggers stand down
 * until the driver records manually again, which clears the latch.
 *
 * Pure, so the rule is unit tested rather than inferred from behaviour in a car park.
 *
 * ### Every return to the app counts, not just the first launch
 *
 * A dashcam's activity routinely outlives a drive: the phone sleeps in the cradle, the parked watch
 * ends the session, and the next morning the driver comes back to the same activity. Auto-start
 * that fired once per activity instance did nothing for a driver who had switched to another app
 * in between, and one who trusted it drove off unrecorded. So each return to the foreground is
 * considered once, and power that arrived while the app was in the background, or while the screen
 * was off, counts as a connection when the app is next on screen. Neither can stack a second
 * session: the recorder ignores a start while one is running.
 *
 * A screen that went to sleep and woke again with Roadguard still on top is not a return, though:
 * unlocking straight back into Roadguard does not start recording by the open-app rule. Power
 * connected in the meantime still does, when the power setting says to start recording
 * ([rearmsWhenStopped]).
 */
object AutoStartPolicy {

    /**
     * Whether the activity being stopped makes the next resume a fresh chance to auto-start.
     *
     * The activity shows over the lock screen, so every screen off and on is a stop and a resume
     * with Roadguard never having left the top. If that counted as a return, then after a stop
     * Roadguard made by policy -- "stop when power disconnects", or the end of the parked watch,
     * neither of which sets the Stop latch -- every screen wake would start a new recording on
     * battery. A notification lighting the screen is enough for that, and it defeats the driver's
     * own power setting.
     *
     * So only a stop with the screen still on re-arms: by the time the activity is stopped for a
     * screen that is going to sleep, the screen is no longer interactive, whereas another app or
     * the home screen covering Roadguard leaves it interactive. Power that arrives while the screen
     * is off is a separate trigger and is still acted on when the screen wakes.
     *
     * @param screenInteractive `PowerManager.isInteractive` as the activity is stopped.
     */
    fun rearmsWhenStopped(screenInteractive: Boolean): Boolean = screenInteractive

    /** Whether bringing the app to the foreground should start recording. */
    fun shouldAutoStartOnOpen(
        setupComplete: Boolean,
        autoStartEnabled: Boolean,
        userStopped: Boolean,
    ): Boolean = setupComplete && autoStartEnabled && !userStopped

    /**
     * Whether vehicle power being connected should start recording, by the activity while it is
     * on screen. Only for [PowerConnectedAction.StartRecording]; "Ask me" is answered by
     * [PowerStartPrompter] with a notification instead.
     */
    fun shouldStartOnPowerConnected(
        setupComplete: Boolean,
        action: PowerConnectedAction,
        userStopped: Boolean,
        sessionActive: Boolean,
    ): Boolean = setupComplete &&
        action == PowerConnectedAction.StartRecording &&
        !userStopped &&
        !sessionActive

    /**
     * Decides which power readings are a fresh connection, for one activity instance.
     *
     * Fed for the activity's whole life, not only while it is on screen, so power that comes and
     * goes while the app is in the background is still seen; the activity acts on a connection
     * found while it was away when it next comes back.
     *
     * Two signals, because neither is enough alone. The battery state shows a rising edge when
     * the process is awake to watch it. But Android holds broadcasts for a frozen background
     * process and merges the queued battery updates into the latest one on release, so an
     * off-then-on overnight can arrive as a single "on". The connect broadcast is not merged
     * away, so a connect newer than any this activity has seen is a connection too. The two
     * usually describe the same plug-in moments apart; [SAME_CONNECTION_WINDOW_MS] keeps that
     * from counting twice.
     *
     * What this activity found when it was created is only a baseline: a cold launch that finds
     * the phone already on power has seen no connection, however recent, and must not start
     * recording on its own; the open-app rule decides that case.
     *
     * Not thread-safe: fed from the main thread only.
     */
    class PowerConnectionTracker {
        private var lastSeenOnPower: Boolean? = null
        private var transitionBaselineTaken = false
        private var lastConnectedAtEpochMs: Long? = null
        private var lastReportedAtMs: Long? = null

        /**
         * A battery-state reading. [onPower] is null while the plug state is unknown, which is no
         * evidence either way and leaves the last known state in place. True for a seen change
         * from off to on.
         */
        fun onPowerState(onPower: Boolean?, nowElapsedMs: Long): Boolean {
            if (onPower == null) return false
            val rising = lastSeenOnPower == false && onPower
            lastSeenOnPower = onPower
            return rising && report(nowElapsedMs)
        }

        /**
         * The newest connect broadcast's time, or null when the newest transition is not a connect.
         * True for a connect this activity has not seen before.
         */
        fun onConnectTransition(connectedAtEpochMs: Long?, nowElapsedMs: Long): Boolean {
            if (!transitionBaselineTaken) {
                transitionBaselineTaken = true
                lastConnectedAtEpochMs = connectedAtEpochMs
                return false
            }
            if (connectedAtEpochMs == null || connectedAtEpochMs == lastConnectedAtEpochMs) return false
            lastConnectedAtEpochMs = connectedAtEpochMs
            return report(nowElapsedMs)
        }

        private fun report(nowElapsedMs: Long): Boolean {
            val last = lastReportedAtMs
            if (last != null && nowElapsedMs - last in 0 until SAME_CONNECTION_WINDOW_MS) return false
            lastReportedAtMs = nowElapsedMs
            return true
        }
    }

    /**
     * Two connection signals this close together are the same plug-in. Ten seconds covers the
     * gap between the connect broadcast and the battery update that follows it; nobody unplugs
     * and replugs a car charger faster than that and means two different things.
     */
    const val SAME_CONNECTION_WINDOW_MS = 10_000L

    /**
     * Whether an intent asks, with authority, to resume recording.
     *
     * The activity is exported -- it is the launcher -- so any app can send it the "resume" flag.
     * The flag alone used to be enough to start the camera and to override an explicit Stop. Now
     * the request must also carry the one-time token Roadguard's own notification was issued
     * ([SessionJournal.issueResumeToken]); [consumeToken] checks and burns it. The token is only
     * consumed when the flag is present, so an ordinary open never spends one. A request that
     * fails is not an error: the intent is treated as an ordinary open, which the auto-start and
     * Stop-latch rules then decide.
     */
    fun isAuthorisedResume(
        resumeFlag: Boolean,
        token: String?,
        consumeToken: (String?) -> Boolean,
    ): Boolean = resumeFlag && consumeToken(token)
}
