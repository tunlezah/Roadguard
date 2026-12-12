package io.github.tunlezah.roadguard.capability

import io.github.tunlezah.roadguard.settings.BitrateSetting
import io.github.tunlezah.roadguard.settings.FrameRateSetting
import io.github.tunlezah.roadguard.settings.QualitySetting
import io.github.tunlezah.roadguard.settings.Settings
import io.github.tunlezah.roadguard.settings.TriState
import io.github.tunlezah.roadguard.thermal.ThermalPlan
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * A concrete recording configuration: exactly what the recorder will ask CameraX for.
 *
 * @param cameraXQuality the CameraX `Quality` constant name (`SD`, `HD`, `FHD`, `UHD`).
 * @param targetBitrateBps the encoder bitrate Roadguard asks for, from the driver's
 *   [BitrateSetting] (see [RecordingProfileSelector.tableBitrate]). 0 means "let the device
 *   decide": [BitrateSetting.DeviceDefault] with no thermal reduction, and every
 *   [RecordingProfileSelector.safeFallbacks] profile.
 * @param rationale plain-English reasons this profile was chosen, surfaced in Diagnostics so
 *   a user can see *why* Auto picked what it picked.
 */
data class RecordingProfile(
    val cameraXQuality: String,
    val resolution: Resolution?,
    val frameRate: Int,
    val codecMimeType: String,
    val targetBitrateBps: Int,
    val stabilisation: Boolean,
    val nightAssist: Boolean,
    val hdr: Boolean,
    val dualCamera: Boolean,
    val burnInOverlays: Boolean,
    val tier: DeviceTier,
    val isAuto: Boolean,
    val rationale: List<String>,
) {
    val label: String
        get() = buildString {
            append(resolution?.toString() ?: cameraXQuality)
            append(" @ ")
            append(frameRate)
            append(" fps ")
            append(if (codecMimeType == VideoMimeTypes.HEVC) "HEVC" else "H.264")
            if (isAuto) append(" (Auto)")
        }

    /** True when [other] differs in a way that requires the camera use cases to be rebound. */
    fun requiresRebindFrom(other: RecordingProfile?): Boolean = other == null || other.bindKey != bindKey

    /**
     * Everything a camera bind depends on, and nothing else.
     *
     * Two profiles with the same key produce the same camera session, which is what lets the
     * recorder remember that a configuration was refused and not try it again every segment.
     */
    val bindKey: BindKey
        get() = BindKey(
            cameraXQuality = cameraXQuality,
            frameRate = frameRate,
            codecMimeType = codecMimeType,
            targetBitrateBps = targetBitrateBps,
            stabilisation = stabilisation,
            hdr = hdr,
            dualCamera = dualCamera,
            burnInOverlays = burnInOverlays,
        )

    /** See [bindKey]. */
    data class BindKey(
        val cameraXQuality: String,
        val frameRate: Int,
        val codecMimeType: String,
        val targetBitrateBps: Int,
        val stabilisation: Boolean,
        val hdr: Boolean,
        val dualCamera: Boolean,
        val burnInOverlays: Boolean,
    )
}

