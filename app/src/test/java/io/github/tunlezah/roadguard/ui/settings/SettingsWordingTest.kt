package io.github.tunlezah.roadguard.ui.settings

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.settings.BitrateSetting
import io.github.tunlezah.roadguard.settings.PowerConnectedAction
import org.junit.Test

/** Settings text that has to say what a choice does, and must not claim results nobody measured. */
class SettingsWordingTest {

    @Test
    fun `Ask me says it posts a notification to tap`() {
        assertThat(powerConnectedDescription(PowerConnectedAction.Prompt))
            .isEqualTo("Shows a notification you tap to start recording.")
        assertThat(powerConnectedDescription(PowerConnectedAction.StartRecording)).isNull()
        assertThat(powerConnectedDescription(PowerConnectedAction.DoNothing)).isNull()
    }

    @Test
    fun `recording detail states plate readability as an aim, not a result`() {
        assertThat(recordingDetailTradeOff(BitrateSetting.Balanced)).isEqualTo(
            "Aimed at keeping number plates readable in moving traffic while fitting far more " +
                "driving than the highest detail.",
        )
        for (setting in BitrateSetting.entries) {
            assertThat(recordingDetailTradeOff(setting)).doesNotContain("stay readable")
            assertThat(recordingDetailTradeOff(setting)).containsMatch("(?i)aimed at")
        }
    }
}
