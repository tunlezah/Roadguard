package io.github.tunlezah.roadguard.ui.reminders

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.tunlezah.roadguard.R
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import io.github.tunlezah.roadguard.reminder.ReminderRadius
import io.github.tunlezah.roadguard.reminder.ReminderStatus
import io.github.tunlezah.roadguard.settings.REMINDER_INTERVAL_OPTIONS
import io.github.tunlezah.roadguard.ui.settings.SettingsChoiceDialog
import io.github.tunlezah.roadguard.ui.settings.SettingsChoiceRow
import io.github.tunlezah.roadguard.ui.settings.SettingsNote
import io.github.tunlezah.roadguard.ui.settings.SettingsSection
import io.github.tunlezah.roadguard.ui.settings.SettingsSwitchRow
import io.github.tunlezah.roadguard.ui.settings.SettingsWarning
import io.github.tunlezah.roadguard.ui.theme.PaneCorner

/**
 * Location reminders: the places where a gentle chime plays once the car is parked, so the driver
 * remembers to switch Roadguard off.
 *
 * A map of every place's circle above a list that can toggle, edit and delete each one, and the two
 * settings that govern the sound. The screen is the same shape as Settings -- sections, rows that
 * explain themselves, a reason whenever something cannot work -- because it is one more page of it.
 */
@Composable
fun LocationRemindersScreen(
    onBack: () -> Unit,
    onAddPlace: () -> Unit,
    onEditPlace: (Long) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: LocationRemindersViewModel = viewModel(factory = LocationRemindersViewModel.Factory),
) {
    val state by viewModel.state.collectAsState()
    val controller = remember { ReminderMapController() }
    // Re-frame when a place is added, moved, resized or deleted -- not when one is merely toggled.
    val geometry = state.places.map { listOf(it.id, it.latitude, it.longitude, it.radiusMetres) }
    LaunchedEffect(state.loaded, geometry) {
        if (state.loaded) controller.moveTo(ReminderMapCamera.Fit(state.places, fallback = vehicleOrAustralia(state)))
    }
    LocationRemindersContent(
        state = state,
        onBack = onBack,
        onAddPlace = onAddPlace,
        onEditPlace = onEditPlace,
        onTogglePlace = viewModel::setPlaceEnabled,
        onDeletePlace = viewModel::deletePlace,
        onToggleReminders = viewModel::setRemindersEnabled,
        onIntervalChosen = viewModel::setIntervalSeconds,
        onSilence = viewModel::silence,
        modifier = modifier,
        map = { mapModifier ->
            ReminderMap(
                map = state.overviewMap,
                places = state.places,
                vehicle = state.vehicle,
                initialCamera = ReminderMapCamera.Fit(state.places, fallback = vehicleOrAustralia(state)),
                controller = controller,
                modifier = mapModifier,
            )
        },
    )
}

