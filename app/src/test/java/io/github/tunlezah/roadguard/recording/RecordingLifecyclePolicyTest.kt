package io.github.tunlezah.roadguard.recording

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.github.tunlezah.roadguard.settings.PowerConnectedAction
import org.junit.Test

/**
 * The two rules that decide whether a stopped dashcam stays stopped.
 *
 * [ServiceStandDown] keeps the recording service from outliving its recording -- a lingering
 * `camera` foreground service is a process that still holds the camera grant and can be told to
 * record again, which is how a phone that was stopped keeps recording in the background.
 * [AutoStartPolicy] keeps the two automatic triggers -- opening the app, and vehicle power -- from
 * quietly undoing an explicit Stop.
 *
 * Both are pure, so the behaviour a driver relies on is pinned here rather than discovered on a
 * phone.
 */
class RecordingLifecyclePolicyTest {

    // ── ServiceStandDown ────────────────────────────────────────────────────────────────

    @Test
    fun `an unarmed service never stands down, however idle it looks`() {
        // Before the first segment a fresh service is idle; standing down then would stop it
        // before it ever recorded.
        assertThat(ServiceStandDown.shouldStandDown(sessionActive = false, holdsWakeLock = false, armed = false))
            .isFalse()
    }

    @Test
    fun `an armed service stands down only when idle and holding no wake lock`() {
        assertWithMessage("active session")
            .that(ServiceStandDown.shouldStandDown(sessionActive = true, holdsWakeLock = false, armed = true))
            .isFalse()
        assertWithMessage("still finalising a clip")
            .that(ServiceStandDown.shouldStandDown(sessionActive = false, holdsWakeLock = true, armed = true))
            .isFalse()
        assertWithMessage("idle, nothing pending")
            .that(ServiceStandDown.shouldStandDown(sessionActive = false, holdsWakeLock = false, armed = true))
            .isTrue()
    }

    @Test
    fun `a parked session keeps the service, and with it the grant to reopen the camera`() {
        // Standing down while parked would make resuming by itself impossible: only a camera
        // service that is already running may open the camera without the app on screen.
        val parked = RecordingUiState(status = RecorderStatus.Parked)
        assertThat(ServiceStandDown.shouldStandDown(parked.isSessionActive, parked.holdsWakeLock, armed = true))
            .isFalse()
        // ...and once the watch ends the session, it stands down like after any other stop.
        val asleep = RecordingUiState(status = RecorderStatus.Idle, endedWhileParked = true)
        assertThat(ServiceStandDown.shouldStandDown(asleep.isSessionActive, asleep.holdsWakeLock, armed = true))
            .isTrue()
    }

    // ── AutoStartPolicy: opening the app ─────────────────────────────────────────────────

    @Test
    fun `opening the app auto-starts only when set up, enabled and not explicitly stopped`() {
        assertWithMessage("happy path")
            .that(AutoStartPolicy.shouldAutoStartOnOpen(setupComplete = true, autoStartEnabled = true, userStopped = false))
            .isTrue()
        assertWithMessage("setup not finished")
            .that(AutoStartPolicy.shouldAutoStartOnOpen(setupComplete = false, autoStartEnabled = true, userStopped = false))
            .isFalse()
        assertWithMessage("auto-start turned off")
            .that(AutoStartPolicy.shouldAutoStartOnOpen(setupComplete = true, autoStartEnabled = false, userStopped = false))
            .isFalse()
        assertWithMessage("the driver pressed Stop")
            .that(AutoStartPolicy.shouldAutoStartOnOpen(setupComplete = true, autoStartEnabled = true, userStopped = true))
            .isFalse()
    }

    // ── AutoStartPolicy: power connected ─────────────────────────────────────────────────

    @Test
    fun `power connected starts recording only when the setting asks for it`() {
        for (action in PowerConnectedAction.entries) {
            val expected = action == PowerConnectedAction.StartRecording
            assertWithMessage(action.name)
                .that(
                    AutoStartPolicy.shouldStartOnPowerConnected(
                        setupComplete = true,
                        action = action,
                        userStopped = false,
                        sessionActive = false,
                    ),
                )
                .isEqualTo(expected)
        }
    }

    @Test
    fun `power connected stands down after an explicit stop, and while already recording`() {
        assertWithMessage("explicit stop still in force")
            .that(
                AutoStartPolicy.shouldStartOnPowerConnected(
                    setupComplete = true,
                    action = PowerConnectedAction.StartRecording,
                    userStopped = true,
                    sessionActive = false,
                ),
            )
            .isFalse()
        assertWithMessage("already recording")
            .that(
                AutoStartPolicy.shouldStartOnPowerConnected(
                    setupComplete = true,
                    action = PowerConnectedAction.StartRecording,
                    userStopped = false,
                    sessionActive = true,
                ),
            )
            .isFalse()
        assertWithMessage("setup not finished")
            .that(
                AutoStartPolicy.shouldStartOnPowerConnected(
                    setupComplete = false,
                    action = PowerConnectedAction.StartRecording,
                    userStopped = false,
                    sessionActive = false,
                ),
            )
            .isFalse()
    }

