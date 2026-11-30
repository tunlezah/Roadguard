package io.github.tunlezah.roadguard.ui.reminders

import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.tunlezah.roadguard.R
import io.github.tunlezah.roadguard.location.LocationState
import io.github.tunlezah.roadguard.map.InstalledMap
import io.github.tunlezah.roadguard.map.MapStyleProvider
import io.github.tunlezah.roadguard.reminder.ReminderLocation
import io.github.tunlezah.roadguard.ui.theme.ThemeMode
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource

/** Where a reminder map starts. */
sealed interface ReminderMapCamera {
    data class Centre(val latitude: Double, val longitude: Double, val zoom: Double) : ReminderMapCamera

    /** Every place's circle in view; the vehicle, or all of Australia, when there are none. */
    data class Fit(val places: List<ReminderLocation>, val fallback: Centre) : ReminderMapCamera
}

/**
 * Lets a screen ask the map where its centre is, and move it.
 *
 * The picker reads the centre straight from the map when the driver presses Save, rather than from
 * the last camera event, so a press during a fling saves where the map actually is.
 */
class ReminderMapController {
    internal var map: MapLibreMap? = null
    internal var view: MapView? = null

    /** The map's centre, latitude to longitude, or null before the map is ready. */
    fun centre(): Pair<Double, Double>? = map?.cameraPosition?.target?.let { it.latitude to it.longitude }

    fun moveTo(camera: ReminderMapCamera, animate: Boolean = true) {
        val map = map ?: return
        val view = view ?: return
        view.doOnLayout {
            val update = when (camera) {
                is ReminderMapCamera.Centre -> CameraUpdateFactory.newCameraPosition(
                    CameraPosition.Builder().target(LatLng(camera.latitude, camera.longitude)).zoom(camera.zoom).build(),
                )

                is ReminderMapCamera.Fit -> {
                    val box = ReminderMapFraming.bounds(camera.places)
                    if (box == null) {
                        CameraUpdateFactory.newCameraPosition(
                            CameraPosition.Builder()
                                .target(LatLng(camera.fallback.latitude, camera.fallback.longitude))
                                .zoom(camera.fallback.zoom)
                                .build(),
                        )
                    } else {
                        val bounds = LatLngBounds.Builder()
                            .include(LatLng(box.south, box.west))
                            .include(LatLng(box.north, box.east))
                            .build()
                        CameraUpdateFactory.newLatLngBounds(bounds, (view.width.coerceAtMost(view.height) / FIT_PADDING_DIVISOR))
                    }
                }
            }
            runCatching {
                if (animate) map.animateCamera(update, CAMERA_ANIMATION_MS) else map.moveCamera(update)
            }.onFailure { Log.w(TAG, "could not move the reminder map", it) }
        }
    }
}

/**
 * The offline map, drawing reminder places as circles with their names.
 *
 * With [pickerRadiusMetres] set it is a picker: a fixed marker sits at the centre of the view, the
 * driver moves the map under it, and a circle of that radius follows the centre so the area the
 * reminder will cover is visible while choosing. The places being shown are drawn faintly
 * underneath, so a new place can be placed beside -- or deliberately overlapping -- an old one.
 *
 * Built on the same installed archive and bundled style as the driving map, with MapLibre's own
 * offline guarantees: no tile server, no font server, no ambient cache. Nothing here touches the
 * GNSS receiver; the vehicle marker is fed from the location engine's existing state.
 *
 * The view is driven through the full MapLibre lifecycle -- start, resume, pause, stop, destroy --
 * from the composition's lifecycle owner, and destroyed when it leaves the composition.
 */
@Composable
fun ReminderMap(
    map: InstalledMap?,
    places: List<ReminderLocation>,
    vehicle: LocationState,
    initialCamera: ReminderMapCamera,
    controller: ReminderMapController,
    modifier: Modifier = Modifier,
    pickerRadiusMetres: Int? = null,
    onPickerMoved: () -> Unit = {},
) {
    Box(modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainer)) {
        if (map == null) {
            MapUnavailable(Modifier.fillMaxSize())
            return@Box
        }
        MapViewHost(
            installed = map,
            places = places,
            vehicle = vehicle,
            initialCamera = initialCamera,
            controller = controller,
            pickerRadiusMetres = pickerRadiusMetres,
            onPickerMoved = onPickerMoved,
            modifier = Modifier.fillMaxSize(),
        )
        if (pickerRadiusMetres != null) CentreMarker(Modifier.align(Alignment.Center))
    }
}

