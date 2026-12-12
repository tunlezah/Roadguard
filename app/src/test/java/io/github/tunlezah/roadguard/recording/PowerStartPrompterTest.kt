package io.github.tunlezah.roadguard.recording

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.settings.PowerConnectedAction
import io.github.tunlezah.roadguard.settings.Settings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The "power connected while Roadguard is in the background" prompt: only on a rising edge, only
 * when the same rule that would start recording on screen says yes, never while the app is in the
 * foreground (the activity handles that itself), and withdrawn when power goes away.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PowerStartPrompterTest {

    private val ready = Settings(setupComplete = true, onPowerConnected = PowerConnectedAction.StartRecording)

    private class Harness(
        scope: TestScope,
        initialPower: Boolean,
        var settings: Settings,
        var userStopped: Boolean = false,
        var sessionActive: Boolean = false,
        var foreground: Boolean = false,
    ) {
        val power = MutableStateFlow(initialPower)
        var prompts = 0
        var withdrawals = 0

        val prompter = PowerStartPrompter(
            scope = scope.backgroundScope,
            onExternalPower = power,
            loadSettings = { settings },
            userStopped = { userStopped },
            sessionActive = { sessionActive },
            appInForeground = { foreground },
            prompt = { prompts++ },
            withdraw = { withdrawals++ },
        )
    }

    private fun TestScope.harness(initialPower: Boolean = false, settings: Settings = ready) =
        Harness(this, initialPower, settings).also { it.prompter.start() }

    @Test
    fun `power arriving in the background posts the prompt`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()
        h.power.value = true
        assertThat(h.prompts).isEqualTo(1)
    }

    @Test
    fun `starting up already on power is not power arriving`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness(initialPower = true)
        assertThat(h.prompts).isEqualTo(0)
        assertThat(h.withdrawals).isEqualTo(0)
    }

    @Test
    fun `every gate the on-screen start has is honoured, plus the foreground one`() = runTest(UnconfinedTestDispatcher()) {
        val cases = listOf<Harness.() -> Unit>(
            { foreground = true },
            { userStopped = true },
            { sessionActive = true },
            { settings = ready.copy(setupComplete = false) },
            { settings = ready.copy(onPowerConnected = PowerConnectedAction.DoNothing) },
            { settings = ready.copy(onPowerConnected = PowerConnectedAction.Prompt) },
        )
        for (case in cases) {
            val h = harness()
            h.case()
            h.power.value = true
            assertThat(h.prompts).isEqualTo(0)
        }
    }

    @Test
    fun `power going away withdraws the prompt, and coming back prompts again`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()
        h.power.value = true
        h.power.value = false
        assertThat(h.withdrawals).isEqualTo(1)
        h.power.value = true
        assertThat(h.prompts).isEqualTo(2)
    }

    @Test
    fun `starting twice watches once`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()
        h.prompter.start()
        h.power.value = true
        assertThat(h.prompts).isEqualTo(1)
    }

    @Test
    fun `the pure rule agrees with the on-screen policy whenever the app is in the background`() {
        for (setup in listOf(true, false)) {
            for (action in PowerConnectedAction.entries) {
                for (stopped in listOf(true, false)) {
                    for (active in listOf(true, false)) {
                        val settings = Settings(setupComplete = setup, onPowerConnected = action)
                        val expected = AutoStartPolicy.shouldStartOnPowerConnected(setup, action, stopped, active)
                        assertThat(PowerStartPrompter.shouldPrompt(false, settings, stopped, active)).isEqualTo(expected)
                        assertThat(PowerStartPrompter.shouldPrompt(true, settings, stopped, active)).isFalse()
                    }
                }
            }
        }
    }
}
