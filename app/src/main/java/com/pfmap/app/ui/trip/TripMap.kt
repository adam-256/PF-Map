package com.pfmap.app.ui.trip

import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pfmap.app.trip.LatLng
import com.pfmap.app.ui.STYLE_FALLBACK
import com.pfmap.app.ui.STYLE_PRIMARY
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression.color
import org.maplibre.android.style.expressions.Expression.eq
import org.maplibre.android.style.expressions.Expression.get
import org.maplibre.android.style.expressions.Expression.literal
import org.maplibre.android.style.expressions.Expression.match
import org.maplibre.android.style.expressions.Expression.stop
import org.maplibre.android.style.expressions.Expression.all
import org.maplibre.android.style.expressions.Expression.neq
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.lineCap
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineDasharray
import org.maplibre.android.style.layers.PropertyFactory.lineJoin
import org.maplibre.android.style.layers.PropertyFactory.lineOpacity
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.layers.PropertyFactory.textAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.textAnchor
import org.maplibre.android.style.layers.PropertyFactory.textColor
import org.maplibre.android.style.layers.PropertyFactory.textField
import org.maplibre.android.style.layers.PropertyFactory.textFont
import org.maplibre.android.style.layers.PropertyFactory.textHaloColor
import org.maplibre.android.style.layers.PropertyFactory.textHaloWidth
import org.maplibre.android.style.layers.PropertyFactory.textOffset
import org.maplibre.android.style.layers.PropertyFactory.textOptional
import org.maplibre.android.style.layers.PropertyFactory.textSize
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.android.geometry.LatLng as MLatLng

/** One day's drive for the map: routed geometry when known, straight segments otherwise. */
data class DayLine(val day: Int, val leg: Int, val points: List<LatLng>, val verified: Boolean)

/** A pin on the trip map. kind: "camp", "gym" or "stop". */
data class TripMarker(val kind: String, val day: Int, val lat: Double, val lng: Double, val label: String)

private const val SRC_LINES = "trip-lines"
private const val SRC_MARKS = "trip-marks"
private const val L_LINE = "trip-line"
private const val L_LINE_EST = "trip-line-est"
private const val L_LINE_SEL = "trip-line-sel"
private const val L_CAMPS = "trip-camps"
private const val L_GYMS = "trip-gyms"
private const val L_STOPS = "trip-stops"
private const val L_LABELS = "trip-labels"
private const val L_STOP_LABELS = "trip-stop-labels"

private val LEG_COLORS = listOf("#6A2C91", "#00796B", "#C62828", "#1565C0", "#EF6C00", "#5D4037")
private val CAMP_GREEN = Color.parseColor("#2E7D32")
private val GYM_PURPLE = Color.parseColor("#6A2C91")
private val SEL_YELLOW = Color.parseColor("#FFC400")

@Composable
fun TripMap(
    lines: List<DayLine>,
    markers: List<TripMarker>,
    selectedDay: Int?,
    onDayTapped: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** Bumped to request "fit the whole trip". */
    fitAllToken: Int = 0,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mapView = remember {
        MapLibre.getInstance(context)
        MapView(context)
    }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    val tapped by rememberUpdatedState(onDayTapped)

    DisposableEffect(lifecycle) {
        var destroyed = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_CREATE -> mapView.onCreate(null)
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> { destroyed = true; mapView.onDestroy() }
                else -> Unit
            }
        }
        // Adding the observer replays ON_CREATE..ON_RESUME up to the current state.
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (!destroyed) {
                mapView.onPause(); mapView.onStop(); mapView.onDestroy()
            }
        }
    }

    LaunchedEffect(mapView) {
        mapView.getMapAsync { m ->
            map = m
            m.cameraPosition = CameraPosition.Builder().target(MLatLng(39.0, -90.0)).zoom(3.4).build()
            m.uiSettings.isRotateGesturesEnabled = false
            m.uiSettings.isTiltGesturesEnabled = false
            m.uiSettings.isCompassEnabled = false
            fun load(uri: String) {
                val font = if (uri == STYLE_PRIMARY) arrayOf("Noto Sans Bold") else arrayOf("Open Sans Semibold")
                m.setStyle(Style.Builder().fromUri(uri)) { s -> addLayers(s, font); style = s }
            }
            var fellBack = false
            mapView.addOnDidFailLoadingMapListener { if (!fellBack) { fellBack = true; load(STYLE_FALLBACK) } }
            load(STYLE_PRIMARY)
            m.addOnMapClickListener { ll ->
                val p: PointF = m.projection.toScreenLocation(ll)
                val r = 16f * density.density
                val f = m.queryRenderedFeatures(RectF(p.x - r, p.y - r, p.x + r, p.y + r), L_CAMPS, L_GYMS).firstOrNull()
                    ?: m.queryRenderedFeatures(RectF(p.x - r, p.y - r, p.x + r, p.y + r), L_LINE, L_LINE_EST).firstOrNull()
                val day = f?.getNumberProperty("day")?.toInt()
                if (day != null) { tapped(day); true } else false
            }
        }
    }

    LaunchedEffect(style, lines, markers) {
        val s = style ?: return@LaunchedEffect
        val lineFeatures = lines.filter { it.points.size >= 2 }.map { l ->
            Feature.fromGeometry(LineString.fromLngLats(l.points.map { Point.fromLngLat(it.lng, it.lat) })).apply {
                addNumberProperty("day", l.day)
                addNumberProperty("leg", l.leg % LEG_COLORS.size)
                addBooleanProperty("verified", l.verified)
            }
        }
        s.getSourceAs<GeoJsonSource>(SRC_LINES)?.setGeoJson(FeatureCollection.fromFeatures(lineFeatures))
        val markFeatures = markers.map { mk ->
            Feature.fromGeometry(Point.fromLngLat(mk.lng, mk.lat)).apply {
                addStringProperty("kind", mk.kind)
                addNumberProperty("day", mk.day)
                addStringProperty("label", mk.label)
            }
        }
        s.getSourceAs<GeoJsonSource>(SRC_MARKS)?.setGeoJson(FeatureCollection.fromFeatures(markFeatures))
    }

    LaunchedEffect(style, selectedDay) {
        val s = style ?: return@LaunchedEffect
        (s.getLayer(L_LINE_SEL) as? LineLayer)?.setFilter(eq(get("day"), literal(selectedDay ?: -1)))
    }

    // Camera: whole trip on first data / when asked; the selected day when one is picked.
    var fittedOnce by remember { mutableStateOf(false) }
    var lastToken by remember { mutableStateOf(fitAllToken) }
    LaunchedEffect(map, style, lines, selectedDay, fitAllToken) {
        val m = map ?: return@LaunchedEffect
        if (style == null || lines.isEmpty()) return@LaunchedEffect
        val pts = if (selectedDay != null) lines.filter { it.day == selectedDay }.flatMap { it.points }
        else if (!fittedOnce || fitAllToken != lastToken) lines.flatMap { it.points } else return@LaunchedEffect
        if (pts.isEmpty()) return@LaunchedEffect
        fittedOnce = true
        lastToken = fitAllToken
        val pad = (36 * density.density).toInt()
        if (pts.size == 1 || pts.all { it == pts[0] }) {
            m.animateCamera(CameraUpdateFactory.newLatLngZoom(MLatLng(pts[0].lat, pts[0].lng), 11.0), 600)
        } else {
            val b = LatLngBounds.Builder()
            pts.forEach { b.include(MLatLng(it.lat, it.lng)) }
            runCatching { m.animateCamera(CameraUpdateFactory.newLatLngBounds(b.build(), pad), 600) }
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)
}

