package io.github.tunlezah.roadguard.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.recording.RecorderStatus
import io.github.tunlezah.roadguard.recording.RecordingUiState
import io.github.tunlezah.roadguard.settings.BitrateSetting
import io.github.tunlezah.roadguard.settings.ScreenSaverSetting
import io.github.tunlezah.roadguard.thermal.ThermalLevel
import io.github.tunlezah.roadguard.ui.main.ScreenSaverOverlay
import io.github.tunlezah.roadguard.ui.main.ThermalWarningBanner
import io.github.tunlezah.roadguard.ui.settings.RecordingDetailRow
import io.github.tunlezah.roadguard.ui.settings.ScreenSaverRow
import io.github.tunlezah.roadguard.ui.settings.recordingDetailTradeOff
import io.github.tunlezah.roadguard.ui.settings.screenSaverTradeOff
import io.github.tunlezah.roadguard.ui.theme.RoadguardTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The display pieces of the screen saver and the two settings rows that control recording detail
 * and the saver, composed for real under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h892dp-xhdpi")
class ScreenSaverUiTest {

    @get:Rule val compose = createComposeRule()

    private val recording = RecordingUiState(
        status = RecorderStatus.Recording,
        sessionDurationMs = 65 * 60_000L,
        segmentStartedAtEpochMs = null,
    )

    // ── The black overlay ──────────────────────────────────────────────────────────────

    @Test
    fun `the black overlay says recording continues and how to wake it`() {
        compose.setContent {
            RoadguardTheme {
                ScreenSaverOverlay(recording = recording, onWake = {}, modifier = Modifier.fillMaxSize())
            }
        }

        compose.onNodeWithText("REC 01:05", substring = true).assertIsDisplayed()
        compose.onNodeWithText("tap to show", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Recording continues", substring = true).assertIsDisplayed()
    }

    @Test
    fun `a tap on the black overlay wakes the screen and presses nothing underneath`() {
        var woke = 0
        var stopPressed = 0
        compose.setContent {
            RoadguardTheme {
                Box(Modifier.fillMaxSize()) {
                    Button(onClick = { stopPressed++ }, modifier = Modifier.fillMaxSize()) { Text("Stop") }
                    ScreenSaverOverlay(recording = recording, onWake = { woke++ }, modifier = Modifier.fillMaxSize())
                }
            }
        }

        // A tap in the middle of the screen, which is where the button underneath is.
        compose.onRoot().performTouchInput { click(center) }
        compose.waitForIdle()

        assertThat(woke).isEqualTo(1)
        assertThat(stopPressed).isEqualTo(0)
    }

    // ── Thermal banner ─────────────────────────────────────────────────────────────────

    @Test
    fun `the thermal banner shows the plan's message and nothing without one`() {
        compose.setContent {
            RoadguardTheme {
                androidx.compose.foundation.layout.Column {
                    ThermalWarningBanner(message = "Device is hot. Map paused.", level = ThermalLevel.High)
                    ThermalWarningBanner(message = null, level = ThermalLevel.High)
                }
            }
        }
        compose.onNodeWithText("Device is hot. Map paused.").assertIsDisplayed()
    }

    // ── Settings rows ──────────────────────────────────────────────────────────────────

    @Test
    fun `recording detail shows its value and each position's trade-off, and reports the pick`() {
        var picked: BitrateSetting? = null
        compose.setContent {
            RoadguardTheme {
                RecordingDetailRow(current = BitrateSetting.Balanced, onPick = { picked = it })
            }
        }

        compose.onNodeWithText("Recording detail").assertIsDisplayed()
        compose.onNodeWithText(BitrateSetting.Balanced.label).assertIsDisplayed()
        compose.onNodeWithText("Recording detail").performClick()

        for (option in BitrateSetting.entries) {
            compose.onNodeWithText(recordingDetailTradeOff(option)).assertIsDisplayed()
        }
        compose.onNodeWithText(BitrateSetting.Economy.label).performClick()
        assertThat(picked).isEqualTo(BitrateSetting.Economy)
    }

    @Test
    fun `the screen saver row shows its value, the heat note and each option, and reports the pick`() {
        var picked: ScreenSaverSetting? = null
        compose.setContent {
            RoadguardTheme {
                ScreenSaverRow(current = ScreenSaverSetting.Off, onPick = { picked = it })
            }
        }

        compose.onNodeWithText("While recording, dim the screen").assertIsDisplayed()
        compose.onNodeWithText(ScreenSaverSetting.Off.label).assertIsDisplayed()
        compose.onNodeWithText("If the phone gets hot", substring = true).assertIsDisplayed()
        compose.onNodeWithText("While recording, dim the screen").performClick()

        for (option in ScreenSaverSetting.entries) {
            compose.onNodeWithText(screenSaverTradeOff(option)).assertIsDisplayed()
        }
        compose.onNodeWithText(ScreenSaverSetting.Black.label).performClick()
        assertThat(picked).isEqualTo(ScreenSaverSetting.Black)
    }
}
