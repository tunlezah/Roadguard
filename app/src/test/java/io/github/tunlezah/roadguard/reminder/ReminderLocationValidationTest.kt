package io.github.tunlezah.roadguard.reminder

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * What may be stored as a reminder place. The repository refuses anything [ReminderLocations]
 * finds a problem with, so these rules are the whole of what the reminder logic can rely on.
 */
class ReminderLocationValidationTest {

    private fun place(
        name: String = "Home",
        latitude: Double = -35.2809,
        longitude: Double = 149.1300,
        radius: Int = 100,
    ) = ReminderLocation(name = name, latitude = latitude, longitude = longitude, radiusMetres = radius)

    // ── Radius ────────────────────────────────────────────────────────────────────────

    @Test
    fun `every offered preset is a valid radius, and so is the default`() {
        assertThat(ReminderRadius.PRESETS_METRES).containsExactly(25, 50, 100, 150, 200, 300).inOrder()
        ReminderRadius.PRESETS_METRES.forEach { assertThat(ReminderRadius.isValid(it)).isTrue() }
        assertThat(ReminderRadius.isValid(ReminderRadius.DEFAULT_METRES)).isTrue()
    }

    @Test
    fun `radius limits are inclusive and nothing outside them is accepted`() {
        assertThat(ReminderRadius.isValid(ReminderRadius.MIN_METRES)).isTrue()
        assertThat(ReminderRadius.isValid(ReminderRadius.MAX_METRES)).isTrue()
        assertThat(ReminderRadius.isValid(ReminderRadius.MIN_METRES - 1)).isFalse()
        assertThat(ReminderRadius.isValid(ReminderRadius.MAX_METRES + 1)).isFalse()
        assertThat(ReminderRadius.isValid(0)).isFalse()
        assertThat(ReminderRadius.isValid(-100)).isFalse()
    }

    @Test
    fun `an out-of-range radius is a problem, and a custom in-range one is not`() {
        assertThat(ReminderLocations.problems(place(radius = 10))).containsExactly(ReminderLocationProblem.RadiusOutOfRange)
        assertThat(ReminderLocations.problems(place(radius = 5_000))).containsExactly(ReminderLocationProblem.RadiusOutOfRange)
        assertThat(ReminderLocations.problems(place(radius = 75))).isEmpty()
    }

    @Test
    fun `radius labels read naturally`() {
        assertThat(ReminderRadius.label(25)).isEqualTo("25 m")
        assertThat(ReminderRadius.label(300)).isEqualTo("300 m")
        assertThat(ReminderRadius.label(1_000)).isEqualTo("1 km")
        assertThat(ReminderRadius.label(1_500)).isEqualTo("1.5 km")
        assertThat(ReminderRadius.label(1_250)).isEqualTo("1250 m")
    }

    // ── Name ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `a blank name is a problem`() {
        assertThat(ReminderLocations.problems(place(name = ""))).containsExactly(ReminderLocationProblem.BlankName)
        assertThat(ReminderLocations.problems(place(name = "   \t "))).containsExactly(ReminderLocationProblem.BlankName)
    }

    @Test
    fun `names are trimmed and inner whitespace collapsed before they are stored`() {
        assertThat(ReminderLocations.normalised(place(name = "  Shopping \t  Centre ")).name).isEqualTo("Shopping Centre")
    }

    @Test
    fun `a name longer than the limit is a problem, judged after trimming`() {
        val longest = "x".repeat(ReminderLocations.MAX_NAME_LENGTH)
        assertThat(ReminderLocations.problems(place(name = "  $longest  "))).isEmpty()
        assertThat(ReminderLocations.problems(place(name = longest + "y"))).containsExactly(ReminderLocationProblem.NameTooLong)
    }

    // ── Position ──────────────────────────────────────────────────────────────────────

    @Test
    fun `positions off the globe or not numbers are problems`() {
        assertThat(ReminderLocations.problems(place(latitude = 91.0))).containsExactly(ReminderLocationProblem.InvalidPosition)
        assertThat(ReminderLocations.problems(place(longitude = -181.0))).containsExactly(ReminderLocationProblem.InvalidPosition)
        assertThat(ReminderLocations.problems(place(latitude = Double.NaN))).containsExactly(ReminderLocationProblem.InvalidPosition)
        assertThat(ReminderLocations.problems(place(longitude = Double.POSITIVE_INFINITY)))
            .containsExactly(ReminderLocationProblem.InvalidPosition)
        assertThat(ReminderLocations.problems(place(latitude = -90.0, longitude = 180.0))).isEmpty()
    }

    @Test
    fun `every problem is reported, not just the first`() {
        assertThat(ReminderLocations.problems(place(name = " ", radius = 1, latitude = 200.0))).containsExactly(
            ReminderLocationProblem.BlankName,
            ReminderLocationProblem.RadiusOutOfRange,
            ReminderLocationProblem.InvalidPosition,
        )
    }

    @Test
    fun `normalising an invalid place fails loudly rather than storing it`() {
        assertThrows(IllegalArgumentException::class.java) { ReminderLocations.normalised(place(radius = 0)) }
        assertThrows(IllegalArgumentException::class.java) { ReminderLocations.normalised(place(name = "")) }
    }

    @Test
    fun `every problem has a message for the driver`() {
        ReminderLocationProblem.entries.forEach { assertThat(it.message).isNotEmpty() }
    }
}
