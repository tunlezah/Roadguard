package io.github.tunlezah.roadguard.recording

/**
 * How long the clip being written may run, and how long it may go silent.
 *
 * An MP4 is only playable once it has been closed: its index is written at the end. Whatever is
 * in the clip still open when the phone dies -- a kill, a crash, a flat battery, a thermal
 * shutdown -- is lost unless start-up salvage can rescue it. The driver's segment length is a
 * choice about how footage is filed, and it stays exactly what they chose; these rules only ever
 * *shorten* the clip that is open at a moment when losing it would cost the most:
 *
 *  * right after an impact, so the seconds that matter are closed and on the disk within
 *    [EVENT_TAIL_MS] rather than up to a whole segment later;
 *  * while the thermal or power plan says sudden death is likely, so at most the plan's cap of
 *    footage is exposed at once.
 *
 * A target is never raised once a clip has started: a cap that lifts, or a later event, applies
 * to the next clip, so nothing here can make an open clip run longer than it was going to.
 *
 * Pure, so every rule and its edges are unit tested.
 */
object SegmentTargets {

    /**
     * How long after an impact the clip that holds it is closed.
     *
     * Long enough that the clip carries the immediate aftermath -- the vehicle coming to rest, the
     * first seconds after -- and the protection window's remainder is claimed from the clip that
     * follows, which the protection coordinator does by time overlap. Short enough that the
     * collision itself is on the disk, finalised, before most crashes could take the phone with it.
     * Reasoned, not instrumented.
     */
    const val EVENT_TAIL_MS = 10_000L

    /**
     * The least time between two early closes.
     *
     * A rough road, a speed bump taken hard or a run of potholes can each be accepted as an event.
     * Without a cooldown every one of them would cut the clip, and the recording would turn into a
     * string of ten-second fragments -- each with the small gap a rollover costs. One early close a
     * minute keeps the first impact safe and the loop intact; a later event in the same minute is
     * still protected, it just waits for the clip's ordinary end.
     */
    const val EARLY_CLOSE_COOLDOWN_MS = 60_000L

    /**
     * How long a recording that has already produced frames may then go without one.
     *
     * Frames arrive thirty times a second once a recording runs, so ten seconds of silence after
     * that is not a pause, it is a wedged pipeline; every second spent waiting is a second of the
     * drive not recorded.
     */
    const val STALL_AFTER_FRAMES_MS = 10_000L

    /**
     * How long a recording that has not yet produced a frame may wait for its first.
     *
     * A segment queued behind a rollover does not begin until its predecessor has finalised, and
     * finalising a large file on slow storage is the longest legitimate pause the loop has. This
     * keeps the margin the watchdog always had for exactly that wait.
     */
    const val STALL_BEFORE_FRAMES_MS = 15_000L

    /**
     * How often the watchdog looks for a stalled recording. Small next to the stall thresholds, so
     * a stall is caught within a couple of seconds of crossing one rather than up to a whole
     * interval later. The check itself is a few field reads.
     */
    const val WATCHDOG_INTERVAL_MS = 2_000L

    /**
     * The shortest cap a plan may impose. A plan can shorten clips, but never into fragments
     * shorter than an early rollover is otherwise allowed to make ([SegmentPlanner.MIN_SEGMENT_MS]):
     * a cap that small would spend more of the drive in rollover gaps than it could ever save.
     */
    const val MIN_PLAN_CAP_MS = SegmentPlanner.MIN_SEGMENT_MS

    /**
     * The target for a new segment: the driver's segment length, or the plan's cap when the plan
     * has one and it is shorter.
     *
     * @param settingSeconds the driver's segment length.
     * @param planCapSeconds the effective plan's `maxSegmentSeconds`; null for no cap.
     */
    fun forPlan(settingSeconds: Int, planCapSeconds: Int?): Long =
        clampedToPlan(settingSeconds * MS_PER_SECOND, planCapSeconds)

    /**
     * The target of a segment already running when a plan's cap appears or tightens. Only ever
     * lowers [targetMs]; a cap that loosens or disappears leaves it as it is.
     */
    fun clampedToPlan(targetMs: Long, planCapSeconds: Int?): Long {
        val capMs = planCapSeconds?.let { (it * MS_PER_SECOND).coerceAtLeast(MIN_PLAN_CAP_MS) } ?: return targetMs
        return minOf(targetMs, capMs)
    }

    /**
     * The target of the running segment once an impact has been accepted, or the driver has
     * protected by hand.
     *
     * @param targetMs the segment's current target.
     * @param recordedMs how much the segment has recorded so far.
     * @param lastEarlyCloseAtMs when an event last shortened a segment, on the same clock as
     *   [nowMs]; null if none has.
     * @return the new target: [targetMs] itself during the cooldown, otherwise the smaller of it and
     *   [recordedMs] plus [EVENT_TAIL_MS]. The caller counts an early close only when the result is
     *   smaller than [targetMs], so an event near a clip's natural end does not start a cooldown.
     */
    fun afterEvent(targetMs: Long, recordedMs: Long, lastEarlyCloseAtMs: Long?, nowMs: Long): Long {
        if (lastEarlyCloseAtMs != null && nowMs - lastEarlyCloseAtMs < EARLY_CLOSE_COOLDOWN_MS) return targetMs
        return minOf(targetMs, recordedMs.coerceAtLeast(0L) + EVENT_TAIL_MS)
    }

    /**
     * How long the watchdog lets a recording go without a sign of progress.
     *
     * @param hasProducedFrames whether the recording has reported a Start or a Status yet.
     */
    fun stallTimeoutMs(hasProducedFrames: Boolean): Long =
        if (hasProducedFrames) STALL_AFTER_FRAMES_MS else STALL_BEFORE_FRAMES_MS

    private const val MS_PER_SECOND = 1_000L
}
