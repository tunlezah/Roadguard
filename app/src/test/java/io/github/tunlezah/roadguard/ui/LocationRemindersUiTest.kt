package io.github.tunlezah.roadguard.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.recording.RecordingNotifications
import io.github.tunlezah.roadguard.reminder.ReminderFix
import io.github.tunlezah.roadguard.reminder.ReminderIdleReason
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import io.github.tunlezah.roadguard.reminder.ReminderLocationProblem
import io.github.tunlezah.roadguard.reminder.ReminderMatch
import io.github.tunlezah.roadguard.reminder.ReminderStatus
import io.github.tunlezah.roadguard.settings.Settings
import io.github.tunlezah.roadguard.ui.main.ParkedReminderBanner
import io.github.tunlezah.roadguard.ui.reminders.LocationRemindersContent
import io.github.tunlezah.roadguard.ui.reminders.LocationRemindersUiState
import io.github.tunlezah.roadguard.ui.reminders.PlaceDraft
import io.github.tunlezah.roadguard.ui.reminders.ReminderPlaceForm
import io.github.tunlezah.roadguard.ui.security.FakeUnlockGate
import io.github.tunlezah.roadguard.ui.security.LocalUnlockGate
import io.github.tunlezah.roadguard.ui.theme.RoadguardTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The location reminder screens, composed on the JVM under Robolectric.
 *
 * The map itself is MapLibre's native view and cannot run here, so the screens take it as a slot
 * and these tests compose everything around it: the list, its controls, the delete confirmation,
 * the settings, the editor's form, and the banner on the driving screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h892dp-xhdpi")
class LocationRemindersUiTest {

    @get:Rule val compose = createComposeRule()

    private val home = ReminderLocation(id = 1, name = "Home", latitude = -35.28, longitude = 149.13, radiusMetres = 100)
    private val work = ReminderLocation(id = 2, name = "Work", latitude = -35.24, longitude = 149.06, radiusMetres = 300, enabled = false)
    private val match = ReminderMatch(home, distanceMetres = 18.0, fix = ReminderFix(-35.28, 149.13, 6f, 0L))

    private class Calls {
        val toggled = mutableListOf<Pair<Long, Boolean>>()
        val edited = mutableListOf<Long>()
        val deleted = mutableListOf<Long>()
        val intervals = mutableListOf<Int>()
        val reminders = mutableListOf<Boolean>()
        var added = 0
        var silenced = 0
    }

    private fun setList(state: LocationRemindersUiState, calls: Calls = Calls()): Calls {
        compose.setContent {
            RoadguardTheme {
                LocationRemindersContent(
                    state = state,
                    onBack = {},
                    onAddPlace = { calls.added++ },
                    onEditPlace = { calls.edited += it },
                    onTogglePlace = { id, on -> calls.toggled += id to on },
                    onDeletePlace = { calls.deleted += it },
                    onToggleReminders = { calls.reminders += it },
                    onIntervalChosen = { calls.intervals += it },
                    onSilence = { calls.silenced++ },
                )
            }
        }
        return calls
    }

    private fun loaded(vararg places: ReminderLocation, settings: Settings = Settings(), status: ReminderStatus? = null) =
        LocationRemindersUiState(
            loaded = true,
            places = places.toList(),
            settings = settings,
            status = status ?: ReminderStatus.Idle(ReminderIdleReason.NotParked),
        )

    // ── The list ──────────────────────────────────────────────────────────────────────

