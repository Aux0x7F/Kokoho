package org.tucsoncommunity.kokoho.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.location.Location
import android.os.Bundle
import org.tucsoncommunity.kokoho.util.Permissions
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.WellKnownTileServer
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponent
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.LocationComponentOptions
import org.maplibre.android.location.OnCameraTrackingChangedListener
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LayoutPropertyValue
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PaintPropertyValue
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.PropertyValue
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.tucsoncommunity.kokoho.util.Prefs

/**
 * Coordinates live MapLibre GL surface ownership across activities so drilling into
 * detail views never stacks multiple live native GL contexts or defers teardown to GC finalizers.
 */
internal object MapSurfaceLease {
    private val lock = Any()
    private var activeDetailOwnerId: String? = null
    private var activeDetailTeardown: (() -> Unit)? = null

    fun acquireDetailSurface(ownerId: String, teardown: () -> Unit) {
        val prevTeardown: (() -> Unit)? = synchronized(lock) {
            val prev = if (activeDetailOwnerId != null && activeDetailOwnerId != ownerId) {
                activeDetailTeardown
            } else {
                null
            }
            activeDetailOwnerId = ownerId
            activeDetailTeardown = teardown
            prev
        }
        if (prevTeardown != null) {
            runOnUiThread(prevTeardown)
        }
    }

    fun releaseDetailSurface(ownerId: String) {
        synchronized(lock) {
            if (activeDetailOwnerId == ownerId) {
                activeDetailOwnerId = null
                activeDetailTeardown = null
            }
        }
    }

    internal fun activeDetailOwnerForTest(): String? = synchronized(lock) { activeDetailOwnerId }

    internal fun resetForTest() {
        synchronized(lock) {
            activeDetailOwnerId = null
            activeDetailTeardown = null
        }
    }

    private fun runOnUiThread(block: () -> Unit) {
        val mainLooper = runCatching { android.os.Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && android.os.Looper.myLooper() != mainLooper) {
            android.os.Handler(mainLooper).post { runCatching(block) }
        } else {
            runCatching(block)
        }
    }
}

/** [MapEngine] on MapLibre with OpenFreeMap's vector maps (free, no account, no key). */
internal class MapLibreEngine(private val context: Context) : MapEngine {

    companion object {
        /** Passive stationary hold duration for dropping a map point (longer than stock 400ms to prevent accidental drops while panning). */
        const val POINT_DROP_HOLD_MS = 750L

        /** Parses optional `"minzoom"` and `"maxzoom"` bounds from a style layer JSON object. */
        internal fun parseLayerZoomBounds(json: JSONObject): Pair<Float?, Float?> {
            val minZ = if (json.has("minzoom") && !json.isNull("minzoom")) json.getDouble("minzoom").toFloat() else null
            val maxZ = if (json.has("maxzoom") && !json.isNull("maxzoom")) json.getDouble("maxzoom").toFloat() else null
            return minZ to maxZ
        }
        /** Self-hosted first-party vector & satellite map styles served by Kokoho Hub. */
        fun lightStyleUri(context: Context): String =
            "${org.tucsoncommunity.kokoho.posture.KokohoHubClient.hubUrl(context).trimEnd('/')}/tiles/styles/light.json"
        fun darkStyleUri(context: Context): String =
            "${org.tucsoncommunity.kokoho.posture.KokohoHubClient.hubUrl(context).trimEnd('/')}/tiles/styles/fiord.json"
        fun satelliteStyleUri(context: Context): String =
            "${org.tucsoncommunity.kokoho.posture.KokohoHubClient.hubUrl(context).trimEnd('/')}/tiles/styles/satellite.json"
        const val CREDIT = "© OpenMapTiles © OpenStreetMap · USGS National Map"
        private const val BUILDINGS = "rf-buildings-3d"
        /** A clear picture, for the puck layers that must show nothing. */
        private const val BLANK = "rf-puck-blank"
        private const val GRASS = "rf-night-grass"
        /** Style properties whose value is a plain array, not an expression. */
        private val ARRAY_PROPERTIES = setOf("text-font", "text-offset", "icon-offset", "line-dasharray", "text-variable-anchor", "text-translate", "icon-translate", "circle-translate", "fill-translate", "line-translate")

        /** MapLibre's one-time set-up: always force OpenGL since MapLibre Vulkan surface recreation crashes on app switch. */
        internal fun start(context: Context) {
            MapLibre.getInstance(context.applicationContext, null, WellKnownTileServer.MapLibre, org.maplibre.android.RenderingEngine.Type.OPENGL)
        }

        /**
         * Creates MapLibre options with TextureView rendering enabled (`textureMode(true)`) so
         * Activity stops never deadlock on `MapLibreSurfaceView$RenderThread.surfaceDestroyed()`.
         */
        internal fun createMapOptions(context: Context): MapLibreMapOptions =
            MapLibreMapOptions.createFromAttributes(context).textureMode(true)

        /** A style JSON value as MapLibre wants it: expressions, float numbers, typed arrays. */
        internal fun value(name: String, v: Any?): Any? = when {
            v is JSONArray && name in ARRAY_PROPERTIES ->
                if (v.length() > 0 && v.get(0) is String) Array(v.length()) { v.getString(it) }
                else Array(v.length()) { v.getDouble(it).toFloat() }
            v is JSONArray -> Expression.Converter.convert(v.toString())
            v is Number -> v.toFloat()
            else -> v
        }
    }

