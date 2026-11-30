package io.github.tunlezah.roadguard.reminder

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.location.FixQuality
import io.github.tunlezah.roadguard.location.LocationState
import org.junit.Test

/**
 * When the location reminder plays, decided by [LocationReminderEngine] on a fake clock.
 *
 * The rule under test is the one the feature exists for: **parked** (Roadguard's own parking
 * verdict, fed in) **and** the parked position inside an **enabled** place. Each scenario drives
 * the engine the way the monitor does -- fixes once a second while recording, the parking
 * transition, then reviews -- so the tests read as drives.
 */
class LocationReminderEngineTest {

    private val home = ReminderLocation(id = 1, name = "Home", latitude = -35.2809, longitude = 149.1300, radiusMetres = 100)
    private val work = ReminderLocation(id = 2, name = "Work", latitude = -35.2400, longitude = 149.0600, radiusMetres = 150)

    private val epochBase = 1_790_000_000_000L
    private var now = 1_000_000L

    private fun epoch() = epochBase + now

    private fun advance(ms: Long) {
        now += ms
    }

    private fun near(place: ReminderLocation, metres: Double, bearing: Double = 45.0) =
        ReminderGeometry.destination(place.latitude, place.longitude, bearing, metres)

    private fun state(
        position: Pair<Double, Double>,
        accuracy: Float? = 8f,
        speed: Float? = 0f,
        ageMs: Long = 0L,
    ) = LocationState(
        quality = FixQuality.Good,
        latitude = position.first,
        longitude = position.second,
        accuracyMetres = accuracy,
        speedMetresPerSecond = speed,
        fixEpochMs = epoch() - ageMs,
        permissionGranted = true,
    )

    private fun engine(vararg places: ReminderLocation, intervalMs: Long = 60_000L) =
        LocationReminderEngine().apply {
            onSettings(enabled = true, intervalMs = intervalMs)
            onLocations(places.toList())
        }

    private fun LocationReminderEngine.fix(position: Pair<Double, Double>, accuracy: Float? = 8f, speed: Float? = 0f) =
        onLocation(state(position, accuracy, speed), now, epoch())

    /** Fixes once a second at [position] for [forMs], as GPS delivers them while recording. */
    private fun LocationReminderEngine.sit(position: Pair<Double, Double>, forMs: Long = STILL_MS, accuracy: Float = 8f) {
        var elapsed = 0L
        while (elapsed < forMs) {
            fix(position, accuracy)
            advance(1_000)
            elapsed += 1_000
        }
    }

    /** Roadguard parks, having seen the car still for the configured ten minutes. */
    private fun LocationReminderEngine.park(): ReminderDecision {
        onParked(parked = true, nowMs = now, stillForAtLeastMs = STILL_MS)
        return review(now)
    }

    private fun LocationReminderEngine.drive(): ReminderDecision {
        onParked(parked = false, nowMs = now, stillForAtLeastMs = STILL_MS)
        return review(now)
    }

    // ── Which fixes count ─────────────────────────────────────────────────────────────

    @Test
    fun `a sharp, live, stationary fix is accepted`() {
        assertThat(engine(home).fix(near(home, 10.0))).isEqualTo(FixVerdict.Accepted)
    }

    @Test
    fun `a fix vaguer than the parking detector's own limit is ignored, and one exactly at it is not`() {
        val engine = engine(home)
        assertThat(engine.onLocation(state(near(home, 10.0), accuracy = 30.5f), now, epoch())).isEqualTo(FixVerdict.TooVague)
        advance(1_000)
        assertThat(engine.onLocation(state(near(home, 10.0), accuracy = 30f), now, epoch())).isEqualTo(FixVerdict.Accepted)
    }

    @Test
    fun `a fix with no accuracy, or no position, is ignored`() {
        val engine = engine(home)
        assertThat(engine.onLocation(state(near(home, 10.0), accuracy = null), now, epoch())).isEqualTo(FixVerdict.NoAccuracy)
        assertThat(engine.onLocation(LocationState(), now, epoch())).isEqualTo(FixVerdict.NoPosition)
    }

    @Test
    fun `a cached fix that was already stale when it arrived is ignored`() {
        // Android's "last known location", handed over when the receiver starts, may be hours old.
        val engine = engine(home)
        assertThat(engine.onLocation(state(near(home, 10.0), ageMs = 31_000), now, epoch())).isEqualTo(FixVerdict.Stale)
        advance(1_000)
        assertThat(engine.onLocation(state(near(home, 10.0), ageMs = 5_000), now, epoch())).isEqualTo(FixVerdict.Accepted)
    }