@Composable
private fun MapViewHost(
    installed: InstalledMap,
    places: List<ReminderLocation>,
    vehicle: LocationState,
    initialCamera: ReminderMapCamera,
    controller: ReminderMapController,
    pickerRadiusMetres: Int?,
    onPickerMoved: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val light = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val colours = ReminderMapColours(
        enabled = MaterialTheme.colorScheme.primary.toArgb(),
        disabled = MaterialTheme.colorScheme.outline.toArgb(),
        picker = MaterialTheme.colorScheme.tertiary.toArgb(),
        label = if (light) Color(0xFF22282C).toArgb() else Color(0xFFE8ECEF).toArgb(),
        halo = if (light) Color(0xDDFFFFFF).toArgb() else Color(0xDD101418).toArgb(),
    )
    val spec = remember(installed.archive.absolutePath, light) {
        // No API key and none needed: the style reads only local files and bundled assets.
        MapLibre.getInstance(context)
        runCatching { OfflineManager.getInstance(context).setMaximumAmbientCacheSize(0L, null) }
        MapStyleProvider(context).styleFor(installed.directory, installed.pack, if (light) ThemeMode.Light else ThemeMode.Dark)
    }
    if (spec == null) {
        MapUnavailable(modifier)
        return
    }

    var style by remember { mutableStateOf<Style?>(null) }
    val latestRadius by rememberUpdatedState(pickerRadiusMetres)
    val latestOnMoved by rememberUpdatedState(onPickerMoved)
    // The places may load after the view is made; the style callback frames whatever is latest.
    val latestCamera by rememberUpdatedState(initialCamera)

    val mapView = remember(spec.json) {
        MapView(context).apply {
            onCreate(null)
            getMapAsync { map ->
                controller.map = map
                controller.view = this
                map.uiSettings.apply {
                    isRotateGesturesEnabled = false
                    isTiltGesturesEnabled = false
                    isAttributionEnabled = true
                    isLogoEnabled = false
                    isCompassEnabled = false
                }
                map.setMinZoomPreference(ReminderMapFraming.MIN_ZOOM)
                map.setMaxZoomPreference(ReminderMapFraming.MAX_ZOOM)
                map.prefetchesTiles = false
                map.prefetchZoomDelta = 0
                map.addOnCameraMoveListener {
                    val radius = latestRadius ?: return@addOnCameraMoveListener
                    val target = map.cameraPosition.target ?: return@addOnCameraMoveListener
                    (map.style?.getSource(SOURCE_PICKER) as? GeoJsonSource)
                        ?.setGeoJson(ReminderMapGeoJson.circle(target.latitude, target.longitude, radius.toDouble()))
                }
                map.addOnCameraIdleListener { if (latestRadius != null) latestOnMoved() }
                map.setStyle(Style.Builder().fromJson(spec.json)) { loaded ->
                    addReminderLayers(loaded, colours)
                    style = loaded
                    controller.moveTo(latestCamera, animate = false)
                }
            }
        }
    }

    // MapView's own lifecycle, forwarded from the composition's. A new observer is replayed up to
    // the current state, so a map composed into a resumed screen starts and resumes at once.
    DisposableEffect(lifecycle, mapView) {
        var started = false
        var resumed = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> if (!started) { mapView.onStart(); started = true }
                Lifecycle.Event.ON_RESUME -> if (!resumed) { mapView.onResume(); resumed = true }
                Lifecycle.Event.ON_PAUSE -> if (resumed) { mapView.onPause(); resumed = false }
                Lifecycle.Event.ON_STOP -> if (started) { mapView.onStop(); started = false }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (resumed) runCatching { mapView.onPause() }
            if (started) runCatching { mapView.onStop() }
            runCatching { mapView.onDestroy() }
            if (controller.view === mapView) {
                controller.map = null
                controller.view = null
            }
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)

    LaunchedEffect(style, places) {
        val loaded = style ?: return@LaunchedEffect
        (loaded.getSource(SOURCE_CIRCLES) as? GeoJsonSource)?.setGeoJson(ReminderMapGeoJson.circles(places))
        (loaded.getSource(SOURCE_CENTRES) as? GeoJsonSource)?.setGeoJson(ReminderMapGeoJson.centres(places))
    }
    LaunchedEffect(style, vehicle.latitude, vehicle.longitude) {
        val loaded = style ?: return@LaunchedEffect
        (loaded.getSource(MapStyleProvider.VEHICLE_SOURCE_ID) as? GeoJsonSource)
            ?.setGeoJson(ReminderMapGeoJson.pointOrEmpty(vehicle.latitude, vehicle.longitude))
    }
    LaunchedEffect(style, pickerRadiusMetres) {
        val loaded = style ?: return@LaunchedEffect
        val radius = pickerRadiusMetres ?: return@LaunchedEffect
        val (latitude, longitude) = controller.centre() ?: return@LaunchedEffect
        (loaded.getSource(SOURCE_PICKER) as? GeoJsonSource)
            ?.setGeoJson(ReminderMapGeoJson.circle(latitude, longitude, radius.toDouble()))
    }
}

/** The fixed marker over the map's centre: a ring and a dot, high-contrast on any map colour. */
@Composable
private fun CentreMarker(modifier: Modifier = Modifier) {
    val ring = MaterialTheme.colorScheme.tertiary
    val halo = Color.White
    val density = LocalDensity.current
    Canvas(
        modifier = modifier
            .size(36.dp)
            .semantics { contentDescription = "Selected position: move the map to change it" },
    ) {
        val centre = Offset(size.width / 2, size.height / 2)
        val outer = with(density) { 12.dp.toPx() }
        drawCircle(halo, radius = outer + with(density) { 2.dp.toPx() }, center = centre, style = Stroke(with(density) { 5.dp.toPx() }))
        drawCircle(ring, radius = outer, center = centre, style = Stroke(with(density) { 3.dp.toPx() }))
        drawCircle(halo, radius = with(density) { 4.5f.dp.toPx() }, center = centre)
        drawCircle(ring, radius = with(density) { 3.dp.toPx() }, center = centre)
    }
}

