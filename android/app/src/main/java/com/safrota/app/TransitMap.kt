package com.safrota.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.view.Gravity
import android.view.Surface
import android.view.WindowManager
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression.*
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

private const val STOPS = "sr-stops"
private const val NET = "sr-net"
private const val ROUTE = "sr-route"
private const val DOTS = "sr-dots"
private const val VEHICLES = "sr-vehicles"
private const val PICKED = "sr-picked"
private const val ME = "sr-me"
private const val ORIGIN = "sr-origin"
private const val SHOPS = "sr-shops"
private const val SHOP_ZOOM = 14.9
private const val CONE_IMG = "sr-cone"
private val EMPTY = FeatureCollection.fromFeatures(emptyList<Feature>())

private fun point(lat: Double, lon: Double) = Feature.fromGeometry(Point.fromLngLat(lon, lat))
private fun line(p: List<LatLon>) = Feature.fromGeometry(LineString.fromLngLats(p.map { Point.fromLngLat(it.lon, it.lat) }))

@Composable
fun TransitMap(s: UiState, locate: Int, bottom: Dp, onStop: (String) -> Unit, onVehicle: (String?) -> Unit, onHold: (Double, Double) -> Unit, modifier: Modifier = Modifier, offline: OfflineMaps, shops: suspend (Int, Int) -> List<Place>, onShop: (Place) -> Unit, onCenterIdle: (Double, Double) -> Unit = { _, _ -> }) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val pick by rememberUpdatedState(onStop)
    val hold by rememberUpdatedState(onHold)
    val follow by rememberUpdatedState(onVehicle)
    val open by rememberUpdatedState(onShop)
    val centerIdle by rememberUpdatedState(onCenterIdle)
    val currentScreen by rememberUpdatedState(s.screen)
    val pad by rememberUpdatedState(with(density) { bottom.roundToPx() })
    val dark = sr.dark
    val look = s.saved.mapLook
    val mapDark = when (look) { "light" -> false; "dark", "satellite" -> true; else -> dark }
    val view = remember { MapView(context).apply { onCreate(null) } }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    val activeStyle = remember { arrayOfNulls<Style>(1) }
    val headingRef = remember { FloatArray(1) { Float.NaN } }
    fun px(v: Int) = with(density) { v.dp.roundToPx() }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, context) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val rotSensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val accelSensor = if (rotSensor == null) sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) else null
        val magSensor = if (rotSensor == null) sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) else null
        val rotMat = FloatArray(9)
        val remapped = FloatArray(9)
        val orient = FloatArray(3)
        val accel = FloatArray(3)
        val mag = FloatArray(3)
        var hasAccel = false
        var hasMag = false
        var smoothed = Float.NaN
        var lastApplied = Float.NaN
        var lastApplyMs = 0L

        fun applyHeading(deg: Float) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val norm = ((deg % 360f) + 360f) % 360f
            smoothed = if (smoothed.isNaN()) norm else {
                val delta = ((norm - smoothed + 540f) % 360f) - 180f
                ((smoothed + delta * 0.2f) % 360f + 360f) % 360f
            }
            headingRef[0] = smoothed
            val diff = if (lastApplied.isNaN()) 360f else kotlin.math.abs(((smoothed - lastApplied + 540f) % 360f) - 180f)
            if (diff >= 2.5f && nowMs - lastApplyMs >= 50L) {
                lastApplied = smoothed
                lastApplyMs = nowMs
                activeStyle[0]?.takeIf { it.isFullyLoaded }?.getLayer("$ME-cone")?.setProperties(visibility("visible"), iconRotate(smoothed))
            }
        }

        val sensorListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val ok = when (event.sensor.type) {
                    Sensor.TYPE_ROTATION_VECTOR -> {
                        SensorManager.getRotationMatrixFromVector(rotMat, event.values)
                        true
                    }
                    Sensor.TYPE_ACCELEROMETER -> {
                        System.arraycopy(event.values, 0, accel, 0, 3); hasAccel = true
                        hasMag && SensorManager.getRotationMatrix(rotMat, null, accel, mag)
                    }
                    Sensor.TYPE_MAGNETIC_FIELD -> {
                        System.arraycopy(event.values, 0, mag, 0, 3); hasMag = true
                        hasAccel && SensorManager.getRotationMatrix(rotMat, null, accel, mag)
                    }
                    else -> false
                }
                if (!ok) return
                val rotation = if (Build.VERSION.SDK_INT >= 30) {
                    context.display?.rotation ?: Surface.ROTATION_0
                } else {
                    @Suppress("DEPRECATION")
                    (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
                }
                val mat = when (rotation) {
                    Surface.ROTATION_90 -> { SensorManager.remapCoordinateSystem(rotMat, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remapped); remapped }
                    Surface.ROTATION_180 -> { SensorManager.remapCoordinateSystem(rotMat, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, remapped); remapped }
                    Surface.ROTATION_270 -> { SensorManager.remapCoordinateSystem(rotMat, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remapped); remapped }
                    else -> rotMat
                }
                SensorManager.getOrientation(mat, orient)
                applyHeading(Math.toDegrees(orient[0].toDouble()).toFloat())
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        fun register() {
            if (rotSensor != null) sm.registerListener(sensorListener, rotSensor, SensorManager.SENSOR_DELAY_UI)
            else if (accelSensor != null && magSensor != null) {
                sm.registerListener(sensorListener, accelSensor, SensorManager.SENSOR_DELAY_UI)
                sm.registerListener(sensorListener, magSensor, SensorManager.SENSOR_DELAY_UI)
            }
        }
        fun unregister() = sm.unregisterListener(sensorListener)

        val observer = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> register()
                Lifecycle.Event.ON_PAUSE -> unregister()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) register()
        onDispose {
            lifecycle.removeObserver(observer)
            unregister()
        }
    }

    DisposableEffect(lifecycle, view) {
        val observer = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            view.onDestroy()
        }
    }

    var userMoved by remember { mutableStateOf(false) }
    var squares by remember { mutableStateOf(emptySet<Pair<Int, Int>>()) } // ekrandaki 1 km'lik kareler
    AndroidView(factory = {
        view.getMapAsync { m ->
            m.cameraPosition = CameraPosition.Builder().target(LatLng(39.0, 35.2)).zoom(4.6).build()
            m.uiSettings.apply {
                isLogoEnabled = false
                isCompassEnabled = false
                isTiltGesturesEnabled = false
                isRotateVelocityAnimationEnabled = false
                attributionGravity = Gravity.TOP or Gravity.START
                setAttributionMargins(px(10), px(100), 0, 0)
            }
            val reach = with(density) { 18.dp.toPx() }
            m.addOnMapClickListener { at ->
                if (currentScreen is Screen.PickOnMap) {
                    m.animateCamera(CameraUpdateFactory.newLatLng(at), 250)
                    return@addOnMapClickListener true
                }
                val p = m.projection.toScreenLocation(at)
                val bus = m.queryRenderedFeatures(RectF(p.x - reach, p.y - reach, p.x + reach, p.y + reach), "$VEHICLES-dot").firstOrNull { it.hasProperty("vid") }
                if (bus != null) { follow(bus.getStringProperty("vid")); return@addOnMapClickListener true }
                val hit = m.queryRenderedFeatures(RectF(p.x - reach, p.y - reach, p.x + reach, p.y + reach), STOPS, "sr-rail-stops", DOTS)
                    .filter { it.hasProperty("id") }
                    .minByOrNull { f -> (f.geometry() as Point).let { LatLng(it.latitude(), it.longitude()).distanceTo(at) } }
                hit?.getStringProperty("id")?.let { pick(it); return@addOnMapClickListener true }
                val shop = m.queryRenderedFeatures(RectF(p.x - reach, p.y - reach, p.x + reach, p.y + reach), SHOPS)
                    .minByOrNull { f -> (f.geometry() as Point).let { LatLng(it.latitude(), it.longitude()).distanceTo(at) } }
                if (shop != null) {
                    (shop.geometry() as Point).let { open(Place(shop.getStringProperty("name"), it.latitude(), it.longitude(), area = shop.getStringProperty("area"))) }
                    return@addOnMapClickListener true
                }
                val poi = m.queryRenderedFeatures(RectF(p.x - reach, p.y - reach, p.x + reach, p.y + reach), "poi_r1", "poi_r7", "poi_r20", "airport", "water_name_point_label")
                    .firstOrNull { f -> f.geometry() is Point && (f.getStringProperty("name:tr")?.isNotBlank() == true || f.getStringProperty("name")?.isNotBlank() == true) }
                if (poi != null) {
                    val name = poi.getStringProperty("name:tr")?.takeIf { it.isNotBlank() } ?: poi.getStringProperty("name")
                    (poi.geometry() as Point).let { open(Place(name, it.latitude(), it.longitude())) }
                    return@addOnMapClickListener true
                }
                if (currentScreen is Screen.Home || currentScreen is Screen.PlaceView) {
                    hold(at.latitude, at.longitude)
                    return@addOnMapClickListener true
                }
                false
            }
            m.addOnMapLongClickListener { at ->
                if (currentScreen is Screen.PickOnMap) {
                    m.animateCamera(CameraUpdateFactory.newLatLng(at), 250)
                    return@addOnMapLongClickListener true
                }
                hold(at.latitude, at.longitude)
                true
            }
            // Kullanıcı haritayı kendisi kaydırınca izleme bırakılır.
            m.addOnCameraMoveStartedListener {
                if (it == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                    userMoved = true
                    follow(null)
                }
            }
            m.addOnCameraIdleListener {
                if (currentScreen is Screen.PickOnMap) {
                    m.cameraPosition.target?.let { centerIdle(it.latitude, it.longitude) }
                }
                val b = m.projection.visibleRegion.latLngBounds
                fun hundredth(d: Double) = (d * 100).toInt()
                squares = if (m.cameraPosition.zoom < SHOP_ZOOM) emptySet()
                    else (hundredth(b.latitudeSouth)..hundredth(b.latitudeNorth)).flatMap { y -> (hundredth(b.longitudeWest)..hundredth(b.longitudeEast)).map { y to it } }.take(12).toSet()
            }
            map = m
        }
        view
    }, modifier = modifier)

    var shownStyle by remember { mutableStateOf<String?>(null) }
    val offlineVersion by offline.version.collectAsStateWithLifecycle()
    val activeOfflineId = remember(
        s.city?.id,
        s.me?.let { (it.lat * 10).toInt() to (it.lon * 10).toInt() },
        offlineVersion,
    ) { offline.activeProvinceId(s.city?.id, s.me) }
    LaunchedEffect(map, dark, look, activeOfflineId) {
        val m = map ?: return@LaunchedEffect
        val json = offline.style(dark, s.city?.id, look, s.me)
        if (json == shownStyle) return@LaunchedEffect
        shownStyle = json
        activeStyle[0] = null
        style = null
        m.setStyle(Style.Builder().fromJson(json)) { st ->
            addLayers(st, mapDark)
            activeStyle[0] = st
            if (!headingRef[0].isNaN()) st.getLayer("$ME-cone")?.setProperties(visibility("visible"), iconRotate(headingRef[0]))
            style = st
        }
    }

    // Şehir değişince oraya git; konum şehirdeyse kullanıcının yanına.
    var placed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(map, s.city?.id, s.me != null) {
        val m = map ?: return@LaunchedEffect
        val c = s.city ?: return@LaunchedEffect
        val me = s.me?.takeIf { meters(it.lat, it.lon, c.center[0], c.center[1]) < 80_000 }
        val key = c.id + if (me != null) "+" else ""
        if (placed == key || (placed != null && placed == c.id && (s.screen != Screen.Home || userMoved))) return@LaunchedEffect
        placed = key
        userMoved = false
        m.setPadding(0, 0, 0, pad)
        val at = me?.let { LatLng(it.lat, it.lon) } ?: LatLng(c.center[0], c.center[1])
        m.moveCamera(CameraUpdateFactory.newLatLngZoom(at, if (me != null) 15.0 else if (c.id == "tcdd") 5.0 else 12.0))
    }
    LaunchedEffect(map, bottom) { map?.setPadding(0, 0, 0, pad) }
    LaunchedEffect(map, s.screen) {
        if (s.screen is Screen.PickOnMap) {
            val m = map ?: return@LaunchedEffect
            val target = m.cameraPosition.target ?: return@LaunchedEffect
            delay(50)
            m.setPadding(0, 0, 0, pad)
            m.animateCamera(CameraUpdateFactory.newLatLngZoom(target, maxOf(m.cameraPosition.zoom, 16.5)), 350)
            centerIdle(target.latitude, target.longitude)
        }
    }
    LaunchedEffect(locate) {
        val me = s.me
        if (locate > 0 && me != null) map?.animateCamera(
            CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder().target(LatLng(me.lat, me.lon)).zoom(15.5).bearing(0.0).build()
            )
        )
    }

    fun source(id: String) = style?.takeIf { it.isFullyLoaded }?.getSourceAs<GeoJsonSource>(id)
    LaunchedEffect(style, s.stopsGeoJson) { source(STOPS)?.let { if (s.stopsGeoJson == null) it.setGeoJson(EMPTY) else it.setGeoJson(s.stopsGeoJson) } }
    LaunchedEffect(style, s.network) {
        if (style?.isFullyLoaded != true) return@LaunchedEffect
        val fc = withContext(Dispatchers.Default) {
            FeatureCollection.fromFeatures(s.network?.lines.orEmpty().mapNotNull { l ->
                val p = decode(l.shape).ifEmpty { l.stops.map { LatLon(it[1], it[0]) } }
                if (p.size < 2) null else line(p).apply { addStringProperty("color", lineHex(l.color, l.mode, l.id)); addStringProperty("name", l.short); addStringProperty("mode", l.mode) }
            })
        }
        source(NET)?.setGeoJson(fc)
    }
    LaunchedEffect(style, s.me) { source(ME)?.setGeoJson(s.me?.let { FeatureCollection.fromFeature(point(it.lat, it.lon)) } ?: EMPTY) }

    // Yaklaşınca dükkânlar, okullar, kurumlar görünür; hat veya rota açıkken gizlenir.
    LaunchedEffect(style, squares, s.route, s.line?.id) {
        val focus = s.route != null || s.line != null
        val st = style?.takeIf { it.isFullyLoaded } ?: return@LaunchedEffect
        fun basePois(vis: String) {
            if (!st.isFullyLoaded) return
            for (id in listOf("poi_r1", "poi_r7", "poi_r20")) st.getLayer(id)?.setProperties(visibility(vis))
        }
        st.getLayer(SHOPS)?.setProperties(visibility(if (focus) "none" else "visible"))
        if (focus || squares.isEmpty()) {
            basePois("visible")
            return@LaunchedEffect
        }
        delay(250) // harita hızlı kaydırılırken her kare sorulmasın
        val all = squares.flatMap { (y, x) -> shops(y, x) }
        if (!st.isFullyLoaded) return@LaunchedEffect
        if (all.isEmpty()) {
            basePois("visible")
            return@LaunchedEffect
        }
        source(SHOPS)?.setGeoJson(FeatureCollection.fromFeatures(all.mapIndexed { i, p -> point(p.lat, p.lon).apply { addStringProperty("name", p.name); addStringProperty("area", p.area); addNumberProperty("rank", i) } }))
        // Zemindeki küçük dükkân ve eski POI yazıları aynı yerleri ikinci kez veya güncel olmayan adla yazmasın.
        basePois("none")
    }

    // Seçili durak, yer, başlangıç ve varış noktaları
    val place = (s.screen as? Screen.PlaceView)?.place
    val origin = s.route?.legs?.firstOrNull()?.from?.let { LatLon(it.lat, it.lon) }
    val spot = s.stop?.let { LatLon(it.lat, it.lon) } ?: place?.let { LatLon(it.lat, it.lon) } ?: s.route?.legs?.lastOrNull()?.to?.let { LatLon(it.lat, it.lon) }
    LaunchedEffect(style, origin) { source(ORIGIN)?.setGeoJson(origin?.let { FeatureCollection.fromFeature(point(it.lat, it.lon)) } ?: EMPTY) }
    LaunchedEffect(style, spot) { source(PICKED)?.setGeoJson(spot?.let { FeatureCollection.fromFeature(point(it.lat, it.lon)) } ?: EMPTY) }
    LaunchedEffect(map, s.stop?.id, place?.lat, place?.lon) {
        val at = s.stop?.let { LatLng(it.lat, it.lon) } ?: place?.let { LatLng(it.lat, it.lon) } ?: return@LaunchedEffect
        val m = map ?: return@LaunchedEffect
        m.animateCamera(CameraUpdateFactory.newLatLngZoom(at, maxOf(m.cameraPosition.zoom, 15.5)))
    }

    // Seçili hat veya rota (katman çizimi)
    val dir = s.line?.dirs?.getOrNull(s.dir)
    LaunchedEffect(style, s.line?.id, s.dir, s.route) {
        if (style?.isFullyLoaded != true) return@LaunchedEffect
        val lines = ArrayList<Feature>(); val stops = ArrayList<Feature>()
        withContext(Dispatchers.Default) {
            val r = s.route
            if (r != null) r.legs.forEachIndexed { idx, l ->
                val p = decode(l.shape).ifEmpty { listOf(LatLon(l.from.lat, l.from.lon), LatLon(l.to.lat, l.to.lon)) }
                val c = if (l.isRide) legHex(r, idx) else if (mapDark) "#CBD5E1" else "#334155"
                if (p.size > 1) lines += line(p).apply { addStringProperty("color", c); addStringProperty("kind", l.kind) }
                if (l.isRide) {
                    val nextRide = r.legs.drop(idx + 1).firstOrNull { it.isRide }
                    val rideStops = listOf(l.from) + l.stops + l.to
                    val lineLabel = if (metrobus(l.lineId)) "Metrobüs" else l.line
                    rideStops.forEachIndexed { i, st ->
                        val isFirst = i == 0
                        val isLast = i == rideStops.lastIndex
                        val skipTransferDup = isLast && nextRide != null && (
                            (st.id != null && st.id == nextRide.from.id) ||
                                meters(st.lat, st.lon, nextRide.from.lat, nextRide.from.lon) < 40.0
                            )
                        if (!skipTransferDup) {
                            stops += point(st.lat, st.lon).apply {
                                addStringProperty("color", c)
                                addBooleanProperty("big", isFirst || isLast)
                                addStringProperty("name", st.name)
                                addStringProperty("label", if (isFirst && lineLabel.isNotBlank()) "$lineLabel · ${st.name}" else st.name)
                                st.id?.let { addStringProperty("id", it) }
                            }
                        }
                    }
                }
            } else if (dir != null) {
                val c = lineHex(s.line!!.color, s.line.mode, s.line.id)
                val p = decode(dir.shape).ifEmpty { dir.stops.map { LatLon(it.lat, it.lon) } }
                if (p.size > 1) lines += line(p).apply { addStringProperty("color", c); addStringProperty("kind", "ride") }
                dir.stops.forEachIndexed { i, st ->
                    stops += point(st.lat, st.lon).apply {
                        addStringProperty("color", c)
                        addBooleanProperty("big", i == 0 || i == dir.stops.lastIndex)
                        addStringProperty("name", st.name)
                        addStringProperty("label", st.name)
                        addStringProperty("id", st.id)
                    }
                }
            }
        }
        val st = style?.takeIf { it.isFullyLoaded } ?: return@LaunchedEffect
        st.getSourceAs<GeoJsonSource>(ROUTE)?.setGeoJson(FeatureCollection.fromFeatures(lines))
        st.getSourceAs<GeoJsonSource>(DOTS)?.setGeoJson(FeatureCollection.fromFeatures(stops))
        // Bir hat veya rota açıkken diğerleri geri çekilir.
        val focus = lines.isNotEmpty()
        st.getLayer(NET)?.setProperties(lineOpacity(if (focus) 0.18f else 0.9f))
        st.getLayer("$NET-edge")?.setProperties(lineOpacity(if (focus) 0.12f else 0.7f))
        st.getLayer("$NET-sea")?.setProperties(visibility(if (focus) "none" else "visible"))
        st.getLayer("sr-rail-stops")?.setProperties(circleOpacity(if (focus) 0f else 1f), circleStrokeOpacity(if (focus) 0f else 1f))
        st.getLayer(STOPS)?.setProperties(visibility(if (focus) "none" else "visible"))
        st.getLayer("sr-stop-names")?.setProperties(visibility(if (focus) "none" else "visible"))
    }
    // Seçili hat veya rota için kamerayı sığdır (stil yenilenince veya yürüyüş çizgisi gelince kamerayı geri zıplatmaz).
    val latestFollow by rememberUpdatedState(s.follow)
    val routeKey = s.route?.let { it.start to it.end }
    LaunchedEffect(map, s.line?.id, s.dir, routeKey) {
        if (latestFollow != null) return@LaunchedEffect
        val all = withContext(Dispatchers.Default) {
            val pts = ArrayList<LatLng>()
            val r = s.route
            if (r != null) r.legs.forEach { l ->
                val p = decode(l.shape).ifEmpty { listOf(LatLon(l.from.lat, l.from.lon), LatLon(l.to.lat, l.to.lon)) }
                p.mapTo(pts) { LatLng(it.lat, it.lon) }
            } else if (dir != null) {
                val p = decode(dir.shape).ifEmpty { dir.stops.map { LatLon(it.lat, it.lon) } }
                p.mapTo(pts) { LatLng(it.lat, it.lon) }
            }
            pts
        }
        if (all.size > 1 && latestFollow == null) runCatching { map?.animateCamera(CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().includes(all).build(), px(36), px(110), px(36), pad + px(28))) }
    }
    // İzlenen araç: araç ve durağım birlikte görünür; yaklaştıkça harita da yaklaşır.
    LaunchedEffect(map, s.follow, s.vehicles, s.approach?.stop?.id) {
        val v = s.vehicles?.vehicles?.firstOrNull { it.id == s.follow } ?: return@LaunchedEffect
        val at = LatLng(v.lat, v.lon)
        val stop = s.approach?.takeIf { it.stopsAway >= 0 }?.stop
        val update = if (stop != null && meters(v.lat, v.lon, stop.lat, stop.lon) in 150.0..8_000.0)
            CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().include(at).include(LatLng(stop.lat, stop.lon)).build(), px(56), px(130), px(56), pad + px(48))
        else CameraUpdateFactory.newLatLngZoom(at, 15.5)
        runCatching { map?.animateCamera(update, 900) }
    }
    val hot = s.follow ?: s.approach?.vehicle?.id
    LaunchedEffect(style, s.vehicles, s.dir, hot) {
        val head = if (s.dir == 0) "G" else "D"
        val list = s.vehicles?.vehicles.orEmpty()
        // İETT'de her araç yönünü bildirir; diğer yöndekiler soluk çizilir.
        source(VEHICLES)?.setGeoJson(FeatureCollection.fromFeatures(list.map { v -> point(v.lat, v.lon).apply { addStringProperty("line", s.line?.short ?: ""); addStringProperty("vid", v.id); addBooleanProperty("hot", v.id == hot); addNumberProperty("o", if (v.dir == null || v.dir == head || v.id == hot) 1f else 0.55f) } }))
    }
}

