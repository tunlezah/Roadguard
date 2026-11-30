package io.github.tunlezah.roadguard.reminder

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The distances a reminder is decided on. Inside means within the radius with the boundary
 * included; every point a circle is drawn through lies on that boundary.
 */
class ReminderGeometryTest {

    // Parliament House, Canberra.
    private val lat = -35.3082
    private val lon = 149.1244

    @Test
    fun `a known distance comes out right`() {
        // One degree of latitude is about 111.2 km on the mean-radius sphere.
        assertThat(ReminderGeometry.distanceMetres(-35.0, 149.0, -36.0, 149.0)).isWithin(100.0).of(111_195.0)
        assertThat(ReminderGeometry.distanceMetres(lat, lon, lat, lon)).isEqualTo(0.0)
    }

    @Test
    fun `destination lands at the requested distance in every direction`() {
        for (bearing in listOf(0.0, 45.0, 90.0, 135.0, 180.0, 270.0, 333.0)) {
            for (distance in listOf(25.0, 100.0, 2_000.0)) {
                val (toLat, toLon) = ReminderGeometry.destination(lat, lon, bearing, distance)
                assertThat(ReminderGeometry.distanceMetres(lat, lon, toLat, toLon)).isWithin(distance * 1e-6 + 1e-6).of(distance)
            }
        }
    }

    @Test
    fun `due north increases latitude and due east increases longitude`() {
        val (northLat, northLon) = ReminderGeometry.destination(lat, lon, 0.0, 100.0)
        assertThat(northLat).isGreaterThan(lat)
        assertThat(northLon).isWithin(1e-9).of(lon)
        val (eastLat, eastLon) = ReminderGeometry.destination(lat, lon, 90.0, 100.0)
        assertThat(eastLon).isGreaterThan(lon)
        assertThat(eastLat).isWithin(1e-5).of(lat)
    }

    @Test
    fun `a position inside the radius is inside`() {
        val (insideLat, insideLon) = ReminderGeometry.destination(lat, lon, 60.0, 80.0)
        val distance = ReminderGeometry.distanceMetres(lat, lon, insideLat, insideLon)
        assertThat(ReminderGeometry.isInside(distance, 100)).isTrue()
    }

    @Test
    fun `a position outside the radius is outside`() {
        val (outsideLat, outsideLon) = ReminderGeometry.destination(lat, lon, 60.0, 120.0)
        val distance = ReminderGeometry.distanceMetres(lat, lon, outsideLat, outsideLon)
        assertThat(ReminderGeometry.isInside(distance, 100)).isFalse()
    }

    @Test
    fun `a position exactly on the boundary counts as inside, and a millimetre beyond does not`() {
        assertThat(ReminderGeometry.isInside(100.0, 100)).isTrue()
        assertThat(ReminderGeometry.isInside(100.001, 100)).isFalse()
        assertThat(ReminderGeometry.isInside(99.999, 100)).isTrue()
    }

    @Test
    fun `half a metre either side of the boundary, measured on the ground, falls the right way`() {
        val justIn = ReminderGeometry.destination(lat, lon, 0.0, 99.5)
        val justOut = ReminderGeometry.destination(lat, lon, 0.0, 100.5)
        assertThat(ReminderGeometry.isInside(ReminderGeometry.distanceMetres(lat, lon, justIn.first, justIn.second), 100)).isTrue()
        assertThat(ReminderGeometry.isInside(ReminderGeometry.distanceMetres(lat, lon, justOut.first, justOut.second), 100)).isFalse()
    }

    @Test
    fun `a drawn circle is closed and every vertex is on the radius`() {
        val ring = ReminderGeometry.circle(lat, lon, 150.0, segments = 32)
        assertThat(ring).hasSize(33)
        assertThat(ring.first()).isEqualTo(ring.last())
        ring.forEach { (vertexLat, vertexLon) ->
            assertThat(ReminderGeometry.distanceMetres(lat, lon, vertexLat, vertexLon)).isWithin(0.01).of(150.0)
        }
    }

    @Test
    fun `a circle across the antimeridian keeps its longitudes in range`() {
        ReminderGeometry.circle(-16.0, 179.9999, 500.0).forEach { (_, vertexLon) ->
            assertThat(vertexLon).isAtLeast(-180.0)
            assertThat(vertexLon).isAtMost(180.0)
        }
    }
}
