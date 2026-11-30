package io.github.tunlezah.roadguard.reminder

import io.github.tunlezah.roadguard.data.ReminderLocationDao
import io.github.tunlezah.roadguard.data.ReminderLocationEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The places where a location reminder plays, kept in Roadguard's on-device database.
 *
 * The single write path: every place is checked by [ReminderLocations.normalised] before it is
 * stored, so the reminder logic can trust what it reads -- a radius outside the offered range, a
 * blank name or a position off the globe never reaches the disk. Room writes each change in its own
 * transaction, so a place is either saved or not, never half-saved, and [locations] re-emits after
 * every committed change, which is how a place deleted or disabled while parked stops its reminder
 * at once.
 */
class ReminderLocationRepository(private val dao: ReminderLocationDao) {

    /** Every place, enabled or not, alphabetically. */
    val locations: Flow<List<ReminderLocation>> = dao.observeAll().map { rows -> rows.map { it.toLocation() } }

    suspend fun all(): List<ReminderLocation> = dao.all().map { it.toLocation() }

    suspend fun byId(id: Long): ReminderLocation? = dao.byId(id)?.toLocation()

    /**
     * Adds a new place ([ReminderLocation.id] of 0) or replaces an existing one.
     *
     * @return the place's id.
     * @throws IllegalArgumentException when the place is invalid; see [ReminderLocations.problems].
     * @throws NoSuchElementException when updating a place that has been deleted meanwhile, rather
     *   than quietly bringing it back.
     */
    suspend fun save(location: ReminderLocation): Long {
        val valid = ReminderLocations.normalised(location)
        if (valid.id == 0L) return dao.insert(valid.toEntity())
        if (dao.update(valid.toEntity()) == 0) throw NoSuchElementException("no reminder location ${valid.id}")
        return valid.id
    }

    /** @return false when there was no such place. */
    suspend fun setEnabled(id: Long, enabled: Boolean): Boolean = dao.setEnabled(id, enabled) > 0

    /** @return false when there was no such place. */
    suspend fun delete(id: Long): Boolean = dao.delete(id) > 0

    private fun ReminderLocationEntity.toLocation() = ReminderLocation(
        id = id,
        name = name,
        latitude = latitude,
        longitude = longitude,
        radiusMetres = radiusMetres,
        enabled = enabled,
    )

    private fun ReminderLocation.toEntity() = ReminderLocationEntity(
        id = id,
        name = name,
        latitude = latitude,
        longitude = longitude,
        radiusMetres = radiusMetres,
        enabled = enabled,
    )
}