    // ── AutoStartPolicy: power connections seen by one activity ──────────────────────────

    private val window = AutoStartPolicy.SAME_CONNECTION_WINDOW_MS

    @Test
    fun `a cold launch already on power is not a connection`() {
        val tracker = AutoStartPolicy.PowerConnectionTracker()
        assertWithMessage("first battery reading, on power")
            .that(tracker.onPowerState(onPower = true, nowElapsedMs = 0))
            .isFalse()
        // A connect broadcast from before this activity existed is the baseline, not news.
        assertWithMessage("first transition reading, an old connect")
            .that(tracker.onConnectTransition(connectedAtEpochMs = 1_000L, nowElapsedMs = 0))
            .isFalse()
        assertWithMessage("still on power")
            .that(tracker.onPowerState(onPower = true, nowElapsedMs = 60_000))
            .isFalse()
    }

    @Test
    fun `a seen change from battery to power is a connection, once`() {
        val tracker = AutoStartPolicy.PowerConnectionTracker()
        tracker.onPowerState(onPower = false, nowElapsedMs = 0)
        tracker.onConnectTransition(connectedAtEpochMs = null, nowElapsedMs = 0)
        assertThat(tracker.onPowerState(onPower = true, nowElapsedMs = 100_000)).isTrue()
        // The connect broadcast for the same plug-in, moments later, is not a second connection.
        assertThat(tracker.onConnectTransition(connectedAtEpochMs = 5_000_000L, nowElapsedMs = 101_000)).isFalse()
    }

    @Test
    fun `the connect broadcast alone is enough when the battery updates were merged away`() {
        // A frozen background process gets queued battery updates merged into the newest, so an
        // overnight off-then-on can arrive as "on" after "on". The connect broadcast survives.
        val tracker = AutoStartPolicy.PowerConnectionTracker()
        tracker.onPowerState(onPower = true, nowElapsedMs = 0)
        tracker.onConnectTransition(connectedAtEpochMs = 1_000L, nowElapsedMs = 0)
        assertThat(tracker.onPowerState(onPower = true, nowElapsedMs = 40_000_000)).isFalse()
        assertThat(tracker.onConnectTransition(connectedAtEpochMs = 9_000_000L, nowElapsedMs = 40_000_100)).isTrue()
        // ...and the same broadcast seen again is not news.
        assertThat(tracker.onConnectTransition(connectedAtEpochMs = 9_000_000L, nowElapsedMs = 40_100_000)).isFalse()
    }

    @Test
    fun `a disconnect, a consumed transition and an unknown plug state are never connections`() {
        val tracker = AutoStartPolicy.PowerConnectionTracker()
        tracker.onPowerState(onPower = false, nowElapsedMs = 0)
        tracker.onConnectTransition(connectedAtEpochMs = null, nowElapsedMs = 0)
        assertThat(tracker.onConnectTransition(connectedAtEpochMs = null, nowElapsedMs = 1_000)).isFalse()
        assertThat(tracker.onPowerState(onPower = null, nowElapsedMs = 2_000)).isFalse()
        // Unknown in between leaves "off" in place, so the connection after it is still seen.
        assertThat(tracker.onPowerState(onPower = true, nowElapsedMs = 3_000)).isTrue()
    }

    @Test
    fun `two real connections far enough apart both count`() {
        val tracker = AutoStartPolicy.PowerConnectionTracker()
        tracker.onPowerState(onPower = false, nowElapsedMs = 0)
        assertThat(tracker.onPowerState(onPower = true, nowElapsedMs = 1_000)).isTrue()
        tracker.onPowerState(onPower = false, nowElapsedMs = 2_000)
        assertWithMessage("replugged inside the window: the same connection")
            .that(tracker.onPowerState(onPower = true, nowElapsedMs = 1_000 + window - 1))
            .isFalse()
        tracker.onPowerState(onPower = false, nowElapsedMs = 1_000 + window + 1)
        assertWithMessage("replugged after the window")
            .that(tracker.onPowerState(onPower = true, nowElapsedMs = 1_000 + 2 * window))
            .isTrue()
    }

    // ── AutoStartPolicy: the resume notification ─────────────────────────────────────────

    @Test
    fun `a resume is honoured only with the flag and a token the journal accepts`() {
        val spent = mutableListOf<String?>()
        val consume: (String?) -> Boolean = { token -> spent += token; token == "good" }

        assertWithMessage("flag and valid token")
            .that(AutoStartPolicy.isAuthorisedResume(resumeFlag = true, token = "good", consumeToken = consume))
            .isTrue()
        assertWithMessage("flag alone, as any app could send")
            .that(AutoStartPolicy.isAuthorisedResume(resumeFlag = true, token = null, consumeToken = consume))
            .isFalse()
        assertWithMessage("flag and a guessed token")
            .that(AutoStartPolicy.isAuthorisedResume(resumeFlag = true, token = "guess", consumeToken = consume))
            .isFalse()
        assertThat(spent).containsExactly("good", null, "guess").inOrder()

        spent.clear()
        assertWithMessage("an ordinary open never spends a token")
            .that(AutoStartPolicy.isAuthorisedResume(resumeFlag = false, token = "good", consumeToken = consume))
            .isFalse()
        assertThat(spent).isEmpty()
    }