    override val provider = MapEngine.Provider.OPENFREEMAP
    override val credit = CREDIT
    override val labelFont = listOf("Noto Sans Regular")

    init { start(context) }

    internal val mapOptions: MapLibreMapOptions = createMapOptions(context)
    override val view = MapView(context, mapOptions)
    private var map: MapLibreMap? = null
    private var isDarkStyle: Boolean = true
    private var buildings3dEnabled: Boolean = Prefs.mapBuildings3d(context)
    private var resumed: Boolean = false
    private var paused: Boolean = false
    private var stopped: Boolean = false
    private var destroyed: Boolean = false
    internal val isPausedForTest: Boolean get() = paused
    private val registeredSourceIds = LinkedHashSet<String>()
    private val registeredImageIds = LinkedHashSet<String>()
    private var cameraMoveStartedListener: MapLibreMap.OnCameraMoveStartedListener? = null
    private var cameraMoveListener: MapLibreMap.OnCameraMoveListener? = null
    private var cameraIdleListener: MapLibreMap.OnCameraIdleListener? = null
    private var mapClickListener: MapLibreMap.OnMapClickListener? = null
    private var cameraTrackingChangedListener: OnCameraTrackingChangedListener? = null
    private var holdRunnable: Runnable? = null

    override var onCameraMove: (() -> Unit)? = null
    override var onIdle: (() -> Unit)? = null
    override var onClick: ((Float, Float) -> Unit)? = null
    override var onLongClick: ((Double, Double) -> Unit)? = null
    override var onUserGesture: (() -> Unit)? = null
    override var onFollowDismissed: (() -> Unit)? = null

