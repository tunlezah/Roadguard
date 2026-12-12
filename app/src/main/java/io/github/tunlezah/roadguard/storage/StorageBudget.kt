package io.github.tunlezah.roadguard.storage

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Decides how much space the recording loop may use, and when it must delete.
 *
 * Pure arithmetic with no Android dependencies so the policy can be unit tested exhaustively
 * -- this is the code that stands between a dashcam and a phone with no free space left.
 *
 * ### The reserve
 *
 * Roadguard never spends the last of the device's storage. The reserve it keeps free must
 * cover Android itself, other apps, the app's own database and map data, temporary files and
 * general filesystem headroom. Two hard facts set the floor:
 *
 *  * CameraX's `Recorder` aborts a recording with `ERROR_INSUFFICIENT_STORAGE` once free
 *    space falls below **50 MiB**, so anything near that is already too late
 *    (`docs/research/camera-pipeline.md` §13); and
 *  * Android's own low-storage warning fires in the same neighbourhood as a few percent of
 *    the volume, and a device in that state behaves badly in ways unrelated to Roadguard.
 *
 * So the reserve is `max(1 GiB, 4% of volume)`, capped at 4 GiB so a large card is not
 * wasted. See `docs/storage.md`.
 */
object StorageBudget {

    /** Absolute minimum free space Roadguard will leave on the volume. */
    const val MIN_RESERVE_BYTES: Long = 1L * 1024 * 1024 * 1024

    /** Upper bound on the reserve, so a 512 GB card does not lose 20 GB to headroom. */
    const val MAX_RESERVE_BYTES: Long = 4L * 1024 * 1024 * 1024

    /** Fraction of the volume kept free, between the two bounds above. */
    const val RESERVE_FRACTION: Double = 0.04

    /** Below this much usable loop space, recording cannot be sustained meaningfully. */
    const val MIN_VIABLE_LOOP_BYTES: Long = 256L * 1024 * 1024

    /** Loop usage above this fraction of the effective budget starts trimming. */
    const val TRIM_TRIGGER_FRACTION: Double = 0.97

    /** Trimming frees down to this fraction, so it runs in batches instead of every segment. */
    const val TRIM_TARGET_FRACTION: Double = 0.90

    fun reserveFor(volumeTotalBytes: Long): Long =
        min(
            MAX_RESERVE_BYTES,
            max(MIN_RESERVE_BYTES, (volumeTotalBytes * RESERVE_FRACTION).roundToLong()),
        )