/**
 * Chooses the recording profile.
 *
 * ### What "Auto" means here
 *
 * Auto is **not** "the highest thing the hardware admits to". It is 1080p30 on every tier,
 * because that is the balance between the two things a dashcam is for. A number plate needs
 * pixels across it before it needs bits. Taking a phone's main camera as roughly 65 degrees
 * across (it varies by phone, and the app does not measure it), an Australian plate 372 mm wide
 * and 10 m ahead is about 56 px wide at 1080p and about 37 px at 720p; around 40 px is the least
 * a person can read. So 1080p reads plates to roughly 14 m and 720p to about 9 m. 4K roughly
 * doubles the range but costs about three times the bits and is a well-known thermal cliff on a
 * phone, so Auto never chooses it; a user who wants it can select it manually, and is warned.
 * These are engineering figures -- arithmetic from the field of view, not measurements taken with
 * this app. `docs/research/codecs-and-encoding.md` brackets the range of lenses.
 *
 * 1080p is still subject to the camera listing it and a **hardware** encoder confirming 1080p at
 * 30 fps; without that confirmation Auto records 720p. Battery-safe mode caps it at 720p, and
 * thermal Critical steps it down.
 *
 * ### Bitrate
 *
 * The driver's [BitrateSetting] picks a figure from [tableBitrate]. `Balanced`, the default,
 * gives 1080p30 8 Mbps where a phone's own encoder profile typically asks for 17-20 Mbps: a 5 GB
 * loop then holds about 83 minutes instead of 33-39, and 8 Mbps is the conventional floor for
 * plates that stay readable in motion with hardware H.264. `DeviceDefault` hands the choice back
 * to the phone. Thermal [ThermalPlan.bitrateScale] multiplies whichever figure applies, and the
 * result is held inside the range the encoder reports.
 *
 * Pure and Android-free, so the whole decision table is unit tested.
 */
object RecordingProfileSelector {

    /** Resolution ladder, richest first. Manual settings may exceed it; Auto may not. */
    private val LADDER: List<Rung> = listOf(
        Rung("UHD", Resolution(3840, 2160)),
        Rung("FHD", Resolution(1920, 1080)),
        Rung("HD", Resolution(1280, 720)),
        Rung("SD", Resolution(720, 480)),
    )

    /**
     * The best rung Auto will choose per tier. Everything above must be selected by hand.
     *
     * The same on every tier: 1080p is what keeps a plate readable at a useful distance, and a
     * Baseline device that cannot sustain it is caught by the hardware-encoder check in [autoRung]
     * rather than by its tier. Kept per tier so a tier can be held lower again if a real phone
     * shows the need.
     */
    private val AUTO_CEILING: Map<DeviceTier, String> = mapOf(
        DeviceTier.Baseline to "FHD",
        DeviceTier.Standard to "FHD",
        DeviceTier.Capable to "FHD",
    )

    private val AUTO_FRAME_RATE: Map<DeviceTier, Int> = mapOf(
        DeviceTier.Baseline to 30,
        DeviceTier.Standard to 30,
        DeviceTier.Capable to 30,
    )