    override fun onCreate(state: Bundle?) {
        if (!destroyed) view.onCreate(state)
    }
    override fun onStart() {
        if (destroyed) return
        stopped = false
        view.onStart()
    }
    override fun onResume() {
        if (destroyed || resumed) return
        resumed = true
        paused = false
        stopped = false
        view.onResume()
    }
    override fun onPause() {
        if (destroyed || paused) return
        paused = true
        resumed = false
        runCatching { view.onPause() }
    }
    override fun onStop() {
        if (destroyed || stopped) return
        if (!paused) {
            paused = true
            resumed = false
            runCatching { view.onPause() }
        }
        stopped = true
        runCatching { view.onStop() }
    }
    override fun onLowMemory() {
        if (!destroyed) runCatching { view.onLowMemory() }
    }
    override fun onSaveInstanceState(out: Bundle) {
        if (!destroyed) runCatching { view.onSaveInstanceState(out) }
    }
    override fun onDestroy() {
        if (destroyed) return
        destroyed = true
        val teardown = {
            reapply?.let { view.removeCallbacks(it) }
            reapply = null
            holdRunnable?.let { view.removeCallbacks(it) }
            holdRunnable = null
            view.setOnTouchListener(null)
            onCameraMove = null
            onIdle = null
            onClick = null
            onLongClick = null
            onUserGesture = null
            onFollowDismissed = null
            if (!paused) {
                paused = true
                resumed = false
                runCatching { view.onPause() }
            }
            if (!stopped) {
                stopped = true
                runCatching { view.onStop() }
            }
            val m = map
            if (m != null) {
                cameraMoveStartedListener?.let { runCatching { m.removeOnCameraMoveStartedListener(it) } }
                cameraMoveListener?.let { runCatching { m.removeOnCameraMoveListener(it) } }
                cameraIdleListener?.let { runCatching { m.removeOnCameraIdleListener(it) } }
                mapClickListener?.let { runCatching { m.removeOnMapClickListener(it) } }
                cameraTrackingChangedListener?.let { l ->
                    runCatching { component()?.removeOnCameraTrackingChangedListener(l) }
                }
                val s = runCatching { m.style?.takeIf { it.isFullyLoaded } }.getOrNull()
                if (s != null) {
                    for (srcId in registeredSourceIds) {
                        runCatching {
                            s.getSourceAs<GeoJsonSource>(srcId)
                                ?.setGeoJson("""{"type":"FeatureCollection","features":[]}""")
                        }
                    }
                    for (imgId in registeredImageIds) {
                        runCatching { s.removeImage(imgId) }
                    }
                    markerName?.let { runCatching { s.removeImage(it) } }
                    runCatching { s.removeImage(BLANK) }
                }
            }
            registeredSourceIds.clear()
            registeredImageIds.clear()
            cameraMoveStartedListener = null
            cameraMoveListener = null
            cameraIdleListener = null
            mapClickListener = null
            cameraTrackingChangedListener = null
            marker = null
            markerName = null
            map = null
            runCatching { view.onDestroy() }
        }
        val mainLooper = runCatching { android.os.Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && android.os.Looper.myLooper() != mainLooper) {
            android.os.Handler(mainLooper).post { teardown() }
        } else {
            teardown()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun whenReady(ready: () -> Unit) {
        view.getMapAsync { m ->
            if (destroyed) return@getMapAsync
            map = m
            m.uiSettings.isCompassEnabled = false
            m.uiSettings.isLogoEnabled = false
            m.uiSettings.isAttributionEnabled = false // the credit line on the map instead
            m.uiSettings.isRotateGesturesEnabled = true // two-finger pinch rotation
            m.uiSettings.isTiltGesturesEnabled = true
            val moveStartL = MapLibreMap.OnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) onUserGesture?.invoke()
            }
            val moveL = MapLibreMap.OnCameraMoveListener { onCameraMove?.invoke() }
            val idleL = MapLibreMap.OnCameraIdleListener { onIdle?.invoke() }
            val clickL = MapLibreMap.OnMapClickListener { at ->
                val p = m.projection.toScreenLocation(at)
                onClick?.invoke(p.x, p.y)
                false
            }
            cameraMoveStartedListener = moveStartL
            cameraMoveListener = moveL
            cameraIdleListener = idleL
            mapClickListener = clickL
            m.addOnCameraMoveStartedListener(moveStartL)
            m.addOnCameraMoveListener(moveL)
            m.addOnCameraIdleListener(idleL)
            m.addOnMapClickListener(clickL)
            // Passive ~750ms stationary single-finger hold detector for dropping a point without interfering with MapLibre gestures.
            val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat()
            var downX = 0f
            var downY = 0f
            var holdPending = false
            val holdTask = Runnable {
                if (!holdPending || destroyed) return@Runnable
                holdPending = false
                val handler = onLongClick ?: return@Runnable
                val latLng = runCatching { m.projection.fromScreenLocation(PointF(downX, downY)) }.getOrNull() ?: return@Runnable
                view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                handler.invoke(latLng.latitude, latLng.longitude)
            }
            holdRunnable = holdTask
            view.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = ev.x
                        downY = ev.y
                        holdPending = true
                        view.removeCallbacks(holdTask)
                        view.postDelayed(holdTask, POINT_DROP_HOLD_MS)
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        if (holdPending && (kotlin.math.abs(ev.x - downX) > touchSlop || kotlin.math.abs(ev.y - downY) > touchSlop)) {
                            holdPending = false
                            view.removeCallbacks(holdTask)
                        }
                    }
                    android.view.MotionEvent.ACTION_POINTER_DOWN,
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        holdPending = false
                        view.removeCallbacks(holdTask)
                    }
                }
                false // always pass event through to MapLibre
            }
            ready()
        }
    }

    // ---- style ----

    override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) {
        val m = map ?: return
        val sat = Prefs.mapSatellite(context)
        isDarkStyle = dark || sat
        buildings3dEnabled = Prefs.mapBuildings3d(context)
        val uri = when {
            sat -> satelliteStyleUri(context)
            dark -> darkStyleUri(context)
            else -> lightStyleUri(context)
        }
        m.setStyle(Style.Builder().fromUri(uri)) { style ->
            if (dark && !sat) runCatching { nightTweaks(style) }
            runCatching { syncBuildings3d(style, dark || sat, buildings3dEnabled) }
            addMarkerImage(style)
            loaded(true)
        }
    }

    /**
     * High-contrast dark tactical basemap tweaks on OpenFreeMap's vector tiles:
     *  - Deep navy-slate ground (`#121824`) so semi-transparent agency bubbles & labels stand out cleanly.
     *  - Distinctly lighter street hierarchy (`#3A4B6E` minor roads, `#64748B` major arterials,
     *    `#94A3B8` motorways with `#1E293B` casings) so streets are effortlessly readable through 50% bubbles.
     *  - Crisp bright street & place labels (`#F1F5F9` / `#FFFFFF` with `#0B0F17` halo).
     */
    private fun nightTweaks(style: Style) {
        style.getLayer("background")?.setProperties(PropertyFactory.backgroundColor("#121824"))
        style.getLayer("water")?.setProperties(PropertyFactory.fillColor("#0A192F"))
        style.getLayer("waterway")?.setProperties(PropertyFactory.lineColor("#112240"), PropertyFactory.lineOpacity(0.85f))
        style.getLayer("landuse_residential")?.setProperties(PropertyFactory.fillColor("#182132"), PropertyFactory.fillOpacity(0.65f))
        style.getLayer("park")?.setProperties(PropertyFactory.fillColor("#132A23"), PropertyFactory.fillOpacity(0.75f))
        style.getLayer("park_outline")?.setProperties(PropertyFactory.lineColor("#1F4538"))
        style.getLayer("landcover_wood")?.setProperties(PropertyFactory.fillColor("#132A23"),
            PropertyFactory.fillOpacity(Expression.interpolate(Expression.linear(), Expression.zoom(),
                Expression.stop(8, 0.35f), Expression.stop(12, 0.65f))))
        style.getLayer("building")?.setProperties(PropertyFactory.fillColor("#1E293B"), PropertyFactory.fillOpacity(0.75f))
        addPlaceLabels(style)
        if (style.getLayer("night-oneway") == null) NightLabels.layers.forEach { runCatching { addLayerTo(style, JSONObject(it)) } }
        // High-contrast labels: bright white/slate on a strong dark halo so street names never wash out
        for (layer in style.layers) {
            if (layer !is SymbolLayer || layer.id.startsWith("rf-") || layer.id.startsWith("night-shield")) continue
            val road = layer.id.contains("highway") || layer.id.contains("water") || layer.id.contains("path")
            layer.setProperties(
                PropertyFactory.textColor(if (road) "#E2E8F0" else "#F8FAFC"),
                PropertyFactory.textHaloColor("#090D16"),
                PropertyFactory.textHaloWidth(2.0f),
                PropertyFactory.textHaloBlur(0.25f),
                PropertyFactory.textOpacity(1f))
        }
        if (style.getLayer(GRASS) == null) {
            val grass = FillLayer(GRASS, "openmaptiles").withSourceLayer("landcover").withProperties(
                PropertyFactory.fillColor("#152C24"), PropertyFactory.fillOpacity(0.45f)
            ).withFilter(Expression.Converter.convert("""["match", ["get", "class"], ["grass", "farmland"], true, false]"""))
            if (style.getLayer("landcover_wood") != null) style.addLayerBelow(grass, "landcover_wood") else style.addLayerAbove(grass, "water")
        }
        style.getLayer("highway_path")?.setProperties(PropertyFactory.lineColor("#334155"), PropertyFactory.lineOpacity(0.85f))
        style.getLayer("highway_minor")?.setProperties(PropertyFactory.lineColor("#3B4D6B"), PropertyFactory.lineOpacity(0.95f))
        style.getLayer("highway_major_casing")?.setProperties(PropertyFactory.lineColor("#0B0F17"))
        style.getLayer("highway_major_inner")?.setProperties(PropertyFactory.lineColor("#647899"))
        style.getLayer("highway_major_subtle")?.setProperties(PropertyFactory.lineColor("#526484"), PropertyFactory.lineOpacity(0.9f))
        style.getLayer("highway_motorway_casing")?.setProperties(PropertyFactory.lineColor("#0F172A"))
        style.getLayer("highway_motorway_inner")?.setProperties(PropertyFactory.lineColor("#8BA0C2"))
        style.getLayer("highway_motorway_subtle")?.setProperties(PropertyFactory.lineColor("#7589AB"))
    }

    private fun syncBuildings3d(style: Style, dark: Boolean, enabled: Boolean) {
        // Hide any built-in base-style 3D extrusion layers (such as OpenFreeMap Liberty's "building-3d")
        // so the 3D Buildings button controls extrusions uniformly in both light and dark styles.
        for (layer in style.layers) {
            if (layer is FillExtrusionLayer && layer.id != BUILDINGS) {
                layer.setProperties(PropertyFactory.visibility(Property.NONE))
            }
        }
        val heightExpr = Expression.Converter.convert("""["coalesce", ["get", "render_height"], 0]""")
        val baseExpr = Expression.Converter.convert("""["coalesce", ["get", "render_min_height"], 0]""")
        val colorExpr = if (dark) {
            Expression.Converter.convert(
                """["interpolate", ["linear"], ["coalesce", ["get", "render_height"], 8], 0, "#1E293B", 18, "#293850", 60, "#3E5475"]"""
            )
        } else {
            Expression.Converter.convert(
                """["interpolate", ["linear"], ["coalesce", ["get", "render_height"], 8], 0, "#CBD5E1", 18, "#B3C2D4", 60, "#94A3B8"]"""
            )
        }
        val vis = if (enabled) Property.VISIBLE else Property.NONE
        val opacity = if (dark) 0.78f else 0.74f
        val existing = style.getLayer(BUILDINGS)
        if (existing != null) {
            existing.setProperties(
                PropertyFactory.fillExtrusionColor(colorExpr),
                PropertyFactory.fillExtrusionHeight(heightExpr),
                PropertyFactory.fillExtrusionBase(baseExpr),
                PropertyFactory.fillExtrusionOpacity(opacity),
                PropertyFactory.visibility(vis)
            )
            return
        }
        if (style.getSource("openmaptiles") == null) return
        val buildings = FillExtrusionLayer(BUILDINGS, "openmaptiles").withSourceLayer("building").withProperties(
            PropertyFactory.fillExtrusionColor(colorExpr),
            PropertyFactory.fillExtrusionHeight(heightExpr),
            PropertyFactory.fillExtrusionBase(baseExpr),
            PropertyFactory.fillExtrusionOpacity(opacity),
            PropertyFactory.visibility(vis)
        ).apply { minZoom = 13.5f }
        val anchorId = style.layers.firstOrNull { l ->
            (l.id.startsWith("rf-") && l.id != GRASS) || l is SymbolLayer
        }?.id
        if (anchorId != null) style.addLayerBelow(buildings, anchorId) else style.addLayer(buildings)
    }

    /**
     * Shops, businesses, landmarks and transit stops, which the night style doesn't draw at all (the
     * light map does): the same layers, icons and zoom levels as the light map, from the same tiles.
     */
    private fun addPlaceLabels(style: Style) {
        if (style.getLayer("night-poi-r1") != null) return
        fun ex(json: String) = Expression.Converter.convert(json)
        val name = ex("""["coalesce", ["get", "name_en"], ["get", "name"]]""")
        val icon = ex("""["match", ["get", "subclass"], ["florist", "furniture"], ["get", "subclass"], ["get", "class"]]""")
        fun poi(id: String, minZoom: Float, filter: String) = SymbolLayer(id, "openmaptiles").withSourceLayer("poi").withFilter(ex(filter))
            .withProperties(PropertyFactory.iconImage(icon), PropertyFactory.textField(name),
                PropertyFactory.textFont(arrayOf("Noto Sans Italic")), PropertyFactory.textSize(12f),
                PropertyFactory.textAnchor("top"), PropertyFactory.textOffset(arrayOf(0f, 0.6f)), PropertyFactory.textMaxWidth(9f))
            .also { it.minZoom = minZoom }
        val point = """["match", ["geometry-type"], ["MultiPoint", "Point"], true, false]"""
        val layers = listOf(
            poi("night-poi-r20", 17f, """["all", $point, [">=", ["get", "rank"], 20]]"""),
            poi("night-poi-r7", 16f, """["all", $point, [">=", ["get", "rank"], 7], ["<", ["get", "rank"], 20]]"""),
            poi("night-poi-r1", 15f, """["all", $point, [">=", ["get", "rank"], 1], ["<", ["get", "rank"], 7]]"""),
            SymbolLayer("night-poi-transit", "openmaptiles").withSourceLayer("poi")
                .withFilter(ex("""["match", ["get", "class"], ["airport", "bus", "rail"], true, false]"""))
                .withProperties(PropertyFactory.iconImage(ex("""["to-string", ["get", "class"]]""")), PropertyFactory.iconSize(0.7f),
                    PropertyFactory.textField(name), PropertyFactory.textFont(arrayOf("Noto Sans Italic")), PropertyFactory.textSize(12f),
                    PropertyFactory.textAnchor("left"), PropertyFactory.textOffset(arrayOf(0.9f, 0f)), PropertyFactory.textMaxWidth(9f))
        )
        layers.forEach { style.addLayer(it) }
    }

    private fun style(): Style? = if (destroyed) null else map?.style?.takeIf { it.isFullyLoaded }
    override val styleLoaded get() = style() != null
    override fun hasSource(id: String) = style()?.getSource(id) != null
    override fun addImage(id: String, bitmap: Bitmap) {
        if (destroyed) return
        registeredImageIds += id
        style()?.addImage(id, bitmap)
    }
    override fun addSource(id: String) {
        if (destroyed) return
        registeredSourceIds += id
        style()?.addSource(GeoJsonSource(id))
    }
    override fun setData(source: String, geoJson: String) {
        if (destroyed) return
        registeredSourceIds += source
        style()?.getSourceAs<GeoJsonSource>(source)?.setGeoJson(geoJson)
    }

    override fun addLayer(json: JSONObject) { style()?.let { addLayerTo(it, json) } }

    private fun addLayerTo(style: Style, json: JSONObject) {
        val id = json.getString("id"); val src = json.getString("source")
        val layer: Layer = when (val type = json.getString("type")) {
            "circle" -> CircleLayer(id, src)
            "fill" -> FillLayer(id, src)
            "line" -> LineLayer(id, src)
            "symbol" -> SymbolLayer(id, src)
            "heatmap" -> HeatmapLayer(id, src)
            "fill-extrusion" -> FillExtrusionLayer(id, src)
            else -> throw IllegalArgumentException("layer type $type")
        }
        if (json.has("source-layer")) when (layer) {
            is CircleLayer -> layer.sourceLayer = json.getString("source-layer")
            is FillLayer -> layer.sourceLayer = json.getString("source-layer")
            is LineLayer -> layer.sourceLayer = json.getString("source-layer")
            is SymbolLayer -> layer.sourceLayer = json.getString("source-layer")
            else -> {}
        }
        val props = ArrayList<PropertyValue<*>>()
        json.optJSONObject("layout")?.let { o -> o.keys().forEach { k -> props += LayoutPropertyValue(k, value(k, o.get(k))) } }
        json.optJSONObject("paint")?.let { o -> o.keys().forEach { k -> props += PaintPropertyValue(k, value(k, o.get(k))) } }
        layer.setProperties(*props.toTypedArray())
        json.optJSONArray("filter")?.let { f ->
            val e = Expression.Converter.convert(f.toString())
            when (layer) {
                is CircleLayer -> layer.setFilter(e); is FillLayer -> layer.setFilter(e); is LineLayer -> layer.setFilter(e)
                is SymbolLayer -> layer.setFilter(e); is HeatmapLayer -> layer.setFilter(e); is FillExtrusionLayer -> layer.setFilter(e)
            }
        }
        val (minZ, maxZ) = parseLayerZoomBounds(json)
        if (minZ != null) layer.minZoom = minZ
        if (maxZ != null) layer.maxZoom = maxZ
        style.addLayer(layer)
    }

    override fun setPaint(layer: String, name: String, value: String) {
        style()?.getLayer(layer)?.setProperties(PaintPropertyValue(name, value))
    }

    override fun setLayerVisible(layer: String, visible: Boolean) {
        style()?.getLayer(layer)?.setProperties(
            PropertyFactory.visibility(if (visible) Property.VISIBLE else Property.NONE)
        )
    }

    override fun setBuildings3d(enabled: Boolean) {
        buildings3dEnabled = enabled
        style()?.let { s -> runCatching { syncBuildings3d(s, isDarkStyle, enabled) } }
    }

    // ---- camera ----

    override val camera: MapEngine.Camera get() {
        val c = map?.cameraPosition ?: return MapEngine.Camera(0.0, 0.0, 0.0, 0.0, 0.0)
        return MapEngine.Camera(c.target?.latitude ?: 0.0, c.target?.longitude ?: 0.0, c.zoom, c.bearing, c.tilt)
    }

    override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {
        val m = map ?: return
        m.cameraPosition = CameraPosition.Builder(m.cameraPosition).target(LatLng(lat, lon)).apply { zoom?.let { zoom(it) } }.build()
    }

    override fun zoomTo(zoom: Double) { map?.moveCamera(CameraUpdateFactory.zoomTo(zoom)) }

    override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {
        val m = map ?: return
        val b = CameraPosition.Builder(m.cameraPosition)
        if (lat != null && lon != null) b.target(LatLng(lat, lon))
        zoom?.let { b.zoom(it) }; bearing?.let { b.bearing(it) }; tilt?.let { b.tilt(it) }
        if (flat) b.padding(0.0, 0.0, 0.0, 0.0)
        m.animateCamera(CameraUpdateFactory.newCameraPosition(b.build()), ms.toInt().coerceAtLeast(1))
    }

    override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {
        val m = map ?: return
        if (points.isEmpty()) return
        if (points.size == 1) { jumpTo(points[0].first, points[0].second); return }
        val b = LatLngBounds.Builder().apply { points.forEach { include(LatLng(it.first, it.second)) } }.build()
        m.moveCamera(CameraUpdateFactory.newLatLngBounds(b, paddingPx, paddingPx, paddingPx, bottomPx))
    }

    override fun visibleBox(): MapEngine.Box? {
        val v = runCatching { map?.projection?.visibleRegion?.latLngBounds }.getOrNull() ?: return null
        return MapEngine.Box(v.latitudeNorth, v.longitudeEast, v.latitudeSouth, v.longitudeWest)
    }

    override fun toLatLon(x: Float, y: Float): Pair<Double, Double>? =
        map?.projection?.fromScreenLocation(PointF(x, y))?.let { it.latitude to it.longitude }

    override fun projectScreen(lat: Double, lon: Double): PointF? =
        runCatching { map?.projection?.toScreenLocation(LatLng(lat, lon)) }.getOrNull()

    override fun metersPerPixelAtLat(lat: Double): Double =
        runCatching { map?.projection?.getMetersPerPixelAtLatitude(lat) ?: Double.NaN }.getOrDefault(Double.NaN)

    override fun setMinZoom(zoom: Double) { map?.setMinZoomPreference(zoom) }

    override fun query(box: RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
        val m = map ?: return result(layers.map { emptyList() })
        result(layers.map { (layer, key) ->
            runCatching { m.queryRenderedFeatures(box, layer).mapNotNull { f -> if (f.hasProperty(key)) f.getStringProperty(key) else null } }
                .getOrDefault(emptyList())
        })
    }

    // ---- your position ----

    private fun component(): LocationComponent? =
        map?.let { runCatching { it.locationComponent }.getOrNull() }?.takeIf { it.isLocationComponentActivated }

    override val puckOn get() = component() != null

    private var marker: Bitmap? = null
    private var markerName: String? = null
    private var markerVersion = 0

    private fun puckOptions(name: String?) = LocationComponentOptions.builder(context)
        .pulseEnabled(false)
        .accuracyAnimationEnabled(false)
        .trackingGesturesManagement(true) // a one-finger pan stops following; a pinch keeps it
        .apply {
            if (name != null) {
                // The marker keeps its size at every zoom (it is drawn at the size chosen in Settings).
                gpsName(name).foregroundName(name).foregroundStaleName(name).bearingName(name)
                    // The engine's own arrow, ring and shadow behind it are replaced by nothing.
                    .backgroundName(BLANK).backgroundStaleName(BLANK).elevation(0f)
                    .minZoomIconScale(1f).maxZoomIconScale(1f)
            }
        }.build()

    /** The marker's picture in the current style (a style that loads later needs it again). */
    private fun addMarkerImage(style: Style) {
        marker?.let { b -> markerName?.let { style.addImage(it, b); style.addImage(BLANK, Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)) } }
    }

    // No 3D models on MapLibre: the flat picture.
    override val draws3dMarker = false
    override fun setMarker3d(model: java.io.File?, size: Float) {}

    override fun setMarker(bitmap: Bitmap?) {
        marker = bitmap
        markerName = bitmap?.let { "rf-puck-${++markerVersion}" }
        val style = style()
        if (style != null) addMarkerImage(style)
        // A running puck changes picture at once (the name is new, so the old one is not reused).
        component()?.applyStyle(puckOptions(markerName))
    }

    @SuppressLint("MissingPermission") // checked first
    override fun startPuck(): Boolean {
        val m = map ?: return false
        val style = style() ?: return false
        if (!Permissions.granted(context, android.Manifest.permission.ACCESS_FINE_LOCATION)) return false
        val lc = m.locationComponent
        // Light / dark switch: the component moves to the new style by itself.
        if (!lc.isLocationComponentActivated) {
            addMarkerImage(style)
            val options = puckOptions(markerName)
            // Fixes come from the screen, so slow ones can keep the last real heading before the map sees them.
            lc.activateLocationComponent(LocationComponentActivationOptions.builder(context, style)
                .useDefaultLocationEngine(false)
                .locationComponentOptions(options)
                .build())
            lc.isLocationComponentEnabled = true
            lc.renderMode = RenderMode.GPS
            val trackingListener = object : OnCameraTrackingChangedListener {
                override fun onCameraTrackingDismissed() { onFollowDismissed?.invoke() }
                override fun onCameraTrackingChanged(mode: Int) {}
            }
            cameraTrackingChangedListener = trackingListener
            lc.addOnCameraTrackingChangedListener(trackingListener)
        }
        return true
    }

    private var lastPushedFix: Location? = null

    override fun pushFix(fix: Location) {
        lastPushedFix = Location(fix)
        component()?.forceLocationUpdate(fix)
    }

    private var reapply: Runnable? = null

    override fun follow(mode: MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) =
        follow(mode, topPaddingPx, tilt as Double?, zoom, ms)

    override fun follow(mode: MapEngine.Follow, topPaddingPx: Double?, tilt: Double?, zoom: Double?, ms: Long) {
        val lc = component() ?: return
        reapply?.let { view.removeCallbacks(it) }; reapply = null
        if (mode == MapEngine.Follow.NONE) { lc.cameraMode = CameraMode.NONE; return }
        // Ensure LocationComponent holds the freshest pushed GPS fix before starting any tracking transition
        // so re-centering never glides to or snaps back toward an older cached fix.
        lastPushedFix?.let { lc.forceLocationUpdate(it) }
        val wantMode = if (mode == MapEngine.Follow.HEADING) CameraMode.TRACKING_GPS else CameraMode.TRACKING
        val animMs = ms.coerceAtLeast(1)
        if (lc.cameraMode != wantMode || ms > 0L) {
            if (lc.cameraMode == wantMode) {
                lc.cameraMode = CameraMode.NONE
            }
            val bearingReset = if (mode == MapEngine.Follow.NORTH && tilt == 0.0) 0.0 else null
            lc.setCameraMode(
                wantMode,
                animMs,
                zoom,
                bearingReset,
                tilt,
                object : org.maplibre.android.location.OnLocationCameraTransitionListener {
                    override fun onLocationCameraTransitionFinished(cameraMode: Int) {
                        val activeLc = component() ?: return
                        if (activeLc.cameraMode == cameraMode) {
                            topPaddingPx?.let { activeLc.paddingWhileTracking(doubleArrayOf(0.0, it, 0.0, 0.0), 0L) }
                        }
                    }

                    override fun onLocationCameraTransitionCanceled(cameraMode: Int) {}
                }
            )
        } else {
            topPaddingPx?.let { lc.paddingWhileTracking(doubleArrayOf(0.0, it, 0.0, 0.0), 0L) }
            tilt?.let { lc.tiltWhileTracking(it, 0L) }
            zoom?.let { lc.zoomWhileTracking(it, 0L) }
        }
    }

    override fun placeBranding(topPx: Int, atEnd: Boolean) {}
}
