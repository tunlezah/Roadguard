package io.github.tunlezah.roadguard.reminder

import io.github.tunlezah.roadguard.location.LocationState
import kotlin.math.max

/** A reminder place the parked car is in, and how far from its centre. */
data class ReminderMatch(
    val location: ReminderLocation,
    val distanceMetres: Double,
    /** The fix the decision was made from. */
    val fix: ReminderFix,
)

/** Why no reminder is playing. Shown in Diagnostics, so a silent reminder can be explained. */
enum class ReminderIdleReason(val description: String) {
    Off("location reminders are switched off"),
    NotParked("the car is not parked"),
    NoReliableFix("no GPS fix sharp and recent enough to say where the car is parked"),
    NotAtAPlace("the car is not parked at a reminder place"),
}

/** What the location reminder is doing, for the screen, the notification and Diagnostics. */
sealed interface ReminderStatus {

    /** Nothing to remind about. */
    data class Idle(val reason: ReminderIdleReason) : ReminderStatus

    /** Parked at [match]'s place: the chime repeats every interval. */
    data class Reminding(val match: ReminderMatch, val lastChimeAtMs: Long?) : ReminderStatus

    /** Parked at [match]'s place, but the driver silenced the reminder for this stop. */
    data class Silenced(val match: ReminderMatch) : ReminderStatus

    val place: ReminderLocation?
        get() = when (this) {
            is Reminding -> match.location
            is Silenced -> match.location
            is Idle -> null
        }
}

/**
 * What the caller should do after a review.
 *
 * @param chime play one reminder sequence now.
 * @param nextReviewAtMs when the next chime falls due, on the elapsed-realtime clock; null when
 *   nothing is due until an input changes.
 */
data class ReminderDecision(val chime: Boolean, val nextReviewAtMs: Long?)

/** What became of a location update; for tests and Diagnostics. */
enum class FixVerdict {
    Accepted,

    /** The same fix re-published: the location state is re-emitted on ticks and satellite counts. */
    Duplicate,
    NoPosition,
    NoAccuracy,
    TooVague,

    /** A cached fix, older than [ReminderTuning.maxFixAgeMs] when it arrived. */
    Stale,

    /** The fix shows the car moving, so it is not a fix of where it is parked. */
    Moving,
}

/**
 * Decides when a location reminder plays.
 *
 * ### Both conditions, always
 *
 * A reminder plays only while **Roadguard's existing parking logic says the car is parked**
 * ([io.github.tunlezah.roadguard.recording.RecorderStatus.Parked]) **and** the parked position --
 * the sharpest fix taken since the car became still ([ParkedPositionEstimator]) -- lies inside an
 * enabled reminder place. Being inside a place while driving through it is never enough: there is
 * no parked position until the car has parked. There is no second parking detector here either; the
 * engine is told when parking begins and ends, and nothing else.
 *
 * ### GPS it can trust
 *
 * A fix is used only if it reports an accuracy within [ReminderTuning.maxAccuracyMetres], was live
 * when it arrived (not a cached last-known location), and does not show the car moving. With no
 * such fix there is no reminder -- until one arrives, if something keeps GNSS running.
 *
 * ### One place, deterministically
 *
 * Inside means within the radius, the boundary included. Where several enabled places contain the
 * parked position, the one whose centre is closest wins, and then the lowest id, so the choice
 * never depends on list order. Once a place matches it is kept while the position stays within its
 * radius plus a margin ([ReminderTuning.minExitMarginMetres], or the fix's accuracy if larger), so
 * drift across an edge -- or between two overlapping places -- cannot flicker the reminder or its
 * name. There is only ever one reminder, however many places overlap.
 *
 * ### Timing
 *
 * The first chime of a stop plays as soon as both conditions hold, and then every interval. The
 * interval runs per parking episode, not per place, so a sharper fix that switches the match to a
 * neighbouring place does not chime twice. Silencing lasts until the episode ends; the next time the
 * car parks, anywhere, the reminder is armed again.
 *
 * Pure: times are passed in, in milliseconds on the elapsed-realtime clock, and wall-clock times
 * only where a fix's own timestamp has to be read.
 */
class LocationReminderEngine(private val tuning: ReminderTuning = ReminderTuning()) {

    private val position = ParkedPositionEstimator(tuning)

    private var enabled = true
    private var intervalMs = DEFAULT_INTERVAL_MS
    private var locations: List<ReminderLocation> = emptyList()
    private var parked = false
    private var silenced = false
    private var match: ReminderMatch? = null
    private var lastChimeAtMs: Long? = null
    private var lastFixEpochMs: Long? = null

    /** What the reminder is doing, as of the last [review]. */
    var status: ReminderStatus = ReminderStatus.Idle(ReminderIdleReason.NotParked)
        private set

    /** The parked-position estimate, for Diagnostics. */
    val parkedFix: ReminderFix? get() = position.estimate

    /** How many parking episodes have begun; each one re-arms the reminder. */
    var episode: Int = 0
        private set

    fun onSettings(enabled: Boolean, intervalMs: Long) {
        this.enabled = enabled
        this.intervalMs = intervalMs.coerceAtLeast(MIN_INTERVAL_MS)
    }

    fun onLocations(locations: List<ReminderLocation>) {
        this.locations = locations
    }

