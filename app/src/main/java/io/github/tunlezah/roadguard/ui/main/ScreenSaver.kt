package io.github.tunlezah.roadguard.ui.main

import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.tunlezah.roadguard.recording.RecordingUiState
import io.github.tunlezah.roadguard.settings.ScreenSaverSetting
import io.github.tunlezah.roadguard.thermal.MapRenderBudget
import kotlinx.coroutines.delay
import java.util.Locale

/** What the display is doing right now, as the screen saver decided it. */
enum class ScreenSaverMode {
    /** Normal brightness, everything drawn. */
    Awake,

    /** Window brightness turned right down; the UI is still drawn and still usable. */
    Dim,

    /** A black overlay over everything, the preview detached and the map not rendered. */
    Black,
}

/**
 * When the screen dims or goes black during a recording.
 *
 * The display is the largest single draw on a phone and the largest single source of heat on a
 * dashboard, and the recording needs none of it: the camera writes the same file whether anyone is
 * looking or not. A driver glances at the screen rarely and touches it more rarely still, so after
 * [IDLE_TIMEOUT_MS] without a touch the screen gives back what the driver chose to give back, and
 * any touch brings it back for another thirty seconds.
 *
 * The screen is never let *sleep* from here. Keep-screen-on is left exactly as it was, so the phone
 * does not lock and the first tap shows the screen at once instead of asking for a PIN mid-drive.
 *
 * Pure, so the rule a driver relies on is unit tested rather than discovered on a dashboard.
 */
object ScreenSaverPolicy {

    /** How long without a touch before the saver comes on. */
    const val IDLE_TIMEOUT_MS = 30_000L

    /** Window brightness while dimmed: still readable in a dark cabin, barely lit in daylight. */
    const val DIM_BRIGHTNESS = 0.05f

    /** Window brightness behind the black overlay: there is nothing to see but one line of text. */
    const val BLACK_BRIGHTNESS = 0.01f

    /**
     * The mode for these inputs.
     *
     * @param setting the driver's choice.
     * @param thermalDim the thermal plan asks for the display to dim. It raises [ScreenSaverSetting.Off]
     *   to a dim and never lowers [ScreenSaverSetting.Black]: heat may only take more away.
     * @param recording frames are being written. Nothing happens otherwise: a driver looking at
     *   a stopped, reconnecting or parked recorder needs to see why.
     * @param idleForMs how long since the screen was last touched.
     * @param windowFocused the activity's window has input focus. A dialog has a window of its
     *   own, and touches inside it never reach the activity, so they cannot reset the idle timer: a
     *   driver working in a delete confirmation or a settings choice for thirty seconds would have
     *   the screen dimmed, or blacked out, under them. So while the activity's window does not have
     *   focus the screen stays awake. A window that never gets focus back leaves the screen bright,
     *   which costs power but never hides anything from the driver.
     */
    fun mode(
        setting: ScreenSaverSetting,
        thermalDim: Boolean,
        recording: Boolean,
        idleForMs: Long,
        windowFocused: Boolean = true,
    ): ScreenSaverMode {
        if (!recording || !windowFocused) return ScreenSaverMode.Awake
        val target = target(setting, thermalDim)
        return if (idleForMs >= IDLE_TIMEOUT_MS) target else ScreenSaverMode.Awake
    }

    /**
     * How long until [mode] will change with nothing else changing, or null when only a change of
     * input can change it. Lets the caller sleep exactly as long as it needs to instead of polling.
     */
    fun msUntilChange(
        setting: ScreenSaverSetting,
        thermalDim: Boolean,
        recording: Boolean,
        idleForMs: Long,
        windowFocused: Boolean = true,
    ): Long? {
        if (!recording || !windowFocused || target(setting, thermalDim) == ScreenSaverMode.Awake) return null
        return if (idleForMs >= IDLE_TIMEOUT_MS) null else IDLE_TIMEOUT_MS - idleForMs.coerceAtLeast(0)
    }

    /** The window brightness for [mode]; [WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE] hands it back to the system. */
    fun windowBrightness(mode: ScreenSaverMode): Float = when (mode) {
        ScreenSaverMode.Awake -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        ScreenSaverMode.Dim -> DIM_BRIGHTNESS
        ScreenSaverMode.Black -> BLACK_BRIGHTNESS
    }

    /**
     * The map budget once the saver is taken into account: whichever of the thermal budget and the
     * saver's asks for less. Dimmed, the map still moves once per fix, so a glance shows where the
     * car is; behind the black overlay nobody can see it, so it draws nothing at all.
     */
    fun mapBudget(thermal: MapRenderBudget, mode: ScreenSaverMode): MapRenderBudget {
        val saver = when (mode) {
            ScreenSaverMode.Awake -> MapRenderBudget.Full
            ScreenSaverMode.Dim -> MapRenderBudget.Reduced
            ScreenSaverMode.Black -> MapRenderBudget.Frozen
        }
        return if (saver.ordinal > thermal.ordinal) saver else thermal
    }

    /** Whether the camera preview surface is detached. Only behind the black overlay is it unseen. */
    fun detachesPreview(mode: ScreenSaverMode): Boolean = mode == ScreenSaverMode.Black

    /**
     * Whether the touch that wakes the screen is kept from the UI underneath.
     *
     * In black mode the driver cannot see what is under their finger, so the tap that wakes the
     * screen must not also press Stop or Protect. Dimmed, the controls are visible and a tap means
     * what it says.
     */
    fun swallowsWakingTouch(mode: ScreenSaverMode): Boolean = mode == ScreenSaverMode.Black

