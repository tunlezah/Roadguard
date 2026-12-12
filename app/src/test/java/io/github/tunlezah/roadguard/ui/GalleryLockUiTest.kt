package io.github.tunlezah.roadguard.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.data.SegmentEntity
import io.github.tunlezah.roadguard.data.TripEntity
import io.github.tunlezah.roadguard.data.TripState
import io.github.tunlezah.roadguard.ui.gallery.ClipPosition
import io.github.tunlezah.roadguard.ui.gallery.GalleryContent
import io.github.tunlezah.roadguard.ui.gallery.GalleryDay
import io.github.tunlezah.roadguard.ui.gallery.GalleryFilter
import io.github.tunlezah.roadguard.ui.gallery.GalleryItem
import io.github.tunlezah.roadguard.ui.gallery.GalleryTrip
import io.github.tunlezah.roadguard.ui.gallery.GalleryUiState
import io.github.tunlezah.roadguard.ui.gallery.PlayerActions
import io.github.tunlezah.roadguard.ui.gallery.TripContext
import io.github.tunlezah.roadguard.ui.security.FakeUnlockGate
import io.github.tunlezah.roadguard.ui.security.LocalUnlockGate
import io.github.tunlezah.roadguard.ui.theme.RoadguardTheme
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The lock-screen rule inside the screens that stay open over it: the recordings list and the
 * player.
 *
 * For every action that destroys footage, removes its protection or sends a file out of the app:
 * while locked nothing happens, an unlock makes it happen exactly once, and a cancelled unlock
 * leaves it undone. Watching, opening a clip and protecting stay possible without an unlock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h892dp-xhdpi")
class GalleryLockUiTest {

    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    private val start = 1_789_978_324_000L

    private fun segment(id: Long, offsetMinutes: Int, protected: Boolean = false) = SegmentEntity(
        id = id,
        fileName = "RG_$id.mp4",
        bucket = "recordings",
        startedAtEpochMs = start + offsetMinutes * 60_000L,
        durationMs = 180_000L,
        sizeBytes = 212L * 1024 * 1024,
        widthPx = 1920,
        heightPx = 1080,
        rotationDegrees = 0,
        codec = "video/avc",
        bitrateBps = 12_000_000,
        frameRate = 30,
        hasAudio = false,
        cameraFacing = "Rear",
        profileLabel = "FHD 1080p30",
        isProtected = protected,
        isComplete = true,
        tripId = 1L,
    )

    private fun item(segment: SegmentEntity, time: String) =
        GalleryItem(segment, File(segment.fileName), event = null, exists = true, timeLabel = time)

    // Clip 1 is unprotected, clip 2 protected; their menus are the first and second on the card.
    private val clips = listOf(item(segment(1, 0), "08:12:04"), item(segment(2, 3, protected = true), "08:15:04"))

    private fun trip(trackFile: File?) = GalleryTrip(
        key = "trip-1",
        trip = TripEntity(id = 1, startedAtEpochMs = start, endedAtEpochMs = start + 29 * 60_000L, state = TripState.Closed.name),
        title = "Harrison → Braddon",
        meta = "Canberra  ·  08:12 – 08:41  ·  29 min  ·  2 clips  ·  11 km",
        items = clips,
        incidentCount = 0,
        protectedCount = 1,
        trackFile = trackFile,
        sketch = listOf(0f to 1f, 1f to 0f),
        expanded = true,
        isRecording = false,
        namesHint = null,
    )

    private class Calls {
        val protected = mutableListOf<Long>()
        val unprotected = mutableListOf<Long>()
        val deleted = mutableListOf<Long>()
        val sharedClips = mutableListOf<Long>()
        val openedTracks = mutableListOf<File>()
        val sharedTracks = mutableListOf<File>()
        val protectedTrips = mutableListOf<Long>()
        val deletedTrips = mutableListOf<Long>()
        val openedSegments = mutableListOf<Long>()
    }

    private lateinit var track: File

