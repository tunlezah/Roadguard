package io.github.tunlezah.roadguard.ui.security

import android.app.Activity
import android.app.KeyguardManager
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Decides whether something may happen while the phone is locked.
 *
 * ### Why this exists
 *
 * Roadguard shows over the lock screen on purpose: a dashcam whose phone has locked itself in the
 * cradle must still show that it is recording, and must still be stoppable. But "shown over the
 * lock screen" used to mean the *whole* app was -- so anyone who picked the phone up could delete
 * footage, read the saved places and change every setting without knowing the PIN.
 *
 * The rule now: watching footage, and starting and stopping the recording, need no unlock.
 * Destroying footage, sending it anywhere, and everything that is configuration or personal does.
 * This is the one place that rule is enforced from, so a screen or a button opts in by calling
 * [runWhenUnlocked] and nothing has to know how Android's keyguard works.
 */
interface UnlockGate {

    /** True while the keyguard is up, i.e. Roadguard is being shown over the lock screen. */
    fun isLocked(): Boolean

    /**
     * Runs [action] straight away when the phone is unlocked. Otherwise asks Android to unlock --
     * the driver's own PIN, pattern or fingerprint prompt -- and runs it only if that succeeds. A
     * cancelled or failed unlock runs nothing.
     */
    fun runWhenUnlocked(action: () -> Unit)

    companion object {
        /** A gate that is never locked: unit tests, previews, and anything with no activity. */
        val Open: UnlockGate = object : UnlockGate {
            override fun isLocked(): Boolean = false
            override fun runWhenUnlocked(action: () -> Unit) = action()
        }
    }
}

/** The gate for the composition; [UnlockGate.Open] unless an activity provides the real one. */
val LocalUnlockGate = staticCompositionLocalOf { UnlockGate.Open }

/**
 * The real gate, backed by the system keyguard.
 *
 * [KeyguardManager.isKeyguardLocked] rather than `isDeviceLocked`: it is true whenever the lock
 * screen is showing, including a swipe-only one, and that is the state in which this activity is
 * being shown *over* it. Dismissing a swipe-only keyguard needs no credential, so a phone with no
 * PIN loses nothing; a phone with one gets its usual prompt.
 */
class KeyguardUnlockGate(private val activity: Activity) : UnlockGate {

    private val keyguard: KeyguardManager? get() = activity.getSystemService(KeyguardManager::class.java)

    override fun isLocked(): Boolean = keyguard?.isKeyguardLocked == true

    override fun runWhenUnlocked(action: () -> Unit) {
        val manager = keyguard
        if (manager == null || !manager.isKeyguardLocked) {
            action()
            return
        }
        manager.requestDismissKeyguard(
            activity,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = action()
                // onDismissError and onDismissCancelled deliberately do nothing: the action was
                // not authorised, so it does not happen.
            },
        )
    }
}
