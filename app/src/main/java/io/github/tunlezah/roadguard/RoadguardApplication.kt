package io.github.tunlezah.roadguard

import android.app.Application
import io.github.tunlezah.roadguard.core.RoadguardContainer
import io.github.tunlezah.roadguard.recording.CrashFinalizer

/**
 * Roadguard's application object.
 *
 * Holds the one dependency container and kicks off the start-up work that must happen before the
 * recorder can safely write: reconciling the recording index against the filesystem after whatever
 * happened last time the process ended.
 *
 * Deliberately does *not* start the camera, request permissions or touch the network. A dashcam's
 * application object should be boring: everything expensive is lazy, so opening the app just to look
 * at the map does not spin up the camera probe.
 */
class RoadguardApplication : Application() {

    private val containerHolder = lazy { RoadguardContainer(this) }

    val container: RoadguardContainer by containerHolder

    override fun onCreate() {
        super.onCreate()
        // First, so a crash anywhere later -- start-up included -- still closes the clip being
        // recorded. The provider only looks: a process that is dying must not build the container
        // or the recorder just to find there was nothing to close.
        CrashFinalizer.install {
            if (containerHolder.isInitialized()) container.existingRecordingController else null
        }
        container.onApplicationCreate()
    }
}
