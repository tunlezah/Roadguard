package io.github.tunlezah.roadguard.recording

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.core.app.NotificationCompat
import io.github.tunlezah.roadguard.R
import io.github.tunlezah.roadguard.reminder.ReminderStatus
import io.github.tunlezah.roadguard.thermal.ThermalLevel
import io.github.tunlezah.roadguard.ui.MainActivity

/**
 * The foreground-service notification, and the few alerts Roadguard is allowed to raise.
 *
 * The recording notification is deliberately quiet: no sound, no vibration, minimum importance
 * that still keeps it visible, and no progress bar. It exists because Android requires it and
 * because it is the user's only proof that recording is still running when the screen is off --
 * so it always states the truth, including when recording has *stopped*.
 *
 * Alerts interrupt only for things a driver would want to know at the next set of lights:
 * recording that has been interrupted for more than a moment, recording that stopped without
 * being asked to, and a recording Android cut short that can be resumed with a tap. Those go on
 * their own urgent channel ([CHANNEL_URGENT]) with sound and vibration, because a phone in a
 * mount is heard, not read. A session that switched itself off because the car stayed parked is
 * told too, but silently: nothing went wrong, the driver just needs to know recording will not
 * come back by itself. The other notices -- power arriving while the app is in the background,
 * protected footage squeezing the loop, Android settings that may cost footage -- use the ordinary
 * alerts channel.
 *
 * ### Lock screen
 *
 * The recording notification is private, with a public version for the lock screen. The two are
 * the same, controls included (stopping and starting stay possible without unlocking), except
 * that the public one never names a reminder place: a name like "Home" on a locked phone in a
 * parked car tells a passer-by whose car it is and where they live.
 *
 * ### Resume prompts
 *
 * Every notification that opens the app recording carries a fresh one-time token from
 * [issueResumeToken], next to the old boolean extra. The activity is exported, so the boolean on
 * its own could be sent by any app; the token can only have come from here. All of them share one
 * request code and are posted with `FLAG_UPDATE_CURRENT`, so every visible prompt delivers the
 * newest token -- the only one the journal still accepts.
 *
 * ### Cost
 *
 * The notification is described by a [Content] value and the service posts it only when that
 * value changes. It used to be rebuilt -- with three fresh `PendingIntent`s, each a binder call --
 * and re-posted for every progress report the recorder made, which is every encoded frame.
 */