    fun select(
        capabilities: DeviceCapabilities,
        assessment: DeviceTierAssessment,
        settings: Settings,
        thermalPlan: ThermalPlan,
    ): RecordingProfile {
        val rationale = mutableListOf<String>()
        val tier = assessment.tier
        rationale += "Device tier ${tier.label} (${assessment.reasons.joinToString("; ")})"

        val camera = pickCamera(capabilities, settings)
        val supportedQualities = camera?.supportedQualities?.toSet() ?: emptySet()
        if (supportedQualities.isEmpty()) {
            rationale += "Camera has not reported its supported qualities yet; using a conservative default"
        }

        val codec = predictCodec(capabilities, rationale)

        // 1. Start from what the user asked for.
        val requestedRung = when (settings.quality) {
            QualitySetting.Auto -> autoRung(tier, capabilities, codec, rationale)

            QualitySetting.Uhd2160p -> LADDER.first { it.name == "UHD" }
                .also { rationale += "2160p selected manually; expect extra heat and storage use" }

            QualitySetting.FullHd1080p -> LADDER.first { it.name == "FHD" }
            QualitySetting.Hd720p -> LADDER.first { it.name == "HD" }
            QualitySetting.Sd480p -> LADDER.first { it.name == "SD" }
        }

        // 2. Apply the thermal step-down.
        val afterThermal = stepDown(requestedRung, thermalPlan.qualityStepDown).also {
            if (it != requestedRung) {
                rationale += "Thermal level ${thermalPlan.level.label} stepped resolution down to ${it.name}"
            }
        }

        // 2b. Apply a quality ceiling. Only battery-safe mode sets one, and it is a ceiling rather
        // than a further step so a device already at 720p is not pushed down to 480p.
        val afterCeiling = capAt(afterThermal, thermalPlan.qualityCeiling).also {
            if (it != afterThermal) rationale += "Battery-safe mode caps resolution at ${it.name}"
        }

        // 3. Reduce to something the camera and a hardware encoder actually support.
        val achievable = firstAchievable(afterCeiling, supportedQualities, capabilities, codec, rationale)

        // 4. Frame rate: requested, capped by thermal, capped by encoder.
        val requestedFps = settings.frameRate.fps ?: (AUTO_FRAME_RATE[tier] ?: 30)
        val cappedFps = listOfNotNull(requestedFps, thermalPlan.frameRateCap).min()
        if (cappedFps != requestedFps) {
            rationale += "Thermal level ${thermalPlan.level.label} capped frame rate at $cappedFps fps"
        }
        val cameraMaxFps = camera?.maxFrameRate
        val frameRate = if (cameraMaxFps != null && cameraMaxFps in 1 until cappedFps) {
            rationale += "Camera reports a maximum of $cameraMaxFps fps"
            cameraMaxFps
        } else {
            cappedFps
        }

        // 5. Bitrate: the driver's setting, scaled for heat, held inside what the encoder accepts.
        val bitrate = chooseBitrate(
            setting = settings.bitrate,
            rung = achievable,
            frameRate = frameRate,
            codec = codec,
            thermalPlan = thermalPlan,
            encoderRange = capabilities.encoderFor(codec)?.bitrateRange,
            rationale = rationale,
        )

        val stabilisation = resolveStabilisation(settings, camera, tier, thermalPlan, rationale)
        val nightAssist = settings.nightAssist != TriState.Off && thermalPlan.allowNightAssist &&
            tier != DeviceTier.Baseline
        val dual = settings.dualCameraEnabled &&
            thermalPlan.allowSecondCamera &&
            capabilities.supportsConcurrentCameras &&
            tier == DeviceTier.Capable
        if (settings.dualCameraEnabled && !dual) {
            rationale += "Dual camera requested but not enabled: " + when {
                !capabilities.supportsConcurrentCameras -> "the platform reports no concurrent camera pairs"
                !thermalPlan.allowSecondCamera -> "thermal level ${thermalPlan.level.label}"
                else -> "device tier ${tier.label} is not fast enough to keep the primary recording safe"
            }
        }

        val burnIn = settings.anyVideoOverlayEnabled && thermalPlan.allowVideoOverlay
        if (settings.anyVideoOverlayEnabled && !burnIn) {
            rationale += "Video overlays suspended at thermal level ${thermalPlan.level.label}"
        }

        return RecordingProfile(
            cameraXQuality = achievable.name,
            resolution = achievable.resolution,
            frameRate = frameRate,
            codecMimeType = codec,
            targetBitrateBps = bitrate,
            stabilisation = stabilisation,
            nightAssist = nightAssist,
            // HDR is never chosen automatically: it narrows encoder support, complicates
            // playback of evidence footage and costs power for no evidential benefit.
            hdr = false,
            dualCamera = dual,
            burnInOverlays = burnIn,
            tier = tier,
            isAuto = settings.quality == QualitySetting.Auto &&
                settings.frameRate == FrameRateSetting.Auto,
            rationale = rationale,
        )
    }

    /**
     * Picks the camera to record with.
     *
     * For the rear camera Roadguard prefers the lens with the *longest* focal length among
     * those CameraX exposes, because that is the main camera; an ultrawide or macro would
     * give a distorted, lower-quality image with a much worse low-light response.
     */
    fun pickCamera(capabilities: DeviceCapabilities, settings: Settings): CameraCapability? {
        val pool = when (settings.cameraFacing) {
            io.github.tunlezah.roadguard.settings.CameraFacing.Front -> capabilities.frontCameras
            io.github.tunlezah.roadguard.settings.CameraFacing.Rear -> capabilities.rearCameras
        }
        if (pool.isEmpty()) return capabilities.cameras.firstOrNull()
        return pool.maxWithOrNull(
            compareBy(
                { it.primaryFocalLengthMm ?: 0f },
                { it.supportedResolutions.maxOfOrNull { r -> r.pixels } ?: 0L },
            ),
        )
    }

