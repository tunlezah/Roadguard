package io.github.tunlezah.roadguard.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.tunlezah.roadguard.location.LocationEngine
import io.github.tunlezah.roadguard.core.RoadguardContainer
import io.github.tunlezah.roadguard.recording.AutoStartPolicy
import io.github.tunlezah.roadguard.recording.RecorderStatus
import io.github.tunlezah.roadguard.recording.RecordingService
import io.github.tunlezah.roadguard.power.PlugType
import io.github.tunlezah.roadguard.power.PowerTransition
import io.github.tunlezah.roadguard.settings.OrientationMode
import io.github.tunlezah.roadguard.settings.ScreenSaverSetting
import io.github.tunlezah.roadguard.settings.Settings as RoadguardSettings
import io.github.tunlezah.roadguard.ui.main.LocalScreenSaverMode
import io.github.tunlezah.roadguard.ui.main.ScreenSaverMode
import io.github.tunlezah.roadguard.ui.main.ScreenSaverOverlay
import io.github.tunlezah.roadguard.ui.main.ScreenSaverPolicy
import io.github.tunlezah.roadguard.ui.main.WakeTouchFilter
import io.github.tunlezah.roadguard.ui.security.KeyguardUnlockGate
import io.github.tunlezah.roadguard.ui.security.LocalUnlockGate
import io.github.tunlezah.roadguard.ui.theme.RoadguardTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Roadguard's only activity.
 *
 * ### Why the activity is thin
 *
 * The camera and the recording loop belong to [RecordingService], not here. That is not tidiness:
 * Android grants a process its while-in-use camera capability at the moment a camera foreground
 * service is promoted *while the app is visible*, and once granted it survives this activity being
 * destroyed and the screen turning off. So the activity's real jobs are to be visible when the
 * service starts, to render state the recorder publishes, and to get out of the way.
 *
 * ### Orientation
 *
 * The requested orientation is applied at runtime from the user's setting rather than fixed in the
 * manifest. The default follows the *device*, including when the system rotation lock is on, because
 * a phone clipped into a landscape cradle should give a landscape UI and a landscape recording -- and
 * the recording's orientation is derived from the physical device orientation regardless of what the
 * window does.
 *
 * ### Screen saver
 *
 * The window's brightness belongs to the activity, and so does the earliest sight of a touch, so the
 * screen saver ([ScreenSaverPolicy]) runs here: it dims or blackens the window during a recording
 * that nobody is touching, and puts the window back whenever it ends, the recording stops or the
 * activity pauses. Keep-screen-on is not part of it.
 */
class MainActivity : ComponentActivity() {

    private val container: RoadguardContainer by lazy { RoadguardContainer.from(this) }

    private val unlockGate by lazy { KeyguardUnlockGate(this) }

    /**
     * Set once auto-start has been evaluated for this visit to the app, and cleared by each of the
     * returns [AutoStartPolicy] lists. A new activity instance starts unset, so a cold open always
     * counts. [onStop] clears it when the driver left with the screen still on -- another app or
     * the home screen covered Roadguard ([AutoStartPolicy.rearmsWhenStopped]). [unlockReceiver]
     * clears it when the phone is unlocked. And [onResume] clears it when the screen wakes with
     * Roadguard still on top and the wake counts ([AutoStartPolicy.wakeCountsAsReturn]): no lock
     * screen showing, or external power that was already there. The screen merely lighting up
     * over a locked lock screen on battery does not clear it, and nor does a rotation: the
     * manifest declares configChanges for it.
     */
    private var autoStartConsidered = false

    /**
     * The last [onStop] was made with the screen no longer interactive: the screen went to sleep
     * with Roadguard on top. Read and cleared at the next [onResume], where the wake is weighed by
     * [AutoStartPolicy.wakeCountsAsReturn].
     */
    private var stoppedWithScreenOff = false