class RecordingNotifications(
    private val context: Context,
    private val issueResumeToken: () -> String,
) {

    private val manager = context.getSystemService(NotificationManager::class.java)

    // Created once and reused: each PendingIntent lookup is a call into the system server.
    private val openIntent: PendingIntent by lazy { activityIntent(REQUEST_OPEN, resume = false) }
    private val protectIntent: PendingIntent by lazy { servicePendingIntent(RecordingService.ACTION_PROTECT, REQUEST_PROTECT) }
    private val stopIntent: PendingIntent by lazy { servicePendingIntent(RecordingService.ACTION_STOP, REQUEST_STOP) }
    private val startIntent: PendingIntent by lazy { servicePendingIntent(RecordingService.ACTION_START, REQUEST_START) }
    private val silenceIntent: PendingIntent by lazy {
        servicePendingIntent(RecordingService.ACTION_SILENCE_REMINDER, REQUEST_SILENCE)
    }

    /** The actions a notification offers. */
    enum class Actions { ProtectAndStop, StopOnly, Record, RecordAndStop, RecordStopAndSilence, None }

    /**
     * Everything the ongoing notification shows. A value type, so the service can tell a real
     * change from a progress report that changes nothing a person would see.
     */
    data class Content(
        val title: String,
        val text: String,
        val iconRes: Int,
        val ongoing: Boolean,
        val actions: Actions,
        /** [text] as the lock screen may show it: without the reminder place's name. */
        val publicText: String = text,
    )

    fun ensureChannels() {
        val recording = NotificationChannel(
            CHANNEL_RECORDING,
            "Recording",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows that Roadguard is recording. Required by Android for background recording."
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        val alerts = NotificationChannel(
            CHANNEL_ALERTS,
            "Recording problems",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Tells you when recording is interrupted or stops, and when it can be resumed."
            setShowBadge(true)
        }
        // A channel's importance cannot be changed by the app once it exists -- only the user can
        // -- so the urgent alerts have a channel of their own rather than raising this one.
        val urgent = NotificationChannel(
            CHANNEL_URGENT,
            "Recording stopped or interrupted",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Sounds and vibrates when recording is interrupted or stops without being asked to."
            setShowBadge(true)
            enableVibration(true)
            vibrationPattern = URGENT_VIBRATION
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        manager?.createNotificationChannel(recording)
        manager?.createNotificationChannel(alerts)
        manager?.createNotificationChannel(urgent)
    }

    fun build(state: RecordingUiState, storageSummary: String?, reminder: ReminderStatus? = null): android.app.Notification =
        build(contentFor(state, storageSummary, reminder))

    fun build(content: Content): android.app.Notification =
        recordingBuilder(content, content.text)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                recordingBuilder(content, content.publicText)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build(),
            )
            .build()

    private fun recordingBuilder(content: Content, text: String): NotificationCompat.Builder {
        val builder = NotificationCompat.Builder(context, CHANNEL_RECORDING)
            .setSmallIcon(content.iconRes)
            .setContentTitle(content.title)
            .setContentText(text.ifEmpty { "Tap to open Roadguard" })
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(content.ongoing)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)

        when (content.actions) {
            Actions.ProtectAndStop -> {
                builder.addAction(R.drawable.ic_lock, "Protect", protectIntent)
                builder.addAction(R.drawable.ic_stop, "Stop", stopIntent)
            }

            Actions.StopOnly -> builder.addAction(R.drawable.ic_stop, "Stop", stopIntent)
            Actions.Record -> builder.addAction(R.drawable.ic_fiber_manual_record, "Record", startIntent)
            // Parked: record now rather than waiting for the car to move, or end the session.
            Actions.RecordAndStop -> {
                builder.addAction(R.drawable.ic_fiber_manual_record, "Record", startIntent)
                builder.addAction(R.drawable.ic_stop, "Stop", stopIntent)
            }
            // Parked at a reminder place: the reminder can be silenced from the lock screen too.
            Actions.RecordStopAndSilence -> {
                builder.addAction(R.drawable.ic_fiber_manual_record, "Record", startIntent)
                builder.addAction(R.drawable.ic_stop, "Stop", stopIntent)
                builder.addAction(R.drawable.ic_notifications_active, SILENCE_ACTION_LABEL, silenceIntent)
            }
            Actions.None -> Unit
        }
        return builder
    }

    /** Recording has been interrupted for longer than a blip, and Roadguard is still trying. */
    fun notifyInterrupted(detail: String) = notifyUrgent(
        id = NOTIFICATION_INTERRUPTED,
        title = "Recording interrupted",
        message = detail,
    )

    /** Recording stopped by a fault or a nearly flat battery, and will not restart by itself. */
    fun notifyStopped(detail: String) = notifyUrgent(
        id = NOTIFICATION_STOPPED,
        title = "Roadguard stopped recording",
        message = detail,
    )

    /**
     * Android closed Roadguard while it was recording. A camera cannot be reopened from the
     * background, so the best the app can do is make resuming one tap: the tap opens the app,
     * and a visible app may start the camera.
     */
    fun notifyResumePrompt() {
        // Urgent: recording stopped without the driver asking, which is what that channel is for.
        val message = "Android closed Roadguard while it was recording. Tap to resume recording."
        val resume = resumeIntent()
        val notification = NotificationCompat.Builder(context, CHANNEL_URGENT)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle("Recording was interrupted")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(resume)
            .addAction(R.drawable.ic_fiber_manual_record, "Resume recording", resume)
            .build()
        runCatching { manager?.notify(NOTIFICATION_RESUME, notification) }
    }

    /**
     * Vehicle power arrived while Roadguard was in the background, with "start on power" set.
     * Android does not let a camera service start from the background, so the most Roadguard can
     * do is make starting one tap; see [PowerStartPrompter].
     */
    fun notifyPowerPrompt() {
        val resume = resumeIntent()
        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_videocam)
            .setContentTitle(POWER_PROMPT_TITLE)
            .setContentText(POWER_PROMPT_MESSAGE)
            .setStyle(NotificationCompat.BigTextStyle().bigText(POWER_PROMPT_MESSAGE))
            .setAutoCancel(true)
            .setContentIntent(resume)
            .addAction(R.drawable.ic_fiber_manual_record, "Record", resume)
            .build()
        runCatching { manager?.notify(NOTIFICATION_POWER_PROMPT, notification) }
    }

    /** Protected footage has started squeezing the loop; see [StorageSqueezeAlarm]. */
    fun notifyStorageSqueeze(squeeze: StorageSqueeze) = notifyAlert(
        id = NOTIFICATION_STORAGE,
        title = StorageSqueezeAlarm.TITLE,
        message = StorageSqueezeAlarm.message(squeeze),
    )

    /**
     * Android's settings may cost the driver footage or a warning; the tap opens the system page
     * where it is changed. Posted on the ordinary channel: recording carries on regardless.
     */
    fun notifyBackgroundHealth(alert: BackgroundHealthAlert) {
        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle(alert.title)
            .setContentText(alert.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(alert.message))
            .setAutoCancel(true)
            .setContentIntent(settingsIntent(alert.page))
            .build()
        runCatching { manager?.notify(NOTIFICATION_HEALTH, notification) }
    }

    /**
     * The car stayed parked for the whole watch period, so the session ended and the service with
     * it. Silent, because nothing is wrong -- but recording will not come back by itself now, so
     * the driver is told, and one tap opens the app recording again (a visible app may start the
     * camera; a notification action on its own may not).
     */
    fun notifyStoppedWhileParked(parkedMinutes: Int) {
        val message = parkedStopMessage(parkedMinutes)
        val resume = resumeIntent()
        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_local_parking)
            .setContentTitle(PARKED_STOP_TITLE)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(resume)
            .addAction(R.drawable.ic_fiber_manual_record, "Record", resume)
            .build()
        runCatching { manager?.notify(NOTIFICATION_PARKED, notification) }
    }

    fun notifyAlert(id: Int, title: String, message: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        runCatching { manager?.notify(id, notification) }
    }

    /**
     * An alert on the urgent channel. Public on the lock screen: these messages carry no place
     * or file names, and "recording stopped" is exactly what a driver must be able to read on a
     * locked phone in a mount.
     */
    private fun notifyUrgent(id: Int, title: String, message: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_URGENT)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        runCatching { manager?.notify(id, notification) }
    }

    fun cancelAlert(id: Int) {
        runCatching { manager?.cancel(id) }
    }

    private fun activityIntent(requestCode: Int, resume: Boolean): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (resume) {
                putExtra(MainActivity.EXTRA_RESUME_RECORDING, true)
                putExtra(MainActivity.EXTRA_RESUME_TOKEN, issueResumeToken())
            }
        },
        // FLAG_UPDATE_CURRENT replaces the extras of the existing PendingIntent, so a prompt
        // already on screen hands over the newest token too, rather than one the journal has
        // since replaced.
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * A fresh "open the app recording" intent. Made per notification, never cached: each one
     * issues a new token, and a cached intent would carry a token that has since been replaced.
     */
    private fun resumeIntent(): PendingIntent = activityIntent(REQUEST_RESUME, resume = true)

    /** The system page for [page]. Each is a public settings action needing no permission. */
    private fun settingsIntent(page: HealthSettingsPage): PendingIntent {
        val intent = when (page) {
            HealthSettingsPage.AppDetails -> Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", context.packageName, null))
            HealthSettingsPage.AppNotifications -> Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName)
            HealthSettingsPage.UrgentChannel -> Intent(AndroidSettings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(AndroidSettings.EXTRA_CHANNEL_ID, CHANNEL_URGENT)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context,
            REQUEST_HEALTH,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            context,
            requestCode,
            Intent(context, RecordingService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    companion object {
        const val CHANNEL_RECORDING = "roadguard.recording"
        const val CHANNEL_ALERTS = "roadguard.alerts"

        /** High importance, sound and vibration: recording interrupted, or stopped by a fault. */
        const val CHANNEL_URGENT = "roadguard.alerts.urgent"

        const val NOTIFICATION_RECORDING = 1001
        const val NOTIFICATION_STORAGE = 1002
        const val NOTIFICATION_THERMAL = 1003
        const val NOTIFICATION_RESUME = 1004
        const val NOTIFICATION_INTERRUPTED = 1005
        const val NOTIFICATION_STOPPED = 1006
        const val NOTIFICATION_PARKED = 1007
        const val NOTIFICATION_HEALTH = 1008
        const val NOTIFICATION_POWER_PROMPT = 1009

        private const val REQUEST_OPEN = 1
        private const val REQUEST_STOP = 2
        private const val REQUEST_PROTECT = 3
        private const val REQUEST_START = 4
        private const val REQUEST_RESUME = 5
        private const val REQUEST_SILENCE = 6
        private const val REQUEST_HEALTH = 7

        /** Long enough to notice through a pocket or a mount, short enough not to alarm. */
        private val URGENT_VIBRATION = longArrayOf(0, 400, 200, 400)

        const val POWER_PROMPT_TITLE = "Power connected"
        const val POWER_PROMPT_MESSAGE = "Power connected - tap to start recording."

        const val SILENCE_ACTION_LABEL = "Silence reminder"

        const val PARKED_STOP_TITLE = "Recording stopped while parked"

        /** Stands in for "Parked at <place>" on the lock screen. */
        const val PUBLIC_PLACE_PHRASE = "Parked at a reminder place"

        /** What the driver reads when a parked session has switched itself off. */
        fun parkedStopMessage(parkedMinutes: Int): String =
            "The car had not moved for $parkedMinutes minutes, so Roadguard switched off to save " +
                "battery. It will not start again by itself. Tap to record."

        /**
         * What the ongoing notification should say for [state]. Pure, so what the driver is told
         * in every state is unit tested.
         *
         * @param reminder the location reminder's status. While parked at a reminder place the
         *   notification names the place and, while the chime is repeating, offers to silence it.
         */
        fun contentFor(
            state: RecordingUiState,
            storageSummary: String?,
            reminder: ReminderStatus? = null,
        ): Content {
            val parked = state.status == RecorderStatus.Parked
            val title = when (state.status) {
                RecorderStatus.Recording, RecorderStatus.RollingOver -> "Roadguard is recording"
                RecorderStatus.Starting -> "Roadguard is starting"
                RecorderStatus.Recovering -> "Recording interrupted - reconnecting"
                RecorderStatus.Stopping -> "Roadguard is stopping"
                RecorderStatus.Failed -> "Roadguard has stopped recording"
                RecorderStatus.Idle -> "Roadguard is not recording"
                RecorderStatus.Parked -> "Roadguard is parked"
            }
            fun detail(revealPlace: Boolean) = buildList {
                // While parked nothing is being recorded, so the profile would only mislead.
                if (parked) {
                    add("Recording paused. It resumes when the car moves")
                    val place = when (reminder) {
                        is ReminderStatus.Reminding -> reminder.match.location.name
                        is ReminderStatus.Silenced -> reminder.match.location.name
                        is ReminderStatus.Idle, null -> null
                    }
                    // The lock screen says that a reminder is on, never which place it is for.
                    val where = if (revealPlace) "Parked at $place" else PUBLIC_PLACE_PHRASE
                    when (reminder) {
                        is ReminderStatus.Reminding -> add("$where: stop Roadguard if you have finished driving")
                        is ReminderStatus.Silenced -> add("$where: reminder silenced")
                        is ReminderStatus.Idle, null -> Unit
                    }
                } else {
                    state.profile?.let { add(it.label) }
                }
                storageSummary?.let { add(it) }
                if (state.thermalLevel != ThermalLevel.Normal) add("Temperature: ${state.thermalLevel.label}")
                if (state.batterySafe) add("Battery-safe mode")
                state.primaryBlocker?.let { add(it.message) }
                state.lastErrorMessage?.let { add(it) }
            }.distinct().joinToString(" - ")
            val icon = when (state.status) {
                RecorderStatus.Recording, RecorderStatus.RollingOver -> R.drawable.ic_fiber_manual_record
                RecorderStatus.Recovering -> R.drawable.ic_warning
                RecorderStatus.Failed -> R.drawable.ic_error
                RecorderStatus.Parked -> R.drawable.ic_local_parking
                RecorderStatus.Starting, RecorderStatus.Stopping, RecorderStatus.Idle -> R.drawable.ic_videocam
            }
            val actions = when {
                parked && reminder is ReminderStatus.Reminding -> Actions.RecordStopAndSilence
                parked -> Actions.RecordAndStop
                state.canProtect -> Actions.ProtectAndStop
                state.isSessionActive -> Actions.StopOnly
                state.status == RecorderStatus.Idle || state.status == RecorderStatus.Failed -> Actions.Record
                else -> Actions.None
            }
            return Content(
                title = title,
                text = detail(revealPlace = true),
                iconRes = icon,
                ongoing = state.isSessionActive,
                actions = actions,
                publicText = detail(revealPlace = false),
            )
        }
    }
}
