package io.github.tunlezah.roadguard.recording

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.github.tunlezah.roadguard.recording.SegmentTargets.EARLY_CLOSE_COOLDOWN_MS
import io.github.tunlezah.roadguard.recording.SegmentTargets.EVENT_TAIL_MS
import io.github.tunlezah.roadguard.recording.SegmentTargets.MIN_PLAN_CAP_MS
import io.github.tunlezah.roadguard.settings.SegmentLength
import org.junit.Test

/** The default segment length, three minutes. */
private const val THREE_MINUTES_MS = 180_000L

/**
 * Pins down [SegmentTargets]: how long the open clip may run, and how long it may go silent.
 *
 * The open clip is the one footage a sudden death loses, so these rules shorten it when losing it
 * would cost most -- after an impact, and while the thermal or power plan expects the phone to
 * die. Two failure modes matter and both are fixed here: a rule that *lengthens* a clip, which
 * would expose more than the driver's own setting does, and a rule that fires too often, which
 * would chop the drive into fragments with a rollover gap between each.
 */
class SegmentTargetsTest {

    // ---------------------------------------------------------------- a new segment's target

    @Test
    fun `with no plan cap a segment runs for the driver's setting`() {
        for (length in SegmentLength.entries) {
            assertWithMessage(length.name)
                .that(SegmentTargets.forPlan(length.seconds, planCapSeconds = null))
                .isEqualTo(length.seconds * 1_000L)
        }
    }

    @Test
    fun `a plan cap shorter than the setting shortens the segment`() {
        assertThat(SegmentTargets.forPlan(settingSeconds = 180, planCapSeconds = 60)).isEqualTo(60_000L)
        assertThat(SegmentTargets.forPlan(settingSeconds = 600, planCapSeconds = 60)).isEqualTo(60_000L)
    }

    @Test
    fun `a plan cap never lengthens a segment past the setting`() {
        assertThat(SegmentTargets.forPlan(settingSeconds = 60, planCapSeconds = 300)).isEqualTo(60_000L)
        assertThat(SegmentTargets.forPlan(settingSeconds = 60, planCapSeconds = 60)).isEqualTo(60_000L)
    }

    @Test
    fun `a plan cap cannot shrink a segment below the planner's minimum`() {
        assertThat(SegmentTargets.forPlan(settingSeconds = 180, planCapSeconds = 5)).isEqualTo(MIN_PLAN_CAP_MS)
        assertThat(SegmentTargets.forPlan(settingSeconds = 180, planCapSeconds = 0)).isEqualTo(MIN_PLAN_CAP_MS)
        assertThat(SegmentTargets.forPlan(settingSeconds = 180, planCapSeconds = -30)).isEqualTo(MIN_PLAN_CAP_MS)
        assertThat(MIN_PLAN_CAP_MS).isEqualTo(SegmentPlanner.MIN_SEGMENT_MS)
    }

    // ---------------------------------------------------------------- a cap arriving mid-segment

    @Test
    fun `a cap that appears mid-segment clamps the running target at once`() {
        assertThat(SegmentTargets.clampedToPlan(THREE_MINUTES_MS, planCapSeconds = 60)).isEqualTo(60_000L)
    }

    @Test
    fun `no cap leaves the running target alone`() {
        assertThat(SegmentTargets.clampedToPlan(THREE_MINUTES_MS, planCapSeconds = null)).isEqualTo(THREE_MINUTES_MS)
    }

    @Test
    fun `a cap that loosens or lifts never raises the running target`() {
        // Already clamped to a minute; the cap then relaxes to five, or goes away.
        assertThat(SegmentTargets.clampedToPlan(60_000L, planCapSeconds = 300)).isEqualTo(60_000L)
        assertThat(SegmentTargets.clampedToPlan(60_000L, planCapSeconds = null)).isEqualTo(60_000L)
    }

    @Test
    fun `a cap does not undo an earlier, shorter early close`() {
        assertThat(SegmentTargets.clampedToPlan(25_000L, planCapSeconds = 60)).isEqualTo(25_000L)
    }

    // ---------------------------------------------------------------- closing early after an event

    @Test
    fun `an event closes the clip ten seconds after what it has recorded`() {
        val target = SegmentTargets.afterEvent(
            targetMs = THREE_MINUTES_MS,
            recordedMs = 42_000L,
            lastEarlyCloseAtMs = null,
            nowMs = 1_000_000L,
        )
        assertThat(target).isEqualTo(42_000L + EVENT_TAIL_MS)
        assertThat(EVENT_TAIL_MS).isEqualTo(10_000L)
    }