private fun createConeBitmap(dark: Boolean): Bitmap {
    val size = 160
    val center = size / 2f
    val radius = 76f
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val baseColor = if (dark) android.graphics.Color.parseColor("#8AA8FF") else android.graphics.Color.parseColor("#2F6BFF")
    val r = android.graphics.Color.red(baseColor)
    val g = android.graphics.Color.green(baseColor)
    val b = android.graphics.Color.blue(baseColor)
    val startColor = android.graphics.Color.argb(if (dark) 115 else 95, r, g, b)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(center, center, radius, startColor, android.graphics.Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }
    val rect = RectF(center - radius, center - radius, center + radius, center + radius)
    canvas.drawArc(rect, -125f, 70f, true, paint)
    return bmp
}

private fun addLayers(st: Style, dark: Boolean) {
    val surface = if (dark) "#111A30" else "#FFFFFF"
    val ink = if (dark) "#EAF0FF" else "#111C3D"
    val bus = if (dark) "#8AA8FF" else "#1C45C2"
    listOf(NET, STOPS, ROUTE, DOTS, ORIGIN, PICKED, VEHICLES, ME, SHOPS).forEach { st.addSource(GeoJsonSource(it, EMPTY)) }
    st.addImage(CONE_IMG, createConeBitmap(dark))
    val bold = arrayOf("NotoSans-Bold"); val regular = arrayOf("NotoSans-Regular")
    // Yer adları hat çizgilerinin üstünde okunur kalsın diye çizgiler ilk yazı katmanının altına girer.
    val firstLabel = st.layers.firstOrNull { it is SymbolLayer }?.id
    fun under(l: org.maplibre.android.style.layers.Layer) = if (firstLabel != null) st.addLayerBelow(l, firstLabel) else st.addLayer(l)
    val land = neq(get("mode"), literal("ferry"))
    val round = arrayOf(lineCap("round"), lineJoin("round"))
    under(LineLayer("$NET-edge", NET).withProperties(lineColor(surface), lineWidth(interpolate(linear(), zoom(), stop(9, 2.5f), stop(15, 8f))), lineOpacity(0.7f), *round).withFilter(land))
    under(LineLayer(NET, NET).withProperties(lineColor(get("color")), lineWidth(interpolate(linear(), zoom(), stop(9, 1.6f), stop(15, 5f))), *round).withFilter(land))
    under(LineLayer("$NET-sea", NET).withProperties(lineColor(get("color")), lineWidth(1.4f), lineDasharray(arrayOf(3f, 2.5f)), lineOpacity(0.55f)).withFilter(not(land)))
    under(LineLayer("$ROUTE-edge", ROUTE).withProperties(lineColor(surface), lineWidth(10f), *round).withFilter(eq(get("kind"), "ride")))
    under(LineLayer(ROUTE, ROUTE).withProperties(lineColor(get("color")), lineWidth(6.5f), *round).withFilter(eq(get("kind"), "ride")))
    under(LineLayer("$ROUTE-walk-edge", ROUTE).withProperties(lineColor(surface), lineWidth(8f), lineOpacity(0.85f), *round).withFilter(eq(get("kind"), "walk")))
    under(LineLayer("$ROUTE-walk", ROUTE).withProperties(lineColor(get("color")), lineWidth(4.5f), lineCap("round"), lineDasharray(arrayOf(1.2f, 1.6f))).withFilter(eq(get("kind"), "walk")))

    // Simge yerine adının yanında küçük nokta; sokak ve durak adları önceliklidir.
    under(SymbolLayer(SHOPS, SHOPS).withProperties(
        textField(concat(literal("•\n"), get("name"))), textFont(regular), textSize(11.5f), textColor(if (dark) "#A9B6D6" else "#4A5777"), textHaloColor(surface), textHaloWidth(1.4f),
        textAnchor("top"), textOffset(arrayOf(0f, -0.6f)), textLineHeight(1.05f), textMaxWidth(9f), textPadding(8f), symbolSortKey(get("rank")),
    ).apply { minZoom = SHOP_ZOOM.toFloat() })
    val isBus = eq(get("mode"), literal("bus"))
    st.addLayer(CircleLayer(STOPS, STOPS).withProperties(
        circleColor(surface), circleStrokeColor(bus),
        circleRadius(interpolate(linear(), zoom(), stop(13.5, 2f), stop(17, 6f))), circleStrokeWidth(interpolate(linear(), zoom(), stop(13.5, 1.2f), stop(17, 3f))),
    ).withFilter(isBus).apply { minZoom = 13.6f })
    st.addLayer(CircleLayer("sr-rail-stops", STOPS).withProperties(
        circleColor(surface), circleStrokeColor(ink),
        circleRadius(interpolate(linear(), zoom(), stop(10, 1.6f), stop(16, 7f))), circleStrokeWidth(interpolate(linear(), zoom(), stop(10, 1f), stop(16, 3f))),
    ).withFilter(not(isBus)).apply { minZoom = 10f })
    st.addLayer(SymbolLayer("sr-stop-names", STOPS).withProperties(
        textField(get("name")), textFont(switchCase(isBus, literal(regular), literal(bold))), textSize(switchCase(isBus, literal(12f), literal(13f))), textColor(ink), textHaloColor(surface), textHaloWidth(1.6f),
        textAnchor("top"), textOffset(arrayOf(0f, 0.8f)), textMaxWidth(9f), textOptional(true),
    ).withFilter(any(not(isBus), gte(zoom(), literal(16)))).apply { minZoom = 12.8f })
    val big = eq(get("big"), literal(true))
    st.addLayer(CircleLayer(DOTS, DOTS).withProperties(
        circleColor(surface), circleStrokeColor(get("color")), circleRadius(switchCase(big, literal(8.5f), literal(4f))), circleStrokeWidth(switchCase(big, literal(4f), literal(2f))),
    ))
    st.addLayer(SymbolLayer("$DOTS-names", DOTS).withProperties(
        textField(coalesce(get("label"), get("name"))), textFont(bold), textSize(switchCase(big, literal(13.5f), literal(11.5f))), textColor(ink), textHaloColor(surface), textHaloWidth(1.8f), textAnchor("top"), textOffset(arrayOf(0f, 0.9f)), textMaxWidth(9f), textOptional(true), textAllowOverlap(false),
        symbolSortKey(switchCase(big, literal(0), literal(1))),
    ))
    st.addLayer(CircleLayer(ORIGIN, ORIGIN).withProperties(circleColor(if (dark) "#4ADE80" else "#16A34A"), circleRadius(8f), circleStrokeColor(surface), circleStrokeWidth(3.5f)))
    st.addLayer(CircleLayer(PICKED, PICKED).withProperties(circleColor(if (dark) "#FF8B75" else "#C8371F"), circleRadius(9f), circleStrokeColor(surface), circleStrokeWidth(4f)))
    val live = if (dark) "#45D0D6" else "#007A83"
    st.addLayer(CircleLayer("$VEHICLES-dot", VEHICLES).withProperties(circleColor(switchCase(eq(get("hot"), literal(true)), color(android.graphics.Color.parseColor(if (dark) "#FF8B75" else "#C8371F")), color(android.graphics.Color.parseColor(live)))), circleRadius(switchCase(eq(get("hot"), literal(true)), literal(20f), literal(16f))), circleStrokeColor(surface), circleStrokeWidth(2.5f), circleOpacity(get("o")), circleStrokeOpacity(get("o"))))
    st.addLayer(SymbolLayer(VEHICLES, VEHICLES).withProperties(textField(get("line")), textFont(bold), textSize(11.5f), textColor(if (dark) "#0B1636" else "#FFFFFF"), textAllowOverlap(true), textIgnorePlacement(true)))
    st.addLayer(SymbolLayer("$ME-cone", ME).withProperties(
        iconImage(CONE_IMG), iconRotationAlignment("map"), iconPitchAlignment("map"),
        iconAllowOverlap(true), iconIgnorePlacement(true), iconAnchor("center"), iconSize(0.75f), visibility("none"),
    ))
    st.addLayer(CircleLayer("$ME-glow", ME).withProperties(circleColor(bus), circleRadius(20f), circleOpacity(0.16f)))
    st.addLayer(CircleLayer(ME, ME).withProperties(circleColor(if (dark) "#8AA8FF" else "#2F6BFF"), circleRadius(7.5f), circleStrokeColor("#FFFFFF"), circleStrokeWidth(3f)))
}