    /**
     * @param requestedBudgetBytes the user's chosen loop size.
     * @param loopUsedBytes bytes currently held by unprotected loop segments.
     * @param protectedBytes bytes held by protected segments (never auto-deleted).
     * @param mapBytes bytes held by offline map data.
     * @param freeBytes free space on the volume right now.
     * @param volumeTotalBytes total size of the volume.
     * @param measuredBytesPerSecond observed recording rate; 0 when nothing measured yet.
     */
    fun evaluate(
        requestedBudgetBytes: Long,
        loopUsedBytes: Long,
        protectedBytes: Long,
        mapBytes: Long,
        freeBytes: Long,
        volumeTotalBytes: Long,
        measuredBytesPerSecond: Double,
    ): StorageAssessment {
        val reserve = reserveFor(volumeTotalBytes)

        // Space the loop could occupy: what it already holds, plus what is free, less the
        // reserve. Protected footage and map data are already accounted for -- they are not
        // free, so they are excluded automatically.
        val ceiling = (loopUsedBytes + freeBytes - reserve).coerceAtLeast(0L)
        val effectiveBudget = min(requestedBudgetBytes, ceiling)
        val budgetLimitedByDevice = effectiveBudget < requestedBudgetBytes

        val trimTrigger = (effectiveBudget * TRIM_TRIGGER_FRACTION).roundToLong()
        val trimTarget = (effectiveBudget * TRIM_TARGET_FRACTION).roundToLong()
        val bytesToFree = if (loopUsedBytes > trimTrigger) {
            (loopUsedBytes - trimTarget).coerceAtLeast(0L)
        } else {
            0L
        }

        val state = when {
            effectiveBudget < MIN_VIABLE_LOOP_BYTES -> StorageState.Critical
            freeBytes < reserve -> StorageState.Critical
            budgetLimitedByDevice || freeBytes < reserve * 2 -> StorageState.Warning
            else -> StorageState.Ok
        }

        val rate = measuredBytesPerSecond.takeIf { it > 0.0 }
        return StorageAssessment(
            state = state,
            reserveBytes = reserve,
            effectiveBudgetBytes = effectiveBudget,
            requestedBudgetBytes = requestedBudgetBytes,
            budgetLimitedByDevice = budgetLimitedByDevice,
            loopUsedBytes = loopUsedBytes,
            protectedBytes = protectedBytes,
            mapBytes = mapBytes,
            freeBytes = freeBytes,
            volumeTotalBytes = volumeTotalBytes,
            bytesToFree = bytesToFree,
            measuredBytesPerSecond = measuredBytesPerSecond,
            // How much history the loop retains once it is full.
            loopCoverageSeconds = rate?.let { (effectiveBudget / it).roundToLong() },
            // How long until the loop starts deleting, from where it is now.
            headroomSeconds = rate?.let { ((effectiveBudget - loopUsedBytes).coerceAtLeast(0L) / it).roundToLong() },
        )
    }

    /**
     * Chooses which candidate segments to delete to free [bytesToFree].
     *
     * "Oldest" means first recorded, which is the order the index inserted the rows in -- not the
     * order of their start times. A start time is the wall clock at the moment the clip began,
     * and a phone's wall clock can jump backwards (a network time correction, a manual change, a
     * dead clock battery after a flat phone). Sorting by it would then put the clip recorded a
     * minute ago at the front of the queue and delete it first. So this function never sorts: it
     * keeps the order it is given, which the index query supplies by row id.
     *
     * @param candidates unprotected, complete segments **oldest first, in insertion order**.
     * @param keepNewest number of most recent candidates (the last ones in that order) to keep no
     *   matter what, so a pathological budget cannot delete the footage recorded seconds ago.
     * @return ids to delete, oldest first, and the total that would be freed.
     */
    fun planCleanup(
        candidates: List<CleanupCandidate>,
        bytesToFree: Long,
        keepNewest: Int = 2,
    ): CleanupPlan {
        if (bytesToFree <= 0L || candidates.isEmpty()) return CleanupPlan(emptyList(), 0L)
        val deletable = if (candidates.size > keepNewest) {
            candidates.subList(0, candidates.size - keepNewest)
        } else {
            emptyList()
        }
        val chosen = mutableListOf<Long>()
        var freed = 0L
        for (candidate in deletable) {
            if (freed >= bytesToFree) break
            chosen += candidate.id
            freed += candidate.sizeBytes
        }
        return CleanupPlan(chosen, freed)
    }

    // ── Quarantine ─────────────────────────────────────────────────────────────────────────
    //
    // Quarantine holds recordings that could not be verified after an interrupted session. It
    // used to keep them for ever, which on a phone that is often killed slowly turned into
    // gigabytes the loop could never reclaim. These rules give it a lifetime and a place in the
    // queue when space runs out -- behind every unprotected loop clip, never ahead of one.

    /**
     * How long a file stays in quarantine before it is deleted.
     *
     * Two weeks is long enough for a driver to notice that a drive went wrong and look for it,
     * and short enough that a phone killed every few days does not fill up with unplayable
     * files. Reasoned, not instrumented.
     */
    const val QUARANTINE_MAX_AGE_MS: Long = 14L * 24 * 60 * 60 * 1000