    /**
     * How long this session has recorded: the clips already closed plus the one being written.
     * The wall clock is only used for the clip in progress, and a clock that has stepped backwards
     * counts that clip as zero rather than subtracting from the total.
     */
    fun recordedMs(recording: RecordingUiState, nowEpochMs: Long): Long {
        val current = recording.segmentStartedAtEpochMs?.let { (nowEpochMs - it).coerceAtLeast(0) } ?: 0L
        return recording.sessionDurationMs.coerceAtLeast(0) + current
    }

    /** The one line the black overlay shows, so the driver can tell the recording is still running. */
    fun overlayLine(recordedMs: Long): String {
        val totalMinutes = recordedMs.coerceAtLeast(0) / 60_000L
        val clock = String.format(Locale.ROOT, "%02d:%02d", totalMinutes / 60, totalMinutes % 60)
        return "● REC $clock · tap to show"
    }

    /**
     * Where the black overlay's line sits: one of [OVERLAY_POSITIONS], moving on each recorded
     * minute. The same few pixels lit for hours on a dark screen are what can leave a ghost on an
     * OLED panel, so the line does not stay in one place. It moves only when its text changes
     * anyway, so it costs no extra redraws.
     */
    fun overlayPosition(recordedMs: Long): Alignment {
        val minute = recordedMs.coerceAtLeast(0) / 60_000L
        return OVERLAY_POSITIONS[(minute % OVERLAY_POSITIONS.size).toInt()]
    }

    /** The places the black overlay's line moves between, spread over the screen. */
    val OVERLAY_POSITIONS: List<Alignment> = listOf(
        Alignment.BottomCenter,
        Alignment.TopStart,
        Alignment.CenterEnd,
        Alignment.BottomStart,
        Alignment.TopEnd,
        Alignment.Center,
    )

    private fun target(setting: ScreenSaverSetting, thermalDim: Boolean): ScreenSaverMode = when (setting) {
        ScreenSaverSetting.Black -> ScreenSaverMode.Black
        ScreenSaverSetting.Dim -> ScreenSaverMode.Dim
        ScreenSaverSetting.Off -> if (thermalDim) ScreenSaverMode.Dim else ScreenSaverMode.Awake
    }
}

/**
 * Keeps the touch that wakes a black screen away from the controls under it.
 *
 * Decided once per gesture, on its first event, so a gesture that started on a black screen is
 * swallowed to its end even though the screen wakes half-way through it, and a gesture that
 * started on a visible screen is never cut off. Not thread-safe; touch events arrive on the main
 * thread only.
 */
class WakeTouchFilter {
    private var swallowing = false

    /**
     * True when this event must not reach the UI.
     *
     * @param gestureStart the first finger went down.
     * @param gestureEnd the last finger went up, or the gesture was cancelled.
     * @param mode the saver's mode as this event arrives.
     */
    fun onTouch(gestureStart: Boolean, gestureEnd: Boolean, mode: ScreenSaverMode): Boolean {
        if (gestureStart) swallowing = ScreenSaverPolicy.swallowsWakingTouch(mode)
        val swallow = swallowing
        if (gestureEnd) swallowing = false
        return swallow
    }
}

/**
 * The saver's current mode, provided by the activity that owns the window's brightness and read by
 * the parts of the UI that render for nobody behind the black overlay (the map). Awake by default,
 * so previews and tests see the normal screen.
 */
val LocalScreenSaverMode = compositionLocalOf { ScreenSaverMode.Awake }

/**
 * The black screen.
 *
 * Covers everything and takes every touch, so whatever is underneath cannot be pressed through it.
 * One line stays visible -- the recording light and how long it has been recording -- because a
 * black phone on a dashboard otherwise looks exactly like a phone that has crashed. The line is
 * plain text, not the pulsing dot from the main screen: an animation would redraw the window every
 * frame, which is the cost this overlay exists to avoid. It changes place once a minute
 * ([ScreenSaverPolicy.overlayPosition]) rather than staying lit in one spot for hours.
 */
@Composable
fun ScreenSaverOverlay(
    recording: RecordingUiState,
    onWake: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Minute resolution is all the line shows, so it is redrawn a few times a minute, not per frame.
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(OVERLAY_TICK_MS)
            value = System.currentTimeMillis()
        }
    }
    val recordedMs = ScreenSaverPolicy.recordedMs(recording, now)
    val line = ScreenSaverPolicy.overlayLine(recordedMs)
    Box(
        modifier = modifier
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = "Show the screen",
                onClick = onWake,
            )
            .semantics { contentDescription = "Screen saver. Recording continues. Tap to show the screen." },
    ) {
        Text(
            text = line,
            style = MaterialTheme.typography.labelMedium,
            color = OverlayTextColour,
            // Inside the system bars and any cutout, wherever the line has moved to.
            modifier = Modifier
                .align(ScreenSaverPolicy.overlayPosition(recordedMs))
                .safeDrawingPadding()
                .padding(24.dp),
        )
    }
}

private const val OVERLAY_TICK_MS = 15_000L

/** Dim grey: readable at a glance in a dark cabin, and no brighter than it has to be. */
private val OverlayTextColour = Color(0xFF8A8A8A)