    /**
     * Offers the location engine's latest state.
     *
     * @param nowMs now on the elapsed-realtime clock.
     * @param nowEpochMs now on the wall clock, against which the fix's own timestamp is read.
     */
    fun onLocation(location: LocationState, nowMs: Long, nowEpochMs: Long): FixVerdict {
        val fixEpochMs = location.fixEpochMs ?: return FixVerdict.NoPosition
        if (fixEpochMs == lastFixEpochMs) return FixVerdict.Duplicate
        lastFixEpochMs = fixEpochMs
        val latitude = location.latitude ?: return FixVerdict.NoPosition
        val longitude = location.longitude ?: return FixVerdict.NoPosition
        val accuracy = location.accuracyMetres ?: return FixVerdict.NoAccuracy
        if (accuracy > tuning.maxAccuracyMetres) return FixVerdict.TooVague
        // A phone clock slightly behind GNSS time makes a live fix look as if it came from the
        // future; that is a skew, not a reason to distrust it.
        val ageMs = (nowEpochMs - fixEpochMs).coerceAtLeast(0L)
        if (ageMs > tuning.maxFixAgeMs) return FixVerdict.Stale
        val speed = location.speedMetresPerSecond
        if (speed != null && speed >= tuning.movingSpeed) return FixVerdict.Moving
        position.offer(ReminderFix(latitude, longitude, accuracy, takenAtMs = nowMs - ageMs), nowMs)
        return FixVerdict.Accepted
    }

    /**
     * Follows Roadguard's parking state.
     *
     * @param stillForAtLeastMs how long the car is known to have been still when it parked -- the
     *   configured "pause after" time, which parking waits out before it parks. Fixes from before
     *   then are not used.
     */
    fun onParked(parked: Boolean, nowMs: Long, stillForAtLeastMs: Long) {
        if (parked == this.parked) return
        this.parked = parked
        if (parked) {
            episode++
            position.park(nowMs, stillSinceMs = nowMs - stillForAtLeastMs.coerceAtLeast(0L))
        } else {
            position.unpark()
        }
        // Either way a new episode starts from nothing: no match, no chime yet, not silenced.
        silenced = false
        match = null
        lastChimeAtMs = null
    }

    /**
     * Silences the reminder for the rest of this parking episode.
     *
     * @return true when a reminder was playing and is now silenced.
     */
    fun silence(): Boolean {
        if (!parked) return false
        val wasReminding = status is ReminderStatus.Reminding
        silenced = true
        return wasReminding
    }

    /** Forgets everything: the monitor has stopped, and a later start begins afresh. */
    fun reset() {
        position.unpark()
        parked = false
        silenced = false
        match = null
        lastChimeAtMs = null
        lastFixEpochMs = null
        status = ReminderStatus.Idle(ReminderIdleReason.NotParked)
    }

    /** Works out what should be happening now. Call after any input changes, and when a chime is due. */
    fun review(nowMs: Long): ReminderDecision {
        val idle = idleReason()
        if (idle != null) {
            match = null
            status = ReminderStatus.Idle(idle)
            return QUIET
        }
        val fix = position.estimate
        val current = fix?.let { select(it, locations, match, tuning) }
        match = current
        when {
            fix == null -> status = ReminderStatus.Idle(ReminderIdleReason.NoReliableFix)
            current == null -> status = ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace)
            silenced -> status = ReminderStatus.Silenced(current)
            else -> {
                val last = lastChimeAtMs
                val due = last == null || nowMs - last >= intervalMs
                if (due) lastChimeAtMs = nowMs
                status = ReminderStatus.Reminding(current, lastChimeAtMs)
                return ReminderDecision(chime = due, nextReviewAtMs = (lastChimeAtMs ?: nowMs) + intervalMs)
            }
        }
        return QUIET
    }

    private fun idleReason(): ReminderIdleReason? = when {
        !enabled -> ReminderIdleReason.Off
        !parked -> ReminderIdleReason.NotParked
        else -> null
    }

    companion object {
        const val DEFAULT_INTERVAL_MS: Long = 60_000L

        /** Never closer together than this, whatever is asked for: the chime itself lasts over two seconds. */
        const val MIN_INTERVAL_MS: Long = 15_000L

        private val QUIET = ReminderDecision(chime = false, nextReviewAtMs = null)

        /**
         * The place the car is parked in, given the parked position [fix].
         *
         * Pure, and the whole matching rule: enabled places only; the [current] match is kept
         * while the fix is within its radius plus the exit margin; otherwise the closest centre
         * whose radius contains the fix, ties broken by the lower id.
         */
        fun select(
            fix: ReminderFix,
            locations: List<ReminderLocation>,
            current: ReminderMatch?,
            tuning: ReminderTuning = ReminderTuning(),
        ): ReminderMatch? {
            val enabled = locations.filter { it.enabled }
            if (current != null) {
                // The stored place may have been edited -- moved or resized -- so it is re-read.
                val kept = enabled.firstOrNull { it.id == current.location.id }
                if (kept != null) {
                    val distance = ReminderGeometry.distanceMetres(kept, fix.latitude, fix.longitude)
                    val margin = max(tuning.minExitMarginMetres, fix.accuracyMetres.toDouble())
                    if (distance <= kept.radiusMetres + margin) return ReminderMatch(kept, distance, fix)
                }
            }
            return enabled
                .map { location -> location to ReminderGeometry.distanceMetres(location, fix.latitude, fix.longitude) }
                .filter { (location, distance) -> ReminderGeometry.isInside(distance, location.radiusMetres) }
                .minWithOrNull(compareBy<Pair<ReminderLocation, Double>> { it.second }.thenBy { it.first.id })
                ?.let { (location, distance) -> ReminderMatch(location, distance, fix) }
        }
    }
}
