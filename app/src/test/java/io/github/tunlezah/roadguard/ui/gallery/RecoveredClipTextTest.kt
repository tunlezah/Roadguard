package io.github.tunlezah.roadguard.ui.gallery

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.storage.StorageReconciler
import org.junit.Test

/** A clip rebuilt by salvage is explained in words, not shown as a raw "(recovered)" mark. */
class RecoveredClipTextTest {

    @Test
    fun `a recovered clip gets the plain explanation and a clean profile`() {
        val label = "1080p 30 fps${StorageReconciler.RECOVERED_SUFFIX}"

        assertThat(recoveredClipNote(label)).isEqualTo(
            "Recovered: this clip was cut off before it was finished, and Roadguard rebuilt it. " +
                "Its timing is approximate.",
        )
        assertThat(profileWithoutRecoveredMark(label)).isEqualTo("1080p 30 fps")
    }

    @Test
    fun `an ordinary clip gets no note and keeps its profile`() {
        assertThat(recoveredClipNote("1080p 30 fps")).isNull()
        assertThat(profileWithoutRecoveredMark("1080p 30 fps")).isEqualTo("1080p 30 fps")
    }
}
