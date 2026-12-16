package org.tucsoncommunity.kokoho.map

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

/**
 * Single-source offline administrative boundary resolver and zoom-16 parcel tile cache for Kokoho Android.
 *
 * Loads `assets/admin_boundaries_az.geojson` once (lazy cached in memory) for instant offline
 * point-in-polygon lookups across Arizona counties, Pima County jurisdictions, tribal nations,
 * supervisor districts, Tucson council wards, TPD divisions, TPD patrol sectors, and PCSD patrol beats.
 *
 * At zoom >= 16.0 when the Boundaries layer is enabled (and on press-and-hold point inspection),
 * fetches `z=16` parcel GeoJSON tiles from Hub `GET /v1/spatial/parcels/16/{x}/{y}` with an
 * in-memory 48-tile LRU cache.
 */
object KokohoAdminBoundaries {

    const val ASSET_FILENAME = "admin_boundaries_az.geojson"
    const val PARCEL_TILE_ZOOM = 16
    const val PARCEL_MIN_ZOOM = 16.0
    const val PARCEL_CARD_MIN_ZOOM = 14.5
    const val OVERLAY_MIN_ZOOM = 10.5
    const val MAX_CACHED_PARCEL_TILES = 48

    // Declarative zoom-progressive tier visibility thresholds for press-and-hold DroppedPoint card (1:1 with Hub).
    const val MIN_ZOOM_COUNTY = 0.0
    const val MIN_ZOOM_CITY = 8.5
    const val MIN_ZOOM_DISTRICT = 10.5
    const val MIN_ZOOM_BEAT = 12.0
    const val MIN_ZOOM_PARCEL = 14.5
    private const val MAX_LAT_MERCATOR = 85.05112878

    /**
     * Canonical map of all 26 Hub `parcel_type` strings (`parcel_cache.rs`) to Android string
     * resources (`values/strings.xml` + `values-es/strings.xml`).
     */
    internal val CANONICAL_PARCEL_TYPE_RES: Map<String, Int> = mapOf(
        "vacant land" to R.string.parcel_type_vacant_land,
        "single family residential" to R.string.parcel_type_single_family_residential,
        "agricultural" to R.string.parcel_type_agricultural,
        "multi-family / apartments" to R.string.parcel_type_multi_family_apartments,
        "condominium / townhome" to R.string.parcel_type_condominium_townhome,
        "residential / rural" to R.string.parcel_type_residential_rural,
        "manufactured / mobile home" to R.string.parcel_type_manufactured_mobile_home,
        "residential misc." to R.string.parcel_type_residential_misc,
        "commercial vacant" to R.string.parcel_type_commercial_vacant,
        "retail / commercial" to R.string.parcel_type_retail_commercial,
        "restaurant / food service" to R.string.parcel_type_restaurant_food_service,
        "hotel / motel" to R.string.parcel_type_hotel_motel,
        "automotive / service" to R.string.parcel_type_automotive_service,
        "office building" to R.string.parcel_type_office_building,
        "shopping center" to R.string.parcel_type_shopping_center,
        "parking / storage" to R.string.parcel_type_parking_storage,
        "medical / healthcare" to R.string.parcel_type_medical_healthcare,
        "commercial / mixed use" to R.string.parcel_type_commercial_mixed_use,
        "industrial / warehouse" to R.string.parcel_type_industrial_warehouse,
        "utilities / mining / telecom" to R.string.parcel_type_utilities_mining_telecom,
        "institutional / school / religious" to R.string.parcel_type_institutional_school_religious,
        "recreation / club" to R.string.parcel_type_recreation_club,
        "agricultural / ranch" to R.string.parcel_type_agricultural_ranch,
        "natural resource / open space" to R.string.parcel_type_natural_resource_open_space,
        "government / public" to R.string.parcel_type_government_public,
        "exempt / common area / row" to R.string.parcel_type_exempt_common_area_row
    )

