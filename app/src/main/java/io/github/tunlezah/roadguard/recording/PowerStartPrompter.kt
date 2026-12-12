package io.github.tunlezah.roadguard.recording

import android.app.ActivityManager
import android.content.Context
import io.github.tunlezah.roadguard.core.RoadguardContainer
import io.github.tunlezah.roadguard.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Offers to start recording when vehicle power arrives while Roadguard is in the background.
 *
 * "Start when power is connected" is acted on by the activity, because a camera foreground
 * service may only be promoted from a visible app -- so the setting used to do nothing at all when
 * the phone was plugged in with Roadguard behind another app, or with the screen off. Android does
 * not let a camera service start from there, so this cannot start recording either. What it can
 * do is post the one-tap resume prompt ("Power connected - tap to start recording"): the tap opens
 * the app, and a visible app may start the camera.
 *
 * Only a *rising* edge counts, as in the activity: a process that starts up already on power has
 * not seen power arrive. The same [AutoStartPolicy] rule decides -- setup done, the setting on, no
 * explicit Stop in force, no session already running -- plus one rule of its own: the app is not
 * in the foreground, where the activity is already starting recording itself. When power goes
 * away again the prompt is withdrawn, because it would now be offering to start on a phone that is
 * no longer on power.
 *
 * It lives for the process, like the power monitor it watches; it holds nothing but a collector on
 * an existing state flow, so it costs nothing between drives. It can only act while the process is
 * alive -- Roadguard deliberately keeps no service running between drives just to listen.
 */
class PowerStartPrompter(
    private val scope: CoroutineScope,
    private val onExternalPower: Flow<Boolean>,
    private val loadSettings: suspend () -> Settings,
    private val userStopped: () -> Boolean,
    private val sessionActive: () -> Boolean,
    private val appInForeground: () -> Boolean,
    private val prompt: () -> Unit,
    private val withdraw: () -> Unit,
) {

    private var job: Job? = null

    /** Starts watching. Idempotent. */
    fun start() {
        if (job != null) return
        job = scope.launch {
            var wasOnPower: Boolean? = null
            onExternalPower.distinctUntilChanged().collect { onPower ->
                val previous = wasOnPower
                wasOnPower = onPower
                when {
                    previous == false && onPower -> considerPrompt()
                    previous == true && !onPower -> withdraw()
                }
            }
        }
    }

    private suspend fun considerPrompt() {
        // The persisted settings, not a hot snapshot that may still hold the compiled-in defaults.
        val settings = loadSettings()
        if (shouldPrompt(
                appInForeground = appInForeground(),
                settings = settings,
                userStopped = userStopped(),
                sessionActive = sessionActive(),
            )
        ) {
            prompt()
        }
    }

    companion object {
        /** Whether a rising power edge should post the prompt. */
        fun shouldPrompt(
            appInForeground: Boolean,
            settings: Settings,
            userStopped: Boolean,
            sessionActive: Boolean,
        ): Boolean = !appInForeground &&
            AutoStartPolicy.shouldStartOnPowerConnected(
                setupComplete = settings.setupComplete,
                action = settings.onPowerConnected,
                userStopped = userStopped,
                sessionActive = sessionActive,
            )

        /**
         * Whether one of this process's activities is in the foreground. Asked of the platform
         * directly, which needs no extra library and no lifecycle observer of its own.
         */
        fun isProcessInForeground(): Boolean {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }

        /** Wires the prompter to the container's process-lifetime pieces and starts it. */
        fun startFor(context: Context, container: RoadguardContainer): PowerStartPrompter {
            val notifications by lazy {
                RecordingNotifications(context) { container.sessionJournal.issueResumeToken() }
                    // The recording service may never have run in this process to create them.
                    .also { it.ensureChannels() }
            }
            return PowerStartPrompter(
                scope = container.applicationScope,
                onExternalPower = container.powerMonitor.state.map { it.isOnExternalPower },
                loadSettings = { container.settingsRepository.settings.first() },
                userStopped = { container.sessionJournal.wasUserStopped() },
                sessionActive = { container.recordingController.state.value.isSessionActive },
                appInForeground = ::isProcessInForeground,
                prompt = { notifications.notifyPowerPrompt() },
                withdraw = { notifications.cancelAlert(RecordingNotifications.NOTIFICATION_POWER_PROMPT) },
            ).also { it.start() }
        }
    }
}
