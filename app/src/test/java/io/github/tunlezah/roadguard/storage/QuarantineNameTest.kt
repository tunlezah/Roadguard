package io.github.tunlezah.roadguard.storage

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The names quarantine gives files, and the way back from them to the clip's own name, which is
 * the name its protection sidecar is kept under.
 *
 * The way back must undo exactly what quarantine adds and nothing more: stripping too little lets
 * a protected clip quarantined under a numbered name age out; stripping too much would look for the
 * protection of a different clip.
 */
class QuarantineNameTest {

    private val clip = "RG_20260822-143015_000042.mp4"

    @Test
    fun `the first quarantine keeps the clip's name and later ones are numbered`() {
        assertThat(StorageLayout.quarantineName(clip, 0)).isEqualTo(clip)
        assertThat(StorageLayout.quarantineName(clip, 1)).isEqualTo("RG_20260822-143015_000042.1.mp4")
        assertThat(StorageLayout.quarantineName(clip, 100)).isEqualTo("RG_20260822-143015_000042.100.mp4")
        assertThat(StorageLayout.quarantineName("X.mp4", 1)).isEqualTo("X.1.mp4")
        // A name with no extension still gets the dot that would precede one, as it always has.
        assertThat(StorageLayout.quarantineName("X", 2)).isEqualTo("X.2.")
    }

    @Test
    fun `every numbered name leads back to the clip it came from`() {
        for (attempt in 0..StorageLayout.MAX_QUARANTINE_ATTEMPT) {
            for (name in listOf(clip, "X.mp4", "RG_a.b.mp4", "RG_20260822-143015_000042-1.mp4", "X")) {
                val quarantined = StorageLayout.quarantineName(name, attempt)
                assertThat(StorageLayout.originalNameOfQuarantined(quarantined)).isEqualTo(name)
            }
        }
    }

    @Test
    fun `names that only look numbered are left as they are`() {
        val lookalikes = listOf(
            "X.0.mp4", // quarantine counts from 1
            "X.01.mp4", // and never writes a leading zero
            "X.101.mp4", // nor goes past its last attempt
            "X-1.mp4", // the segment namer's suffix, not quarantine's
            "X.1a.mp4",
            "X.a1.mp4",
            "X.1", // one dot: the "1" is the extension
            ".1.mp4", // nothing in front of the number
            "X.mp4",
            clip,
            "X.1.mp4.protected.json", // the number is not before the last extension
        )
        for (name in lookalikes) {
            assertThat(StorageLayout.originalNameOfQuarantined(name)).isEqualTo(name)
        }
    }

    @Test
    fun `only the number right before the extension is removed`() {
        assertThat(StorageLayout.originalNameOfQuarantined("X.2.1.mp4")).isEqualTo("X.2.mp4")
        assertThat(StorageLayout.originalNameOfQuarantined("RG_a.b.7.mp4")).isEqualTo("RG_a.b.mp4")
    }

    @Test
    fun `the protection check looks under the original name and the file's own`() {
        assertThat(StorageLayout.quarantineNameCandidates("X.1.mp4")).containsExactly("X.mp4", "X.1.mp4").inOrder()
        assertThat(StorageLayout.quarantineNameCandidates("X.mp4")).containsExactly("X.mp4")
    }

    @Test
    fun `markers are told apart from footage and named after their file`() {
        val marker = StorageLayout.quarantineMarkerName("X.1.mp4")
        assertThat(marker).isEqualTo("X.1.mp4.quarantined-at")
        assertThat(StorageLayout.isQuarantineMarker(marker)).isTrue()
        assertThat(StorageLayout.isQuarantineMarker("X.1.mp4")).isFalse()
        assertThat(StorageLayout.isQuarantineMarker(clip)).isFalse()
        // A marker's name never maps to a clip name, so it cannot borrow a clip's protection.
        assertThat(StorageLayout.originalNameOfQuarantined(marker)).isEqualTo(marker)
    }
}