/**
 * The screen without its map, so it can be composed -- and tested -- where MapLibre cannot run.
 *
 * @param map draws the overview map into the modifier it is given.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocationRemindersContent(
    state: LocationRemindersUiState,
    onBack: () -> Unit,
    onAddPlace: () -> Unit,
    onEditPlace: (Long) -> Unit,
    onTogglePlace: (Long, Boolean) -> Unit,
    onDeletePlace: (Long) -> Unit,
    onToggleReminders: (Boolean) -> Unit,
    onIntervalChosen: (Int) -> Unit,
    onSilence: () -> Unit,
    modifier: Modifier = Modifier,
    map: @Composable (Modifier) -> Unit = {},
) {
    var confirmDelete by rememberSaveable { mutableStateOf<Long?>(null) }
    var choosingInterval by rememberSaveable { mutableStateOf(false) }
    val settings = state.settings

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Location reminders") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back") }
                },
            )
        },
        floatingActionButton = {
            // The content overload, not icon/text: its label is a plain child, so it is merged into
            // the button's semantics and TalkBack announces "Add place" rather than just "Button".
            ExtendedFloatingActionButton(onClick = onAddPlace) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Spacer(Modifier.width(12.dp))
                Text("Add place")
            }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // The map sits outside the scrolling list: a map inside a scroll container fights it for
            // every vertical drag.
            map(
                Modifier
                    .fillMaxWidth()
                    .height(MAP_HEIGHT)
                    .padding(horizontal = 12.dp)
                    .clip(PaneCorner),
            )
            Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                ReminderStatusCard(status = state.status, onSilence = onSilence)

                SettingsSection(
                    title = "Reminder",
                    subtitle = "A gentle chime, like a car's seatbelt reminder, while the car is parked at one of " +
                        "your places -- so you remember to switch Roadguard off.",
                ) {
                    SettingsSwitchRow(
                        title = "Play location reminders",
                        subtitle = "At the phone's media volume, so it is heard even on vibrate.",
                        iconRes = R.drawable.ic_notifications_active,
                        checked = settings.locationRemindersEnabled,
                        onCheckedChange = onToggleReminders,
                    )
                    SettingsChoiceRow(
                        title = "Repeat every",
                        iconRes = R.drawable.ic_schedule,
                        currentLabel = formatInterval(settings.reminderIntervalSeconds),
                        enabled = settings.locationRemindersEnabled,
                        onClick = { choosingInterval = true },
                    )
                    state.blockers.forEach { SettingsWarning(it) }
                    SettingsNote(whenItPlays(state))
                }

                SettingsSection(
                    title = "Places",
                    subtitle = "Stored on this phone only. Nothing is looked up or sent anywhere.",
                ) {
                    when {
                        !state.loaded -> Unit
                        state.places.isEmpty() -> SettingsNote(
                            "No places yet. Tap Add place, move the map until the marker is on the place, " +
                                "name it and choose how far around it the reminder applies.",
                        )

                        else -> state.places.forEachIndexed { index, place ->
                            if (index > 0) HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
                            PlaceRow(
                                place = place,
                                onToggle = { onTogglePlace(place.id, it) },
                                onEdit = { onEditPlace(place.id) },
                                onDelete = { confirmDelete = place.id },
                            )
                        }
                    }
                }
                // Room for the floating button over the last row.
                Spacer(Modifier.height(96.dp))
            }
        }
    }

    confirmDelete?.let { id ->
        val place = state.place(id)
        if (place == null) {
            confirmDelete = null
        } else {
            DeletePlaceDialog(
                place = place,
                onConfirm = {
                    onDeletePlace(id)
                    confirmDelete = null
                },
                onDismiss = { confirmDelete = null },
            )
        }
    }

    if (choosingInterval) {
        val options = (REMINDER_INTERVAL_OPTIONS + settings.reminderIntervalSeconds).distinct().sorted()
        SettingsChoiceDialog(
            title = "Repeat every",
            options = options,
            currentValue = settings.reminderIntervalSeconds,
            labelFor = ::formatInterval,
            onPick = { seconds ->
                onIntervalChosen(seconds)
                choosingInterval = false
            },
            onDismiss = { choosingInterval = false },
        )
    }
}

/** One place: name and radius, its on/off switch, and edit and delete. */
@Composable
private fun PlaceRow(
    place: ReminderLocation,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_pin_drop),
            contentDescription = null,
            tint = if (place.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(place.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = placeSummary(place),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = place.enabled,
            onCheckedChange = onToggle,
            modifier = Modifier.semantics {
                contentDescription = "Reminder at ${place.name}"
                stateDescription = if (place.enabled) "On" else "Off"
            },
        )
        IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, contentDescription = "Edit ${place.name}") }
        IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = "Delete ${place.name}") }
    }
}

/** What the reminder is doing right now, when it concerns a place. Nothing at all otherwise. */
@Composable
private fun ReminderStatusCard(status: ReminderStatus, onSilence: () -> Unit) {
    val place = status.place ?: return
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_notifications_active),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Parked at ${place.name}",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    if (status is ReminderStatus.Silenced) {
                        "Reminder silenced until the car next parks."
                    } else {
                        "Reminding you to switch Roadguard off if you have finished driving."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            if (status is ReminderStatus.Reminding) {
                FilledTonalButton(onClick = onSilence) { Text("Silence") }
            }
        }
    }
}

@Composable
private fun DeletePlaceDialog(place: ReminderLocation, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete ${place.name}?") },
        text = {
            Text(
                "Roadguard will no longer remind you when the car is parked here. To keep the place " +
                    "but stop its reminder for now, switch it off instead.",
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Delete") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** "Radius 100 m", and "Off" when the place is switched off. */
internal fun placeSummary(place: ReminderLocation): String =
    "Radius ${ReminderRadius.label(place.radiusMetres)}" + if (place.enabled) "" else " - off"

/** An interval in words: "30 seconds", "1 minute", "90 seconds", "5 minutes". */
internal fun formatInterval(seconds: Int): String = when {
    seconds % 60 == 0 && seconds >= 60 -> (seconds / 60).let { if (it == 1) "1 minute" else "$it minutes" }
    else -> "$seconds seconds"
}

/** When, exactly, the chime plays: tied to the parking settings in force, in their own words. */
internal fun whenItPlays(state: LocationRemindersUiState): String {
    val settings = state.settings
    return "It plays when Roadguard pauses recording because the car is parked -- after " +
        "${settings.parkAfterMinutes} minutes without moving -- and GPS places the car inside an enabled " +
        "place. It repeats until the car moves, you silence it, or Roadguard switches itself off " +
        "${settings.parkedWatchMinutes} minutes later. A shorter \"Pause after\" time in Settings makes " +
        "it sound sooner."
}

private fun vehicleOrAustralia(state: LocationRemindersUiState): ReminderMapCamera.Centre {
    val latitude = state.vehicle.latitude
    val longitude = state.vehicle.longitude
    return if (latitude != null && longitude != null) {
        ReminderMapCamera.Centre(latitude, longitude, ReminderMapFraming.PICKING_ZOOM - 2)
    } else {
        ReminderMapCamera.Centre(
            ReminderMapFraming.FALLBACK_LATITUDE,
            ReminderMapFraming.FALLBACK_LONGITUDE,
            ReminderMapFraming.FALLBACK_ZOOM,
        )
    }
}

private val MAP_HEIGHT = 220.dp
