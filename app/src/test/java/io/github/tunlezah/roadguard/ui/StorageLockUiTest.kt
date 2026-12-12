package io.github.tunlezah.roadguard.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.data.SegmentEntity
import io.github.tunlezah.roadguard.map.MapInstallState
import io.github.tunlezah.roadguard.map.MapPackage
import io.github.tunlezah.roadguard.storage.StorageVolumeOption
import io.github.tunlezah.roadguard.ui.security.FakeUnlockGate
import io.github.tunlezah.roadguard.ui.security.LocalUnlockGate
import io.github.tunlezah.roadguard.ui.storage.StorageContent
import io.github.tunlezah.roadguard.ui.storage.StorageUiState
import io.github.tunlezah.roadguard.ui.theme.RoadguardTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The second lock on the Storage screen: every command that removes footage or its protection, or
 * changes where footage goes or which maps the phone keeps, waits for an unlock while the phone is
 * locked, runs exactly once after it, and not at all when the unlock is cancelled. Commands that
 * change nothing that needs protecting need no unlock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h892dp-xhdpi")
class StorageLockUiTest {

    @get:Rule val compose = createComposeRule()

    private val segment = SegmentEntity(
        id = 7,
        fileName = "RG_7.mp4",
        bucket = "recordings",
        startedAtEpochMs = 1_789_978_324_000L,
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
        isProtected = true,
        isComplete = true,
        eventId = 3,
    )

    private class Calls {
        val unprotected = mutableListOf<Long>()
        val deleted = mutableListOf<Long>()
        val budgets = mutableListOf<Long>()
        var freeSpace = 0
        var quarantineEmptied = 0
        var refreshed = 0
        val volumes = mutableListOf<String?>()
        val mapPackagesSelected = mutableListOf<String>()
        var mapInstalls = 0
        var mapRemovals = 0
        var mapPauses = 0
    }

    private val victoria = MapPackage(
        id = "vic",
        displayName = "Victoria",
        description = "Street level",
        downloadUrl = "https://example.invalid/vic.pmtiles",
        sizeBytes = 400L * 1024 * 1024,
        sha256 = null,
        maxZoom = 15,
        attribution = "",
        licence = "",
        coversWholeCountry = false,
    )

    private val volumes = listOf(
        StorageVolumeOption(
            id = "internal",
            label = "Internal storage",
            isRemovable = false,
            totalBytes = 128L * 1024 * 1024 * 1024,
            freeBytes = 40L * 1024 * 1024 * 1024,
            isSelected = true,
        ),
        StorageVolumeOption(
            id = "sd",
            label = "SD card",
            isRemovable = true,
            totalBytes = 64L * 1024 * 1024 * 1024,
            freeBytes = 60L * 1024 * 1024 * 1024,
            isSelected = false,
        ),
    )

    private fun showStorage(
        gate: FakeUnlockGate,
        mapInstall: MapInstallState = MapInstallState.NotInstalled,
    ): Calls {
        val calls = Calls()
        val state = StorageUiState(
            protectedSegments = listOf(segment),
            protectedBytes = segment.sizeBytes,
            quarantineFileCount = 2,
            quarantineBytes = 30L * 1024 * 1024,
            volumes = volumes,
            mapPackages = listOf(victoria),
            mapInstall = mapInstall,
        )
        compose.setContent {
            RoadguardTheme {
                CompositionLocalProvider(LocalUnlockGate provides gate) {
                    StorageContent(
                        state = state,
                        onBack = {},
                        onRefresh = { calls.refreshed++ },
                        onSetLoopBudget = { calls.budgets += it },
                        onChooseVolume = { calls.volumes += it },
                        onFreeSpaceNow = { calls.freeSpace++ },
                        onUnprotect = { calls.unprotected += it },
                        onDeleteProtected = { calls.deleted += it },
                        onSelectMapPackage = { calls.mapPackagesSelected += it.id },
                        onInstallMap = { calls.mapInstalls++ },
                        onPauseMapInstall = { calls.mapPauses++ },
                        onRemoveMap = { calls.mapRemovals++ },
                        onActionShown = {},
                        onDeleteQuarantined = { calls.quarantineEmptied++ },
                    )
                }
            }
        }
        return calls
    }

