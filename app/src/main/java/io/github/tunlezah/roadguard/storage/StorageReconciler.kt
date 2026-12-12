package io.github.tunlezah.roadguard.storage

import android.util.Log
import io.github.tunlezah.roadguard.data.EventDao
import io.github.tunlezah.roadguard.data.EventEntity
import io.github.tunlezah.roadguard.data.EventState
import io.github.tunlezah.roadguard.data.SegmentDao
import io.github.tunlezah.roadguard.data.SegmentEntity
import io.github.tunlezah.roadguard.trip.TripRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Brings the index and the filesystem back into agreement, once, at start-up.
 *
 * Roadguard assumes the last run ended badly, because sooner or later it did. Nine things can be
 * out of step, and each has a defined repair:
 *
 * | Situation | Cause | Repair |
 * |---|---|---|
 * | Row marked incomplete | killed mid-recording | inspect the file; index it if playable, quarantine it if not, and salvage what was quarantined (phase two) |
 * | Newest finished clip with no index | power lost before the file reached the disk | quarantine it, and salvage it (phase two) |
 * | Row with no file | user deleted it, or the card was swapped | drop the row -- but only while other recordings are present |
 * | File with no row | crash between muxer finalise and index insert | inspect and adopt it; quarantine it if it has no index, and salvage it (phase two) |
 * | File with a protection sidecar but an unprotected row | crash between marking and indexing | re-apply protection |
 * | Event stuck awaiting post-roll | killed just after an impact | close it with whatever footage exists |
 * | Clip with no trip | recorded before trips existed, or adopted above | group by the gap rule and assign |
 * | Trip left recording | killed mid-drive | close it; its end is the last clip that finalised |
 * | Trip with no clips | its footage left the loop while the app was not running | drop the row and its track |
 * | GPX file with no trip | leftover of a dropped trip | delete it |
 *
 * The bias throughout is to **keep footage**. A file that cannot be verified is quarantined and
 * reported, never deleted: the segment that got truncated may be exactly the one the user needs.
 * Tracks are the one thing that is deleted, and only once the footage they described is gone.
 *
 * ### Two phases: repair the index, then salvage
 *
 * The recorder waits for start-up repair before its first segment, and the first recording after
 * a crash or a power loss is exactly the one a driver is waiting on. So the work is split:
 *
 * 1. [reconcile] repairs the index. It reads boxes and moves files, and copies nothing. A file
 *    quarantined for having media but no index is recorded as a *pending salvage*; a clip's row
 *    is kept while it waits, marked incomplete, with its trip, its event and its protection. The
 *    caller releases the recorder as soon as this returns.
 * 2. [salvagePending] then hands each pending file to [Mp4Salvage], which writes a playable copy
 *    under the clip's own name in the recordings folder and leaves the original in quarantine
 *    untouched. The copy keeps the clip's row and is marked by its profile label ending in
 *    [RECOVERED_SUFFIX]; no column was added for it. Anything salvage is unsure of, it refuses:
 *    the row goes and the clip stays quarantined, exactly as when salvage did not exist. Salvage
 *    copies the whole clip, so at most [MAX_SALVAGES_PER_PASS] are attempted per start.
 *
 * Together the two phases leave the index and the disk as one pass doing both would. If the
 * process dies between them or during a salvage, nothing is lost: the original is in quarantine,
 * an unfinished copy is cleared by the next start's first step, and the pending row -- incomplete,
 * its file not in the recordings folder -- is dropped by that start as a missing file. A salvage
 * is deliberately **not** retried from quarantine on a later start: one that crashes the process
 * in native code would then crash every start, and the recorder with it.
 *
 * ### Protection follows a clip into quarantine
 *
 * Quarantine ages files out and gives them up under storage pressure, unless a protection sidecar
 * of the same name is beside the recordings. A clip that is protected, or that overlaps an event
 * the last run was still collecting post-roll for, gets that sidecar before its file is moved or
 * its row dropped -- the clip being written when the phone lost power is often the post-roll of
 * the impact that mattered.
 *
 * ### The index is never emptied on the strength of an empty folder
 *
 * Every repair compares the index with a directory listing. That listing is only meaningful when
 * the directory is the one the rows were written into and it is readable: a card still mounting
 * after boot, external storage not yet served right after the phone is unlocked, or a volume
 * switched in Settings all produce a listing with nothing in it, and acting on that used to drop
 * every row -- and with them the trips, the tracks and the protection marks -- for footage that
 * was sitting on the disk the whole time. So a folder that cannot be listed stops the pass, and a
 * folder holding no earlier recording keeps every row whose file is missing, shown as missing in
 * the list, until a start-up that can tell the difference.
 */