    private fun showGallery(gate: FakeUnlockGate): Calls {
        track = folder.newFile("RG_20260919-081204.gpx")
        val calls = Calls()
        val state = GalleryUiState(
            filter = GalleryFilter.All,
            days = listOf(GalleryDay("Saturday 19 September 2026", listOf(trip(track)))),
            totalCount = clips.size,
        )
        compose.setContent {
            RoadguardTheme {
                CompositionLocalProvider(LocalUnlockGate provides gate) {
                    GalleryContent(
                        state = state,
                        onBack = {},
                        onOpenSegment = { calls.openedSegments += it },
                        onSetFilter = {},
                        onToggleTrip = {},
                        onProtect = { calls.protected += it },
                        onUnprotect = { calls.unprotected += it },
                        onDelete = { calls.deleted += it },
                        onShareClip = { calls.sharedClips += it.segment.id },
                        onOpenTrack = { calls.openedTracks += it },
                        onShareTrack = { calls.sharedTracks += it },
                        onProtectTrip = { calls.protectedTrips += it },
                        onDeleteUnprotected = { calls.deletedTrips += it },
                        onMessageShown = {},
                    )
                }
            }
        }
        return calls
    }

    private fun succeed(gate: FakeUnlockGate) {
        compose.runOnIdle { gate.succeed() }
        compose.waitForIdle()
    }

    private fun cancel(gate: FakeUnlockGate) {
        compose.runOnIdle { gate.cancel() }
        compose.waitForIdle()
    }

    private fun clipMenu(index: Int) =
        compose.onAllNodesWithContentDescription("More actions for this clip")[index].performClick()

    // ---- the list: gated actions ----

