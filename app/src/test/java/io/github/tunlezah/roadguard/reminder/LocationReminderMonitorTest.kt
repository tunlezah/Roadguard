package io.github.tunlezah.roadguard.reminder

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.location.FixQuality
import io.github.tunlezah.roadguard.location.LocationState
import io.github.tunlezah.roadguard.recording.RecorderStatus
import io.github.tunlezah.roadguard.recording.RecordingUiState
import io.github.tunlezah.roadguard.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The reminder through Roadguard's whole parking lifecycle, on a virtual clock: recording, the
 * still period, parking (GNSS released, screen off), the chimes, moving off, parking again, and
 * the extended-parking shutdown that ends the session and the service.
 *
 * The recorder is represented by its published state alone, which is all the monitor ever sees of
 * it -- the monitor has no way to command the recorder, and these tests could not give it one.
 */
class LocationReminderMonitorTest {

    private class FakeSound(private val clock: () -> Long) : ReminderSound {
        val plays = mutableListOf<Long>()
        var stops = 0
        override fun play(): ChimeOutcome {
            plays += clock()
            return ChimeOutcome.Started
        }

        override fun stop() {
            stops++
        }
    }

    private val home = ReminderLocation(id = 1, name = "Home", latitude = -35.2809, longitude = 149.1300, radiusMetres = 100)
    private val shops = ReminderLocation(id = 2, name = "Shops", latitude = -35.2500, longitude = 149.1000, radiusMetres = 150)

    private val recorder = MutableStateFlow(RecordingUiState(status = RecorderStatus.Recording))
    private val location = MutableStateFlow(LocationState())
    private val places = MutableStateFlow(listOf(home, shops))
    private val settings = MutableStateFlow(Settings())

    private lateinit var sound: FakeSound
    private val owner = Any()

    private fun TestScope.monitor(): LocationReminderMonitor {
        sound = FakeSound { testScheduler.currentTime }
        return LocationReminderMonitor(
            scope = backgroundScope,
            recorder = recorder,
            location = location,
            places = places,
            settings = settings,
            sound = sound,
            elapsedRealtime = { testScheduler.currentTime },
            wallClock = { EPOCH + testScheduler.currentTime },
            dispatcher = StandardTestDispatcher(testScheduler),
        ).also {
            it.start(owner)
            runCurrent()
        }
    }

    private fun TestScope.near(place: ReminderLocation, metres: Double) =
        ReminderGeometry.destination(place.latitude, place.longitude, 30.0, metres)

    /** GNSS fixes once a second at [position] for [forMs], the way the recorder's claim produces them. */
    private fun TestScope.sit(position: Pair<Double, Double>, forMs: Long = STILL_MS, speed: Float = 0f) {
        var elapsed = 0L
        while (elapsed < forMs) {
            location.value = LocationState(
                quality = FixQuality.Good,
                latitude = position.first,
                longitude = position.second,
                accuracyMetres = 7f,
                speedMetresPerSecond = speed,
                fixEpochMs = EPOCH + testScheduler.currentTime,
                permissionGranted = true,
            )
            runCurrent()
            advanceTimeBy(1_000)
            elapsed += 1_000
        }
        runCurrent()
    }

    private fun TestScope.status(value: RecorderStatus, endedWhileParked: Boolean = false) {
        recorder.value = RecordingUiState(status = value, endedWhileParked = endedWhileParked)
        runCurrent()
    }