    /**
     * How often the age-out runs.
     *
     * The check lists a directory, which is cheap but not free, and storage is evaluated once per
     * segment; nothing about a two-week lifetime needs checking more than a few times a day.
     */
    const val QUARANTINE_CHECK_INTERVAL_MS: Long = 6L * 60 * 60 * 1000

    /**
     * True when the quarantine age-out should run now.
     *
     * Measured on a monotonic clock, so a wall clock that jumps cannot make it run on every
     * segment or never again. A monotonic reading below the last one means the phone restarted
     * in between, which is a reason to check, not to wait.
     */
    fun quarantineAgeOutDue(lastCheckElapsedMs: Long?, nowElapsedMs: Long): Boolean =
        lastCheckElapsedMs == null ||
            nowElapsedMs < lastCheckElapsedMs ||
            nowElapsedMs - lastCheckElapsedMs >= QUARANTINE_CHECK_INTERVAL_MS

    /**
     * Quarantined files old enough to delete.
     *
     * A file whose modification time is unknown (the filesystem reports zero) is kept: an
     * unknown age is not an old one. A time in the future -- the clock has since been set back --
     * makes the file young, which errs towards keeping it.
     */
    fun expiredQuarantine(files: List<QuarantinedFile>, nowEpochMs: Long): List<QuarantinedFile> =
        files.filter { it.modifiedEpochMs > 0L && nowEpochMs - it.modifiedEpochMs > QUARANTINE_MAX_AGE_MS }

    /**
     * The time a quarantined file's lifetime runs from: the later of its own modification time and
     * the time its quarantine marker recorded, if it has one.
     *
     * Quarantining restamps the file, but a volume can refuse that; the file then still carries
     * the clip's own time, which may be weeks old, and a marker holds the real quarantine time
     * instead. The later of the two is taken so that neither a refused restamp nor a marker left
     * over from an earlier file of the same name can make a file look older than it is.
     */
    fun quarantineHeldSince(fileModifiedEpochMs: Long, markerEpochMs: Long?): Long =
        max(fileModifiedEpochMs, markerEpochMs ?: 0L)

    /**
     * Whether automatic maintenance -- the age-out and the pressure trim -- must leave a
     * quarantined file alone.
     *
     * Protected footage is never deleted automatically, and a protected clip can end up in
     * quarantine when the phone died before it was finalised. But once salvage has rebuilt the
     * clip, a playable copy stands in the recordings folder under the clip's name and the
     * protection sidecar, named after the clip, protects that copy. The damaged original is then
     * no longer the only copy of protected footage, and keeping it for ever would let it hold its
     * space however full the volume became. So it is exempt only while it *is* the only copy.
     *
     * @param clipProtected a protection sidecar exists for the clip the file was quarantined from.
     * @param copyInRecordings a file of the clip's name exists in the recordings folder.
     */
    fun quarantineExemptFromAutoDeletion(clipProtected: Boolean, copyInRecordings: Boolean): Boolean =
        clipProtected && !copyInRecordings

    /**
     * Free space still missing after the loop has given up what it can, and that only deleting
     * something outside the loop could supply.
     *
     * Recording is refused when the assessment is [StorageState.Critical]: the loop's ceiling is
     * below [MIN_VIABLE_LOOP_BYTES], or free space is below the reserve. Deleting loop clips
     * cannot change the ceiling at all (every byte they free moves from "loop" to "free", and the
     * ceiling is the sum of the two), so a ceiling shortfall is the loop's to report and someone
     * else's to fix. A reserve shortfall is the loop's to fix, and only what is left of it after
     * [bytesFreedByClips] counts here.
     *
     * @param bytesFreedByClips what loop cleanup has freed, or is about to free, since
     *   [assessment] was measured. Before cleanup has run, pass [StorageAssessment.bytesToFree]:
     *   the loop is assumed to free what it planned, so nothing outside the loop is ever deleted
     *   in its place. After cleanup, pass what it really freed.
     * @return bytes to free from outside the loop, or 0.
     */
    fun quarantineShortfall(assessment: StorageAssessment, bytesFreedByClips: Long): Long {
        // A volume that could not be measured reads as zero bytes, total and free. That is a
        // failed measurement, not a full disk, and must never be a reason to delete anything.
        if (assessment.volumeTotalBytes <= 0L) return 0L
        // A budget below the viable minimum is refused whatever is freed; deleting would not help.
        if (assessment.requestedBudgetBytes < MIN_VIABLE_LOOP_BYTES) return 0L
        val ceiling = assessment.loopUsedBytes + assessment.freeBytes - assessment.reserveBytes
        val forCeiling = MIN_VIABLE_LOOP_BYTES - ceiling
        val forReserve = assessment.reserveBytes - (assessment.freeBytes + bytesFreedByClips.coerceAtLeast(0L))
        return max(forCeiling, forReserve).coerceAtLeast(0L)
    }

