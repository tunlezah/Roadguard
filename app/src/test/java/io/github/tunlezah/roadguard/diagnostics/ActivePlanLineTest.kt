package io.github.tunlezah.roadguard.diagnostics

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.thermal.ThermalLevel
import io.github.tunlezah.roadguard.thermal.ThermalPolicy.Companion.planFor
import org.junit.Test

/** The diagnostics "Active plan" line names every mitigation the policy can set. */
class ActivePlanLineTest {

    @Test
    fun `a normal plan reads as no dimming and no segment cap`() {
        assertThat(describeActivePlan(planFor(ThermalLevel.Normal)))
            .isEqualTo("quality -0, bitrate x1.0, map Full, overlay yes, dim display no, segment cap none")
    }

    @Test
    fun `a critical plan shows the dimmed display and the one-minute clips`() {
        assertThat(describeActivePlan(planFor(ThermalLevel.Critical)))
            .isEqualTo("quality -2, bitrate x0.7, map Off, overlay no, dim display yes, segment cap 60 s")
    }
}