class StorageReconciler(
    private val storage: StorageManager,
    private val segments: SegmentDao,
    private val events: EventDao,
    private val trips: TripRepository,
) {

    /**
     * A quarantined file phase one left for [salvagePending].
     *
     * @property rowId the clip's row, kept (incomplete) while it waits; null for a file the index
     *   had no row for, whose row is only inserted once it has been salvaged.
     * @property template for such a file, the complete clip whose settings stand in for its row.
     * @property near when the clip was recorded: the row's start, or the file's modification time.
     * @property noteIndex which of the phase-one report's notes is this file's, to be finished.
     * @property eventProtection for a file with no row, the interrupted event it overlaps, if any.
     */
    private class PendingSalvage(
        val quarantined: File,
        val target: File,
        val name: String,
        val spec: Mp4Salvage.Spec,
        val near: Long,
        val rowId: Long?,
        val template: SegmentEntity?,
        val noteIndex: Int,
        val notePrefix: String,
        val eventProtection: InterruptedEvent?,
    )

    private class Handover(val report: ReconcileReport, val pending: List<PendingSalvage>)

    /** What the last [reconcile] left for [salvagePending]; taken once. */
    private val handover = AtomicReference<Handover?>(null)

    /** The window of an event the last run was still collecting post-roll for, as step 5 computes it. */
    private class InterruptedEvent(val event: EventEntity) {
        val fromEpochMs: Long = event.detectedAtEpochMs - event.preEventSeconds * 1_000L
        val toEpochMs: Long = event.detectedAtEpochMs + event.postEventSeconds * 1_000L
        val reason: String get() = "event ${event.id}"
    }

    /**
     * Phase one: brings the index into agreement with the disk, and copies nothing.
     *
     * Files that need salvaging are quarantined and left for [salvagePending]; the report says so,
     * one note per file, and counts them in [ReconcileReport.salvagePending].
     *
     * @param sessionStartedAtEpochMs when this process started. Events detected at or after it
     *   belong to this run, not to the one being repaired, and are left to the recorder. Files are
     *   told apart exactly instead, by [StorageManager.isFromThisProcess].
     */
    suspend fun reconcile(sessionStartedAtEpochMs: Long = Long.MAX_VALUE): ReconcileReport = withContext(Dispatchers.IO) {
        // Whatever an earlier pass left unsalvaged is not carried into this one; see the class
        // notes on why a salvage is never retried.
        handover.set(null)

        // With the chosen volume unmounted, every row would compare against the fallback volume
        // and look deleted. Dropping thousands of index rows because a card was slow to mount
        // (or briefly ejected) is exactly the kind of loss this pass exists to prevent, so it
        // stands down instead.
        if (storage.requestedVolumeMissing) {
            return@withContext ReconcileReport.skipped("the chosen recording volume is not mounted; nothing was checked")
                .also { Log.w(TAG, "reconcile skipped: recording volume is not mounted") }
        }

        val layout = storage.layout
        layout.ensureDirectories()

        // A folder that cannot be listed -- a volume still coming up, a card mounted read-only
        // after a filesystem error -- would make every row look deleted. Nothing is judged.
        val onDisk = layout.recordings.listFiles { file -> file.isFile && file.name.endsWith(".mp4", ignoreCase = true) }
            ?: return@withContext ReconcileReport.skipped("the recordings folder could not be read; nothing was checked")
                .also { Log.w(TAG, "reconcile skipped: recordings folder could not be listed") }

        // Rows whose files are missing are dropped only while some earlier recording is present.
        // A folder with none is far more likely to be the wrong or not-yet-ready volume than a
        // user who deleted every clip by hand, and a stale row costs nothing but a "missing" line.
        val mayDropMissing = onDisk.any { !storage.isFromThisProcess(it.name) }

        var repairedIncomplete = 0
        var quarantined = 0
        var droppedRows = 0
        var keptMissing = 0
        var adoptedFiles = 0
        var reprotected = 0
        var closedEvents = 0
        val notes = mutableListOf<String>()
        val pending = mutableListOf<PendingSalvage>()
        val pendingRowIds = HashSet<Long>()

        /**
         * Leaves [quarantined] for phase two and adds the file's note, which phase two finishes.
         * Only the order and the file are decided here; the copy is made after the recorder has
         * been released.
         */
        fun deferSalvage(
            quarantined: File,
            name: String,
            spec: Mp4Salvage.Spec,
            near: Long,
            notePrefix: String,
            rowId: Long? = null,
            template: SegmentEntity? = null,
            eventProtection: InterruptedEvent? = null,
        ) {
            pending += PendingSalvage(
                quarantined = quarantined,
                target = layout.file(StorageBucket.Recordings, name),
                name = name,
                spec = spec,
                near = near,
                rowId = rowId,
                template = template,
                noteIndex = notes.size,
                notePrefix = notePrefix,
                eventProtection = eventProtection,
            )
            rowId?.let(pendingRowIds::add)
            notes += notePrefix + SALVAGE_PENDING_NOTE
        }

        // Each step runs on its own: a failure in one -- a database error, a file that cannot
        // be read -- is noted, and the steps after it still run. Files the index has lost are
        // re-indexed in step 3, and nothing before it may stand in the way of that.
        suspend fun step(name: String, block: suspend () -> Unit) {
            runCatching { block() }.onFailure { failure ->
                Log.e(TAG, "reconcile step '$name' failed", failure)
                notes += "the '$name' step failed and was skipped: ${failure.message ?: failure.javaClass.simpleName}"
            }
        }

        // Events the last run was still collecting post-roll for. Step 5 closes them and protects
        // the rows that overlap them; a clip that steps 1 to 3 move to quarantine or drop from the
        // index must be marked before that, or it would reach quarantine unprotected.
        val interrupted = runCatching {
            events.byState(EventState.AwaitingPostRoll.name)
                .filter { it.detectedAtEpochMs < sessionStartedAtEpochMs }
                .map(::InterruptedEvent)
        }.onFailure { Log.w(TAG, "could not read interrupted events", it) }.getOrDefault(emptyList())

        /**
         * Makes sure a protection sidecar exists for [name] when the clip is protected or overlaps
         * an interrupted event, before its file leaves the recordings folder or its row the index.
         * Returns the event it overlaps, if any.
         *
         * The clip runs from [startEpochMs] to [endEpochMs]. For a clip that was cut off, the row
         * knows only its start; the file's last write is where its footage stopped, so callers
         * pass the later of the row's end and the file's modification time.
         */
        fun keepProtection(name: String, row: SegmentEntity?, startEpochMs: Long, endEpochMs: Long): InterruptedEvent? {
            val event = interrupted.firstOrNull { startEpochMs < it.toEpochMs && endEpochMs > it.fromEpochMs }
            if (storage.hasProtectionSidecar(name)) return event
            when {
                event != null ->
                    storage.writeProtectionSidecar(name, event.reason, event.event.id, event.event.detectedAtEpochMs)
                row != null && row.isProtected ->
                    storage.writeProtectionSidecar(name, row.protectionReason ?: "protected", row.eventId, System.currentTimeMillis())
            }
            return event
        }

        /**
         * A row kept while its salvage is pending, protected now for an interrupted event it
         * overlaps. Step 4 would otherwise find the sidecar [keepProtection] wrote and count the
         * row as re-protected from a marker; step 5 applies the same mark again, which changes
         * nothing.
         */
        suspend fun protectPendingRow(entity: SegmentEntity, event: InterruptedEvent?) {
            if (event != null && !entity.isProtected) {
                segments.protect(listOf(entity.id), reason = event.reason, eventId = event.event.id)
            }
        }

        // 0. Copies an earlier salvage was writing when it was interrupted. Only ever this class's
        // own unchecked output -- the original each was made from is in quarantine -- so they go.
        step("unfinished salvage copies") {
            layout.recordings.listFiles { file -> file.isFile && file.name.endsWith(Mp4Salvage.WORK_SUFFIX) }
                ?.forEach { leftover -> if (!leftover.delete()) Log.w(TAG, "could not remove ${leftover.name}") }
        }

        // 1. Rows the last run never finished. A row this run created is simply a segment that is
        // still being recorded: its MP4 has no index yet, so it would look truncated.
        step("interrupted clips") {
            for (entity in segments.incomplete()) {
                if (storage.isFromThisProcess(entity.fileName)) continue
                val file = storage.segmentFile(entity)
                when (val verdict = Mp4Inspector.inspect(file)) {
                    is Mp4Verdict.Playable -> {
                        segments.update(
                            entity.copy(
                                isComplete = true,
                                durationMs = verdict.metadata.durationMs,
                                sizeBytes = file.length(),
                                widthPx = verdict.metadata.width.takeIf { it > 0 } ?: entity.widthPx,
                                heightPx = verdict.metadata.height.takeIf { it > 0 } ?: entity.heightPx,
                                // A verdict read from the file's own movie header knows the
                                // duration and nothing else; the row's rotation is then the
                                // better figure.
                                rotationDegrees = if (verdict.metadata.width > 0) verdict.metadata.rotationDegrees else entity.rotationDegrees,
                            ),
                        )
                        repairedIncomplete++
                    }

                    // Kept rows are counted once, in step 2, which sees every row. A row whose
                    // file is in quarantine is most often one an interrupted salvage left
                    // pending; the quarantined original keeps its protection.
                    Mp4Verdict.Missing -> if (mayDropMissing) {
                        if (File(layout.quarantine, entity.fileName).exists()) {
                            keepProtection(entity.fileName, entity, entity.startedAtEpochMs, entity.startedAtEpochMs + entity.durationMs)
                        }
                        segments.deleteById(entity.id)
                        droppedRows++
                    }

                    // Whole, but not describable right now. Left as it is, to be checked again.
                    is Mp4Verdict.IndexedButUnread -> notes += "${entity.fileName}: ${verdict.summary}; left for the next start"

                    else -> {
                        // Read before the move: a moved file's old path no longer answers.
                        val lastWrite = file.lastModified()
                        val event = keepProtection(
                            entity.fileName,
                            entity,
                            entity.startedAtEpochMs,
                            maxOf(entity.startedAtEpochMs + entity.durationMs, lastWrite),
                        )
                        val moved = storage.quarantine(file)
                        quarantined++
                        val note = "${entity.fileName}: ${verdict.summary}" +
                            (if (moved != null) " (moved to quarantine)" else " (could not be moved)")
                        if (verdict is Mp4Verdict.TruncatedNoIndex && moved != null) {
                            // Already incomplete: kept as it is until phase two settles it.
                            protectPendingRow(entity, event)
                            deferSalvage(moved, entity.fileName, specOf(entity), entity.startedAtEpochMs, note, rowId = entity.id)
                        } else {
                            notes += note
                            segments.deleteById(entity.id)
                        }
                    }
                }
            }
        }

        // 1b. The newest finished clips. The muxer writes a clip's index last and closes the file
        // without syncing it, so a phone that loses power within about half a minute of a clip
        // finishing can keep a row that says "complete" for a file whose end never reached the
        // disk. The recorder now syncs each clip as it finishes; this catches clips recorded
        // before it did, and a failure that lands inside that sync. Only the structure is read: an
        // index box present means the file is whole, and a passing metadata hiccup cannot send a
        // good clip to quarantine.
        step("newest finished clips") {
            for (entity in segments.recent(limit = RECHECK_NEWEST)) {
                if (!entity.isComplete || storage.isFromThisProcess(entity.fileName)) continue
                val file = storage.segmentFile(entity)
                if (!file.exists()) continue
                val boxes = runCatching { Mp4Inspector.topLevelBoxes(file) }.getOrNull() ?: continue
                if (Mp4Inspector.hasWholeIndex(boxes)) continue
                val lastWrite = file.lastModified()
                val event = keepProtection(
                    entity.fileName,
                    entity,
                    entity.startedAtEpochMs,
                    maxOf(entity.startedAtEpochMs + entity.durationMs, lastWrite),
                )
                val moved = storage.quarantine(file)
                quarantined++
                val hasMedia = boxes.firstOrNull()?.type == "ftyp" && boxes.any { it.type == "mdat" }
                val note = "${entity.fileName}: finished clip with no index, probably lost with the power" +
                    (if (moved != null) " (moved to quarantine)" else " (could not be moved)")
                if (hasMedia && moved != null) {
                    // Its file is no longer in the recordings folder, so until phase two settles
                    // it the row must not count as a finished clip: not playable, not a loop
                    // deletion candidate, not a donor.
                    segments.update(entity.copy(isComplete = false))
                    protectPendingRow(entity, event)
                    deferSalvage(moved, entity.fileName, specOf(entity), entity.startedAtEpochMs, note, rowId = entity.id)
                } else {
                    notes += note
                    segments.deleteById(entity.id)
                }
            }
        }

        // 2. Rows whose files are gone. This run's newest row is indexed a moment before the
        // recorder creates its file, so it is skipped rather than mistaken for a deleted clip. A
        // row waiting for its salvage has its file in quarantine for now, not gone.
        step("missing files") {
            for (entity in segments.recent(limit = MAX_ROWS_CHECKED)) {
                if (storage.isFromThisProcess(entity.fileName)) continue
                if (entity.id in pendingRowIds) continue
                if (storage.segmentFile(entity).exists()) continue
                if (mayDropMissing) {
                    segments.deleteById(entity.id)
                    droppedRows++
                } else {
                    keptMissing++
                }
            }
            if (keptMissing > 0) {
                notes += "$keptMissing indexed clip(s) were not found, and no earlier recording is on this volume; " +
                    "kept in case the storage was not ready"
                Log.w(TAG, "$keptMissing indexed file(s) missing with an empty recordings folder; keeping their rows")
            }
        }

        // 3. Files the index does not know about. The listing predates the steps above, which
        // may have moved some of what it names to quarantine.
        step("files without an index entry") {
            val known = segments.allFileNames().toHashSet()
            for (file in onDisk) {
                if (file.name in known) continue
                if (storage.isFromThisProcess(file.name)) continue
                if (!file.exists()) continue
                when (val verdict = Mp4Inspector.inspect(file)) {
                    is Mp4Verdict.Playable -> {
                        val adopted = adopt(file, verdict)
                        if (adopted != null) adoptedFiles++
                    }

                    // Whole, but neither the platform nor the file's own header states a
                    // duration right now: left in place, to be adopted next time.
                    is Mp4Verdict.IndexedButUnread -> notes += "${file.name}: unindexed, ${verdict.summary}; left for the next start"

                    else -> {
                        // Read before the move: a moved file's old path no longer answers.
                        val modifiedAt = file.lastModified()
                        // Nothing says when such a file began; its last write is when it was
                        // being recorded.
                        val event = keepProtection(file.name, null, modifiedAt, modifiedAt)
                        val moved = storage.quarantine(file)
                        quarantined++
                        val note = "${file.name}: unindexed and ${verdict.summary}" +
                            (if (moved != null) " (moved to quarantine)" else "")
                        val template = if (verdict is Mp4Verdict.TruncatedNoIndex && moved != null) {
                            templateFor(file.name, modifiedAt)
                        } else {
                            null
                        }
                        when {
                            verdict !is Mp4Verdict.TruncatedNoIndex || moved == null -> notes += note
                            template == null -> notes += "$note; not salvaged: no complete clip to say how it was recorded"
                            else -> deferSalvage(
                                moved,
                                file.name,
                                specOf(template),
                                modifiedAt,
                                note,
                                template = template,
                                eventProtection = event,
                            )
                        }
                    }
                }
            }
        }

        // 4. Protection sidecars that outlived their index row's protected flag.
        step("protection markers") {
            for (entity in segments.recent(limit = MAX_ROWS_CHECKED)) {
                if (!entity.isProtected && storage.hasProtectionSidecar(entity.fileName)) {
                    segments.protect(listOf(entity.id), reason = "recovered from protection marker", eventId = entity.eventId)
                    reprotected++
                }
            }
        }

        // 5. Events killed mid-protection. An event from this run is still collecting its post-roll.
        step("interrupted events") {
            for (event in events.byState(EventState.AwaitingPostRoll.name)) {
                if (event.detectedAtEpochMs >= sessionStartedAtEpochMs) continue
                val overlapping = segments.overlapping(
                    fromEpochMs = event.detectedAtEpochMs - event.preEventSeconds * 1_000L,
                    toEpochMs = event.detectedAtEpochMs + event.postEventSeconds * 1_000L,
                )
                if (overlapping.isNotEmpty()) {
                    segments.protect(overlapping.map { it.id }, reason = "event ${event.id}", eventId = event.id)
                    overlapping.forEach {
                        storage.writeProtectionSidecar(it.fileName, "event ${event.id}", event.id, event.detectedAtEpochMs)
                    }
                }
                // The post-roll can no longer be recorded, so the event is closed as incomplete
                // rather than left waiting for footage that will never arrive.
                events.update(event.copy(state = EventState.Incomplete.name))
                closedEvents++
                notes += "event ${event.id} was interrupted; protected ${overlapping.size} segment(s) that survived"
            }
        }

        // 6-10. Trips: re-home clips whose trip has gone, group what has none, close what was
        // interrupted, drop what is empty, and remove the tracks nothing refers to. Each step is
        // guarded so a failure in trips can never undo the footage repairs above.
        val orphansRehomed = runCatching { trips.rehomeOrphaned() }
            .onFailure { Log.w(TAG, "could not re-home orphaned clips", it) }.getOrDefault(0)
        val tripsAssembled = runCatching { trips.assignUnassigned() }
            .onFailure { Log.w(TAG, "could not assign clips to trips", it) }.getOrDefault(0)
        val tripsClosed = runCatching { trips.closeInterrupted() }
            .onFailure { Log.w(TAG, "could not close interrupted trips", it) }.getOrDefault(0)
        val tripsPruned = runCatching { trips.pruneEmpty() }
            .onFailure { Log.w(TAG, "could not prune empty trips", it) }.getOrDefault(0)
        val tracksDeleted = runCatching { trips.deleteOrphanTracks() }
            .onFailure { Log.w(TAG, "could not delete orphan tracks", it) }.getOrDefault(0)

        ReconcileReport(
            repairedIncomplete = repairedIncomplete,
            quarantined = quarantined,
            droppedRows = droppedRows,
            adoptedFiles = adoptedFiles,
            reprotected = reprotected,
            closedEvents = closedEvents,
            notes = notes.toList(),
            orphansRehomed = orphansRehomed,
            tripsAssembled = tripsAssembled,
            tripsClosed = tripsClosed,
            tripsPruned = tripsPruned,
            tracksDeleted = tracksDeleted,
            keptMissing = keptMissing,
            salvagePending = pending.size,
        ).also { report ->
            if (pending.isNotEmpty()) handover.set(Handover(report, pending.toList()))
            Log.i(TAG, "reconcile: $report")
        }
    }

    /**
     * Phase two: salvages what the last [reconcile] left pending, and returns that pass's report
     * finished -- each pending file's note ending with what became of it, and the counts amended.
     * Returns null when no pass is waiting: [reconcile] has not run, found nothing to salvage, or
     * its salvages were already taken.
     *
     * Runs while a recording may be starting, so it touches nothing of this run's: the copy is
     * written under the old clip's own name (and refused if anything is there), donors exclude a
     * file being written, and [Mp4Salvage] refuses to copy unless the recorder's reserve of free
     * space would be left. The trip steps it repeats skip the trip being recorded and this run's
     * tracks.
     *
     * Oldest first, at most [MAX_SALVAGES_PER_PASS] attempts. A clip salvaged keeps its row (same
     * id, trip, event and protection) or, for a file with no row, gets one; a clip refused, or
     * past the bound, loses its row and stays in quarantine, as it would have with no salvage.
     */
    suspend fun salvagePending(): ReconcileReport? = withContext(Dispatchers.IO) {
        val waiting = handover.getAndSet(null) ?: return@withContext null
        val notes = waiting.report.notes.toMutableList()
        var salvaged = 0
        var attempts = 0
        var rowsDeleted = 0
        var orphansInserted = 0

        suspend fun dropRow(id: Long) {
            segments.deleteById(id)
            rowsDeleted++
        }

        /** Settles one pending file and returns the words that finish its note. */
        suspend fun settle(item: PendingSalvage): String {
            // Re-read: the row may have been protected by an impact, or deleted from the gallery,
            // since phase one.
            val row = item.rowId?.let { segments.byId(it) }
            if (item.rowId != null && row == null) {
                return "; not salvaged: its entry was removed from the index first, the original kept in quarantine"
            }
            if (attempts >= MAX_SALVAGES_PER_PASS) {
                row?.let { dropRow(it.id) }
                return "; not salvaged, $MAX_SALVAGES_PER_PASS clips already were this start"
            }
            attempts++
            return when (
                val outcome = Mp4Salvage.salvage(
                    source = item.quarantined,
                    target = item.target,
                    spec = item.spec,
                    donors = donorsFor(item.spec, item.name, item.near),
                )
            ) {
                is Mp4Salvage.Outcome.Refused -> {
                    row?.let { dropRow(it.id) }
                    "; not salvaged: ${outcome.reason}"
                }
                is Mp4Salvage.Outcome.Salvaged -> {
                    if (row != null) {
                        // Only what salvage determined is written, so a protection applied while
                        // the clip was copied stays. Whether the row still exists is the update's
                        // own answer: a row deleted after this read would otherwise leave the copy
                        // in the recordings folder with no row, to be adopted at the next start.
                        val label = segments.byId(row.id)?.let { recoveredLabel(it.profileLabel) }
                        val changed = label != null &&
                            segments.markSalvaged(row.id, outcome.durationMs, outcome.sizeBytes, label) > 0
                        if (!changed) {
                            // Deleted while it was being copied. The user's choice stands; the
                            // original is still in quarantine.
                            outcome.file.delete()
                            return "; not salvaged: its entry was removed from the index while it was copied, the original kept in quarantine"
                        }
                    } else {
                        insertOrphan(item, outcome)
                        orphansInserted++
                    }
                    salvaged++
                    "; salvaged ${outcome.frames} frames (about ${outcome.durationMs / 1_000} s, timing approximate) " +
                        "using ${outcome.configSource}, the original kept in quarantine"
                }
            }
        }

        for (item in waiting.pending.sortedBy { it.near }) {
            val ending = runCatching { settle(item) }.getOrElse { failure ->
                Log.e(TAG, "salvage of ${item.name} failed", failure)
                // Leaving the row would show a clip with no file; the next start would drop it.
                item.rowId?.let { id -> runCatching { dropRow(id) } }
                "; not salvaged, the attempt failed: ${failure.message ?: failure.javaClass.simpleName}"
            }
            notes[item.noteIndex] = item.notePrefix + ending
        }

        // As phase one would have, had it decided these: a trip emptied by a refusal goes, with its
        // track, and a file that had no row joins a trip. Pruning and track deletion skip the trip
        // being recorded and this run's tracks. Grouping does not skip this run's clips, so it runs
        // only while nothing is being recorded; otherwise the clip is grouped at the next start.
        val tripsPruned = if (rowsDeleted > 0) {
            runCatching { trips.pruneEmpty() }.onFailure { Log.w(TAG, "could not prune empty trips", it) }.getOrDefault(0)
        } else {
            0
        }
        val tracksDeleted = if (rowsDeleted > 0) {
            runCatching { trips.deleteOrphanTracks() }.onFailure { Log.w(TAG, "could not delete orphan tracks", it) }.getOrDefault(0)
        } else {
            0
        }
        val tripsAssembled = if (orphansInserted > 0) {
            runCatching {
                val recording = storage.activeTripId != null ||
                    segments.unassigned().any { storage.isFromThisProcess(it.fileName) }
                if (recording) 0 else trips.assignUnassigned()
            }.onFailure { Log.w(TAG, "could not assign salvaged clips to trips", it) }.getOrDefault(0)
        } else {
            0
        }

        waiting.report.copy(
            notes = notes,
            salvaged = waiting.report.salvaged + salvaged,
            tripsPruned = waiting.report.tripsPruned + tripsPruned,
            tracksDeleted = waiting.report.tracksDeleted + tracksDeleted,
            tripsAssembled = waiting.report.tripsAssembled + tripsAssembled,
            salvagePending = 0,
        ).also { Log.i(TAG, "salvage: $it") }
    }

    /**
     * The clip whose settings stand in for the row of a truncated file the index had no row for.
     *
     * Nothing records what such a file was, so the settings of the complete clip nearest to it in
     * time stand in for its row: codec, frame size, frame rate, rotation and whether it had sound.
     * Those are what the recorder would have used unless a setting changed in between, and a wrong
     * guess is refused rather than believed: a different codec or an audio track does not parse
     * as the expected NAL units, a different frame size fails the final check.
     */
    private suspend fun templateFor(name: String, modifiedAtEpochMs: Long): SegmentEntity? =
        segments.recent(limit = MAX_ROWS_CHECKED)
            .filter { it.isComplete && it.fileName != name }
            .minByOrNull { abs(it.startedAtEpochMs - modifiedAtEpochMs) }

    /**
     * Indexes a salvaged file that had no row, from its template. The start time is the file's
     * modification time less its length, as for any adopted file. It is protected when it overlaps
     * an interrupted event -- as step 5 would have done had the row existed then -- or when a
     * protection sidecar of its name is found.
     */
    private suspend fun insertOrphan(item: PendingSalvage, rebuilt: Mp4Salvage.Outcome.Salvaged) {
        val template = checkNotNull(item.template) { "a file with no row is salvaged from a template" }
        val event = item.eventProtection
        val protectedMark = event != null || storage.hasProtectionSidecar(item.name)
        segments.insert(
            SegmentEntity(
                fileName = item.name,
                bucket = StorageBucket.Recordings.dirName,
                startedAtEpochMs = item.near - rebuilt.durationMs,
                durationMs = rebuilt.durationMs,
                sizeBytes = rebuilt.sizeBytes,
                widthPx = template.widthPx,
                heightPx = template.heightPx,
                rotationDegrees = template.rotationDegrees,
                codec = template.codec,
                bitrateBps = 0,
                frameRate = template.frameRate,
                hasAudio = false,
                cameraFacing = "recovered",
                profileLabel = "unknown$RECOVERED_SUFFIX",
                isProtected = protectedMark,
                protectionReason = when {
                    event != null -> event.reason
                    protectedMark -> "recovered marker"
                    else -> null
                },
                eventId = event?.event?.id,
                isComplete = true,
            ),
        )
    }

    /**
     * Complete clips that can lend [name] their decoder configuration: same codec and frame size,
     * on the disk, not being written, nearest in time first.
     */
    private suspend fun donorsFor(spec: Mp4Salvage.Spec, name: String, near: Long): List<File> =
        segments.recent(limit = MAX_ROWS_CHECKED).asSequence()
            .filter {
                it.isComplete && it.fileName != name && it.codec == spec.codecMime &&
                    it.widthPx == spec.widthPx && it.heightPx == spec.heightPx &&
                    !storage.isBeingWritten(it.fileName)
            }
            .sortedBy { abs(it.startedAtEpochMs - near) }
            .map { storage.segmentFile(it) }
            .filter { it.isFile }
            .take(MAX_DONORS)
            .toList()

    private fun specOf(entity: SegmentEntity) = Mp4Salvage.Spec(
        codecMime = entity.codec,
        widthPx = entity.widthPx,
        heightPx = entity.heightPx,
        frameRate = entity.frameRate,
        rotationDegrees = entity.rotationDegrees,
        hasAudio = entity.hasAudio,
    )

    /** The profile label of a salvaged clip: marked as recovered, once. */
    private fun recoveredLabel(label: String) =
        if (label.endsWith(RECOVERED_SUFFIX)) label else label + RECOVERED_SUFFIX

    /**
     * Indexes a file found on disk.
     *
     * Fields the file cannot tell us (codec profile label, camera facing) are recorded as
     * "recovered" rather than guessed, so diagnostics never present a reconstruction as a
     * measurement.
     */
    private suspend fun adopt(file: File, verdict: Mp4Verdict.Playable): Long? = runCatching {
        segments.insert(
            SegmentEntity(
                fileName = file.name,
                bucket = StorageBucket.Recordings.dirName,
                startedAtEpochMs = file.lastModified() - verdict.metadata.durationMs,
                durationMs = verdict.metadata.durationMs,
                sizeBytes = file.length(),
                widthPx = verdict.metadata.width,
                heightPx = verdict.metadata.height,
                rotationDegrees = verdict.metadata.rotationDegrees,
                codec = verdict.metadata.mimeType ?: "recovered",
                bitrateBps = verdict.metadata.bitrateBps,
                frameRate = verdict.metadata.captureFrameRate?.toInt() ?: 0,
                hasAudio = verdict.metadata.hasAudio,
                cameraFacing = "recovered",
                profileLabel = "recovered",
                isProtected = storage.hasProtectionSidecar(file.name),
                protectionReason = if (storage.hasProtectionSidecar(file.name)) "recovered marker" else null,
                isComplete = true,
            ),
        )
    }.getOrElse {
        Log.w(TAG, "could not adopt ${file.name}", it)
        null
    }

    companion object {
        private const val TAG = "RoadguardReconcile"

        /**
         * Upper bound on rows examined per pass.
         *
         * A full reconcile of tens of thousands of rows would delay the start of recording,
         * which is the one thing start-up must not do. Older rows are checked lazily by loop
         * deletion, which already tolerates a missing file.
         */
        const val MAX_ROWS_CHECKED = 2_000

        /** How many of the newest finished clips are checked for a lost tail. A few box reads each. */
        const val RECHECK_NEWEST = 3

        /**
         * Salvage attempts per start. Each copies a whole clip, a few seconds on a slow memory
         * card, while the first recording of the start may already be writing to the same card. A
         * crash leaves one clip without an index, a power cut at most two; the bound only matters
         * when something has gone wrong many times, and then the rest stay quarantined.
         */
        const val MAX_SALVAGES_PER_PASS = 3

        /** Ends a file's note in a phase-one report; [salvagePending] replaces it with the outcome. */
        const val SALVAGE_PENDING_NOTE = "; salvage pending"

        /** Complete clips tried as donors of a decoder configuration. */
        const val MAX_DONORS = 3

        /** Ends the profile label of a clip whose index was rebuilt; there is no column for it. */
        const val RECOVERED_SUFFIX = " (recovered)"
    }
}