    /**
     * Predicts the codec the recorder will produce.
     *
     * Roadguard does not *choose* the codec. CameraX 1.6.x derives it from the device's own
     * encoder profiles and exposes no override, so the honest thing to do is predict it for
     * bitrate arithmetic and diagnostics, and report the real value once a file exists.
     *
     * The prediction is simply "the hardware encoder the device is most likely to use":
     * hardware H.264 where present, because it is what `CamcorderProfile`-derived profiles
     * overwhelmingly specify and what every player, insurer and police system can open;
     * hardware HEVC when no hardware H.264 encoder is reported at all. Software encoders are
     * never predicted, because Roadguard would not sustain continuous recording on one and
     * says so rather than pretending otherwise.
     */
    fun predictCodec(capabilities: DeviceCapabilities, rationale: MutableList<String>): String {
        val hardwareH264 = capabilities.hasHardwareEncoder(VideoMimeTypes.H264)
        val hardwareHevc = capabilities.hasHardwareEncoder(VideoMimeTypes.HEVC)
        return when {
            hardwareH264 -> {
                rationale += "Expecting hardware H.264: widest playback compatibility for evidence footage"
                VideoMimeTypes.H264
            }

            hardwareHevc -> {
                rationale += "Expecting hardware HEVC: no hardware H.264 encoder was reported"
                VideoMimeTypes.HEVC
            }

            else -> {
                rationale += "No hardware video encoder was reported; the recorder's own choice will be shown in Diagnostics"
                VideoMimeTypes.H264
            }
        }
    }

    private fun resolveStabilisation(
        settings: Settings,
        camera: CameraCapability?,
        tier: DeviceTier,
        thermalPlan: ThermalPlan,
        rationale: MutableList<String>,
    ): Boolean {
        if (!thermalPlan.allowStabilisation) return false
        val supported = camera?.supportsVideoStabilisation == true
        return when (settings.videoStabilisation) {
            TriState.On -> supported.also {
                if (!it) rationale += "Stabilisation requested but the camera does not report support"
            }

            TriState.Off -> false
            // A cradle-mounted phone barely benefits from EIS, which crops the frame and costs
            // power, so Auto leaves it off on anything but a fast device.
            TriState.Auto -> supported && tier == DeviceTier.Capable
        }
    }

    /**
     * Configurations to try, in order, when the camera refuses to bind [failed].
     *
     * A refused bind used to end recording on the spot -- at start, or at the segment boundary
     * where a thermal or settings change was being applied. These are the most widely supported
     * configurations a camera offers: 720p (or 480p when that was already the request), then
     * 480p, each at 30 fps with no stabilisation, no burn-in effect and the device's own bitrate.
     * The burn-in effect goes because it is the one part of the session that adds a GPU stage the
     * camera HAL knows nothing about; footage without an overlay beats no footage.
     *
     * Profiles identical to [failed] in everything a bind depends on are left out, so the list is
     * empty when [failed] was already the safest configuration.
     */
    fun safeFallbacks(failed: RecordingProfile): List<RecordingProfile> {
        val failedIndex = LADDER.indexOfFirst { it.name == failed.cameraXQuality }.takeIf { it >= 0 } ?: 0
        val hdIndex = LADDER.indexOfFirst { it.name == "HD" }
        val firstRung = LADDER[maxOf(failedIndex, hdIndex)]
        val rungs = listOf(firstRung, LADDER.last()).distinct()
        return rungs.map { rung ->
            failed.copy(
                cameraXQuality = rung.name,
                resolution = rung.resolution,
                frameRate = minOf(failed.frameRate, SAFE_FRAME_RATE).coerceAtLeast(1),
                targetBitrateBps = 0,
                stabilisation = false,
                nightAssist = false,
                hdr = false,
                dualCamera = false,
                burnInOverlays = false,
                isAuto = false,
                rationale = failed.rationale + "The camera refused the preferred configuration; using a safe fallback",
            )
        }.filter { it.bindKey != failed.bindKey }.distinctBy { it.bindKey }
    }

