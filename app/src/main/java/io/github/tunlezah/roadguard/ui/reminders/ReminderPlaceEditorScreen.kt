package io.github.tunlezah.roadguard.ui.reminders

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.tunlezah.roadguard.R
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import io.github.tunlezah.roadguard.reminder.ReminderLocationProblem
import io.github.tunlezah.roadguard.reminder.ReminderLocations
import io.github.tunlezah.roadguard.reminder.ReminderRadius
import io.github.tunlezah.roadguard.ui.PaneArrangement
import io.github.tunlezah.roadguard.ui.rememberRoadguardWindowInfo
import io.github.tunlezah.roadguard.ui.theme.LocalRoadguardStatusColors
import io.github.tunlezah.roadguard.ui.theme.PaneCorner

/**
 * What the editor holds while the driver fills it in. The position is not here: it is wherever
 * the map is, read from the map when Save is pressed.
 *
 * @param presetMetres the chosen preset radius, or null when a custom one is being typed.
 * @param customText the custom radius as typed, digits only.
 */
data class PlaceDraft(
    val name: String,
    val presetMetres: Int?,
    val customText: String,
    val enabled: Boolean,
) {
    /** The radius chosen, or null when the custom text is not a number. */
    val radiusMetres: Int? get() = presetMetres ?: customText.toIntOrNull()

    fun toLocation(id: Long, latitude: Double, longitude: Double): ReminderLocation = ReminderLocation(
        id = id,
        name = name,
        latitude = latitude,
        longitude = longitude,
        // An unparseable custom radius becomes an out-of-range one, which validation reports.
        radiusMetres = radiusMetres ?: -1,
        enabled = enabled,
    )

    companion object {
        fun from(existing: ReminderLocation?): PlaceDraft {
            val radius = existing?.radiusMetres ?: ReminderRadius.DEFAULT_METRES
            val preset = radius.takeIf { it in ReminderRadius.PRESETS_METRES }
            return PlaceDraft(
                name = existing?.name.orEmpty(),
                presetMetres = preset,
                customText = if (preset == null) radius.toString() else "",
                enabled = existing?.enabled ?: true,
            )
        }

        val Saver = listSaver<PlaceDraft, Any>(
            save = { listOf(it.name, it.presetMetres ?: -1, it.customText, it.enabled) },
            restore = {
                PlaceDraft(
                    name = it[0] as String,
                    presetMetres = (it[1] as Int).takeIf { preset -> preset > 0 },
                    customText = it[2] as String,
                    enabled = it[3] as Boolean,
                )
            },
        )
    }
}

/**
 * Adds a place, or edits one: move the map until the marker is on the place, name it, choose the
 * radius, save.
 *
 * No address, postcode or coordinates are typed and nothing is looked up: the place is whatever
 * point of the offline map sits under the fixed marker when Save is pressed. A circle of the
 * chosen radius follows the marker, and the driver's other places are drawn faintly, so overlaps
 * are visible before they are saved.
 *
 * @param placeId the place to edit, or null to add one.
 */