    /**
     * Hears the phone being unlocked, for the activity's whole life. Unlocking is the driver
     * deliberately coming back, so it is a return: it clears [autoStartConsidered] and, if the
     * activity is already resumed, considers auto-start now through the same
     * [maybeAutoStartRecording] every other return uses, with the same settings, Stop latch and
     * camera checks. If the activity is not resumed yet, the next [onResume] considers it. The
     * broadcast carries no resume token and is never taken for a resume request; and it cannot
     * start a second recording, because the first consideration sets [autoStartConsidered] again
     * and the recorder ignores a start while a session is running.
     */
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_PRESENT) return
            autoStartConsidered = false
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) maybeAutoStartRecording()
        }
    }

    /**
     * Sees power connections for this activity's whole life, including while it is in the
     * background, and never counts what it found at creation. See
     * [AutoStartPolicy.PowerConnectionTracker].
     */
    private val powerConnections = AutoStartPolicy.PowerConnectionTracker()

    /** Power was connected while the app was in the background; acted on at the next resume. */
    private var powerConnectedWhileAway = false

    /** When the driver last touched the screen, on the elapsed-realtime clock. */
    private val lastInteractionAtMs = MutableStateFlow(SystemClock.elapsedRealtime())

    /**
     * Whether the activity's window has input focus; false while a dialog, the notification shade
     * or another window has it. False until the first report, so a window that never gains focus
     * leaves the screen saver off -- bright, which is the safe direction.
     */
    private val windowFocused = MutableStateFlow(false)

    /** What the screen saver is doing now; read by the touch filter and the composition. */
    private val screenSaverMode = MutableStateFlow(ScreenSaverMode.Awake)

    private val wakeTouchFilter = WakeTouchFilter()

    /** True while the preview surface is detached because of the black screen, not for any other reason. */
    private var previewDetachedBySaver = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        // Starting the service is only legal from a visible activity, so it is done here, after the
        // user has answered, rather than from a callback somewhere deeper in the app.
        if (granted[Manifest.permission.CAMERA] == true) startRecordingService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        observePowerForAutoStart()
        observeScreenSaver()
        // Not exported: the unlock broadcast comes from the system, which still delivers it.
        ContextCompat.registerReceiver(
            this,
            unlockReceiver,
            IntentFilter(Intent.ACTION_USER_PRESENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        setContent {
            val settings by container.settings.collectAsState()
            // Battery-safe mode and a parked recorder both let the screen sleep.
            val letScreenSleep by remember {
                container.recordingController.state
                    .map { it.batterySafe || it.status == RecorderStatus.Parked }
                    .distinctUntilChanged()
            }.collectAsState(initial = false)
            ApplyWindowPolicy(settings, letScreenSleep)

            RoadguardTheme(
                themeSetting = settings.theme,
                useDynamicColour = settings.useDynamicColour,
            ) {
                val saverMode by screenSaverMode.collectAsState()
                // The activity shows over the lock screen; this is what keeps that from meaning
                // "everything works without the PIN". See UnlockGate.
                CompositionLocalProvider(
                    LocalUnlockGate provides unlockGate,
                    LocalScreenSaverMode provides saverMode,
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        RoadguardApp(
                            container = container,
                            onRequestCorePermissions = ::requestCorePermissions,
                            onRequestMicrophonePermission = ::requestMicrophonePermission,
                            onOpenAppSettings = ::openAppSettings,
                            onStartRecording = ::startRecordingService,
                            onStopRecording = { RecordingService.send(this@MainActivity, RecordingService.ACTION_STOP) },
                        )
                        // Drawn over whichever screen is showing, not only the driving screen: a
                        // recording left on the gallery or settings costs the same display power.
                        if (saverMode == ScreenSaverMode.Black) {
                            val recording by container.recordingController.state.collectAsState()
                            ScreenSaverOverlay(
                                recording = recording,
                                onWake = ::noteInteraction,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A tap on the "resume recording" notification while the activity already exists.
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Coming back to the app is when a permission granted in system settings takes effect:
        // let a running recording service claim the foreground-service types it now may. Only
        // while it runs -- starting it here would put a foreground notification up on every open.
        if (container.recordingController.isAttached) {
            RecordingService.send(this, RecordingService.ACTION_REFRESH_TYPES)
        }
        container.mapRepository.refresh(container.settings.value.mapPackageId)
        container.weatherRepository.start()
        // The viewfinder is only worth producing frames for while the UI is on screen.
        container.recordingController.setPreviewEnabled(true)
        // Coming back counts as a touch: whoever brought the app forward is looking at it.
        noteInteraction()
        // Location follows the *screen*, not the recording. A map and a speed readout that only
        // work once you press record are not much use for deciding whether to press record.
        if (container.settingsSnapshot().locationEnabled) {
            container.locationEngine.request(LocationEngine.Client.Ui, UI_LOCATION_INTERVAL_MS)
        } else {
            container.locationEngine.release(LocationEngine.Client.Ui)
        }
        // A screen that slept with Roadguard on top and has now woken may be a return. Weighed
        // before either start below: it needs to know whether power was newly connected while the
        // screen was off, and maybeStartOnPowerConnectedWhileAway consumes that; and it must clear
        // autoStartConsidered before maybeAutoStartRecording reads it.
        rearmIfWakeCountsAsReturn()
        // Auto-start last, once the app is visible: a camera foreground service may only be
        // promoted from a visible Activity, and onResume is exactly that moment.
        maybeAutoStartRecording()
        maybeStartOnPowerConnectedWhileAway()
    }

    override fun onPause() {
        super.onPause()
        // The saver only runs while resumed. Whatever it did to the window is undone here, so the
        // brightness never stays pinned low behind a dialog, in split screen or after the app.
        val saverHadDetachedPreview = leaveScreenSaver()
        // Detaching the preview surface stops preview frames and their GPU compositing without
        // touching the recording: the Preview use case stays bound, it simply has nowhere to draw.
        if (container.settingsSnapshot().screenOffDimming) {
            container.recordingController.setPreviewEnabled(false)
        } else if (saverHadDetachedPreview) {
            container.recordingController.setPreviewEnabled(true)
        }
        container.weatherRepository.stop()
        // Releasing only the UI's claim. If a recording is running it holds its own, so going to
        // the home screen mid-drive does not interrupt the GNSS track.
        container.locationEngine.release(LocationEngine.Client.Ui)
    }

    override fun onStop() {
        super.onStop()
        // The next return to the app is a new chance to auto-start. If the driver left it, with
        // the screen still on, that return is coming and the flag is cleared now. A screen going to
        // sleep with Roadguard on top is no longer interactive by now; re-arming then would start a
        // new recording on every screen wake, so the wake is weighed when it happens instead
        // (rearmIfWakeCountsAsReturn), and an unlock re-arms through unlockReceiver. An unknown
        // answer keeps the earlier behaviour of re-arming. See [AutoStartPolicy.rearmsWhenStopped].
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive ?: true
        stoppedWithScreenOff = !interactive
        if (AutoStartPolicy.rearmsWhenStopped(screenInteractive = interactive)) {
            autoStartConsidered = false
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(unlockReceiver) }
        super.onDestroy()
    }

    /**
     * A dialog, the notification shade or another window took focus, or gave it back. Touches in
     * a dialog never reach [onUserInteraction], so the screen saver stays awake while the window
     * lacks focus ([ScreenSaverPolicy.mode]); and the change itself counts as an interaction, so
     * the idle timer starts again from the moment the dialog closes rather than from the last touch
     * before it opened.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        noteInteraction()
        windowFocused.value = hasFocus
    }

    /** Any touch or key press, before it is dispatched: the driver is using the screen. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        noteInteraction()
    }

    /**
     * Wakes the screen saver, and keeps the touch that woke a black screen from pressing whatever
     * is underneath it. The whole gesture is held back, not only its first event, so a press that
     * began on a black screen cannot turn into a click on Stop once the screen has woken.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val swallow = wakeTouchFilter.onTouch(
            gestureStart = action == MotionEvent.ACTION_DOWN,
            gestureEnd = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL,
            mode = screenSaverMode.value,
        )
        if (swallow) {
            noteInteraction()
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    private fun noteInteraction() {
        lastInteractionAtMs.value = SystemClock.elapsedRealtime()
    }

    /**
     * Runs the screen saver while the activity is resumed.
     *
     * Recomputed whenever the setting, the thermal plan, the recording state or the last touch
     * changes, and otherwise sleeps until the moment the idle timeout would expire: no polling.
     */
    private fun observeScreenSaver() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    combine(
                        container.settings.map { it.screenSaver },
                        container.recordingController.thermalPlan.map { it.dimDisplay },
                        container.recordingController.state.map { it.isRecording },
                        lastInteractionAtMs,
                        windowFocused,
                    ) { setting, thermalDim, recording, touchedAt, focused ->
                        SaverInputs(setting, thermalDim, recording, touchedAt, focused)
                    }
                        .distinctUntilChanged()
                        .collectLatest { inputs ->
                            while (true) {
                                val idleFor = SystemClock.elapsedRealtime() - inputs.touchedAtMs
                                applyScreenSaver(
                                    ScreenSaverPolicy.mode(
                                        inputs.setting,
                                        inputs.thermalDim,
                                        inputs.recording,
                                        idleFor,
                                        windowFocused = inputs.windowFocused,
                                    ),
                                )
                                val wait = ScreenSaverPolicy.msUntilChange(
                                    inputs.setting,
                                    inputs.thermalDim,
                                    inputs.recording,
                                    idleFor,
                                    windowFocused = inputs.windowFocused,
                                ) ?: break
                                delay(wait)
                            }
                        }
                }
                // A camera rebind at a segment boundary gives the new Preview a surface again.
                // Behind the black screen nobody would see it, so it is detached once more.
                launch {
                    container.recordingController.surfaceRequest.collect { request ->
                        if (request != null && previewDetachedBySaver) {
                            container.recordingController.setPreviewEnabled(false)
                        }
                    }
                }
            }
        }
    }

    private data class SaverInputs(
        val setting: ScreenSaverSetting,
        val thermalDim: Boolean,
        val recording: Boolean,
        val touchedAtMs: Long,
        val windowFocused: Boolean,
    )

    private fun applyScreenSaver(mode: ScreenSaverMode) {
        screenSaverMode.value = mode
        setWindowBrightness(ScreenSaverPolicy.windowBrightness(mode))
        val detach = ScreenSaverPolicy.detachesPreview(mode)
        if (detach && !previewDetachedBySaver) {
            previewDetachedBySaver = true
            container.recordingController.setPreviewEnabled(false)
        } else if (!detach && previewDetachedBySaver) {
            previewDetachedBySaver = false
            container.recordingController.setPreviewEnabled(true)
        }
    }

    /**
     * Puts the window back as the system would have it, without touching the preview: the caller
     * decides that, because [onPause] may want it detached anyway. Returns whether the saver had
     * detached it.
     */
    private fun leaveScreenSaver(): Boolean {
        screenSaverMode.value = ScreenSaverMode.Awake
        setWindowBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        val hadDetached = previewDetachedBySaver
        previewDetachedBySaver = false
        return hadDetached
    }

    private fun setWindowBrightness(brightness: Float) {
        val attributes = window.attributes
        if (attributes.screenBrightness == brightness) return
        attributes.screenBrightness = brightness
        window.attributes = attributes
    }

    /**
     * Applies the orientation and screen-on policy from settings.
     *
     * Battery-safe mode overrides "keep screen on": the display is the largest single draw on a
     * phone, and recording carries on with the screen off. So does a parked recorder, which is
     * saving power by definition and resumes by itself, screen on or off, when the car moves.
     */
    @Composable
    private fun ApplyWindowPolicy(settings: RoadguardSettings, letScreenSleep: Boolean) {
        LaunchedEffect(settings.orientationMode) {
            requestedOrientation = when (settings.orientationMode) {
                // fullSensor rather than sensor: a cradle-mounted phone may sit at 180 degrees, and
                // it deliberately ignores the system rotation lock, which a dashcam should.
                OrientationMode.FollowDevice -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                OrientationMode.FollowSystem -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                OrientationMode.LockPortrait -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                OrientationMode.LockLandscape -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
        }
        val keepAwake = settings.keepScreenOn && !letScreenSleep
        LaunchedEffect(keepAwake) {
            if (keepAwake) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    /**
     * Requests the permissions recording actually needs.
     *
     * The microphone is deliberately excluded: it is requested only when the user turns audio
     * recording on, so a user who never wants audio is never asked for it.
     */
    private fun requestCorePermissions() {
        val wanted = listOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            // minSdk 34: POST_NOTIFICATIONS is always a runtime permission here.
            Manifest.permission.POST_NOTIFICATIONS,
        ).filter { permission ->
            ContextCompat.checkSelfPermission(this, permission) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (wanted.isEmpty()) {
            startRecordingService()
        } else {
            permissionLauncher.launch(wanted.toTypedArray())
        }
    }

    private fun requestMicrophonePermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            lifecycleScope.launch {
                container.settingsRepository.update { it.copy(microphoneEnabled = true) }
            }
        } else {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun startRecordingService() {
        RecordingService.start(this, RecordingService.ACTION_START)
    }

    /**
     * Honours the "Start recording automatically" setting, and the "tap to resume" notification.
     *
     * The setting promises recording begins "when Roadguard opens". It is considered once each
     * time the app comes to the foreground -- not once per activity instance, which a dashcam's
     * activity routinely outlives (see [AutoStartPolicy]) -- when setup is done and the camera
     * permission is held; the controller applies the configured start-up delay and ignores the
     * request if a recording is already running or being torn down.
     *
     * A return counts when this activity instance is new (a cold open, or one recreated after the
     * process died); when it was last stopped with the screen still on, so the driver went to
     * another app or the home screen and has come back ([AutoStartPolicy.rearmsWhenStopped]); when
     * the phone is unlocked while the activity exists ([unlockReceiver]); and when the screen wakes
     * with Roadguard still on top and either no lock screen is showing or the phone is on external
     * power that was not newly connected while the screen was off
     * ([AutoStartPolicy.wakeCountsAsReturn]). The screen merely lighting up over a locked lock
     * screen on battery does not count, so a stop made by the power policy or the end of the
     * parked watch is not undone by the next notification that lights the screen. Power connected
     * while the screen was off is a separate trigger, handled by
     * [maybeStartOnPowerConnectedWhileAway] under its own setting, and a resume-notification tap
     * always counts.
     */
    private fun maybeAutoStartRecording() {
        // A tap on Roadguard's own "resume recording" notification is an explicit request to
        // record, so it is honoured whatever the auto-start setting says, and every time it
        // happens. The flag alone proves nothing -- any app can put it on an intent -- so it
        // counts only with the one-time token that notification carried.
        val resumeRequested = takeResumeRequest()
        if (!resumeRequested && autoStartConsidered) return
        if (!resumeRequested) autoStartConsidered = true
        // Read the *persisted* settings, not the hot snapshot: on a cold launch that snapshot
        // can still hold the compiled-in defaults (setupComplete = false) until DataStore's
        // first read lands, which would silently skip auto-start for exactly the user who
        // relies on it. first() waits for the real value.
        lifecycleScope.launch {
            val settings = container.settingsRepository.settings.first()
            if (!settings.setupComplete) return@launch
            // A resume tap is an explicit request and always honoured. An ordinary open honours the
            // auto-start setting, and stands down if the driver's last action was an explicit Stop.
            if (!resumeRequested &&
                !AutoStartPolicy.shouldAutoStartOnOpen(
                    setupComplete = settings.setupComplete,
                    autoStartEnabled = settings.autoStartRecording,
                    userStopped = container.sessionJournal.wasUserStopped(),
                )
            ) {
                return@launch
            }
            val cameraGranted = ContextCompat.checkSelfPermission(
                this@MainActivity,
                Manifest.permission.CAMERA,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!cameraGranted) return@launch
            // A camera foreground service may only be promoted from a visible Activity, so do
            // not start once the app has slipped into the background while we were reading.
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            startRecordingService()
        }
    }

    /**
     * After a stop made with the screen off, decides whether this wake is a return to the app and,
     * if so, clears [autoStartConsidered] so [maybeAutoStartRecording] considers auto-start.
     *
     * A keyguard state that cannot be read is taken as showing, and a plug state not yet known as
     * no evidence of power: both are the direction that does not start recording. Must run before
     * [maybeStartOnPowerConnectedWhileAway], which consumes [powerConnectedWhileAway].
     */
    private fun rearmIfWakeCountsAsReturn() {
        if (!stoppedWithScreenOff) return
        stoppedWithScreenOff = false
        val keyguardShowing = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: true
        val power = container.powerMonitor.state.value
        val onExternalPower = if (power.plugType == PlugType.Unknown) null else power.isOnExternalPower
        if (AutoStartPolicy.wakeCountsAsReturn(
                keyguardShowing = keyguardShowing,
                onExternalPower = onExternalPower,
                powerConnectedWhileAway = powerConnectedWhileAway,
            )
        ) {
            autoStartConsidered = false
        }
    }

    /**
     * Reads and removes the resume request on the current intent; true only for an authorised one.
     *
     * Both extras are stripped whatever the outcome, so the same intent -- delivered again by a
     * rotation, or kept as the activity's intent -- is never weighed twice. A replayed intent
     * (from recents, or after the process was killed) still carries its token on the copy Android
     * kept, but the token was spent on first use, so the replay is an ordinary open.
     */
    private fun takeResumeRequest(): Boolean {
        val current = intent ?: return false
        val flag = current.getBooleanExtra(EXTRA_RESUME_RECORDING, false)
        val token = current.getStringExtra(EXTRA_RESUME_TOKEN)
        current.removeExtra(EXTRA_RESUME_RECORDING)
        current.removeExtra(EXTRA_RESUME_TOKEN)
        return AutoStartPolicy.isAuthorisedResume(
            resumeFlag = flag,
            token = token,
            consumeToken = container.sessionJournal::consumeResumeToken,
        )
    }

    /**
     * Starts recording when vehicle power is connected while the app is open, or was connected
     * while it was in the background.
     *
     * This is where "start when power is connected" lives, rather than in a service that would have
     * to linger between drives to hear the broadcast. A camera foreground service may only be
     * promoted from a visible Activity, so the connection is only acted on while this Activity is
     * resumed -- which is also the only time it could legally start the camera. The last power
     * state seen is kept while the app is away, so a phone plugged in while Roadguard sat in the
     * background starts recording when the driver brings it back. Only a *seen* rising edge counts:
     * a cold launch already plugged in is not a fresh connection and must not start recording on
     * its own. An explicit Stop, an already-running session, and the setting are all honoured by
     * [AutoStartPolicy].
     */
    private fun observePowerForAutoStart() {
        // The whole life of the activity, not repeatOnLifecycle: a connection that happens while
        // the app is in the background must still be seen to be acted on when it comes back.
        lifecycleScope.launch {
            container.powerMonitor.state
                // Unknown is "no battery broadcast yet", not "on battery".
                .map { if (it.plugType == PlugType.Unknown) null else it.isOnExternalPower }
                .distinctUntilChanged()
                .collect { onPower ->
                    onPowerConnection(powerConnections.onPowerState(onPower, SystemClock.elapsedRealtime()))
                }
        }
        lifecycleScope.launch {
            container.powerMonitor.transitions
                .map { (it as? PowerTransition.Connected)?.atEpochMs }
                .distinctUntilChanged()
                .collect { connectedAt ->
                    onPowerConnection(powerConnections.onConnectTransition(connectedAt, SystemClock.elapsedRealtime()))
                }
        }
    }

    private fun onPowerConnection(connected: Boolean) {
        if (!connected) return
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            maybeStartOnPowerConnected()
        } else {
            powerConnectedWhileAway = true
        }
    }

    /**
     * Acts on a connection that happened while the app was away, now that starting the camera is
     * allowed again -- provided the power is still there: plugged in and out again in the
     * background is not a reason to record.
     */
    private fun maybeStartOnPowerConnectedWhileAway() {
        if (!powerConnectedWhileAway) return
        powerConnectedWhileAway = false
        if (container.powerMonitor.state.value.isOnExternalPower) maybeStartOnPowerConnected()
    }

    private fun maybeStartOnPowerConnected() {
        lifecycleScope.launch {
            val settings = container.settingsRepository.settings.first()
            if (!AutoStartPolicy.shouldStartOnPowerConnected(
                    setupComplete = settings.setupComplete,
                    action = settings.onPowerConnected,
                    userStopped = container.sessionJournal.wasUserStopped(),
                    sessionActive = container.recordingController.state.value.isSessionActive,
                )
            ) {
                return@launch
            }
            val cameraGranted = ContextCompat.checkSelfPermission(
                this@MainActivity,
                Manifest.permission.CAMERA,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!cameraGranted) return@launch
            // Promotion is only legal while visible; do not start once the app has slipped away.
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            startRecordingService()
        }
    }

    /** Opens this app's system settings page, for a permanently denied permission. */
    private fun openAppSettings() {
        runCatching {
            startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.fromParts("package", packageName, null)),
            )
        }.onFailure { if (it !is ActivityNotFoundException) throw it }
    }

    companion object {
        /** Set on the intent of the "resume recording" notification. */
        const val EXTRA_RESUME_RECORDING = "io.github.tunlezah.roadguard.extra.RESUME_RECORDING"

        /**
         * The one-time token that proves a resume request came from Roadguard's own notification.
         * See [io.github.tunlezah.roadguard.recording.SessionJournal.issueResumeToken].
         */
        const val EXTRA_RESUME_TOKEN = "io.github.tunlezah.roadguard.extra.RESUME_TOKEN"

        /**
         * How often the UI wants a fix while it is on screen.
         *
         * One second: the map follows the vehicle and the speed chip is read at a glance, and this
         * is not the interval that matters for power -- the recorder's own claim, which the thermal
         * engine throttles, applies whenever a recording is running.
         */
        private const val UI_LOCATION_INTERVAL_MS = 1_000L
    }

}
