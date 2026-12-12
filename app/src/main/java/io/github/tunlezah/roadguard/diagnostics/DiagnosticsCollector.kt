package io.github.tunlezah.roadguard.diagnostics

import android.content.Context
import android.os.Build
import android.os.SystemClock
import io.github.tunlezah.roadguard.camera.CameraOrientationTracker
import io.github.tunlezah.roadguard.capability.CameraCapability
import io.github.tunlezah.roadguard.data.EventDao
import io.github.tunlezah.roadguard.data.SegmentDao
import io.github.tunlezah.roadguard.event.EventSensorSource
import io.github.tunlezah.roadguard.location.LocationEngine
import io.github.tunlezah.roadguard.map.MapInstallState
import io.github.tunlezah.roadguard.map.MapRepository
import io.github.tunlezah.roadguard.power.PowerMonitor
import io.github.tunlezah.roadguard.recording.BackgroundHealthFacts
import io.github.tunlezah.roadguard.recording.RecorderStatus
import io.github.tunlezah.roadguard.recording.RecordingController
import io.github.tunlezah.roadguard.reminder.LocationReminderMonitor
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import io.github.tunlezah.roadguard.reminder.ReminderStatus
import io.github.tunlezah.roadguard.settings.Settings
import io.github.tunlezah.roadguard.storage.StorageManager
import io.github.tunlezah.roadguard.storage.Mp4Inspector
import io.github.tunlezah.roadguard.storage.ReconcileReport
import io.github.tunlezah.roadguard.storage.StorageState
import io.github.tunlezah.roadguard.thermal.ThermalPlan
import io.github.tunlezah.roadguard.thermal.ThermalSignalSource
import io.github.tunlezah.roadguard.thermal.ThermalSource
import io.github.tunlezah.roadguard.weather.WeatherRepository
import io.github.tunlezah.roadguard.weather.WeatherState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds the diagnostics report.
 *
 * This screen exists because Roadguard's device profiles are honest about being unvalidated: the
 * only way they improve is if real users on real hardware can see, and export, exactly what the
 * app probed and measured. So the report is deliberately complete on the technical facts and
 * deliberately empty of anything personal.
 */
