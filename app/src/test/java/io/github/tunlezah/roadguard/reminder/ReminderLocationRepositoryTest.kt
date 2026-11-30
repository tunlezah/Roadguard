package io.github.tunlezah.roadguard.reminder

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.data.RoadguardDatabase
import io.github.tunlezah.roadguard.data.RoadguardMigrations
import io.github.tunlezah.roadguard.location.FixQuality
import io.github.tunlezah.roadguard.location.LocationState
import io.github.tunlezah.roadguard.recording.RecorderStatus
import io.github.tunlezah.roadguard.recording.RecordingUiState
import io.github.tunlezah.roadguard.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Reminder places against a real Room database, as the app opens it.
 *
 * The persistence contract: what the driver saved is what the reminder reads after the app is
 * closed and reopened; deleting removes a place from detection; disabling keeps it but ignores it;
 * and nothing invalid ever reaches the disk.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderLocationRepositoryTest {

    private lateinit var context: Context
    private lateinit var database: RoadguardDatabase
    private lateinit var repository: ReminderLocationRepository

    private val home = ReminderLocation(name = "Home", latitude = -35.2809, longitude = 149.1300, radiusMetres = 100)
    private val work = ReminderLocation(name = "Work", latitude = -35.2400, longitude = 149.0600, radiusMetres = 150)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(FILE_NAME)
        database = open()
        repository = ReminderLocationRepository(database.reminderLocations())
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(FILE_NAME)
    }

    /** The same builder the app uses, on a file, so closing and reopening is a real restart. */
    private fun open(): RoadguardDatabase =
        Room.databaseBuilder(context, RoadguardDatabase::class.java, FILE_NAME)
            .addMigrations(*RoadguardMigrations.ALL)
            .allowMainThreadQueries()
            .build()

    // ── Create, edit, delete, enable ──────────────────────────────────────────────────

    @Test
    fun `creating a place gives it an id and stores every field`() = runTest {
        val id = repository.save(home)
        assertThat(id).isGreaterThan(0L)
        assertThat(repository.byId(id)).isEqualTo(home.copy(id = id))
    }

    @Test
    fun `several places each get their own id`() = runTest {
        val ids = listOf(home, work, home.copy(name = "Gym")).map { repository.save(it) }
        assertThat(ids).containsNoDuplicates()
        assertThat(repository.all()).hasSize(3)
    }

    @Test
    fun `editing changes the name, position and radius in place`() = runTest {
        val id = repository.save(home)
        val edited = home.copy(id = id, name = "Mum's", latitude = -35.3, longitude = 149.2, radiusMetres = 250)
        assertThat(repository.save(edited)).isEqualTo(id)
        assertThat(repository.all()).containsExactly(edited)
    }

    @Test
    fun `editing a place that was deleted meanwhile fails rather than bringing it back`() = runTest {
        val id = repository.save(home)
        repository.delete(id)
        assertThrows(NoSuchElementException::class.java) {
            kotlinx.coroutines.runBlocking { repository.save(home.copy(id = id, name = "Back")) }
        }
        assertThat(repository.all()).isEmpty()
    }

    @Test
    fun `deleting removes the place, and only that place`() = runTest {
        val homeId = repository.save(home)
        val workId = repository.save(work)
        assertThat(repository.delete(homeId)).isTrue()
        assertThat(repository.all().map { it.id }).containsExactly(workId)
        assertThat(repository.delete(homeId)).isFalse()
    }

    @Test
    fun `disabling keeps the place, and enabling restores it`() = runTest {
        val id = repository.save(home)
        assertThat(repository.setEnabled(id, false)).isTrue()
        assertThat(repository.byId(id)?.enabled).isFalse()
        assertThat(repository.byId(id)?.name).isEqualTo("Home")
        assertThat(repository.setEnabled(id, true)).isTrue()
        assertThat(repository.byId(id)?.enabled).isTrue()
        assertThat(repository.setEnabled(9_999, false)).isFalse()
    }

    @Test
    fun `places are listed alphabetically, ignoring case`() = runTest {
        repository.save(work)
        repository.save(home.copy(name = "airport"))
        repository.save(home)
        assertThat(repository.all().map { it.name }).containsExactly("airport", "Home", "Work").inOrder()
    }

    @Test
    fun `the observed list follows every change`() = runTest {
        assertThat(repository.locations.first()).isEmpty()
        val id = repository.save(home)
        assertThat(repository.locations.first().single().enabled).isTrue()
        repository.setEnabled(id, false)
        assertThat(repository.locations.first().single().enabled).isFalse()
        repository.delete(id)
        assertThat(repository.locations.first()).isEmpty()
    }

    // ── Validation on the write path ──────────────────────────────────────────────────

    @Test
    fun `an invalid radius is refused and nothing is stored`() = runTest {
        for (radius in listOf(0, 5, ReminderRadius.MIN_METRES - 1, ReminderRadius.MAX_METRES + 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking { repository.save(home.copy(radiusMetres = radius)) }
            }
        }
        assertThat(repository.all()).isEmpty()
    }

    @Test
    fun `a blank name or impossible position is refused`() = runTest {
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { repository.save(home.copy(name = "  ")) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { repository.save(home.copy(latitude = 123.0)) }
        }
        assertThat(repository.all()).isEmpty()
    }

    @Test
    fun `names are stored normalised`() = runTest {
        val id = repository.save(home.copy(name = "  Home   sweet  home "))
        assertThat(repository.byId(id)?.name).isEqualTo("Home sweet home")
    }

    // ── Restarts ──────────────────────────────────────────────────────────────────────

    @Test
    fun `places survive the app being closed and reopened`() = runTest {
        val homeId = repository.save(home)
        val workId = repository.save(work)
        repository.setEnabled(workId, false)
        database.close()

        database = open()
        repository = ReminderLocationRepository(database.reminderLocations())
        assertThat(repository.all()).containsExactly(home.copy(id = homeId), work.copy(id = workId, enabled = false))
    }

    @Test
    fun `a deletion survives a restart too`() = runTest {
        val id = repository.save(home)
        repository.delete(id)
        database.close()
        database = open()
        repository = ReminderLocationRepository(database.reminderLocations())
        assertThat(repository.all()).isEmpty()
    }

    @Test
    fun `after a restart the reminder plays at a place saved before it`() = runTest {
        repository.save(home)
        repository.save(work.copy(enabled = false))
        database.close()

        // A new process: a fresh database handle, repository and monitor.
        database = open()
        repository = ReminderLocationRepository(database.reminderLocations())
        val recorder = MutableStateFlow(RecordingUiState(status = RecorderStatus.Recording))
        val location = MutableStateFlow(LocationState())
        val plays = mutableListOf<Long>()
        val monitor = LocationReminderMonitor(
            scope = backgroundScope,
            recorder = recorder,
            location = location,
            places = MutableStateFlow(repository.all()),
            settings = MutableStateFlow(Settings()),
            sound = object : ReminderSound {
                override fun play(): ChimeOutcome = ChimeOutcome.Started.also { plays += testScheduler.currentTime }
                override fun stop() = Unit
            },
            elapsedRealtime = { testScheduler.currentTime },
            wallClock = { EPOCH + testScheduler.currentTime },
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        monitor.start(this)
        runCurrent()
        val parked = ReminderGeometry.destination(home.latitude, home.longitude, 0.0, 25.0)
        repeat(600) {
            location.value = LocationState(
                quality = FixQuality.Good,
                latitude = parked.first,
                longitude = parked.second,
                accuracyMetres = 6f,
                speedMetresPerSecond = 0f,
                fixEpochMs = EPOCH + testScheduler.currentTime,
                permissionGranted = true,
            )
            runCurrent()
            advanceTimeBy(1_000)
        }
        recorder.value = RecordingUiState(status = RecorderStatus.Parked)
        runCurrent()
        assertThat(plays).hasSize(1)
        assertThat(monitor.status.value.place?.name).isEqualTo("Home")
        monitor.stop(this)
    }

    private companion object {
        const val FILE_NAME = "reminder-repository-test.db"
        const val EPOCH = 1_790_000_000_000L
    }
}
