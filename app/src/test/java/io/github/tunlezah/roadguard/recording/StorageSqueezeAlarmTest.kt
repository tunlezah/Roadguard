package io.github.tunlezah.roadguard.recording

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.storage.StorageAssessment
import io.github.tunlezah.roadguard.storage.StorageState
import org.junit.Test

/**
 * When protected footage squeezing the loop raises an alert: the two thresholds, the "only once
 * per crossing" latch, and the margin it needs before it can sound again.
 */
class StorageSqueezeAlarmTest {

    private val gb = 1024L * 1024 * 1024
    private val warning = 2 * gb

    /** 1 MB/s: one minute of loop is 60 MB. */
    private val rate = 1024.0 * 1024

    private fun assessment(
        protectedBytes: Long = 0L,
        loopMinutes: Long = 60,
        limitedByDevice: Boolean = true,
        measured: Boolean = true,
    ) = StorageAssessment(
        state = StorageState.Ok,
        reserveBytes = 0L,
        effectiveBudgetBytes = (loopMinutes * 60 * rate).toLong(),
        requestedBudgetBytes = 5 * gb,
        budgetLimitedByDevice = limitedByDevice,
        loopUsedBytes = 0L,
        protectedBytes = protectedBytes,
        mapBytes = 0L,
        freeBytes = 0L,
        volumeTotalBytes = 64 * gb,
        bytesToFree = 0L,
        measuredBytesPerSecond = if (measured) rate else 0.0,
        loopCoverageSeconds = null,
        headroomSeconds = null,
    )

    @Test
    fun `protected footage past the warning size is a squeeze, at or below it is not`() {
        assertThat(StorageSqueezeAlarm.evaluate(assessment(protectedBytes = warning), warning)).isNull()
        assertThat(StorageSqueezeAlarm.evaluate(assessment(protectedBytes = warning + 1), warning))
            .isEqualTo(StorageSqueeze.ProtectedOverWarning(warning + 1, warning))
    }

    @Test
    fun `a warning size of zero means the driver asked not to be warned`() {
        assertThat(StorageSqueezeAlarm.evaluate(assessment(protectedBytes = 50 * gb), 0L)).isNull()
    }

    @Test
    fun `a loop squeezed under fifteen minutes is a squeeze`() {
        assertThat(StorageSqueezeAlarm.evaluate(assessment(protectedBytes = gb, loopMinutes = 15), warning)).isNull()
        assertThat(StorageSqueezeAlarm.evaluate(assessment(protectedBytes = gb, loopMinutes = 14), warning))
            .isEqualTo(StorageSqueeze.LoopTooShort(14 * 60))
    }

    @Test
    fun `a short loop is not blamed on protected footage when it is not the cause`() {
        // No protected footage at all.
        assertThat(StorageSqueezeAlarm.evaluate(assessment(protectedBytes = 0, loopMinutes = 5), warning)).isNull()
        // The driver chose a small loop; the phone has room for the whole of it.
        assertThat(
            StorageSqueezeAlarm.evaluate(assessment(protectedBytes = gb, loopMinutes = 5, limitedByDevice = false), warning),
        ).isNull()
        // Nothing measured yet, so the loop's length in minutes is unknown.
        assertThat(
            StorageSqueezeAlarm.evaluate(assessment(protectedBytes = gb, loopMinutes = 5, measured = false), warning),
        ).isNull()
    }

    @Test
    fun `the protected-size crossing is named first when both apply`() {
        val squeeze = StorageSqueezeAlarm.evaluate(assessment(protectedBytes = 3 * gb, loopMinutes = 5), warning)
        assertThat(squeeze).isInstanceOf(StorageSqueeze.ProtectedOverWarning::class.java)
    }

    @Test
    fun `one alert per crossing, however many assessments follow`() {
        val alarm = StorageSqueezeAlarm()
        val squeezed = assessment(protectedBytes = 3 * gb)
        assertThat(alarm.update(squeezed, warning)).isNotNull()
        repeat(10) { assertThat(alarm.update(squeezed, warning)).isNull() }
        // A change of reason during the same squeeze is not a new crossing either.
        assertThat(alarm.update(assessment(protectedBytes = gb, loopMinutes = 5), warning)).isNull()
    }

    @Test
    fun `it re-arms only once the squeeze has cleared by the margin`() {
        val alarm = StorageSqueezeAlarm()
        assertThat(alarm.update(assessment(protectedBytes = gb, loopMinutes = 14), warning)).isNotNull()
        // Back over fifteen minutes, but inside the margin: a wandering rate must not re-alert.
        assertThat(alarm.update(assessment(protectedBytes = gb, loopMinutes = 16), warning)).isNull()
        assertThat(alarm.isArmed).isFalse()
        assertThat(alarm.update(assessment(protectedBytes = gb, loopMinutes = 14), warning)).isNull()
        // Cleared properly; the next crossing is news.
        assertThat(alarm.update(assessment(protectedBytes = gb, loopMinutes = 20), warning)).isNull()
        assertThat(alarm.isArmed).isTrue()
        assertThat(alarm.update(assessment(protectedBytes = gb, loopMinutes = 14), warning)).isNotNull()
    }

    @Test
    fun `the protected-size crossing re-arms below ninety percent of the warning size`() {
        val alarm = StorageSqueezeAlarm()
        assertThat(alarm.update(assessment(protectedBytes = warning + 1), warning)).isNotNull()
        alarm.update(assessment(protectedBytes = (warning * 0.95).toLong()), warning)
        assertThat(alarm.isArmed).isFalse()
        alarm.update(assessment(protectedBytes = (warning * 0.85).toLong()), warning)
        assertThat(alarm.isArmed).isTrue()
    }

    @Test
    fun `no assessment yet says nothing and changes nothing`() {
        val alarm = StorageSqueezeAlarm()
        assertThat(alarm.update(null, warning)).isNull()
        assertThat(alarm.isArmed).isTrue()
    }

    @Test
    fun `the message carries sizes and minutes only`() {
        val over = StorageSqueezeAlarm.message(StorageSqueeze.ProtectedOverWarning(3 * gb, warning))
        assertThat(over).contains("3.0 GB")
        assertThat(over).contains("2.0 GB")
        val short = StorageSqueezeAlarm.message(StorageSqueeze.LoopTooShort(14 * 60 + 30))
        assertThat(short).contains("about 14 minutes")
    }
}
