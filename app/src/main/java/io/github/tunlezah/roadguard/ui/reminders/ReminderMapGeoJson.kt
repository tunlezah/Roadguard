package io.github.tunlezah.roadguard.ui.reminders

import io.github.tunlezah.roadguard.reminder.ReminderGeometry
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import java.util.Locale

/**
 * The GeoJSON the reminder maps draw: each place's circle, and its centre with its name.
 *
 * Built as text rather than through MapLibre's object model so that it is pure and unit tested --
 * MapLibre's native library does not load on the JVM -- and so that a place's name, which the
 * driver typed, is escaped by one tested function rather than trusted.
 */
object ReminderMapGeoJson {

    /** Property on each feature: "true" when the place is enabled. Styled by the map layers. */
    const val PROPERTY_ENABLED = "enabled"

    /** Property on each centre: the place's name, drawn as its label. */
    const val PROPERTY_NAME = "name"

    /** Every place's circle, as polygons. */
    fun circles(places: List<ReminderLocation>): String = featureCollection(
        places.map { place ->
            feature(
                geometry = polygon(place.latitude, place.longitude, place.radiusMetres.toDouble()),
                properties = mapOf(PROPERTY_ENABLED to place.enabled.toString(), PROPERTY_NAME to place.name),
            )
        },
    )

    /** Every place's centre, as points carrying the name. */
    fun centres(places: List<ReminderLocation>): String = featureCollection(
        places.map { place ->
            feature(
                geometry = point(place.latitude, place.longitude),
                properties = mapOf(PROPERTY_ENABLED to place.enabled.toString(), PROPERTY_NAME to place.name),
            )
        },
    )

    /** One circle, for the place being chosen. */
    fun circle(latitude: Double, longitude: Double, radiusMetres: Double): String = featureCollection(
        listOf(feature(polygon(latitude, longitude, radiusMetres), emptyMap())),
    )

    /** A point, or an empty collection when there is none. */
    fun pointOrEmpty(latitude: Double?, longitude: Double?): String =
        if (latitude == null || longitude == null) {
            featureCollection(emptyList())
        } else {
            featureCollection(listOf(feature(point(latitude, longitude), emptyMap())))
        }

    /** A JSON string literal, escaped per RFC 8259. */
    fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (character in value) {
            when {
                character == '"' -> append("\\\"")
                character == '\\' -> append("\\\\")
                character == '\n' -> append("\\n")
                character == '\r' -> append("\\r")
                character == '\t' -> append("\\t")
                character < ' ' || character == ' ' || character == ' ' ->
                    append(String.format(Locale.ROOT, "\\u%04x", character.code))
                else -> append(character)
            }
        }
        append('"')
    }

    private fun featureCollection(features: List<String>): String =
        """{"type":"FeatureCollection","features":[${features.joinToString(",")}]}"""

    private fun feature(geometry: String, properties: Map<String, String>): String {
        val props = properties.entries.joinToString(",") { (key, value) -> "${jsonString(key)}:${jsonString(value)}" }
        return """{"type":"Feature","geometry":$geometry,"properties":{$props}}"""
    }

    private fun point(latitude: Double, longitude: Double): String =
        """{"type":"Point","coordinates":${position(latitude, longitude)}}"""

    private fun polygon(latitude: Double, longitude: Double, radiusMetres: Double): String {
        val ring = ReminderGeometry.circle(latitude, longitude, radiusMetres)
            .joinToString(",") { (lat, lon) -> position(lat, lon) }
        return """{"type":"Polygon","coordinates":[[$ring]]}"""
    }

    /** GeoJSON is longitude first. Seven decimals is about a centimetre: plenty, and compact. */
    private fun position(latitude: Double, longitude: Double): String =
        String.format(Locale.ROOT, "[%.7f,%.7f]", longitude, latitude)
}
