package io.github.tunlezah.roadguard.reminder

import io.github.tunlezah.roadguard.parking.ParkingTuning
import io.github.tunlezah.roadguard.settings.PARK_AFTER_MINUTES_RANGE

/**
 * Every threshold the location reminder uses, in one place, as [ParkingTuning] gathers parking's.
 *
 * The GNSS thresholds are *parking's own*, not new ones: a fix the parking detector would ignore as
 * too vague, or that shows the car moving, is no evidence of where it is parked either. Like
 * parking's, none of these has been measured in a car (see `docs/testing.md`).
 */
data class ReminderTuning(
    /**
     * A fix vaguer than this, in metres, says nothing useful about which place the car is in and
     * is ignored -- the same cut-off the parking detector applies to position evidence.
     */
    val maxAccuracyMetres: Float = ParkingTuning().maxFixAccuracyMetres,

    /**
     * A fix already older than this when it arrives is a cached one -- typically the "last known
     * location" Android hands over when the receiver starts, which may be from another place
     * entirely -- and is ignored. Generous rather than tight because a phone with no network time
     * can run seconds away from GNSS time, and a live fix must not be mistaken for a stale one.
     */
    val maxFixAgeMs: Long = 30_000L,

    /** A fix whose filtered speed is at least this, in m/s, shows the car moving, not parked. */
    val movingSpeed: Float = ParkingTuning().movingSpeed,

    /**
     * Hysteresis. Once a place has matched, it stays matched until the parked position is this many
     * metres outside its radius -- or the fix's own accuracy, if that is larger -- so a position
     * that drifts back and forth across the edge does not switch the reminder on and off.
     */
    val minExitMarginMetres: Double = 20.0,

    /**
     * How far back fixes are remembered while the car is still being driven or has just stopped:
     * the longest "pause after" the settings allow, since nothing older can be from the still
     * period that preceded a park.
     */
    val maxRememberedMs: Long = PARK_AFTER_MINUTES_RANGE.last * 60_000L,

    /** A bound on that memory, in case fixes arrive far faster than once a second. */
    val maxRememberedFixes: Int = 4_096,
)

/**
 * A GNSS fix that is good enough to say where the car is.
 *
 * @param accuracyMetres horizontal accuracy; always reported and within
 *   [ReminderTuning.maxAccuracyMetres], or the fix would not have been accepted.
 * @param takenAtMs when the fix was taken, on the elapsed-realtime clock.
 */
data class ReminderFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMetres: Float,
    val takenAtMs: Long,
)

/**
 * Where the parked car is, from the fixes the location engine was already producing.
 *
 * ### Using what parking already established
 *
 * Roadguard parks only once the vehicle has *verifiably* not moved for the configured time: the
 * accelerometer showed it still throughout, and GNSS -- when it had a fix -- saw neither speed nor a
 * position change beyond drift. So every fix taken during that still period is a fix of the parked
 * car, and the reminder does not need a second opinion on whether the car moved; it needs only the
 * best of those fixes. While the car is driven, recent fixes are remembered; at the moment it parks
 * the sharpest fix taken since the still period began becomes the estimate, and the rest are
 * forgotten.
 *
 * ### GNSS stays off
 *
 * Parking releases the recorder's claim on GNSS, and nothing here asks for it back. The estimate is
 * made from fixes that already exist. If something else keeps GNSS running while parked -- the app
 * on screen, typically -- a *sharper* fix of the same spot replaces the estimate; a fix that is only
 * as sharp never does, which is what keeps a drifting receiver from moving the estimate around.
 *
 * Pure: times are passed in, in milliseconds on the elapsed-realtime clock.
 */
class ParkedPositionEstimator(private val tuning: ReminderTuning = ReminderTuning()) {

    private val recent = ArrayDeque<ReminderFix>()

    /** The best fix of the parked car, or null when not parked or no usable fix exists. */
    var estimate: ReminderFix? = null
        private set

    var parked: Boolean = false
        private set

    /** Offers a fix that has already passed the accuracy, age and speed checks. */
    fun offer(fix: ReminderFix, nowMs: Long) {
        if (parked) {
            if (isSharper(fix, estimate)) estimate = fix
            return
        }
        recent.addLast(fix)
        trim(nowMs)
    }

    /**
     * The car has just parked, having been verifiably still since [stillSinceMs]. Fixes taken
     * before that moment may be of the road on the way in, and are not used.
     */
    fun park(nowMs: Long, stillSinceMs: Long) {
        trim(nowMs)
        estimate = recent
            .filter { it.takenAtMs in stillSinceMs..nowMs }
            // Sharpest first; of equally sharp fixes, the latest.
            .minWithOrNull(compareBy<ReminderFix> { it.accuracyMetres }.thenByDescending { it.takenAtMs })
        recent.clear()
        parked = true
    }

    /** The car is moving again (or the session ended): nothing known applies to the next stop. */
    fun unpark() {
        parked = false
        estimate = null
        recent.clear()
    }

    /** How many fixes are remembered; for tests and diagnostics. */
    val rememberedFixes: Int get() = recent.size

    private fun isSharper(fix: ReminderFix, current: ReminderFix?): Boolean =
        current == null || fix.accuracyMetres < current.accuracyMetres

    private fun trim(nowMs: Long) {
        val oldest = nowMs - tuning.maxRememberedMs
        while (recent.isNotEmpty() && recent.first().takenAtMs < oldest) recent.removeFirst()
        while (recent.size > tuning.maxRememberedFixes) recent.removeFirst()
    }
}
