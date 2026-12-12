package io.github.tunlezah.roadguard.recording

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.os.PowerManager

/**
 * What Android currently allows Roadguard to do while it is not on screen, as far as it says.
 *
 * Read fresh each time ([read]): every one of these can be changed by the driver in system
 * settings at any moment, and none of them sends Roadguard a broadcast when it is.
 *
 * @param backgroundRestricted the driver (or the phone's battery manager) has restricted
 *   Roadguard's background activity. Android may then stop the recording service once the screen
 *   is off -- the single most likely reason for a drive with a hole in it.
 * @param notificationsEnabled notifications are allowed for the app at all. Without them neither
 *   the recording notification nor any alert can be seen.
 * @param alertsChannelEnabled the ordinary alerts channel is not switched off.
 * @param urgentChannelEnabled the urgent channel (recording interrupted or stopped) is not
 *   switched off.
 * @param ignoringBatteryOptimisations Roadguard is exempt from battery optimisation. Shown in
 *   Diagnostics only: asking for the exemption needs a permission Roadguard does not hold, and a
 *   foreground camera service is not stopped by optimisation on its own.
 */
data class BackgroundHealthFacts(
    val backgroundRestricted: Boolean,
    val notificationsEnabled: Boolean,
    val alertsChannelEnabled: Boolean,
    val urgentChannelEnabled: Boolean,
    val ignoringBatteryOptimisations: Boolean,
) {
    companion object {
        /** Asks Android. Thin glue; every decision made from these facts is in [BackgroundHealth]. */
        fun read(context: Context): BackgroundHealthFacts {
            val activities = context.getSystemService(ActivityManager::class.java)
            val notifications = context.getSystemService(NotificationManager::class.java)
            val power = context.getSystemService(PowerManager::class.java)
            fun channelOn(id: String): Boolean =
                // A channel not yet created is not switched off: it will be made on first use.
                notifications?.getNotificationChannel(id)?.importance != NotificationManager.IMPORTANCE_NONE
            return BackgroundHealthFacts(
                backgroundRestricted = activities?.isBackgroundRestricted == true,
                notificationsEnabled = notifications?.areNotificationsEnabled() != false,
                alertsChannelEnabled = channelOn(RecordingNotifications.CHANNEL_ALERTS),
                urgentChannelEnabled = channelOn(RecordingNotifications.CHANNEL_URGENT),
                ignoringBatteryOptimisations = power?.isIgnoringBatteryOptimizations(context.packageName) == true,
            )
        }
    }
}

/** Something about the phone's settings that can cost the driver footage or a warning. */
enum class BackgroundHealthIssue {
    /** Android may stop recording in the background. */
    BackgroundRestricted,

    /** No notification Roadguard posts can be seen. */
    NotificationsOff,

    /** "Recording interrupted" and "recording stopped" cannot be seen. */
    UrgentAlertsOff,
}

/** Which system page the alert's tap opens. */
enum class HealthSettingsPage {
    /** The app's details page; background and battery use are reached from it on every vendor. */
    AppDetails,

    /** The app's notification settings. */
    AppNotifications,

    /** The urgent channel's own settings. */
    UrgentChannel,
}

/**
 * How the warning reaches the driver. A notification is the only thing with a tap target, but a
 * notification on a channel that is switched off is posted into nothing, so when no channel can
 * show it the warning falls back to a toast -- the recording service is started from a visible
 * app, so the driver is looking at the phone at that moment.
 */
enum class HealthDelivery { AlertsNotification, Toast }

data class BackgroundHealthAlert(
    val issues: List<BackgroundHealthIssue>,
    val title: String,
    val message: String,
    val page: HealthSettingsPage,
    val delivery: HealthDelivery,
)

/**
 * Whether to warn, once, at the start of a session, that Android's settings may cost the driver
 * footage or a warning.
 *
 * A warning, never a blocker: every one of these conditions still lets Roadguard record while it
 * is on screen, and refusing to record because a notification cannot be shown would turn a
 * possible gap into a certain one. That is why [RecordingBlocker.NotificationPermission] stays out
 * of the blocker list.
 *
 * Pure, so what the driver is told for every combination is unit tested.
 */
object BackgroundHealth {

    /** The issues in [facts], most costly first. */
    fun issues(facts: BackgroundHealthFacts): List<BackgroundHealthIssue> = buildList {
        if (facts.backgroundRestricted) add(BackgroundHealthIssue.BackgroundRestricted)
        if (!facts.notificationsEnabled) {
            add(BackgroundHealthIssue.NotificationsOff)
        } else if (!facts.urgentChannelEnabled) {
            // Only worth saying when notifications are on at all; otherwise it is implied.
            add(BackgroundHealthIssue.UrgentAlertsOff)
        }
    }

    /** The single warning for [facts], or null when there is nothing to say. */
    fun alertFor(facts: BackgroundHealthFacts): BackgroundHealthAlert? {
        val issues = issues(facts)
        if (issues.isEmpty()) return null
        val sentences = issues.map { issue ->
            when (issue) {
                BackgroundHealthIssue.BackgroundRestricted ->
                    "Android is restricting Roadguard in the background, so it may stop recording when the screen is off."
                BackgroundHealthIssue.NotificationsOff ->
                    "Notifications are off, so Roadguard cannot tell you if recording stops."
                BackgroundHealthIssue.UrgentAlertsOff ->
                    "Urgent alerts are off, so Roadguard cannot tell you if recording stops."
            }
        }
        val page = when (issues.first()) {
            BackgroundHealthIssue.BackgroundRestricted -> HealthSettingsPage.AppDetails
            BackgroundHealthIssue.NotificationsOff -> HealthSettingsPage.AppNotifications
            BackgroundHealthIssue.UrgentAlertsOff -> HealthSettingsPage.UrgentChannel
        }
        val delivery = if (facts.notificationsEnabled && facts.alertsChannelEnabled) {
            HealthDelivery.AlertsNotification
        } else {
            HealthDelivery.Toast
        }
        val advice = when (delivery) {
            HealthDelivery.AlertsNotification -> "Tap to change it. Recording carries on."
            HealthDelivery.Toast -> "Change it in Android settings for Roadguard. Recording carries on."
        }
        return BackgroundHealthAlert(
            issues = issues,
            title = TITLE,
            message = (sentences + advice).joinToString(" "),
            page = page,
            delivery = delivery,
        )
    }

    const val TITLE = "Roadguard may miss footage"
}
