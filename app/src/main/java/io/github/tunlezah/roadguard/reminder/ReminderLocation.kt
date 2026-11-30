package io.github.tunlezah.roadguard.reminder

/**
 * A place where Roadguard plays a gentle reminder once the car is parked there.
 *
 * The point is a centre and a radius on the ground, chosen on the offline map. Nothing about it is
 * ever looked up or sent anywhere: it is two numbers and a name, stored in the app's own database.
 *
 * @param id unique and stable for the life of the place; 0 for one that has not been saved yet.
 * @param name what the driver called it -- "Home", "Work" -- shown in the list and the notification.
 * @param radiusMetres the reminder applies within this many metres of the centre, measured along
 *   the ground. Always within [ReminderRadius.MIN_METRES]..[ReminderRadius.MAX_METRES].
 * @param enabled false keeps the place but ignores it, so a reminder can be paused without losing
 *   where it was.
 */
data class ReminderLocation(
    val id: Long = 0,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val radiusMetres: Int = ReminderRadius.DEFAULT_METRES,
    val enabled: Boolean = true,
)

/** The radii offered, and the limits a custom one must respect. */
object ReminderRadius {

    /** The choices offered as one tap each. A custom value covers everything else. */
    val PRESETS_METRES: List<Int> = listOf(25, 50, 100, 150, 200, 300)

    const val DEFAULT_METRES: Int = 100

    /**
     * Smaller than this, a radius is narrower than the GPS error the reminder already tolerates
     * ([ReminderTuning.maxAccuracyMetres]), so it would either never match or match by luck.
     */
    const val MIN_METRES: Int = 20

    /** Larger than this is no longer "a place": a reminder across half a suburb helps nobody. */
    const val MAX_METRES: Int = 2_000

    fun isValid(radiusMetres: Int): Boolean = radiusMetres in MIN_METRES..MAX_METRES

    /** Formats a radius the way the list shows it. */
    fun label(radiusMetres: Int): String =
        if (radiusMetres >= 1_000 && radiusMetres % 100 == 0) {
            val km = radiusMetres / 1_000.0
            if (radiusMetres % 1_000 == 0) "${radiusMetres / 1_000} km" else "$km km"
        } else {
            "$radiusMetres m"
        }
}

/** Why a place cannot be saved as entered. Each one is shown to the driver in words. */
enum class ReminderLocationProblem(val message: String) {
    BlankName("Give the place a name"),
    NameTooLong("Use a name of ${ReminderLocations.MAX_NAME_LENGTH} characters or fewer"),
    RadiusOutOfRange(
        "Choose a radius between ${ReminderRadius.MIN_METRES} m and ${ReminderRadius.MAX_METRES} m",
    ),
    InvalidPosition("Move the map to choose a position"),
}

/**
 * Validation for [ReminderLocation], shared by the editor (which shows the problems) and the
 * repository (which refuses to store anything with one). Pure, so it is unit tested directly.
 */
object ReminderLocations {

    const val MAX_NAME_LENGTH: Int = 40

    /** Collapses runs of whitespace and trims, so "  Home  " and "Home" are the same name. */
    fun normaliseName(name: String): String = name.trim().replace(WHITESPACE, " ")

    fun problems(location: ReminderLocation): List<ReminderLocationProblem> = buildList {
        val name = normaliseName(location.name)
        if (name.isEmpty()) add(ReminderLocationProblem.BlankName)
        if (name.length > MAX_NAME_LENGTH) add(ReminderLocationProblem.NameTooLong)
        if (!ReminderRadius.isValid(location.radiusMetres)) add(ReminderLocationProblem.RadiusOutOfRange)
        if (!isValidPosition(location.latitude, location.longitude)) add(ReminderLocationProblem.InvalidPosition)
    }

    fun isValidPosition(latitude: Double, longitude: Double): Boolean =
        latitude.isFinite() && longitude.isFinite() && latitude in -90.0..90.0 && longitude in -180.0..180.0

    /**
     * The form a place is stored in: name normalised, everything else as given.
     *
     * @throws IllegalArgumentException when [problems] finds anything wrong. The editor never
     *   offers Save for such a place, so reaching this is a programming error, and storing a place
     *   that can never match -- or that matches everywhere -- would be worse than failing loudly.
     */
    fun normalised(location: ReminderLocation): ReminderLocation {
        val problems = problems(location)
        require(problems.isEmpty()) { "invalid reminder location: ${problems.joinToString { it.name }}" }
        return location.copy(name = normaliseName(location.name))
    }

    private val WHITESPACE = Regex("\\s+")
}