@Composable
private fun MapUnavailable(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_download_for_offline),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(32.dp),
        )
        Text(
            "The offline map is not installed yet",
            style = MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.Center,
        )
        Text(
            "Places are chosen on Roadguard's offline map. It installs itself from the main screen; " +
                "once it has, come back here.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

private class ReminderMapColours(val enabled: Int, val disabled: Int, val picker: Int, val label: Int, val halo: Int)

/** Adds the reminder sources and layers to a freshly loaded style, beneath the vehicle marker. */
private fun addReminderLayers(style: Style, colours: ReminderMapColours) {
    val empty = ReminderMapGeoJson.pointOrEmpty(null, null)
    style.addSource(GeoJsonSource(SOURCE_CIRCLES, empty))
    style.addSource(GeoJsonSource(SOURCE_CENTRES, empty))
    style.addSource(GeoJsonSource(SOURCE_PICKER, empty))

    val isEnabled = Expression.eq(Expression.get(ReminderMapGeoJson.PROPERTY_ENABLED), "true")
    val placeColour = Expression.switchCase(isEnabled, Expression.color(colours.enabled), Expression.color(colours.disabled))

    addBelowVehicle(
        style,
        FillLayer(LAYER_FILL, SOURCE_CIRCLES).withProperties(
            PropertyFactory.fillColor(placeColour),
            PropertyFactory.fillOpacity(Expression.switchCase(isEnabled, Expression.literal(0.18f), Expression.literal(0.08f))),
        ),
    )
    addBelowVehicle(
        style,
        LineLayer(LAYER_OUTLINE, SOURCE_CIRCLES).withProperties(
            PropertyFactory.lineColor(placeColour),
            PropertyFactory.lineWidth(2f),
        ),
    )
    addBelowVehicle(
        style,
        FillLayer(LAYER_PICKER_FILL, SOURCE_PICKER).withProperties(
            PropertyFactory.fillColor(colours.picker),
            PropertyFactory.fillOpacity(0.20f),
        ),
    )
    addBelowVehicle(
        style,
        LineLayer(LAYER_PICKER_OUTLINE, SOURCE_PICKER).withProperties(
            PropertyFactory.lineColor(colours.picker),
            PropertyFactory.lineWidth(2.5f),
            PropertyFactory.lineDasharray(arrayOf(2f, 1.5f)),
        ),
    )
    addBelowVehicle(
        style,
        CircleLayer(LAYER_CENTRE, SOURCE_CENTRES).withProperties(
            PropertyFactory.circleRadius(4f),
            PropertyFactory.circleColor(placeColour),
            PropertyFactory.circleStrokeColor(colours.halo),
            PropertyFactory.circleStrokeWidth(1.5f),
        ),
    )
    // Labels go on top of everything, the vehicle included, so a name is never hidden.
    style.addLayer(
        SymbolLayer(LAYER_LABEL, SOURCE_CENTRES).withProperties(
            PropertyFactory.textField(Expression.get(ReminderMapGeoJson.PROPERTY_NAME)),
            PropertyFactory.textFont(arrayOf(LABEL_FONT)),
            PropertyFactory.textSize(13f),
            PropertyFactory.textAnchor(Property.TEXT_ANCHOR_TOP),
            PropertyFactory.textOffset(arrayOf(0f, 0.8f)),
            PropertyFactory.textColor(colours.label),
            PropertyFactory.textHaloColor(colours.halo),
            PropertyFactory.textHaloWidth(1.4f),
        ),
    )
}

private fun addBelowVehicle(style: Style, layer: Layer) {
    if (style.getLayer(VEHICLE_HALO_LAYER) != null) style.addLayerBelow(layer, VEHICLE_HALO_LAYER) else style.addLayer(layer)
}

private const val TAG = "RoadguardReminderMap"
private const val SOURCE_CIRCLES = "reminder-circles"
private const val SOURCE_CENTRES = "reminder-centres"
private const val SOURCE_PICKER = "reminder-picker"
private const val LAYER_FILL = "reminder-fill"
private const val LAYER_OUTLINE = "reminder-outline"
private const val LAYER_CENTRE = "reminder-centre"
private const val LAYER_LABEL = "reminder-label"
private const val LAYER_PICKER_FILL = "reminder-picker-fill"
private const val LAYER_PICKER_OUTLINE = "reminder-picker-outline"

/** The bundled style's vehicle marker, which reminder layers sit beneath. */
private const val VEHICLE_HALO_LAYER = "vehicle-halo"

/** A font the bundled glyphs include; see `assets/map/glyphs`. */
private const val LABEL_FONT = "noto_sans_regular"
private const val CAMERA_ANIMATION_MS = 600
private const val FIT_PADDING_DIVISOR = 8