    /** Does [act] on a locked phone: nothing until the unlock, then exactly once. */
    private fun assertGated(act: () -> Unit, calls: (Calls) -> List<Any>, expected: Any) {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)
        act()
        assertThat(calls(recorded)).isEmpty()
        assertThat(gate.unlockRequests).isEqualTo(1)
        succeed(gate)
        assertThat(calls(recorded)).containsExactly(expected)
    }

    /** Does [act] on a locked phone and cancels the unlock: nothing happens. */

    private fun assertCancelled(act: () -> Unit, calls: (Calls) -> List<Any>) {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)
        act()
        cancel(gate)
        assertThat(calls(recorded)).isEmpty()
        assertThat(gate.isLocked()).isTrue()
    }

    @Test
    fun `removing protection waits for an unlock and happens once`() {
        assertGated(
            act = {
                clipMenu(1)
                compose.onNodeWithText("Remove protection").performClick()
            },
            calls = { it.unprotected },
            expected = 2L,
        )
    }

    @Test
    fun `removing protection does nothing when the unlock is cancelled`() {
        assertCancelled(
            act = {
                clipMenu(1)
                compose.onNodeWithText("Remove protection").performClick()
            },
            calls = { it.unprotected },
        )
    }

    @Test
    fun `sharing a clip waits for an unlock and happens once`() {
        assertGated(
            act = {
                clipMenu(0)
                compose.onNodeWithText("Share").performClick()
            },
            calls = { it.sharedClips },
            expected = 1L,
        )
    }

    @Test
    fun `sharing a clip does nothing when the unlock is cancelled`() {
        assertCancelled(
            act = {
                clipMenu(0)
                compose.onNodeWithText("Share").performClick()
            },
            calls = { it.sharedClips },
        )
    }

    @Test
    fun `opening the track in another app waits for an unlock and happens once`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        compose.onNodeWithContentDescription("Open GPX track in a map app").performClick()
        assertThat(recorded.openedTracks).isEmpty()

        succeed(gate)
        assertThat(recorded.openedTracks).containsExactly(track)
    }

    @Test
    fun `opening the track from the trip menu is gated the same way`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        compose.onNodeWithContentDescription("More actions for this trip").performClick()
        compose.onNodeWithText("Open track in a map app").performClick()
        assertThat(recorded.openedTracks).isEmpty()

        succeed(gate)
        assertThat(recorded.openedTracks).containsExactly(track)
    }

    @Test
    fun `opening the track does nothing when the unlock is cancelled`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        compose.onNodeWithContentDescription("Open GPX track in a map app").performClick()
        cancel(gate)

        assertThat(recorded.openedTracks).isEmpty()
    }

    @Test
    fun `sharing the track waits for an unlock and happens once`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        compose.onNodeWithContentDescription("Share GPX track").performClick()
        assertThat(recorded.sharedTracks).isEmpty()

        succeed(gate)
        assertThat(recorded.sharedTracks).containsExactly(track)
    }

    @Test
    fun `sharing the track from the trip menu is gated the same way`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        compose.onNodeWithContentDescription("More actions for this trip").performClick()
        compose.onNodeWithText("Share track (GPX)").performClick()
        assertThat(recorded.sharedTracks).isEmpty()

        succeed(gate)
        assertThat(recorded.sharedTracks).containsExactly(track)
    }

    @Test
    fun `sharing the track does nothing when the unlock is cancelled`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        compose.onNodeWithContentDescription("Share GPX track").performClick()
        cancel(gate)

        assertThat(recorded.sharedTracks).isEmpty()
    }

    @Test
    fun `the delete confirmation only appears after an unlock, and deletes once`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        clipMenu(0)
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete this clip?").assertDoesNotExist()

        succeed(gate)
        compose.onNodeWithText("Delete this clip?").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()

        assertThat(recorded.deleted).containsExactly(1L)
        compose.onNodeWithText("Delete this clip?").assertDoesNotExist()
    }

    @Test
    fun `a cancelled unlock shows no delete confirmation and deletes nothing`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        clipMenu(0)
        compose.onNodeWithText("Delete").performClick()
        cancel(gate)

        compose.onNodeWithText("Delete this clip?").assertDoesNotExist()
        assertThat(recorded.deleted).isEmpty()
    }

    @Test
    fun `a delete confirmation left open when the phone re-locks asks for the unlock again`() {
        val gate = FakeUnlockGate(locked = false)
        val recorded = showGallery(gate)
        clipMenu(0)
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete this clip?").assertIsDisplayed()

        // The phone locks itself with the dialog still up.
        compose.runOnIdle { gate.locked = true }
        compose.onNodeWithText("Delete").performClick()
        assertThat(recorded.deleted).isEmpty()

        // A cancelled unlock leaves the dialog exactly as it was.
        cancel(gate)
        compose.onNodeWithText("Delete this clip?").assertIsDisplayed()
        assertThat(recorded.deleted).isEmpty()

        compose.onNodeWithText("Delete").performClick()
        succeed(gate)
        assertThat(recorded.deleted).containsExactly(1L)
        compose.onNodeWithText("Delete this clip?").assertDoesNotExist()
    }

    @Test
    fun `deleting a trip's unprotected clips asks for an unlock before the confirmation, and deletes once`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        compose.onNodeWithContentDescription("More actions for this trip").performClick()
        compose.onNodeWithText("Delete the 1 unprotected clip").performClick()
        compose.onNodeWithText("Delete 1 unprotected clip?").assertDoesNotExist()

        succeed(gate)
        compose.onNodeWithText("Delete 1 unprotected clip?").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()

        assertThat(recorded.deletedTrips).containsExactly(1L)
    }

    @Test
    fun `a cancelled unlock deletes none of a trip's clips`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        compose.onNodeWithContentDescription("More actions for this trip").performClick()
        compose.onNodeWithText("Delete the 1 unprotected clip").performClick()
        cancel(gate)

        compose.onNodeWithText("Delete 1 unprotected clip?").assertDoesNotExist()
        assertThat(recorded.deletedTrips).isEmpty()
    }

    @Test
    fun `the trip delete confirmation is gated again if the phone re-locks under it`() {
        val gate = FakeUnlockGate(locked = false)
        val recorded = showGallery(gate)
        compose.onNodeWithContentDescription("More actions for this trip").performClick()
        compose.onNodeWithText("Delete the 1 unprotected clip").performClick()

        compose.runOnIdle { gate.locked = true }
        compose.onNodeWithText("Delete").performClick()
        cancel(gate)

        assertThat(recorded.deletedTrips).isEmpty()
        compose.onNodeWithText("Delete 1 unprotected clip?").assertIsDisplayed()
    }

    // ---- the list: what stays open ----

    @Test
    fun `over the lock screen a clip can still be opened, protected, and a trip protected`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showGallery(gate)

        compose.onNodeWithText("08:12:04").performClick()
        clipMenu(0)
        compose.onNodeWithText("Protect").performClick()
        compose.onNodeWithContentDescription("More actions for this trip").performClick()
        compose.onNodeWithText("Protect all 2 clips").performClick()

        assertThat(recorded.openedSegments).containsExactly(1L)
        assertThat(recorded.protected).containsExactly(1L)
        assertThat(recorded.protectedTrips).containsExactly(1L)
        assertThat(gate.unlockRequests).isEqualTo(0)
    }

    // ---- the player ----

    private class PlayerCalls {
        val protected = mutableListOf<Long>()
        val unprotected = mutableListOf<Long>()
        val shared = mutableListOf<Long>()
        val openedTracks = mutableListOf<File>()
    }

    private fun showPlayer(gate: FakeUnlockGate, clip: GalleryItem): PlayerCalls {
        track = folder.newFile("RG_20260919-081204.gpx")
        val calls = PlayerCalls()
        val position = ClipPosition(trip = trip(track), index = 0, previousSegmentId = null, nextSegmentId = 2L)
        compose.setContent {
            RoadguardTheme {
                CompositionLocalProvider(LocalUnlockGate provides gate) {
                    androidx.compose.foundation.layout.Column {
                        Row {
                            PlayerActions(
                                item = clip,
                                onProtect = { calls.protected += it },
                                onUnprotect = { calls.unprotected += it },
                                onShare = { calls.shared += it.segment.id },
                            )
                        }
                        TripContext(
                            position = position,
                            route = emptyList(),
                            onOpenTrack = { calls.openedTracks += it },
                            onAllClips = {},
                            onOpenSegment = {},
                        )
                    }
                }
            }
        }
        return calls
    }

    @Test
    fun `the player removes protection only after an unlock, once`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showPlayer(gate, clips[1])

        compose.onNodeWithContentDescription("Remove protection").performClick()
        assertThat(recorded.unprotected).isEmpty()

        succeed(gate)
        assertThat(recorded.unprotected).containsExactly(2L)
    }

    @Test
    fun `the player keeps protection when the unlock is cancelled`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showPlayer(gate, clips[1])

        compose.onNodeWithContentDescription("Remove protection").performClick()
        cancel(gate)

        assertThat(recorded.unprotected).isEmpty()
    }

    @Test
    fun `the player protects a clip without an unlock`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showPlayer(gate, clips[0])

        compose.onNodeWithContentDescription("Protect this clip").performClick()

        assertThat(recorded.protected).containsExactly(1L)
        assertThat(gate.unlockRequests).isEqualTo(0)
    }

    @Test
    fun `the player shares only after an unlock, once`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showPlayer(gate, clips[0])

        compose.onNodeWithContentDescription("Share").performClick()
        assertThat(recorded.shared).isEmpty()

        succeed(gate)
        assertThat(recorded.shared).containsExactly(1L)
    }

    @Test
    fun `the player shares nothing when the unlock is cancelled`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showPlayer(gate, clips[0])

        compose.onNodeWithContentDescription("Share").performClick()
        cancel(gate)

        assertThat(recorded.shared).isEmpty()
    }

    @Test
    fun `the player opens the trip's track in another app only after an unlock, once`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showPlayer(gate, clips[0])

        compose.onNodeWithText("Open track", substring = true).performClick()
        assertThat(recorded.openedTracks).isEmpty()

        succeed(gate)
        assertThat(recorded.openedTracks).containsExactly(track)
    }

    @Test
    fun `the player opens no track when the unlock is cancelled`() {
        val gate = FakeUnlockGate(locked = true)
        val recorded = showPlayer(gate, clips[0])

        compose.onNodeWithText("Open track", substring = true).performClick()
        cancel(gate)

        assertThat(recorded.openedTracks).isEmpty()
    }
}
