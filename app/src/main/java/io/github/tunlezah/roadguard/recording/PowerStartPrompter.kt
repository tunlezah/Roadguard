package io.github.tunlezah.roadguard.recording

import android.app.ActivityManager
import android.content.Context
import io.github.tunlezah.roadguard.core.RoadguardContainer
import io.github.tunlezah.roadguard.power.PlugType
import io.github.tunlezah.roadguard.settings.PowerConnectedAction
import io.github.tunlezah.roadguard.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Posts the one-tap "Power connected - tap to start recording" prompt when vehicle power arrives.
 *
 * Two of the three "When power is connected" choices use it:
 *
 *  * **Start recording.** Acted on by the activity, because a camera foreground service may only
 *    be promoted from a visible app -- so the setting used to do nothing at all when the phone was
 *    plugged in with Roadguard behind another app, or with the screen off. Android does not let a
 *    camera service start from there, so this cannot start recording either. What it can do is
 *    post the prompt: the tap opens the app, and a visible app may start the camera. Only while
 *    the app is *not* in the foreground; in the foreground the activity starts recording itself.
 *  * **Ask me.** The prompt *is* the question, so it is posted whether or not the app is in the
 *    foreground, and the tap is the answer. Nothing starts without it.
 *
 * "Do nothing" posts nothing. Every case also needs setup done, no explicit Stop in force and no
 * session already running ([shouldPrompt]).
 *
 * Only a *rising* edge counts, as in the activity: a process that starts up already on power has
 * not seen power arrive, and a reading whose plug type is still unknown (no battery broadcast yet)
 * is no evidence either way, so it neither raises nor lowers the edge. When power goes away again
 * the prompt is withdrawn, because it would now be offering to start on a phone that is no longer
 * on power.
 *
 * It lives for the process, like the power monitor it watches; it holds nothing but a collector on
 * an existing state flow, so it costs nothing between drives. It can only act while the process is
 * alive -- Roadguard deliberately keeps no service running between drives just to listen.
 */
class PowerStartPrompter(
    private val scope: CoroutineScope,
    /** On external power, or null while that is unknown; nulls are ignored. */
    private val onExternalPower: Flow<Boolean?>,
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
            onExternalPower.filterNotNull().distinctUntilChanged().collect { onPower ->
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
        /**
         * Whether a rising power edge should post the prompt.
         *
         * [PowerConnectedAction.StartRecording] prompts only in the background, where the activity
         * cannot start recording itself; [PowerConnectedAction.Prompt] ("Ask me") prompts in the
         * foreground too, because asking is what the driver chose; [PowerConnectedAction.DoNothing]
         * never prompts. All of them stand down before setup is done, under an explicit Stop, and
         * while a session is already running.
         */
        fun shouldPrompt(
            appInForeground: Boolean,
            settings: Settings,
            userStopped: Boolean,
            sessionActive: Boolean,
        ): Boolean {
            if (!settings.setupComplete || userStopped || sessionActive) return false
            return when (settings.onPowerConnected) {
                PowerConnectedAction.StartRecording -> !appInForeground
                PowerConnectedAction.Prompt -> true
                PowerConnectedAction.DoNothing -> false
            }
        }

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
                // Unknown is "no battery broadcast yet", not "on battery": as in the activity, it is
                // no evidence, so the first real reading is not mistaken for power arriving.
                onExternalPower = container.powerMonitor.state.map {
                    if (it.plugType == PlugType.Unknown) null else it.isOnExternalPower
                },
                loadSettings = { container.settingsRepository.settings.first() },
                userStopped = { container.sessionJournal.wasUserStopped() },
                // Only a controller that already exists can have a session running. Asking the
                // container for recordingController would build the whole recorder from a
                // background power callback just to learn that it is idle.
                sessionActive = { container.existingRecordingController?.state?.value?.isSessionActive == true },
                appInForeground = ::isProcessInForeground,
                prompt = { notifications.notifyPowerPrompt() },
                withdraw = { notifications.cancelAlert(RecordingNotifications.NOTIFICATION_POWER_PROMPT) },
            ).also { it.start() }
        }
    }
}
