package io.github.tunlezah.roadguard.ui.main

import android.app.Application
import androidx.camera.core.SurfaceRequest
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.tunlezah.roadguard.core.RoadguardContainer
import io.github.tunlezah.roadguard.location.LocationState
import io.github.tunlezah.roadguard.map.InstalledMap
import io.github.tunlezah.roadguard.map.MapInstallState
import io.github.tunlezah.roadguard.recording.RecordingUiState
import io.github.tunlezah.roadguard.reminder.ReminderIdleReason
import io.github.tunlezah.roadguard.reminder.ReminderStatus
import io.github.tunlezah.roadguard.settings.PreviewZoom
import io.github.tunlezah.roadguard.settings.Settings
import io.github.tunlezah.roadguard.storage.StorageAssessment
import io.github.tunlezah.roadguard.thermal.ThermalLevel
import io.github.tunlezah.roadguard.weather.WeatherState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * State and commands for the main driving screen.
 *
 * Everything here is a *view* of state owned elsewhere: the recorder owns recording, the service
 * owns the camera, the storage manager owns the budget. The view model exists to combine them into
 * one snapshot the screen can render without tearing -- so the UI can never show "recording" beside
 * a storage figure from thirty seconds ago -- and to forward user intents.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val container = RoadguardContainer.from(application)

    val settings: StateFlow<Settings> = container.settings

    val surfaceRequest: StateFlow<SurfaceRequest?> = container.recordingController.surfaceRequest

    val state: StateFlow<MainUiState> = combine(
        container.settings,
        combine(
            container.recordingController.state,
            container.locationReminders.status,
            container.recordingController.thermalPlan,
        ) { recording, reminder, thermalPlan ->
            Triple(recording, reminder, thermalPlan)
        },
        container.locationEngine.state,
        combine(container.mapRepository.installState, container.mapRepository.activeMap) { install, active -> install to active },
        container.weatherRepository.state,
    ) { settings, recorder, location, map, weather ->
        val (recording, reminder, thermalPlan) = recorder
        MainUiState(
            settings = settings,
            recording = recording,
            reminder = reminder,
            location = location,
            mapInstall = map.first,
            activeMap = map.second,
            weather = weather,
            storage = container.storageManager.assessment.value,
            thermalLevel = recording.thermalLevel,
            thermalWarning = thermalPlan.userMessage?.takeIf { thermalPlan.warnUser },
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = MainUiState(),
    )

    fun setPreviewZoom(zoom: PreviewZoom) = viewModelScope.launch {
        container.settingsRepository.update { it.copy(previewZoom = zoom) }
    }

    fun setMapVisible(visible: Boolean) = viewModelScope.launch {
        container.settingsRepository.update { it.copy(mapVisible = visible) }
    }

    fun setMicrophoneEnabled(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.update { it.copy(microphoneEnabled = enabled) }
    }

    fun protectNow() = container.recordingController.protectNow()

    /** Silences the location reminder until the car next parks. */
    fun silenceReminder() {
        container.locationReminders.silence()
    }

    fun setPreviewSurfaceEnabled(enabled: Boolean) =
        container.recordingController.setPreviewEnabled(enabled)

    /** Re-centres the map on the vehicle and re-enables follow mode. */
    fun recentreMap() = viewModelScope.launch {
        container.settingsRepository.update { it.copy(mapFollowsVehicle = true) }
    }

    fun retryMapInstall() = container.mapRepository.install()

    fun pauseMapInstall() = container.mapRepository.pause()

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L

        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: androidx.lifecycle.viewmodel.CreationExtras): T {
                val application = extras[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]!!
                return MainViewModel(application) as T
            }
        }
    }
}

/** One consistent snapshot for the main screen. */
data class MainUiState(
    val settings: Settings = Settings(),
    val recording: RecordingUiState = RecordingUiState(),
    /** The location reminder, so the screen can offer to silence it while it repeats. */
    val reminder: ReminderStatus = ReminderStatus.Idle(ReminderIdleReason.NotParked),
    val location: LocationState = LocationState(),
    val mapInstall: MapInstallState = MapInstallState.NotInstalled,
    /** The map the pane shows: the most detailed installed one covering the vehicle. */
    val activeMap: InstalledMap? = null,
    val weather: WeatherState = WeatherState.Unavailable(
        io.github.tunlezah.roadguard.weather.WeatherUnavailableReason.Disabled,
    ),
    val storage: StorageAssessment? = null,
    val thermalLevel: ThermalLevel = ThermalLevel.Normal,
    /**
     * What the thermal plan wants the driver told, or null when it asks for silence. The status
     * chip says *that* the phone is hot; this says what Roadguard has given up because of it, so
     * a frozen map or a softer picture is not taken for a fault.
     */
    val thermalWarning: String? = null,
) {
    /** True when the map pane should be shown at all. */
    val showMap: Boolean get() = settings.mapVisible

    val hasStorageWarning: Boolean
        get() = storage?.state != null && storage.state != io.github.tunlezah.roadguard.storage.StorageState.Ok

    val hasThermalWarning: Boolean get() = thermalLevel != ThermalLevel.Normal
}
