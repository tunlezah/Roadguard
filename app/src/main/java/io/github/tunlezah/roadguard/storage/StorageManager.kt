package io.github.tunlezah.roadguard.storage

import android.content.Context
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import io.github.tunlezah.roadguard.data.SegmentDao
import io.github.tunlezah.roadguard.data.SegmentEntity
import io.github.tunlezah.roadguard.data.TripDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns the recording directory: how much space is used, what may be deleted, and what to do
 * when things have gone wrong.
 *
 * The policy lives in [StorageBudget], which is pure and tested; this class is the thin
 * Android-facing part that measures the volume, asks the index for its sums, and carries out
 * the plan.
 */
class StorageManager(
    private val context: Context,
    private val segments: SegmentDao,
    private val trips: TripDao,
    /**
     * Where to start. Production leaves this null and uses the primary volume until the persisted
     * choice is applied by [useVolume]; tests hand in a folder of their own.
     */
    initialLayout: StorageLayout? = null,
    /** Wall clock, for the age of quarantined files. A parameter so tests can move it. */
    private val wallClock: () -> Long = System::currentTimeMillis,
    /** Monotonic clock, for how often the quarantine age-out runs. */
    private val elapsedClock: () -> Long = SystemClock::elapsedRealtime,
    /**
     * Sets a file's modification time and says whether the volume allowed it. A parameter so
     * tests can play a volume that refuses, which is what [quarantine]'s marker is for.
     */
    private val setModifiedTime: (File, Long) -> Boolean = { file, epochMs -> file.setLastModified(epochMs) },
    /**
     * Held by [pruneEmptyTrips] and by a recording opening its trip; see [withTripLock]. A
     * parameter so tests can see a second caller arrive while it is held.
     */
    private val tripLock: Mutex = Mutex(),
) {
    private val _assessment = MutableStateFlow<StorageAssessment?>(null)
    val assessment: StateFlow<StorageAssessment?> = _assessment.asStateFlow()

    /**
     * The trip being recorded right now, or null.
     *
     * Set by [io.github.tunlezah.roadguard.trip.TripRepository] when a recording opens a trip. It
     * lives here because this is where trips are pruned: a trip that has just been opened has no
     * clips for a moment, and that moment must not look like an empty trip to be deleted.
     */
    @Volatile
    var activeTripId: Long? = null

    /**
     * Runs [block] while no empty trip can be pruned.
     *
     * Opening a trip reads or inserts its row and only then sets [activeTripId]. In between, the
     * trip is neither active nor owning a clip, and a prune in that moment -- the start-up salvage
     * runs while a recording starts, and the loop prunes as it deletes -- would delete it and its
     * track, leaving the recorder with a trip that has no row. Both hold this lock, so a prune
     * sees the trip either before it was opened or once it is active.
     *
     * Not re-entrant: [block] must not call [pruneEmptyTrips] or this function.
     */
    suspend fun <T> withTripLock(block: suspend () -> T): T = tripLock.withLock { block() }

    @Volatile
    var layout: StorageLayout = initialLayout ?: StorageLayout.forVolume(context, null)
        private set

    private val _layoutGeneration = MutableStateFlow(0)

    /**
     * Bumped whenever [useVolume] changes where files resolve to, so anything that has already
     * turned index rows into paths (the gallery, above all) knows to resolve them again. Without
     * it, a list built before the persisted volume was applied keeps reporting every file as
     * missing until something else happens to rebuild it.
     */
    val layoutGeneration: StateFlow<Int> = _layoutGeneration.asStateFlow()

    /**
     * True when the volume the user chose was not mounted at the last [useVolume], and [layout]
     * is the primary-volume fallback. The reconciler must not judge rows against the fallback:
     * every file on the chosen card would look deleted.
     */
    @Volatile
    var requestedVolumeMissing: Boolean = false
        private set

    /**
     * Names of the segment and track files this process has created.
     *
     * Start-up reconciliation repairs what the *previous* run left behind. It must never judge a
     * file this run is still writing: an MP4 has no index until it is finalised, so an in-progress
     * segment looks exactly like a truncated one and would be quarantined out from under the
     * recorder, and a new track looks like an orphan and would be deleted. The recorder normally
     * waits for reconciliation before it writes anything; this set is what keeps the two apart if
     * that wait ever times out.
     */
    private val createdThisProcess: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    /** True when [fileName] was created by this process rather than inherited from an earlier run. */
    fun isFromThisProcess(fileName: String): Boolean = fileName in createdThisProcess

    /**
     * Segment files the recorder is writing right now: created, and not yet finalised or given up
     * on.
     *
     * Narrower than [isFromThisProcess] on purpose. "Created by this run and not marked complete"
     * used to be the gallery's test for "still recording", but a clip whose recorder never reported
     * back -- a camera that dropped out, a wedged encoder the watchdog restarted -- stays incomplete
     * for the rest of the process, and a dashcam process can live for days. Every such clip was
     * shown as "still being recorded" and refused by the player until the app was restarted.
     */
    private val beingWritten: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    fun isBeingWritten(fileName: String): Boolean = fileName in beingWritten

    /** The recorder is done with [fileName], whether it finished, failed or was abandoned. */
    fun finishedWriting(fileName: String) {
        beingWritten -= fileName
    }

    /**
     * Bytes written to the clip currently being recorded, which the index still records as zero
     * until the clip finalises.
     *
     * The recorder updates this as it writes and clears it to zero when nothing is being written.
     * [refresh] adds it to the loop total so "loop used" is not short by a whole segment while one
     * is in progress -- which is exactly the gap that made the storage figures disagree with the
     * bytes actually on the disk. Volatile: written from the recorder's thread, read on refresh.
     */
    @Volatile
    private var inFlightBytes: Long = 0L

    fun setInFlightBytes(bytes: Long) {
        inFlightBytes = bytes.coerceAtLeast(0L)
    }

    fun useVolume(volumeId: String?) {
        val available = StorageLayout.availableVolumes(context)
        // A chosen card that is not mounted; or, rarer and seen right after boot, no external
        // volume listed at all, in which case the layout falls back to private internal storage.
        // Either way nothing recorded is where the index says it is: the reconciler must not
        // judge rows against this layout, and the recorder must not write into it.
        requestedVolumeMissing = if (volumeId != null) {
            available.none { StorageLayout.volumeIdOf(it) == volumeId }
        } else {
            available.isEmpty()
        }
        layout = StorageLayout.forVolume(context, volumeId)
        layout.ensureDirectories()
        _layoutGeneration.value += 1
    }

    /**
     * Forces [file]'s contents onto the storage medium.
     *
     * The muxer closes a finished clip without syncing it, so its last seconds -- and the index at
     * its very end, without which no player can open it -- can sit in the kernel's write cache for
     * up to half a minute. A phone that loses power in that window is left with a row saying the
     * clip is complete and a file that is not. Called once per clip, off the main thread, before
     * its row is marked complete. Best effort: a volume that refuses is logged, not fatal.
     */
    fun flushToDisk(file: File): Boolean = runCatching {
        RandomAccessFile(file, "rw").use { it.fd.sync() }
        true
    }.onFailure { Log.w(TAG, "could not flush ${file.name} to disk", it) }.getOrDefault(false)

    /** Volumes the user may choose between, with their sizes, for the storage screen. */
    fun volumeOptions(): List<StorageVolumeOption> =
        StorageLayout.availableVolumes(context).mapIndexed { index, root ->
            val stats = statsFor(root)
            StorageVolumeOption(
                id = StorageLayout.volumeIdOf(root),
                label = if (index == 0) "Internal storage" else "Removable storage",
                isRemovable = runCatching { android.os.Environment.isExternalStorageRemovable(root) }
                    .getOrDefault(index > 0),
                totalBytes = stats.first,
                freeBytes = stats.second,
                isSelected = StorageLayout.volumeIdOf(root) == StorageLayout.volumeIdOf(layout.root),
            )
        }

    /**
     * Recomputes the assessment. Cheap enough to call once per segment, not per frame.
     *
     * This is also where quarantine is looked after, because it is the one call every path that
     * decides about space goes through -- the recorder before each segment, the storage screen,
     * start-up -- and quarantine's rules are about space:
     *
     *  * files held in quarantine longer than [StorageBudget.QUARANTINE_MAX_AGE_MS] are deleted,
     *    checked at most once every [StorageBudget.QUARANTINE_CHECK_INTERVAL_MS]; and
     *  * when the volume is so short of space that recording would be refused *even after the
     *    loop has deleted everything it plans to*, the oldest quarantined files are deleted
     *    instead (see [StorageBudget.quarantineShortfall]). The loop's own part of a shortfall is
     *    left to [runCleanup], which offers quarantine only what its clips could not free.
     */
    suspend fun refresh(requestedBudgetBytes: Long): StorageAssessment = withContext(Dispatchers.IO) {
        maybeAgeOutQuarantine()
        var assessment = evaluateNow(requestedBudgetBytes)
        val shortfall = StorageBudget.quarantineShortfall(assessment, bytesFreedByClips = assessment.bytesToFree)
        if (shortfall > 0L && sacrificeQuarantine(shortfall).bytesFreed > 0L) {
            assessment = evaluateNow(requestedBudgetBytes)
        }
        assessment.also { _assessment.value = it }
    }

    private suspend fun evaluateNow(requestedBudgetBytes: Long): StorageAssessment {
        val (total, free) = statsFor(layout.root)
        // The clip being written now is zero bytes in the index; count what is on the disk so the
        // loop total matches reality and trimming reacts to the space a live clip is really using.
        val loopBytes = segments.loopBytes() + inFlightBytes
        val protectedBytes = segments.protectedBytes()
        val mapBytes = directorySize(layout.maps)
        val rate = segments.measuredBytesPerSecond()
        return StorageBudget.evaluate(
            requestedBudgetBytes = requestedBudgetBytes,
            loopUsedBytes = loopBytes,
            protectedBytes = protectedBytes,
            mapBytes = mapBytes,
            freeBytes = free,
            volumeTotalBytes = total,
            measuredBytesPerSecond = rate,
        )
    }

    /**
     * Frees space by deleting the oldest unprotected segments.
     *
     * Protected segments are excluded by the SQL query itself, not filtered afterwards, so
     * there is no code path in which protected footage can reach the deleter. Every deletion
     * also removes the row, and a file that has already vanished is treated as success.
     *
     * "Oldest" is the order the clips were recorded in, as the index inserted them; see
     * [SegmentDao.oldestUnprotected]. When the clips cannot free enough to keep recording -- all
     * that is left is protected, or the newest two the plan always keeps -- quarantined files
     * are offered next, and only for what the clips left short.
     */
    suspend fun runCleanup(assessment: StorageAssessment): CleanupOutcome = withContext(Dispatchers.IO) {
        if (!assessment.needsCleanup) return@withContext CleanupOutcome(0, 0L)

        val candidates = segments.oldestUnprotected(limit = CLEANUP_BATCH)
            .map { CleanupCandidate(it.id, it.sizeBytes, it.startedAtEpochMs) }
        val plan = StorageBudget.planCleanup(candidates, assessment.bytesToFree)

        var deletedFiles = 0
        var freedBytes = 0L
        val touchedTrips = LinkedHashSet<Long>()
        for (id in plan.segmentIds) {
            val entity = segments.byId(id) ?: continue
            // Belt and braces: never delete something now marked protected, even though the
            // query excluded it, because protection can be applied between query and delete.
            if (entity.isProtected) continue
            // The sidecar is the copy of the protection mark that survives the index being wrong.
            // If it exists the clip is protected, whatever the row says: restore the row and keep
            // the file. Without this, a row that lost its flag -- a crash between the two writes,
            // or anything else that ever wrote back a stale row -- would let the loop delete
            // footage the user or an impact had protected.
            if (hasProtectionSidecar(entity.fileName)) {
                runCatching {
                    segments.protect(listOf(entity.id), reason = "recovered from protection marker", eventId = entity.eventId)
                }.onFailure { Log.w(TAG, "could not restore protection for ${entity.fileName}", it) }
                continue
            }
            val file = layout.file(StorageBucket.entries.first { it.dirName == entity.bucket }, entity.fileName)
            val existed = file.exists()
            if (!existed || file.delete()) {
                segments.deleteById(id)
                entity.tripId?.let(touchedTrips::add)
                if (existed) {
                    deletedFiles++
                    freedBytes += entity.sizeBytes
                }
            } else {
                Log.w(TAG, "could not delete ${entity.fileName}; leaving it indexed")
            }
        }
        // A trip whose last clip has just left the loop takes its track with it.
        pruneEmptyTrips(touchedTrips)

        // Only now, with the loop's deletions done, does quarantine give anything up.
        val shortfall = StorageBudget.quarantineShortfall(assessment, bytesFreedByClips = freedBytes)
        val sacrificed = if (shortfall > 0L) sacrificeQuarantine(shortfall) else QuarantineOutcome(0, 0L, 0)
        CleanupOutcome(
            filesDeleted = deletedFiles,
            bytesFreed = freedBytes,
            quarantineFilesDeleted = sacrificed.filesDeleted,
            quarantineBytesFreed = sacrificed.bytesFreed,
        )
    }

    // ── Quarantine ─────────────────────────────────────────────────────────────────────────

    /** Guards every deletion in quarantine, so the recorder and the storage screen cannot race. */
    private val quarantineLock = Any()

    /** Monotonic time of the last age-out, or null when none has run in this process. */
    @Volatile
    private var lastQuarantineAgeOutAt: Long? = null

    /**
     * The files now in quarantine, with the facts the age-out and pressure rules go by. The
     * timestamp markers kept beside some of them are not footage and are not listed; a file's
     * [QuarantinedFile.modifiedEpochMs] is the time it has been held since
     * ([StorageBudget.quarantineHeldSince]), which takes its marker into account.
     */
    fun quarantinedFiles(): List<QuarantinedFile> =
        quarantineFileList().map { file ->
            QuarantinedFile(
                name = file.name,
                sizeBytes = file.length(),
                modifiedEpochMs = StorageBudget.quarantineHeldSince(file.lastModified(), markerTime(file.name)),
            )
        }

    /** Resolved without creating it: maintenance that finds no directory has nothing to do. */
    private val quarantineDir: File get() = File(layout.root, StorageBucket.Quarantine.dirName)

    /** Quarantined footage: every file in the directory except the timestamp markers. */
    private fun quarantineFileList(): List<File> =
        quarantineDir.listFiles { file -> file.isFile && !StorageLayout.isQuarantineMarker(file.name) }
            ?.toList()
            .orEmpty()

    private fun markerFor(quarantinedName: String): File =
        File(quarantineDir, StorageLayout.quarantineMarkerName(quarantinedName))

    /**
     * The quarantine time [quarantine] recorded for [quarantinedName] in its marker, or null when
     * there is no marker. The marker holds the time as text, written from the same clock the
     * age-out reads; a marker whose text cannot be read still has its own creation time, which is
     * the moment it was written.
     */
    private fun markerTime(quarantinedName: String): Long? {
        val marker = markerFor(quarantinedName)
        if (!marker.isFile) return null
        return runCatching { marker.readText().trim().toLongOrNull() }.getOrNull() ?: marker.lastModified()
    }

    /** Deletes markers whose file has gone, whichever way it went. */
    private fun removeOrphanMarkers() {
        val markers = quarantineDir.listFiles { file -> file.isFile && StorageLayout.isQuarantineMarker(file.name) }
            ?: return
        for (marker in markers) {
            val owner = marker.name.removeSuffix(StorageLayout.QUARANTINE_MARKER_SUFFIX)
            if (!File(quarantineDir, owner).exists() && !marker.delete()) {
                Log.w(TAG, "could not delete quarantine marker ${marker.name}")
            }
        }
    }

    /**
     * Whether automatic maintenance -- the age-out and the pressure trim -- must leave a
     * quarantined file alone.
     *
     * A clip can be protected -- by an impact, or by the user -- and still end up in quarantine,
     * when the phone died before it was finalised. Its protection sidecar stays in the recordings
     * directory under the clip's own name, which is not always the quarantined file's name:
     * quarantine numbers a file whose name is already taken there (`X.mp4` becomes `X.1.mp4`), so
     * the sidecar is looked up under the name the file was quarantined from
     * ([StorageLayout.originalNameOfQuarantined]), and under its own name too, in case the clip
     * was really called that.
     *
     * Protected footage is never deleted automatically, here as in the loop, so a file whose clip
     * is protected is skipped -- but only while it is the only copy. Once salvage has written a
     * playable copy under the clip's name in the recordings folder, the sidecar protects that
     * copy, and the damaged original follows the ordinary quarantine lifetime
     * ([StorageBudget.quarantineExemptFromAutoDeletion]). The user's own "delete unreadable files"
     * removes every file, exempt or not.
     */
    private fun isProtectedQuarantine(name: String): Boolean =
        StorageLayout.quarantineNameCandidates(name).any { clip ->
            StorageBudget.quarantineExemptFromAutoDeletion(
                clipProtected = hasProtectionSidecar(clip),
                copyInRecordings = layout.file(StorageBucket.Recordings, clip).exists(),
            )
        }

    private fun maybeAgeOutQuarantine() {
        val now = elapsedClock()
        if (!StorageBudget.quarantineAgeOutDue(lastQuarantineAgeOutAt, now)) return
        lastQuarantineAgeOutAt = now
        val removed = ageOutQuarantine()
        if (removed.filesDeleted > 0) {
            Log.i(TAG, "quarantine age-out deleted ${removed.filesDeleted} file(s), ${removed.bytesFreed} bytes")
        }
    }

    /**
     * Deletes quarantined files held longer than [StorageBudget.QUARANTINE_MAX_AGE_MS], by the
     * time they were quarantined (their modification time, or their marker's if that is later).
     * Normally run from [refresh] on its own schedule; public for tests.
     */
    fun ageOutQuarantine(): QuarantineOutcome = synchronized(quarantineLock) {
        val expired = StorageBudget.expiredQuarantine(quarantinedFiles(), wallClock())
            .filterNot { isProtectedQuarantine(it.name) }
        deleteQuarantined(expired.map { it.name }).also { removeOrphanMarkers() }
    }

    private fun sacrificeQuarantine(shortfallBytes: Long): QuarantineOutcome = synchronized(quarantineLock) {
        val eligible = quarantinedFiles().filterNot { isProtectedQuarantine(it.name) }
        val chosen = StorageBudget.quarantineToSacrifice(eligible, shortfallBytes)
        if (chosen.isEmpty()) return@synchronized QuarantineOutcome(0, 0L, 0)
        deleteQuarantined(chosen.map { it.name }).also {
            Log.w(TAG, "storage short by $shortfallBytes bytes after loop cleanup; deleted ${it.filesDeleted} quarantined file(s)")
        }
    }

    /**
     * Empties quarantine at the user's explicit request -- every file, protected or not, since the
     * user is choosing to discard what Roadguard could not verify. The caller is responsible for
     * the unlock and the confirmation.
     *
     * The protection sidecar of a deleted file's clip -- found under the name it was quarantined
     * from, as [isProtectedQuarantine] finds it -- goes with it, so a marker for footage that no
     * longer exists does not linger. It stays whenever the footage still exists somewhere: a file
     * of the clip's name in the recordings directory (a salvaged copy, which the sidecar now
     * protects), or another file in quarantine from the same clip that would not delete.
     */
    fun deleteAllQuarantined(): QuarantineOutcome = synchronized(quarantineLock) {
        val names = quarantineFileList().map { it.name }
        deleteQuarantined(names).also {
            removeOrphanMarkers()
            val stillHeld = quarantineFileList().flatMap { StorageLayout.quarantineNameCandidates(it.name) }.toSet()
            val clips = names.flatMap { StorageLayout.quarantineNameCandidates(it) }.toSet()
            for (clip in clips) {
                if (clip in stillHeld) continue
                if (hasProtectionSidecar(clip) && !layout.file(StorageBucket.Recordings, clip).exists()) {
                    removeProtectionSidecar(clip)
                }
            }
        }
    }

    /** Deletes each named quarantined file and its timestamp marker, if it has one. */
    private fun deleteQuarantined(names: List<String>): QuarantineOutcome {
        var files = 0
        var bytes = 0L
        var failed = 0
        for (name in names) {
            val file = File(quarantineDir, name)
            if (!file.exists()) {
                markerFor(name).delete()
                continue
            }
            val size = file.length()
            if (file.delete()) {
                files++
                bytes += size
                // A marker outliving its file would hand its time to the next file of that name.
                markerFor(name).let { marker -> if (marker.exists() && !marker.delete()) Log.w(TAG, "could not delete ${marker.name}") }
            } else {
                failed++
                Log.w(TAG, "could not delete quarantined $name")
            }
        }
        return QuarantineOutcome(files, bytes, failed)
    }

    /**
     * Deletes every trip in [tripIds] that has no clips left, together with its GPX track.
     *
     * The rule is the product owner's: a track lives exactly as long as the footage it belongs
     * to. The trip being recorded is never a candidate, however many clips it has, and the whole
     * pass holds [withTripLock] so a trip being opened is not mistaken for an empty one.
     *
     * @return how many trips were removed.
     */
    suspend fun pruneEmptyTrips(tripIds: Collection<Long>): Int = withContext(Dispatchers.IO) {
        withTripLock {
            var pruned = 0
            for (tripId in tripIds.toSet()) {
                if (tripId == activeTripId) continue
                if (segments.countForTrip(tripId) > 0) continue
                val trip = trips.byId(tripId) ?: continue
                trip.trackFileName?.let { deleteTrack(it) }
                trips.deleteById(tripId)
                pruned++
            }
            pruned
        }
    }

    /** Creates the file for a trip's GPX track. Never overwrites an existing file. */
    fun createTrackFile(startedAtEpochMs: Long): File {
        layout.ensureDirectories()
        val candidate = firstFreeName(
            isTaken = { File(layout.tracks, it).exists() },
            nameFor = { attempt -> StorageLayout.trackFileName(startedAtEpochMs + attempt * 1_000L, ::fileTimestamp) },
        )
        createdThisProcess += candidate
        return File(layout.tracks, candidate)
    }

    fun trackFile(fileName: String): File = layout.file(StorageBucket.Tracks, fileName)

    fun deleteTrack(fileName: String): Boolean {
        val file = trackFile(fileName)
        return !file.exists() || file.delete()
    }

    /** Every GPX file in the tracks directory, for start-up reconciliation. */
    fun trackFiles(): List<File> =
        layout.tracks.listFiles { file -> file.isFile && file.name.endsWith(".gpx", ignoreCase = true) }
            ?.toList()
            .orEmpty()

    /**
     * Chooses the file for the next segment. Never overwrites an existing file.
     *
     * The name carries the wall-clock start time and the session's sequence number, and both can
     * repeat: the sequence restarts with every process, and a clock that jumps backwards lands on
     * seconds that already have clips. A taken name steps the sequence on, and if even that runs
     * out the name gets a numbered suffix -- the recorder would truncate whatever it was handed.
     *
     * Does disk I/O (directory creation and existence checks), so callers keep it off the main
     * thread.
     */
    fun createSegmentFile(startedAtEpochMs: Long, sequence: Long): File {
        layout.ensureDirectories()
        val candidate = firstFreeName(
            isTaken = { File(layout.recordings, it).exists() },
            nameFor = { attempt -> StorageLayout.segmentFileName(startedAtEpochMs, sequence + attempt, ::fileTimestamp) },
        )
        createdThisProcess += candidate
        beingWritten += candidate
        return File(layout.recordings, candidate)
    }

    fun segmentFile(entity: SegmentEntity): File =
        layout.file(StorageBucket.entries.first { it.dirName == entity.bucket }, entity.fileName)

    /**
     * Writes the protection sidecar.
     *
     * Written before the index is updated so that a crash can leave a marked file with no index
     * row -- which the reconciler repairs -- rather than an index row for an unmarked file,
     * which loop deletion could later undo.
     */
    fun writeProtectionSidecar(fileName: String, reason: String, eventId: Long?, atEpochMs: Long) {
        runCatching {
            layout.protectionSidecar(fileName).writeText(
                buildString {
                    appendLine("{")
                    appendLine("""  "file": ${quote(fileName)},""")
                    appendLine("""  "reason": ${quote(reason)},""")
                    appendLine("""  "eventId": ${eventId ?: "null"},""")
                    appendLine("""  "protectedAtEpochMs": $atEpochMs""")
                    appendLine("}")
                },
            )
        }.onFailure { Log.w(TAG, "could not write protection sidecar for $fileName", it) }
    }

    fun removeProtectionSidecar(fileName: String) {
        runCatching { layout.protectionSidecar(fileName).delete() }
    }

    fun hasProtectionSidecar(fileName: String): Boolean = layout.protectionSidecar(fileName).exists()

    /**
     * Moves [file] into quarantine and returns where it now is, or null when it could not be
     * moved (it is then left where it was).
     */
    fun quarantine(file: File): File? {
        layout.quarantine.mkdirs()
        // rename(2) silently replaces an existing target, which would destroy a file quarantined
        // earlier under the same name. Quarantine exists to keep footage, so find a free name --
        // and when every numbered name is taken, refuse rather than replace one.
        var attempt = 0
        var target = File(layout.quarantine, StorageLayout.quarantineName(file.name, attempt))
        while (target.exists() && attempt < StorageLayout.MAX_QUARANTINE_ATTEMPT) {
            attempt++
            target = File(layout.quarantine, StorageLayout.quarantineName(file.name, attempt))
        }
        if (target.exists()) {
            Log.w(TAG, "no free quarantine name for ${file.name}; leaving it where it is")
            return null
        }
        if (!file.renameTo(target)) return null
        stampQuarantineTime(target)
        return target
    }

    /**
     * Records when [target] was quarantined.
     *
     * The age-out goes by modification time, and a rename keeps the clip's own. Restamp it so the
     * two weeks run from the day the file was held back, not the day it was recorded -- otherwise
     * a clip found at start-up after a long gap would be deleted at the very next check, before
     * anyone could look at it, perhaps while salvage is still reading it. Only the timestamp
     * changes, never the bytes.
     *
     * A volume can refuse the restamp (`setLastModified` returns false; some removable cards and
     * FUSE layers do). The time is then written into a marker beside the file instead, which
     * [quarantinedFiles] reads back, so the two weeks still start today. If even the marker cannot
     * be written there is nothing else to record it in; that is logged.
     */
    private fun stampQuarantineTime(target: File) {
        val now = wallClock()
        val marker = File(target.parentFile, StorageLayout.quarantineMarkerName(target.name))
        val stamped = runCatching { setModifiedTime(target, now) }.getOrDefault(false)
        if (stamped) {
            // A marker left by an earlier file of this name would otherwise speak for this one.
            if (marker.exists() && !marker.delete()) Log.w(TAG, "could not delete stale ${marker.name}")
            return
        }
        runCatching { marker.writeText(now.toString()) }
            .onSuccess { Log.i(TAG, "volume refused to restamp ${target.name}; quarantine time kept in a marker") }
            .onFailure { Log.w(TAG, "could not record the quarantine time of ${target.name}", it) }
    }

    fun mapBytes(): Long = directorySize(layout.maps)

    fun freeBytes(): Long = statsFor(layout.root).second

    /**
     * The first of [nameFor]`(0)`, [nameFor]`(1)`, ... [nameFor]`(`[NAME_ATTEMPTS]`)` that is not
     * taken; after those, [nameFor]`(0)` with `-1`, `-2`, ... before its extension, until one is
     * free. A directory holds finitely many files, so the second loop always ends, and no caller
     * is ever handed a name that is already on the disk.
     */
    private fun firstFreeName(isTaken: (String) -> Boolean, nameFor: (Int) -> String): String {
        for (attempt in 0..NAME_ATTEMPTS) {
            val candidate = nameFor(attempt)
            if (!isTaken(candidate)) return candidate
        }
        val base = File(nameFor(0))
        var suffix = 1
        while (true) {
            val candidate = "${base.nameWithoutExtension}-$suffix.${base.extension}"
            if (!isTaken(candidate)) return candidate
            suffix++
        }
    }

    private fun statsFor(root: File): Pair<Long, Long> = runCatching {
        val stats = StatFs(root.absolutePath)
        stats.blockCountLong * stats.blockSizeLong to stats.availableBlocksLong * stats.blockSizeLong
    }.getOrDefault(0L to 0L)

    private fun directorySize(dir: File): Long =
        if (!dir.exists()) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun quote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    companion object {
        private const val TAG = "RoadguardStorage"

        /** How many candidates a single cleanup pass considers. */
        const val CLEANUP_BATCH = 200

        /** How many ordinary names [firstFreeName] tries before it falls back to a suffix. */
        private const val NAME_ATTEMPTS = 100

        private val FILE_TIMESTAMP = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

        fun fileTimestamp(epochMs: Long): String = synchronized(FILE_TIMESTAMP) {
            FILE_TIMESTAMP.format(Date(epochMs))
        }
    }
}

/**
 * What a cleanup pass deleted. [filesDeleted] and [bytesFreed] are loop clips; the quarantine
 * figures are counted apart because they are a different kind of loss, and only ever non-zero
 * when the loop could not free enough on its own.
 */
data class CleanupOutcome(
    val filesDeleted: Int,
    val bytesFreed: Long,
    val quarantineFilesDeleted: Int = 0,
    val quarantineBytesFreed: Long = 0L,
)

/** What a quarantine deletion removed, and how many files would not delete. */
data class QuarantineOutcome(val filesDeleted: Int, val bytesFreed: Long, val failed: Int)

data class StorageVolumeOption(
    val id: String,
    val label: String,
    val isRemovable: Boolean,
    val totalBytes: Long,
    val freeBytes: Long,
    val isSelected: Boolean,
)
