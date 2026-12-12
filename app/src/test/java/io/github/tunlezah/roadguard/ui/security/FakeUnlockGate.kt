package io.github.tunlezah.roadguard.ui.security

/**
 * An [UnlockGate] a test drives by hand.
 *
 * While [locked], an action is held, as the real gate holds it while Android shows the PIN
 * prompt. [succeed] is the driver unlocking: the phone is unlocked from then on and every held
 * action runs, once. [cancel] is the prompt being dismissed or failing: the held actions are
 * dropped and the phone stays locked.
 */
class FakeUnlockGate(var locked: Boolean = true) : UnlockGate {

    private val held = mutableListOf<() -> Unit>()

    /** How many times something asked for an unlock while the phone was locked. */
    var unlockRequests = 0
        private set

    override fun isLocked(): Boolean = locked

    override fun runWhenUnlocked(action: () -> Unit) {
        if (!locked) {
            action()
            return
        }
        unlockRequests++
        held += action
    }

    fun succeed() {
        locked = false
        val actions = held.toList()
        held.clear()
        actions.forEach { it() }
    }

    fun cancel() {
        held.clear()
    }
}