class DiagnosticsCollector(
    private val context: Context,
    private val recordingController: RecordingController,
    private val storageManager: StorageManager,
    private val locationEngine: LocationEngine,
    private val powerMonitor: PowerMonitor,
    private val sensorSource: EventSensorSource,
    private val thermalSource: () -> ThermalSource,
    private val mapRepository: MapRepository,
    private val weatherRepository: WeatherRepository,
    private val segments: SegmentDao,
    private val events: EventDao,
    private val reconcileReport: () -> ReconcileReport?,
    private val reconcileAtEpochMs: () -> Long?,
    private val settings: () -> Settings = { Settings() },
    private val locationReminders: LocationReminderMonitor? = null,
    private val reminderPlaces: suspend () -> List<ReminderLocation> = { emptyList() },
) {

    suspend fun collect(): DiagnosticsSnapshot = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        DiagnosticsSnapshot(
            generatedAtEpochMs = now,
            sections = listOfNotNull(
                appSection(),
                deviceSection(),
                cameraSection(),
                recordingSection(),
                backgroundSection(),
                parkingSection(),
                locationRemindersSection(),
                thermalSection(),
                storageSection(),
                reconciliationSection(),
                locationSection(),
                sensorSection(),
                mapSection(),
                weatherSection(),
                libraryFactsSection(),
            ),
        )
    }

    /** Writes the report to Roadguard's diagnostics directory and returns the file. */
    suspend fun export(): File = withContext(Dispatchers.IO) {
        val snapshot = collect()
        val name = "roadguard-diagnostics-${FILE_STAMP.format(Date(snapshot.generatedAtEpochMs))}.txt"
        val file = File(storageManager.layout.diagnostics, name)
        file.parentFile?.mkdirs()
        file.writeText(snapshot.toPlainText())
        file
    }

    private fun appSection() = DiagnosticsSection(
        "Roadguard",
        listOf(
            DiagnosticsEntry("Version", "${io.github.tunlezah.roadguard.BuildConfig.VERSION_NAME} (${io.github.tunlezah.roadguard.BuildConfig.VERSION_CODE})"),
            DiagnosticsEntry("Build type", io.github.tunlezah.roadguard.BuildConfig.BUILD_TYPE),
            DiagnosticsEntry("Application id", io.github.tunlezah.roadguard.BuildConfig.APPLICATION_ID),
        ),
    )

    private fun deviceSection(): DiagnosticsSection {
        val capabilities = recordingController.capabilities.value
        val tier = recordingController.tier.value
        return DiagnosticsSection(
            "Device",
            buildList {
                add(DiagnosticsEntry("Model", "${Build.MANUFACTURER} ${Build.MODEL}"))
                add(DiagnosticsEntry("Device", Build.DEVICE ?: "unknown"))
                add(DiagnosticsEntry("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"))
                add(
                    DiagnosticsEntry(
                        "SoC",
                        capabilities?.socModel?.let { model ->
                            listOfNotNull(capabilities.socManufacturer, model).joinToString(" ")
                        } ?: "not reported",
                        if (capabilities?.socModel == null) Provenance.Unavailable else Provenance.PlatformReported,
                    ),
                )
                add(DiagnosticsEntry("CPU cores", "${capabilities?.cpuCoreCount ?: "?"}"))
                add(
                    DiagnosticsEntry(
                        "CPU maximum clock",
                        capabilities?.maxCpuFrequencyGHz?.let { "%.2f GHz".format(it) } ?: "not readable",
                        if (capabilities?.maxCpuFrequencyGHz == null) {
                            Provenance.Unavailable
                        } else {
                            Provenance.PlatformReported
                        },
                    ),
                )
                add(
                    DiagnosticsEntry(
                        "RAM",
                        capabilities?.let { "%.1f GiB total, %.1f GiB available".format(gib(it.totalRamBytes), gib(it.availableRamBytes)) }
                            ?: "unknown",
                    ),
                )
                add(DiagnosticsEntry("Low-RAM device", yesNo(capabilities?.isLowRamDevice)))
                add(
                    DiagnosticsEntry(
                        "CPU probe",
                        capabilities?.cpuProbeScore?.let { "%.0f units/ms".format(it) } ?: "not run",
                        if (capabilities?.cpuProbeScore == null) Provenance.Unavailable else Provenance.Measured,
                    ),
                )
                add(
                    DiagnosticsEntry(
                        "Device tier",
                        tier?.let { "${it.tier.label} (${it.points} points)" } ?: "not assessed",
                        Provenance.Inferred,
                    ),
                )
                tier?.reasons?.forEachIndexed { index, reason ->
                    add(DiagnosticsEntry("  Reason ${index + 1}", reason, Provenance.Inferred))
                }
                capabilities?.display?.let { display ->
                    add(
                        DiagnosticsEntry(
                            "Display",
                            "${display.widthPx}x${display.heightPx} at ${display.densityDpi} dpi, " +
                                "%.0f Hz%s".format(display.refreshRateHz, if (display.isHdrCapable) ", HDR" else ""),
                        ),
                    )
                }
            },
        )
    }

    private fun cameraSection(): DiagnosticsSection {
        val capabilities = recordingController.capabilities.value
        val cameras = capabilities?.cameras.orEmpty()
        return DiagnosticsSection(
            "Cameras",
            buildList {
                if (cameras.isEmpty()) {
                    add(DiagnosticsEntry("Cameras", "not probed yet", Provenance.Unavailable))
                }
                cameras.forEach { camera -> addAll(describe(camera)) }
                add(
                    DiagnosticsEntry(
                        "Concurrent camera pairs",
                        capabilities?.concurrentCameraPairs
                            ?.takeIf { it.isNotEmpty() }
                            ?.joinToString { "${it.first}+${it.second}" }
                            ?: "none reported",
                    ),
                )
                capabilities?.encoders?.forEach { encoder ->
                    add(
                        DiagnosticsEntry(
                            "Encoder ${encoder.name}",
                            buildString {
                                append(encoder.mimeType)
                                append(if (encoder.hardwareAccelerated) ", hardware" else ", software")
                                encoder.maxWidth?.let { width ->
                                    encoder.maxHeight?.let { height -> append(", up to ${width}x$height") }
                                }
                                encoder.maxInstances?.let { append(", $it instance(s)") }
                            },
                        ),
                    )
                }
            },
        )
    }

    private fun describe(camera: CameraCapability): List<DiagnosticsEntry> = listOf(
        DiagnosticsEntry(
            "Camera ${camera.cameraId} (${camera.lensFacing.name})",
            "hardware level ${camera.hardwareLevel.name}" +
                (camera.primaryFocalLengthMm?.let { ", %.1f mm".format(it) } ?: ""),
        ),
        DiagnosticsEntry(
            "  Recording qualities",
            camera.supportedQualities.takeIf { it.isNotEmpty() }?.joinToString() ?: "none reported",
        ),
        DiagnosticsEntry(
            "  Frame rates",
            camera.supportedFrameRateRanges.takeIf { it.isNotEmpty() }
                ?.joinToString { "${it.first}-${it.last}" }
                ?: "none reported",
        ),
        DiagnosticsEntry("  Stabilisation", yesNo(camera.supportsVideoStabilisation)),
        DiagnosticsEntry("  Dynamic ranges", camera.supportedDynamicRanges.joinToString()),
    )

    private fun recordingSection(): DiagnosticsSection {
        val state = recordingController.state.value
        val profile = state.profile
        return DiagnosticsSection(
            "Recording",
            buildList {
                add(DiagnosticsEntry("Status", state.status.label))
                add(DiagnosticsEntry("Selected profile", profile?.label ?: "none"))
                add(
                    DiagnosticsEntry(
                        "Resolution",
                        profile?.resolution?.toString() ?: profile?.cameraXQuality ?: "unknown",
                    ),
                )
                add(DiagnosticsEntry("Frame rate", profile?.let { "${it.frameRate} fps" } ?: "unknown"))
                add(
                    DiagnosticsEntry(
                        "Codec",
                        profile?.codecMimeType ?: "unknown",
                        Provenance.Inferred,
                    ),
                )
                add(
                    DiagnosticsEntry(
                        "Bitrate",
                        profile?.targetBitrateBps
                            ?.takeIf { it > 0 }
                            ?.let { "%.1f Mbps (set by Roadguard)".format(it / 1_000_000f) }
                            ?: "chosen by the device",
                    ),
                )
                add(DiagnosticsEntry("Overlay burn-in", yesNo(profile?.burnInOverlays)))
                add(DiagnosticsEntry("Stabilisation", yesNo(profile?.stabilisation)))
                add(DiagnosticsEntry("Dual camera", yesNo(profile?.dualCamera)))
                add(DiagnosticsEntry("Microphone", yesNo(state.audioEnabled)))
                add(
                    DiagnosticsEntry(
                        "Target rotation",
                        CameraOrientationTracker.describe(recordingController.surfaceRotation.value),
                        Provenance.Inferred,
                    ),
                )
                add(
                    DiagnosticsEntry(
                        "Session",
                        "${state.sessionSegmentCount} segment(s), ${state.sessionDurationMs / 1000} s",
                        Provenance.Measured,
                    ),
                )
                profile?.rationale?.forEachIndexed { index, reason ->
                    add(DiagnosticsEntry("  Why ${index + 1}", reason, Provenance.Inferred))
                }
                state.lastErrorMessage?.let {
                    add(DiagnosticsEntry("Last error", it, severity = EntrySeverity.Error))
                }
            },
        )
    }

    /**
     * What Android lets Roadguard do off screen. The likeliest explanation for a drive with a hole
     * in it, so it is shown whether or not anything is wrong. Yes/no facts only: nothing personal.
     */
    private fun backgroundSection(): DiagnosticsSection = DiagnosticsSection(
        "Running in the background",
        backgroundEntries(BackgroundHealthFacts.read(context)),
    )

    /**
     * Why the recording has or has not paused for parking. Every threshold behind it is reasoned,
     * not measured, so the live evidence is what makes them tunable on a real phone.
     */
    private fun parkingSection(): DiagnosticsSection {
        val settings = settings()
        val parking = recordingController.parking.value
        val state = recordingController.state.value
        val now = SystemClock.elapsedRealtime()
        return DiagnosticsSection(
            "Parking",
            buildList {
                add(
                    DiagnosticsEntry(
                        "Pause when parked",
                        if (settings.pauseWhenParked) {
                            "after ${settings.parkAfterMinutes} min still, then watches for " +
                                "${settings.parkedWatchMinutes} min"
                        } else {
                            "off"
                        },
                    ),
                )
                val needsData = settings.pauseWhenParked && state.isSessionActive
                add(
                    DiagnosticsEntry(
                        "Motion data",
                        when {
                            parking.observing && parking.watching -> "arriving (low-power watch)"
                            parking.observing -> "arriving"
                            else -> "none - without it the vehicle is never judged to be still"
                        },
                        Provenance.Measured,
                        if (parking.observing || !needsData) EntrySeverity.Normal else EntrySeverity.Warning,
                    ),
                )
                parking.vibration?.let {
                    add(DiagnosticsEntry("Vibration", String.format(Locale.ROOT, "%.3f m/s²", it), Provenance.Measured))
                }
                if (state.isRecording || state.status == RecorderStatus.Recovering) {
                    add(DiagnosticsEntry("Still for", formatElapsed(parking.stillForMs), Provenance.Measured))
                }
                parking.lastMovement?.let {
                    add(
                        DiagnosticsEntry(
                            "Last movement",
                            "${it.describe()}, ${formatElapsed(now - it.atMs)} ago",
                            Provenance.Measured,
                        ),
                    )
                }
                parking.parkedForMs?.let { add(DiagnosticsEntry("Parked for", formatElapsed(it), Provenance.Measured)) }
                add(
                    DiagnosticsEntry(
                        "Thresholds",
                        "reasoned starting points, not yet measured in a car",
                        Provenance.Inferred,
                    ),
                )
            },
        )
    }

    private fun thermalSection(): DiagnosticsSection {
        val source = thermalSource()
        val reading = source.reading.value
        val simulated = ThermalSignalSource.Simulated in reading.sources
        val provenance = if (simulated) Provenance.Simulated else Provenance.PlatformReported
        return DiagnosticsSection(
            "Temperature",
            listOf(
                DiagnosticsEntry("Level", recordingController.state.value.thermalLevel.label, Provenance.Inferred),
                DiagnosticsEntry(
                    "Thermal status",
                    reading.status?.toString() ?: "not reported",
                    if (reading.status == null) Provenance.Unavailable else provenance,
                ),
                DiagnosticsEntry(
                    "Thermal headroom",
                    reading.headroom?.let { "%.2f".format(it) } ?: "not reported",
                    if (reading.headroom == null) Provenance.Unavailable else provenance,
                ),
                DiagnosticsEntry(
                    "Battery temperature",
                    reading.batteryTemperatureC?.let { "%.1f C".format(it) } ?: "not reported",
                    if (reading.batteryTemperatureC == null) Provenance.Unavailable else provenance,
                ),
                DiagnosticsEntry("Signals available", source.describeCapability, Provenance.PlatformReported),
                DiagnosticsEntry(
                    "Active plan",
                    describeActivePlan(recordingController.thermalPlan.value),
                    Provenance.Inferred,
                ),
            ),
        )
    }

    private suspend fun storageSection(): DiagnosticsSection {
        val assessment = storageManager.assessment.value
        return DiagnosticsSection(
            "Storage",
            buildList {
                add(DiagnosticsEntry("Volume", if (storageManager.layout.isRemovable) "removable" else "internal"))
                if (assessment == null) {
                    add(DiagnosticsEntry("Assessment", "not computed yet", Provenance.Unavailable))
                } else {
                    add(
                        DiagnosticsEntry(
                            "State",
                            assessment.state.name,
                            severity = when (assessment.state) {
                                StorageState.Ok -> EntrySeverity.Normal
                                StorageState.Warning -> EntrySeverity.Warning
                                StorageState.Critical -> EntrySeverity.Error
                            },
                        ),
                    )
                    add(DiagnosticsEntry("Loop used", mib(assessment.loopUsedBytes), Provenance.Indexed))
                    add(DiagnosticsEntry("Loop budget", mib(assessment.effectiveBudgetBytes), Provenance.Inferred))
                    add(DiagnosticsEntry("Requested budget", mib(assessment.requestedBudgetBytes)))
                    add(DiagnosticsEntry("Protected footage", mib(assessment.protectedBytes), Provenance.Indexed))
                    add(DiagnosticsEntry("Map data", mib(assessment.mapBytes), Provenance.Measured))
                    add(DiagnosticsEntry("Free space", mib(assessment.freeBytes), Provenance.PlatformReported))
                    add(DiagnosticsEntry("Reserve kept free", mib(assessment.reserveBytes), Provenance.Inferred))
                    add(
                        DiagnosticsEntry(
                            "Measured bitrate",
                            assessment.measuredBytesPerSecond
                                .takeIf { it > 0 }
                                ?.let { "%.2f Mbps".format(it * 8 / 1_000_000) }
                                ?: "no samples yet",
                            if (assessment.measuredBytesPerSecond > 0) Provenance.Measured else Provenance.Unavailable,
                        ),
                    )
                    add(
                        DiagnosticsEntry(
                            "Loop coverage",
                            assessment.loopCoverageSeconds?.let { formatDuration(it) } ?: "unknown",
                            Provenance.Inferred,
                        ),
                    )
                }
                add(DiagnosticsEntry("Recordings folder", storageManager.layout.recordings.absolutePath))
                val onDisk = storageManager.layout.recordings
                    .listFiles { file -> file.isFile && file.name.endsWith(".mp4", ignoreCase = true) }
                    ?.toList().orEmpty()
                val onDiskBytes = onDisk.sumOf { it.length() }
                add(
                    DiagnosticsEntry(
                        "Recordings on disk",
                        "${onDisk.size} file(s), ${mib(onDiskBytes)}",
                        Provenance.Measured,
                    ),
                )
                // Reconcile the disk against the index, because these are the two figures that are
                // read as "what is on the phone" and the two that can legitimately differ. The
                // index counts finished clips; a clip being written, or one not yet re-indexed
                // after a crash, is bytes on the disk that the index does not yet carry. Showing
                // both, and the gap between them, is what turns an apparent contradiction into a
                // number with an explanation.
                val indexedBytes = segments.loopBytes() + segments.protectedBytes()
                add(DiagnosticsEntry("Indexed clip bytes", mib(indexedBytes), Provenance.Indexed))
                add(
                    DiagnosticsEntry(
                        "On disk not yet indexed",
                        mib((onDiskBytes - indexedBytes).coerceAtLeast(0L)),
                        Provenance.Measured,
                    ),
                )
                add(DiagnosticsEntry("Segments indexed", "${segments.count()}", Provenance.Measured))
                // The gallery is built from index rows, never from the folder, so a file with no
                // row is footage the user cannot see. One such file is normal while recording
                // (the clip being written); more than that is the figure to explain.
                val indexedNames = segments.allFileNames().toHashSet()
                val unindexed = onDisk.count { it.name !in indexedNames }
                add(
                    DiagnosticsEntry(
                        "Files on disk without an index row",
                        "$unindexed",
                        Provenance.Measured,
                        if (unindexed > 1) EntrySeverity.Warning else EntrySeverity.Normal,
                    ),
                )
                add(
                    DiagnosticsEntry(
                        "Incomplete rows",
                        "${segments.incomplete().size}",
                        Provenance.Indexed,
                    ),
                )
                add(DiagnosticsEntry("Events recorded", "${events.count()}", Provenance.Measured))
                // Listed through the storage manager, so the timestamp markers quarantine keeps
                // beside some files are not counted as clips, and each time shown is the time the
                // file has been held since -- the one its two weeks run from.
                val quarantineFiles = storageManager.quarantinedFiles().sortedByDescending { it.modifiedEpochMs }
                val quarantineDir = storageManager.layout.quarantine
                add(
                    DiagnosticsEntry(
                        "Quarantined files",
                        "${quarantineFiles.size}",
                        Provenance.Measured,
                        if (quarantineFiles.isNotEmpty()) EntrySeverity.Warning else EntrySeverity.Normal,
                    ),
                )
                // Each quarantined clip is described by its live verdict, size and time -- not its
                // name -- so the report stays free of file names while still saying, per clip,
                // *why* it could not be played. "truncated: N bytes of video with no index" is the
                // signature of a recording that was writing fine and was then killed mid-clip.
                quarantineFiles.take(QUARANTINE_LISTING_LIMIT).forEachIndexed { index, file ->
                    add(
                        DiagnosticsEntry(
                            "  Clip ${index + 1}",
                            "${Mp4Inspector.inspect(File(quarantineDir, file.name)).summary}, ${mib(file.sizeBytes)}, " +
                                READABLE_STAMP.format(Date(file.modifiedEpochMs)),
                            Provenance.Measured,
                            EntrySeverity.Warning,
                        ),
                    )
                }
                if (quarantineFiles.size > QUARANTINE_LISTING_LIMIT) {
                    add(DiagnosticsEntry("  and more", "${quarantineFiles.size - QUARANTINE_LISTING_LIMIT} further clip(s)", Provenance.Measured))
                }
            },
        )
    }

    /**
     * What the last start-up reconciliation did.
     *
     * The first thing to read when footage seems to be missing: it says whether the last start
     * recovered clips, re-indexed files found on disk, or -- the case that matters most --
     * quarantined or dropped anything. An empty recordings folder with nothing quarantined and
     * nothing dropped means nothing was ever written; a pile of quarantined clips means they
     * were written and could not be validated. Those are very different faults.
     */
    private fun reconciliationSection(): DiagnosticsSection {
        val report = reconcileReport()
        val at = reconcileAtEpochMs()
        return DiagnosticsSection(
            "Startup reconciliation",
            buildList {
                if (report == null) {
                    add(DiagnosticsEntry("Last run", "not run yet this session", Provenance.Unavailable))
                    return@buildList
                }
                add(
                    DiagnosticsEntry(
                        "Last run",
                        at?.let { READABLE_STAMP.format(Date(it)) } ?: "unknown",
                        Provenance.Measured,
                    ),
                )
                add(DiagnosticsEntry("Summary", report.summary(), Provenance.Measured))
                add(DiagnosticsEntry("Clips recovered", "${report.repairedIncomplete}", Provenance.Measured))
                add(DiagnosticsEntry("Files re-indexed from disk", "${report.adoptedFiles}", Provenance.Measured))
                add(DiagnosticsEntry("Re-protected from sidecar", "${report.reprotected}", Provenance.Measured))
                add(
                    DiagnosticsEntry(
                        "Quarantined this start",
                        "${report.quarantined}",
                        Provenance.Measured,
                        if (report.quarantined > 0) EntrySeverity.Warning else EntrySeverity.Normal,
                    ),
                )
                add(
                    DiagnosticsEntry(
                        "Index rows dropped",
                        "${report.droppedRows}",
                        Provenance.Measured,
                        if (report.droppedRows > 0) EntrySeverity.Warning else EntrySeverity.Normal,
                    ),
                )
                add(
                    DiagnosticsEntry(
                        "Missing files kept in the index",
                        "${report.keptMissing}",
                        Provenance.Measured,
                        if (report.keptMissing > 0) EntrySeverity.Warning else EntrySeverity.Normal,
                    ),
                )
                add(DiagnosticsEntry("Interrupted events closed", "${report.closedEvents}", Provenance.Measured))
                add(
                    DiagnosticsEntry(
                        "Clips recovered from a missing trip",
                        "${report.orphansRehomed}",
                        Provenance.Measured,
                        if (report.orphansRehomed > 0) EntrySeverity.Warning else EntrySeverity.Normal,
                    ),
                )
                add(DiagnosticsEntry("Clips grouped into trips", "${report.tripsAssembled}", Provenance.Measured))
                add(DiagnosticsEntry("Interrupted trips closed", "${report.tripsClosed}", Provenance.Measured))
                add(DiagnosticsEntry("Empty trips removed", "${report.tripsPruned}", Provenance.Measured))
                add(DiagnosticsEntry("Orphan tracks deleted", "${report.tracksDeleted}", Provenance.Measured))
            },
        )
    }

    private fun locationSection(): DiagnosticsSection {
        val state = locationEngine.state.value
        return DiagnosticsSection(
            "Location",
            listOf(
                DiagnosticsEntry("Permission", yesNo(state.permissionGranted)),
                DiagnosticsEntry("Provider enabled", yesNo(state.providerEnabled)),
                DiagnosticsEntry("Fix quality", state.quality.label, Provenance.Inferred),
                DiagnosticsEntry(
                    "Accuracy",
                    state.accuracyMetres?.let { "%.0f m".format(it) } ?: "no fix",
                    if (state.accuracyMetres == null) Provenance.Unavailable else Provenance.PlatformReported,
                ),
                DiagnosticsEntry("Satellites", "${state.satellitesUsed} used of ${state.satellitesVisible} visible"),
                DiagnosticsEntry(
                    "Speed",
                    state.speedMetresPerSecond?.let { "%.1f km/h".format(it * 3.6f) } ?: "unknown",
                    Provenance.Inferred,
                ),
                DiagnosticsEntry(
                    "Fix age",
                    state.ageMillis?.let { "${it / 1000} s" } ?: "no fix",
                    if (state.ageMillis == null) Provenance.Unavailable else Provenance.Measured,
                ),
                DiagnosticsEntry("Mock location", yesNo(state.isMock)),
                // Coordinates are deliberately omitted from the report; only a coarse indication
                // of whether a position exists is useful for diagnosis.
                DiagnosticsEntry("Position available", yesNo(state.hasPosition), Provenance.Inferred),
            ),
        )
    }

    private fun sensorSection(): DiagnosticsSection {
        val availability = sensorSource.available.value
        return DiagnosticsSection(
            "Motion sensors",
            listOf(
                DiagnosticsEntry("Sensors", availability.describe()),
                DiagnosticsEntry(
                    "Event detection",
                    if (availability.canDetectEvents) "available" else "unavailable",
                    Provenance.Inferred,
                    if (availability.canDetectEvents) EntrySeverity.Normal else EntrySeverity.Warning,
                ),
                DiagnosticsEntry(
                    "Gyroscope",
                    if (availability.gyroscope) {
                        "present"
                    } else {
                        "absent - impact detection runs accelerometer-only and is slightly less confident"
                    },
                    Provenance.PlatformReported,
                    if (availability.gyroscope) EntrySeverity.Normal else EntrySeverity.Warning,
                ),
            ),
        )
    }

    private fun mapSection(): DiagnosticsSection {
        val install = mapRepository.installState.value
        return DiagnosticsSection(
            "Offline map",
            listOf(
                DiagnosticsEntry(
                    "State",
                    when (install) {
                        is MapInstallState.Installed -> "installed, ${mib(install.sizeBytes)}"
                        is MapInstallState.Downloading -> "downloading ${install.fraction?.let { "%.0f%%".format(it * 100) } ?: "..."}"
                        is MapInstallState.Paused -> "paused at ${mib(install.bytesDownloaded)}"
                        is MapInstallState.Verifying -> "verifying"
                        is MapInstallState.Failed -> install.reason.message
                        MapInstallState.NotInstalled -> "not installed"
                    },
                    severity = if (install is MapInstallState.Failed) EntrySeverity.Warning else EntrySeverity.Normal,
                ),
                DiagnosticsEntry("Selected package", mapRepository.selectedPackage?.displayName ?: "none"),
                DiagnosticsEntry(
                    "Installed maps",
                    mapRepository.installed.value
                        .joinToString { "${it.pack.displayName} (zoom ${it.maxZoom}, ${mib(it.sizeBytes)})" }
                        .ifEmpty { "none" },
                    Provenance.Measured,
                ),
                DiagnosticsEntry("Map in use", mapRepository.activeMap.value?.pack?.displayName ?: "none"),
                DiagnosticsEntry(
                    "Data attribution",
                    mapRepository.installed.value.map { it.pack.attribution }.distinct().joinToString().ifEmpty { "n/a" },
                ),
                DiagnosticsEntry("Map storage", mib(storageManager.mapBytes()), Provenance.Measured),
                DiagnosticsEntry(
                    "Render budget",
                    recordingController.thermalPlan.value.mapRenderBudget.label,
                    Provenance.Inferred,
                ),
            ),
        )
    }

    private fun weatherSection(): DiagnosticsSection {
        val state = weatherRepository.state.value
        return DiagnosticsSection(
            "Weather",
            listOf(
                DiagnosticsEntry("Source", weatherRepository.sourceName),
                DiagnosticsEntry(
                    "State",
                    when (state) {
                        is WeatherState.Available -> "available, updated ${state.snapshot.fetchedAtEpochMs.let { (System.currentTimeMillis() - it) / 60000 }} min ago"
                        WeatherState.Loading -> "loading"
                        is WeatherState.Unavailable -> state.reason.message
                    },
                ),
                DiagnosticsEntry("Attribution", weatherRepository.attribution.ifEmpty { "n/a" }),
            ),
        )
    }

    /**
     * Facts about the libraries Roadguard records with.
     *
     * Included because the single most useful thing in a bug report is knowing which camera stack
     * produced the file, and because the codec decision depends on a CameraX version limitation
     * that a reader deserves to see stated.
     */
    private fun libraryFactsSection() = DiagnosticsSection(
        "Recording stack",
        listOf(
            DiagnosticsEntry("Camera stack", "AndroidX CameraX (Recorder / VideoCapture)"),
            DiagnosticsEntry(
                "Codec selection",
                "chosen by the device; CameraX 1.6 exposes no override",
                Provenance.Inferred,
            ),
            DiagnosticsEntry("Container", "MP4 with a rotation hint (frames are not re-encoded to rotate)"),
            DiagnosticsEntry("Overlay burn-in", "CameraX OverlayEffect, video stream only"),
        ),
    )

    private fun gib(bytes: Long) = bytes.toDouble() / (1024.0 * 1024 * 1024)
    private fun mib(bytes: Long) = "%.1f MB".format(bytes.toDouble() / (1024.0 * 1024))
    private fun yesNo(value: Boolean?) = when (value) {
        true -> "yes"
        false -> "no"
        null -> "unknown"
    }

    private fun formatDuration(seconds: Long): String {
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
    }

    /** Like [formatDuration], but to the second while under an hour: stillness is counted in seconds. */
    /**
     * Why a location reminder is, or is not, sounding. Deliberately free of coordinates and place
     * names: a report is something a driver may share, and where they live is not part of it.
     */
    private suspend fun locationRemindersSection(): DiagnosticsSection {
        val settings = settings()
        val places = runCatching { reminderPlaces() }.getOrDefault(emptyList())
        val monitor = locationReminders
        val now = SystemClock.elapsedRealtime()
        return DiagnosticsSection(
            "Location reminders",
            buildList {
                add(
                    DiagnosticsEntry(
                        "Reminders",
                        if (settings.locationRemindersEnabled) "on, every ${settings.reminderIntervalSeconds} s" else "off",
                    ),
                )
                add(DiagnosticsEntry("Places", "${places.size} (${places.count { it.enabled }} enabled)"))
                if (settings.locationRemindersEnabled && places.any { it.enabled } && !settings.pauseWhenParked) {
                    add(
                        DiagnosticsEntry(
                            "Parking",
                            "pausing when parked is off, so the car is never judged parked and no reminder plays",
                            severity = EntrySeverity.Warning,
                        ),
                    )
                }
                if (monitor != null) {
                    add(
                        DiagnosticsEntry(
                            "Status",
                            when (val status = monitor.status.value) {
                                is ReminderStatus.Reminding ->
                                    "reminding: parked ${status.match.distanceMetres.toInt()} m from a place's centre"
                                is ReminderStatus.Silenced -> "silenced for this stop"
                                is ReminderStatus.Idle -> "quiet: ${status.reason.description}"
                            },
                            Provenance.Measured,
                        ),
                    )
                    monitor.parkedFix?.let { fix ->
                        add(
                            DiagnosticsEntry(
                                "Parked position",
                                String.format(Locale.ROOT, "accurate to %.0f m, fixed %s ago", fix.accuracyMetres, formatElapsed(now - fix.takenAtMs)),
                                Provenance.Measured,
                            ),
                        )
                    }
                    monitor.lastChimeOutcome?.let { add(DiagnosticsEntry("Last chime", it.name, Provenance.Measured)) }
                }
            },
        )
    }

    private fun formatElapsed(milliseconds: Long): String {
        val seconds = milliseconds.coerceAtLeast(0L) / 1000
        return if (seconds >= 3600) formatDuration(seconds) else "${seconds / 60}m ${seconds % 60}s"
    }

    private companion object {
        val FILE_STAMP = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        val READABLE_STAMP = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        const val QUARANTINE_LISTING_LIMIT = 20
    }
}