@Composable
fun ReminderPlaceEditorScreen(
    placeId: Long?,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: LocationRemindersViewModel = viewModel(factory = LocationRemindersViewModel.Factory),
) {
    val state by viewModel.state.collectAsState()
    if (!state.loaded) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val existing = placeId?.let(state::place)
    if (placeId != null && existing == null) {
        // Deleted while this screen was on its way: there is nothing left to edit.
        LaunchedEffect(placeId) { onDone() }
        return
    }
    PlaceEditor(state = state, existing = existing, onDone = onDone, save = viewModel::save, modifier = modifier)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaceEditor(
    state: LocationRemindersUiState,
    existing: ReminderLocation?,
    onDone: () -> Unit,
    save: (ReminderLocation, (Boolean) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    var draft by rememberSaveable(existing?.id, stateSaver = PlaceDraft.Saver) { mutableStateOf(PlaceDraft.from(existing)) }
    var problems by remember { mutableStateOf(emptyList<ReminderLocationProblem>()) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val controller = remember { ReminderMapController() }
    val window = rememberRoadguardWindowInfo()
    // A save that completes after the driver has already gone back must not pop another screen.
    val onScreen = remember { booleanArrayOf(true) }
    DisposableEffect(Unit) { onDispose { onScreen[0] = false } }

    val vehicleLatitude = state.vehicle.latitude
    val vehicleLongitude = state.vehicle.longitude
    // Chosen once the installed maps are known, then kept: a different archive would rebuild the
    // view and throw away where the driver had panned to.
    val map = remember(existing?.id, state.installedMaps.map { it.id }) {
        state.mapFor(existing?.latitude ?: vehicleLatitude, existing?.longitude ?: vehicleLongitude)
    }
    val initialCamera = remember(existing?.id) {
        when {
            existing != null -> ReminderMapCamera.Centre(
                existing.latitude,
                existing.longitude,
                ReminderMapFraming.zoomToShow(existing.radiusMetres.toDouble(), existing.latitude),
            )

            vehicleLatitude != null && vehicleLongitude != null ->
                ReminderMapCamera.Centre(vehicleLatitude, vehicleLongitude, ReminderMapFraming.PICKING_ZOOM)

            else -> ReminderMapCamera.Fit(
                state.places,
                fallback = ReminderMapCamera.Centre(
                    ReminderMapFraming.FALLBACK_LATITUDE,
                    ReminderMapFraming.FALLBACK_LONGITUDE,
                    ReminderMapFraming.FALLBACK_ZOOM,
                ),
            )
        }
    }

    fun attemptSave() {
        val centre = controller.centre()
        if (centre == null) {
            problems = listOf(ReminderLocationProblem.InvalidPosition)
            return
        }
        val place = draft.toLocation(existing?.id ?: 0L, centre.first, centre.second)
        val found = ReminderLocations.problems(place)
        problems = found
        if (found.isNotEmpty()) return
        saving = true
        saveFailed = false
        save(place) { saved ->
            if (!onScreen[0]) return@save
            saving = false
            if (saved) onDone() else saveFailed = true
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(if (existing == null) "Add a place" else "Edit ${existing.name}") },
                navigationIcon = {
                    IconButton(onClick = onDone) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back") }
                },
            )
        },
    ) { padding ->
        val mapPane: @Composable (Modifier) -> Unit = { paneModifier ->
            Box(paneModifier.clip(PaneCorner)) {
                ReminderMap(
                    map = map,
                    places = state.places.filter { it.id != existing?.id },
                    vehicle = state.vehicle,
                    initialCamera = initialCamera,
                    controller = controller,
                    pickerRadiusMetres = (draft.radiusMetres ?: ReminderRadius.DEFAULT_METRES)
                        .coerceIn(ReminderRadius.MIN_METRES, ReminderRadius.MAX_METRES),
                    onPickerMoved = { problems = problems - ReminderLocationProblem.InvalidPosition },
                    modifier = Modifier.fillMaxSize(),
                )
                if (map != null) PickerOverlay(
                    canCentreOnVehicle = vehicleLatitude != null && vehicleLongitude != null,
                    onCentreOnVehicle = {
                        if (vehicleLatitude != null && vehicleLongitude != null) {
                            controller.moveTo(
                                ReminderMapCamera.Centre(vehicleLatitude, vehicleLongitude, ReminderMapFraming.PICKING_ZOOM),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        val formPane: @Composable (Modifier) -> Unit = { paneModifier ->
            ReminderPlaceForm(
                draft = draft,
                isNew = existing == null,
                problems = problems,
                saving = saving,
                saveFailed = saveFailed,
                canSave = map != null,
                onDraftChange = { changed ->
                    draft = changed
                    problems = emptyList()
                    saveFailed = false
                },
                onSave = ::attemptSave,
                modifier = paneModifier.verticalScroll(rememberScrollState()),
            )
        }
        if (window.arrangement == PaneArrangement.VideoBesideMap) {
            Row(modifier = Modifier.fillMaxSize().padding(padding).imePadding()) {
                mapPane(Modifier.weight(1f).fillMaxHeight().padding(12.dp))
                formPane(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(modifier = Modifier.fillMaxSize().padding(padding).imePadding()) {
                mapPane(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp))
                formPane(Modifier.fillMaxWidth())
            }
        }
    }
}

/** The instruction over the map, and a button that brings the marker back to the car. */
@Composable
private fun PickerOverlay(
    canCentreOnVehicle: Boolean,
    onCentreOnVehicle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val status = LocalRoadguardStatusColors.current
    Box(modifier = modifier.padding(10.dp)) {
        Text(
            text = "Move the map to put the marker on the place",
            style = MaterialTheme.typography.labelMedium,
            color = status.overlayText,
            modifier = Modifier
                .align(Alignment.TopStart)
                .background(status.overlayScrim, MaterialTheme.shapes.small)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
        if (canCentreOnVehicle) {
            FilledIconButton(
                onClick = onCentreOnVehicle,
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                ),
                modifier = Modifier.align(Alignment.BottomEnd).size(44.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_my_location),
                    contentDescription = "Put the marker where the car is",
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/**
 * The editor's form: name, radius, and -- when editing -- whether the place's reminder is on.
 *
 * Separate from the map so it can be composed and tested on the JVM.
 *
 * @param problems what was wrong at the last Save, shown beside the field each concerns.
 * @param canSave false when there is no map to choose a position on.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReminderPlaceForm(
    draft: PlaceDraft,
    isNew: Boolean,
    problems: List<ReminderLocationProblem>,
    saving: Boolean,
    saveFailed: Boolean,
    canSave: Boolean,
    onDraftChange: (PlaceDraft) -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val errorColour = MaterialTheme.colorScheme.error
    val nameProblem = problems.firstOrNull {
        it == ReminderLocationProblem.BlankName || it == ReminderLocationProblem.NameTooLong
    }
    Column(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = draft.name,
            onValueChange = { onDraftChange(draft.copy(name = it.take(ReminderLocations.MAX_NAME_LENGTH + NAME_SLACK))) },
            label = { Text("Name") },
            placeholder = { Text("Home, Work, Shopping centre") },
            singleLine = true,
            isError = nameProblem != null,
            supportingText = nameProblem?.let { problem -> { Text(problem.message) } },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )

        Text("Remind me within", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ReminderRadius.PRESETS_METRES.forEach { metres ->
                FilterChip(
                    selected = draft.presetMetres == metres,
                    onClick = { onDraftChange(draft.copy(presetMetres = metres)) },
                    label = { Text(ReminderRadius.label(metres)) },
                )
            }
            FilterChip(
                selected = draft.presetMetres == null,
                onClick = {
                    onDraftChange(
                        draft.copy(
                            presetMetres = null,
                            customText = draft.customText.ifEmpty { draft.radiusMetres?.toString().orEmpty() },
                        ),
                    )
                },
                label = { Text("Custom") },
            )
        }
        if (draft.presetMetres == null) {
            val radiusProblem = problems.contains(ReminderLocationProblem.RadiusOutOfRange) ||
                draft.radiusMetres?.let { !ReminderRadius.isValid(it) } == true
            OutlinedTextField(
                value = draft.customText,
                onValueChange = { typed -> onDraftChange(draft.copy(customText = typed.filter(Char::isDigit).take(RADIUS_DIGITS))) },
                label = { Text("Radius in metres") },
                suffix = { Text("m") },
                singleLine = true,
                isError = radiusProblem,
                supportingText = {
                    Text("Between ${ReminderRadius.MIN_METRES} and ${ReminderRadius.MAX_METRES} metres")
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (!isNew) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = draft.enabled,
                        role = Role.Switch,
                        onValueChange = { onDraftChange(draft.copy(enabled = it)) },
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Reminder on for this place", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = draft.enabled, onCheckedChange = null)
            }
        }

        if (ReminderLocationProblem.InvalidPosition in problems) {
            Text(ReminderLocationProblem.InvalidPosition.message, color = errorColour, style = MaterialTheme.typography.bodySmall)
        }
        if (saveFailed) {
            Text(
                "The place could not be saved. It may have been deleted on another screen.",
                color = errorColour,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Button(onClick = onSave, enabled = canSave && !saving, modifier = Modifier.fillMaxWidth()) {
            Text(if (isNew) "Save place" else "Save changes")
        }
        Text(
            "The place is the point under the marker. GPS is accurate to a few metres at best, so a radius " +
                "of at least 50 m is the most dependable.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A little room past the limit, so a long paste is visibly too long rather than silently cut. */
private const val NAME_SLACK = 10
private const val RADIUS_DIGITS = 5
