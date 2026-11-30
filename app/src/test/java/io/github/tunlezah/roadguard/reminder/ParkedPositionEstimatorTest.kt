package io.github.tunlezah.roadguard.reminder

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.parking.ParkingTuning
import io.github.tunlezah.roadguard.settings.PARK_AFTER_MINUTES_RANGE
import org.junit.Test

/**
 * Where the parked car is: the sharpest fix taken since parking's own still period began, and
 * nothing that came before it.
 */
class ParkedPositionEstimatorTest {

    private fun fix(accuracy: Float, at: Long, latitude: Double = -35.0) = ReminderFix(latitude, 149.0, accuracy, at)

    @Test
    fun `no estimate until parked`() {
        val estimator = ParkedPositionEstimator()
        estimator.offer(fix(5f, 1_000), nowMs = 1_000)
        assertThat(estimator.estimate).isNull()
        assertThat(estimator.parked).isFalse()
    }

    @Test
    fun `parking picks the sharpest fix of the still period`() {
        val estimator = ParkedPositionEstimator()
        estimator.offer(fix(12f, 10_000), nowMs = 10_000)
        estimator.offer(fix(4f, 20_000, latitude = -35.1), nowMs = 20_000)
        estimator.offer(fix(9f, 30_000), nowMs = 30_000)
        estimator.park(nowMs = 40_000, stillSinceMs = 5_000)
        assertThat(estimator.estimate).isEqualTo(fix(4f, 20_000, latitude = -35.1))
        assertThat(estimator.rememberedFixes).isEqualTo(0)
    }

    @Test
    fun `of equally sharp fixes, the latest wins`() {
        val estimator = ParkedPositionEstimator()
        estimator.offer(fix(6f, 10_000, latitude = -35.1), nowMs = 10_000)
        estimator.offer(fix(6f, 20_000, latitude = -35.2), nowMs = 20_000)
        estimator.park(nowMs = 30_000, stillSinceMs = 0)
        assertThat(estimator.estimate?.latitude).isEqualTo(-35.2)
    }

    @Test
    fun `fixes from before the still period are not used, however sharp`() {
        val estimator = ParkedPositionEstimator()
        estimator.offer(fix(2f, 1_000), nowMs = 1_000)
        estimator.offer(fix(15f, 9_000), nowMs = 9_000)
        estimator.park(nowMs = 10_000, stillSinceMs = 5_000)
        assertThat(estimator.estimate?.accuracyMetres).isEqualTo(15f)
    }

    @Test
    fun `parking with nothing usable leaves no estimate`() {
        val estimator = ParkedPositionEstimator()
        estimator.offer(fix(2f, 1_000), nowMs = 1_000)
        estimator.park(nowMs = 600_000, stillSinceMs = 10_000)
        assertThat(estimator.estimate).isNull()
        assertThat(estimator.parked).isTrue()
    }

    @Test
    fun `while parked only a strictly sharper fix replaces the estimate`() {
        val estimator = ParkedPositionEstimator()
        estimator.offer(fix(8f, 1_000), nowMs = 1_000)
        estimator.park(nowMs = 2_000, stillSinceMs = 0)
        estimator.offer(fix(8f, 3_000, latitude = -36.0), nowMs = 3_000)
        assertThat(estimator.estimate?.latitude).isEqualTo(-35.0)
        estimator.offer(fix(7.5f, 4_000, latitude = -35.00001), nowMs = 4_000)
        assertThat(estimator.estimate?.latitude).isEqualTo(-35.00001)
    }

    @Test
    fun `a fix arriving while parked with no estimate becomes the estimate`() {
        val estimator = ParkedPositionEstimator()
        estimator.park(nowMs = 2_000, stillSinceMs = 0)
        estimator.offer(fix(20f, 3_000), nowMs = 3_000)
        assertThat(estimator.estimate?.accuracyMetres).isEqualTo(20f)
    }

    @Test
    fun `moving off forgets the parked position and everything remembered`() {
        val estimator = ParkedPositionEstimator()
        estimator.offer(fix(5f, 1_000), nowMs = 1_000)
        estimator.park(nowMs = 2_000, stillSinceMs = 0)
        estimator.unpark()
        assertThat(estimator.estimate).isNull()
        assertThat(estimator.parked).isFalse()
        // Fixes from the last stop cannot leak into the next one.
        estimator.park(nowMs = 3_000, stillSinceMs = 0)
        assertThat(estimator.estimate).isNull()
    }

    @Test
    fun `memory is bounded in time and in count`() {
        val tuning = ReminderTuning(maxRememberedMs = 10_000, maxRememberedFixes = 5)
        val estimator = ParkedPositionEstimator(tuning)
        for (second in 0 until 20) estimator.offer(fix(5f, second * 1_000L), nowMs = second * 1_000L)
        assertThat(estimator.rememberedFixes).isEqualTo(5)
        estimator.offer(fix(5f, 100_000), nowMs = 100_000)
        assertThat(estimator.rememberedFixes).isEqualTo(1)
    }

    @Test
    fun `fixes are remembered for as long as the longest pause-after setting`() {
        // Anything older cannot be from the still period that preceded a park.
        assertThat(ReminderTuning().maxRememberedMs).isEqualTo(PARK_AFTER_MINUTES_RANGE.last * 60_000L)
    }

    @Test
    fun `the GNSS thresholds are the parking detector's own`() {
        val parking = ParkingTuning()
        val reminder = ReminderTuning()
        assertThat(reminder.maxAccuracyMetres).isEqualTo(parking.maxFixAccuracyMetres)
        assertThat(reminder.movingSpeed).isEqualTo(parking.movingSpeed)
    }
}
