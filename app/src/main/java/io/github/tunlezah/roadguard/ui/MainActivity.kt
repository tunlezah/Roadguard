package io.github.tunlezah.roadguard.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.tunlezah.roadguard.location.LocationEngine
import io.github.tunlezah.roadguard.core.RoadguardContainer
import io.github.tunlezah.roadguard.recording.AutoStartPolicy
import io.github.tunlezah.roadguard.recording.RecorderStatus
import io.github.tunlezah.roadguard.recording.RecordingService
import io.github.tunlezah.roadguard.settings.OrientationMode
import io.github.tunlezah.roadguard.settings.Settings as RoadguardSettings
import io.github.tunlezah.roadguard.ui.security.KeyguardUnlockGate
import io.github.tunlezah.roadguard.ui.security.LocalUnlockGate
import io.github.tunlezah.roadguard.ui.theme.RoadguardTheme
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
 */
class MainActivity : ComponentActivity() {

    private val container: RoadguardContainer by lazy { RoadguardContainer.from(this) }

    private val unlockGate by lazy { KeyguardUnlockGate(this) }

    /**
     * True once recording has been started (by any route) during this Activity instance, so
     * auto-start fires at most once per launch. It is an instance field, and the manifest
     * declares configChanges for rotation, so a rotation does not reset it and does not
     * re-trigger a start; a genuine cold launch makes a new Activity and re-arms it.
     */
    private var hasStartedRecordingThisLaunch = false

    /** Set the first time auto-start is evaluated in this Activity instance, so it runs once. */
    private var autoStartConsidered = false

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
                // The activity shows over the lock screen; this is what keeps that from meaning
                // "everything works without the PIN". See UnlockGate.
                CompositionLocalProvider(LocalUnlockGate provides unlockGate) {
                    RoadguardApp(
                        container = container,
                        onRequestCorePermissions = ::requestCorePermissions,
                        onRequestMicrophonePermission = ::requestMicrophonePermission,
                        onOpenAppSettings = ::openAppSettings,
                        onStartRecording = ::startRecordingService,
                        onStopRecording = { RecordingService.send(this, RecordingService.ACTION_STOP) },
                    )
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
        // Location follows the *screen*, not the recording. A map and a speed readout that only
        // work once you press record are not much use for deciding whether to press record.
        if (container.settingsSnapshot().locationEnabled) {
            container.locationEngine.request(LocationEngine.Client.Ui, UI_LOCATION_INTERVAL_MS)
        } else {
            container.locationEngine.release(LocationEngine.Client.Ui)
        }
        // Auto-start last, once the app is visible: a camera foreground service may only be
        // promoted from a visible Activity, and onResume is exactly that moment.
        maybeAutoStartRecording()
    }

    override fun onPause() {
        super.onPause()
        // Detaching the preview surface stops preview frames and their GPU compositing without
        // touching the recording: the Preview use case stays bound, it simply has nowhere to draw.
        if (container.settingsSnapshot().screenOffDimming) {
            container.recordingController.setPreviewEnabled(false)
        }
        container.weatherRepository.stop()
        // Releasing only the UI's claim. If a recording is running it holds its own, so going to
        // the home screen mid-drive does not interrupt the GNSS track.
        container.locationEngine.release(LocationEngine.Client.Ui)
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
        hasStartedRecordingThisLaunch = true
        RecordingService.start(this, RecordingService.ACTION_START)
    }

    /**
     * Honours the "Start recording automatically" setting.
     *
     * The setting promises recording begins "when Roadguard opens", but nothing was wired to it:
     * recording only ever started from the record button, the notification, first-run permission
     * grant or power being connected. A user who relied on auto-start therefore opened the app,
     * saw the live preview, drove off and later found nothing had been recorded. This starts the
     * recording service once per launch when the setting is on, setup is done and the camera
     * permission is held; the controller applies the configured start-up delay and ignores the
     * request if a recording is already running or being torn down.
     */
    private fun maybeAutoStartRecording() {
        // A tap on the "resume recording" notification is an explicit request to record, so it
        // is honoured whatever the auto-start setting says, and every time it happens.
        val resumeRequested = intent?.getBooleanExtra(EXTRA_RESUME_RECORDING, false) == true
        if (resumeRequested) intent?.removeExtra(EXTRA_RESUME_RECORDING)
        if (!resumeRequested && (autoStartConsidered || hasStartedRecordingThisLaunch)) return
        if (!resumeRequested) autoStartConsidered = true
        // Read the *persisted* settings, not the hot snapshot: on a cold launch that snapshot
        // can still hold the compiled-in defaults (setupComplete = false) until DataStore's
        // first read lands, which would silently skip auto-start for exactly the user who
        // relies on it. first() waits for the real value.
        lifecycleScope.launch {
            val settings = container.settingsRepository.settings.first()
            if (!resumeRequested && hasStartedRecordingThisLaunch) return@launch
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
     * Starts recording when vehicle power is connected while the app is open.
     *
     * This is where "start when power is connected" lives, rather than in a service that would have
     * to linger between drives to hear the broadcast. A camera foreground service may only be
     * promoted from a visible Activity, so the connection is only acted on while this Activity is
     * resumed -- which is also the only time it could legally start the camera. Only a *rising*
     * edge counts: opening the app already plugged in is not a fresh connection and must not start
     * recording on its own. An explicit Stop, an already-running session, and the auto-start
     * setting are all honoured by [AutoStartPolicy].
     */
    private fun observePowerForAutoStart() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var wasOnPower: Boolean? = null
                container.powerMonitor.state
                    .map { it.isOnExternalPower }
                    .distinctUntilChanged()
                    .collect { onPower ->
                        val justConnected = wasOnPower == false && onPower
                        wasOnPower = onPower
                        if (justConnected) maybeStartOnPowerConnected()
                    }
            }
        }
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