    @Test
    fun `a fix stamped slightly in the future, from a phone clock behind GPS time, is still live`() {
        assertThat(engine(home).onLocation(state(near(home, 10.0), ageMs = -4_000), now, epoch())).isEqualTo(FixVerdict.Accepted)
    }

    @Test
    fun `a fix that shows the car moving is not a fix of where it parked`() {
        assertThat(engine(home).fix(near(home, 10.0), speed = 3f)).isEqualTo(FixVerdict.Moving)
    }

    @Test
    fun `the same fix re-published is counted once`() {
        val engine = engine(home)
        val update = state(near(home, 10.0))
        assertThat(engine.onLocation(update, now, epoch())).isEqualTo(FixVerdict.Accepted)
        assertThat(engine.onLocation(update.copy(ageMillis = 900), now + 900, epoch() + 900)).isEqualTo(FixVerdict.Duplicate)
    }

    // ── Both conditions ───────────────────────────────────────────────────────────────

    @Test
    fun `driving through a place, or waiting at lights inside it, never plays a reminder`() {
        val engine = engine(home)
        // Ten minutes of fixes inside Home, but Roadguard has not parked.
        engine.sit(near(home, 20.0), forMs = 15 * 60_000L)
        val decision = engine.review(now)
        assertThat(decision.chime).isFalse()
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotParked))
    }

    @Test
    fun `parked outside every place plays nothing`() {
        val engine = engine(home, work)
        engine.sit(near(home, 400.0))
        assertThat(engine.park().chime).isFalse()
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
    }

    @Test
    fun `parked inside an enabled place plays at once, naming the place`() {
        val engine = engine(home, work)
        engine.sit(near(home, 30.0))
        val decision = engine.park()
        assertThat(decision.chime).isTrue()
        val status = engine.status as ReminderStatus.Reminding
        assertThat(status.match.location).isEqualTo(home)
        assertThat(status.match.distanceMetres).isWithin(1.0).of(30.0)
    }

    @Test
    fun `parked inside a disabled place plays nothing`() {
        val engine = engine(home.copy(enabled = false))
        engine.sit(near(home, 30.0))
        assertThat(engine.park().chime).isFalse()
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
    }

    @Test
    fun `parked exactly on the edge counts as inside`() {
        // Accuracy and edge chosen so the parked fix sits on the boundary to within a millimetre.
        val edge = home.copy(radiusMetres = 50)
        val engine = engine(edge)
        engine.sit(ReminderGeometry.destination(edge.latitude, edge.longitude, 0.0, 49.9995))
        assertThat(engine.park().chime).isTrue()
    }

    @Test
    fun `with no reminder places at all, parking plays nothing`() {
        val engine = engine()
        engine.sit(near(home, 10.0))
        assertThat(engine.park().chime).isFalse()
    }

    // ── Moving off, and parking again ─────────────────────────────────────────────────

    @Test
    fun `the vehicle moving off ends the reminder at once`() {
        val engine = engine(home)
        engine.sit(near(home, 30.0))
        assertThat(engine.park().chime).isTrue()
        advance(5_000)
        val decision = engine.drive()
        assertThat(decision).isEqualTo(ReminderDecision(chime = false, nextReviewAtMs = null))
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotParked))
        // And nothing more while driving, however long.
        advance(10 * 60_000L)
        assertThat(engine.review(now).chime).isFalse()
    }

    @Test
    fun `parking again re-arms the reminder, even after it was silenced`() {
        val engine = engine(home)
        engine.sit(near(home, 30.0))
        engine.park()
        engine.silence()
        assertThat(engine.review(now).chime).isFalse()
        engine.drive()
        // Round the block and back into the driveway.
        engine.sit(near(home, 25.0))
        assertThat(engine.park().chime).isTrue()
        assertThat(engine.episode).isEqualTo(2)
    }

    @Test
    fun `moving away and parking at another place is a new episode, chiming at once`() {
        val engine = engine(home, work)
        engine.sit(near(home, 30.0))
        assertThat(engine.park().chime).isTrue()
        advance(20_000)
        engine.drive()
        // Less than an interval later, parked at Work.
        engine.sit(near(work, 40.0), forMs = STILL_MS)
        assertThat(engine.park().chime).isTrue()
        assertThat((engine.status as ReminderStatus.Reminding).match.location).isEqualTo(work)
    }

    @Test
    fun `a sharp fix from before the car stopped does not decide where it parked`() {
        // A crisp fix inside Home on the way past, then ten minutes still around the corner.
        val engine = engine(home)
        engine.fix(near(home, 10.0), accuracy = 3f)
        advance(60_000)
        engine.sit(near(home, 250.0), accuracy = 9f)
        assertThat(engine.park().chime).isFalse()
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
    }

    // ── GPS released, GPS unavailable ─────────────────────────────────────────────────

    @Test
    fun `with GNSS released after parking, the last reliable fix keeps the reminder going`() {
        val engine = engine(home)
        engine.sit(near(home, 30.0))
        assertThat(engine.park().chime).isTrue()
        // No fixes at all from here: parking let GNSS go.
        advance(60_000)
        assertThat(engine.review(now).chime).isTrue()
        advance(60_000)
        assertThat(engine.review(now).chime).isTrue()
    }

    @Test
    fun `parked with no fix at all plays nothing, until a reliable fix arrives`() {
        val engine = engine(home)
        advance(STILL_MS) // an underground car park: ten minutes still, no GNSS
        assertThat(engine.park().chime).isFalse()
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NoReliableFix))
        // The driver opens the app on screen, which runs GNSS for the map.
        advance(30_000)
        engine.fix(near(home, 20.0), accuracy = 12f)
        assertThat(engine.review(now).chime).isTrue()
    }

    @Test
    fun `parked with only vague fixes plays nothing`() {
        val engine = engine(home)
        engine.sit(near(home, 5.0), accuracy = 45f)
        assertThat(engine.park().chime).isFalse()
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NoReliableFix))
    }

    @Test
    fun `a stale cached fix arriving while parked is ignored`() {
        val engine = engine(home)
        advance(STILL_MS)
        engine.park()
        assertThat(engine.onLocation(state(near(home, 5.0), ageMs = 3_600_000), now, epoch())).isEqualTo(FixVerdict.Stale)
        assertThat(engine.review(now).chime).isFalse()
    }

    @Test
    fun `the sharpest fix of the still period is the parked position`() {
        val engine = engine(home)
        engine.sit(near(home, 140.0), forMs = 5 * 60_000L, accuracy = 25f)
        engine.fix(near(home, 30.0), accuracy = 4f)
        advance(1_000)
        engine.sit(near(home, 140.0), forMs = 5 * 60_000L, accuracy = 25f)
        assertThat(engine.park().chime).isTrue()
        assertThat(engine.parkedFix?.accuracyMetres).isEqualTo(4f)
    }

    // ── Drift and hysteresis ──────────────────────────────────────────────────────────

    @Test
    fun `drift while parked cannot move the position unless a sharper fix arrives`() {
        val engine = engine(home)
        engine.sit(near(home, 60.0), accuracy = 6f)
        assertThat(engine.park().chime).isTrue()
        // The map on screen keeps GNSS running, and the receiver wanders out of the circle at
        // the same or worse accuracy. None of it moves the parked position.
        repeat(120) {
            advance(1_000)
            engine.fix(near(home, 130.0 + it % 7, bearing = (it * 37 % 360).toDouble()), accuracy = 6f + it % 5)
            assertThat(engine.review(now).nextReviewAtMs).isNotNull()
        }
        assertThat(engine.status).isInstanceOf(ReminderStatus.Reminding::class.java)
    }

    @Test
    fun `once matched, a sharper fix just outside the edge keeps the place, within the margin`() {
        val engine = engine(home)
        engine.sit(near(home, 95.0), accuracy = 10f)
        assertThat(engine.park().chime).isTrue()
        advance(1_000)
        engine.fix(near(home, 112.0), accuracy = 5f)
        engine.review(now)
        assertThat(engine.status).isInstanceOf(ReminderStatus.Reminding::class.java)
        // Beyond radius + margin (100 + 20 m), a still sharper fix does end it.
        advance(1_000)
        engine.fix(near(home, 125.0), accuracy = 3f)
        engine.review(now)
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
    }

    @Test
    fun `the margin is never smaller than the fix's own accuracy`() {
        val match = LocationReminderEngine.select(
            fix = fixAt(near(home, 99.0), accuracy = 28f),
            locations = listOf(home),
            current = null,
        )
        val kept = LocationReminderEngine.select(
            fix = fixAt(near(home, 126.0), accuracy = 27f),
            locations = listOf(home),
            current = match,
        )
        assertThat(kept?.location).isEqualTo(home)
    }

    @Test
    fun `entering needs the position inside the radius itself, with no margin`() {
        assertThat(LocationReminderEngine.select(fixAt(near(home, 101.0), 5f), listOf(home), current = null)).isNull()
        assertThat(LocationReminderEngine.select(fixAt(near(home, 99.0), 5f), listOf(home), current = null)).isNotNull()
    }

    // ── Overlapping places ────────────────────────────────────────────────────────────

    private val neighbour = ReminderLocation(id = 3, name = "Neighbour", latitude = 0.0, longitude = 0.0, radiusMetres = 150)
        .let { place ->
            val (latitude, longitude) = ReminderGeometry.destination(home.latitude, home.longitude, 90.0, 120.0)
            place.copy(latitude = latitude, longitude = longitude)
        }

    @Test
    fun `overlapping places pick the closest centre`() {
        val nearHome = ReminderGeometry.destination(home.latitude, home.longitude, 90.0, 40.0)
        val nearNeighbour = ReminderGeometry.destination(home.latitude, home.longitude, 90.0, 90.0)
        val places = listOf(neighbour, home.copy(radiusMetres = 150))
        assertThat(LocationReminderEngine.select(fixAt(nearHome, 5f), places, null)?.location?.id).isEqualTo(home.id)
        assertThat(LocationReminderEngine.select(fixAt(nearNeighbour, 5f), places, null)?.location?.id).isEqualTo(neighbour.id)
    }

    @Test
    fun `equidistant overlapping places pick the lower id, whatever the list order`() {
        // Two places with the same centre: an exact tie, whatever the floating point does.
        val twin = home.copy(id = 9, name = "Twin")
        val parked = near(home, 30.0)
        val places = listOf(twin, home)
        val forward = LocationReminderEngine.select(fixAt(parked, 5f), places, null)
        val backward = LocationReminderEngine.select(fixAt(parked, 5f), places.reversed(), null)
        assertThat(forward?.location?.id).isEqualTo(home.id)
        assertThat(backward?.location?.id).isEqualTo(home.id)
    }

    @Test
    fun `overlapping places still give one chime per interval`() {
        val engine = engine(home.copy(radiusMetres = 200), neighbour.copy(radiusMetres = 200))
        engine.sit(ReminderGeometry.destination(home.latitude, home.longitude, 90.0, 60.0))
        val chimes = mutableListOf<Long>()
        if (engine.park().chime) chimes += now
        repeat(300) {
            advance(1_000)
            if (engine.review(now).chime) chimes += now
        }
        assertThat(chimes).hasSize(6) // at 0, 60, 120, 180, 240 and 300 s
        chimes.zipWithNext { a, b -> assertThat(b - a).isEqualTo(60_000L) }
    }

    @Test
    fun `a sharper fix nearer an overlapping place neither switches the place nor chimes again early`() {
        val engine = engine(home.copy(radiusMetres = 200), neighbour.copy(radiusMetres = 200))
        engine.sit(ReminderGeometry.destination(home.latitude, home.longitude, 90.0, 20.0), accuracy = 15f)
        assertThat(engine.park().chime).isTrue()
        advance(10_000)
        // The car was really nearer the neighbour's centre, but still inside both circles.
        engine.fix(ReminderGeometry.destination(home.latitude, home.longitude, 90.0, 110.0), accuracy = 3f)
        assertThat(engine.review(now).chime).isFalse()
        // Still inside Home's circle, so Home is kept: the name on the notification does not flicker.
        assertThat((engine.status as ReminderStatus.Reminding).match.location.id).isEqualTo(home.id)
    }

    // ── Interval, silence, switches ───────────────────────────────────────────────────

    @Test
    fun `the reminder repeats exactly at the configured interval`() {
        val engine = engine(home, intervalMs = 30_000)
        engine.sit(near(home, 10.0))
        val parkedAt = now
        assertThat(engine.park()).isEqualTo(ReminderDecision(chime = true, nextReviewAtMs = parkedAt + 30_000))
        advance(29_999)
        assertThat(engine.review(now).chime).isFalse()
        advance(1)
        assertThat(engine.review(now)).isEqualTo(ReminderDecision(chime = true, nextReviewAtMs = parkedAt + 60_000))
    }

    @Test
    fun `changing the interval while reminding moves the next chime`() {
        val engine = engine(home, intervalMs = 120_000)
        engine.sit(near(home, 10.0))
        val parkedAt = now
        engine.park()
        advance(40_000)
        engine.onSettings(enabled = true, intervalMs = 30_000)
        // Already past the new interval: due now.
        assertThat(engine.review(now)).isEqualTo(ReminderDecision(chime = true, nextReviewAtMs = parkedAt + 40_000 + 30_000))
    }

    @Test
    fun `an absurdly short interval is held to the minimum`() {
        val engine = engine(home, intervalMs = 1)
        engine.sit(near(home, 10.0))
        assertThat(engine.park().nextReviewAtMs).isEqualTo(now + LocationReminderEngine.MIN_INTERVAL_MS)
    }

    @Test
    fun `silencing stops the reminder for the rest of this stop`() {
        val engine = engine(home)
        engine.sit(near(home, 10.0))
        engine.park()
        assertThat(engine.silence()).isTrue()
        assertThat(engine.review(now)).isEqualTo(ReminderDecision(chime = false, nextReviewAtMs = null))
        assertThat((engine.status as ReminderStatus.Silenced).match.location).isEqualTo(home)
        advance(30 * 60_000L)
        assertThat(engine.review(now).chime).isFalse()
    }

    @Test
    fun `silencing while not parked does nothing to the next stop`() {
        val engine = engine(home)
        assertThat(engine.silence()).isFalse()
        engine.sit(near(home, 10.0))
        assertThat(engine.park().chime).isTrue()
    }

    @Test
    fun `switching reminders off stops them at once, and on again resumes at the next interval`() {
        val engine = engine(home)
        engine.sit(near(home, 10.0))
        val parkedAt = now
        engine.park()
        advance(10_000)
        engine.onSettings(enabled = false, intervalMs = 60_000)
        assertThat(engine.review(now)).isEqualTo(ReminderDecision(chime = false, nextReviewAtMs = null))
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.Off))
        advance(10_000)
        engine.onSettings(enabled = true, intervalMs = 60_000)
        // No duplicate: the last chime was 20 s ago.
        assertThat(engine.review(now)).isEqualTo(ReminderDecision(chime = false, nextReviewAtMs = parkedAt + 60_000))
    }

    @Test
    fun `switching reminders off before parking means nothing plays there`() {
        val engine = engine(home)
        engine.onSettings(enabled = false, intervalMs = 60_000)
        engine.sit(near(home, 10.0))
        assertThat(engine.park().chime).isFalse()
    }

    @Test
    fun `deleting the place while reminding ends the reminder`() {
        val engine = engine(home, work)
        engine.sit(near(home, 10.0))
        engine.park()
        engine.onLocations(listOf(work))
        assertThat(engine.review(now)).isEqualTo(ReminderDecision(chime = false, nextReviewAtMs = null))
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
    }

    @Test
    fun `disabling the place while reminding ends the reminder`() {
        val engine = engine(home)
        engine.sit(near(home, 10.0))
        engine.park()
        engine.onLocations(listOf(home.copy(enabled = false)))
        assertThat(engine.review(now).chime).isFalse()
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
    }

    @Test
    fun `adding a place while parked inside it starts the reminder`() {
        val engine = engine()
        engine.sit(near(home, 10.0))
        assertThat(engine.park().chime).isFalse()
        engine.onLocations(listOf(home))
        assertThat(engine.review(now).chime).isTrue()
    }

    @Test
    fun `moving a place away while parked ends its reminder`() {
        val engine = engine(home)
        engine.sit(near(home, 10.0))
        engine.park()
        engine.onLocations(listOf(home.copy(latitude = home.latitude + 0.01)))
        engine.review(now)
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotAtAPlace))
    }

    @Test
    fun `reset forgets the episode and everything learned`() {
        val engine = engine(home)
        engine.sit(near(home, 10.0))
        engine.park()
        engine.reset()
        assertThat(engine.status).isEqualTo(ReminderStatus.Idle(ReminderIdleReason.NotParked))
        assertThat(engine.parkedFix).isNull()
        assertThat(engine.review(now).chime).isFalse()
    }

    private fun fixAt(position: Pair<Double, Double>, accuracy: Float) =
        ReminderFix(position.first, position.second, accuracy, takenAtMs = now)

    private companion object {
        /** The default "pause after": ten minutes still before Roadguard parks. */
        const val STILL_MS = 10 * 60_000L
    }
}