    private fun scrollTo(matcher: androidx.compose.ui.test.SemanticsMatcher) {
        compose.onNode(hasScrollAction()).performScrollToNode(matcher)
    }

    private fun unprotectClip() {
        scrollTo(hasContentDescription("Unprotect the clip recorded", substring = true))
        compose.onNodeWithContentDescription("Unprotect the clip recorded", substring = true).performClick()
        compose.onNodeWithText("Unprotect").performClick()
    }

    private fun deleteClip() {
        scrollTo(hasContentDescription("Delete the clip recorded", substring = true))
        compose.onNodeWithContentDescription("Delete the clip recorded", substring = true).performClick()
        compose.onNodeWithText("Delete").performClick()
    }

    private fun freeSpaceNow() {
        val button = hasText("Free space now") and hasClickAction()
        scrollTo(button)
        compose.onNode(button).performClick()
    }

    private fun chooseTenGigabytes() {
        scrollTo(hasText("10 GB"))
        compose.onNodeWithText("10 GB").performClick()
    }

    private fun emptyQuarantine() {
        scrollTo(hasText("Delete unreadable files"))
        compose.onNodeWithText("Delete unreadable files").performClick()
        compose.onNodeWithText("Delete").performClick()
    }

    private fun chooseSdCard() {
        scrollTo(hasText("SD card (removable)"))
        compose.onNodeWithText("SD card (removable)").performClick()
    }

    private fun chooseVictoria() {
        scrollTo(hasText("Victoria"))
        compose.onNodeWithText("Victoria").performClick()
    }

    private fun downloadMap() {
        scrollTo(hasText("Download map"))
        compose.onNodeWithText("Download map").performClick()
    }

    private fun removeMap() {
        scrollTo(hasText("Remove map"))
        compose.onNodeWithText("Remove map").performClick()
    }

    private val installedMap = MapInstallState.Installed(packageId = "vic", sizeBytes = 400L * 1024 * 1024, installedAtEpochMs = 0L)

    private fun succeed(gate: FakeUnlockGate) {
        compose.runOnIdle { gate.succeed() }
        compose.waitForIdle()
    }

    private fun cancel(gate: FakeUnlockGate) {
        compose.runOnIdle { gate.cancel() }
        compose.waitForIdle()
    }

    /** Does [act] on a locked phone: nothing until the unlock, then exactly once. */
    private fun assertGated(
        act: () -> Unit,
        mapInstall: MapInstallState = MapInstallState.NotInstalled,
        count: (Calls) -> Int,
    ) {
        val gate = FakeUnlockGate(locked = true)
        val calls = showStorage(gate, mapInstall)
        act()
        compose.waitForIdle()
        assertThat(count(calls)).isEqualTo(0)
        assertThat(gate.unlockRequests).isEqualTo(1)
        succeed(gate)
        assertThat(count(calls)).isEqualTo(1)
    }

    /** Does [act] on a locked phone and cancels the unlock: nothing happens. */
    private fun assertCancelled(
        act: () -> Unit,
        mapInstall: MapInstallState = MapInstallState.NotInstalled,
        count: (Calls) -> Int,
    ) {
        val gate = FakeUnlockGate(locked = true)
        val calls = showStorage(gate, mapInstall)
        act()
        cancel(gate)
        assertThat(count(calls)).isEqualTo(0)
        assertThat(gate.isLocked()).isTrue()
    }

    @Test
    fun `unprotecting a clip waits for an unlock and happens once`() {
        assertGated(::unprotectClip) { it.unprotected.size }
    }

    @Test
    fun `unprotecting a clip does nothing when the unlock is cancelled`() {
        assertCancelled(::unprotectClip) { it.unprotected.size }
    }

    @Test
    fun `deleting a protected clip waits for an unlock and happens once`() {
        assertGated(::deleteClip) { it.deleted.size }
    }

    @Test
    fun `deleting a protected clip does nothing when the unlock is cancelled`() {
        assertCancelled(::deleteClip) { it.deleted.size }
    }

    @Test
    fun `free space now waits for an unlock and happens once`() {
        assertGated(::freeSpaceNow) { it.freeSpace }
    }