    /** Frame rate every camera Roadguard supports can sustain. */
    private const val SAFE_FRAME_RATE = 30

    private fun stepDown(rung: Rung, steps: Int): Rung {
        if (steps <= 0) return rung
        val index = LADDER.indexOf(rung)
        return LADDER[(index + steps).coerceAtMost(LADDER.lastIndex)]
    }

    private fun capAt(rung: Rung, ceiling: String?): Rung {
        val ceilingIndex = ceiling?.let { name -> LADDER.indexOfFirst { it.name == name } } ?: return rung
        if (ceilingIndex < 0) return rung
        val index = LADDER.indexOf(rung)
        return if (index < ceilingIndex) LADDER[ceilingIndex] else rung
    }

    private fun firstAchievable(
        preferred: Rung,
        supportedQualities: Set<String>,
        capabilities: DeviceCapabilities,
        codec: String,
        rationale: MutableList<String>,
    ): Rung {
        val start = LADDER.indexOf(preferred)
        val encoder = capabilities.encoderFor(codec)
        for (index in start until LADDER.size) {
            val rung = LADDER[index]
            val cameraOk = supportedQualities.isEmpty() || rung.name in supportedQualities
            val encoderOk = encoder == null || encoder.supports(rung.resolution, 30)
            if (cameraOk && encoderOk) {
                if (index != start) {
                    rationale += "${preferred.name} is not supported here; using ${rung.name}"
                }
                return rung
            }
        }
        rationale += "No ladder entry was reported as supported; requesting ${LADDER.last().name}"
        return LADDER.last()
    }

    /**
     * The starting rung for Auto: the tier's ceiling, provided a hardware encoder for [codec]
     * confirms it at 30 fps.
     *
     * The tier scorer files a phone with no hardware encoder confirmed at 1080p30 under
     * [DeviceTier.Baseline]; Auto must not then ask that phone for 1080p on the strength of a
     * software encoder or an empty encoder list (before probing finishes). 720p and below are not
     * checked here, as before: [firstAchievable] still walks down from whatever is chosen.
     */
    private fun autoRung(
        tier: DeviceTier,
        capabilities: DeviceCapabilities,
        codec: String,
        rationale: MutableList<String>,
    ): Rung {
        val ceiling = LADDER.first { it.name == (AUTO_CEILING[tier] ?: "FHD") }
        val hdIndex = LADDER.indexOfFirst { it.name == "HD" }
        if (LADDER.indexOf(ceiling) < hdIndex) {
            val confirmed = capabilities.encoders.any {
                it.mimeType == codec && it.hardwareAccelerated && it.supports(ceiling.resolution, 30)
            }
            if (!confirmed) {
                rationale += "Auto uses HD: no hardware encoder is confirmed at ${ceiling.name} 30 fps"
                return LADDER[hdIndex]
            }
        }
        rationale += "Auto caps this tier at ${ceiling.name} for sustained recording"
        return ceiling
    }

