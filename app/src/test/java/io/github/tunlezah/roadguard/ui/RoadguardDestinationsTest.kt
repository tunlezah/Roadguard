package io.github.tunlezah.roadguard.ui

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.github.tunlezah.roadguard.ui.RoadguardDestination.About
import io.github.tunlezah.roadguard.ui.RoadguardDestination.Diagnostics
import io.github.tunlezah.roadguard.ui.RoadguardDestination.EventSettings
import io.github.tunlezah.roadguard.ui.RoadguardDestination.FirstRun
import io.github.tunlezah.roadguard.ui.RoadguardDestination.Gallery
import io.github.tunlezah.roadguard.ui.RoadguardDestination.LocationReminders
import io.github.tunlezah.roadguard.ui.RoadguardDestination.Main
import io.github.tunlezah.roadguard.ui.RoadguardDestination.MapSettings
import io.github.tunlezah.roadguard.ui.RoadguardDestination.OverlaySettings
import io.github.tunlezah.roadguard.ui.RoadguardDestination.Player
import io.github.tunlezah.roadguard.ui.RoadguardDestination.PowerSettings
import io.github.tunlezah.roadguard.ui.RoadguardDestination.PrivacySettings
import io.github.tunlezah.roadguard.ui.RoadguardDestination.RecordingSettings
import io.github.tunlezah.roadguard.ui.RoadguardDestination.ReminderPlaceEditor
import io.github.tunlezah.roadguard.ui.RoadguardDestination.Settings
import io.github.tunlezah.roadguard.ui.RoadguardDestination.Storage
import io.github.tunlezah.roadguard.ui.security.FakeUnlockGate
import org.junit.Test

/**
 * The lock-screen rule for screens: which ones need an unlock, that the back stack only lets those
 * on through the gate, and that a re-locked phone drops them.
 */
class RoadguardDestinationsTest {

    private val gated = listOf(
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
        ReminderPlaceEditor(placeId = null),
        ReminderPlaceEditor(placeId = 7L),
    )

    private val open = listOf(Main, Gallery, About, Player(segmentId = 3L), FirstRun)

    @Test
    fun `only the live screen, the recordings, the player and About are open over the lock screen`() {
        gated.forEach { assertWithMessage(it.toString()).that(it.requiresUnlock).isTrue() }
        open.forEach { assertWithMessage(it.toString()).that(it.requiresUnlock).isFalse() }
    }

    @Test
    fun `while locked, no gated screen is entered`() {
        gated.forEach { destination ->
            val gate = FakeUnlockGate(locked = true)
            val stack = RoadguardBackStack()

            stack.open(destination, gate)

            assertWithMessage(destination.toString()).that(stack.entries).containsExactly(Main)
            assertWithMessage(destination.toString()).that(gate.unlockRequests).isEqualTo(1)
        }
    }

    @Test
    fun `a successful unlock enters the gated screen, once`() {
        gated.forEach { destination ->
            val gate = FakeUnlockGate(locked = true)
            val stack = RoadguardBackStack()

            stack.open(destination, gate)
            gate.succeed()

            assertWithMessage(destination.toString()).that(stack.entries).containsExactly(Main, destination).inOrder()
        }
    }

    @Test
    fun `a cancelled unlock leaves the stack as it was`() {
        gated.forEach { destination ->
            val gate = FakeUnlockGate(locked = true)
            val stack = RoadguardBackStack()
            stack.open(Gallery, gate)

            stack.open(destination, gate)
            gate.cancel()

            assertWithMessage(destination.toString()).that(stack.entries).containsExactly(Main, Gallery).inOrder()
            assertThat(gate.isLocked()).isTrue()
        }
    }

    @Test
    fun `an unlocked phone enters a gated screen without asking`() {
        val gate = FakeUnlockGate(locked = false)
        val stack = RoadguardBackStack()

        stack.open(Settings, gate)

        assertThat(stack.current).isEqualTo(Settings)
        assertThat(gate.unlockRequests).isEqualTo(0)
    }

    @Test
    fun `open screens are entered over the lock screen without asking`() {
        val gate = FakeUnlockGate(locked = true)
        val stack = RoadguardBackStack()

        stack.open(Gallery, gate)
        stack.open(Player(3L), gate)
        stack.replace(Player(4L), gate)
        stack.pop()
        stack.open(About, gate)

        assertThat(stack.entries).containsExactly(Main, Gallery, About).inOrder()
        assertThat(gate.unlockRequests).isEqualTo(0)
    }

    @Test
    fun `a swap onto a gated screen goes through the gate too`() {
        val gate = FakeUnlockGate(locked = true)
        val stack = RoadguardBackStack()
        stack.open(Gallery, gate)

        stack.replace(Storage, gate)
        assertThat(stack.entries).containsExactly(Main, Gallery).inOrder()

        gate.succeed()
        assertThat(stack.entries).containsExactly(Main, Storage).inOrder()
    }

    @Test
    fun `opening the screen already on top does not stack it twice`() {
        val gate = FakeUnlockGate(locked = false)
        val stack = RoadguardBackStack()

        stack.open(Gallery, gate)
        stack.open(Gallery, gate)

        assertThat(stack.entries).containsExactly(Main, Gallery).inOrder()
    }

    @Test
    fun `re-locking with a gated screen on top goes back to the live screen`() {
        val gate = FakeUnlockGate(locked = false)
        val stack = RoadguardBackStack()
        stack.open(Settings, gate)
        stack.open(Storage, gate)

        assertThat(stack.resetIfLocked(locked = true)).isTrue()

        assertThat(stack.entries).containsExactly(Main)
    }

    @Test
    fun `re-locking with a gated screen underneath an open one also goes back`() {
        // Settings under the gallery would otherwise be one Back press away.
        val gate = FakeUnlockGate(locked = false)
        val stack = RoadguardBackStack()
        stack.open(Settings, gate)
        stack.open(Gallery, gate)
        stack.open(Player(3L), gate)

        assertThat(stack.resetIfLocked(locked = true)).isTrue()

        assertThat(stack.entries).containsExactly(Main)
    }

    @Test
    fun `re-locking on open screens leaves them where they were`() {
        val gate = FakeUnlockGate(locked = true)
        val stack = RoadguardBackStack()
        stack.open(Gallery, gate)
        stack.open(Player(3L), gate)

        assertThat(stack.resetIfLocked(locked = true)).isFalse()

        assertThat(stack.entries).containsExactly(Main, Gallery, Player(3L)).inOrder()
    }

    @Test
    fun `resuming unlocked keeps gated screens`() {
        val gate = FakeUnlockGate(locked = false)
        val stack = RoadguardBackStack()
        stack.open(Settings, gate)

        assertThat(stack.resetIfLocked(locked = false)).isFalse()

        assertThat(stack.entries).containsExactly(Main, Settings).inOrder()
    }

    @Test
    fun `the navigation fade is switched off when the thermal plan asks for less animation`() {
        assertThat(navigationFadeMillis(reduceUiAnimation = false)).isEqualTo(120)
        assertThat(navigationFadeMillis(reduceUiAnimation = true)).isEqualTo(0)
    }
}
