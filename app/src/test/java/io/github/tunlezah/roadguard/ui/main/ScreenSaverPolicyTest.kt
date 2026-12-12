package io.github.tunlezah.roadguard.ui.main

import android.view.WindowManager
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.github.tunlezah.roadguard.recording.RecorderStatus
import io.github.tunlezah.roadguard.recording.RecordingUiState
import io.github.tunlezah.roadguard.settings.ScreenSaverSetting
import io.github.tunlezah.roadguard.thermal.MapRenderBudget
import org.junit.Test

/**
 * When the screen dims or goes black, and what that does to the window, the map and the preview.
 *
 * The rules a driver relies on: nothing happens unless frames are being written, nothing happens
 * until thirty seconds without a touch, heat can only take more away, and the tap that wakes a
 * black screen presses nothing.
 */
class ScreenSaverPolicyTest {

    private val idle = ScreenSaverPolicy.IDLE_TIMEOUT_MS

    // ── mode ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `each setting takes effect only after thirty seconds without a touch`() {
        val expected = mapOf(
            ScreenSaverSetting.Off to ScreenSaverMode.Awake,
            ScreenSaverSetting.Dim to ScreenSaverMode.Dim,
            ScreenSaverSetting.Black to ScreenSaverMode.Black,
        )
        for ((setting, mode) in expected) {
            assertWithMessage("$setting just touched")
                .that(ScreenSaverPolicy.mode(setting, thermalDim = false, recording = true, idleForMs = 0))
                .isEqualTo(ScreenSaverMode.Awake)
            assertWithMessage("$setting one millisecond short")
                .that(ScreenSaverPolicy.mode(setting, thermalDim = false, recording = true, idleForMs = idle - 1))
                .isEqualTo(ScreenSaverMode.Awake)
            assertWithMessage("$setting at the timeout")
                .that(ScreenSaverPolicy.mode(setting, thermalDim = false, recording = true, idleForMs = idle))
                .isEqualTo(mode)
            assertWithMessage("$setting long idle")
                .that(ScreenSaverPolicy.mode(setting, thermalDim = false, recording = true, idleForMs = 3_600_000))
                .isEqualTo(mode)
        }
    }

    @Test
    fun `nothing dims unless frames are being written, whatever the setting or the heat`() {
        for (setting in ScreenSaverSetting.entries) {
            for (thermalDim in listOf(false, true)) {
                assertWithMessage("$setting thermalDim=$thermalDim")
                    .that(ScreenSaverPolicy.mode(setting, thermalDim, recording = false, idleForMs = 3_600_000))
                    .isEqualTo(ScreenSaverMode.Awake)
            }
        }
    }

    @Test
    fun `the recording states the saver treats as recording`() {
        // A reconnecting, parked or failed recorder needs the driver to see it; only frames being
        // written -- including the moment between two clips -- let the screen go.
        val recording = RecorderStatus.entries.filter { RecordingUiState(status = it).isRecording }
        assertThat(recording).containsExactly(RecorderStatus.Recording, RecorderStatus.RollingOver)
    }

    @Test
    fun `heat raises keep-bright to a dim and never lowers black`() {
        assertThat(ScreenSaverPolicy.mode(ScreenSaverSetting.Off, thermalDim = true, recording = true, idleForMs = idle))
            .isEqualTo(ScreenSaverMode.Dim)
        assertThat(ScreenSaverPolicy.mode(ScreenSaverSetting.Dim, thermalDim = true, recording = true, idleForMs = idle))
            .isEqualTo(ScreenSaverMode.Dim)
        assertThat(ScreenSaverPolicy.mode(ScreenSaverSetting.Black, thermalDim = true, recording = true, idleForMs = idle))
            .isEqualTo(ScreenSaverMode.Black)
        // Heat still waits for the driver to stop touching the screen.
        assertThat(ScreenSaverPolicy.mode(ScreenSaverSetting.Off, thermalDim = true, recording = true, idleForMs = 0))
            .isEqualTo(ScreenSaverMode.Awake)
    }

    @Test
    fun `an existing install, kept bright, is unchanged until a thermal plan asks for the dim`() {
        // Migration gives an install set up before this setting existed ScreenSaverSetting.Off.
        assertThat(ScreenSaverPolicy.mode(ScreenSaverSetting.Off, thermalDim = false, recording = true, idleForMs = 3_600_000))
            .isEqualTo(ScreenSaverMode.Awake)
        assertThat(ScreenSaverPolicy.msUntilChange(ScreenSaverSetting.Off, thermalDim = false, recording = true, idleForMs = 0))
            .isNull()
    }

    @Test
    fun `a window without focus, behind a dialog, stays awake whatever the setting`() {
        for (setting in ScreenSaverSetting.entries) {
            for (thermalDim in listOf(false, true)) {
                assertWithMessage("$setting, thermalDim=$thermalDim")
                    .that(
                        ScreenSaverPolicy.mode(
                            setting,
                            thermalDim,
                            recording = true,
                            idleForMs = 3_600_000,
                            windowFocused = false,
                        ),
                    )
                    .isEqualTo(ScreenSaverMode.Awake)
                assertWithMessage("no timer while unfocused: $setting, thermalDim=$thermalDim")
                    .that(
                        ScreenSaverPolicy.msUntilChange(setting, thermalDim, recording = true, idleForMs = 0, windowFocused = false),
                    )
                    .isNull()
            }
        }
        // Focus back: the usual rule again.
        assertThat(
            ScreenSaverPolicy.mode(ScreenSaverSetting.Black, false, recording = true, idleForMs = idle, windowFocused = true),
        ).isEqualTo(ScreenSaverMode.Black)
        assertThat(
            ScreenSaverPolicy.msUntilChange(ScreenSaverSetting.Dim, false, recording = true, idleForMs = 0, windowFocused = true),
        ).isEqualTo(idle)
    }

    // ── timer ────────────────────────────────────────────────────────────────────────

    @Test
    fun `the timer sleeps exactly until the timeout, and not at all when nothing can change`() {
        assertThat(ScreenSaverPolicy.msUntilChange(ScreenSaverSetting.Dim, false, recording = true, idleForMs = 0))
            .isEqualTo(idle)
        assertThat(ScreenSaverPolicy.msUntilChange(ScreenSaverSetting.Dim, false, recording = true, idleForMs = 12_000))
            .isEqualTo(idle - 12_000)
        assertWithMessage("already dimmed: only a touch changes it")
            .that(ScreenSaverPolicy.msUntilChange(ScreenSaverSetting.Dim, false, recording = true, idleForMs = idle))
            .isNull()
        assertWithMessage("not recording")
            .that(ScreenSaverPolicy.msUntilChange(ScreenSaverSetting.Black, true, recording = false, idleForMs = 0))
            .isNull()
        assertWithMessage("a clock that reads a touch in the future still waits the full timeout, no more")
            .that(ScreenSaverPolicy.msUntilChange(ScreenSaverSetting.Dim, false, recording = true, idleForMs = -5_000))
            .isEqualTo(idle)
    }

    // ── what each mode does ─────────────────────────────────────────────────────────────

    @Test
    fun `awake always hands the brightness back to the system`() {
        assertThat(ScreenSaverPolicy.windowBrightness(ScreenSaverMode.Awake))
            .isEqualTo(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        assertThat(ScreenSaverPolicy.windowBrightness(ScreenSaverMode.Dim)).isEqualTo(0.05f)
        assertThat(ScreenSaverPolicy.windowBrightness(ScreenSaverMode.Black)).isEqualTo(0.01f)
    }

    @Test
    fun `only the black screen detaches the preview and swallows the waking touch`() {
        assertThat(ScreenSaverMode.entries.filter(ScreenSaverPolicy::detachesPreview))
            .containsExactly(ScreenSaverMode.Black)
        assertThat(ScreenSaverMode.entries.filter(ScreenSaverPolicy::swallowsWakingTouch))
            .containsExactly(ScreenSaverMode.Black)
    }

    @Test
    fun `the map budget is whichever of heat and the saver asks for less`() {
        assertThat(ScreenSaverPolicy.mapBudget(MapRenderBudget.Full, ScreenSaverMode.Awake)).isEqualTo(MapRenderBudget.Full)
        assertThat(ScreenSaverPolicy.mapBudget(MapRenderBudget.Full, ScreenSaverMode.Dim)).isEqualTo(MapRenderBudget.Reduced)
        assertThat(ScreenSaverPolicy.mapBudget(MapRenderBudget.Full, ScreenSaverMode.Black)).isEqualTo(MapRenderBudget.Frozen)
        // The saver never loosens what heat asked for.
        assertThat(ScreenSaverPolicy.mapBudget(MapRenderBudget.Disabled, ScreenSaverMode.Awake)).isEqualTo(MapRenderBudget.Disabled)
        assertThat(ScreenSaverPolicy.mapBudget(MapRenderBudget.Disabled, ScreenSaverMode.Dim)).isEqualTo(MapRenderBudget.Disabled)
        assertThat(ScreenSaverPolicy.mapBudget(MapRenderBudget.Frozen, ScreenSaverMode.Dim)).isEqualTo(MapRenderBudget.Frozen)
        assertThat(ScreenSaverPolicy.mapBudget(MapRenderBudget.Reduced, ScreenSaverMode.Awake)).isEqualTo(MapRenderBudget.Reduced)
    }

    // ── the overlay's line ──────────────────────────────────────────────────────────────

    @Test
    fun `recorded time is the closed clips plus the clip in progress`() {
        val state = RecordingUiState(
            status = RecorderStatus.Recording,
            sessionDurationMs = 3 * 60_000L,
            segmentStartedAtEpochMs = 1_000_000L,
        )
        assertThat(ScreenSaverPolicy.recordedMs(state, nowEpochMs = 1_000_000L + 90_000L)).isEqualTo(270_000L)
        assertWithMessage("a clock stepped backwards counts the open clip as zero")
            .that(ScreenSaverPolicy.recordedMs(state, nowEpochMs = 500_000L))
            .isEqualTo(180_000L)
        assertWithMessage("between clips")
            .that(ScreenSaverPolicy.recordedMs(state.copy(segmentStartedAtEpochMs = null), nowEpochMs = 0))
            .isEqualTo(180_000L)
    }

    @Test
    fun `the overlay line shows hours and minutes recorded`() {
        assertThat(ScreenSaverPolicy.overlayLine(0)).isEqualTo("● REC 00:00 · tap to show")
        assertThat(ScreenSaverPolicy.overlayLine(59_999)).contains("REC 00:00")
        assertThat(ScreenSaverPolicy.overlayLine((2 * 60 + 5) * 60_000L)).contains("REC 02:05")
        assertThat(ScreenSaverPolicy.overlayLine(-1)).contains("REC 00:00")
    }

    @Test
    fun `the overlay line moves on each recorded minute and holds within one`() {
        val positions = ScreenSaverPolicy.OVERLAY_POSITIONS
        assertThat(positions.toSet()).hasSize(positions.size)
        assertThat(ScreenSaverPolicy.overlayPosition(0)).isEqualTo(positions[0])
        assertThat(ScreenSaverPolicy.overlayPosition(59_999)).isEqualTo(positions[0])
        assertThat(ScreenSaverPolicy.overlayPosition(-1)).isEqualTo(positions[0])
        for (minute in 0L until positions.size * 3L) {
            val here = ScreenSaverPolicy.overlayPosition(minute * 60_000L)
            val next = ScreenSaverPolicy.overlayPosition((minute + 1) * 60_000L)
            assertWithMessage("minute $minute").that(next).isNotEqualTo(here)
        }
        // Every position is used, and the cycle repeats.
        assertThat((0 until positions.size).map { ScreenSaverPolicy.overlayPosition(it * 60_000L) })
            .containsExactlyElementsIn(positions)
        assertThat(ScreenSaverPolicy.overlayPosition(positions.size * 60_000L)).isEqualTo(positions[0])
        // Hours in, it still has somewhere valid to be.
        assertThat(positions).contains(ScreenSaverPolicy.overlayPosition(1_000L * 60 * 60_000L + 7))
    }

    // ── the waking touch ────────────────────────────────────────────────────────────────

    @Test
    fun `a gesture that starts on the black screen is swallowed to its end, even after the screen wakes`() {
        val filter = WakeTouchFilter()
        assertThat(filter.onTouch(gestureStart = true, gestureEnd = false, mode = ScreenSaverMode.Black)).isTrue()
        // The down woke the screen; the rest of the same gesture must still not reach the UI.
        assertThat(filter.onTouch(gestureStart = false, gestureEnd = false, mode = ScreenSaverMode.Awake)).isTrue()
        assertThat(filter.onTouch(gestureStart = false, gestureEnd = true, mode = ScreenSaverMode.Awake)).isTrue()
        // The next tap is an ordinary tap.
        assertThat(filter.onTouch(gestureStart = true, gestureEnd = false, mode = ScreenSaverMode.Awake)).isFalse()
        assertThat(filter.onTouch(gestureStart = false, gestureEnd = true, mode = ScreenSaverMode.Awake)).isFalse()
    }

    @Test
    fun `a gesture that starts on a visible screen is never cut off`() {
        val filter = WakeTouchFilter()
        assertThat(filter.onTouch(gestureStart = true, gestureEnd = false, mode = ScreenSaverMode.Dim)).isFalse()
        // The saver going black mid-gesture does not steal the rest of it.
        assertThat(filter.onTouch(gestureStart = false, gestureEnd = false, mode = ScreenSaverMode.Black)).isFalse()
        assertThat(filter.onTouch(gestureStart = false, gestureEnd = true, mode = ScreenSaverMode.Black)).isFalse()
    }

    @Test
    fun `a cancelled gesture ends the swallowing too`() {
        val filter = WakeTouchFilter()
        assertThat(filter.onTouch(gestureStart = true, gestureEnd = false, mode = ScreenSaverMode.Black)).isTrue()
        assertThat(filter.onTouch(gestureStart = false, gestureEnd = true, mode = ScreenSaverMode.Black)).isTrue()
        assertThat(filter.onTouch(gestureStart = true, gestureEnd = true, mode = ScreenSaverMode.Awake)).isFalse()
    }
}
