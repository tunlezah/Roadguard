package io.github.tunlezah.roadguard.power

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.settings.Settings
import org.junit.Test

/**
 * [BatteryTrend]: whether the level is going down, which is what lets the low-battery stop apply
 * on a charger that cannot keep up without ever stopping a phone that is gaining charge.
 */
class BatteryTrendTest {

    /** One power source for the readings that are not about a change of plug. */
    private fun BatteryTrend.update(percent: Int?, charging: Boolean): Boolean =
        update(percent, charging, PlugType.Usb)

    @Test
    fun `the first reading is not falling`() {
        assertThat(BatteryTrend().update(4, charging = false)).isFalse()
        assertThat(BatteryTrend().update(4, charging = true)).isFalse()
    }

    @Test
    fun `a level that has not changed is not falling`() {
        val trend = BatteryTrend()
        repeat(10) { assertThat(trend.update(50, charging = true)).isFalse() }
    }

    @Test
    fun `a drop is falling and stays falling while the new level holds`() {
        val trend = BatteryTrend()
        trend.update(5, charging = true)
        assertThat(trend.update(4, charging = true)).isTrue()
        // The battery reports whole percent, so minutes can pass at 4 % between drops.
        assertThat(trend.update(4, charging = true)).isTrue()
        assertThat(trend.isFalling).isTrue()
    }

    @Test
    fun `one percent back is not enough to end falling, two above the lowest is`() {
        val trend = BatteryTrend()
        trend.update(5, charging = true)
        trend.update(4, charging = true)
        // A weak charger's saw-tooth: up one is still losing ground.
        assertThat(trend.update(5, charging = true)).isTrue()
        assertThat(trend.update(5, charging = true)).isTrue()
        assertThat(trend.update(BatteryTrend.RECOVERY_PERCENT + 4, charging = true)).isFalse()
        assertThat(trend.update(BatteryTrend.RECOVERY_PERCENT + 4, charging = true)).isFalse()
    }

    @Test
    fun `the mark is the lowest level since falling began, not the last one`() {
        val trend = BatteryTrend()
        trend.update(20, charging = true)
        trend.update(19, charging = true)
        trend.update(18, charging = true)
        // Back up to 20: two above 18, so the charger has caught up.
        trend.update(19, charging = true)
        assertThat(trend.update(20, charging = true)).isFalse()
    }

    @Test
    fun `a fall during the saw-tooth lowers the mark`() {
        val trend = BatteryTrend()
        trend.update(16, charging = true)
        assertThat(trend.update(15, charging = true)).isTrue()
        assertThat(trend.update(16, charging = true)).isTrue()
        assertThat(trend.update(15, charging = true)).isTrue()
        assertThat(trend.update(14, charging = true)).isTrue()
        // 16 was enough above 15, but the mark is now 14.
        assertThat(trend.update(15, charging = true)).isTrue()
        assertThat(trend.update(16, charging = true)).isFalse()
    }

    @Test
    fun `a rise that was never preceded by a fall is not falling`() {
        val trend = BatteryTrend()
        trend.update(40, charging = true)
        assertThat(trend.update(41, charging = true)).isFalse()
        // And falling again from a cleared trend counts at once.
        assertThat(trend.update(40, charging = true)).isTrue()
    }

    @Test
    fun `the lowest level is reported while falling and forgotten when it ends`() {
        val trend = BatteryTrend()
        trend.update(30, charging = true)
        assertThat(trend.lowestSinceFalling).isNull()
        trend.update(29, charging = true)
        trend.update(28, charging = true)
        trend.update(29, charging = true)
        assertThat(trend.lowestSinceFalling).isEqualTo(28)
        trend.update(30, charging = true)
        assertThat(trend.lowestSinceFalling).isNull()
    }

    @Test
    fun `a change of plug type starts again`() {
        val trend = BatteryTrend()
        trend.update(10, charging = true, plugType = PlugType.Usb)
        assertThat(trend.update(9, charging = true, plugType = PlugType.Usb)).isTrue()
        // Moved to a different charger at the same level: the last one's trend says nothing.
        assertThat(trend.update(9, charging = true, plugType = PlugType.AlternatingCurrent)).isFalse()
        assertThat(trend.update(9, charging = true, plugType = PlugType.AlternatingCurrent)).isFalse()
        // A one-percent rise on the new charger, from a fresh start, is not falling either.
        assertThat(trend.update(10, charging = true, plugType = PlugType.AlternatingCurrent)).isFalse()
        assertThat(trend.update(9, charging = true, plugType = PlugType.AlternatingCurrent)).isTrue()
    }

