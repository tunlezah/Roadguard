package io.github.tunlezah.roadguard.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.tunlezah.roadguard.core.RoadguardContainer
import io.github.tunlezah.roadguard.settings.PreviewZoom
import io.github.tunlezah.roadguard.ui.about.AboutScreen
import io.github.tunlezah.roadguard.ui.diagnostics.DiagnosticsScreen
import io.github.tunlezah.roadguard.ui.firstrun.FirstRunScreen
import io.github.tunlezah.roadguard.ui.gallery.GalleryScreen
import io.github.tunlezah.roadguard.ui.gallery.PlayerScreen
import io.github.tunlezah.roadguard.ui.gallery.TrackIntents
import io.github.tunlezah.roadguard.ui.main.MainScreen
import io.github.tunlezah.roadguard.ui.main.MainViewModel
import io.github.tunlezah.roadguard.ui.reminders.LocationRemindersScreen
import io.github.tunlezah.roadguard.ui.reminders.ReminderPlaceEditorScreen
import io.github.tunlezah.roadguard.ui.security.LocalUnlockGate
import io.github.tunlezah.roadguard.ui.security.UnlockGate
import io.github.tunlezah.roadguard.ui.settings.SettingsScreen
import io.github.tunlezah.roadguard.ui.storage.StorageScreen

/**
 * The whole app's navigation.
 *
 * A tiny explicit back stack rather than a navigation library. Roadguard has one primary screen and
 * a handful of leaves, no deep links, and its important state lives in a foreground service rather
 * than in a nav graph -- so a library here would add a dependency, a graph definition and a
 * serialisation story without answering a question the app actually has.
 *
 * First run is a *gate* rather than a destination: until setup is complete there is nowhere else to
 * go, which is what makes the permission and map-install flow reliable.
 *
 * ### Over the lock screen
 *
 * Every screen is entered through [RoadguardBackStack.open], which sends the ones that
 * [RoadguardDestination.requiresUnlock] through the [LocalUnlockGate]; that includes the main
 * screen's own buttons for Settings, Storage, Diagnostics and Location reminders, which are gated
 * here rather than in the main screen so there is one place the rule lives. Each time the activity
 * resumes over the lock screen, a stack holding any gated screen goes back to the live screen: the
 * phone may have locked itself with Settings open, and showing it again to whoever wakes the phone
 * would undo the gate.
 */