    @Test
    fun `an event at the very start of a clip still leaves it its ten-second tail`() {
        assertThat(SegmentTargets.afterEvent(THREE_MINUTES_MS, recordedMs = 0L, lastEarlyCloseAtMs = null, nowMs = 0L))
            .isEqualTo(EVENT_TAIL_MS)
        // A recording that has not reported yet is never treated as having negative footage.
        assertThat(SegmentTargets.afterEvent(THREE_MINUTES_MS, recordedMs = -5L, lastEarlyCloseAtMs = null, nowMs = 0L))
            .isEqualTo(EVENT_TAIL_MS)
    }

    @Test
    fun `an event near the clip's natural end leaves the target as it is`() {
        // 175 s into a 180 s clip: recorded + 10 s would be later than the clip ends anyway.
        assertThat(SegmentTargets.afterEvent(THREE_MINUTES_MS, recordedMs = 175_000L, lastEarlyCloseAtMs = null, nowMs = 0L))
            .isEqualTo(THREE_MINUTES_MS)
        // Exactly at the boundary: no change either.
        assertThat(SegmentTargets.afterEvent(THREE_MINUTES_MS, recordedMs = 170_000L, lastEarlyCloseAtMs = null, nowMs = 0L))
            .isEqualTo(THREE_MINUTES_MS)
    }

    @Test
    fun `within the cooldown a second event does not cut the clip again`() {
        val firstAt = 500_000L
        for (later in listOf(0L, 1L, 30_000L, EARLY_CLOSE_COOLDOWN_MS - 1)) {
            assertWithMessage("$later ms after the first early close")
                .that(SegmentTargets.afterEvent(THREE_MINUTES_MS, 30_000L, lastEarlyCloseAtMs = firstAt, nowMs = firstAt + later))
                .isEqualTo(THREE_MINUTES_MS)
        }
    }

    @Test
    fun `once the cooldown has passed an event closes early again`() {
        val firstAt = 500_000L
        assertThat(
            SegmentTargets.afterEvent(THREE_MINUTES_MS, 30_000L, lastEarlyCloseAtMs = firstAt, nowMs = firstAt + EARLY_CLOSE_COOLDOWN_MS),
        ).isEqualTo(30_000L + EVENT_TAIL_MS)
        assertThat(EARLY_CLOSE_COOLDOWN_MS).isEqualTo(60_000L)
    }

    @Test
    fun `a rough road cannot chop a drive into more than one early close a minute`() {
        // An accepted event every two seconds for ten minutes, the clip restarting at each early
        // close. Count the closes the way the controller does: only a target that actually dropped.
        var lastEarlyCloseAt: Long? = null
        var clipStartedAt = 0L
        var target = THREE_MINUTES_MS
        var earlyCloses = 0
        var now = 0L
        while (now < 600_000L) {
            if (now - clipStartedAt >= target) {
                clipStartedAt = now
                target = THREE_MINUTES_MS
            }
            val next = SegmentTargets.afterEvent(target, now - clipStartedAt, lastEarlyCloseAt, now)
            if (next < target) {
                earlyCloses++
                lastEarlyCloseAt = now
                target = next
            }
            now += 2_000L
        }
        assertThat(earlyCloses).isAtMost(10)
        assertThat(earlyCloses).isAtLeast(9)
    }

    @Test
    fun `no rule ever raises a target`() {
        val targets = listOf(10_000L, 20_000L, 59_000L, 60_000L, 180_000L, 600_000L)
        val recorded = listOf(0L, 5_000L, 50_000L, 170_000L, 599_000L)
        val caps = listOf(null, 0, 20, 60, 180, 900)
        val lastCloses = listOf(null, 0L, 990_000L)
        for (target in targets) {
            for (cap in caps) {
                assertWithMessage("clamp $target to $cap")
                    .that(SegmentTargets.clampedToPlan(target, cap)).isAtMost(target)
            }
            for (done in recorded) {
                for (last in lastCloses) {
                    assertWithMessage("event at $done of $target, last close $last")
                        .that(SegmentTargets.afterEvent(target, done, last, 1_000_000L)).isAtMost(target)
                }
            }
        }
    }

    // ---------------------------------------------------------------- the stall watchdog

    @Test
    fun `a recording that has produced frames is a stall after ten seconds of silence`() {
        assertThat(SegmentTargets.stallTimeoutMs(hasProducedFrames = true)).isEqualTo(10_000L)
    }

    @Test
    fun `a recording still waiting for its predecessor keeps the old fifteen seconds`() {
        assertThat(SegmentTargets.stallTimeoutMs(hasProducedFrames = false)).isEqualTo(15_000L)
    }

    @Test
    fun `the watchdog looks every two seconds, well inside either threshold`() {
        assertThat(SegmentTargets.WATCHDOG_INTERVAL_MS).isEqualTo(2_000L)
        // A stall is noticed at most one interval after crossing its threshold.
        assertThat(SegmentTargets.WATCHDOG_INTERVAL_MS).isLessThan(SegmentTargets.stallTimeoutMs(true))
    }
}