    @Test
    fun `a weak charger saw-toothing through the threshold does not flip battery-safe mode`() {
        val settings = Settings(batterySafeThresholdPercent = 15)
        val trend = BatteryTrend()
        fun safe(percent: Int) = PowerPolicy.batterySafe(
            PowerState(
                batteryPercent = percent,
                isCharging = true,
                plugType = PlugType.Usb,
                isLevelFalling = trend.update(percent, charging = true, plugType = PlugType.Usb),
                fallingLowPercent = trend.lowestSinceFalling,
            ),
            settings,
        )
        assertThat(safe(17)).isFalse()
        assertThat(safe(16)).isFalse()
        assertThat(safe(15)).isTrue()
        // The saw-tooth straddling the threshold: each 16 used to switch it off again.
        assertThat(listOf(16, 15, 16, 15, 16).map(::safe)).containsExactly(true, true, true, true, true)
        // The same below the threshold, where a one-percent rise used to end "falling".
        assertThat(listOf(14, 13, 14, 13, 14).map(::safe)).containsExactly(true, true, true, true, true)
        // The level recovers: two above the lowest (13), and battery-safe mode lets go.
        assertThat(safe(15)).isFalse()
        assertThat(safe(16)).isFalse()
    }

    @Test
    fun `a change in charging state starts again`() {
        val trend = BatteryTrend()
        trend.update(6, charging = false)
        assertThat(trend.update(5, charging = false)).isTrue()
        // Plugged in at the same level: what happened on battery says nothing about the charger.
        assertThat(trend.update(5, charging = true)).isFalse()
        // ...until the level falls on the charger too.
        assertThat(trend.update(4, charging = true)).isTrue()
        // Unplugged: again a fresh start.
        assertThat(trend.update(4, charging = false)).isFalse()
    }

    @Test
    fun `an unknown level starts again`() {
        val trend = BatteryTrend()
        trend.update(5, charging = true)
        trend.update(4, charging = true)
        assertThat(trend.update(null, charging = true)).isFalse()
        assertThat(trend.update(4, charging = true)).isFalse()
        assertThat(trend.update(3, charging = true)).isTrue()
    }

    @Test
    fun `a nearly flat phone plugged in mid-drive is not stopped, a losing charger is`() {
        // The scenario end to end, through the policy the recorder uses.
        val trend = BatteryTrend()
        fun reading(percent: Int, charging: Boolean) = PowerState(
            batteryPercent = percent,
            isCharging = charging,
            plugType = if (charging) PlugType.Usb else PlugType.None,
            isLevelFalling = trend.update(percent, charging, if (charging) PlugType.Usb else PlugType.None),
        )

        // On battery, draining towards the floor (the stop at 3 % would have fired on battery).
        reading(5, charging = false)
        reading(4, charging = false)
        // Plugged in at 4 %, then at 3 %: the first reading after the change is not falling...
        assertThat(PowerPolicy.evaluateBattery(reading(4, charging = true), Settings())).isEqualTo(PowerAction.None)
        // ...but this charger cannot keep up, and the level keeps going down.
        assertThat(PowerPolicy.evaluateBattery(reading(3, charging = true), Settings()))
            .isEqualTo(PowerAction.StopForLowBattery(3))

        // A charger that is winning: plugged in at 3 %, rising.
        val winning = BatteryTrend()
        fun winningReading(percent: Int) = PowerState(
            batteryPercent = percent,
            isCharging = true,
            plugType = PlugType.Usb,
            isLevelFalling = winning.update(percent, charging = true),
        )
        assertThat(PowerPolicy.evaluateBattery(winningReading(3), Settings())).isEqualTo(PowerAction.None)
        assertThat(PowerPolicy.evaluateBattery(winningReading(3), Settings())).isEqualTo(PowerAction.None)
        assertThat(PowerPolicy.evaluateBattery(winningReading(4), Settings())).isEqualTo(PowerAction.None)
    }
}
