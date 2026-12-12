package io.github.tunlezah.roadguard.recording

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.github.tunlezah.roadguard.settings.PowerConnectedAction
import io.github.tunlezah.roadguard.settings.Settings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The "power connected - tap to start recording" prompt: only on a rising edge, never before setup,
 * under an explicit Stop or during a session; for "Start recording" only while the app is in the
 * background (the activity handles the foreground itself), for "Ask me" in the foreground too, for
 * "Do nothing" never; withdrawn when power goes away; and an unknown plug state is no edge at all.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PowerStartPrompterTest {

    private val ready = Settings(setupComplete = true, onPowerConnected = PowerConnectedAction.StartRecording)

    private class Harness(
        scope: TestScope,
        initialPower: Boolean?,
        var settings: Settings,
        var userStopped: Boolean = false,
        var sessionActive: Boolean = false,
        var foreground: Boolean = false,
    ) {
        val power = MutableStateFlow<Boolean?>(initialPower)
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

    private fun TestScope.harness(initialPower: Boolean? = false, settings: Settings = ready) =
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
            { settings = ready.copy(onPowerConnected = PowerConnectedAction.Prompt, setupComplete = false) },
            { settings = ready.copy(onPowerConnected = PowerConnectedAction.Prompt); userStopped = true },
            { settings = ready.copy(onPowerConnected = PowerConnectedAction.Prompt); sessionActive = true },
        )
        for (case in cases) {
            val h = harness()
            h.case()
            h.power.value = true
            assertThat(h.prompts).isEqualTo(0)
        }
    }

    @Test
    fun `ask me prompts whether or not the app is in the foreground`() = runTest(UnconfinedTestDispatcher()) {
        for (foreground in listOf(false, true)) {
            val h = harness(settings = ready.copy(onPowerConnected = PowerConnectedAction.Prompt))
            h.foreground = foreground
            h.power.value = true
            assertThat(h.prompts).isEqualTo(1)
        }
    }

    @Test
    fun `an unknown plug state is no evidence, so the first real reading is not power arriving`() =
        runTest(UnconfinedTestDispatcher()) {
            // Started before the first battery broadcast, then the phone turns out to be on power.
            val h = harness(initialPower = null)
            h.power.value = true
            assertThat(h.prompts).isEqualTo(0)
            // Unknown in between changes nothing either way: no withdrawal, and no new edge after it.
            h.power.value = null
            h.power.value = true
            assertThat(h.prompts).isEqualTo(0)
            assertThat(h.withdrawals).isEqualTo(0)
            // A real off-then-on still counts.
            h.power.value = false
            h.power.value = true
            assertThat(h.prompts).isEqualTo(1)
            assertThat(h.withdrawals).isEqualTo(1)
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
    fun `the pure rule, for every setting, in the foreground and the background`() {
        for (setup in listOf(true, false)) {
            for (action in PowerConnectedAction.entries) {
                for (stopped in listOf(true, false)) {
                    for (active in listOf(true, false)) {
                        for (foreground in listOf(true, false)) {
                            val settings = Settings(setupComplete = setup, onPowerConnected = action)
                            val gatesOpen = setup && !stopped && !active
                            val expected = gatesOpen && when (action) {
                                PowerConnectedAction.StartRecording -> !foreground
                                PowerConnectedAction.Prompt -> true
                                PowerConnectedAction.DoNothing -> false
                            }
                            assertWithMessage("setup=$setup action=$action stopped=$stopped active=$active foreground=$foreground")
                                .that(PowerStartPrompter.shouldPrompt(foreground, settings, stopped, active))
                                .isEqualTo(expected)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `in the background, start-recording prompts exactly when the on-screen start would have started`() {
        for (setup in listOf(true, false)) {
            for (stopped in listOf(true, false)) {
                for (active in listOf(true, false)) {
                    val action = PowerConnectedAction.StartRecording
                    val settings = Settings(setupComplete = setup, onPowerConnected = action)
                    assertThat(PowerStartPrompter.shouldPrompt(false, settings, stopped, active))
                        .isEqualTo(AutoStartPolicy.shouldStartOnPowerConnected(setup, action, stopped, active))
                }
            }
        }
    }
}
