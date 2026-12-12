package io.github.tunlezah.roadguard.ui.main

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.recording.RecordingNotifications
import org.junit.Test

/** The parked-reminder banner never names the place over the lock screen. */
class ParkedReminderTextTest {

    @Test
    fun `locked, the banner uses the generic wording and not the name`() {
        val text = parkedReminderText(placeName = "Home", locked = true)

        assertThat(text).doesNotContain("Home")
        assertThat(text).isEqualTo(
            "${RecordingNotifications.PUBLIC_PLACE_PHRASE}. Switch Roadguard off if you have finished driving.",
        )
    }

    @Test
    fun `unlocked, the banner names the place as before`() {
        assertThat(parkedReminderText(placeName = "Home", locked = false))
            .isEqualTo("Parked at Home. Switch Roadguard off if you have finished driving.")
    }
}
