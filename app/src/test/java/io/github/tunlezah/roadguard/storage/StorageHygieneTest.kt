package io.github.tunlezah.roadguard.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.data.RoadguardDatabase
import io.github.tunlezah.roadguard.data.SegmentEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.io.RandomAccessFile

/**
 * The storage manager's housekeeping, against a real (in-memory) index and a real folder:
 *
 *  * the loop deletes in the order clips were recorded, not the order their clocks claim;
 *  * a new segment is never handed a name that is already on the disk;
 *  * quarantine ages out after two weeks, gives way under pressure only after the loop has, and
 *    never gives up a protected clip on its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StorageHygieneTest {

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: RoadguardDatabase
    private lateinit var storage: StorageManager
    private lateinit var layout: StorageLayout

    private var wallNow = 1_000L * DAY
    private var elapsedNow = 10_000L

    @Before
    fun setUp() {
        database = RoadguardDatabase.createInMemory(context)
        layout = StorageLayout(context, folder.root)
        layout.ensureDirectories()
        storage = StorageManager(
            context,
            database.segments(),
            database.trips(),
            initialLayout = layout,
            wallClock = { wallNow },
            elapsedClock = { elapsedNow },
        )
    }

    @After
    fun tearDown() {
        database.close()
        ShadowStatFs.reset()
    }

    private suspend fun insertClip(name: String, startedAt: Long, sizeBytes: Long = 100 * MIB, protected: Boolean = false): Long {
        File(layout.recordings, name).writeBytes(ByteArray(16))
        return database.segments().insert(
            SegmentEntity(
                fileName = name,
                bucket = StorageBucket.Recordings.dirName,
                startedAtEpochMs = startedAt,
                durationMs = 180_000,
                sizeBytes = sizeBytes,
                widthPx = 1920,
                heightPx = 1080,
                rotationDegrees = 0,
                codec = "avc",
                bitrateBps = 8_000_000,
                frameRate = 30,
                hasAudio = false,
                cameraFacing = "back",
                profileLabel = "test",
                isProtected = protected,
                isComplete = true,
            ),
        )
    }

    /** A sparse file of [size] bytes in quarantine, last modified at [modifiedAt]. */
    private fun quarantined(name: String, size: Long, modifiedAt: Long): File =
        File(layout.quarantine, name).also { file ->
            RandomAccessFile(file, "rw").use { it.setLength(size) }
            file.setLastModified(modifiedAt)
        }

    private fun assessment(loopUsed: Long, free: Long, total: Long = 32 * GIB, requested: Long = 5 * GIB) =
        StorageBudget.evaluate(
            requestedBudgetBytes = requested,
            loopUsedBytes = loopUsed,
            protectedBytes = 0L,
            mapBytes = 0L,
            freeBytes = free,
            volumeTotalBytes = total,
            measuredBytesPerSecond = 0.0,
        )

    private fun registerVolume(total: Long, free: Long) {
        ShadowStatFs.registerStats(folder.root, (total / BLOCK).toInt(), (free / BLOCK).toInt(), (free / BLOCK).toInt())
    }

    // ── Deletion order ──────────────────────────────────────────────────────────────────

    @Test
    fun `the loop deletes the first recorded clips even when the clock went backwards`() = runBlocking<Unit> {
        // Recorded in this order; the clock was set back two hours before the third clip.
        val first = insertClip("RG_a.mp4", startedAt = 10 * HOUR)
        val second = insertClip("RG_b.mp4", startedAt = 10 * HOUR + 3 * MINUTE)
        val third = insertClip("RG_c.mp4", startedAt = 8 * HOUR)
        val fourth = insertClip("RG_d.mp4", startedAt = 8 * HOUR + 3 * MINUTE)
        val fifth = insertClip("RG_e.mp4", startedAt = 8 * HOUR + 6 * MINUTE)

        assertThat(database.segments().oldestUnprotected(limit = 10).map { it.id })
            .containsExactly(first, second, third, fourth, fifth).inOrder()

        // 500 MiB of loop on a volume with room for 400: 140 MiB has to go, which is two clips.
        val reserve = StorageBudget.reserveFor(32 * GIB)
        val needs = assessment(loopUsed = 500 * MIB, free = reserve - 100 * MIB)
        assertThat(needs.needsCleanup).isTrue()

        storage.runCleanup(needs)

        val left = database.segments().oldestUnprotected(limit = 10).map { it.fileName }
        assertThat(left).containsExactly("RG_c.mp4", "RG_d.mp4", "RG_e.mp4").inOrder()
        assertThat(File(layout.recordings, "RG_a.mp4").exists()).isFalse()
        assertThat(File(layout.recordings, "RG_e.mp4").exists()).isTrue()
    }

    @Test
    fun `a protected clip is never a cleanup candidate`() = runBlocking<Unit> {
        insertClip("RG_p.mp4", startedAt = 1L, protected = true)
        val loose = insertClip("RG_q.mp4", startedAt = 2L)

        assertThat(database.segments().oldestUnprotected(limit = 10).map { it.id }).containsExactly(loose)
    }

    // ── Segment names ───────────────────────────────────────────────────────────────────

    @Test
    fun `a taken segment name steps on rather than overwriting`() {
        val startedAt = 5 * HOUR
        val taken = StorageLayout.segmentFileName(startedAt, 1, StorageManager::fileTimestamp)
        File(layout.recordings, taken).writeText("earlier clip")

        val file = storage.createSegmentFile(startedAt, sequence = 1)

        assertThat(file.name).isNotEqualTo(taken)
        assertThat(file.exists()).isFalse()
        assertThat(File(layout.recordings, taken).readText()).isEqualTo("earlier clip")
    }

    @Test
    fun `a segment name is never one already on the disk, even when every ordinary name is taken`() {
        val startedAt = 5 * HOUR
        // Every name the ordinary search would try: the sequence and the hundred after it.
        for (step in 0..100) {
            File(layout.recordings, StorageLayout.segmentFileName(startedAt, 1L + step, StorageManager::fileTimestamp))
                .writeText("taken")
        }
        // And the first fallback, so the suffix has to count on as well.
        val base = File(StorageLayout.segmentFileName(startedAt, 1L, StorageManager::fileTimestamp))
        File(layout.recordings, "${base.nameWithoutExtension}-1.${base.extension}").writeText("taken")

        val file = storage.createSegmentFile(startedAt, sequence = 1)

        assertThat(file.exists()).isFalse()
        assertThat(file.name).isEqualTo("${base.nameWithoutExtension}-2.${base.extension}")
    }

    @Test
    fun `a track name is never one already on the disk either`() {
        val startedAt = 5 * HOUR
        for (step in 0..100) {
            File(layout.tracks, StorageLayout.trackFileName(startedAt + step * 1_000L, StorageManager::fileTimestamp))
                .writeText("taken")
        }

        val file = storage.createTrackFile(startedAt)

        assertThat(file.exists()).isFalse()
    }

    // ── Quarantine: age-out ─────────────────────────────────────────────────────────────

    @Test
    fun `quarantined files older than two weeks are deleted, younger ones kept`() {
        quarantined("old.mp4", 10, wallNow - 15 * DAY)
        quarantined("young.mp4", 10, wallNow - 13 * DAY)
        // A name this package never produces: the age-out goes by time alone.
        quarantined("salvage-original.bin", 10, wallNow - 20 * DAY)

        val outcome = storage.ageOutQuarantine()

        assertThat(outcome.filesDeleted).isEqualTo(2)
        assertThat(layout.quarantine.list()!!.toList()).containsExactly("young.mp4")
    }

    @Test
    fun `a quarantined clip that was protected is never aged out`() {
        quarantined("RG_impact.mp4", 10, wallNow - 30 * DAY)
        storage.writeProtectionSidecar("RG_impact.mp4", "impact", eventId = 7, atEpochMs = 1L)

        storage.ageOutQuarantine()

        assertThat(File(layout.quarantine, "RG_impact.mp4").exists()).isTrue()
    }

    @Test
    fun `quarantining restamps the file, so the two weeks start when it was held back`() {
        val clip = File(layout.recordings, "RG_late.mp4").apply {
            writeText("no index")
            setLastModified(wallNow - 40 * DAY)
        }

        val moved = storage.quarantine(clip)!!
        storage.ageOutQuarantine()

        assertThat(moved.exists()).isTrue()
        assertThat(moved.lastModified() / 1000).isEqualTo(wallNow / 1000)
    }

    @Test
    fun `refresh ages quarantine out at most once every six hours`() = runBlocking<Unit> {
        quarantined("first.mp4", 10, wallNow - 15 * DAY)
        storage.refresh(5 * GIB)
        assertThat(File(layout.quarantine, "first.mp4").exists()).isFalse()

        quarantined("second.mp4", 10, wallNow - 15 * DAY)
        elapsedNow += 5 * HOUR
        storage.refresh(5 * GIB)
        assertThat(File(layout.quarantine, "second.mp4").exists()).isTrue()

        elapsedNow += 1 * HOUR
        storage.refresh(5 * GIB)
        assertThat(File(layout.quarantine, "second.mp4").exists()).isFalse()
    }

    // ── Quarantine: storage pressure ────────────────────────────────────────────────────

    @Test
    fun `quarantine gives way only for what the loop could not free`() = runBlocking<Unit> {
        // Two clips, both kept as "the newest two": the loop can free nothing, and the volume is
        // 100 MiB under its reserve.
        insertClip("RG_1.mp4", startedAt = 1L, sizeBytes = 500 * MIB)
        insertClip("RG_2.mp4", startedAt = 2L, sizeBytes = 500 * MIB)
        val reserve = StorageBudget.reserveFor(32 * GIB)
        val needs = assessment(loopUsed = 1000 * MIB, free = reserve - 100 * MIB)
        assertThat(needs.needsCleanup).isTrue()
        quarantined("c.mp4", 60 * MIB, wallNow - 1 * DAY)
        quarantined("a.mp4", 60 * MIB, wallNow - 3 * DAY)
        quarantined("b.mp4", 60 * MIB, wallNow - 2 * DAY)

        val outcome = storage.runCleanup(needs)

        assertThat(outcome.filesDeleted).isEqualTo(0)
        assertThat(outcome.quarantineFilesDeleted).isEqualTo(2)
        assertThat(layout.quarantine.list()!!.toList()).containsExactly("c.mp4")
        assertThat(database.segments().count()).isEqualTo(2)
    }

    @Test
    fun `quarantine is untouched when the loop frees enough`() = runBlocking<Unit> {
        for (i in 1..6) insertClip("RG_$i.mp4", startedAt = i.toLong(), sizeBytes = 200 * MIB)
        val reserve = StorageBudget.reserveFor(32 * GIB)
        val needs = assessment(loopUsed = 1200 * MIB, free = reserve - 100 * MIB)
        quarantined("a.mp4", 60 * MIB, wallNow - 3 * DAY)

        val outcome = storage.runCleanup(needs)

        assertThat(outcome.filesDeleted).isGreaterThan(0)
        assertThat(outcome.quarantineFilesDeleted).isEqualTo(0)
        assertThat(File(layout.quarantine, "a.mp4").exists()).isTrue()
    }

    @Test
    fun `the pressure trim never takes a protected quarantined clip`() = runBlocking<Unit> {
        insertClip("RG_1.mp4", startedAt = 1L, sizeBytes = 500 * MIB)
        insertClip("RG_2.mp4", startedAt = 2L, sizeBytes = 500 * MIB)
        val reserve = StorageBudget.reserveFor(32 * GIB)
        val needs = assessment(loopUsed = 1000 * MIB, free = reserve - 100 * MIB)
        quarantined("RG_old.mp4", 200 * MIB, wallNow - 9 * DAY)
        storage.writeProtectionSidecar("RG_old.mp4", "impact", eventId = 1, atEpochMs = 1L)
        quarantined("b.mp4", 60 * MIB, wallNow - 2 * DAY)

        val outcome = storage.runCleanup(needs)

        // The unprotected file alone cannot cover 100 MiB, so nothing is given up for nothing.
        assertThat(outcome.quarantineFilesDeleted).isEqualTo(0)
        assertThat(File(layout.quarantine, "RG_old.mp4").exists()).isTrue()
        assertThat(File(layout.quarantine, "b.mp4").exists()).isTrue()
    }

    @Test
    fun `refresh frees quarantine when no loop could ever be viable, and not otherwise`() = runBlocking<Unit> {
        val total = 32 * GIB
        val reserve = StorageBudget.reserveFor(total)
        // No loop at all and 100 MiB above the reserve: recording is refused, and no clip can help.
        registerVolume(total, free = reserve + 100 * MIB)
        quarantined("a.mp4", 60 * MIB, wallNow - 4 * DAY)
        quarantined("b.mp4", 60 * MIB, wallNow - 3 * DAY)
        quarantined("c.mp4", 60 * MIB, wallNow - 2 * DAY)
        quarantined("d.mp4", 60 * MIB, wallNow - 1 * DAY)

        storage.refresh(5 * GIB)

        // 156 MiB short of a viable loop: the three oldest go, the newest stays.
        assertThat(layout.quarantine.list()!!.toList()).containsExactly("d.mp4")
    }

    @Test
    fun `refresh leaves quarantine alone when the loop can make the room`() = runBlocking<Unit> {
        val total = 32 * GIB
        val reserve = StorageBudget.reserveFor(total)
        for (i in 1..10) insertClip("RG_$i.mp4", startedAt = i.toLong(), sizeBytes = 400 * MIB)
        // Under the reserve, but four gigabytes of loop stand in front of quarantine.
        registerVolume(total, free = reserve - 500 * MIB)
        quarantined("a.mp4", 600 * MIB, wallNow - 4 * DAY)

        val assessment = storage.refresh(5 * GIB)

        assertThat(assessment.needsCleanup).isTrue()
        assertThat(File(layout.quarantine, "a.mp4").exists()).isTrue()
    }

    @Test
    fun `the user can empty quarantine, protected files included`() {
        quarantined("a.mp4", 10, wallNow)
        quarantined("RG_kept.mp4", 20, wallNow)
        storage.writeProtectionSidecar("RG_kept.mp4", "manual", eventId = null, atEpochMs = 1L)

        val outcome = storage.deleteAllQuarantined()

        assertThat(outcome.filesDeleted).isEqualTo(2)
        assertThat(outcome.bytesFreed).isEqualTo(30)
        assertThat(outcome.failed).isEqualTo(0)
        assertThat(layout.quarantine.list()!!.toList()).isEmpty()
        // The marker for footage that no longer exists anywhere goes with it.
        assertThat(storage.hasProtectionSidecar("RG_kept.mp4")).isFalse()
    }

    // ── Quarantine: protection under a numbered name, and after salvage ─────────────────

    /** A clip of [name] quarantined through [StorageManager.quarantine], as the reconciler does. */
    private fun quarantineClip(name: String, lastWritten: Long = wallNow - 1 * DAY): File {
        val clip = File(layout.recordings, name).apply {
            writeText("no index")
            setLastModified(lastWritten)
        }
        return storage.quarantine(clip)!!
    }

    @Test
    fun `a protected clip quarantined under a numbered name is never aged out or sacrificed`() = runBlocking<Unit> {
        // An earlier file of the same name already sits in quarantine, so this one becomes X.1.mp4;
        // its sidecar is still named after the clip.
        quarantined("RG_x.mp4", 10, wallNow)
        val moved = quarantineClip("RG_x.mp4")
        assertThat(moved.name).isEqualTo("RG_x.1.mp4")
        storage.writeProtectionSidecar("RG_x.mp4", "impact", eventId = 3, atEpochMs = 1L)

        wallNow += 30 * DAY
        storage.ageOutQuarantine()
        assertThat(moved.exists()).isTrue()

        // Under pressure, too: two clips the loop keeps, 100 MiB short of the reserve, and the
        // protected file is the only thing quarantine could give.
        File(layout.quarantine, "RG_x.mp4").delete()
        RandomAccessFile(moved, "rw").use { it.setLength(200 * MIB) }
        insertClip("RG_1.mp4", startedAt = 1L, sizeBytes = 500 * MIB)
        insertClip("RG_2.mp4", startedAt = 2L, sizeBytes = 500 * MIB)
        val reserve = StorageBudget.reserveFor(32 * GIB)
        val outcome = storage.runCleanup(assessment(loopUsed = 1000 * MIB, free = reserve - 100 * MIB))

        assertThat(outcome.quarantineFilesDeleted).isEqualTo(0)
        assertThat(moved.exists()).isTrue()
    }

    @Test
    fun `a protected original whose clip was salvaged ages out like any other`() {
        val moved = quarantineClip("RG_s.mp4")
        storage.writeProtectionSidecar("RG_s.mp4", "impact", eventId = 4, atEpochMs = 1L)
        // Salvage wrote a playable copy under the clip's own name; the sidecar protects that now.
        File(layout.recordings, "RG_s.mp4").writeText("rebuilt")

        wallNow += 13 * DAY
        storage.ageOutQuarantine()
        assertThat(moved.exists()).isTrue()

        wallNow += 2 * DAY
        storage.ageOutQuarantine()
        assertThat(moved.exists()).isFalse()
        // The copy and its protection are untouched.
        assertThat(File(layout.recordings, "RG_s.mp4").exists()).isTrue()
        assertThat(storage.hasProtectionSidecar("RG_s.mp4")).isTrue()
    }

    @Test
    fun `a protected original whose clip was salvaged gives way under pressure`() = runBlocking<Unit> {
        insertClip("RG_1.mp4", startedAt = 1L, sizeBytes = 500 * MIB)
        insertClip("RG_2.mp4", startedAt = 2L, sizeBytes = 500 * MIB)
        val reserve = StorageBudget.reserveFor(32 * GIB)
        quarantined("RG_old.mp4", 200 * MIB, wallNow - 9 * DAY)
        storage.writeProtectionSidecar("RG_old.mp4", "impact", eventId = 1, atEpochMs = 1L)
        File(layout.recordings, "RG_old.mp4").writeText("rebuilt")

        val outcome = storage.runCleanup(assessment(loopUsed = 1000 * MIB, free = reserve - 100 * MIB))

        assertThat(outcome.quarantineFilesDeleted).isEqualTo(1)
        assertThat(File(layout.quarantine, "RG_old.mp4").exists()).isFalse()
        assertThat(File(layout.recordings, "RG_old.mp4").exists()).isTrue()
        assertThat(storage.hasProtectionSidecar("RG_old.mp4")).isTrue()
    }

    @Test
    fun `emptying quarantine keeps the protection of a salvaged copy`() {
        quarantineClip("RG_s.mp4")
        storage.writeProtectionSidecar("RG_s.mp4", "impact", eventId = 4, atEpochMs = 1L)
        File(layout.recordings, "RG_s.mp4").writeText("rebuilt")

        val outcome = storage.deleteAllQuarantined()

        assertThat(outcome.filesDeleted).isEqualTo(1)
        assertThat(layout.quarantine.list()!!.toList()).isEmpty()
        assertThat(storage.hasProtectionSidecar("RG_s.mp4")).isTrue()
    }

    @Test
    fun `emptying quarantine removes the sidecar of a numbered file whose clip is gone`() {
        // Only the numbered file is left in quarantine, so only the name mapping finds the clip.
        quarantined("RG_x.mp4", 10, wallNow)
        val moved = quarantineClip("RG_x.mp4")
        File(layout.quarantine, "RG_x.mp4").delete()
        assertThat(moved.name).isEqualTo("RG_x.1.mp4")
        storage.writeProtectionSidecar("RG_x.mp4", "manual", eventId = null, atEpochMs = 1L)

        val outcome = storage.deleteAllQuarantined()

        assertThat(outcome.filesDeleted).isEqualTo(1)
        assertThat(storage.hasProtectionSidecar("RG_x.mp4")).isFalse()
    }

    // ── Quarantine: a volume that refuses the restamp ───────────────────────────────────

    private fun storageRefusingTimestamps() = StorageManager(
        context,
        database.segments(),
        database.trips(),
        initialLayout = layout,
        wallClock = { wallNow },
        elapsedClock = { elapsedNow },
        setModifiedTime = { _, _ -> false },
    )

    @Test
    fun `when the restamp is refused the two weeks still run from the day of quarantine`() {
        val refusing = storageRefusingTimestamps()
        // Last written forty days ago, and the volume will not change that.
        val clip = File(layout.recordings, "RG_old.mp4").apply {
            writeText("no index")
            setLastModified(wallNow - 40 * DAY)
        }
        val quarantinedAt = wallNow

        val moved = refusing.quarantine(clip)!!
        assertThat(moved.lastModified()).isLessThan(quarantinedAt - 14 * DAY)

        refusing.ageOutQuarantine()
        assertThat(moved.exists()).isTrue()

        wallNow = quarantinedAt + 14 * DAY
        refusing.ageOutQuarantine()
        assertThat(moved.exists()).isTrue()

        wallNow = quarantinedAt + 14 * DAY + 1
        val outcome = refusing.ageOutQuarantine()
        assertThat(outcome.filesDeleted).isEqualTo(1)
        assertThat(moved.exists()).isFalse()
        // The marker goes with its file.
        assertThat(layout.quarantine.list()!!.toList()).isEmpty()
    }

    @Test
    fun `a quarantine marker is never counted or listed as footage`() {
        val refusing = storageRefusingTimestamps()
        val clip = File(layout.recordings, "RG_m.mp4").apply {
            writeText("0123456789")
            setLastModified(wallNow - 40 * DAY)
        }

        val moved = refusing.quarantine(clip)!!

        assertThat(File(layout.quarantine, StorageLayout.quarantineMarkerName(moved.name)).exists()).isTrue()
        val listed = refusing.quarantinedFiles()
        assertThat(listed.map { it.name }).containsExactly("RG_m.mp4")
        assertThat(listed.single().sizeBytes).isEqualTo(10)
        assertThat(listed.single().modifiedEpochMs).isEqualTo(wallNow)

        val outcome = refusing.deleteAllQuarantined()
        assertThat(outcome.filesDeleted).isEqualTo(1)
        assertThat(outcome.bytesFreed).isEqualTo(10)
        assertThat(layout.quarantine.list()!!.toList()).isEmpty()
    }

    @Test
    fun `a successful restamp leaves no marker, and clears a stale one`() {
        File(layout.quarantine, StorageLayout.quarantineMarkerName("RG_n.mp4")).writeText("1")
        val clip = File(layout.recordings, "RG_n.mp4").apply { writeText("x") }

        val moved = storage.quarantine(clip)!!

        assertThat(layout.quarantine.list()!!.toList()).containsExactly(moved.name)
        assertThat(storage.quarantinedFiles().single().modifiedEpochMs / 1000).isEqualTo(wallNow / 1000)
    }

    @Test
    fun `a marker whose file has gone is cleared by the age-out`() {
        File(layout.quarantine, StorageLayout.quarantineMarkerName("RG_gone.mp4")).writeText("${wallNow - DAY}")
        quarantined("RG_kept.mp4", 10, wallNow)
        File(layout.quarantine, StorageLayout.quarantineMarkerName("RG_kept.mp4")).writeText("$wallNow")

        storage.ageOutQuarantine()

        assertThat(layout.quarantine.list()!!.toList())
            .containsExactly("RG_kept.mp4", StorageLayout.quarantineMarkerName("RG_kept.mp4"))
    }

    private companion object {
        const val MIB = 1024L * 1024
        const val GIB = 1024L * MIB
        const val BLOCK = 4096L
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }
}
