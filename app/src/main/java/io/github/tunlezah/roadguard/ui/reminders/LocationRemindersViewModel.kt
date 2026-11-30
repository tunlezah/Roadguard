package io.github.tunlezah.roadguard.ui.reminders

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.tunlezah.roadguard.core.RoadguardContainer
import io.github.tunlezah.roadguard.location.LocationState
import io.github.tunlezah.roadguard.map.InstalledMap
import io.github.tunlezah.roadguard.map.MapChooser
import io.github.tunlezah.roadguard.reminder.ReminderIdleReason
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import io.github.tunlezah.roadguard.reminder.ReminderStatus
import io.github.tunlezah.roadguard.settings.Settings
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * State and commands for the location reminder screens.
 *
 * Owns nothing: the places live in [io.github.tunlezah.roadguard.reminder.ReminderLocationRepository],
 * the switches in the settings, the live status in the reminder monitor. Every write goes through
 * the repository or the settings repository, so validation happens once, where things are stored.
 */
class LocationRemindersViewModel(application: Application) : AndroidViewModel(application) {

    private val container = RoadguardContainer.from(application)
    private val repository = container.reminderLocations

    val state: StateFlow<LocationRemindersUiState> = combine(
        repository.locations,
        container.settings,
        container.locationReminders.status,
        container.locationEngine.state,
        combine(container.mapRepository.installed, container.mapRepository.activeMap) { installed, active -> installed to active },
    ) { places, settings, status, vehicle, maps ->
        LocationRemindersUiState(
            loaded = true,
            places = places,
            settings = settings,
            status = status,
            vehicle = vehicle,
            installedMaps = maps.first,
            activeMap = maps.second,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = LocationRemindersUiState(),
    )

    fun setPlaceEnabled(id: Long, enabled: Boolean) {
        viewModelScope.launch { runCatching { repository.setEnabled(id, enabled) }.onFailure(::logFailure) }
    }

    fun deletePlace(id: Long) {
        viewModelScope.launch { runCatching { repository.delete(id) }.onFailure(::logFailure) }
    }

    fun setRemindersEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.update { it.copy(locationRemindersEnabled = enabled) } }
    }

    fun setIntervalSeconds(seconds: Int) {
        viewModelScope.launch { container.settingsRepository.update { it.copy(reminderIntervalSeconds = seconds) } }
    }

    fun silence() {
        container.locationReminders.silence()
    }

    /**
     * Saves a new or edited place.
     *
     * @param onDone called on the main thread with true once it is stored, false if it could not be
     *   -- most likely because it was deleted on another screen meanwhile.
     */
    fun save(place: ReminderLocation, onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            val saved = runCatching { repository.save(place) }.onFailure(::logFailure).isSuccess
            onDone(saved)
        }
    }

    private fun logFailure(error: Throwable) = Log.w(TAG, "could not change a reminder place", error)

    companion object {
        private const val TAG = "RoadguardReminders"
        private const val STOP_TIMEOUT_MS = 5_000L

        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: androidx.lifecycle.viewmodel.CreationExtras): T {
                val application = extras[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]!!
                return LocationRemindersViewModel(application) as T
            }
        }
    }
}

/** One consistent snapshot for the reminder screens. */
data class LocationRemindersUiState(
    /** False until the stored places have been read once, so "no places yet" is never a guess. */
    val loaded: Boolean = false,
    val places: List<ReminderLocation> = emptyList(),
    val settings: Settings = Settings(),
    val status: ReminderStatus = ReminderStatus.Idle(ReminderIdleReason.NotParked),
    val vehicle: LocationState = LocationState(),
    val installedMaps: List<InstalledMap> = emptyList(),
    val activeMap: InstalledMap? = null,
) {
    fun place(id: Long): ReminderLocation? = places.firstOrNull { it.id == id }

    /** The map to show: the driving map, or any installed one if the driving map is not chosen yet. */
    val overviewMap: InstalledMap? get() = activeMap ?: installedMaps.maxByOrNull { it.maxZoom }

    /** The most detailed installed map covering a place, so editing it shows its own streets. */
    fun mapFor(latitude: Double?, longitude: Double?): InstalledMap? {
        if (latitude == null || longitude == null) return overviewMap
        return MapChooser.bestFor(installedMaps, latitude, longitude) ?: overviewMap
    }

    /** The reasons reminders cannot play at all right now, in words, or empty when they can. */
    val blockers: List<String>
        get() = buildList {
            if (!settings.pauseWhenParked) {
                add(
                    "Reminders play once Roadguard has paused recording because the car is parked. " +
                        "Turn on \"Pause recording when parked\" in Settings, under Power.",
                )
            }
            if (!settings.locationEnabled) {
                add("Reminders need GPS to know where the car is parked. Turn on location in Settings.")
            }
        }
}
