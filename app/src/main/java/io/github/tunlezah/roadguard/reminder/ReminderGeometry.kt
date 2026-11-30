package io.github.tunlezah.roadguard.reminder

import io.github.tunlezah.roadguard.map.PlaceRanking
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Distances on the ground, for deciding whether a parked car is inside a reminder place and for
 * drawing that place's circle on the map.
 *
 * Great-circle arithmetic on a spherical Earth. Its error against the true ellipsoid is a fraction
 * of a percent -- under a metre across the largest radius offered -- which is far below the GPS
 * error the reminder has to live with anyway. The distance itself is [PlaceRanking.distanceKm], the
 * same function the parking detector measures GPS drift with, so the two never disagree about how
 * far apart two fixes are.
 *
 * Pure, so the containment rule -- including the exact boundary -- is unit tested.
 */
object ReminderGeometry {

    /** Mean Earth radius, matching [PlaceRanking]. */
    private const val EARTH_RADIUS_METRES = 6_371_000.0

    fun distanceMetres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
        PlaceRanking.distanceKm(lat1, lon1, lat2, lon2) * 1_000.0

    fun distanceMetres(location: ReminderLocation, latitude: Double, longitude: Double): Double =
        distanceMetres(location.latitude, location.longitude, latitude, longitude)

    /** Inside means within the radius, the boundary included. */
    fun isInside(distanceMetres: Double, radiusMetres: Int): Boolean = distanceMetres <= radiusMetres

    /**
     * The point [distanceMetres] from a start point along an initial [bearingDegrees], clockwise
     * from north. Returned as latitude to longitude.
     */
    fun destination(
        latitude: Double,
        longitude: Double,
        bearingDegrees: Double,
        distanceMetres: Double,
    ): Pair<Double, Double> {
        val angular = distanceMetres / EARTH_RADIUS_METRES
        val bearing = Math.toRadians(bearingDegrees)
        val phi1 = Math.toRadians(latitude)
        val lambda1 = Math.toRadians(longitude)
        val phi2 = asin(sin(phi1) * cos(angular) + cos(phi1) * sin(angular) * cos(bearing))
        val lambda2 = lambda1 + atan2(
            sin(bearing) * sin(angular) * cos(phi1),
            cos(angular) - sin(phi1) * sin(phi2),
        )
        // Normalise to -180..180 so a circle near the antimeridian stays a circle.
        val longitude2 = (Math.toDegrees(lambda2) + 540.0) % 360.0 - 180.0
        return Math.toDegrees(phi2) to longitude2
    }

    /**
     * A closed ring of points [radiusMetres] from the centre, for drawing a place's circle as a
     * GeoJSON polygon. The first point is repeated at the end, as GeoJSON requires. Pairs are
     * latitude to longitude.
     */
    fun circle(
        latitude: Double,
        longitude: Double,
        radiusMetres: Double,
        segments: Int = CIRCLE_SEGMENTS,
    ): List<Pair<Double, Double>> {
        require(segments >= 3) { "a circle needs at least three segments" }
        val ring = (0 until segments).map { index ->
            destination(latitude, longitude, index * 360.0 / segments, radiusMetres)
        }
        return ring + ring.first()
    }

    /** Enough for a circle to look round at any zoom a driver uses, and cheap to redraw per frame. */
    const val CIRCLE_SEGMENTS: Int = 64
}