    @Test
    fun `free space now does nothing when the unlock is cancelled`() {
        assertCancelled(::freeSpaceNow) { it.freeSpace }
    }

    @Test
    fun `a new loop budget waits for an unlock and happens once`() {
        assertGated(::chooseTenGigabytes) { it.budgets.size }
    }

    @Test
    fun `emptying quarantine waits for an unlock and happens once`() {
        assertGated(::emptyQuarantine) { it.quarantineEmptied }
    }

    @Test
    fun `choosing where to record waits for an unlock and happens once`() {
        assertGated(::chooseSdCard) { it.volumes.size }
    }

    @Test
    fun `choosing where to record does nothing when the unlock is cancelled`() {
        assertCancelled(::chooseSdCard) { it.volumes.size }
    }

    @Test
    fun `choosing a map region waits for an unlock and happens once`() {
        assertGated(::chooseVictoria) { it.mapPackagesSelected.size }
    }

    @Test
    fun `choosing a map region does nothing when the unlock is cancelled`() {
        assertCancelled(::chooseVictoria) { it.mapPackagesSelected.size }
    }

    @Test
    fun `downloading a map waits for an unlock and happens once`() {
        assertGated(::downloadMap) { it.mapInstalls }
    }

    @Test
    fun `downloading a map does nothing when the unlock is cancelled`() {
        assertCancelled(::downloadMap) { it.mapInstalls }
    }

    @Test
    fun `removing a map waits for an unlock and happens once`() {
        assertGated(::removeMap, installedMap) { it.mapRemovals }
    }

    @Test
    fun `removing a map does nothing when the unlock is cancelled`() {
        assertCancelled(::removeMap, installedMap) { it.mapRemovals }
    }

    @Test
    fun `with the phone unlocked the volume and map commands run straight away`() {
        val gate = FakeUnlockGate(locked = false)
        val calls = showStorage(gate)

        chooseSdCard()
        chooseVictoria()
        downloadMap()
        compose.waitForIdle()

        assertThat(calls.volumes).containsExactly("sd")
        assertThat(calls.mapPackagesSelected).containsExactly("vic")
        assertThat(calls.mapInstalls).isEqualTo(1)
        assertThat(gate.unlockRequests).isEqualTo(0)
    }

    @Test
    fun `with the phone unlocked removing a map runs straight away`() {
        val gate = FakeUnlockGate(locked = false)
        val calls = showStorage(gate, installedMap)

        removeMap()
        compose.waitForIdle()

        assertThat(calls.mapRemovals).isEqualTo(1)
        assertThat(gate.unlockRequests).isEqualTo(0)
    }

    @Test
    fun `pausing a map download needs no unlock`() {
        // Pausing only stops a download part-way; it removes nothing and changes no choice.
        val gate = FakeUnlockGate(locked = true)
        val calls = showStorage(
            gate,
            MapInstallState.Downloading(packageId = "vic", bytesDownloaded = 1L, totalBytes = 10L, bytesPerSecond = null),
        )

        scrollTo(hasText("Pause"))
        compose.onNodeWithText("Pause").performClick()
        compose.waitForIdle()

        assertThat(calls.mapPauses).isEqualTo(1)
        assertThat(gate.unlockRequests).isEqualTo(0)
    }

    @Test
    fun `with the phone unlocked every command runs straight away`() {
        val gate = FakeUnlockGate(locked = false)
        val calls = showStorage(gate)

        unprotectClip()
        deleteClip()
        freeSpaceNow()
        chooseTenGigabytes()
        compose.waitForIdle()

        assertThat(calls.unprotected).containsExactly(7L)
        assertThat(calls.deleted).containsExactly(7L)
        assertThat(calls.freeSpace).isEqualTo(1)
        assertThat(calls.budgets).containsExactly(10L * 1024 * 1024 * 1024)
        assertThat(gate.unlockRequests).isEqualTo(0)
    }

    @Test
    fun `measuring again needs no unlock`() {
        val gate = FakeUnlockGate(locked = true)
        val calls = showStorage(gate)

        compose.onNodeWithContentDescription("Measure storage again").performClick()

        assertThat(calls.refreshed).isEqualTo(1)
        assertThat(gate.unlockRequests).isEqualTo(0)
    }
}
