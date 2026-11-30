package io.github.tunlezah.roadguard.ui.reminders

import io.github.tunlezah.roadguard.reminder.ReminderGeometry
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import kotlin.math.cos
import kotlin.math.log2

/**
 * Where the reminder maps point their camera. Pure arithmetic, so it is unit tested; the map view
 * itself cannot run on the JVM.
 */
object ReminderMapFraming {

    /** A box on the map, in degrees. */
    data class Box(val south: Double, val west: Double, val north: Double, val east: Double)

    const val MIN_ZOOM = 3.0
    const val MAX_ZOOM = 18.0

    /** A whole-of-Australia view, for when there is nothing better to centre on. */
    const val FALLBACK_LATITUDE = -25.6
    const val FALLBACK_LONGITUDE = 134.4
    const val FALLBACK_ZOOM = 3.5

    /** Close enough to place a pin on a driveway, far enough to see the street it is on. */
    const val PICKING_ZOOM = 16.5

    /**
     * The box that holds every place's whole circle, or null when there are no places. Each circle
     * contributes its four compass points, so the box is never a single point -- which MapLibre's
     * bounds builder cannot frame.
     */
    fun bounds(places: List<ReminderLocation>): Box? {
        if (places.isEmpty()) return null
        var south = Double.POSITIVE_INFINITY
        var west = Double.POSITIVE_INFINITY
        var north = Double.NEGATIVE_INFINITY
        var east = Double.NEGATIVE_INFINITY
        for (place in places) {
            for (bearing in listOf(0.0, 90.0, 180.0, 270.0)) {
                val (latitude, longitude) = ReminderGeometry.destination(
                    place.latitude,
                    place.longitude,
                    bearing,
                    place.radiusMetres.toDouble(),
                )
                south = minOf(south, latitude)
                north = maxOf(north, latitude)
                west = minOf(west, longitude)
                east = maxOf(east, longitude)
            }
        }
        return Box(south, west, north, east)
    }

    /**
     * The zoom at which a circle of [radiusMetres] at [latitude] spans about half of a view
     * [viewDp] wide -- enough to see the circle and what is around it.
     *
     * MapLibre's tiles are 512 logical pixels at zoom 0, so a logical pixel covers
     * `circumference * cos(latitude) / (512 * 2^zoom)` metres.
     */
    fun zoomToShow(radiusMetres: Double, latitude: Double, viewDp: Double = 360.0): Double {
        val metresPerDp = radiusMetres * 2 / (viewDp * 0.5)
        val zoom = log2(EARTH_CIRCUMFERENCE_METRES * cos(Math.toRadians(latitude)) / (TILE_DP * metresPerDp))
        return zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
    }

    private const val EARTH_CIRCUMFERENCE_METRES = 40_075_016.686
    private const val TILE_DP = 512.0
}
