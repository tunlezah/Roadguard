package io.github.tunlezah.roadguard.ui.storage

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.storage.CleanupOutcome
import io.github.tunlezah.roadguard.storage.QuarantinedFile
import org.junit.Test

/**
 * "Free space now" says what it really deleted: loop clips, unreadable files from quarantine, or
 * both -- and "nothing to delete" only when it deleted nothing at all.
 */
class FreeSpaceActionTest {

    private fun file(name: String, size: Long) = QuarantinedFile(name, size, modifiedEpochMs = 1L)

    @Test
    fun `no outcome is a failed measurement`() {
        assertThat(freeSpaceAction(null, emptyList(), emptyList())).isEqualTo(StorageAction.MeasurementFailed)
    }

    @Test
    fun `nothing deleted anywhere is nothing to clean`() {
        val before = listOf(file("a.mp4", 10))
        assertThat(freeSpaceAction(CleanupOutcome(0, 0L), before, before)).isEqualTo(StorageAction.NothingToClean)
    }

    @Test
    fun `quarantine files removed with no clip deleted are reported, not hidden`() {
        val before = listOf(file("a.mp4", 10 * MIB), file("b.mp4", 20 * MIB), file("c.mp4", 5 * MIB))
        val after = listOf(file("c.mp4", 5 * MIB))

        val action = freeSpaceAction(CleanupOutcome(0, 0L, quarantineFilesDeleted = 2, quarantineBytesFreed = 30 * MIB), before, after)

        assertThat(action).isEqualTo(StorageAction.Cleaned(CleanupOutcome(0, 0L, 2, 30 * MIB)))
    }

    @Test
    fun `quarantine trimmed by the measurement around the cleanup counts too`() {
        // The cleanup itself took nothing from quarantine; the refresh before it did.
        val before = listOf(file("a.mp4", 10 * MIB))

        val action = freeSpaceAction(CleanupOutcome(0, 0L), before, emptyList())

        assertThat(action).isEqualTo(StorageAction.Cleaned(CleanupOutcome(0, 0L, 1, 10 * MIB)))
    }

    @Test
    fun `a file quarantined meanwhile is not counted as freed`() {
        val action = freeSpaceAction(CleanupOutcome(3, 300 * MIB), emptyList(), listOf(file("new.mp4", 50 * MIB)))

        assertThat(action).isEqualTo(StorageAction.Cleaned(CleanupOutcome(3, 300 * MIB, 0, 0L)))
    }

    @Test
    fun `an unreadable folder afterwards falls back to the cleanup's own figures`() {
        val outcome = CleanupOutcome(0, 0L, quarantineFilesDeleted = 1, quarantineBytesFreed = 7 * MIB)

        assertThat(freeSpaceAction(outcome, listOf(file("a.mp4", 7 * MIB)), null)).isEqualTo(StorageAction.Cleaned(outcome))
    }

    @Test
    fun `the message names clips and unreadable files apart and adds up the space`() {
        assertThat(messageFor(StorageAction.Cleaned(CleanupOutcome(2, 200 * MIB))))
            .isEqualTo("Freed 200 MB by deleting 2 old clip(s)")
        assertThat(messageFor(StorageAction.Cleaned(CleanupOutcome(0, 0L, 3, 30 * MIB))))
            .isEqualTo("Freed 30 MB by deleting 3 unreadable file(s) from quarantine")
        assertThat(messageFor(StorageAction.Cleaned(CleanupOutcome(2, 200 * MIB, 1, 50 * MIB))))
            .isEqualTo("Freed 250 MB by deleting 2 old clip(s) and 1 unreadable file(s) from quarantine")
    }

    private companion object {
        const val MIB = 1024L * 1024
    }
}
