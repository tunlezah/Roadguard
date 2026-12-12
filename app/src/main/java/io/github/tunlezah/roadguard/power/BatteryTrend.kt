package io.github.tunlezah.roadguard.power

/**
 * Whether the battery level is going down on the present power source.
 *
 * "Charging" is not the same as "gaining charge". A phone on a weak car USB port, recording 1080p
 * with the screen on, can report charging while it loses a percent every few minutes, and it will
 * die mid-clip just as surely as one on battery. The charging flag alone cannot tell the two
 * apart; the direction of the level can.
 *
 * The rules, each chosen so that a doubtful case never stops a recording:
 *
 *  * A fall always counts: 5 % then 4 % is falling, and the lowest level seen since it began
 *    falling is remembered.
 *  * Once falling, it stays falling until the level has risen [RECOVERY_PERCENT] above that
 *    lowest level. On a charger that only just keeps up, the level saw-tooths: down one, up one,
 *    down one. If a single one-percent rise cleared "falling", battery-safe mode would switch off
 *    and on with every tooth, and each switch costs a camera rebind -- a risk of a gap in the
 *    recording. A charger that is gaining ground still clears it, two percent later.
 *  * Equal readings change nothing: the battery reports whole percent, so minutes can pass at one
 *    level between changes.
 *  * A level that has not fallen since the last reset -- the first reading, or one that has held
 *    or risen since -- is **not** falling.
 *  * A change in charging state starts again. A level that fell on battery says nothing about the
 *    charger that has just been plugged in: a phone that was nearly flat and has just been
 *    connected is about to rise, and must not be stopped because of the minutes before.
 *  * A change of plug type starts again too, for the same reason: a different power source says
 *    nothing about how the last one was doing.
 *  * An unknown level starts again as well.
 *
 * Pure and not thread-safe: the owner feeds it from one thread ([PowerMonitor] from the main
 * thread's broadcast callbacks).
 */
class BatteryTrend {

    private var lastLevel: Int? = null
    private var lastCharging: Boolean? = null
    private var lastPlugType: PlugType? = null

    /** The lowest level seen since the level began falling; null while it is not falling. */
    private var lowWater: Int? = null

    /** True while the level is falling, by the rules above. */
    val isFalling: Boolean get() = lowWater != null

    /**
     * The lowest level seen since the level began falling, or null while it is not falling. The
     * battery-safe threshold is judged against this rather than the level itself, so a saw-tooth
     * that straddles the threshold does not switch battery-safe mode off and on either
     * ([PowerPolicy.batterySafe]).
     */
    val lowestSinceFalling: Int? get() = lowWater

    /**
     * Records a reading and returns whether the level is now falling.
     *
     * @param percent the battery level, or null when the broadcast did not carry one.
     * @param charging whether the phone reports charging at this reading.
     * @param plugType the power source at this reading.
     */
    fun update(percent: Int?, charging: Boolean, plugType: PlugType): Boolean {
        val previous = lastLevel
        val low = lowWater
        when {
            percent == null || previous == null || charging != lastCharging || plugType != lastPlugType ->
                lowWater = null

            percent < previous -> lowWater = if (low == null) percent else minOf(low, percent)
            low != null && percent >= low + RECOVERY_PERCENT -> lowWater = null
            // Equal, or a rise too small to prove anything: unchanged.
        }
        lastLevel = percent
        lastCharging = charging
        lastPlugType = plugType
        return isFalling
    }

    companion object {
        /**
         * How far above its lowest point the level must climb before a falling trend is over.
         *
         * Two percent, because one is exactly the size of a saw-tooth on a charger that only just
         * keeps up, and the battery reports nothing finer. The figure is reasoned, not measured:
         * no charge curve from a car charger was recorded to choose it.
         */
        const val RECOVERY_PERCENT = 2
    }
}
