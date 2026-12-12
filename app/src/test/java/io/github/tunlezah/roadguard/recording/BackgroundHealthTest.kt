package io.github.tunlezah.roadguard.recording

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.github.tunlezah.roadguard.diagnostics.EntrySeverity
import io.github.tunlezah.roadguard.diagnostics.backgroundEntries
import org.junit.Test

/**
 * The start-of-session warning about Android settings that may cost the driver footage or a
 * warning: when it is raised, what it says, where its tap goes and how it reaches the driver.
 */
class BackgroundHealthTest {

    private val healthy = BackgroundHealthFacts(
        backgroundRestricted = false,
        notificationsEnabled = true,
        alertsChannelEnabled = true,
        urgentChannelEnabled = true,
        ignoringBatteryOptimisations = false,
    )

    @Test
    fun `a healthy phone is not warned, whether or not battery optimisation applies`() {
        assertThat(BackgroundHealth.alertFor(healthy)).isNull()
        assertThat(BackgroundHealth.alertFor(healthy.copy(ignoringBatteryOptimisations = true))).isNull()
    }

    @Test
    fun `the decision table`() {
        data class Row(
            val facts: BackgroundHealthFacts,
            val issues: List<BackgroundHealthIssue>,
            val page: HealthSettingsPage,
            val delivery: HealthDelivery,
        )
        val rows = listOf(
            Row(
                healthy.copy(backgroundRestricted = true),
                listOf(BackgroundHealthIssue.BackgroundRestricted),
                HealthSettingsPage.AppDetails,
                HealthDelivery.AlertsNotification,
            ),
            // Nothing can be posted at all, so a toast is the only way to say it.
            Row(
                healthy.copy(notificationsEnabled = false),
                listOf(BackgroundHealthIssue.NotificationsOff),
                HealthSettingsPage.AppNotifications,
                HealthDelivery.Toast,
            ),
            Row(
                healthy.copy(urgentChannelEnabled = false),
                listOf(BackgroundHealthIssue.UrgentAlertsOff),
                HealthSettingsPage.UrgentChannel,
                HealthDelivery.AlertsNotification,
            ),
            // Notifications off covers the urgent channel too; it is not said twice.
            Row(
                healthy.copy(notificationsEnabled = false, urgentChannelEnabled = false),
                listOf(BackgroundHealthIssue.NotificationsOff),
                HealthSettingsPage.AppNotifications,
                HealthDelivery.Toast,
            ),
            // The background restriction costs footage, so it leads and its page is the tap target.
            Row(
                healthy.copy(backgroundRestricted = true, urgentChannelEnabled = false),
                listOf(BackgroundHealthIssue.BackgroundRestricted, BackgroundHealthIssue.UrgentAlertsOff),
                HealthSettingsPage.AppDetails,
                HealthDelivery.AlertsNotification,
            ),
            Row(
                healthy.copy(backgroundRestricted = true, notificationsEnabled = false),
                listOf(BackgroundHealthIssue.BackgroundRestricted, BackgroundHealthIssue.NotificationsOff),
                HealthSettingsPage.AppDetails,
                HealthDelivery.Toast,
            ),
            // The ordinary channel carries the warning; if only that one is off, use a toast.
            Row(
                healthy.copy(backgroundRestricted = true, alertsChannelEnabled = false),
                listOf(BackgroundHealthIssue.BackgroundRestricted),
                HealthSettingsPage.AppDetails,
                HealthDelivery.Toast,
            ),
        )
        for (row in rows) {
            val alert = BackgroundHealth.alertFor(row.facts)
            assertWithMessage(row.facts.toString()).that(alert).isNotNull()
            assertWithMessage(row.facts.toString()).that(alert!!.issues).containsExactlyElementsIn(row.issues).inOrder()
            assertWithMessage(row.facts.toString()).that(alert.page).isEqualTo(row.page)
            assertWithMessage(row.facts.toString()).that(alert.delivery).isEqualTo(row.delivery)
        }
    }

    @Test
    fun `an alerts channel switched off on its own is not something to warn about`() {
        // It carries nothing that costs footage; the urgent channel is the one that matters.
        assertThat(BackgroundHealth.alertFor(healthy.copy(alertsChannelEnabled = false))).isNull()
    }

    @Test
    fun `the message names each problem and says recording carries on`() {
        val alert = BackgroundHealth.alertFor(healthy.copy(backgroundRestricted = true, urgentChannelEnabled = false))!!
        assertThat(alert.message).contains("restricting Roadguard in the background")
        assertThat(alert.message).contains("Urgent alerts are off")
        assertThat(alert.message).contains("Recording carries on")
        assertThat(alert.message).contains("Tap")
    }

    @Test
    fun `a toast does not promise a tap target it does not have`() {
        val alert = BackgroundHealth.alertFor(healthy.copy(notificationsEnabled = false))!!
        assertThat(alert.message).doesNotContain("Tap")
        assertThat(alert.message).contains("Android settings")
    }

    @Test
    fun `diagnostics shows every fact, flags the harmful ones, and nothing else`() {
        val rows = backgroundEntries(healthy)
        assertThat(rows.map { it.label }).containsExactly(
            "Background activity",
            "Notifications",
            "Urgent alerts channel",
            "Other alerts channel",
            "Battery optimisation",
        ).inOrder()
        assertThat(rows.map { it.severity }.toSet()).containsExactly(EntrySeverity.Normal)

        val bad = backgroundEntries(
            BackgroundHealthFacts(
                backgroundRestricted = true,
                notificationsEnabled = false,
                alertsChannelEnabled = false,
                urgentChannelEnabled = false,
                ignoringBatteryOptimisations = false,
            ),
        ).associateBy { it.label }
        assertThat(bad.getValue("Background activity").severity).isEqualTo(EntrySeverity.Warning)
        assertThat(bad.getValue("Notifications").severity).isEqualTo(EntrySeverity.Warning)
        assertThat(bad.getValue("Urgent alerts channel").severity).isEqualTo(EntrySeverity.Warning)
        // Battery optimisation is Android's default and is reported, not flagged.
        assertThat(bad.getValue("Battery optimisation").severity).isEqualTo(EntrySeverity.Normal)
    }
}