@Composable
fun RoadguardApp(
    container: RoadguardContainer,
    onRequestCorePermissions: () -> Unit,
    onRequestMicrophonePermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val settings by container.settings.collectAsState()
    val thermalPlan by container.recordingController.thermalPlan.collectAsState()
    val gate = LocalUnlockGate.current
    val backStack = remember { RoadguardBackStack() }
    val current = backStack.current

    fun open(destination: RoadguardDestination) = backStack.open(destination, gate)

    fun pop() = backStack.pop()

    fun replace(destination: RoadguardDestination) = backStack.replace(destination, gate)

    BackHandler(enabled = backStack.canPop) { pop() }

    // Resume is when a screen that was left open comes back into view, including over a lock
    // screen that went up while the phone was asleep in its cradle.
    LifecycleResumeEffect(gate, backStack) {
        backStack.resetIfLocked(gate.isLocked())
        onPauseOrDispose { }
    }

    if (!settings.setupComplete) {
        FirstRunScreen(
            onFinished = {
                onRequestCorePermissions()
            },
            modifier = modifier.fillMaxSize(),
        )
        return
    }

    AnimatedContent(
        targetState = current,
        transitionSpec = {
            // Deliberately a cross-fade rather than a slide: the driving screen should never appear
            // to move, and a fade is the cheapest transition on the baseline device's GPU. When the
            // phone is hot enough that the thermal plan asks for less UI animation, not even that:
            // two screens composed and blended at once is GPU time the encoder could have.
            // A gated screen being cleared off a re-locked phone goes at once, so it is not still
            // fading out, readable, over the lock screen.
            val fadeMillis = navigationFadeMillis(thermalPlan.reduceUiAnimation)
            if (fadeMillis == 0 || (initialState.requiresUnlock && gate.isLocked())) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                fadeIn(tween(fadeMillis)) togetherWith fadeOut(tween(fadeMillis))
            }
        },
        label = "roadguard-navigation",
        modifier = modifier.fillMaxSize(),
    ) { destination ->
        when (destination) {
            RoadguardDestination.Main -> {
                val viewModel: MainViewModel = viewModel(factory = MainViewModel.Factory)
                val state by viewModel.state.collectAsState()
                val surfaceRequest by viewModel.surfaceRequest.collectAsState()
                val gatedActions = remember(gate, viewModel, onRequestMicrophonePermission) {
                    MainScreenGatedActions(
                        gate = gate,
                        requestMicrophonePermission = onRequestMicrophonePermission,
                        setMicrophoneEnabled = viewModel::setMicrophoneEnabled,
                        retryMapInstall = viewModel::retryMapInstall,
                    )
                }
                // Over the lock screen the main screen is open by design, but only for what the
                // owner allowed: starting, stopping and protecting a recording. The microphone and
                // the map download change a setting or spend data, so they go through the gate
                // (MainScreenGatedActions). The rest is left open deliberately, because it only
                // changes what is on the screen: showing or hiding the map, cycling the preview
                // zoom, re-centring the map, and silencing a location reminder that is chiming.
                MainScreen(
                    state = state,
                    surfaceRequest = surfaceRequest,
                    onProtect = viewModel::protectNow,
                    onToggleMap = { viewModel.setMapVisible(it) },
                    onToggleMicrophone = gatedActions::toggleMicrophone,
                    onOpenSettings = { open(RoadguardDestination.Settings) },
                    onOpenStorage = { open(RoadguardDestination.Storage) },
                    onOpenGallery = { open(RoadguardDestination.Gallery) },
                    onOpenDiagnostics = { open(RoadguardDestination.Diagnostics) },
                    onCyclePreviewZoom = { viewModel.setPreviewZoom(nextPreviewZoom(state.settings.previewZoom)) },
                    onRecentreMap = viewModel::recentreMap,
                    onRetryMapInstall = gatedActions::retryMapInstall,
                    onStartRecording = onStartRecording,
                    onStopRecording = onStopRecording,
                    onRequestPermissions = onRequestCorePermissions,
                    onSilenceReminder = viewModel::silenceReminder,
                    onOpenLocationReminders = { open(RoadguardDestination.LocationReminders) },
                )
            }

            RoadguardDestination.Settings -> SettingsScreen(
                onBack = ::pop,
                onOpenStorage = { open(RoadguardDestination.Storage) },
                onOpenGallery = { open(RoadguardDestination.Gallery) },
                onOpenDiagnostics = { open(RoadguardDestination.Diagnostics) },
                onOpenLocationReminders = { open(RoadguardDestination.LocationReminders) },
                onOpenPrivacy = { open(RoadguardDestination.About) },
                onOpenAbout = { open(RoadguardDestination.About) },
            )

            RoadguardDestination.Storage -> StorageScreen(onBack = ::pop)

            RoadguardDestination.Diagnostics -> DiagnosticsScreen(onBack = ::pop)

            RoadguardDestination.Gallery -> GalleryScreen(
                onBack = ::pop,
                onOpenSegment = { open(RoadguardDestination.Player(it)) },
            )

            is RoadguardDestination.Player -> {
                val context = LocalContext.current
                PlayerScreen(
                    segmentId = destination.segmentId,
                    onBack = ::pop,
                    onOpenSegment = { replace(RoadguardDestination.Player(it)) },
                    // A track leaving the app is gated, like every share; the player's button does
                    // that before this runs (see PlayerScreen), so this is only the hand-off.
                    onOpenTrack = { file -> TrackIntents.open(context, file) },
                )
            }

            RoadguardDestination.About -> AboutScreen(onBack = ::pop)

            RoadguardDestination.LocationReminders -> LocationRemindersScreen(
                onBack = ::pop,
                onAddPlace = { open(RoadguardDestination.ReminderPlaceEditor(placeId = null)) },
                onEditPlace = { open(RoadguardDestination.ReminderPlaceEditor(placeId = it)) },
            )

            is RoadguardDestination.ReminderPlaceEditor -> ReminderPlaceEditorScreen(
                placeId = destination.placeId,
                onDone = ::pop,
            )

            // The remaining declared destinations are covered by the single scrolling settings
            // screen; they exist in the sealed set so a future split does not have to touch callers.
            else -> SettingsScreen(
                onBack = ::pop,
                onOpenStorage = { open(RoadguardDestination.Storage) },
                onOpenGallery = { open(RoadguardDestination.Gallery) },
                onOpenDiagnostics = { open(RoadguardDestination.Diagnostics) },
                onOpenLocationReminders = { open(RoadguardDestination.LocationReminders) },
                onOpenPrivacy = { open(RoadguardDestination.About) },
                onOpenAbout = { open(RoadguardDestination.About) },
            )
        }
    }
}

/**
 * The main screen's actions that need an unlock over the lock screen.
 *
 * Turning the microphone on or off changes a setting: switched on, cabin audio is recorded and
 * then plays from the gallery, which is open over the lock screen; switched off, someone holding
 * the phone could quietly stop it being recorded. Retrying the map install starts a download of
 * several hundred megabytes, possibly on mobile data. Neither is in what the owner allowed a
 * locked phone to do, so both run only once [gate] lets them through. Kept out of the composable
 * so the rule has a JVM test.
 */
internal class MainScreenGatedActions(
    private val gate: UnlockGate,
    private val requestMicrophonePermission: () -> Unit,
    private val setMicrophoneEnabled: (Boolean) -> Unit,
    private val retryMapInstall: () -> Unit,
) {
    /** Switching on goes through the permission request, which enables it once granted. */
    fun toggleMicrophone(enabled: Boolean) = gate.runWhenUnlocked {
        if (enabled) requestMicrophonePermission() else setMicrophoneEnabled(false)
    }

    fun retryMapInstall() = gate.runWhenUnlocked(retryMapInstall)
}

/**
 * How long the navigation cross-fade lasts: 120 ms normally, none at all when the thermal plan
 * asks for less UI animation.
 */
internal fun navigationFadeMillis(reduceUiAnimation: Boolean): Int = if (reduceUiAnimation) 0 else 120

/** Steps through the preview-zoom options, Auto first. */
internal fun nextPreviewZoom(current: PreviewZoom): PreviewZoom {
    val values = PreviewZoom.entries
    return values[(values.indexOf(current) + 1) % values.size]
}
