package io.github.tunlezah.roadguard.reminder

import io.github.tunlezah.roadguard.location.LocationState
import io.github.tunlezah.roadguard.recording.RecorderStatus
import io.github.tunlezah.roadguard.recording.RecordingUiState
import io.github.tunlezah.roadguard.settings.Settings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Runs the location reminder for as long as the recording service runs.
 *
 * ### An observer, never a participant
 *
 * It reads state that already exists -- the recorder's status, the location engine's latest fix,
 * the stored places, the settings -- and plays a sound. It holds no reference to the recorder's
 * controls and cannot start, stop, pause or delay anything, so a fault here cannot reach video
 * recording, clip finalisation, the parking lifecycle, battery-safe mode, thermal management or
 * storage. Its own failures stay inside its own job.
 *
 * ### No resources of its own
 *
 * No sensors, no GNSS request, no wake lock, no service. Parking already holds the recording
 * service and its wake lock while the car is parked -- which is exactly when a reminder can be due
 * -- so a chime scheduled with the screen off plays on time. When the parked watch runs out and
 * Roadguard switches itself off, the recorder goes idle, the reminder goes quiet, the service
 * stands down and [stop] releases the audio. Nothing here keeps the service, or the phone, awake
 * one second longer than parking already does.
 *
 * ### Timing
 *
 * Every input change is followed by a review ([LocationReminderEngine.review]); while a reminder
 * is active one timer is armed for the next chime and nothing else runs. No polling, and nothing at
 * all while the car is moving beyond remembering fixes as they arrive.
 *
 * Free of Android: clocks and the sound are injected, so the whole lifecycle is tested with a
 * virtual clock.
 */
class LocationReminderMonitor(
    scope: CoroutineScope,
    private val recorder: StateFlow<RecordingUiState>,
    private val location: StateFlow<LocationState>,
    private val places: Flow<List<ReminderLocation>>,
    private val settings: StateFlow<Settings>,
    private val sound: ReminderSound,
    /** Now on the elapsed-realtime clock. */
    private val elapsedRealtime: () -> Long,
    /** Now on the wall clock, which fix timestamps are read against. */
    private val wallClock: () -> Long = System::currentTimeMillis,
    tuning: ReminderTuning = ReminderTuning(),
    dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
    private val scope = CoroutineScope(scope.coroutineContext + dispatcher)
    private val engine = LocationReminderEngine(tuning)

    /** Guards the engine, [running], [timer] and [owner]: inputs, the timer and the UI all call in. */
    private val lock = Any()
    private var running: Job? = null
    private var runningScope: CoroutineScope? = null
    private var timer: Job? = null
    private var owner: Any? = null

    private val _status = MutableStateFlow<ReminderStatus>(ReminderStatus.Idle(ReminderIdleReason.NotParked))

    /** What the reminder is doing: for the screen, the notification and Diagnostics. */
    val status: StateFlow<ReminderStatus> = _status.asStateFlow()

    /** The last chime request's outcome, for Diagnostics. */
    @Volatile
    var lastChimeOutcome: ChimeOutcome? = null
        private set

    /** The parked-position estimate behind the current decision, for Diagnostics. */
    val parkedFix: ReminderFix? get() = synchronized(lock) { engine.parkedFix }

    val isRunning: Boolean get() = synchronized(lock) { running != null }

    /**
     * Starts following the recorder, for [owner] -- the recording service instance. Idempotent: a
     * second start by a new owner takes the monitor over rather than starting another.
     */
    fun start(owner: Any) {
        synchronized(lock) {
            this.owner = owner
            if (running != null) return
            engine.reset()
            // A child of the caller's scope, created here rather than inside a coroutine, so a
            // silence or a review that arrives before the collectors have started still has a
            // scope to arm its timer in.
            val job = Job(scope.coroutineContext[Job])
            val child = CoroutineScope(scope.coroutineContext + job)
            running = job
            runningScope = child
            child.launch {
                launch {
                    settings.collect { current ->
                        handle(job) {
                            engine.onSettings(
                                enabled = current.locationRemindersEnabled,
                                intervalMs = current.reminderIntervalSeconds * MS_PER_SECOND,
                            )
                        }
                    }
                }
                launch {
                    // A failed read keeps the places last read rather than taking the monitor down.
                    places.catch { }.collect { list -> handle(job) { engine.onLocations(list) } }
                }
                launch {
                    location.collect { state ->
                        handle(job) { engine.onLocation(state, elapsedRealtime(), wallClock()) }
                    }
                }
                launch {
                    recorder.map { it.status == RecorderStatus.Parked }.distinctUntilChanged().collect { parked ->
                        handle(job) {
                            engine.onParked(
                                parked = parked,
                                nowMs = elapsedRealtime(),
                                stillForAtLeastMs = settings.value.parkAfterMinutes * MS_PER_MINUTE,
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Stops, if [owner] is the one that started it: the sound stops and is released at once, and
     * everything learned is forgotten. An older service instance being destroyed after a newer one
     * has started cannot stop the newer one's monitor.
     */
    fun stop(owner: Any) {
        synchronized(lock) {
            if (this.owner !== owner) return
            this.owner = null
            running?.cancel()
            running = null
            runningScope = null
            timer?.cancel()
            timer = null
            engine.reset()
            sound.stop()
            _status.value = engine.status
        }
    }

    /**
     * The driver silenced the reminder: quiet for the rest of this stop, at once.
     *
     * @return true when a reminder was playing.
     */
    fun silence(): Boolean = synchronized(lock) {
        if (running == null) return false
        val silenced = engine.silence()
        sound.stop()
        reviewLocked()
        silenced
    }

    /**
     * Applies an input, then reviews -- but only for the run that collected it: an input still in
     * flight from a run that has since been stopped (and perhaps replaced) is dropped.
     */
    private inline fun handle(collectedBy: Job, block: () -> Unit) {
        synchronized(lock) {
            if (running !== collectedBy) return
            block()
            reviewLocked()
        }
    }

    /** Acts on what the engine decides now. Caller holds [lock]. */
    private fun reviewLocked() {
        val now = elapsedRealtime()
        val decision = engine.review(now)
        val status = engine.status
        // Stop first: a vehicle that moved, a place deleted, reminders switched off -- whatever
        // ended the reminder, a sequence half-way through ends with it.
        if (status !is ReminderStatus.Reminding) sound.stop()
        if (decision.chime) lastChimeOutcome = sound.play()
        _status.value = status
        timer?.cancel()
        timer = decision.nextReviewAtMs?.let { at ->
            // A child of the running job: once stopped, no timer can outlive it.
            runningScope?.launch {
                delay((at - now).coerceAtLeast(0L))
                synchronized(lock) {
                    // Replaced or stopped while waiting for the lock: the newer review owns timing.
                    if (!isActive) return@launch
                    timer = null
                    if (running != null) reviewLocked()
                }
            }
        }
    }

    private companion object {
        const val MS_PER_SECOND = 1_000L
        const val MS_PER_MINUTE = 60_000L
    }
}