    /**
     * Localizes a canonical Hub `parcel_type` string into Kokoho's active locale (`en` or `es`)
     * backed by `values/strings.xml` and `values-es/strings.xml`. Unknown strings pass through trimmed.
     */
    fun localizeParcelType(context: Context?, raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty() || context == null) return clean
        val resId = CANONICAL_PARCEL_TYPE_RES[clean.lowercase(Locale.US)] ?: return clean
        return KokohoLocale.resString(context, resId)
    }

    /**
     * Localizes an administrative boundary tier label into Kokoho's active locale (`en` or `es`).
     */
    fun localizeAdminTierLabel(context: Context?, tier: String, agency: String? = null): String {
        val normTier = tier.trim().lowercase(Locale.US)
        val resId = when (normTier) {
            "state" -> R.string.admin_tier_state
            "county" -> R.string.admin_tier_county
            "city" -> R.string.admin_tier_city
            "tribal" -> R.string.admin_tier_tribal
            "tribal_nation" -> R.string.admin_tier_tribal_nation
            "supervisor" -> R.string.admin_tier_supervisor_dist
            "ward" -> R.string.admin_tier_council_ward
            "division" -> R.string.admin_tier_police_division
            "tpd_beat" -> R.string.admin_tier_tpd_patrol_beat
            "pcsd_beat" -> R.string.admin_tier_pcsd_patrol_beat
            "beat" -> when (agency?.trim()?.uppercase(Locale.US)) {
                "TPD" -> R.string.admin_tier_tpd_patrol_beat
                "PCSD" -> R.string.admin_tier_pcsd_patrol_beat
                else -> R.string.admin_tier_patrol_beat
            }
            else -> null
        }
        if (context != null && resId != null) {
            return KokohoLocale.resString(context, resId)
        }
        return when (normTier) {
            "state" -> "State"
            "county" -> "COUNTY"
            "city" -> "CITY"
            "tribal" -> "TRIBAL"
            "tribal_nation" -> "TRIBAL NATION"
            "supervisor" -> "SUPERVISOR DIST."
            "ward" -> "COUNCIL WARD"
            "division" -> "POLICE DIVISION"
            "tpd_beat" -> "TPD PATROL BEAT"
            "pcsd_beat" -> "PCSD PATROL BEAT"
            "beat" -> "PATROL BEAT"
            else -> tier
        }
    }

    data class TileCoord(val z: Int, val x: Int, val y: Int)

    data class AdminZone(
        val tier: String,
        val kind: String,
        val code: String,
        val name: String,
        val shortName: String,
        val parent: String,
        val color: String,
        val incorporated: Boolean?,
        val agency: String?,
        val official: String?,
        val bbox: DoubleArray,
        val labelLon: Double,
        val labelLat: Double,
        val polygons: List<List<DoubleArray>>
    ) {
        val displayName: String get() = shortName.ifBlank { name }
    }

    data class ParcelInfo(
        val apn: String,
        val address: String,
        val zoning: String,
        val parcelType: String = "",
        val useCode: String = "",
        val owner: String = "",
        val acres: Double?,
        val bbox: DoubleArray,
        val polygons: List<List<DoubleArray>>,
        val labelLon: Double,
        val labelLat: Double,
        val rawFeature: JSONObject
    ) {
        fun formatOverlayText(): String {
            val parts = ArrayList<String>(3)
            if (apn.isNotBlank()) parts += apn
            if (address.isNotBlank()) parts += address
            val base = parts.joinToString(" · ")
            val zoneTag = zoning.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            return if (base.isNotBlank()) "$base$zoneTag" else zoning
        }

        fun formatCardPrimaryLine(context: Context? = null): String =
            address.ifBlank {
                if (apn.isNotBlank()) {
                    if (context != null) KokohoLocale.resString(context, R.string.parcel_apn_prefix, apn) else "APN $apn"
                } else {
                    val localizedType = localizeParcelType(context, parcelType)
                    localizedType.ifBlank { zoning }
                }
            }

        fun formatCardMetaLine(context: Context? = null): String? {
            val parts = ArrayList<String>(4)
            val localizedType = localizeParcelType(context, parcelType)
            val typeLabel = localizedType.ifBlank { useCode.takeIf { it.isNotBlank() }?.let { "DOR $it" }.orEmpty() }
            if (typeLabel.isNotBlank()) parts += typeLabel
            if (zoning.isNotBlank()) {
                parts += if (context != null) {
                    KokohoLocale.resString(context, R.string.parcel_zone_prefix, zoning)
                } else {
                    "Zone $zoning"
                }
            }
            if (acres != null && acres.isFinite() && acres > 0.0) {
                parts += String.format(Locale.US, "%.2f ac", acres)
            }
            if (apn.isNotBlank()) {
                parts += if (context != null) {
                    KokohoLocale.resString(context, R.string.parcel_apn_prefix, apn)
                } else {
                    "APN $apn"
                }
            }
            return parts.joinToString(" · ").ifBlank { null }
        }

        fun formatCardOwnerLine(context: Context? = null): String? =
            owner.takeIf { it.isNotBlank() }?.let {
                if (context != null) {
                    KokohoLocale.resString(context, R.string.parcel_owner_line, it)
                } else {
                    "Owner: $it"
                }
            }

        fun formatDetailSubtext(context: Context? = null): String? = formatCardMetaLine(context)
    }

    data class AdminResolution(
        val county: AdminZone? = null,
        val city: AdminZone? = null,
        val tribal: AdminZone? = null,
        val supervisor: AdminZone? = null,
        val ward: AdminZone? = null,
        val division: AdminZone? = null,
        val beat: AdminZone? = null,
        val tpdBeat: AdminZone? = null,
        val pcsdBeat: AdminZone? = null,
        val parcel: ParcelInfo? = null
    ) {
        fun isEmpty(): Boolean =
            county == null && city == null && tribal == null && supervisor == null &&
                ward == null && division == null && beat == null && parcel == null
    }

    internal data class CachedParcelTile(
        val coord: TileCoord,
        val parcels: List<ParcelInfo>,
        val normalizedFeatures: List<JSONObject>,
        val fetchedAtMs: Long
    )

    private val loadLock = Any()
    @Volatile
    private var cachedRawGeoJson: String? = null
    @Volatile
    private var cachedLabelPointsGeoJson: String? = null
    @Volatile
    private var cachedZones: List<AdminZone>? = null

    private val parcelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val parcelCacheLock = Any()
    private val parcelTileLru = object : LinkedHashMap<TileCoord, CachedParcelTile>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TileCoord, CachedParcelTile>?): Boolean =
            size > MAX_CACHED_PARCEL_TILES
    }
    private val inFlightTiles = ConcurrentHashMap.newKeySet<TileCoord>()

    /**
     * Loads and caches the raw GeoJSON FeatureCollection from `assets/admin_boundaries_az.geojson`.
     */
    fun rawGeoJson(context: Context): String {
        cachedRawGeoJson?.let { return it }
        synchronized(loadLock) {
            cachedRawGeoJson?.let { return it }
            val raw = runCatching {
                context.applicationContext.assets.open(ASSET_FILENAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrDefault("""{"type":"FeatureCollection","features":[]}""")
            cachedRawGeoJson = raw
            return raw
        }
    }

    /**
     * Loads and caches parsed [AdminZone] polygons from `assets/admin_boundaries_az.geojson`.
     */
    fun zones(context: Context): List<AdminZone> {
        cachedZones?.let { return it }
        synchronized(loadLock) {
            cachedZones?.let { return it }
            val parsed = parseGeoJson(rawGeoJson(context))
            cachedZones = parsed
            return parsed
        }
    }

    /**
     * Returns a cached Point FeatureCollection placed at each boundary's `label_lon`/`label_lat`
     * so MapLibre renders one clean label per county, city, tribal nation, or patrol beat.
     */
    fun labelPointsGeoJson(context: Context): String {
        cachedLabelPointsGeoJson?.let { return it }
        synchronized(loadLock) {
            cachedLabelPointsGeoJson?.let { return it }
            val allZones = zones(context)
            val features = JSONArray()
            for (z in allZones) {
                if (!z.labelLat.isFinite() || !z.labelLon.isFinite()) continue
                val props = JSONObject()
                    .put("tier", z.tier)
                    .put("kind", z.kind)
                    .put("code", z.code)
                    .put("name", z.name)
                    .put("short_name", z.displayName)
                    .put("color", z.color)
                if (z.incorporated != null) props.put("incorporated", z.incorporated)
                if (!z.agency.isNullOrBlank()) props.put("agency", z.agency)
                val geom = JSONObject()
                    .put("type", "Point")
                    .put("coordinates", JSONArray().put(z.labelLon).put(z.labelLat))
                features.put(
                    JSONObject()
                        .put("type", "Feature")
                        .put("geometry", geom)
                        .put("properties", props)
                )
            }
            val fc = JSONObject()
                .put("type", "FeatureCollection")
                .put("features", features)
                .toString()
            cachedLabelPointsGeoJson = fc
            return fc
        }
    }

    /**
     * Parses a GeoJSON FeatureCollection string into typed [AdminZone] records.
     */
    fun parseGeoJson(rawJson: String): List<AdminZone> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        val feats = root.optJSONArray("features") ?: return emptyList()
        val out = ArrayList<AdminZone>(feats.length())
        for (i in 0 until feats.length()) {
            val f = feats.optJSONObject(i) ?: continue
            val geom = f.optJSONObject("geometry") ?: continue
            val props = f.optJSONObject("properties") ?: continue
            val polygons = parseGeometryPolygons(geom)
            if (polygons.isEmpty()) continue
            val bbox = parseOrComputeBbox(props.optJSONArray("bbox"), polygons)
            val labelLon = props.optDouble("label_lon", (bbox[0] + bbox[2]) * 0.5)
            val labelLat = props.optDouble("label_lat", (bbox[1] + bbox[3]) * 0.5)
            val inc = if (props.has("incorporated") && !props.isNull("incorporated")) {
                props.optBoolean("incorporated")
            } else {
                null
            }
            out += AdminZone(
                tier = props.optString("tier", "").trim().lowercase(),
                kind = props.optString("kind", "").trim(),
                code = props.optString("code", "").trim(),
                name = props.optString("name", "").trim(),
                shortName = props.optString("short_name", "").trim(),
                parent = props.optString("parent", "").trim(),
                color = props.optString("color", "#64748b").trim().ifBlank { "#64748b" },
                incorporated = inc,
                agency = props.optString("agency", "").trim().ifBlank { null },
                official = props.optString("official", "").trim().ifBlank { null },
                bbox = bbox,
                labelLon = labelLon,
                labelLat = labelLat,
                polygons = polygons
            )
        }
        return out
    }

    /**
     * Resolves administrative zones (and cached parcel if loaded) at `(lat, lon)`.
     */
    fun resolveAt(
        context: Context,
        lat: Double,
        lon: Double,
        includeParcel: Boolean = true
    ): AdminResolution {
        val parcel = if (includeParcel) resolveCachedParcelAt(lat, lon) else null
        return resolveAt(zones(context), lat, lon, parcel)
    }

    /**
     * Pure deterministic point-in-polygon resolution across [zones] at `(lat, lon)`.
     *
     * Precedence rules:
     *  - `city`: incorporated municipalities take priority over unincorporated county fallback.
     *  - `beat`: city police (TPD) patrol sectors take priority over overlapping county sheriff (PCSD) beats,
     *    while preserving both `tpdBeat` and `pcsdBeat`.
     */
    fun resolveAt(
        zones: List<AdminZone>,
        lat: Double,
        lon: Double,
        parcel: ParcelInfo? = null
    ): AdminResolution {
        if (!lat.isFinite() || !lon.isFinite()) return AdminResolution(parcel = parcel)
        var county: AdminZone? = null
        var incorporatedCity: AdminZone? = null
        var unincorporatedCity: AdminZone? = null
        var tribal: AdminZone? = null
        var supervisor: AdminZone? = null
        var ward: AdminZone? = null
        var division: AdminZone? = null
        var tpdBeat: AdminZone? = null
        var pcsdBeat: AdminZone? = null
        var otherBeat: AdminZone? = null

        for (z in zones) {
            if (!bboxContains(z.bbox, lon, lat)) continue
            if (!pointInPolygons(lon, lat, z.polygons)) continue
            when (z.tier) {
                "county" -> if (county == null) county = z
                "city" -> {
                    if (z.incorporated == true) {
                        if (incorporatedCity == null) incorporatedCity = z
                    } else {
                        if (unincorporatedCity == null) unincorporatedCity = z
                    }
                }
                "tribal" -> if (tribal == null) tribal = z
                "supervisor" -> if (supervisor == null) supervisor = z
                "ward" -> if (ward == null) ward = z
                "division" -> if (division == null) division = z
                "beat" -> {
                    when (z.agency?.uppercase()) {
                        "CITY_POLICE" -> if (tpdBeat == null) tpdBeat = z
                        "COUNTY_SHERIFF" -> if (pcsdBeat == null) pcsdBeat = z
                        else -> if (otherBeat == null) otherBeat = z
                    }
                }
            }
        }
        val effectiveCity = incorporatedCity ?: unincorporatedCity
        val effectiveBeat = tpdBeat ?: pcsdBeat ?: otherBeat
        return AdminResolution(
            county = county,
            city = effectiveCity,
            tribal = tribal,
            supervisor = supervisor,
            ward = ward,
            division = division,
            beat = effectiveBeat,
            tpdBeat = tpdBeat,
            pcsdBeat = pcsdBeat,
            parcel = parcel
        )
    }

    /**
     * Applies the declarative zoom-progressive tier visibility table to [res] for the press-and-hold
     * `DroppedPoint` card (1:1 with Hub `ZONE_MENU_MIN_ZOOM`):
     *  - `z < 8.5`: County only
     *  - `z >= 8.5`: + City / Jurisdiction & Tribal Nation
     *  - `z >= 10.5`: + Supervisor District, Council Ward, Police Division
     *  - `z >= 12.0`: + Patrol Beat (TPD Sector / PCSD Beat)
     *  - `z >= 14.5`: + Parcel summary block
     */
    fun filterResolutionForZoom(res: AdminResolution, zoom: Double): AdminResolution = AdminResolution(
        county = if (zoom >= MIN_ZOOM_COUNTY) res.county else null,
        city = if (zoom >= MIN_ZOOM_CITY) res.city else null,
        tribal = if (zoom >= MIN_ZOOM_CITY) res.tribal else null,
        supervisor = if (zoom >= MIN_ZOOM_DISTRICT) res.supervisor else null,
        ward = if (zoom >= MIN_ZOOM_DISTRICT) res.ward else null,
        division = if (zoom >= MIN_ZOOM_DISTRICT) res.division else null,
        beat = if (zoom >= MIN_ZOOM_BEAT) res.beat else null,
        tpdBeat = if (zoom >= MIN_ZOOM_BEAT) res.tpdBeat else null,
        pcsdBeat = if (zoom >= MIN_ZOOM_BEAT) res.pcsdBeat else null,
        parcel = if (zoom >= MIN_ZOOM_PARCEL) res.parcel else null
    )

    // ---- Slippy Tile Math (z = 16) ---------------------------------------------------------------

    /**
     * Converts WGS84 `(lat, lon)` to Web Mercator slippy tile coordinates `(z, x, y)`.
     */
    fun latLonToTile(lat: Double, lon: Double, z: Int = PARCEL_TILE_ZOOM): TileCoord {
        val clampedLat = lat.coerceIn(-MAX_LAT_MERCATOR, MAX_LAT_MERCATOR)
        val clampedLon = lon.coerceIn(-180.0, 180.0)
        val n = (1 shl z).toDouble()
        val x = floor((clampedLon + 180.0) / 360.0 * n).toInt().coerceIn(0, (1 shl z) - 1)
        val latRad = Math.toRadians(clampedLat)
        val mercY = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) * 0.5 * n
        val y = floor(mercY).toInt().coerceIn(0, (1 shl z) - 1)
        return TileCoord(z, x, y)
    }

    /**
     * Computes the `z=15` slippy tiles intersecting `[south..north, west..east]`, prioritized closest
     * to the viewport center and capped at [maxTiles] so panning never floods the Hub.
     */
    fun tilesForBounds(
        north: Double,
        east: Double,
        south: Double,
        west: Double,
        z: Int = PARCEL_TILE_ZOOM,
        maxTiles: Int = 9
    ): List<TileCoord> {
        val nw = latLonToTile(north, west, z)
        val se = latLonToTile(south, east, z)
        val minX = minOf(nw.x, se.x)
        val maxX = maxOf(nw.x, se.x)
        val minY = minOf(nw.y, se.y)
        val maxY = maxOf(nw.y, se.y)
        val center = latLonToTile((north + south) * 0.5, (east + west) * 0.5, z)
        val all = ArrayList<TileCoord>(((maxX - minX + 1) * (maxY - minY + 1)).coerceAtMost(64))
        for (tx in minX..maxX) {
            for (ty in minY..maxY) {
                all += TileCoord(z, tx, ty)
                if (all.size >= 64) break
            }
            if (all.size >= 64) break
        }
        return all
            .sortedBy { t ->
                val dx = t.x - center.x
                val dy = t.y - center.y
                dx * dx + dy * dy
            }
            .take(maxTiles.coerceAtLeast(1))
    }

    // ---- Parcel Tile Fetch & LRU Cache -----------------------------------------------------------

    /**
     * Ensures parcel tiles covering the visible viewport at `z=16` are fetched from Hub
     * (`GET /v1/spatial/parcels/16/{x}/{y}`) and cached in memory (LRU up to 48 tiles).
     * Invokes [onTilesReady] on the Main dispatcher once after the batch completes whenever
     * any new tiles finish loading.
     */
    fun requestParcelTilesForViewport(
        context: Context,
        north: Double,
        east: Double,
        south: Double,
        west: Double,
        zoom: Double,
        onTilesReady: () -> Unit
    ) {
        if (zoom < PARCEL_MIN_ZOOM) return
        val app = context.applicationContext ?: context
        val needed = tilesForBounds(north, east, south, west, PARCEL_TILE_ZOOM, maxTiles = 12)
        val missing = ArrayList<TileCoord>()
        synchronized(parcelCacheLock) {
            for (t in needed) {
                val cached = parcelTileLru[t]
                if (cached == null && inFlightTiles.add(t)) {
                    missing += t
                }
            }
        }
        if (missing.isEmpty()) return

        parcelScope.launch {
            var anyLoaded = false
            for (coord in missing) {
                try {
                    val path = "/v1/spatial/parcels/${coord.z}/${coord.x}/${coord.y}"
                    val resp = KokohoHubClient.executePublicOrEnvelopedGet(app, path)
                    if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
                        val tile = parseParcelTile(coord, resp.body)
                        synchronized(parcelCacheLock) {
                            parcelTileLru[coord] = tile
                        }
                        anyLoaded = true
                    } else if (resp != null && resp.code == 404) {
                        // Cache empty tile briefly so out-of-coverage areas do not hammer Hub on every pan.
                        synchronized(parcelCacheLock) {
                            parcelTileLru[coord] = CachedParcelTile(coord, emptyList(), emptyList(), System.currentTimeMillis())
                        }
                    }
                } catch (_: Throwable) {
                    // Best-effort network fetch; keep map responsive offline.
                } finally {
                    inFlightTiles.remove(coord)
                }
            }
            if (anyLoaded) {
                withContext(Dispatchers.Main) {
                    onTilesReady()
                }
            }
        }
    }

    /**
     * Resolves a single `z=16` parcel tile for `(lat, lon)` (e.g. on press-and-hold `DroppedPoint`),
     * returning immediately from the in-memory LRU cache when present or fetching `/v1/spatial/parcels/16/{x}/{y}`
     * asynchronously and delivering the resolved [ParcelInfo] on the Main dispatcher.
     */
    fun requestParcelForPoint(
        context: Context,
        lat: Double,
        lon: Double,
        onResolved: (ParcelInfo?) -> Unit
    ) {
        if (!lat.isFinite() || !lon.isFinite()) {
            onResolved(null)
            return
        }
        val coord = latLonToTile(lat, lon, PARCEL_TILE_ZOOM)
        val alreadyCached = synchronized(parcelCacheLock) { parcelTileLru.containsKey(coord) }
        if (alreadyCached) {
            onResolved(resolveCachedParcelAt(lat, lon))
            return
        }
        val app = context.applicationContext ?: context
        if (!inFlightTiles.add(coord)) return

        parcelScope.launch {
            try {
                val path = "/v1/spatial/parcels/${coord.z}/${coord.x}/${coord.y}"
                val resp = KokohoHubClient.executePublicOrEnvelopedGet(app, path)
                if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
                    val tile = parseParcelTile(coord, resp.body)
                    synchronized(parcelCacheLock) {
                        parcelTileLru[coord] = tile
                    }
                } else if (resp != null && resp.code == 404) {
                    synchronized(parcelCacheLock) {
                        parcelTileLru[coord] = CachedParcelTile(coord, emptyList(), emptyList(), System.currentTimeMillis())
                    }
                }
            } catch (_: Throwable) {
                // Best-effort network lookup; offline admin zones already display immediately.
            } finally {
                inFlightTiles.remove(coord)
            }
            val hit = resolveCachedParcelAt(lat, lon)
            withContext(Dispatchers.Main) {
                onResolved(hit)
            }
        }
    }

    /**
     * Parses a parcel GeoJSON FeatureCollection returned by `/v1/spatial/parcels/16/{x}/{y}`.
     */
    internal fun parseParcelTile(coord: TileCoord, rawJson: String): CachedParcelTile {
        val root = runCatching { JSONObject(rawJson) }.getOrNull()
        val feats = root?.optJSONArray("features")
        if (feats == null || feats.length() == 0) {
            return CachedParcelTile(coord, emptyList(), emptyList(), System.currentTimeMillis())
        }
        val parcels = ArrayList<ParcelInfo>(feats.length())
        val normalizedFeatures = ArrayList<JSONObject>(feats.length())

        for (i in 0 until feats.length()) {
            val f = feats.optJSONObject(i) ?: continue
            val geom = f.optJSONObject("geometry") ?: continue
            val props = f.optJSONObject("properties") ?: JSONObject()
            val polygons = parseGeometryPolygons(geom)
            if (polygons.isEmpty()) continue
            val bbox = parseOrComputeBbox(props.optJSONArray("bbox"), polygons)
            val labelLon = props.optDouble("label_lon", (bbox[0] + bbox[2]) * 0.5)
            val labelLat = props.optDouble("label_lat", (bbox[1] + bbox[3]) * 0.5)

            val apn = firstNonBlank(props, "apn", "APN", "parcel", "PARCEL", "parcel_id")
            val address = firstNonBlank(props, "address", "ADDRESS", "addr", "ADDR", "site_address", "situs")
            val zoning = firstNonBlank(props, "zoning", "ZONING", "zone", "ZONE", "zone_code")
            val parcelType = firstNonBlank(props, "parcel_type", "PARCEL_TYPE", "use_desc", "land_use")
            val useCode = firstNonBlank(props, "use_code", "USE_CODE", "dor_code")
            val owner = firstNonBlank(props, "owner", "OWNER", "mail1", "MAIL1")
            val acres = firstFiniteDouble(props, "acres", "ACRES", "area_acres", "gis_acres")

            val normProps = JSONObject().put("apn", apn)
            val normFeat = JSONObject()
                .put("type", "Feature")
                .put("geometry", geom)
                .put("properties", normProps)

            parcels += ParcelInfo(
                apn = apn,
                address = address,
                zoning = zoning,
                parcelType = parcelType,
                useCode = useCode,
                owner = owner,
                acres = acres,
                bbox = bbox,
                polygons = polygons,
                labelLon = labelLon,
                labelLat = labelLat,
                rawFeature = normFeat
            )
            normalizedFeatures += normFeat
        }
        return CachedParcelTile(coord, parcels, normalizedFeatures, System.currentTimeMillis())
    }

    /**
     * Resolves the cached parcel containing `(lat, lon)` from already-loaded `z=15` tiles.
     */
    fun resolveCachedParcelAt(lat: Double, lon: Double): ParcelInfo? {
        if (!lat.isFinite() || !lon.isFinite()) return null
        val coord = latLonToTile(lat, lon, PARCEL_TILE_ZOOM)
        val candidates = synchronized(parcelCacheLock) {
            val primary = parcelTileLru[coord]?.parcels
            if (!primary.isNullOrEmpty()) {
                ArrayList(primary)
            } else {
                // Check neighboring cached tiles in case a parcel crosses a tile boundary.
                val out = ArrayList<ParcelInfo>()
                for (dx in -1..1) {
                    for (dy in -1..1) {
                        val c = TileCoord(PARCEL_TILE_ZOOM, coord.x + dx, coord.y + dy)
                        parcelTileLru[c]?.parcels?.let { out.addAll(it) }
                    }
                }
                out
            }
        }
        for (p in candidates) {
            if (!bboxContains(p.bbox, lon, lat)) continue
            if (pointInPolygons(lon, lat, p.polygons)) return p
        }
        return null
    }

    /**
     * Computes a deterministic tile-key signature for the currently cached `z=16` tiles covering
     * the visible viewport so [org.tucsoncommunity.kokoho.ui.RfMap] can skip redundant GeoJSON
     * serialization and uploads while panning inside the same loaded tile set.
     */
    fun viewportParcelTileSignature(
        north: Double,
        east: Double,
        south: Double,
        west: Double
    ): String {
        val coords = tilesForBounds(north, east, south, west, PARCEL_TILE_ZOOM, maxTiles = 12)
        val sb = StringBuilder(coords.size * 18)
        synchronized(parcelCacheLock) {
            for (c in coords) {
                val tile = parcelTileLru[c] ?: continue
                if (tile.normalizedFeatures.isEmpty()) continue
                if (sb.isNotEmpty()) sb.append('|')
                sb.append(c.x).append(',').append(c.y).append(':').append(tile.fetchedAtMs)
            }
        }
        return sb.toString()
    }

    /**
     * Builds the combined parcel outline GeoJSON FeatureCollection string for the cached `z=16`
     * tiles covering the viewport (outlines only; zero parcel fills or map labels).
     */
    fun buildViewportParcelLinesGeoJson(
        north: Double,
        east: Double,
        south: Double,
        west: Double
    ): String {
        val coords = tilesForBounds(north, east, south, west, PARCEL_TILE_ZOOM, maxTiles = 12)
        val polyArr = JSONArray()
        val seenKeys = HashSet<String>()
        synchronized(parcelCacheLock) {
            for (c in coords) {
                val tile = parcelTileLru[c] ?: continue
                for (i in tile.normalizedFeatures.indices) {
                    val f = tile.normalizedFeatures[i]
                    val apn = f.optJSONObject("properties")?.optString("apn", "").orEmpty()
                    val dedupeKey = if (apn.isNotBlank()) apn else "${c.x}:${c.y}:$i"
                    if (seenKeys.add(dedupeKey)) {
                        polyArr.put(f)
                    }
                }
            }
        }
        return JSONObject().put("type", "FeatureCollection").put("features", polyArr).toString()
    }

    internal fun putParcelTileForTest(coord: TileCoord, rawJson: String) {
        val tile = parseParcelTile(coord, rawJson)
        synchronized(parcelCacheLock) {
            parcelTileLru[coord] = tile
        }
    }

    internal fun cachedParcelTileCount(): Int = synchronized(parcelCacheLock) { parcelTileLru.size }

    internal fun clearParcelCacheForTest() {
        synchronized(parcelCacheLock) {
            parcelTileLru.clear()
        }
        inFlightTiles.clear()
    }

    internal fun clearAllCachesForTest() {
        clearParcelCacheForTest()
        synchronized(loadLock) {
            cachedRawGeoJson = null
            cachedLabelPointsGeoJson = null
            cachedZones = null
        }
    }

    // ---- Geometry & Ray-Casting Helpers ----------------------------------------------------------

    private fun parseGeometryPolygons(geom: JSONObject): List<List<DoubleArray>> {
        val type = geom.optString("type", "")
        val coords = geom.optJSONArray("coordinates") ?: return emptyList()
        return when (type) {
            "Polygon" -> {
                val rings = parsePolygonRings(coords)
                if (rings.isNotEmpty()) listOf(rings) else emptyList()
            }
            "MultiPolygon" -> {
                val polys = ArrayList<List<DoubleArray>>(coords.length())
                for (p in 0 until coords.length()) {
                    val polyArr = coords.optJSONArray(p) ?: continue
                    val rings = parsePolygonRings(polyArr)
                    if (rings.isNotEmpty()) polys += rings
                }
                polys
            }
            else -> emptyList()
        }
    }

    private fun parsePolygonRings(polyCoords: JSONArray): List<DoubleArray> {
        val rings = ArrayList<DoubleArray>(polyCoords.length())
        for (r in 0 until polyCoords.length()) {
            val ringArr = polyCoords.optJSONArray(r) ?: continue
            val n = ringArr.length()
            if (n < 3) continue
            val packed = DoubleArray(n * 2)
            var count = 0
            for (k in 0 until n) {
                val pt = ringArr.optJSONArray(k) ?: continue
                if (pt.length() < 2) continue
                packed[count * 2] = pt.optDouble(0, Double.NaN)
                packed[count * 2 + 1] = pt.optDouble(1, Double.NaN)
                if (packed[count * 2].isFinite() && packed[count * 2 + 1].isFinite()) {
                    count++
                }
            }
            if (count >= 3) {
                rings += if (count == n) packed else packed.copyOf(count * 2)
            }
        }
        return rings
    }

    private fun parseOrComputeBbox(bboxArr: JSONArray?, polygons: List<List<DoubleArray>>): DoubleArray {
        if (bboxArr != null && bboxArr.length() >= 4) {
            val minLon = bboxArr.optDouble(0, Double.NaN)
            val minLat = bboxArr.optDouble(1, Double.NaN)
            val maxLon = bboxArr.optDouble(2, Double.NaN)
            val maxLat = bboxArr.optDouble(3, Double.NaN)
            if (minLon.isFinite() && minLat.isFinite() && maxLon.isFinite() && maxLat.isFinite()) {
                return doubleArrayOf(minLon, minLat, maxLon, maxLat)
            }
        }
        var minLon = Double.POSITIVE_INFINITY
        var minLat = Double.POSITIVE_INFINITY
        var maxLon = Double.NEGATIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        for (poly in polygons) {
            val outer = poly.firstOrNull() ?: continue
            var i = 0
            while (i + 1 < outer.size) {
                val lon = outer[i]
                val lat = outer[i + 1]
                if (lon < minLon) minLon = lon
                if (lon > maxLon) maxLon = lon
                if (lat < minLat) minLat = lat
                if (lat > maxLat) maxLat = lat
                i += 2
            }
        }
        return doubleArrayOf(minLon, minLat, maxLon, maxLat)
    }

    private fun bboxContains(bbox: DoubleArray, lon: Double, lat: Double): Boolean =
        lon >= bbox[0] && lon <= bbox[2] && lat >= bbox[1] && lat <= bbox[3]

    private fun pointInPolygons(lon: Double, lat: Double, polygons: List<List<DoubleArray>>): Boolean {
        for (poly in polygons) {
            if (poly.isEmpty()) continue
            if (!pointInRing(lon, lat, poly[0])) continue
            var inHole = false
            for (h in 1 until poly.size) {
                if (pointInRing(lon, lat, poly[h])) {
                    inHole = true
                    break
                }
            }
            if (!inHole) return true
        }
        return false
    }

    private fun pointInRing(lon: Double, lat: Double, ring: DoubleArray): Boolean {
        val count = ring.size / 2
        if (count < 3) return false
        var inside = false
        var j = count - 1
        for (i in 0 until count) {
            val xi = ring[i * 2]
            val yi = ring[i * 2 + 1]
            val xj = ring[j * 2]
            val yj = ring[j * 2 + 1]
            if ((yi > lat) != (yj > lat)) {
                val intersectLon = (xj - xi) * (lat - yi) / (yj - yi) + xi
                if (lon < intersectLon) {
                    inside = !inside
                }
            }
            j = i
        }
        return inside
    }

    private fun firstNonBlank(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val s = obj.optString(k, "").trim()
                if (s.isNotBlank() && !s.equals("null", ignoreCase = true)) return s
            }
        }
        return ""
    }

    private fun firstFiniteDouble(obj: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.optDouble(k, Double.NaN)
                if (v.isFinite()) return v
            }
        }
        return null
    }
}
