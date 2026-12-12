package io.github.tunlezah.roadguard.trip

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.tunlezah.roadguard.data.RoadguardDatabase
import io.github.tunlezah.roadguard.data.TripDao
import io.github.tunlezah.roadguard.data.TripEntity
import io.github.tunlezah.roadguard.data.TripState
import io.github.tunlezah.roadguard.location.LocationState
import io.github.tunlezah.roadguard.map.PlaceLookup
import io.github.tunlezah.roadguard.storage.StorageLayout
import io.github.tunlezah.roadguard.storage.StorageManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Opening a trip against pruning empty ones. The start-up salvage now runs while a recording
 * starts, and prunes the trips its refusals leave empty; a trip that has just been inserted has no
 * clip and is not yet marked active, and must not be taken for an empty one in that moment.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TripRepositoryTest {

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: RoadguardDatabase

    /** Says when a second caller asks for the trip lock while it is held. */
    private val contended = CompletableDeferred<Unit>()
    private val realLock = Mutex()
    private val tripLock = object : Mutex by realLock {
        override suspend fun lock(owner: Any?) {
            if (realLock.isLocked) contended.complete(Unit)
            realLock.lock(owner)
        }
    }

    private val places = object : PlaceLookup {
        override val isAvailable: Boolean = false
        override suspend fun resolve(latitude: Double, longitude: Double): PlaceNames? = null
    }

    @Before
    fun setUp() {
        database = RoadguardDatabase.createInMemory(context)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun `a prune started between a trip's insert and its becoming active does not delete it`() = runBlocking {
        val storage = StorageManager(
            context,
            database.segments(),
            database.trips(),
            initialLayout = StorageLayout(context, folder.root),
            tripLock = tripLock,
        )
        val live = database.trips()
        var pruning: Deferred<Int>? = null
        // The prune starts the moment the new trip's row exists, before openOrContinue has marked
        // it active. Opening goes on only once the prune has either finished -- which, without the
        // lock, it does by deleting the trip -- or is waiting for the lock.
        val trips = object : TripDao by live {
            override suspend fun insert(trip: TripEntity): Long {
                val id = live.insert(trip)
                val prune = CoroutineScope(Dispatchers.IO).async { storage.pruneEmptyTrips(listOf(id)) }
                pruning = prune
                select {
                    prune.onAwait {}
                    contended.onAwait {}
                }
                return id
            }
        }
        val repository = TripRepository(trips, database.segments(), storage, places)

        val opened = repository.openOrContinue(startedAtEpochMs = 1_000_000L, location = LocationState())

        assertThat(pruning!!.await()).isEqualTo(0)
        assertThat(storage.activeTripId).isEqualTo(opened.id)
        assertThat(live.byId(opened.id)).isNotNull()
        assertThat(live.byId(opened.id)!!.state).isEqualTo(TripState.Recording.name)
    }

    @Test
    fun `an empty trip that is not being recorded is still pruned`() = runBlocking {
        val storage = StorageManager(
            context,
            database.segments(),
            database.trips(),
            initialLayout = StorageLayout(context, folder.root),
            tripLock = tripLock,
        )
        val repository = TripRepository(database.trips(), database.segments(), storage, places)
        val empty = database.trips().insert(TripEntity(startedAtEpochMs = 1_000L, endedAtEpochMs = 2_000L, state = TripState.Closed.name))

        assertThat(repository.pruneEmpty()).isEqualTo(1)
        assertThat(database.trips().byId(empty)).isNull()
        assertThat(contended.isCompleted).isFalse()
    }
}