    @Test
    fun `a resume token works once, so a replayed notification intent is an ordinary open`() {
        // The journal's real contract, modelled: true once for the issued token, then cleared.
        var issued: String? = "token-1"
        val consume: (String?) -> Boolean = { token ->
            (token != null && token == issued).also { if (it) issued = null }
        }
        assertThat(AutoStartPolicy.isAuthorisedResume(true, "token-1", consume)).isTrue()
        assertThat(AutoStartPolicy.isAuthorisedResume(true, "token-1", consume)).isFalse()
    }

    @Test
    fun `an unauthorised resume still falls under the stop latch like any open`() {
        // The activity treats a failed resume as an ordinary open; an ordinary open after an
        // explicit Stop does not record.
        val resume = AutoStartPolicy.isAuthorisedResume(resumeFlag = true, token = "forged") { false }
        assertThat(resume).isFalse()
        assertThat(
            AutoStartPolicy.shouldAutoStartOnOpen(setupComplete = true, autoStartEnabled = true, userStopped = true),
        ).isFalse()
    }

    @Test
    fun `only a stop with the screen still on re-arms auto-start`() {
        // Another app or the home screen covered Roadguard: the driver left, and coming back counts.
        assertThat(AutoStartPolicy.rearmsWhenStopped(screenInteractive = true)).isTrue()
        // The screen went to sleep with Roadguard on top: the stop alone does not re-arm. Whether
        // the wake that follows is a return is wakeCountsAsReturn's decision, below.
        assertThat(AutoStartPolicy.rearmsWhenStopped(screenInteractive = false)).isFalse()
    }

    // ── AutoStartPolicy: the screen waking with Roadguard on top ─────────────────────────

    @Test
    fun `of all twelve combinations, a wake counts as a return in exactly these rows`() {
        // Every combination of keyguard showing, plug state (on power, on battery, unknown) and
        // power newly connected while the screen was off, with the rows that count spelled out.
        val returns = mutableListOf<Triple<Boolean, Boolean?, Boolean>>()
        for (keyguardShowing in listOf(false, true)) {
            for (onExternalPower in listOf(true, false, null)) {
                for (connectedWhileAway in listOf(false, true)) {
                    if (AutoStartPolicy.wakeCountsAsReturn(keyguardShowing, onExternalPower, connectedWhileAway)) {
                        returns += Triple(keyguardShowing, onExternalPower, connectedWhileAway)
                    }
                }
            }
        }
        assertThat(returns).containsExactly(
            // No lock screen showing: every plug state, connected while away or not.
            Triple(false, true, false),
            Triple(false, true, true),
            Triple(false, false, false),
            Triple(false, false, true),
            Triple(false, null, false),
            Triple(false, null, true),
            // Locked: only power that was already there.
            Triple(true, true, false),
        )
    }

    @Test
    fun `a phone in its cradle on permanent power, woken in the morning, is a return`() {
        // The regression this rule exists for: the phone slept in the cradle overnight with
        // Roadguard on top, and the driver wakes it over a locked lock screen to drive off.
        assertThat(
            AutoStartPolicy.wakeCountsAsReturn(keyguardShowing = true, onExternalPower = true, powerConnectedWhileAway = false),
        ).isTrue()
    }

    @Test
    fun `on battery, a screen lighting up over a locked lock screen is not a return`() {
        // The pocket case: after a stop made by policy, a notification lighting the screen must
        // not start a new recording on battery.
        assertThat(
            AutoStartPolicy.wakeCountsAsReturn(keyguardShowing = true, onExternalPower = false, powerConnectedWhileAway = false),
        ).isFalse()
    }

    @Test
    fun `power that arrived while the screen was off does not make the wake a return`() {
        // That connection is the power-connected trigger's, under its own setting; counting the wake
        // it caused would record for a driver who chose "Ask me" or "Do nothing".
        assertThat(
            AutoStartPolicy.wakeCountsAsReturn(keyguardShowing = true, onExternalPower = true, powerConnectedWhileAway = true),
        ).isFalse()
    }

    @Test
    fun `with no lock screen showing, waking the screen is a return`() {
        // Nothing to unlock, so waking is all that coming back can mean.
        assertThat(
            AutoStartPolicy.wakeCountsAsReturn(keyguardShowing = false, onExternalPower = false, powerConnectedWhileAway = false),
        ).isTrue()
    }

    @Test
    fun `an unknown plug state over a locked lock screen is not a return`() {
        // No battery broadcast yet is no evidence of power, so it must not count as being on it.
        assertThat(
            AutoStartPolicy.wakeCountsAsReturn(keyguardShowing = true, onExternalPower = null, powerConnectedWhileAway = false),
        ).isFalse()
    }
}