    private fun TestScope.wait(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    // ── The specified scenarios ───────────────────────────────────────────────────────

    @Test
    fun `moving vehicle inside a reminder place - no sound`() = runTest {
        val monitor = monitor()
        // Twenty minutes crawling round inside Home's circle, recording the whole time.
        sit(near(home, 40.0), forMs = 20 * 60_000L, speed = 1.5f)
        assertThat(sound.plays).isEmpty()
        assertThat(monitor.status.value).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotParked))
    }

    @Test
    fun `parked vehicle outside all reminder places - no sound`() = runTest {
        val monitor = monitor()
        sit(near(home, 600.0))
        status(RecorderStatus.Parked)
        wait(10 * 60_000L)
        assertThat(sound.plays).isEmpty()
        assertThat(monitor.status.value).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
    }

    @Test
    fun `parked vehicle inside an enabled place - sound, then every interval`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        val parkedAt = testScheduler.currentTime
        status(RecorderStatus.Parked)
        assertThat(sound.plays).containsExactly(parkedAt)
        assertThat(monitor.status.value.place).isEqualTo(home)
        wait(3 * 60_000L)
        assertThat(sound.plays).containsExactly(parkedAt, parkedAt + 60_000, parkedAt + 120_000, parkedAt + 180_000).inOrder()
    }

    @Test
    fun `parked vehicle inside a disabled place - no sound`() = runTest {
        places.value = listOf(home.copy(enabled = false), shops)
        monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        wait(5 * 60_000L)
        assertThat(sound.plays).isEmpty()
    }

    @Test
    fun `vehicle moves away - reminder stops at once`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        wait(30_000)
        val stopsBefore = sound.stops
        // The parked watch sees the car move: the recorder resumes.
        status(RecorderStatus.Starting)
        assertThat(sound.stops).isGreaterThan(stopsBefore)
        assertThat(monitor.status.value).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotParked))
        status(RecorderStatus.Recording)
        sit(near(home, 300.0), forMs = 5 * 60_000L, speed = 12f)
        assertThat(sound.plays).hasSize(1)
    }

    @Test
    fun `vehicle parks again - the reminder is re-armed`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        monitor.silence()
        status(RecorderStatus.Starting)
        status(RecorderStatus.Recording)
        sit(near(home, 35.0))
        val parkedAgainAt = testScheduler.currentTime
        status(RecorderStatus.Parked)
        assertThat(sound.plays.last()).isEqualTo(parkedAgainAt)
        assertThat(monitor.status.value).isInstanceOf(ReminderStatus.Reminding::class.java)
    }

    // ── Interval, silence, switches ───────────────────────────────────────────────────

    @Test
    fun `the interval comes from the settings`() = runTest {
        settings.value = Settings(reminderIntervalSeconds = 30)
        monitor()
        sit(near(home, 30.0))
        val parkedAt = testScheduler.currentTime
        status(RecorderStatus.Parked)
        wait(90_000)
        assertThat(sound.plays).containsExactly(parkedAt, parkedAt + 30_000, parkedAt + 60_000, parkedAt + 90_000).inOrder()
    }

    @Test
    fun `silencing stops the sound at once and keeps it quiet for the rest of the stop`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        val stopsBefore = sound.stops
        assertThat(monitor.silence()).isTrue()
        assertThat(sound.stops).isGreaterThan(stopsBefore)
        assertThat(monitor.status.value).isInstanceOf(ReminderStatus.Silenced::class.java)
        wait(20 * 60_000L)
        assertThat(sound.plays).hasSize(1)
    }

    @Test
    fun `switching reminders off globally stops the sound at once`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        val stopsBefore = sound.stops
        settings.value = Settings(locationRemindersEnabled = false)
        runCurrent()
        assertThat(sound.stops).isGreaterThan(stopsBefore)
        assertThat(monitor.status.value).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.Off))
        wait(10 * 60_000L)
        assertThat(sound.plays).hasSize(1)
    }

    @Test
    fun `deleting or disabling the place stops the sound at once`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        val stopsBefore = sound.stops
        places.value = listOf(shops)
        runCurrent()
        assertThat(sound.stops).isGreaterThan(stopsBefore)
        assertThat(monitor.status.value).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
        wait(5 * 60_000L)
        assertThat(sound.plays).hasSize(1)
    }

    @Test
    fun `the still window follows the pause-after setting`() = runTest {
        settings.value = Settings(parkAfterMinutes = 5)
        monitor()
        // Inside Home seven minutes before parking; then five minutes still just outside it.
        sit(near(home, 20.0), forMs = 2 * 60_000L)
        sit(near(home, 260.0), forMs = 5 * 60_000L)
        status(RecorderStatus.Parked)
        assertThat(sound.plays).isEmpty()
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────────────

    @Test
    fun `with GNSS released and the screen off, the reminder still repeats`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        // Nothing observes the monitor's status (no screen), and no fix arrives (GNSS released).
        wait(5 * 60_000L)
        assertThat(sound.plays).hasSize(6)
        assertThat(monitor.status.value).isInstanceOf(ReminderStatus.Reminding::class.java)
    }

    @Test
    fun `the extended-parking shutdown ends the reminder and releases the sound`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        wait(30 * 60_000L)
        val played = sound.plays.size
        // The watch period runs out: the recorder ends the session like a stop...
        status(RecorderStatus.Stopping)
        status(RecorderStatus.Idle, endedWhileParked = true)
        assertThat(monitor.status.value).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotParked))
        // ...and the service stands down, stopping the monitor with it.
        val stopsBefore = sound.stops
        monitor.stop(owner)
        assertThat(sound.stops).isGreaterThan(stopsBefore)
        assertThat(monitor.isRunning).isFalse()
        // Nothing from here on can play: the monitor is not following anything any more.
        status(RecorderStatus.Parked)
        wait(10 * 60_000L)
        assertThat(sound.plays).hasSize(played)
    }

    @Test
    fun `stopping while a reminder repeats cancels the next one`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        monitor.stop(owner)
        wait(10 * 60_000L)
        assertThat(sound.plays).hasSize(1)
        assertThat(monitor.status.value).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotParked))
    }

    @Test
    fun `a stop from an older service instance does not stop the newer one's monitor`() = runTest {
        val monitor = monitor()
        val newerService = Any()
        monitor.start(newerService)
        monitor.stop(owner)
        assertThat(monitor.isRunning).isTrue()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        assertThat(sound.plays).hasSize(1)
        monitor.stop(newerService)
        assertThat(monitor.isRunning).isFalse()
    }

    @Test
    fun `starting twice does not double the reminders`() = runTest {
        val monitor = monitor()
        monitor.start(owner)
        runCurrent()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        wait(60_000)
        assertThat(sound.plays).hasSize(2)
    }

    @Test
    fun `a restarted monitor begins afresh`() = runTest {
        val monitor = monitor()
        sit(near(home, 30.0))
        status(RecorderStatus.Parked)
        monitor.stop(owner)
        // A new session: recording again, and the parked episode from before is gone.
        status(RecorderStatus.Recording)
        monitor.start(owner)
        runCurrent()
        assertThat(monitor.status.value).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotParked))
        assertThat(monitor.parkedFix).isNull()
    }

    @Test
    fun `silence before start, or after stop, does nothing`() = runTest {
        val monitor = monitor()
        monitor.stop(owner)
        assertThat(monitor.silence()).isFalse()
    }

    private companion object {
        const val EPOCH = 1_790_000_000_000L
        const val STILL_MS = 10 * 60_000L
    }
}
