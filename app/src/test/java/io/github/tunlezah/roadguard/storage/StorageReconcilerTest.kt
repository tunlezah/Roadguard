package io.github.tunlezah.roadguard.storage

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.github.tunlezah.roadguard.data.EventEntity
import io.github.tunlezah.roadguard.data.EventKind
import io.github.tunlezah.roadguard.data.EventState
import io.github.tunlezah.roadguard.data.RoadguardDatabase
import io.github.tunlezah.roadguard.data.SegmentDao
import io.github.tunlezah.roadguard.data.SegmentEntity
import io.github.tunlezah.roadguard.data.TripEntity
import io.github.tunlezah.roadguard.data.TripState
import io.github.tunlezah.roadguard.map.PlaceLookup
import io.github.tunlezah.roadguard.trip.PlaceNames
import io.github.tunlezah.roadguard.trip.TripRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Start-up reconciliation against a real (in-memory) Room database and a real temporary
 * filesystem, under Robolectric.
 *
 * The case that matters most is the one a flat battery produced in the field: the index was
 * compared with a recordings folder that held nothing -- the volume was not the one the rows were
 * written to, or was not ready yet -- and every row was dropped, taking the trips, the tracks and
 * the protection marks with it while the footage sat on the disk. The first tests pin that a
 * folder with no earlier recording never empties the index, and that an unreadable folder stops
 * the pass altogether. The rest pin the repairs that are meant to happen: an interrupted clip is
 * recovered or quarantined by what its file contains, a finished clip whose end never reached the
 * disk is quarantined rather than listed as playable, and a file the index lost is adopted. A
 * quarantined clip that holds real H.264 video is then salvaged into a playable copy, and one that
 * salvage has any doubt about -- the zero-filled stand-ins most tests here use, or a clip with sound
 * -- stays quarantined exactly as before.
 *
 * `MediaMetadataRetriever` is a shadow here, so a file is declared playable by registering a
 * duration for its path; the box scan that decides "index present or not" runs on real bytes.
 * Each test records into a temporary folder of its own rather than Robolectric's shared
 * external-storage stand-in, so nothing another test wrote or removed can reach it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StorageReconcilerTest {

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: RoadguardDatabase
    private lateinit var storage: StorageManager
    private lateinit var reconciler: StorageReconciler

    @Before
    fun setUp() {
        database = RoadguardDatabase.createInMemory(context)
        storage = StorageManager(
            context,
            database.segments(),
            database.trips(),
            initialLayout = StorageLayout(context, folder.root),
        )
        val places = object : PlaceLookup {
            override val isAvailable: Boolean = false
            override suspend fun resolve(latitude: Double, longitude: Double): PlaceNames? = null
        }
        val trips = TripRepository(database.trips(), database.segments(), storage, places)
        reconciler = StorageReconciler(storage, database.segments(), database.events(), trips)
    }

    @After
    fun tearDown() {
        database.close()
        ShadowMediaMetadataRetriever.reset()
    }

    // ── The index survives an empty or unreadable folder ────────────────────────────────

    @Test
    fun `rows whose files are missing are kept while the folder holds no earlier recording`() = runTest {
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L))
        insert(row("RG_2.mp4", complete = true, startedAt = 2_000L))
        insert(row("RG_3.mp4", complete = false, startedAt = 3_000L))

        val report = reconciler.reconcile()

        assertThat(database.segments().count()).isEqualTo(3)
        assertWithMessage(report.toString()).that(report.droppedRows).isEqualTo(0)
        assertWithMessage(report.toString()).that(report.keptMissing).isEqualTo(3)
        assertThat(report.summary()).contains("kept")
    }

    @Test
    fun `nothing is checked when the recordings folder cannot be read`() = runTest {
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L))
        // A file where the directory should be: listing it fails, as it does on a volume that
        // is not ready or a card that came back read-only.
        val recordings = storage.layout.recordings
        recordings.deleteRecursively()
        recordings.writeText("not a directory")
        try {
            val report = reconciler.reconcile()

            assertThat(database.segments().count()).isEqualTo(1)
            assertWithMessage(report.toString()).that(report.changedAnything).isFalse()
            assertThat(report.notes.single()).contains("could not be read")
        } finally {
            recordings.delete()
        }
    }

    @Test
    fun `nothing is checked while the chosen volume is not mounted`() = runTest {
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L))
        storage.useVolume("/definitely/not/a/mounted/volume")

        val report = reconciler.reconcile()

        assertThat(database.segments().count()).isEqualTo(1)
        assertWithMessage(report.toString()).that(report.changedAnything).isFalse()
        assertThat(report.notes.single()).contains("not mounted")
    }

    @Test
    fun `a missing file is dropped once other recordings are present`() = runTest {
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L))
        insert(row("RG_2.mp4", complete = true, startedAt = 2_000L))
        writePlayable("RG_2.mp4")

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.droppedRows).isEqualTo(1)
        assertWithMessage(report.toString()).that(report.keptMissing).isEqualTo(0)
        assertThat(database.segments().allFileNames()).containsExactly("RG_2.mp4")
    }

    // ── Interrupted and truncated clips ─────────────────────────────────────────────────

    @Test
    fun `an interrupted clip whose file is whole is recovered into the index`() = runTest {
        insert(row("RG_1.mp4", complete = false, startedAt = 1_000L))
        writePlayable("RG_1.mp4")

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.repairedIncomplete).isEqualTo(1)
        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(0)
        val repaired = database.segments().byFileName("RG_1.mp4")!!
        assertThat(repaired.isComplete).isTrue()
        assertThat(repaired.durationMs).isEqualTo(180_000L)
    }

    @Test
    fun `an interrupted clip with no index is quarantined, never deleted`() = runTest {
        insert(row("RG_1.mp4", complete = false, startedAt = 1_000L))
        val file = writeTruncated("RG_1.mp4")

        val report = reconcileAndSalvage()

        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(1)
        assertThat(database.segments().count()).isEqualTo(0)
        assertThat(file.exists()).isFalse()
        assertThat(File(storage.layout.quarantine, "RG_1.mp4").length()).isGreaterThan(0L)
    }

    @Test
    fun `a finished clip whose end never reached the disk is quarantined, and the one before it kept`() = runTest {
        // The last clip of a drive that ended with the power: its row says complete, its file
        // stops before the index. Listing it as playable would only fail in the player.
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L))
        insert(row("RG_2.mp4", complete = true, startedAt = 2_000L))
        writePlayable("RG_1.mp4")
        writeTruncated("RG_2.mp4")

        val report = reconcileAndSalvage()

        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(1)
        assertThat(report.notes.single()).contains("lost with the power")
        assertThat(database.segments().allFileNames()).containsExactly("RG_1.mp4")
        assertThat(File(storage.layout.quarantine, "RG_2.mp4").exists()).isTrue()
    }

    @Test
    fun `a finished clip with an index is left alone even when its metadata cannot be read`() = runTest {
        // No duration registered for this file: the retriever fails, as it might for a moment
        // on a real device. The structure is whole, so the clip stays where it is.
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L))
        val file = File(storage.layout.recordings, "RG_1.mp4").apply { writeBytes(mp4(withIndex = true)) }

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(0)
        assertThat(file.exists()).isTrue()
        assertThat(database.segments().count()).isEqualTo(1)
    }

    @Test
    fun `an interrupted clip that is whole but unreadable right now is left exactly as it is`() = runTest {
        // Index and media present, metadata read failing: nothing is moved and nothing dropped.
        insert(row("RG_1.mp4", complete = false, startedAt = 1_000L))
        val file = File(storage.layout.recordings, "RG_1.mp4").apply { writeBytes(mp4(withIndex = true)) }

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(0)
        assertWithMessage(report.toString()).that(report.repairedIncomplete).isEqualTo(0)
        assertThat(file.exists()).isTrue()
        assertThat(database.segments().byFileName("RG_1.mp4")).isNotNull()
        assertThat(report.notes.single()).contains("left for the next start")
    }

    @Test
    fun `a finished clip whose index was cut short is quarantined`() = runTest {
        // The power went during the last write: the index box is there, but not all of it.
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L))
        insert(row("RG_2.mp4", complete = true, startedAt = 2_000L))
        writePlayable("RG_1.mp4")
        val whole = mp4(withIndex = true)
        File(storage.layout.recordings, "RG_2.mp4").writeBytes(whole.copyOf(whole.size - 4))

        val report = reconcileAndSalvage()

        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(1)
        assertThat(database.segments().allFileNames()).containsExactly("RG_1.mp4")
    }

    // ── Files the index lost ────────────────────────────────────────────────────────────

    @Test
    fun `a playable file the index does not know about is adopted`() = runTest {
        writePlayable("RG_lost.mp4")

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.adoptedFiles).isEqualTo(1)
        val adopted = database.segments().byFileName("RG_lost.mp4")!!
        assertThat(adopted.isComplete).isTrue()
        assertThat(adopted.profileLabel).isEqualTo("recovered")
    }

    @Test
    fun `an unindexed file that is whole but unreadable right now is left in place`() = runTest {
        val file = File(storage.layout.recordings, "RG_lost.mp4").apply { writeBytes(mp4(withIndex = true)) }

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(0)
        assertWithMessage(report.toString()).that(report.adoptedFiles).isEqualTo(0)
        assertThat(file.exists()).isTrue()
        assertThat(database.segments().count()).isEqualTo(0)
    }

    @Test
    fun `an unindexed file the platform cannot read is adopted when its own index states a duration`() = runTest {
        // No shadow metadata for this path: the platform's reader "fails" every time, as it does
        // for some real files. Only the file's movie header knows the clip is three minutes long.
        File(storage.layout.recordings, "RG_lost.mp4").writeBytes(mp4(withIndex = true, statedDurationMs = 180_000L))

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.adoptedFiles).isEqualTo(1)
        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(0)
        val adopted = database.segments().byFileName("RG_lost.mp4")!!
        assertThat(adopted.isComplete).isTrue()
        assertThat(adopted.durationMs).isEqualTo(180_000L)
    }

    @Test
    fun `a truncated file the index does not know about is quarantined`() = runTest {
        writeTruncated("RG_lost.mp4")

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(1)
        assertWithMessage(report.toString()).that(report.adoptedFiles).isEqualTo(0)
        assertThat(File(storage.layout.quarantine, "RG_lost.mp4").exists()).isTrue()
    }

    // ── Clips with no index are salvaged ────────────────────────────────────────────────
    //
    // The salvaged copy is checked with Mp4Inspector, whose platform reader is a shadow here: a
    // test declares what that reader will say about the copy -- its metadata, and a decoded first
    // frame -- by registering them for the path salvage writes it to before the check. Salvage is
    // the second phase of start-up repair, so these tests run both phases, as the app does.

    @Test
    fun `an interrupted clip with no index is salvaged from a donor, and its original kept in quarantine`() = runTest {
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = 1_000L))
        File(storage.layout.recordings, "RG_0.mp4").writeBytes(fixture())
        insert(salvageRow("RG_1.mp4", complete = false, startedAt = 5_000L))
        val truncated = writeFixtureCut("RG_1.mp4")
        platformWillRead("RG_1.mp4")

        val report = reconcileAndSalvage()

        assertWithMessage(report.toString()).that(report.salvaged).isEqualTo(1)
        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(1)
        assertThat(report.summary()).contains("1 salvaged")
        assertThat(report.notes.single()).contains("salvaged 59 frames")
        val row = database.segments().byFileName("RG_1.mp4")!!
        assertThat(row.isComplete).isTrue()
        assertThat(row.profileLabel).isEqualTo("test (recovered)")
        assertThat(row.durationMs).isEqualTo(59 * 1_000L / 15)
        val rebuilt = File(storage.layout.recordings, "RG_1.mp4")
        assertThat(Mp4Inspector.hasWholeIndex(Mp4Inspector.topLevelBoxes(rebuilt))).isTrue()
        assertThat(row.sizeBytes).isEqualTo(rebuilt.length())
        // The original, untouched, in quarantine.
        assertThat(File(storage.layout.quarantine, "RG_1.mp4").readBytes()).isEqualTo(truncated)
    }

    @Test
    fun `a clip recorded with sound is quarantined and not salvaged`() = runTest {
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = 1_000L))
        File(storage.layout.recordings, "RG_0.mp4").writeBytes(fixture())
        insert(salvageRow("RG_1.mp4", complete = false, startedAt = 5_000L).copy(hasAudio = true))
        writeFixtureCut("RG_1.mp4")
        platformWillRead("RG_1.mp4")

        val report = reconcileAndSalvage()

        assertWithMessage(report.toString()).that(report.salvaged).isEqualTo(0)
        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(1)
        assertThat(report.notes.single()).contains("audio")
        assertThat(database.segments().byFileName("RG_1.mp4")).isNull()
        assertThat(File(storage.layout.recordings, "RG_1.mp4").exists()).isFalse()
        assertThat(File(storage.layout.quarantine, "RG_1.mp4").exists()).isTrue()
    }

    @Test
    fun `a finished clip whose end never reached the disk is salvaged and keeps its row`() = runTest {
        insert(salvageRow("RG_1.mp4", complete = true, startedAt = 1_000L))
        File(storage.layout.recordings, "RG_1.mp4").writeBytes(fixture())
        val id = insert(salvageRow("RG_2.mp4", complete = true, startedAt = 5_000L))
        writeFixtureCut("RG_2.mp4")
        platformWillRead("RG_2.mp4")

        val report = reconcileAndSalvage()

        assertWithMessage(report.toString()).that(report.salvaged).isEqualTo(1)
        assertThat(report.notes.single()).contains("lost with the power")
        val row = database.segments().byFileName("RG_2.mp4")!!
        assertThat(row.id).isEqualTo(id)
        assertThat(row.profileLabel).isEqualTo("test (recovered)")
        assertThat(File(storage.layout.quarantine, "RG_2.mp4").exists()).isTrue()
        assertThat(Mp4Inspector.hasWholeIndex(Mp4Inspector.topLevelBoxes(File(storage.layout.recordings, "RG_2.mp4")))).isTrue()
    }

    @Test
    fun `a truncated file the index does not know about is salvaged with the settings of the clip nearest it`() = runTest {
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = 1_000L))
        File(storage.layout.recordings, "RG_0.mp4").writeBytes(fixture())
        writeFixtureCut("RG_lost.mp4")
        platformWillRead("RG_lost.mp4")

        val report = reconcileAndSalvage()

        assertWithMessage(report.toString()).that(report.salvaged).isEqualTo(1)
        val row = database.segments().byFileName("RG_lost.mp4")!!
        assertThat(row.isComplete).isTrue()
        assertThat(row.profileLabel).isEqualTo("unknown (recovered)")
        assertThat(row.codec).isEqualTo("video/avc")
        assertThat(row.frameRate).isEqualTo(15)
        assertThat(File(storage.layout.quarantine, "RG_lost.mp4").exists()).isTrue()
    }

    @Test
    fun `a copy an interrupted salvage left behind is cleared`() = runTest {
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L))
        writePlayable("RG_1.mp4")
        val leftover = File(storage.layout.recordings, "RG_2.mp4${Mp4Salvage.WORK_SUFFIX}").apply { writeBytes(ByteArray(100)) }

        reconciler.reconcile()

        assertThat(leftover.exists()).isFalse()
        assertThat(File(storage.layout.recordings, "RG_1.mp4").exists()).isTrue()
    }

    // ── Two phases: the index first, the copies after the recorder is released ──────────

    @Test
    fun `phase one copies nothing and keeps the rows of clips waiting for salvage, incomplete`() = runTest {
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = 1_000L))
        recording("RG_0.mp4").writeBytes(fixture())
        val finishedId = insert(salvageRow("RG_1.mp4", complete = true, startedAt = 5_000L))
        val finishedCut = writeFixtureCut("RG_1.mp4")
        platformWillRead("RG_1.mp4")
        val interruptedId = insert(salvageRow("RG_2.mp4", complete = false, startedAt = 9_000L))
        val interruptedCut = writeFixtureCut("RG_2.mp4")
        platformWillRead("RG_2.mp4")

        val report = reconciler.reconcile()

        for ((name, cut, id) in listOf(Triple("RG_1.mp4", finishedCut, finishedId), Triple("RG_2.mp4", interruptedCut, interruptedId))) {
            assertWithMessage(name).that(recording(name).exists()).isFalse()
            assertWithMessage(name).that(Mp4Salvage.workFileFor(recording(name)).exists()).isFalse()
            assertWithMessage(name).that(quarantined(name).readBytes()).isEqualTo(cut)
            val row = database.segments().byFileName(name)!!
            assertWithMessage(name).that(row.id).isEqualTo(id)
            assertWithMessage(name).that(row.isComplete).isFalse()
            assertWithMessage(name).that(row.profileLabel).isEqualTo("test")
            assertWithMessage(report.toString())
                .that(report.notes.single { it.startsWith(name) }).endsWith(StorageReconciler.SALVAGE_PENDING_NOTE)
        }
        assertWithMessage(report.toString()).that(report.salvaged).isEqualTo(0)
        assertWithMessage(report.toString()).that(report.salvagePending).isEqualTo(2)
        assertWithMessage(report.toString()).that(report.quarantined).isEqualTo(2)
        assertWithMessage(report.toString()).that(report.droppedRows).isEqualTo(0)
        assertThat(report.summary()).contains("2 waiting to be salvaged")

        val final = reconciler.salvagePending()!!

        assertWithMessage(final.toString()).that(final.salvaged).isEqualTo(2)
        assertWithMessage(final.toString()).that(final.salvagePending).isEqualTo(0)
        assertThat(final.notes).hasSize(2)
        assertThat(final.notes.none { it.contains(StorageReconciler.SALVAGE_PENDING_NOTE) }).isTrue()
        assertThat(final.notes.single { it.startsWith("RG_1.mp4") }).contains("lost with the power")
        assertThat(final.notes.single { it.startsWith("RG_1.mp4") }).contains("salvaged 59 frames")
        assertThat(final.notes.single { it.startsWith("RG_2.mp4") }).contains("salvaged 59 frames")
        for (name in listOf("RG_1.mp4", "RG_2.mp4")) {
            val row = database.segments().byFileName(name)!!
            assertThat(row.isComplete).isTrue()
            assertThat(row.profileLabel).isEqualTo("test (recovered)")
            assertThat(Mp4Inspector.hasWholeIndex(Mp4Inspector.topLevelBoxes(recording(name)))).isTrue()
        }
        // Taken once: a second call has nothing to do.
        assertThat(reconciler.salvagePending()).isNull()
    }

    @Test
    fun `a refusal in phase two drops the row and the trip it leaves empty`() = runTest {
        val tripId = database.trips().insert(
            TripEntity(startedAtEpochMs = 5_000L, endedAtEpochMs = 9_000L, state = TripState.Closed.name),
        )
        insert(salvageRow("RG_1.mp4", complete = false, startedAt = 5_000L).copy(hasAudio = true, tripId = tripId))
        writeFixtureCut("RG_1.mp4")

        val phaseOne = reconciler.reconcile()

        // While the salvage is pending, the row holds its trip.
        assertWithMessage(phaseOne.toString()).that(phaseOne.tripsPruned).isEqualTo(0)
        assertThat(database.trips().byId(tripId)).isNotNull()
        assertThat(database.segments().byFileName("RG_1.mp4")!!.tripId).isEqualTo(tripId)

        val final = reconciler.salvagePending()!!

        assertWithMessage(final.toString()).that(final.salvaged).isEqualTo(0)
        assertThat(final.notes.single()).contains("not salvaged")
        assertThat(final.notes.single()).contains("audio")
        assertThat(database.segments().byFileName("RG_1.mp4")).isNull()
        assertThat(database.trips().byId(tripId)).isNull()
        assertWithMessage(final.toString()).that(final.tripsPruned).isEqualTo(1)
        assertThat(quarantined("RG_1.mp4").exists()).isTrue()
    }

    @Test
    fun `a clip protected while it is being salvaged stays protected and is marked recovered`() = runTest {
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = 1_000L))
        recording("RG_0.mp4").writeBytes(fixture())
        val id = insert(salvageRow("RG_1.mp4", complete = false, startedAt = 5_000L))
        writeFixtureCut("RG_1.mp4")
        platformWillRead("RG_1.mp4")
        // Protected between the phases, and again -- for a different reason -- in the last moment
        // before the salvaged row is written, after phase two has read the row for its label.
        val live = database.segments()
        val dao = object : SegmentDao by live {
            override suspend fun markSalvaged(id: Long, durationMs: Long, sizeBytes: Long, profileLabel: String): Int {
                live.protect(listOf(id), reason = "manual", eventId = null)
                return live.markSalvaged(id, durationMs, sizeBytes, profileLabel)
            }
        }
        val raced = reconcilerOver(dao)

        val phaseOne = raced.reconcile()
        assertWithMessage(phaseOne.toString()).that(phaseOne.salvagePending).isEqualTo(1)
        live.protect(listOf(id), reason = "impact", eventId = null)
        val final = raced.salvagePending()!!

        assertWithMessage(final.toString()).that(final.salvaged).isEqualTo(1)
        val row = live.byId(id)!!
        assertThat(row.isProtected).isTrue()
        assertThat(row.protectionReason).isEqualTo("manual")
        assertThat(row.isComplete).isTrue()
        assertThat(row.profileLabel).isEqualTo("test (recovered)")
        assertThat(row.durationMs).isEqualTo(59 * 1_000L / 15)
        assertThat(row.sizeBytes).isEqualTo(recording("RG_1.mp4").length())
    }

    @Test
    fun `a clip deleted while it is being salvaged leaves no copy and no row`() = runTest {
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = 1_000L))
        recording("RG_0.mp4").writeBytes(fixture())
        val id = insert(salvageRow("RG_1.mp4", complete = false, startedAt = 5_000L))
        val cut = writeFixtureCut("RG_1.mp4")
        platformWillRead("RG_1.mp4")
        // The user deletes the clip after phase two has read its row and before the row is
        // written: the last moment the copy can be in flight.
        val live = database.segments()
        val dao = object : SegmentDao by live {
            override suspend fun markSalvaged(id: Long, durationMs: Long, sizeBytes: Long, profileLabel: String): Int {
                live.deleteById(id)
                return live.markSalvaged(id, durationMs, sizeBytes, profileLabel)
            }
        }
        val raced = reconcilerOver(dao)

        raced.reconcile()
        val final = raced.salvagePending()!!

        assertWithMessage(final.toString()).that(final.salvaged).isEqualTo(0)
        assertThat(final.notes.single()).contains("removed from the index while it was copied")
        assertThat(live.byId(id)).isNull()
        assertThat(recording("RG_1.mp4").exists()).isFalse()
        assertThat(Mp4Salvage.workFileFor(recording("RG_1.mp4")).exists()).isFalse()
        assertThat(quarantined("RG_1.mp4").readBytes()).isEqualTo(cut)

        // And the next start does not bring it back.
        reconcileAndSalvage()
        assertThat(live.byFileName("RG_1.mp4")).isNull()
        assertThat(recording("RG_1.mp4").exists()).isFalse()
    }

    @Test
    fun `no more than the bound are salvaged in one start, oldest first, and the rest stay quarantined`() = runTest {
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = 1_000L))
        recording("RG_0.mp4").writeBytes(fixture())
        val names = (1..StorageReconciler.MAX_SALVAGES_PER_PASS + 1).map { "RG_$it.mp4" }
        names.forEachIndexed { index, name ->
            insert(salvageRow(name, complete = false, startedAt = 5_000L + index * 1_000L))
            writeFixtureCut(name)
            platformWillRead(name)
        }

        val phaseOne = reconciler.reconcile()
        assertWithMessage(phaseOne.toString()).that(phaseOne.salvagePending).isEqualTo(names.size)

        val final = reconciler.salvagePending()!!

        assertWithMessage(final.toString()).that(final.salvaged).isEqualTo(StorageReconciler.MAX_SALVAGES_PER_PASS)
        for (name in names.dropLast(1)) {
            assertWithMessage(name).that(database.segments().byFileName(name)!!.profileLabel).isEqualTo("test (recovered)")
            assertWithMessage(name).that(recording(name).exists()).isTrue()
        }
        val newest = names.last()
        assertThat(database.segments().byFileName(newest)).isNull()
        assertThat(recording(newest).exists()).isFalse()
        assertThat(quarantined(newest).exists()).isTrue()
        assertThat(final.notes.single { it.startsWith(newest) })
            .contains("${StorageReconciler.MAX_SALVAGES_PER_PASS} clips already were this start")
    }

    @Test
    fun `a second start over the same disk changes nothing`() = runTest {
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = 1_000L))
        recording("RG_0.mp4").writeBytes(fixture())
        insert(salvageRow("RG_1.mp4", complete = false, startedAt = 5_000L))
        writeFixtureCut("RG_1.mp4")
        platformWillRead("RG_1.mp4")
        insert(salvageRow("RG_2.mp4", complete = false, startedAt = 6_000L).copy(hasAudio = true))
        writeFixtureCut("RG_2.mp4")
        writeFixtureCut("RG_lost.mp4")
        platformWillRead("RG_lost.mp4")

        val first = reconcileAndSalvage()
        assertWithMessage(first.toString()).that(first.salvaged).isEqualTo(2)
        // The file that had no row is grouped into a trip in the same start, as every row is.
        assertThat(database.segments().byFileName("RG_lost.mp4")!!.tripId).isNotNull()
        val rows = database.segments().recent(limit = 100)
        val tripRows = database.trips().all()
        val files = disk()

        val phaseOne = reconciler.reconcile()

        assertWithMessage(phaseOne.toString()).that(phaseOne.changedAnything).isFalse()
        assertWithMessage(phaseOne.toString()).that(phaseOne.salvagePending).isEqualTo(0)
        assertThat(reconciler.salvagePending()).isNull()
        assertThat(database.segments().recent(limit = 100)).isEqualTo(rows)
        assertThat(database.trips().all()).isEqualTo(tripRows)
        assertThat(disk()).isEqualTo(files)
    }

    @Test
    fun `a process that dies between the phases loses nothing at the next start`() = runTest {
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = 1_000L))
        recording("RG_0.mp4").writeBytes(fixture())
        insert(salvageRow("RG_1.mp4", complete = true, startedAt = 5_000L))
        val cut = writeFixtureCut("RG_1.mp4")
        reconciler.reconcile()
        // The process dies here, part-way through writing the copy.
        Mp4Salvage.workFileFor(recording("RG_1.mp4")).writeBytes(ByteArray(100))

        // The next process: a fresh storage manager and reconciler over the same index and folders.
        val nextStorage = StorageManager(
            context,
            database.segments(),
            database.trips(),
            initialLayout = StorageLayout(context, folder.root),
        )
        val places = object : PlaceLookup {
            override val isAvailable: Boolean = false
            override suspend fun resolve(latitude: Double, longitude: Double): PlaceNames? = null
        }
        val next = StorageReconciler(
            nextStorage,
            database.segments(),
            database.events(),
            TripRepository(database.trips(), database.segments(), nextStorage, places),
        )
        val report = reconcileAndSalvage(on = next)

        // The original is still in quarantine, untouched; the unchecked copy is gone; and the row
        // that waited for the salvage is dropped as a missing file rather than left pointing at one.
        assertThat(quarantined("RG_1.mp4").readBytes()).isEqualTo(cut)
        assertThat(storage.layout.quarantine.list()!!.toList()).containsExactly("RG_1.mp4")
        assertThat(Mp4Salvage.workFileFor(recording("RG_1.mp4")).exists()).isFalse()
        assertThat(recording("RG_1.mp4").exists()).isFalse()
        assertThat(database.segments().byFileName("RG_1.mp4")).isNull()
        assertWithMessage(report.toString()).that(report.droppedRows).isEqualTo(1)
        assertWithMessage(report.toString()).that(report.salvaged).isEqualTo(0)
        for (row in database.segments().recent(limit = 100)) {
            assertWithMessage(row.fileName).that(nextStorage.segmentFile(row).exists()).isTrue()
        }
    }

    // ── Protection follows a clip into quarantine ───────────────────────────────────────

    @Test
    fun `an unsalvageable clip that overlaps an interrupted event keeps its protection in quarantine`() = runTest {
        // The clip being written when the phone died, which began before the impact: only its
        // last write says it holds the post-roll.
        val impactAt = 1_000_000_000_000L
        val eventId = interruptedEvent(impactAt)
        insert(row("RG_1.mp4", complete = false, startedAt = impactAt - 60_000L))
        writeTruncated("RG_1.mp4").setLastModified(impactAt + 5_000L)

        val report = reconcileAndSalvage()

        assertWithMessage(report.toString()).that(report.closedEvents).isEqualTo(1)
        assertThat(database.segments().byFileName("RG_1.mp4")).isNull()
        assertThat(quarantined("RG_1.mp4").exists()).isTrue()
        assertThat(storage.hasProtectionSidecar("RG_1.mp4")).isTrue()
        assertThat(storage.layout.protectionSidecar("RG_1.mp4").readText()).contains("\"eventId\": $eventId")
    }

    @Test
    fun `an unsalvageable clip that overlaps no event goes to quarantine unprotected`() = runTest {
        val impactAt = 1_000_000_000_000L
        interruptedEvent(impactAt)
        insert(row("RG_1.mp4", complete = false, startedAt = impactAt + 3_600_000L))
        writeTruncated("RG_1.mp4").setLastModified(impactAt + 3_700_000L)

        reconcileAndSalvage()

        assertThat(database.segments().byFileName("RG_1.mp4")).isNull()
        assertThat(quarantined("RG_1.mp4").exists()).isTrue()
        assertThat(storage.hasProtectionSidecar("RG_1.mp4")).isFalse()
    }

    @Test
    fun `a salvaged clip that overlaps an interrupted event is protected for the event, once`() = runTest {
        val impactAt = 1_000_000_000_000L
        val eventId = interruptedEvent(impactAt)
        insert(salvageRow("RG_0.mp4", complete = true, startedAt = impactAt - 400_000L))
        recording("RG_0.mp4").writeBytes(fixture())
        insert(salvageRow("RG_1.mp4", complete = true, startedAt = impactAt - 1_000L))
        writeFixtureCut("RG_1.mp4")
        platformWillRead("RG_1.mp4")

        val report = reconcileAndSalvage()

        assertWithMessage(report.toString()).that(report.salvaged).isEqualTo(1)
        // Protected for its event directly, not counted again as recovered from a marker.
        assertWithMessage(report.toString()).that(report.reprotected).isEqualTo(0)
        val row = database.segments().byFileName("RG_1.mp4")!!
        assertThat(row.isProtected).isTrue()
        assertThat(row.protectionReason).isEqualTo("event $eventId")
        assertThat(row.eventId).isEqualTo(eventId)
        assertThat(storage.hasProtectionSidecar("RG_1.mp4")).isTrue()
        assertThat(database.segments().byFileName("RG_0.mp4")!!.isProtected).isFalse()
    }

    // ── Orphaned clips are recovered, not hidden ──────────────────────────────────────────

    @Test
    fun `a clip whose trip row is missing is re-homed into a real trip`() = runTest {
        // A clip pointing at trip 999, which does not exist. The gallery groups by trip, so an
        // orphan like this appears under no trip; and reassembly only ever looks at clips with no
        // trip, so it would stay orphaned for good. Reconciliation must detach and regroup it.
        writePlayable("RG_1.mp4")
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L).copy(tripId = 999L))

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.orphansRehomed).isEqualTo(1)
        val segment = database.segments().byFileName("RG_1.mp4")!!
        assertWithMessage("the clip should now belong to a trip").that(segment.tripId).isNotNull()
        assertWithMessage("and that trip must actually exist")
            .that(database.trips().byId(segment.tripId!!)).isNotNull()
        assertThat(report.summary()).contains("missing trip")
    }

    @Test
    fun `a clip with a valid trip is left on that trip`() = runTest {
        writePlayable("RG_1.mp4")
        val tripId = database.trips().insert(
            io.github.tunlezah.roadguard.data.TripEntity(
                startedAtEpochMs = 500L,
                endedAtEpochMs = 500L,
                state = io.github.tunlezah.roadguard.data.TripState.Closed.name,
            ),
        )
        insert(row("RG_1.mp4", complete = true, startedAt = 1_000L).copy(tripId = tripId))

        val report = reconciler.reconcile()

        assertWithMessage(report.toString()).that(report.orphansRehomed).isEqualTo(0)
        assertThat(database.segments().byFileName("RG_1.mp4")!!.tripId).isEqualTo(tripId)
    }

    // ── Fixtures ────────────────────────────────────────────────────────────────────────

    /** Both phases of start-up repair, in the order the app runs them. */
    private suspend fun reconcileAndSalvage(on: StorageReconciler = reconciler): ReconcileReport {
        val phaseOne = on.reconcile()
        return on.salvagePending() ?: phaseOne
    }

    private suspend fun insert(segment: SegmentEntity): Long = database.segments().insert(segment)

    /**
     * A reconciler like the one under test, reading and writing clips through [dao]: a stand-in
     * that acts for the user or the recorder at a chosen moment of the salvage.
     */
    private fun reconcilerOver(dao: SegmentDao): StorageReconciler {
        val places = object : PlaceLookup {
            override val isAvailable: Boolean = false
            override suspend fun resolve(latitude: Double, longitude: Double): PlaceNames? = null
        }
        return StorageReconciler(storage, dao, database.events(), TripRepository(database.trips(), dao, storage, places))
    }

    private suspend fun interruptedEvent(detectedAt: Long): Long = database.events().insert(
        EventEntity(
            detectedAtEpochMs = detectedAt,
            kind = EventKind.Impact.name,
            confidence = 1f,
            preEventSeconds = 10,
            postEventSeconds = 10,
            state = EventState.AwaitingPostRoll.name,
        ),
    )

    private fun quarantined(name: String) = File(storage.layout.quarantine, name)

    private fun recording(name: String) = File(storage.layout.recordings, name)

    /** Every file under the storage root, with its contents, for "nothing changed" checks. */
    private fun disk(): Map<String, List<Byte>> = folder.root.walkTopDown()
        .filter { it.isFile }
        .associate { it.relativeTo(folder.root).path to it.readBytes().toList() }

    private fun row(name: String, complete: Boolean, startedAt: Long) = SegmentEntity(
        fileName = name,
        bucket = StorageBucket.Recordings.dirName,
        startedAtEpochMs = startedAt,
        durationMs = if (complete) 180_000L else 0L,
        sizeBytes = if (complete) 40L * 1024 else 0L,
        widthPx = 1920,
        heightPx = 1080,
        rotationDegrees = 0,
        codec = "video/avc",
        bitrateBps = 12_000_000,
        frameRate = 30,
        hasAudio = false,
        cameraFacing = "Rear",
        profileLabel = "test",
        isComplete = complete,
    )

    /** A row as the recorder writes it for the fixture clip's settings. */
    private fun salvageRow(name: String, complete: Boolean, startedAt: Long) =
        row(name, complete, startedAt).copy(widthPx = 160, heightPx = 120, frameRate = 15)

    /** A real 4-second H.264 clip (see Mp4SalvageTest), complete with its index. */
    private fun fixture(): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("salvage/h264_160x120_15fps.mp4")!!.use { it.readBytes() }

    /**
     * The fixture as a kill leaves it: everything up to its index, and the media box's size still
     * a placeholder larger than the file.
     */
    private fun writeFixtureCut(name: String): ByteArray {
        val whole = fixture()
        val boxes = Mp4Inspector.topLevelBoxes(File(folder.root, "whole.mp4").apply { writeBytes(whole) })
        val cut = whole.copyOf(boxes.first { it.type == "moov" }.offset.toInt())
        val mdat = boxes.first { it.type == "mdat" }.offset.toInt()
        byteArrayOf(0x3F, 0x3F, 0x3F, 0x3F).copyInto(cut, destinationOffset = mdat)
        File(storage.layout.recordings, name).writeBytes(cut)
        return cut
    }

    /** What the platform's reader will report for the copy salvage writes for [name]. */
    private fun platformWillRead(name: String) {
        val work = Mp4Salvage.workFileFor(File(storage.layout.recordings, name)).absolutePath
        ShadowMediaMetadataRetriever.addMetadata(work, MediaMetadataRetriever.METADATA_KEY_DURATION, "3933")
        ShadowMediaMetadataRetriever.addMetadata(work, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "160")
        ShadowMediaMetadataRetriever.addMetadata(work, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "120")
        // The fixture's configuration is borrowed from a donor, so salvage also has a frame decoded.
        ShadowMediaMetadataRetriever.addFrame(work, 0L, Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
    }

    private fun writePlayable(name: String): File {
        val file = File(storage.layout.recordings, name)
        file.writeBytes(mp4(withIndex = true))
        ShadowMediaMetadataRetriever.addMetadata(file.absolutePath, MediaMetadataRetriever.METADATA_KEY_DURATION, "180000")
        return file
    }

    private fun writeTruncated(name: String): File =
        File(storage.layout.recordings, name).apply { writeBytes(mp4(withIndex = false)) }

    /**
     * The top-level box chain of an MP4: `ftyp`, then media, then -- only for a finished file --
     * the index. With [statedDurationMs], the index carries a movie header (`mvhd`, timescale
     * 1000) declaring that duration, as a muxer's would.
     */
    private fun mp4(withIndex: Boolean, statedDurationMs: Long? = null): ByteArray {
        val out = ByteArrayOutputStream()
        fun boxBytes(type: String, payload: ByteArray): ByteArray {
            val size = 8 + payload.size
            return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) +
                type.toByteArray(Charsets.US_ASCII) + payload
        }
        fun u32(value: Long) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
        out.write(boxBytes("ftyp", "isom".toByteArray(Charsets.US_ASCII) + ByteArray(4)))
        out.write(boxBytes("mdat", ByteArray(40 * 1024)))
        if (withIndex) {
            val header = statedDurationMs?.let { duration ->
                // version 0, flags, creation time, modification time, timescale, duration, padding
                boxBytes("mvhd", ByteArray(4) + u32(0) + u32(0) + u32(1_000) + u32(duration) + ByteArray(80))
            } ?: ByteArray(0)
            out.write(boxBytes("moov", header + ByteArray(8)))
        }
        return out.toByteArray()
    }
}
