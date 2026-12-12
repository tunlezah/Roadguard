package io.github.tunlezah.roadguard.ui

import androidx.compose.runtime.mutableStateListOf
import io.github.tunlezah.roadguard.ui.security.UnlockGate

/**
 * Roadguard's screens.
 *
 * A sealed set of destinations with a tiny hand-rolled back stack instead of Navigation-Compose:
 * the app has one primary screen plus a handful of leaves, none of them deep-linked, and the
 * recorder's state lives in the service rather than in a nav graph. Adding a navigation library
 * for this shape would be a dependency without a job.
 */
sealed interface RoadguardDestination {
    data object Main : RoadguardDestination
    data object FirstRun : RoadguardDestination
    data object Settings : RoadguardDestination
    data object RecordingSettings : RoadguardDestination
    data object OverlaySettings : RoadguardDestination
    data object EventSettings : RoadguardDestination
    data object PowerSettings : RoadguardDestination
    data object MapSettings : RoadguardDestination
    data object PrivacySettings : RoadguardDestination
    data object Storage : RoadguardDestination
    data object Diagnostics : RoadguardDestination
    data object Gallery : RoadguardDestination
    data object About : RoadguardDestination
    data class Player(val segmentId: Long) : RoadguardDestination
    data object LocationReminders : RoadguardDestination

    /** Adds a reminder place ([placeId] null) or edits one. */
    data class ReminderPlaceEditor(val placeId: Long?) : RoadguardDestination

    /**
     * Whether this screen may only be entered once the phone is unlocked.
     *
     * The activity shows over the lock screen so a phone locked in its cradle still shows, and can
     * still stop, the recording. What stays open there is what a driver needs at the roadside and
     * nothing that changes or reveals more than the footage itself: the live screen, the list of
     * recordings, the player and About. Everything else is configuration (settings, storage, the
     * map choice) or more than the footage (saved places; Diagnostics, with what is on disk and in
     * quarantine and what start-up did with it), and someone who picked the phone up must not be
     * able to read or change it without the PIN.
     *
     * Deliberately an exhaustive `when` with no `else`: a new destination has to take a side here
     * before the app compiles, rather than inheriting "open" by accident.
     *
     * [FirstRun] is never on the back stack; it is shown in place of everything until setup is
     * finished, and at that point there is no footage, no saved place and no choice yet to protect.
     */
    val requiresUnlock: Boolean
        get() = when (this) {
            Main, Gallery, About, is Player, FirstRun -> false
            Settings,
            RecordingSettings,
            OverlaySettings,
            EventSettings,
            PowerSettings,
            MapSettings,
            PrivacySettings,
            Storage,
            Diagnostics,
            LocationReminders,
            is ReminderPlaceEditor,
            -> true
        }
}

/**
 * The app's back stack, with the lock-screen rule built into how a screen is entered.
 *
 * Kept out of the composable so the rule can be tested on the JVM: [open] and [replace] are the
 * only ways onto the stack, and both send a destination that [RoadguardDestination.requiresUnlock]
 * through the [UnlockGate]. A cancelled or failed unlock therefore leaves the stack exactly as it
 * was. The list is snapshot state, so the navigation host recomposes when it changes.
 */
class RoadguardBackStack {

    private val stack = mutableStateListOf<RoadguardDestination>(RoadguardDestination.Main)

    /** The stack, bottom first. Never empty; the bottom is always [RoadguardDestination.Main]. */
    val entries: List<RoadguardDestination> get() = stack

    val current: RoadguardDestination get() = stack.last()

    val canPop: Boolean get() = stack.size > 1

    /** Goes to [destination], through [gate] when it requires an unlock. */
    fun open(destination: RoadguardDestination, gate: UnlockGate) {
        if (destination.requiresUnlock) {
            gate.runWhenUnlocked { push(destination) }
        } else {
            push(destination)
        }
    }

    fun pop() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
    }

    /**
     * Swaps the top of the stack, so stepping through a trip's clips does not pile up screens.
     * Gated the same way as [open], so a swap can never be a way round the lock.
     */
    fun replace(destination: RoadguardDestination, gate: UnlockGate) {
        if (destination.requiresUnlock) {
            gate.runWhenUnlocked { stack[stack.lastIndex] = destination }
        } else {
            stack[stack.lastIndex] = destination
        }
    }

    /**
     * Back to the live screen when the phone has locked with a gated screen anywhere on the stack.
     *
     * Anywhere, not only on top: Settings under the gallery would otherwise be one Back press away
     * from someone who found the phone locked on the gallery. Returns whether it reset.
     */
    fun resetIfLocked(locked: Boolean): Boolean {
        if (!locked || stack.none { it.requiresUnlock }) return false
        stack.clear()
        stack.add(RoadguardDestination.Main)
        return true
    }

    private fun push(destination: RoadguardDestination) {
        if (stack.last() != destination) stack.add(destination)
    }
}
