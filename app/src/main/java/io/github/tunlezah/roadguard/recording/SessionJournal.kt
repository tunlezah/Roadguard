package io.github.tunlezah.roadguard.recording

import android.content.Context
import androidx.core.content.edit

/**
 * Remembers, across process death, whether a recording session was running.
 *
 * ### Why this exists
 *
 * If Android kills Roadguard mid-drive -- memory pressure, or a vendor battery manager -- the
 * recording service is restarted without an intent and in the background, where Android does not
 * allow a camera to be reopened. Recording therefore cannot resume by itself. What the app *can*
 * do is notice that a session was interrupted and put a "tap to resume" notification in front of
 * the driver, because a tap opens the app and a visible app may start the camera.
 *
 * Written only when a session starts writing and when it ends, never per segment, so the cost is
 * two small preference writes per drive.
 */
open class SessionJournal(context: Context) {

    private val preferences = context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /** A session has started writing footage. */
    open fun markRecording(nowEpochMs: Long) {
        preferences.edit {
            putBoolean(KEY_ACTIVE, true)
            putLong(KEY_SINCE, nowEpochMs)
        }
    }

    /** The session ended on purpose: Stop, the power policy, a flat battery or a shutdown. */
    open fun markStopped() {
        preferences.edit { putBoolean(KEY_ACTIVE, false) }
    }

    /**
     * When the interrupted session began, if the last one never ended on purpose, or null.
     *
     * Reading it clears it, so one kill produces one resume prompt.
     */
    open fun takeInterruptedSession(): Long? {
        if (!preferences.getBoolean(KEY_ACTIVE, false)) return null
        val since = preferences.getLong(KEY_SINCE, 0L)
        preferences.edit { putBoolean(KEY_ACTIVE, false) }
        return since
    }

    /**
     * The driver pressed Stop. Remembered across process death so the next app open, and the next
     * time the phone sees power, do not silently start recording again: an explicit Stop must not
     * be undone by an automatic trigger. Cleared by [clearUserStopped] when the driver next records
     * by hand. See [AutoStartPolicy].
     */
    open fun markUserStopped() {
        preferences.edit { putBoolean(KEY_USER_STOPPED, true) }
    }

    /** The driver started recording by hand, so the automatic triggers are welcome again. */
    open fun clearUserStopped() {
        preferences.edit { putBoolean(KEY_USER_STOPPED, false) }
    }

    /** True while an explicit Stop is still in force, i.e. no manual start has happened since. */
    open fun wasUserStopped(): Boolean = preferences.getBoolean(KEY_USER_STOPPED, false)

    /**
     * Makes the one-time token the "tap to resume" notification carries.
     *
     * The activity is exported -- it is the launcher -- so any app can send it an intent. Without
     * a token, an intent that merely *said* "resume recording" was enough to start the camera and
     * to override an explicit Stop. The token is random, known only to this app's own storage and
     * to the notification Roadguard itself posted, and good for one use. Issuing a new one
     * replaces the last, so only the newest notification works.
     *
     * Written synchronously, unlike the rest of this journal. The "tap to resume" notification is
     * posted exactly when the process may be about to die, and an ordinary asynchronous write can
     * be lost with it; the notification would then carry a token that matches nothing, and the
     * driver's tap would count as an ordinary open. One small file write, a few times a drive at
     * most, is worth blocking for.
     */
    open fun issueResumeToken(): String {
        val token = java.util.UUID.randomUUID().toString()
        preferences.edit(commit = true) { putString(KEY_RESUME_TOKEN, token) }
        return token
    }

    /**
     * True, once, for the token [issueResumeToken] last handed out; false for anything else,
     * including a second use of the same token and a null. A match clears it.
     */
    open fun consumeResumeToken(token: String?): Boolean {
        val expected = preferences.getString(KEY_RESUME_TOKEN, null)
        if (token.isNullOrEmpty() || expected.isNullOrEmpty()) return false
        // Constant-time, so how long the comparison takes says nothing about how much matched.
        val matches = java.security.MessageDigest.isEqual(
            token.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8),
        )
        // Synchronous for the same reason as the issue: a spent token must stay spent even if the
        // process dies straight after, or the replayed intent could start the camera again.
        if (matches) preferences.edit(commit = true) { remove(KEY_RESUME_TOKEN) }
        return matches
    }

    private companion object {
        const val FILE_NAME = "roadguard_session"
        const val KEY_ACTIVE = "recording_active"
        const val KEY_SINCE = "recording_since"
        const val KEY_USER_STOPPED = "user_stopped"
        const val KEY_RESUME_TOKEN = "resume_token"
    }
}
