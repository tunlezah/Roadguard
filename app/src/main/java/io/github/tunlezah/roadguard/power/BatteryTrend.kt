package io.github.tunlezah.roadguard.power

/**
 * Whether the battery level is going down, judged from the last two distinct levels seen.
 *
 * "Charging" is not the same as "gaining charge". A phone on a weak car USB port, recording 1080p
 * with the screen on, can report charging while it loses a percent every few minutes, and it will
 * die mid-clip just as surely as one on battery. The charging flag alone cannot tell the two
 * apart; the direction of the level can.
 *
 * The rules, each chosen so that a doubtful case never stops a recording:
 *
 *  * The battery reports whole percent, so between two changes the trend is the direction of the
 *    most recent change: 5 % then 4 % is falling, and stays falling while 4 % holds.
 *  * A level that has not changed yet -- the first reading, or one that has held since the last
 *    reset -- is **not** falling.
 *  * A change in charging state starts again. A level that fell on battery says nothing about the
 *    charger that has just been plugged in: a phone that was nearly flat and has just been
 *    connected is about to rise, and must not be stopped because of the minutes before.
 *  * An unknown level starts again too, for the same reason.
 *
 * Pure and not thread-safe: the owner feeds it from one thread ([PowerMonitor] from the main
 * thread's broadcast callbacks).
 */
class BatteryTrend {

    private var lastLevel: Int? = null
    private var lastCharging: Boolean? = null
    private var falling: Boolean = false

    /** True when the most recent change in level, since the last reset, was downward. */
    val isFalling: Boolean get() = falling

    /**
     * Records a reading and returns whether the level is now falling.
     *
     * @param percent the battery level, or null when the broadcast did not carry one.
     * @param charging whether the phone reports charging at this reading.
     */
    fun update(percent: Int?, charging: Boolean): Boolean {
        val previous = lastLevel
        when {
            percent == null || previous == null || charging != lastCharging -> falling = false
            percent < previous -> falling = true
            percent > previous -> falling = false
            // Same level: the trend is the direction of the last change, unchanged.
        }
        lastLevel = percent
        lastCharging = charging
        return falling
    }
}
