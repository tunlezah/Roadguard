package io.github.tunlezah.roadguard.ui

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.ui.security.FakeUnlockGate
import org.junit.Test

/**
 * The main screen's microphone switch and map-download retry over the lock screen: neither may
 * happen until the gate lets it through, and both happen at once on an unlocked phone.
 */
class MainScreenGatedActionsTest {

    private class Calls {
        var permissionRequests = 0
        val microphoneWrites = mutableListOf<Boolean>()
        var mapRetries = 0
    }

    private fun actions(gate: FakeUnlockGate, calls: Calls) = MainScreenGatedActions(
        gate = gate,
        requestMicrophonePermission = { calls.permissionRequests++ },
        setMicrophoneEnabled = { calls.microphoneWrites += it },
        retryMapInstall = { calls.mapRetries++ },
    )

    @Test
    fun `while locked, switching the microphone on does nothing until the unlock succeeds`() {
        val gate = FakeUnlockGate(locked = true)
        val calls = Calls()

        actions(gate, calls).toggleMicrophone(true)

        assertThat(calls.permissionRequests).isEqualTo(0)
        assertThat(calls.microphoneWrites).isEmpty()
        assertThat(gate.unlockRequests).isEqualTo(1)

        gate.succeed()

        assertThat(calls.permissionRequests).isEqualTo(1)
        assertThat(calls.microphoneWrites).isEmpty()
    }

    @Test
    fun `while locked, switching the microphone off does nothing until the unlock succeeds`() {
        val gate = FakeUnlockGate(locked = true)
        val calls = Calls()

        actions(gate, calls).toggleMicrophone(false)

        assertThat(calls.microphoneWrites).isEmpty()

        gate.succeed()

        assertThat(calls.microphoneWrites).containsExactly(false)
        assertThat(calls.permissionRequests).isEqualTo(0)
    }

    @Test
    fun `a cancelled unlock leaves the microphone setting alone`() {
        val gate = FakeUnlockGate(locked = true)
        val calls = Calls()
        val actions = actions(gate, calls)

        actions.toggleMicrophone(false)
        actions.toggleMicrophone(true)
        gate.cancel()

        assertThat(calls.microphoneWrites).isEmpty()
        assertThat(calls.permissionRequests).isEqualTo(0)
    }

    @Test
    fun `while locked, the map retry does not start a download until the unlock succeeds`() {
        val gate = FakeUnlockGate(locked = true)
        val calls = Calls()
        val actions = actions(gate, calls)

        actions.retryMapInstall()
        assertThat(calls.mapRetries).isEqualTo(0)
        assertThat(gate.unlockRequests).isEqualTo(1)

        gate.succeed()
        assertThat(calls.mapRetries).isEqualTo(1)
    }

    @Test
    fun `a cancelled unlock starts no download`() {
        val gate = FakeUnlockGate(locked = true)
        val calls = Calls()

        actions(gate, calls).retryMapInstall()
        gate.cancel()

        assertThat(calls.mapRetries).isEqualTo(0)
    }

    @Test
    fun `unlocked, every action runs at once without asking for an unlock`() {
        val gate = FakeUnlockGate(locked = false)
        val calls = Calls()
        val actions = actions(gate, calls)

        actions.toggleMicrophone(true)
        actions.toggleMicrophone(false)
        actions.retryMapInstall()

        assertThat(calls.permissionRequests).isEqualTo(1)
        assertThat(calls.microphoneWrites).containsExactly(false)
        assertThat(calls.mapRetries).isEqualTo(1)
        assertThat(gate.unlockRequests).isEqualTo(0)
    }
}