    private fun chooseBitrate(
        setting: BitrateSetting,
        rung: Rung,
        frameRate: Int,
        codec: String,
        thermalPlan: ThermalPlan,
        encoderRange: LongRange?,
        rationale: MutableList<String>,
    ): Int {
        val scale = thermalPlan.bitrateScale.coerceIn(0f, 1f)
        val base = tableBitrate(setting, rung.name, frameRate, codec)
        val chosen: Int = when {
            base != null -> base
            scale >= 1f -> {
                rationale += "Bitrate left to the phone's own encoder profile (${setting.label})"
                return 0
            }

            // DeviceDefault under heat. Roadguard does not learn the phone's own bitrate for a
            // quality (DeviceCapabilities carries no such figure), so the base is twice Balanced:
            // close to what phones typically choose at 1080p30, and never a figure derived from a
            // bits-per-pixel guess that could undercut Balanced and make a hot phone's footage
            // worse than the default's.
            else -> 2 * (tableBitrate(BitrateSetting.Balanced, rung.name, frameRate, codec) ?: 0)
        }
        var bitrate = chosen
        if (base != null) {
            rationale += "Bitrate ${mbps(bitrate)} Mbps (${setting.label}, ${rung.name} at $frameRate fps)"
        }
        if (scale < 1f) {
            bitrate = (chosen * scale.toDouble()).roundToInt()
            rationale += "Bitrate scaled to $scale (${mbps(bitrate)} Mbps) for thermal level ${thermalPlan.level.label}"
        }
        val range = encoderRange?.takeIf { !it.isEmpty() && it.first > 0 }
        if (range != null) {
            val held = bitrate.toLong().coerceIn(range).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (held != bitrate) {
                rationale += "Encoder accepts ${mbps(range.first)}-${mbps(range.last)} Mbps; bitrate held at ${mbps(held)} Mbps"
                bitrate = held
            }
        }
        return bitrate
    }

    private fun mbps(bps: Number): String = "%.1f".format(java.util.Locale.ROOT, bps.toDouble() / 1_000_000)

    /**
     * The bitrate a [BitrateSetting] asks for, in bits per second, or null for
     * [BitrateSetting.DeviceDefault], which leaves the choice to the phone.
     *
     * The figures are for H.264 at 30 fps, by CameraX quality:
     *
     * | Setting    | SD (480p) | HD (720p) | FHD (1080p) | UHD (2160p) |
     * |------------|-----------|-----------|-------------|-------------|
     * | `Economy`  | 1.8       | 3.5       | 6           | 18          |
     * | `Balanced` | 2.5       | 5         | 8           | 24          |
     *
     * Mbps. Other frame rates scale by `(fps / 30)^0.75` -- motion between frames is smaller at a
     * higher rate, so each extra frame costs less than the last (24 fps is about x0.85, 60 fps
     * about x1.68). HEVC needs about 0.7 times the bits of H.264 for the same picture. These are
     * engineering figures (dedicated dashcams record 1080p at 8-12 Mbps), not measurements from
     * this app; `DeviceDefault` remains one setting away.
     */
    fun tableBitrate(setting: BitrateSetting, cameraXQuality: String, frameRate: Int, codec: String): Int? {
        val table = when (setting) {
            BitrateSetting.Economy -> ECONOMY_BPS
            BitrateSetting.Balanced -> BALANCED_BPS
            BitrateSetting.DeviceDefault -> return null
        }
        // A quality name this table does not know is treated as 720p, the ladder's middle.
        val at30 = table[cameraXQuality] ?: table.getValue("HD")
        val fpsFactor = (frameRate.coerceAtLeast(1) / 30.0).pow(0.75)
        val codecFactor = if (codec == VideoMimeTypes.HEVC) HEVC_FACTOR else 1.0
        return (at30 * fpsFactor * codecFactor).roundToInt()
    }

    private val ECONOMY_BPS: Map<String, Int> = mapOf(
        "SD" to 1_800_000,
        "HD" to 3_500_000,
        "FHD" to 6_000_000,
        "UHD" to 18_000_000,
    )

    private val BALANCED_BPS: Map<String, Int> = mapOf(
        "SD" to 2_500_000,
        "HD" to 5_000_000,
        "FHD" to 8_000_000,
        "UHD" to 24_000_000,
    )

    private const val HEVC_FACTOR = 0.7

    private data class Rung(val name: String, val resolution: Resolution)
}