private fun addLayers(style: Style, font: Array<String>) {
    style.addSource(GeoJsonSource(SRC_LINES, FeatureCollection.fromFeatures(emptyList())))
    style.addSource(GeoJsonSource(SRC_MARKS, FeatureCollection.fromFeatures(emptyList())))
    val legColor = match(
        get("leg"), color(Color.parseColor(LEG_COLORS[0])),
        *LEG_COLORS.indices.map { stop(it, color(Color.parseColor(LEG_COLORS[it]))) }.toTypedArray(),
    )
    style.addLayer(
        LineLayer(L_LINE_SEL, SRC_LINES).withFilter(eq(get("day"), literal(-1))).withProperties(
            lineColor(color(SEL_YELLOW)), lineWidth(10f), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
        ),
    )
    style.addLayer(
        LineLayer(L_LINE, SRC_LINES).withFilter(eq(get("verified"), literal(true))).withProperties(
            lineColor(legColor), lineWidth(4f), lineOpacity(0.9f), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
        ),
    )
    style.addLayer(
        LineLayer(L_LINE_EST, SRC_LINES).withFilter(eq(get("verified"), literal(false))).withProperties(
            lineColor(legColor), lineWidth(3f), lineOpacity(0.8f), lineDasharray(arrayOf(2f, 2f)),
        ),
    )
    style.addLayer(
        CircleLayer(L_GYMS, SRC_MARKS).withFilter(eq(get("kind"), literal("gym"))).withProperties(
            circleColor(color(GYM_PURPLE)), circleRadius(5f), circleStrokeColor(color(Color.WHITE)), circleStrokeWidth(1.5f),
        ),
    )
    style.addLayer(
        CircleLayer(L_CAMPS, SRC_MARKS).withFilter(eq(get("kind"), literal("camp"))).withProperties(
            circleColor(color(CAMP_GREEN)), circleRadius(7f), circleStrokeColor(color(Color.WHITE)), circleStrokeWidth(2f),
        ),
    )
    style.addLayer(
        CircleLayer(L_STOPS, SRC_MARKS).withFilter(eq(get("kind"), literal("stop"))).withProperties(
            circleColor(color(Color.parseColor("#212121"))), circleRadius(8f), circleStrokeColor(color(SEL_YELLOW)), circleStrokeWidth(3f),
        ),
    )
    style.addLayer(
        SymbolLayer(L_LABELS, SRC_MARKS).withFilter(all(eq(get("kind"), literal("camp")), neq(get("label"), literal("")))).withProperties(
            textField(get("label")), textFont(font), textSize(11f), textColor(color(CAMP_GREEN)),
            textHaloColor(color(Color.WHITE)), textHaloWidth(1.5f), textAnchor("bottom"), textOffset(arrayOf(0f, -0.7f)),
            textOptional(true),
        ),
    )
    style.addLayer(
        SymbolLayer(L_STOP_LABELS, SRC_MARKS).withFilter(eq(get("kind"), literal("stop"))).withProperties(
            textField(get("label")), textFont(font), textSize(13f), textColor(color(Color.parseColor("#212121"))),
            textHaloColor(color(Color.WHITE)), textHaloWidth(2f), textAnchor("top"), textOffset(arrayOf(0f, 0.9f)),
            textAllowOverlap(true),
        ),
    )
}
