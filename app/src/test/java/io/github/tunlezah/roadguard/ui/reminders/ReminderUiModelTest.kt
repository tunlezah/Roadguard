package io.github.tunlezah.roadguard.ui.reminders

import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.reminder.ReminderGeometry
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import io.github.tunlezah.roadguard.reminder.ReminderLocationProblem
import io.github.tunlezah.roadguard.reminder.ReminderLocations
import io.github.tunlezah.roadguard.reminder.ReminderRadius
import io.github.tunlezah.roadguard.settings.Settings
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The pure parts of the reminder screens: the editor's draft, the words the list uses, what the
 * maps draw and where they point. Robolectric only for `org.json`, which is how the GeoJSON is
 * checked to be well-formed rather than merely string-shaped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderUiModelTest {

    private val home = ReminderLocation(id = 1, name = "Home", latitude = -35.2809, longitude = 149.1300, radiusMetres = 100)

    // ── The editor's draft ────────────────────────────────────────────────────────────

    @Test
    fun `a new draft starts empty, enabled and at the default radius`() {
        val draft = PlaceDraft.from(null)
        assertThat(draft.name).isEmpty()
        assertThat(draft.enabled).isTrue()
        assertThat(draft.radiusMetres).isEqualTo(ReminderRadius.DEFAULT_METRES)
        assertThat(draft.presetMetres).isEqualTo(ReminderRadius.DEFAULT_METRES)
    }

    @Test
    fun `editing a place with a preset radius selects the preset`() {
        val draft = PlaceDraft.from(home.copy(radiusMetres = 150, enabled = false))
        assertThat(draft.presetMetres).isEqualTo(150)
        assertThat(draft.enabled).isFalse()
        assertThat(draft.name).isEqualTo("Home")
    }

    @Test
    fun `editing a place with a custom radius opens it as custom`() {
        val draft = PlaceDraft.from(home.copy(radiusMetres = 420))
        assertThat(draft.presetMetres).isNull()
        assertThat(draft.customText).isEqualTo("420")
        assertThat(draft.radiusMetres).isEqualTo(420)
    }

    @Test
    fun `a draft becomes the place under the marker`() {
        val place = PlaceDraft.from(home).toLocation(id = 1, latitude = -35.3, longitude = 149.2)
        assertThat(place).isEqualTo(home.copy(latitude = -35.3, longitude = 149.2))
    }

    @Test
    fun `an empty or out-of-range custom radius is reported as a problem, not saved`() {
        val empty = PlaceDraft(name = "Gym", presetMetres = null, customText = "", enabled = true)
        assertThat(ReminderLocations.problems(empty.toLocation(0, -35.0, 149.0)))
            .containsExactly(ReminderLocationProblem.RadiusOutOfRange)
        val tiny = empty.copy(customText = "5")
        assertThat(ReminderLocations.problems(tiny.toLocation(0, -35.0, 149.0)))
            .containsExactly(ReminderLocationProblem.RadiusOutOfRange)
    }

    // ── Words ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `intervals read naturally`() {
        assertThat(formatInterval(30)).isEqualTo("30 seconds")
        assertThat(formatInterval(60)).isEqualTo("1 minute")
        assertThat(formatInterval(90)).isEqualTo("90 seconds")
        assertThat(formatInterval(120)).isEqualTo("2 minutes")
        assertThat(formatInterval(300)).isEqualTo("5 minutes")
    }

    @Test
    fun `a place's summary gives its radius and says when it is off`() {
        assertThat(placeSummary(home)).isEqualTo("Radius 100 m")
        assertThat(placeSummary(home.copy(enabled = false, radiusMetres = 1_500))).isEqualTo("Radius 1.5 km - off")
    }

    @Test
    fun `the explanation quotes the parking times in force`() {
        val text = whenItPlays(LocationRemindersUiState(settings = Settings(parkAfterMinutes = 6, parkedWatchMinutes = 40)))
        assertThat(text).contains("after 6 minutes")
        assertThat(text).contains("40 minutes later")
    }

    @Test
    fun `reminders that cannot work are explained, and working ones are not`() {
        assertThat(LocationRemindersUiState(settings = Settings()).blockers).isEmpty()
        assertThat(LocationRemindersUiState(settings = Settings(pauseWhenParked = false)).blockers).hasSize(1)
        assertThat(LocationRemindersUiState(settings = Settings(locationEnabled = false)).blockers).hasSize(1)
    }

    // ── GeoJSON ───────────────────────────────────────────────────────────────────────

    @Test
    fun `circles are well-formed polygons, longitude first, closed, on the radius`() {
        val json = JSONObject(ReminderMapGeoJson.circles(listOf(home)))
        assertThat(json.getString("type")).isEqualTo("FeatureCollection")
        val feature = json.getJSONArray("features").getJSONObject(0)
        val geometry = feature.getJSONObject("geometry")
        assertThat(geometry.getString("type")).isEqualTo("Polygon")
        val ring = geometry.getJSONArray("coordinates").getJSONArray(0)
        assertThat(ring.length()).isEqualTo(ReminderGeometry.CIRCLE_SEGMENTS + 1)
        val first = ring.getJSONArray(0)
        val last = ring.getJSONArray(ring.length() - 1)
        assertThat(first.getDouble(0)).isEqualTo(last.getDouble(0))
        assertThat(first.getDouble(1)).isEqualTo(last.getDouble(1))
        for (index in 0 until ring.length()) {
            val vertex = ring.getJSONArray(index)
            // Longitude first, then latitude, as GeoJSON requires.
            assertThat(vertex.getDouble(0)).isWithin(0.01).of(home.longitude)
            assertThat(ReminderGeometry.distanceMetres(home.latitude, home.longitude, vertex.getDouble(1), vertex.getDouble(0)))
                .isWithin(0.1).of(100.0)
        }
        assertThat(feature.getJSONObject("properties").getString(ReminderMapGeoJson.PROPERTY_ENABLED)).isEqualTo("true")
    }

    @Test
    fun `centres carry the name and enabled state of each place`() {
        val json = JSONObject(ReminderMapGeoJson.centres(listOf(home, home.copy(id = 2, name = "Work", enabled = false))))
        val features = json.getJSONArray("features")
        assertThat(features.length()).isEqualTo(2)
        val second = features.getJSONObject(1)
        assertThat(second.getJSONObject("properties").getString(ReminderMapGeoJson.PROPERTY_NAME)).isEqualTo("Work")
        assertThat(second.getJSONObject("properties").getString(ReminderMapGeoJson.PROPERTY_ENABLED)).isEqualTo("false")
        val point = second.getJSONObject("geometry").getJSONArray("coordinates")
        assertThat(point.getDouble(0)).isWithin(1e-7).of(home.longitude)
        assertThat(point.getDouble(1)).isWithin(1e-7).of(home.latitude)
    }

    @Test
    fun `a name the driver typed cannot break the GeoJSON`() {
        val awkward = "Mum's \"place\" \\ back\nline\ttab \u0001   done"
        val json = JSONObject(ReminderMapGeoJson.centres(listOf(home.copy(name = awkward))))
        val name = json.getJSONArray("features").getJSONObject(0).getJSONObject("properties").getString("name")
        assertThat(name).isEqualTo(awkward)
    }

    @Test
    fun `no places, or no vehicle position, is an empty collection`() {
        assertThat(JSONObject(ReminderMapGeoJson.circles(emptyList())).getJSONArray("features").length()).isEqualTo(0)
        assertThat(JSONObject(ReminderMapGeoJson.pointOrEmpty(null, 149.0)).getJSONArray("features").length()).isEqualTo(0)
        assertThat(JSONObject(ReminderMapGeoJson.pointOrEmpty(-35.0, 149.0)).getJSONArray("features").length()).isEqualTo(1)
    }

    @Test
    fun `positions are written in the root locale, never with a decimal comma`() {
        val default = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            JSONObject(ReminderMapGeoJson.circle(-35.5, 149.25, 50.0))
        } finally {
            java.util.Locale.setDefault(default)
        }
    }

    // ── Framing ───────────────────────────────────────────────────────────────────────

    @Test
    fun `the frame holds every circle whole`() {
        val far = home.copy(id = 2, latitude = -35.20, longitude = 149.00, radiusMetres = 300)
        val box = ReminderMapFraming.bounds(listOf(home, far))!!
        for (place in listOf(home, far)) {
            ReminderGeometry.circle(place.latitude, place.longitude, place.radiusMetres.toDouble()).forEach { (lat, lon) ->
                assertThat(lat).isAtLeast(box.south - 1e-9)
                assertThat(lat).isAtMost(box.north + 1e-9)
                assertThat(lon).isAtLeast(box.west - 1e-6)
                assertThat(lon).isAtMost(box.east + 1e-6)
            }
        }
    }

    @Test
    fun `a single place still frames as an area, and no places frame nothing`() {
        val box = ReminderMapFraming.bounds(listOf(home))!!
        assertThat(box.north).isGreaterThan(box.south)
        assertThat(box.east).isGreaterThan(box.west)
        assertThat(ReminderMapFraming.bounds(emptyList())).isNull()
    }

    @Test
    fun `a bigger radius zooms out, and the zoom stays in the map's range`() {
        val small = ReminderMapFraming.zoomToShow(25.0, home.latitude)
        val large = ReminderMapFraming.zoomToShow(2_000.0, home.latitude)
        assertThat(small).isGreaterThan(large)
        assertThat(ReminderMapFraming.zoomToShow(100.0, home.latitude)).isWithin(1.0).of(15.8)
        assertThat(ReminderMapFraming.zoomToShow(0.01, home.latitude)).isEqualTo(ReminderMapFraming.MAX_ZOOM)
        assertThat(ReminderMapFraming.zoomToShow(5_000_000.0, home.latitude)).isEqualTo(ReminderMapFraming.MIN_ZOOM)
    }
}
