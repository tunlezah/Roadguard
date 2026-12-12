package io.github.tunlezah.roadguard.recording

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.reminder.ReminderFix
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import io.github.tunlezah.roadguard.reminder.ReminderMatch
import io.github.tunlezah.roadguard.reminder.ReminderStatus
import io.github.tunlezah.roadguard.ui.MainActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The Android side of the notifications, where a mistake would not show in the pure content
 * tests: the urgent channel really is urgent, the resume prompts carry the newest one-time token,
 * and the recording notification, which the lock screen shows, never names a reminder place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordingNotificationsAndroidTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var issued = 0
    private val notifications = RecordingNotifications(context) { "token-${++issued}" }.also { it.ensureChannels() }

    private fun posted(id: Int): Notification = shadowOf(manager).getNotification(id)

    private fun tokenOf(notification: Notification): String? =
        shadowOf(notification.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_RESUME_TOKEN)

    @Test
    fun `the urgent channel is high importance and vibrates, and the alerts channel is kept`() {
        val urgent = manager.getNotificationChannel(RecordingNotifications.CHANNEL_URGENT)
        assertThat(urgent.importance).isEqualTo(NotificationManager.IMPORTANCE_HIGH)
        assertThat(urgent.shouldVibrate()).isTrue()
        assertThat(manager.getNotificationChannel(RecordingNotifications.CHANNEL_ALERTS).importance)
            .isEqualTo(NotificationManager.IMPORTANCE_DEFAULT)
    }

    @Test
    fun `interrupted and stopped go to the urgent channel, the parked notice stays quiet`() {
        notifications.notifyInterrupted("x")
        notifications.notifyStopped("y")
        notifications.notifyStoppedWhileParked(40)
        assertThat(posted(RecordingNotifications.NOTIFICATION_INTERRUPTED).channelId)
            .isEqualTo(RecordingNotifications.CHANNEL_URGENT)
        assertThat(posted(RecordingNotifications.NOTIFICATION_STOPPED).channelId)
            .isEqualTo(RecordingNotifications.CHANNEL_URGENT)
        assertThat(posted(RecordingNotifications.NOTIFICATION_PARKED).channelId)
            .isEqualTo(RecordingNotifications.CHANNEL_ALERTS)
    }

    @Test
    fun `the resume prompt carries both the old extra and a fresh token`() {
        notifications.notifyResumePrompt()
        val intent = shadowOf(posted(RecordingNotifications.NOTIFICATION_RESUME).contentIntent).savedIntent
        assertThat(intent.getBooleanExtra(MainActivity.EXTRA_RESUME_RECORDING, false)).isTrue()
        assertThat(intent.getStringExtra(MainActivity.EXTRA_RESUME_TOKEN)).isEqualTo("token-1")
    }

    @Test
    fun `every prompt issues its own token, and the newest is the one delivered`() {
        notifications.notifyResumePrompt()
        notifications.notifyPowerPrompt()
        notifications.notifyStoppedWhileParked(40)
        assertThat(issued).isEqualTo(3)
        assertThat(tokenOf(posted(RecordingNotifications.NOTIFICATION_PARKED))).isEqualTo("token-3")
        // FLAG_UPDATE_CURRENT: a prompt already on screen now hands over the newest token too.
        assertThat(tokenOf(posted(RecordingNotifications.NOTIFICATION_RESUME))).isEqualTo("token-3")
    }

    @Test
    fun `the recording notification never names the place, and keeps its controls on the lock screen`() {
        // Public, with no redacted copy: Android shows a private notification's full text on the
        // lock screen unless the user has chosen to hide sensitive content, so the text itself
        // must never carry the place's name.
        val home = ReminderLocation(id = 1, name = "Home", latitude = -35.28, longitude = 149.13)
        val match = ReminderMatch(home, distanceMetres = 20.0, fix = ReminderFix(-35.28, 149.13, 6f, 0L))
        val notification = notifications.build(
            RecordingUiState(status = RecorderStatus.Parked),
            storageSummary = null,
            reminder = ReminderStatus.Reminding(match, lastChimeAtMs = 0L),
        )
        assertThat(notification.visibility).isEqualTo(Notification.VISIBILITY_PUBLIC)
        assertThat(notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()).doesNotContain("Home")
        assertThat(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()).doesNotContain("Home")
        assertThat(notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .contains(RecordingNotifications.PUBLIC_PLACE_PHRASE)
        // The controls stay usable from the lock screen.
        assertThat(notification.actions.map { it.title.toString() })
            .containsExactly("Record", "Stop", RecordingNotifications.SILENCE_ACTION_LABEL).inOrder()
    }

    @Test
    fun `the wake lock is re-applied often enough that its timeout can never lapse`() {
        assertThat(RecordingService.WAKE_LOCK_REAPPLY_MS + RecordingService.WAKE_LOCK_RENEW_MS)
            .isLessThan(RecordingService.WAKE_LOCK_TIMEOUT_MS)
    }
}