    @Test
    fun `each place shows its name, radius and whether it is on`() {
        setList(loaded(home, work))
        compose.onNodeWithText("Home").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Radius 100 m").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Radius 300 m - off").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Reminder at Home").performScrollTo().assertIsOn()
        compose.onNodeWithContentDescription("Reminder at Work").performScrollTo().assertIsOff()
    }

    @Test
    fun `switching a place off and on reports it`() {
        val calls = setList(loaded(home, work))
        compose.onNodeWithContentDescription("Reminder at Home").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Reminder at Work").performScrollTo().performClick()
        assertThat(calls.toggled).containsExactly(1L to false, 2L to true).inOrder()
    }

    @Test
    fun `edit opens the place it is on`() {
        val calls = setList(loaded(home, work))
        compose.onNodeWithContentDescription("Edit Work").performScrollTo().performClick()
        assertThat(calls.edited).containsExactly(2L)
    }

    @Test
    fun `delete asks first, and cancelling keeps the place`() {
        val calls = setList(loaded(home, work))
        compose.onNodeWithContentDescription("Delete Home").performScrollTo().performClick()
        compose.onNodeWithText("Delete Home?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Delete Home?").assertDoesNotExist()
        assertThat(calls.deleted).isEmpty()
    }

    @Test
    fun `confirming the delete deletes that place only`() {
        val calls = setList(loaded(home, work))
        compose.onNodeWithContentDescription("Delete Work").performScrollTo().performClick()
        compose.onNodeWithText("Delete").performClick()
        assertThat(calls.deleted).containsExactly(2L)
        compose.onNodeWithText("Delete Work?").assertDoesNotExist()
    }

    @Test
    fun `with no places the screen says how to add one`() {
        val calls = setList(loaded())
        compose.onNodeWithText("No places yet", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Add place").performClick()
        assertThat(calls.added).isEqualTo(1)
    }

    @Test
    fun `nothing is claimed before the places have been read`() {
        setList(LocationRemindersUiState(loaded = false))
        compose.onNodeWithText("No places yet", substring = true).assertDoesNotExist()
    }

    // ── Settings on the screen ────────────────────────────────────────────────────────

    @Test
    fun `the reminders switch reports its new state`() {
        val calls = setList(loaded(home))
        compose.onNodeWithText("Play location reminders").performScrollTo().performClick()
        assertThat(calls.reminders).containsExactly(false)
    }

    @Test
    fun `the interval is shown in words and can be changed`() {
        val calls = setList(loaded(home))
        compose.onNodeWithText("1 minute").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Repeat every").performScrollTo().performClick()
        compose.onNodeWithText("2 minutes").performClick()
        assertThat(calls.intervals).containsExactly(120)
    }

    @Test
    fun `the interval cannot be changed while reminders are off`() {
        setList(loaded(home, settings = Settings(locationRemindersEnabled = false)))
        compose.onNodeWithText("Repeat every").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `reminders that cannot work say why`() {
        setList(loaded(home, settings = Settings(pauseWhenParked = false, locationEnabled = false)))
        compose.onNodeWithText("Pause recording when parked", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("need GPS", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `when it plays is explained with the parking times in force`() {
        setList(loaded(home, settings = Settings(parkAfterMinutes = 7, parkedWatchMinutes = 25)))
        compose.onNodeWithText("after 7 minutes", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("25 minutes later", substring = true).performScrollTo().assertIsDisplayed()
    }

    // ── Live status ───────────────────────────────────────────────────────────────────

    @Test
    fun `while reminding, the screen names the place and offers silence`() {
        val calls = setList(loaded(home, status = ReminderStatus.Reminding(match, 0L)))
        compose.onNodeWithText("Parked at Home").assertIsDisplayed()
        compose.onNodeWithText("Silence").performClick()
        assertThat(calls.silenced).isEqualTo(1)
    }

    @Test
    fun `once silenced, it says so and offers nothing more`() {
        setList(loaded(home, status = ReminderStatus.Silenced(match)))
        compose.onNodeWithText("silenced until the car next parks", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Silence").assertDoesNotExist()
    }

    // ── The editor's form ─────────────────────────────────────────────────────────────

    private fun setForm(
        initial: PlaceDraft,
        isNew: Boolean = true,
        problems: List<ReminderLocationProblem> = emptyList(),
        canSave: Boolean = true,
        onSave: () -> Unit = {},
        observe: (PlaceDraft) -> Unit = {},
    ) {
        compose.setContent {
            var draft by remember { mutableStateOf(initial) }
            RoadguardTheme {
                ReminderPlaceForm(
                    draft = draft,
                    isNew = isNew,
                    problems = problems,
                    saving = false,
                    saveFailed = false,
                    canSave = canSave,
                    onDraftChange = {
                        draft = it
                        observe(it)
                    },
                    onSave = onSave,
                )
            }
        }
    }

    @Test
    fun `a new place starts at the default radius, and a preset is one tap`() {
        var latest = PlaceDraft.from(null)
        setForm(latest, observe = { latest = it })
        compose.onNodeWithText("100 m").assertIsSelected()
        compose.onNodeWithText("25 m").performClick()
        compose.onNodeWithText("25 m").assertIsSelected()
        assertThat(latest.radiusMetres).isEqualTo(25)
    }

    @Test
    fun `custom opens a metres field that accepts digits only`() {
        var latest = PlaceDraft.from(null)
        setForm(latest, observe = { latest = it })
        compose.onNodeWithText("Radius in metres").assertDoesNotExist()
        compose.onNodeWithText("Custom").performClick()
        compose.onNodeWithText("Radius in metres").performTextReplacement("4a5-0")
        assertThat(latest.presetMetres).isNull()
        assertThat(latest.customText).isEqualTo("450")
        assertThat(latest.radiusMetres).isEqualTo(450)
    }

    @Test
    fun `typing a name reports it`() {
        var latest = PlaceDraft.from(null)
        setForm(latest, observe = { latest = it })
        compose.onNodeWithText("Name").performTextInput("Work")
        assertThat(latest.name).isEqualTo("Work")
    }

    @Test
    fun `a missing name is pointed out beside the field`() {
        setForm(PlaceDraft.from(null), problems = listOf(ReminderLocationProblem.BlankName))
        compose.onNodeWithText(ReminderLocationProblem.BlankName.message).assertIsDisplayed()
    }

    @Test
    fun `save reports, and is offered only when there is a map to choose on`() {
        var saved = 0
        setForm(PlaceDraft.from(home), isNew = false, onSave = { saved++ })
        compose.onNodeWithText("Save changes").assertIsEnabled().performClick()
        assertThat(saved).isEqualTo(1)
    }

    @Test
    fun `without a map, save is not offered`() {
        setForm(PlaceDraft.from(null), canSave = false)
        compose.onNodeWithText("Save place").assertIsNotEnabled()
    }

    @Test
    fun `the on-off switch appears only when editing`() {
        setForm(PlaceDraft.from(null), isNew = true)
        compose.onNodeWithText("Reminder on for this place").assertDoesNotExist()
    }

    @Test
    fun `editing a place can switch its reminder off`() {
        var latest = PlaceDraft.from(home)
        setForm(latest, isNew = false, observe = { latest = it })
        compose.onNodeWithText("Reminder on for this place").performClick()
        assertThat(latest.enabled).isFalse()
    }

    // ── The driving screen's banner ───────────────────────────────────────────────────

    private fun setBanner(status: ReminderStatus, onSilence: () -> Unit = {}, onOpen: () -> Unit = {}) {
        compose.setContent {
            RoadguardTheme { ParkedReminderBanner(reminder = status, onSilence = onSilence, onOpen = onOpen) }
        }
    }

    @Test
    fun `the banner appears while reminding and silences on request`() {
        var silenced = 0
        setBanner(ReminderStatus.Reminding(match, 0L), onSilence = { silenced++ })
        compose.onNodeWithText("Parked at Home", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Silence").performClick()
        assertThat(silenced).isEqualTo(1)
    }

    @Test
    fun `the banner opens the reminder places from its text`() {
        var opened = 0
        setBanner(ReminderStatus.Reminding(match, 0L), onOpen = { opened++ })
        compose.onNodeWithText("Parked at Home", substring = true).performClick()
        assertThat(opened).isEqualTo(1)
    }

    @Test
    fun `there is no banner when nothing is reminding`() {
        setBanner(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
        compose.onNodeWithText("Silence").assertDoesNotExist()
    }

    @Test
    fun `there is no banner once silenced`() {
        setBanner(ReminderStatus.Silenced(match))
        compose.onNodeWithText("Parked at Home", substring = true).assertDoesNotExist()
    }

    @Test
    fun `over the lock screen the banner does not name the place`() {
        var silenced = 0
        compose.setContent {
            CompositionLocalProvider(LocalUnlockGate provides FakeUnlockGate(locked = true)) {
                RoadguardTheme {
                    ParkedReminderBanner(reminder = ReminderStatus.Reminding(match, 0L), onSilence = { silenced++ }, onOpen = {})
                }
            }
        }
        compose.onNodeWithText("Home", substring = true).assertDoesNotExist()
        compose.onNodeWithText(RecordingNotifications.PUBLIC_PLACE_PHRASE, substring = true).assertIsDisplayed()
        // Silencing the chime stays possible without an unlock.
        compose.onNodeWithText("Silence").performClick()
        assertThat(silenced).isEqualTo(1)
    }

    @Test
    fun `resumed while locked, then unlocked over the screen, the next recomposition shows the name`() {
        val gate = FakeUnlockGate(locked = true)
        var status by mutableStateOf<ReminderStatus>(ReminderStatus.Reminding(match, 0L))
        compose.setContent {
            CompositionLocalProvider(LocalUnlockGate provides gate) {
                RoadguardTheme { ParkedReminderBanner(reminder = status, onSilence = {}, onOpen = {}) }
            }
        }
        // The test activity is resumed, and the phone is locked: generic.
        compose.onNodeWithText(RecordingNotifications.PUBLIC_PLACE_PHRASE, substring = true).assertIsDisplayed()
        compose.onNodeWithText("Home", substring = true).assertDoesNotExist()

        // Unlocked over the running screen: no pause, no resume. The next chime gives the banner
        // a new status, and with it a recomposition that reads the gate again.
        gate.locked = false
        compose.runOnIdle { status = ReminderStatus.Reminding(match, 60_000L) }

        compose.onNodeWithText("Parked at Home", substring = true).assertIsDisplayed()
    }
}
