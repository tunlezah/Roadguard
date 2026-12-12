package io.github.tunlezah.roadguard.power

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.settings.Settings
import org.junit.Test

/**
 * [BatteryTrend]: whether the level is going down, which is what lets the low-battery stop apply
 * on a charger that cannot keep up without ever stopping a phone that is gaining charge.
 */
class BatteryTrendTest {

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
    fun `a rise ends falling`() {
        val trend = BatteryTrend()
        trend.update(5, charging = true)
        trend.update(4, charging = true)
        assertThat(trend.update(5, charging = true)).isFalse()
        assertThat(trend.update(5, charging = true)).isFalse()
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
            isLevelFalling = trend.update(percent, charging),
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