data class ReconcileReport(
    val repairedIncomplete: Int,
    val quarantined: Int,
    val droppedRows: Int,
    val adoptedFiles: Int,
    val reprotected: Int,
    val closedEvents: Int,
    val notes: List<String>,
    /** Truncated clips whose index was rebuilt; their originals are also counted in [quarantined]. */
    val salvaged: Int = 0,
    /** Clips whose trip row had gone missing and were detached so they could be regrouped. */
    val orphansRehomed: Int = 0,
    val tripsAssembled: Int = 0,
    val tripsClosed: Int = 0,
    val tripsPruned: Int = 0,
    val tracksDeleted: Int = 0,
    /** Rows whose files were missing but were kept, because the folder held no earlier recording. */
    val keptMissing: Int = 0,
    /**
     * Quarantined files waiting for [StorageReconciler.salvagePending]: non-zero only in the report
     * of phase one, before the salvage pass has finished it.
     */
    val salvagePending: Int = 0,
) {
    val changedAnything: Boolean
        get() = repairedIncomplete + quarantined + droppedRows + adoptedFiles + reprotected + closedEvents +
            salvaged + orphansRehomed + tripsAssembled + tripsClosed + tripsPruned + tracksDeleted > 0

    fun summary(): String = if (!changedAnything) {
        notes.firstOrNull() ?: "Storage was consistent"
      } else {
        buildList {
            if (repairedIncomplete > 0) add("$repairedIncomplete recovered")
            if (adoptedFiles > 0) add("$adoptedFiles re-indexed")
            if (salvaged > 0) add("$salvaged salvaged from clips with no index")
            if (salvagePending > 0) add("$salvagePending waiting to be salvaged")
            if (reprotected > 0) add("$reprotected re-protected")
            if (quarantined > 0) add("$quarantined quarantined")
            if (droppedRows > 0) add("$droppedRows stale entries removed")
            if (keptMissing > 0) add("$keptMissing missing file(s) kept in the index")
            if (closedEvents > 0) add("$closedEvents interrupted event(s) closed")
            if (orphansRehomed > 0) add("$orphansRehomed clip(s) recovered from a missing trip")
            if (tripsAssembled > 0) add("$tripsAssembled clip(s) grouped into trips")
            if (tripsClosed > 0) add("$tripsClosed interrupted trip(s) closed")
            if (tripsPruned > 0) add("$tripsPruned empty trip(s) removed")
            if (tracksDeleted > 0) add("$tracksDeleted orphan track(s) deleted")
        }.joinToString(", ")
    }

    companion object {
        /** A pass that checked nothing, and says why. */
        fun skipped(reason: String): ReconcileReport = ReconcileReport(
            repairedIncomplete = 0,
            quarantined = 0,
            droppedRows = 0,
            adoptedFiles = 0,
            reprotected = 0,
            closedEvents = 0,
            notes = listOf(reason),
        )
    }
}