    /**
     * Chooses the quarantined files to delete to free [shortfallBytes], oldest first.
     *
     * All or nothing: when the whole quarantine could not cover the shortfall, recording is
     * refused anyway, and deleting the files would have bought nothing at their cost. Oldest is by
     * modification time (the files have no index rows, and their names are not ours to read
     * meaning into); ties go by name so the choice is stable.
     */
    fun quarantineToSacrifice(files: List<QuarantinedFile>, shortfallBytes: Long): List<QuarantinedFile> {
        if (shortfallBytes <= 0L || files.isEmpty()) return emptyList()
        if (files.sumOf { it.sizeBytes } < shortfallBytes) return emptyList()
        val chosen = mutableListOf<QuarantinedFile>()
        var freed = 0L
        for (file in files.sortedWith(compareBy<QuarantinedFile> { it.modifiedEpochMs }.thenBy { it.name })) {
            if (freed >= shortfallBytes) break
            chosen += file
            freed += file.sizeBytes
        }
        return chosen
    }
}

/**
 * A loop segment that may be deleted.
 *
 * [startedAtEpochMs] is carried for logging and display only; the cleanup order is the order the
 * candidates are listed in (see [StorageBudget.planCleanup]).
 */
data class CleanupCandidate(val id: Long, val sizeBytes: Long, val startedAtEpochMs: Long)

/** A file in the quarantine directory, as the age-out and pressure rules see it. */
data class QuarantinedFile(val name: String, val sizeBytes: Long, val modifiedEpochMs: Long)

data class CleanupPlan(val segmentIds: List<Long>, val bytesFreed: Long) {
    val isEmpty: Boolean get() = segmentIds.isEmpty()
}

enum class StorageState { Ok, Warning, Critical }

/** Everything the UI, the recorder and the diagnostics screen need to know about storage. */
data class StorageAssessment(
    val state: StorageState,
    val reserveBytes: Long,
    val effectiveBudgetBytes: Long,
    val requestedBudgetBytes: Long,
    /** True when the device has less room than the user asked Roadguard to use. */
    val budgetLimitedByDevice: Boolean,
    val loopUsedBytes: Long,
    val protectedBytes: Long,
    val mapBytes: Long,
    val freeBytes: Long,
    val volumeTotalBytes: Long,
    val bytesToFree: Long,
    val measuredBytesPerSecond: Double,
    /** Hours of history the full loop retains, or null before any measurement. */
    val loopCoverageSeconds: Long?,
    /** Seconds until loop deletion begins, or null before any measurement. */
    val headroomSeconds: Long?,
) {
    val loopUsedFraction: Float
        get() = if (effectiveBudgetBytes <= 0L) 1f
        else (loopUsedBytes.toDouble() / effectiveBudgetBytes).coerceIn(0.0, 1.0).toFloat()

    val needsCleanup: Boolean get() = bytesToFree > 0L
    val canRecord: Boolean get() = state != StorageState.Critical
}