/**
 * The "Active plan" line: every mitigation the thermal and power policy can set, in one line.
 * Pure, so a field the policy gains cannot quietly go missing from the report again.
 */
internal fun describeActivePlan(plan: ThermalPlan): String =
    "quality -${plan.qualityStepDown}, bitrate x${plan.bitrateScale}, " +
        "map ${plan.mapRenderBudget.label}, overlay ${if (plan.allowVideoOverlay) "yes" else "no"}, " +
        "dim display ${if (plan.dimDisplay) "yes" else "no"}, " +
        // "none" is the driver's own segment length, uncapped.
        "segment cap ${plan.maxSegmentSeconds?.let { "$it s" } ?: "none"}"

/**
 * The diagnostics rows for [facts]. Pure, so the wording and which rows are warnings are tested.
 * Battery optimisation is reported here and nowhere else: asking to be exempted needs a permission
 * Roadguard does not hold, and a foreground camera service is not stopped by it on its own.
 */
internal fun backgroundEntries(facts: BackgroundHealthFacts): List<DiagnosticsEntry> = listOf(
    DiagnosticsEntry(
        "Background activity",
        if (facts.backgroundRestricted) "restricted by Android" else "not restricted",
        severity = if (facts.backgroundRestricted) EntrySeverity.Warning else EntrySeverity.Normal,
    ),
    DiagnosticsEntry(
        "Notifications",
        if (facts.notificationsEnabled) "allowed" else "off",
        severity = if (facts.notificationsEnabled) EntrySeverity.Normal else EntrySeverity.Warning,
    ),
    DiagnosticsEntry(
        "Urgent alerts channel",
        if (facts.urgentChannelEnabled) "on" else "off",
        severity = if (facts.urgentChannelEnabled) EntrySeverity.Normal else EntrySeverity.Warning,
    ),
    DiagnosticsEntry(
        "Other alerts channel",
        if (facts.alertsChannelEnabled) "on" else "off",
        severity = if (facts.alertsChannelEnabled) EntrySeverity.Normal else EntrySeverity.Warning,
    ),
    DiagnosticsEntry(
        "Battery optimisation",
        if (facts.ignoringBatteryOptimisations) "exempt" else "applies (Android's default)",
    ),
)
