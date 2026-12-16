package org.tucsoncommunity.kokoho.ui

import android.graphics.RectF
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import org.tucsoncommunity.kokoho.data.ProbeLog
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.util.Prefs
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Kokoho's map on its [MapEngine] (OpenFreeMap or Mapbox): the light or night style, and every
 * layer drawn on it - devices and their pinpoint circles, plate / speed / red-light cameras, CCTV
 * with their view, cell towers, drones, police aircraft, Waze reports and the trace - with the same
 * details on a tap as before. The screen around it ([MapFragment]) owns the buttons, the camera
 * and your position; this owns what is drawn.
 */
internal class RfMap(private val activity: AppCompatActivity, val map: MapEngine) {

    companion object {
        const val TRACE_COLOR = "#E0622D"
        const val PAST_TRACE_COLOR = "#1F5FBF"
        private const val DRONE_COLOR = "#1F5FBF"
        /** Vector zoom levels sit ~1 below the old raster map's for the same scale (512-pixel tiles). */
        const val CAMERAS_MIN_ZOOM = 8.0
        /** Manned aircraft flight tracks auto-hide at close street zoom (`z >= 15.0`); drone tracks remain visible at all zooms. */
        const val AIRCRAFT_TRACK_MAX_ZOOM = 15.0
        /** Manned aircraft flight tracks render at 75% opacity (0.75f / alpha 191 / 0xBF) beneath ground sightings and routes. */
        const val AIRCRAFT_TRACK_OPACITY = 0.75
        const val AIRCRAFT_TRACK_OPACITY_F = 0.75f
        const val AIRCRAFT_TRACK_ALPHA = 0xBF // 191
        private const val CCTV_MIN_ZOOM = 11.0
        private const val CCTV_CONE_ZOOM = 14.0
        /** Plate, speed and red-light cameras' facing cones show from here (a street's scale). */
        private const val CAMERA_CONE_ZOOM = 13.0
        /** Drawn view of a road camera: about how far a plate reader reads, and its usual width. */
        private const val CAMERA_CONE_M = 60.0
        private const val CAMERA_CONE_DEG = 40.0

        private const val PRECISION = "rf-precision"; private const val CONES = "rf-cctv-cones"
        internal const val RING_KIND_PRIMARY = "primary"
        internal const val RING_KIND_MAX_PRECISION = "max_precision"
        internal const val RING_KIND_LIVE_DRIFT = "live_drift"
        private const val DRONE_DOME_2D = "rf-drone-dome-2d"
        private const val CAM_CONES = "rf-camera-cones"
        private const val HEAT = "rf-kokoho-heat"
        private const val FLIGHT_TRACKS = "rf-flight-tracks"
        internal const val DRONE_TRACKS = "rf-drone-tracks"
        private const val FLIGHT_TRENDS = "rf-flight-trends"
        private const val TRACE = "rf-trace"; internal const val TRACE_CLOSE = "rf-trace-close"; private const val DRONE_LINES = "rf-drone-lines"
        private const val CCTV = "rf-cctv"; private const val CAMERAS = "rf-cameras"
        private const val DEVICES = "rf-devices"; private const val DOTS = "rf-device-dots"; private const val TRACK_MARKERS = "rf-device-track-markers"; private const val LABELS = "rf-device-labels"
        private const val LOCATIONS = "rf-kokoho-locations"; private const val LOCATION_LABELS = "rf-kokoho-location-labels"
        private const val LOCATIONS_UNC = "rf-kokoho-locations-unc"

        private val TAIL_TOKEN_REGEX = Regex("\\b(?:N[1-9][0-9A-Z]{1,4}|\\d{2}-\\d{4,5})\\b", RegexOption.IGNORE_CASE)
        private val ICAO_HEX_TOKEN_REGEX = Regex("\\b(?:ICAO\\s+)?([0-9A-F]{6})\\b", RegexOption.IGNORE_CASE)
        private val AIRFRAME_TYPE_TOKEN_REGEX = Regex(
            "\\b(AS50|AS350|H125|EC120|EC130|EC135|EC45|H145|B06|B206|B407|B412|B429|MD500|MD520|MD600|R22|R44|R66|UH-?60|UH-?72|S70|PC-?12|C140|C150|C152|C170|C172|C177|C180|C182|C185|C206|C208|C210|B350|BE20|BE30|DH8[A-D]?|P68|DA40|DA42|DA62|PA-?[0-9]{2}|P28[A-Z]|SR20|SR22|M20[A-Z]?|RV-[0-9]{1,2}|MQ-?9|KFIR|K35R|AT-?802)\\b",
            RegexOption.IGNORE_CASE
        )

        private val DRONE_CONF_PREFIX_REGEX = Regex("^(?:confirmed|likely|possible)\\s+", RegexOption.IGNORE_CASE)
        private val TRAILING_STALENESS_DOT_REGEX = Regex("\\s*·\\s*\\d+[smhdw].*$", RegexOption.IGNORE_CASE)
        private val PAREN_CLAUSE_REGEX = Regex("\\s*\\([^)]*\\)")
        private val compactPuckLabelMemo = java.util.concurrent.ConcurrentHashMap<String, String>(256)

        const val FACILITY_AGENT_MERGE_RADIUS_M = 85.0
        const val FACILITY_AGENT_RADIUS_M = FACILITY_AGENT_MERGE_RADIUS_M
        const val FACILITY_AGENT_UNMERGE_RADIUS_M = 95.0
        const val FACILITY_AGENT_MERGE_MAX_UNCERTAINTY_M = 95
        const val FACILITY_AGENT_SPLIT_ZOOM = 16.5
        const val FACILITY_AGENT_PRECISE_MAX_RADIUS_M = 90
        const val FACILITY_AGENT_MIN_SEPARATION_M = 25.0

        internal data class FacilityAgentPartition(
            val visibleGroundThreats: List<org.tucsoncommunity.kokoho.posture.EvaluatedThreat>,
            val presentAgentsByFacilityId: Map<String, List<org.tucsoncommunity.kokoho.posture.EvaluatedThreat>>,
            val mergedAgentRings: List<org.tucsoncommunity.kokoho.posture.EvaluatedThreat> = emptyList()
        )

        /**
         * Returns true when [t] is a portable agent/radio emitter (BLE tactical radio `hw:kit:radio:*`
         * or bodycam `hw:kit:bwc:*` / `AGENT` / `TACTICAL_RADIO`) eligible to roll into a known facility's
         * `Present Agents (N)` count. Ground vehicles (`hw:mac:` / `VEHICLE` / `EQUIPPED_VEHICLE`),
         * aircraft, drones, and facility entities ALWAYS return false so they remain distinct on the map.
         */
        internal fun isFacilityPresentAgentThreat(
            t: org.tucsoncommunity.kokoho.posture.EvaluatedThreat
        ): Boolean {
            if (t.isAircraft || t.isDrone) return false
            if (t.whatCode.equals("FACILITY", ignoreCase = true) ||
                t.whatCode.equals("VEHICLE", ignoreCase = true) ||
                t.whatCode.equals("EQUIPPED_VEHICLE", ignoreCase = true)
            ) {
                return false
            }
            val hasVehicleHardware = t.evidenceSources.any { b ->
                b.facetKey.startsWith("hw:mac:", ignoreCase = true) ||
                    b.facetKey.startsWith("hw:kit:mdt:", ignoreCase = true)
            }
            if (hasVehicleHardware) return false
            return t.whatCode.equals("TACTICAL_RADIO", ignoreCase = true) ||
                t.whatCode.equals("AGENT", ignoreCase = true) ||
                t.evidenceSources.any { b ->
                    b.kind == "COMPANION_BODY_CAM" ||
                        b.facetKey.startsWith("hw:kit:radio:", ignoreCase = true) ||
                        b.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true)
                } ||
                t.derivedCard?.constituentEmitterKeys?.any { k ->
                    k.startsWith("hw:kit:radio:", ignoreCase = true) ||
                        k.startsWith("hw:kit:bwc:", ignoreCase = true)
                } == true
        }

        /**
         * Partitions ground threats against confirmed known facilities for honest, zoom-aware `Present Agents (N)`:
         * - A portable radio / BWC only merges into a confirmed facility's `Present Agents (N)` when
         *   its centroid is within [FACILITY_AGENT_MERGE_RADIUS_M] (`85 m`) AND its uncertainty is
         *   honest/precise enough (`uncertaintyRadiusM <= 95 m`) so an imprecise `160 m` blob is never
         *   falsely claimed to be inside the building.
         * - When a merged agent moves past [FACILITY_AGENT_UNMERGE_RADIUS_M] (`> 95 m`), it naturally
         *   unmerges into a standalone puck (same proximity/separation semantics as vehicle dismount).
         * - Even while merged into a facility puck below [FACILITY_AGENT_SPLIT_ZOOM] (`16.5`), every
         *   merged agent is ALSO returned in [FacilityAgentPartition.mergedAgentRings] so its honest
         *   accuracy centroid ring remains rendered on the map.
         * - At [FACILITY_AGENT_SPLIT_ZOOM] (`>= 16.5`), precise or separated radios also render as
         *   distinct pucks. Vehicles ALWAYS stay in [FacilityAgentPartition.visibleGroundThreats].
         */
        internal fun partitionFacilityPresentAgents(
            groundThreats: List<org.tucsoncommunity.kokoho.posture.EvaluatedThreat>,
            facilities: List<org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation>,
            zoom: Double
        ): FacilityAgentPartition {
            val confirmedFacilities = facilities.filter { !it.isSuspected }
            if (confirmedFacilities.isEmpty() || groundThreats.isEmpty()) {
                return FacilityAgentPartition(groundThreats, emptyMap(), emptyList())
            }
            val presentByFac = LinkedHashMap<String, MutableList<org.tucsoncommunity.kokoho.posture.EvaluatedThreat>>()
            val assignedFacByUuid = HashMap<String, String>()
            for (t in groundThreats) {
                if (!isFacilityPresentAgentThreat(t)) continue
                if (t.uncertaintyRadiusM > FACILITY_AGENT_MERGE_MAX_UNCERTAINTY_M) continue
                val tLat = t.lat ?: continue
                val tLon = t.lon ?: continue
                var bestLoc: org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation? = null
                var bestDist = Double.MAX_VALUE
                for (loc in confirmedFacilities) {
                    val d = DeviceRegistry.metersBetween(tLat, tLon, loc.lat, loc.lon)
                    if (d <= FACILITY_AGENT_MERGE_RADIUS_M && d < bestDist) {
                        bestDist = d
                        bestLoc = loc
                    }
                }
                if (bestLoc != null) {
                    presentByFac.getOrPut(bestLoc.id) { mutableListOf() }.add(t)
                    assignedFacByUuid[t.uuid] = bestLoc.id
                }
            }
            if (assignedFacByUuid.isEmpty()) {
                return FacilityAgentPartition(groundThreats, emptyMap(), emptyList())
            }
            val distinctHighZoomUuids = HashSet<String>()
            if (zoom >= FACILITY_AGENT_SPLIT_ZOOM) {
                for ((_, agents) in presentByFac) {
                    for (a in agents) {
                        distinctHighZoomUuids += a.uuid
                    }
                }
            }
            val visibleGround = groundThreats.filter { t ->
                t.uuid !in assignedFacByUuid || t.uuid in distinctHighZoomUuids
            }
            val mergedRings = groundThreats.filter { t ->
                t.uuid in assignedFacByUuid && t.uuid !in distinctHighZoomUuids
            }
            return FacilityAgentPartition(visibleGround, presentByFac, mergedRings)
        }

        /**
         * Formats map airborne puck labels onto one compact, high-contrast line (`<= ~24 chars`),
         * stripping verbose headlines ("Unattributed Circling - Verify"), FAA owner names, and staleness strings.
         * Memoized in O(1) and strictly non-blocking on the UI thread.
         */
        internal fun formatCompactAirbornePuckLabel(
            agency: org.tucsoncommunity.kokoho.posture.KokohoAgency,
            rawLabel: String?,
            hardwareIdentifier: String? = null,
            aircraftHex: String? = null,
            altitudeFt: Int? = null,
            isDrone: Boolean = false,
            isLive: Boolean = true
        ): String {
            val memoKey = "${agency.ordinal}|${rawLabel.orEmpty()}|${hardwareIdentifier.orEmpty()}|${aircraftHex.orEmpty()}|${if (isLive) (altitudeFt ?: -1) else -2}|$isDrone"
            compactPuckLabelMemo[memoKey]?.let { return it }

            val computed = if (isDrone || agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE) {
                val cleaned = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
                    .sanitizeDroneOperatorSuffix(rawLabel.orEmpty())
                    .replace(DRONE_CONF_PREFIX_REGEX, "")
                    .replace(TRAILING_STALENESS_DOT_REGEX, "")
                    .replace(PAREN_CLAUSE_REGEX, "")
                    .trim()
                val shortDrone = when {
                    cleaned.isEmpty() || cleaned.equals("Tactical Drone", ignoreCase = true) -> "Drone"
                    cleaned.length > 18 -> cleaned.take(18).trim()
                    else -> cleaned
                }
                val altPart = if (isLive && altitudeFt != null && altitudeFt > 0) "${altitudeFt} ft" else null
                listOfNotNull(shortDrone, altPart).joinToString(" · ")
            } else {
                val combined = listOfNotNull(rawLabel, hardwareIdentifier).joinToString(" ")
                val hexClean = aircraftHex?.trim()?.removePrefix("~")?.uppercase(java.util.Locale.US)
                    ?.takeIf { it.length == 6 && it.all { c -> c.isDigit() || c in 'A'..'F' } }
                    ?: ICAO_HEX_TOKEN_REGEX.find(combined)?.groupValues?.getOrNull(1)?.uppercase(java.util.Locale.US)
                val refAir = hexClean?.let {
                    org.tucsoncommunity.kokoho.posture.KokohoReferenceTables.lookupAircraft(it, allowJvmFallbackLoad = false)
                }

                val tail = TAIL_TOKEN_REGEX.find(combined)?.value?.uppercase(java.util.Locale.US)
                    ?: refAir?.registration?.takeIf { it.isNotBlank() && !it.equals("PIA", ignoreCase = true) }?.uppercase(java.util.Locale.US)
                val parenType = combined.substringAfter('(', "").substringBefore(')', "")
                    .split('·', ',')
                    .map { it.trim() }
                    .firstOrNull { tok -> tok.length in 2..6 && tok.any { it.isDigit() } && !tok.equals(tail, ignoreCase = true) }
                    ?.uppercase(java.util.Locale.US)
                val typeCode = AIRFRAME_TYPE_TOKEN_REGEX.find(combined)?.value?.uppercase(java.util.Locale.US)
                    ?: parenType
                    ?: refAir?.icaoType?.takeIf { it.isNotBlank() }?.uppercase(java.util.Locale.US)

                val isUnattributed = agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.SUSPICIOUS ||
                    agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.UNKNOWN ||
                    rawLabel.orEmpty().contains("Unattributed", ignoreCase = true) ||
                    rawLabel.orEmpty().contains("Verify", ignoreCase = true)

                val altPart = if (isLive && altitudeFt != null && altitudeFt > 0) {
                    String.format(java.util.Locale.US, "%,d ft", altitudeFt)
                } else {
                    null
                }

                if (isUnattributed) {
                    val primary = tail ?: hexClean ?: "Aircraft"
                    val secondary = typeCode?.takeIf { !it.equals(primary, ignoreCase = true) }
                    listOfNotNull(primary, secondary, altPart).joinToString(" · ")
                } else {
                    val agShort = agency.shortName
                    val ident = tail ?: typeCode ?: hexClean
                    listOfNotNull(agShort, ident, altPart).joinToString(" · ")
                }
            }
            if (compactPuckLabelMemo.size > 512) compactPuckLabelMemo.clear()
            compactPuckLabelMemo[memoKey] = computed
            return computed
        }
        private const val DROPPED_POINT = "rf-dropped-point"; private const val SELECTED_PIN = "rf-selected-pin"
        private const val TRAVEL_CORRIDORS = "rf-travel-corridors"
        private const val WAZE = "rf-waze"; private const val DRONE_OPS = "rf-drone-ops"; private const val DRONES = "rf-drones"
        private const val AIRCRAFT = "rf-aircraft"
        private const val PINGS = "rf-pings"
        private const val WIGLE = "rf-wigle"; private const val WIGLE_COLOR = "#8E24AA"
        private const val ASKED = "rf-asked"; private const val ASKED_COLOR = "#00897B"
        private const val NAV_ROUTES = "rf-nav-routes"; private const val NAV_PLACES = "rf-nav-places"
        private const val NAV_ROUTE_COLOR = "#1A73E8"; private const val NAV_ALT_COLOR = "#7C8DA6"

        // Administrative boundary & parcel overlay sources and layers (rendered strictly beneath tactical layers).
        internal const val ADMIN_BOUNDARIES_SRC = "kokoho-admin-boundaries"
        internal const val ADMIN_LABELS_SRC = "kokoho-admin-label-points"
        internal const val PARCELS_SRC = "kokoho-parcels"
        internal const val PARCEL_HIGHLIGHT_SRC = "kokoho-parcel-highlight-src"
        internal const val PARCEL_LABELS_SRC = "kokoho-parcel-labels-src"

        internal const val ADMIN_COUNTY_FILL_LAYER = "kokoho-admin-county-fill"
        internal const val ADMIN_CITY_FILL_LAYER = "kokoho-admin-city-fill"
        internal const val ADMIN_BEAT_FILL_LAYER = "kokoho-admin-beat-fill"
        internal const val ADMIN_LINES_LAYER = "kokoho-admin-lines"
        internal const val ADMIN_LABELS_LAYER = "kokoho-admin-labels"
        internal const val PARCEL_LINES_LAYER = "kokoho-parcel-lines"
        internal const val PARCEL_HIGHLIGHT_LAYER = "kokoho-parcel-highlight"
        internal const val PARCEL_HIGHLIGHT_LINE_LAYER = "kokoho-parcel-highlight-line"
        internal const val PARCEL_LABELS_LAYER = "kokoho-parcel-labels"

        internal val ADMIN_BOUNDARY_LAYER_IDS = listOf(
            ADMIN_COUNTY_FILL_LAYER,
            ADMIN_CITY_FILL_LAYER,
            ADMIN_BEAT_FILL_LAYER,
            ADMIN_LINES_LAYER,
            ADMIN_LABELS_LAYER,
            PARCEL_LINES_LAYER,
            PARCEL_HIGHLIGHT_LAYER,
            PARCEL_HIGHLIGHT_LINE_LAYER,
            PARCEL_LABELS_LAYER
        )

        /**
         * North, east, south, west of a box grown by [fraction] on every side, clamped to valid
         * latitudes and longitudes (a view of the whole world would otherwise pass the poles).
         */
        internal fun grownBox(north: Double, east: Double, south: Double, west: Double, fraction: Double): List<Double> {
            val dLat = (north - south) * fraction; val dLon = (east - west) * fraction
            return listOf((north + dLat).coerceIn(-85.0, 85.0), (east + dLon).coerceIn(-180.0, 180.0),
                (south - dLat).coerceIn(-85.0, 85.0), (west - dLon).coerceIn(-180.0, 180.0))
        }

        private fun hex(argb: Int) = String.format("#%06X", argb and 0xFFFFFF)

        /** Map style JSON: an object (null values left out) and an array / expression. */
        internal fun o(vararg kv: Pair<String, Any?>) = JSONObject().apply { for ((k, v) in kv) if (v != null) put(k, v) }
        internal fun a(vararg v: Any) = JSONArray().apply { v.forEach { put(it) } }
    }

    var filter = DeviceFilter.ALL
    var isDark = false; private set
    /** What the CCTV layer is doing, for the status line (null while the layer is off). */
    var cctvLine: String? = null; private set
    sealed class MapSelection {
        data class Detection(
            val entityUuid: String,
            val title: String,
            val subtitle: String,
            val agencyCode: String,
            val lat: Double,
            val lon: Double,
            val radiusM: Int?
        ) : MapSelection()

        data class Facility(
            val location: org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation
        ) : MapSelection()

        data class DroppedPoint(
            val lat: Double,
            val lon: Double
        ) : MapSelection()
    }

    /** Invoked on live map when the user taps a detection, facility location, or picks an entity from a cluster. */
    var onSelectTarget: ((MapSelection) -> Unit)? = null
    /** Invoked on live map when the user taps empty map space. */
    var onTapEmpty: (() -> Unit)? = null

    /** After a camera download or an ignore changed what's on the map. */
    var onStaticChanged: (() -> Unit)? = null

    // What's on the map now, to find what a tap hit.
    private var pins: Map<String, MapPin> = emptyMap()
    private var locationsById: Map<String, org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation> = emptyMap()
    private var activeSelection: MapSelection? = null
    private var planes: Map<String, PoliceAircraft.Seen> = emptyMap()
    private var drones: Map<String, DeviceRegistry.Snapshot> = emptyMap()
    private var airThreatsByUuid: Map<String, org.tucsoncommunity.kokoho.posture.EvaluatedThreat> = emptyMap()
    private var droneThreatsByUuid: Map<String, org.tucsoncommunity.kokoho.posture.EvaluatedThreat> = emptyMap()
    private var unpinpointedAirspaceUuids: Set<String> = emptySet()
    private var standaloneOperatorUuids: Set<String> = emptySet()
    private var flightTracksByEntityUuid: Map<String, org.tucsoncommunity.kokoho.posture.KokohoHubClient.RemoteFlightTrack> = emptyMap()
    private var localDroneTrailsByUuid: Map<String, PoliceAircraft.LocalDroneTrail> = emptyMap()
    private var renderedAirPuckCoordsByUuid: Map<String, Pair<Double, Double>> = emptyMap()
    private var renderedGroundPuckCoordsByUuid: Map<String, Pair<Double, Double>> = emptyMap()
    private var cachedTrendFeatures: List<JSONObject> = emptyList()
    private var selectedFlightTrackEntityUuid: String? = null
    private var selectedFlightTrackRecord: org.tucsoncommunity.kokoho.posture.KokohoHubClient.RemoteFlightTrack? = null
    private var selectedFlightTrackColorHex: String = "#EC4899"
    private var selectedAmbientTrailPoints: List<Pair<Double, Double>> = emptyList()
    private var airborneOverlay: Airborne3dOverlayView? = null
    private var cameraTopPaddingPx: Double = 0.0
    private var lastAirborne2dHidden: Boolean? = null
    private var lastDroneDome2dHidden: Boolean? = null
    private val badgeBitmapsById = HashMap<String, android.graphics.Bitmap>()
    private val ambientPlanesByKey = HashMap<String, PoliceAircraft.Plane>()
    private var selectionRingBmp: android.graphics.Bitmap? = null
    /** The places the shown requested network was asked for, by id, and what they were drawn for. */
    private var asked: Map<String, org.tucsoncommunity.kokoho.data.ProbeBook.Spot> = emptyMap()
    private var askedDrawn: String? = null
    private var staticBox: MapEngine.Box? = null
    private val sourceJsonCache = HashMap<String, String>()
    private var projectedLedgerByUuid: Map<String, org.tucsoncommunity.kokoho.posture.EvaluatedThreat> = emptyMap()
    private var locationsDrawnKey: String? = null
    private var staticCleared = false

    /** Loads the light or night style; [onLoaded] once its layers are in. */
    fun loadStyle(dark: Boolean, onLoaded: () -> Unit) {
        isDark = dark
        map.setStyle(dark) { fresh ->
            if (activity.isFinishing || activity.isDestroyed) return@setStyle
            val rebuiltStyle = fresh || !map.hasSource(DEVICES)
            if (rebuiltStyle) safe("style") {
                recycleCachedBitmaps()
                registeredBadgeIcons.clear()
                sourceJsonCache.clear()
                locationsDrawnKey = null
                staticCleared = false
                addImages()
                addLayers(dark)
            } else safe("style") {
                // The same map turned night (Mapbox): the labels' colours follow.
                val (ink, halo) = labelColors(dark)
                map.setPaint(LABELS, "text-color", ink); map.setPaint(LABELS, "text-halo-color", halo)
                map.setPaint("$WIGLE-labels", "text-color", ink); map.setPaint("$WIGLE-labels", "text-halo-color", halo)
                map.setPaint("$ASKED-labels", "text-color", ink); map.setPaint("$ASKED-labels", "text-halo-color", halo)
                map.setPaint(ADMIN_LABELS_LAYER, "text-color", ink); map.setPaint(ADMIN_LABELS_LAYER, "text-halo-color", halo)
                map.setPaint(PARCEL_LABELS_LAYER, "text-color", ink); map.setPaint(PARCEL_LABELS_LAYER, "text-halo-color", halo)
                map.setPaint(PARCEL_LINES_LAYER, "line-color", if (dark) "#94A3B8" else "#475569")
            }
            staticBox = null
            askedDrawn = null
            locationsDrawnKey = null
            staticCleared = false
            lastAirborne2dHidden = null
            lastDroneDome2dHidden = null
            airborneOverlay?.bind(map, selectionRingBmp)
            if (rebuiltStyle) {
                safe("restoreCachedOverlays") { restoreCachedOverlaysAfterStyleReload() }
            }
            safe("loaded") { onLoaded() }
        }
    }

    /**
     * Appends live ambient aircraft features (local SDR 1090 MHz + Hub `/v1/flights/ambient`)
     * onto [aircraftFeatures] whenever All-Aircraft mode is enabled, deduplicating against [renderedHexes]
     * and honoring independent per-branch Military aircraft visibility toggles.
     */
    private fun appendAmbientAircraftFeatures(
        aircraftFeatures: MutableList<JSONObject>,
        renderedHexes: MutableSet<String>,
        nowMs: Long,
        fallbackLat: Double,
        fallbackLon: Double,
        triggerFetch: Boolean = false
    ) {
        ambientPlanesByKey.clear()
        if (!org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAircraftVisible(activity) ||
            !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAllAircraftEnabled(activity)
        ) {
            return
        }
        if (triggerFetch) {
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchAmbientAircraft(
                context = activity,
                lat = fallbackLat,
                lon = fallbackLon
            )
        }
        val ambientColor = 0xFF94A3B8.toInt()
        val ambientHexColor = "#94A3B8"
        val ambientHeliIcon = ensureBadgeIcon(MapIcons.BadgeIconKind.HELICOPTER, ambientColor, "AMBIENT_HELI")
        val ambientPlaneIcon = ensureBadgeIcon(MapIcons.BadgeIconKind.SMALL_PLANE, ambientColor, "AMBIENT_PLANE")

        // 1. Local SDR 1090 MHz unattributed aircraft (including low-altitude overhead rotorcraft)
        if (nowMs - PoliceAircraft.localAt <= 90_000L) {
            for (seen in PoliceAircraft.local) {
                val p = seen.plane
                if (!p.lat.isFinite() || !p.lon.isFinite()) continue
                if (PoliceAircraft.isGroundedOrParked(p)) continue
                val normHex = p.hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
                if (normHex.isEmpty()) continue
                val isPmc = org.tucsoncommunity.kokoho.posture.KokohoAviationRules.isPmc(
                    owner = p.owner,
                    registration = p.registration,
                    callsign = p.callsign,
                    type = p.type,
                    hex = normHex
                )
                if (p.military || isPmc) {
                    if (!org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryAircraftVisible(
                            context = activity,
                            label = "${p.owner.orEmpty()} ${p.callsign.orEmpty()}".trim(),
                            facets = listOf("adsb:icao:$normHex"),
                            owner = p.owner,
                            exactAgency = if (isPmc) "DOD_PMC" else "MILITARY"
                        )
                    ) {
                        continue
                    }
                }
                if (!renderedHexes.add(normHex)) continue
                val key = "ambient:$normHex"
                ambientPlanesByKey[key] = p
                val isHeli = p.category.equals("A7", ignoreCase = true) ||
                    org.tucsoncommunity.kokoho.posture.KokohoSignatures.isHelicopterAirframe(p.type, p.category, p.owner, hex = normHex)
                val title = p.registration?.takeIf { it.isNotBlank() }
                    ?: p.callsign?.takeIf { it.isNotBlank() }
                    ?: normHex
                val altTag = p.altitudeFt?.let { " · ${it} ft" }.orEmpty()
                aircraftFeatures += GeoJson.feature(
                    GeoJson.point(p.lat, p.lon),
                    "hex" to key,
                    "icon" to if (isHeli) ambientHeliIcon else ambientPlaneIcon,
                    "track" to (if (isHeli) 0.0 else (p.trackDeg ?: 0.0)),
                    "color" to ambientHexColor,
                    "flagged" to false,
                    "clear" to true,
                    "label" to "$title$altTag (SDR)"
                )
            }
        }
        // 2. Hub ambient nearby aircraft (/v1/flights/ambient)
        for (rec in org.tucsoncommunity.kokoho.posture.KokohoHubClient.cachedAmbientAircraft(nowMs)) {
            if (!rec.lat.isFinite() || !rec.lon.isFinite()) continue
            val normHex = rec.hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
            if (normHex.isEmpty()) continue
            val isPmc = org.tucsoncommunity.kokoho.posture.KokohoAviationRules.isPmc(
                owner = rec.owner,
                registration = rec.tail,
                callsign = rec.callsign,
                type = rec.icaoType,
                hex = normHex,
                label = rec.category
            )
            if (rec.military || isPmc) {
                if (!org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryAircraftVisible(
                        context = activity,
                        label = "${rec.owner} ${rec.callsign} ${rec.category}".trim(),
                        facets = listOf("adsb:icao:$normHex"),
                        owner = rec.owner.ifBlank { null },
                        exactAgency = if (isPmc) "DOD_PMC" else rec.category.ifBlank { "MILITARY" }
                    )
                ) {
                    continue
                }
            }
            if (!renderedHexes.add(normHex)) continue
            val key = "ambient:$normHex"
            val plane = PoliceAircraft.Plane(
                hex = normHex,
                callsign = rec.callsign.ifBlank { null },
                registration = rec.tail.ifBlank { null },
                type = rec.icaoType.ifBlank { null },
                owner = rec.owner.ifBlank { null },
                lat = rec.lat,
                lon = rec.lon,
                altitudeFt = rec.altFt?.toInt(),
                speedKt = rec.gsKt,
                trackDeg = rec.trackDeg,
                military = rec.military,
                category = rec.category.ifBlank { null }
            )
            ambientPlanesByKey[key] = plane
            val title = rec.tail.ifBlank { rec.callsign.ifBlank { normHex } }
            val typeTag = rec.icaoType.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            val altTag = rec.altFt?.let { " · ${it.toInt()} ft" }.orEmpty()
            aircraftFeatures += GeoJson.feature(
                GeoJson.point(rec.lat, rec.lon),
                "hex" to key,
                "icon" to if (rec.isHelicopter) ambientHeliIcon else ambientPlaneIcon,
                "track" to (if (rec.isHelicopter) 0.0 else (rec.trackDeg ?: 0.0)),
                "color" to ambientHexColor,
                "flagged" to false,
                "clear" to true,
                "label" to "$title$typeTag$altTag"
            )
        }
    }

    /**
     * Immediately restores cached pins, aircraft/puck sprites, flight tracks, selected flight track,
     * and local drone trails onto a newly loaded Vector or Satellite style without waiting for
     * asynchronous network `fetchFlightTracks` calls.
     */
    private fun restoreCachedOverlaysAfterStyleReload() {
        if (!ready()) return
        if (pins.isNotEmpty()) {
            drawPins(pins.values.toList())
        }
        val nowMs = System.currentTimeMillis()
        val trackWindowMs = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(activity).windowMs
        val fallbackLat = ScanForegroundService.lastFix?.latitude ?: map.camera.lat.takeIf { kotlin.math.abs(it) > 1e-4 } ?: 32.2226
        val fallbackLon = ScanForegroundService.lastFix?.longitude ?: map.camera.lon.takeIf { kotlin.math.abs(it) > 1e-4 } ?: -110.9747

        val mapAircraftVisible = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAircraftVisible(activity)
        val aircraftFeatures = ArrayList<JSONObject>(airThreatsByUuid.size + planes.size + 24)
        val renderedHexes = HashSet<String>()
        if (mapAircraftVisible) {
            for (t in airThreatsByUuid.values) {
                if (!isPinpointedAircraft(t)) continue
                t.aircraftHex?.trim()?.removePrefix("~")?.uppercase(java.util.Locale.US)?.takeIf { it.isNotEmpty() }?.let {
                    renderedHexes += it
                }
                val lat = t.lat ?: fallbackLat
                val lon = t.lon ?: fallbackLon
                val altOrDist = t.altitudeFtAgl?.let { "${it} ft" }
                    ?: org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(activity, t.nearestEdgeDistanceM)
                val cirTag = if (t.isCircling) " · CIRCLING" else ""
                val kind = if (t.isHelicopter) MapIcons.BadgeIconKind.HELICOPTER else MapIcons.BadgeIconKind.SMALL_PLANE
                val iconId = ensureBadgeIcon(kind, t.agency.mapColorArgb, t.agency.id)
                aircraftFeatures += GeoJson.feature(
                    GeoJson.point(lat, lon),
                    "hex" to t.uuid,
                    "icon" to iconId,
                    "track" to (if (t.isHelicopter) 0.0 else (t.aircraftTrackDeg ?: 0.0)),
                    "color" to t.agency.mapColorHex,
                    "flagged" to true,
                    "clear" to true,
                    "label" to "${t.label}$cirTag · $altOrDist"
                )
            }
            for ((hexKey, seen) in planes) {
                if (hexKey in airThreatsByUuid) continue
                val p = seen.plane
                val normHex = p.hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
                if (normHex.isNotEmpty()) renderedHexes += normHex
                aircraftFeatures += GeoJson.feature(
                    GeoJson.point(p.lat, p.lon),
                    "hex" to hexKey,
                    "icon" to "rf-plane-police",
                    "track" to (p.trackDeg ?: 0.0),
                    "color" to hex(MapIcons.POLICE_AIRCRAFT_COLOR),
                    "flagged" to true,
                    "clear" to true,
                    "label" to (seen.hit?.label ?: p.registration ?: p.hex)
                )
            }
            appendAmbientAircraftFeatures(
                aircraftFeatures = aircraftFeatures,
                renderedHexes = renderedHexes,
                nowMs = nowMs,
                fallbackLat = fallbackLat,
                fallbackLon = fallbackLon,
                triggerFetch = true
            )
        } else {
            ambientPlanesByKey.clear()
        }
        set(AIRCRAFT, aircraftFeatures)

        val droneFeatures = ArrayList<JSONObject>(droneThreatsByUuid.size + 4)
        val operatorFeatures = ArrayList<JSONObject>(droneThreatsByUuid.size + 4)
        val droneLineFeatures = ArrayList<JSONObject>(droneThreatsByUuid.size + 4)
        val emittedOpUuids = HashSet<String>()
        for (t in droneThreatsByUuid.values) {
            if (isStandaloneDroneOperator(t)) {
                val opLat = t.operatorLat ?: t.lat ?: continue
                val opLon = t.operatorLon ?: t.lon ?: continue
                if (emittedOpUuids.add(t.uuid)) {
                    operatorFeatures += GeoJson.feature(GeoJson.point(opLat, opLon), "mac" to t.uuid, "label" to "Drone Pilot")
                }
                continue
            }
            if (isPinpointedDrone(t)) {
                val lat = t.lat ?: fallbackLat
                val lon = t.lon ?: fallbackLon
                val iconId = ensureBadgeIcon(MapIcons.BadgeIconKind.DRONE, t.agency.mapColorArgb, t.agency.id)
                val cleanLabel = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.sanitizeDroneOperatorSuffix(t.label)
                    .ifBlank { org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.defaultDroneLabelForThreatLevel(t.threatLevel) }
                val droneTitlePrefix = if (cleanLabel.contains("drone", ignoreCase = true)) cleanLabel else "Drone · $cleanLabel"
                droneFeatures += GeoJson.feature(
                    GeoJson.point(lat, lon),
                    "mac" to t.uuid,
                    "icon" to iconId,
                    "dir" to (t.aircraftTrackDeg ?: 0.0),
                    "label" to droneTitlePrefix
                )
            }
            val opLat = t.operatorLat
            val opLon = t.operatorLon
            if (opLat != null && opLon != null && emittedOpUuids.add(t.uuid)) {
                operatorFeatures += GeoJson.feature(GeoJson.point(opLat, opLon), "mac" to t.uuid, "label" to "Drone Pilot")
                val dLat = t.lat
                val dLon = t.lon
                if (dLat != null && dLon != null) {
                    droneLineFeatures += GeoJson.feature(GeoJson.line(listOf(opLat to opLon, dLat to dLon)), "mac" to t.uuid)
                }
            }
        }
        if (droneFeatures.isNotEmpty()) set(DRONES, droneFeatures)
        if (operatorFeatures.isNotEmpty()) set(DRONE_OPS, operatorFeatures)
        if (droneLineFeatures.isNotEmpty()) set(DRONE_LINES, droneLineFeatures)

        val trackFeatures = ArrayList<JSONObject>(flightTracksByEntityUuid.size + localDroneTrailsByUuid.size + 2)
        val coveredTrackEntities = HashSet<String>()
        val denseReapply = flightTracksByEntityUuid.size > org.tucsoncommunity.kokoho.posture.MapTrackProjector.DENSE_TRACK_COUNT_THRESHOLD ||
            trackWindowMs > 24L * 3_600_000L
        for (tr in flightTracksByEntityUuid.values) {
            val ag = org.tucsoncommunity.kokoho.posture.KokohoAgency.fromCode(tr.category)
                ?: org.tucsoncommunity.kokoho.posture.KokohoAgency.DHS_AMO
            if (!mapAircraftVisible && ag != org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE) continue
            val clippedPts = tr.clippedPointsForWindow(nowMs, trackWindowMs)
            if (clippedPts.size < 2) continue
            if (tr.entityUuid.isNotBlank()) coveredTrackEntities += tr.entityUuid
            val isDrone = ag == org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE
            trackFeatures += GeoJson.feature(
                GeoJson.line(org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(clippedPts, denseMode = denseReapply)),
                "hex" to tr.entityUuid,
                "color" to ag.mapColorHex,
                "opacity" to if (isDrone) 0.86 else AIRCRAFT_TRACK_OPACITY,
                "is_drone" to isDrone
            )
        }
        for (dt in localDroneTrailsByUuid.values) {
            if (dt.entityUuid in coveredTrackEntities || dt.points.size < 2) continue
            trackFeatures += GeoJson.feature(
                GeoJson.line(org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(dt.points)),
                "hex" to dt.entityUuid,
                "color" to org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE.mapColorHex,
                "opacity" to 0.86,
                "is_drone" to true
            )
        }
        if (trackFeatures.isNotEmpty()) {
            set(FLIGHT_TRACKS, trackFeatures)
        }
        if (mapAircraftVisible && cachedTrendFeatures.isNotEmpty()) {
            set(FLIGHT_TRENDS, cachedTrendFeatures)
        }

        val selUuid = selectedFlightTrackEntityUuid
        val selRec = selectedFlightTrackRecord ?: (selUuid?.let { flightTracksByEntityUuid[it] })
        val selIsDrone = selRec?.category.equals("DRONE", ignoreCase = true) ||
            (selUuid != null && (droneThreatsByUuid.containsKey(selUuid) || localDroneTrailsByUuid.containsKey(selUuid)))
        val selClipped = when {
            !mapAircraftVisible && !selIsDrone -> emptyList()
            selUuid != null && selUuid.startsWith("ambient:") -> selectedAmbientTrailPoints
            selRec != null -> selRec.clippedPointsForWindow(nowMs, trackWindowMs)
            selUuid != null && localDroneTrailsByUuid[selUuid] != null -> localDroneTrailsByUuid[selUuid]!!.points
            else -> emptyList()
        }
        if (selClipped.size >= 2) {
            drawTrace(
                org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(selClipped),
                selectedFlightTrackColorHex,
                selUuid,
                isAircraft = !selIsDrone
            )
        }
        if (activeSelection != null) {
            drawSelection(activeSelection)
        }
        if (Prefs.mapAdminBoundariesEnabled(activity)) {
            setAdminBoundariesEnabled(true)
        }
    }

    internal fun badgeBitmapCountForTest(): Int = badgeBitmapsById.size

    internal fun hasBadgeBitmapForTest(id: String): Boolean = badgeBitmapsById.containsKey(id)

    private fun recycleCachedBitmaps() {
        for (bmp in badgeBitmapsById.values) {
            if (!bmp.isRecycled) runCatching { bmp.recycle() }
        }
        badgeBitmapsById.clear()
        selectionRingBmp?.let { bmp ->
            if (!bmp.isRecycled) runCatching { bmp.recycle() }
        }
        selectionRingBmp = null
    }

    /**
     * Deterministic UI-thread teardown before destroying the underlying MapView:
     * detaches callbacks, clears GeoJSON sources, and recycles cached badge bitmaps
     * so native GL textures and JNI references never wait for the GC finalizer.
     */
    fun destroy() {
        onSelectTarget = null
        onTapEmpty = null
        onStaticChanged = null
        airborneOverlay = null
        if (ready()) {
            val allSources = LinkedHashSet(sourceJsonCache.keys).apply {
                addAll(
                    listOf(
                        ADMIN_BOUNDARIES_SRC, ADMIN_LABELS_SRC, PARCELS_SRC, PARCEL_HIGHLIGHT_SRC, PARCEL_LABELS_SRC,
                        NAV_ROUTES, NAV_PLACES, HEAT, PRECISION, CONES, CAM_CONES,
                        FLIGHT_TRACKS, FLIGHT_TRENDS, TRACE, DRONE_LINES,
                        CCTV, CAMERAS, LOCATIONS_UNC, LOCATIONS, PINGS, DEVICES, WIGLE, ASKED,
                        WAZE, DRONE_OPS, DRONES, AIRCRAFT, DROPPED_POINT, SELECTED_PIN
                    )
                )
            }
            for (src in allSources) {
                runCatching { map.setData(src, """{"type":"FeatureCollection","features":[]}""") }
            }
        }
        sourceJsonCache.clear()
        registeredBadgeIcons.clear()
        recycleCachedBitmaps()
        pins = emptyMap()
        locationsById = emptyMap()
        activeSelection = null
        planes = emptyMap()
        drones = emptyMap()
        airThreatsByUuid = emptyMap()
        droneThreatsByUuid = emptyMap()
        unpinpointedAirspaceUuids = emptySet()
        standaloneOperatorUuids = emptySet()
        flightTracksByEntityUuid = emptyMap()
        localDroneTrailsByUuid = emptyMap()
        renderedAirPuckCoordsByUuid = emptyMap()
        renderedGroundPuckCoordsByUuid = emptyMap()
        cachedTrendFeatures = emptyList()
    }

    internal fun isSelectedAircraftEntity(entityUuid: String): Boolean {
        if (entityUuid.isBlank()) return false
        if (droneThreatsByUuid.containsKey(entityUuid) || localDroneTrailsByUuid.containsKey(entityUuid)) return false
        if (airThreatsByUuid.containsKey(entityUuid) || planes.containsKey(entityUuid)) return true
        val tr = flightTracksByEntityUuid[entityUuid] ?: selectedFlightTrackRecord?.takeIf {
            it.entityUuid.equals(entityUuid, ignoreCase = true)
        }
        return tr != null && !tr.category.equals("DRONE", ignoreCase = true)
    }

    internal fun hasSelectedNonDroneFlightTrack(): Boolean {
        val selUuid = selectedFlightTrackEntityUuid ?: return false
        val selRec = selectedFlightTrackRecord ?: flightTracksByEntityUuid[selUuid]
        if (selRec?.category.equals("DRONE", ignoreCase = true)) return false
        if (droneThreatsByUuid.containsKey(selUuid) || localDroneTrailsByUuid.containsKey(selUuid)) return false
        return true
    }

    internal fun clearNonDroneFlightTrackSelection() {
        if (!hasSelectedNonDroneFlightTrack()) return
        selectedFlightTrackEntityUuid = null
        selectedFlightTrackRecord = null
        selectedAmbientTrailPoints = emptyList()
        drawTrace(emptyList(), TRACE_COLOR)
    }

    internal fun seedCachedAirStateForTest(
        tracks: Map<String, org.tucsoncommunity.kokoho.posture.KokohoHubClient.RemoteFlightTrack>,
        selectedUuid: String? = null,
        selectedRecord: org.tucsoncommunity.kokoho.posture.KokohoHubClient.RemoteFlightTrack? = null,
        localDroneTrails: Map<String, PoliceAircraft.LocalDroneTrail> = emptyMap(),
        seenPlanes: Map<String, PoliceAircraft.Seen> = emptyMap()
    ) {
        flightTracksByEntityUuid = tracks
        selectedFlightTrackEntityUuid = selectedUuid
        selectedFlightTrackRecord = selectedRecord
        localDroneTrailsByUuid = localDroneTrails
        planes = seenPlanes
    }

    internal fun seedCustomBadgeForTest(id: String, bmp: android.graphics.Bitmap) {
        badgeBitmapsById[id] = bmp
        registeredBadgeIcons += id
    }

    fun attachAirborneOverlay(overlay: Airborne3dOverlayView?) {
        airborneOverlay = overlay
        if (overlay != null) {
            if (selectionRingBmp == null) {
                selectionRingBmp = MapIcons.selectionRingIcon(activity.resources.displayMetrics.density)
            }
            overlay.bind(map, selectionRingBmp)
        }
        lastAirborne2dHidden = null
        lastDroneDome2dHidden = null
        syncAirbornePitchState(cameraTopPaddingPx)
    }

    fun syncAirbornePitchState(topPadPx: Double = cameraTopPaddingPx) {
        cameraTopPaddingPx = topPadPx
        val overlay = airborneOverlay
        val (point3d, dome3d) = if (overlay != null) {
            overlay.onCameraMoved(topPadPx)
        } else {
            false to false
        }
        var changed = false
        if (ready() && lastAirborne2dHidden != point3d) {
            if (lastAirborne2dHidden != null) changed = true
            lastAirborne2dHidden = point3d
            val show2d = !point3d
            map.setLayerVisible(AIRCRAFT, show2d)
            map.setLayerVisible(DRONES, show2d)
            map.setLayerVisible(DRONE_OPS, show2d)
            map.setLayerVisible(DRONE_LINES, show2d)
        }
        if (ready() && lastDroneDome2dHidden != dome3d) {
            if (lastDroneDome2dHidden != null) changed = true
            lastDroneDome2dHidden = dome3d
            val showDome2d = !dome3d
            map.setLayerVisible("$DRONE_DOME_2D-fill", showDome2d)
            map.setLayerVisible("$DRONE_DOME_2D-line", showDome2d)
            map.setLayerVisible("$DRONE_DOME_2D-dots", showDome2d)
            map.setLayerVisible("$DRONE_DOME_2D-labels", showDome2d)
        }
        if (changed && activeSelection is MapSelection.Detection) {
            drawSelection(activeSelection)
        }
    }

    fun onTimeWindowChanged(newWindow: org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapTimeWindow) {
        if (!ready()) return
        val selUuid = selectedFlightTrackEntityUuid ?: return
        val selRecord = selectedFlightTrackRecord ?: flightTracksByEntityUuid[selUuid] ?: return
        val clipped = selRecord.clippedPointsForWindow(System.currentTimeMillis(), newWindow.windowMs)
        if (clipped.size >= 2) {
            drawTrace(
                org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(clipped),
                selectedFlightTrackColorHex,
                selUuid,
                isAircraft = !selRecord.category.equals("DRONE", ignoreCase = true)
            )
        } else {
            drawTrace(emptyList(), TRACE_COLOR)
        }
    }

    /**
     * Runs [block] and keeps whatever it throws here: map callbacks run inside the map engine,
     * where an exception aborts the whole app instead of failing one drawing.
     */
    inline fun safe(what: String, block: () -> Unit) {
        try { block() } catch (e: Exception) { android.util.Log.w("RfMap", "$what failed", e) }
    }

    private val registeredBadgeIcons = HashSet<String>()

    /** The same icons as before, plus agency classification badge bitmaps. */
    private fun addImages() {
        registeredBadgeIcons.clear()
        badgeBitmapsById.clear()
        val dp = activity.resources.displayMetrics.density
        map.addImage("rf-plane-police", MapIcons.planeIcon(dp, true))
        map.addImage("rf-plane", MapIcons.planeIcon(dp, false))
        map.addImage("rf-plane-clear", MapIcons.planeIcon(dp, false, clear = true))
        map.addImage("rf-drone", droneArrow(dp))
        map.addImage("rf-pilot-badge", MapIcons.classificationBadgeIcon(dp, MapIcons.BadgeIconKind.PILOT, 0xFFD97706.toInt()))
        map.addImage("rf-dropped-pin", MapIcons.droppedPinIcon(dp))
        val ringBmp = MapIcons.selectionRingIcon(dp)
        selectionRingBmp = ringBmp
        map.addImage("rf-selection-ring", ringBmp)
        map.addImage("rf-facility-fire", MapIcons.facilityBadgeIcon(dp, 0xFFDC2626.toInt(), isFire = true, isSuspected = false))
        map.addImage("rf-facility-suspected-fire", MapIcons.facilityBadgeIcon(dp, 0xFFDC2626.toInt(), isFire = true, isSuspected = true))
        for (agency in org.tucsoncommunity.kokoho.posture.KokohoAgency.entries) {
            val facId = "rf-facility-${agency.id}"
            map.addImage(facId, MapIcons.facilityBadgeIcon(dp, agency.mapColorArgb, isFire = false, isSuspected = false))
            registeredBadgeIcons += facId
            val suspFacId = "rf-facility-suspected-${agency.id}"
            map.addImage(suspFacId, MapIcons.facilityBadgeIcon(dp, agency.mapColorArgb, isFire = false, isSuspected = true))
            registeredBadgeIcons += suspFacId
        }
        for (kind in MapIcons.BadgeIconKind.entries) {
            for (agency in org.tucsoncommunity.kokoho.posture.KokohoAgency.entries) {
                val id = "rf-badge-${kind.id}-${agency.id}"
                val bmp = MapIcons.classificationBadgeIcon(dp, kind, agency.mapColorArgb)
                map.addImage(id, bmp)
                badgeBitmapsById[id] = bmp
                registeredBadgeIcons += id
            }
        }
    }

    private fun ensureBadgeIcon(kind: MapIcons.BadgeIconKind, colorArgb: Int, agencyId: String): String {
        val hexPart = String.format("%06X", colorArgb and 0xFFFFFF)
        val agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.fromCode(agencyId)
        val iconId = if (agency != null && (agency.mapColorArgb and 0xFFFFFF) == (colorArgb and 0xFFFFFF)) {
            "rf-badge-${kind.id}-${agency.id}"
        } else {
            "rf-badge-${kind.id}-$hexPart"
        }
        if (registeredBadgeIcons.add(iconId)) {
            val dp = activity.resources.displayMetrics.density
            val bmp = MapIcons.classificationBadgeIcon(dp, kind, colorArgb)
            map.addImage(iconId, bmp)
            badgeBitmapsById[iconId] = bmp
        }
        return iconId
    }

    /** Every layer, as map style JSON (the same on both engines). */
    private fun addLayers(dark: Boolean) {
        listOf(
            ADMIN_BOUNDARIES_SRC, ADMIN_LABELS_SRC, PARCELS_SRC, PARCEL_HIGHLIGHT_SRC, PARCEL_LABELS_SRC,
            NAV_ROUTES, NAV_PLACES, HEAT, PRECISION, TRAVEL_CORRIDORS, CONES, CAM_CONES, FLIGHT_TRACKS,
            FLIGHT_TRENDS, TRACE, DRONE_LINES, CCTV, CAMERAS, LOCATIONS_UNC, LOCATIONS, PINGS, DEVICES,
            WIGLE, ASKED, WAZE, DRONE_OPS, DRONES, AIRCRAFT, DROPPED_POINT, SELECTED_PIN
        ).forEach { map.addSource(it) }
        fun get(k: String) = a("get", k)
        val color = a("to-color", get("color"))
        val flagged = a("==", get("flagged"), true)
        val font = JSONArray(map.labelFont)
        val (ink, halo) = labelColors(dark)
        val overlap = arrayOf<Pair<String, Any?>>("icon-allow-overlap" to true, "icon-ignore-placement" to true)
        // Mapbox's night look is lit like a real night: a layer that gives off no light of its own goes almost
        // black on it (the route showed as dark navy, the Waze dots as black). Every overlay is given full
        // brightness there, whatever kind of layer it is; only Mapbox knows these properties, so the other
        // engine never sees them.
        val lit = map.provider == MapEngine.Provider.MAPBOX
        fun glow(type: String): List<String> = when (type) {
            "line" -> listOf("line-emissive-strength")
            "circle" -> listOf("circle-emissive-strength")
            "fill" -> listOf("fill-emissive-strength")
            "symbol" -> listOf("icon-emissive-strength", "text-emissive-strength")
            else -> emptyList()
        }
        fun layer(id: String, type: String, source: String = id, minzoom: Double? = null, maxzoom: Double? = null, filter: JSONArray? = null,
                  layout: JSONObject? = null, paint: JSONObject? = null): JSONObject {
            val lightedPaint = if (lit && glow(type).isNotEmpty()) (paint ?: JSONObject()).also { p -> glow(type).forEach { p.put(it, 1.0) } } else paint
            return o("id" to id, "type" to type, "source" to source, "minzoom" to minzoom, "maxzoom" to maxzoom, "filter" to filter, "layout" to layout, "paint" to lightedPaint)
        }
        val routeLine = o("line-cap" to "round", "line-join" to "round")
        val agencyHeatLayers = org.tucsoncommunity.kokoho.posture.KokohoAgency.entries
            .sortedByDescending { it.priorityRank }
            .map { ag ->
                val c = ag.mapColorArgb
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val rHi = kotlin.math.min(255, r + 38)
                val gHi = kotlin.math.min(255, g + 38)
                val bHi = kotlin.math.min(255, b + 38)
                layer(
                    id = "$HEAT-${ag.id}",
                    type = "heatmap",
                    source = HEAT,
                    filter = a("==", get("agency"), ag.id),
                    paint = o(
                        "heatmap-weight" to a("coalesce", get("weight"), 1.0),
                        "heatmap-intensity" to 1.15,
                        "heatmap-radius" to a("interpolate", a("linear"), a("zoom"), 8, 16.0, 11, 28.0, 14, 42.0, 16, 54.0),
                        "heatmap-opacity" to 0.50,
                        "heatmap-color" to a(
                            "interpolate", a("linear"), a("heatmap-density"),
                            0.0, "rgba($r,$g,$b,0)",
                            0.16, "rgba($r,$g,$b,0.38)",
                            0.45, "rgba($r,$g,$b,0.78)",
                            0.78, "rgba($r,$g,$b,0.96)",
                            1.0, "rgba($rHi,$gHi,$bHi,1.0)"
                        )
                    )
                )
            }
        val adminVis = if (Prefs.mapAdminBoundariesEnabled(activity)) "visible" else "none"
        val adminColor = a("coalesce", get("color"), "#64748b")
        val parcelStrokeColor = if (dark) "#94A3B8" else "#475569"
        val adminAndParcelLayers = listOf(
            // Administrative boundaries: mutually-exclusive zoom crossfade bands so the sum of
            // overlapping fill opacities NEVER exceeds 0.50 at any zoom, draped on the map/terrain plane
            // and inserted strictly BELOW all tactical Kokoho signal, ring, facility, and aircraft layers.
            // Band 1: County fill (z 4.0..8.8 at 0.50, crossfading out 8.8..9.6 -> 0.0).
            layer(
                id = ADMIN_COUNTY_FILL_LAYER,
                type = "fill",
                source = ADMIN_BOUNDARIES_SRC,
                minzoom = 4.0,
                maxzoom = 9.7,
                filter = a("==", get("tier"), "county"),
                layout = o("visibility" to adminVis),
                paint = o(
                    "fill-color" to adminColor,
                    "fill-translate-anchor" to "map",
                    "fill-opacity" to a("interpolate", a("linear"), a("zoom"), 4.0, 0.50, 8.8, 0.50, 9.6, 0.0)
                )
            ),
            // Band 2: Incorporated City + Tribal fill (crossfading in 8.8..9.6, holding 0.50 to 10.8, fading out 10.8..11.4).
            layer(
                id = ADMIN_CITY_FILL_LAYER,
                type = "fill",
                source = ADMIN_BOUNDARIES_SRC,
                minzoom = 8.8,
                maxzoom = 11.5,
                filter = a(
                    "any",
                    a("all", a("==", get("tier"), "city"), a("==", get("incorporated"), true)),
                    a("==", get("tier"), "tribal")
                ),
                layout = o("visibility" to adminVis),
                paint = o(
                    "fill-color" to adminColor,
                    "fill-translate-anchor" to "map",
                    "fill-opacity" to a("interpolate", a("linear"), a("zoom"), 8.8, 0.0, 9.6, 0.50, 10.8, 0.50, 11.4, 0.0)
                )
            ),
            // Band 3: Patrol Beat fill (crossfading in 10.8..11.4, holding 0.50 to 12.6, fading out 12.6..14.0 -> 0.0).
            // Supervisor Districts, Wards, and TPD Divisions use crisp outlines ONLY (never stacked fills).
            layer(
                id = ADMIN_BEAT_FILL_LAYER,
                type = "fill",
                source = ADMIN_BOUNDARIES_SRC,
                minzoom = 10.8,
                maxzoom = 14.1,
                filter = a("==", get("tier"), "beat"),
                layout = o("visibility" to adminVis),
                paint = o(
                    "fill-color" to adminColor,
                    "fill-translate-anchor" to "map",
                    "fill-opacity" to a("interpolate", a("linear"), a("zoom"), 10.8, 0.0, 11.4, 0.50, 12.6, 0.50, 14.0, 0.0)
                )
            ),
            // Crisp colored borders across counties, cities, tribal nations, supervisor districts, wards, TPD divisions, and patrol beats.
            layer(
                id = ADMIN_LINES_LAYER,
                type = "line",
                source = ADMIN_BOUNDARIES_SRC,
                minzoom = 4.0,
                filter = a("!", a("all", a("==", get("tier"), "city"), a("==", get("incorporated"), false))),
                layout = o("visibility" to adminVis, "line-cap" to "round", "line-join" to "round"),
                paint = o(
                    "line-color" to adminColor,
                    "line-translate-anchor" to "map",
                    "line-width" to a(
                        "interpolate", a("linear"), a("zoom"),
                        4.0, a("match", get("tier"), "county", 2.0, 0.0),
                        8.8, a("match", get("tier"), "county", 2.2, a("city", "tribal"), 2.0, 0.0),
                        10.8, a("match", get("tier"), "county", 2.4, a("city", "tribal", "division"), 2.2, a("supervisor", "ward"), 1.5, "beat", 1.4, 0.0),
                        14.0, a("match", get("tier"), "county", 2.4, a("city", "tribal", "division"), 2.2, a("supervisor", "ward", "beat"), 1.8, 0.0)
                    ),
                    "line-opacity" to a(
                        "interpolate", a("linear"), a("zoom"),
                        4.0, a("match", get("tier"), "county", 0.88, 0.0),
                        8.7, a("match", get("tier"), "county", 0.88, 0.0),
                        8.9, a("match", get("tier"), a("county", "city", "tribal"), 0.90, 0.0),
                        10.7, a("match", get("tier"), a("county", "city", "tribal"), 0.90, 0.0),
                        10.9, 0.85,
                        15.0, 0.72
                    )
                )
            ),
            // Centered single-point boundary labels (viewport pitch/rotation aligned for tilted orbit camera).
            layer(
                id = ADMIN_LABELS_LAYER,
                type = "symbol",
                source = ADMIN_LABELS_SRC,
                minzoom = 5.0,
                filter = a("!", a("all", a("==", get("tier"), "city"), a("==", get("incorporated"), false))),
                layout = o(
                    "visibility" to adminVis,
                    "text-field" to a("coalesce", get("short_name"), get("name")),
                    "text-font" to font,
                    "text-size" to a("interpolate", a("linear"), a("zoom"), 5.0, 11.0, 10.0, 12.0, 13.0, 11.5),
                    "text-max-width" to 12.0,
                    "text-pitch-alignment" to "viewport",
                    "text-rotation-alignment" to "viewport",
                    "text-optional" to true
                ),
                paint = o(
                    "text-color" to ink,
                    "text-halo-color" to halo,
                    "text-halo-width" to 2.0,
                    "text-opacity" to a(
                        "interpolate", a("linear"), a("zoom"),
                        5.0, a("match", get("tier"), "county", 0.92, 0.0),
                        9.2, a("match", get("tier"), "county", 0.92, a("city", "tribal"), 0.92, 0.0),
                        10.9, a("match", get("tier"), a("city", "tribal", "division", "beat"), 0.90, a("supervisor", "ward"), 0.75, 0.0),
                        14.0, a("match", get("tier"), a("beat", "division", "ward"), 0.85, 0.0)
                    )
                )
            ),
            // Parcel outlines, active center parcel highlight, and APN/address labels at street zoom (z >= 15.0 / 16.5).
            layer(
                id = PARCEL_LINES_LAYER,
                type = "line",
                source = PARCELS_SRC,
                minzoom = 15.0,
                layout = o("visibility" to adminVis),
                paint = o(
                    "line-color" to parcelStrokeColor,
                    "line-translate-anchor" to "map",
                    "line-width" to a("interpolate", a("linear"), a("zoom"), 15.0, 0.8, 17.0, 1.35),
                    "line-opacity" to a("interpolate", a("linear"), a("zoom"), 15.0, 0.55, 16.0, 0.80)
                )
            ),
            layer(
                id = PARCEL_HIGHLIGHT_LAYER,
                type = "fill",
                source = PARCEL_HIGHLIGHT_SRC,
                minzoom = 15.0,
                layout = o("visibility" to adminVis),
                paint = o("fill-color" to "#F59E0B", "fill-translate-anchor" to "map", "fill-opacity" to 0.24)
            ),
            layer(
                id = PARCEL_HIGHLIGHT_LINE_LAYER,
                type = "line",
                source = PARCEL_HIGHLIGHT_SRC,
                minzoom = 15.0,
                layout = o("visibility" to adminVis),
                paint = o("line-color" to "#F59E0B", "line-translate-anchor" to "map", "line-width" to 2.4, "line-opacity" to 0.95)
            ),
            layer(
                id = PARCEL_LABELS_LAYER,
                type = "symbol",
                source = PARCEL_LABELS_SRC,
                minzoom = 16.5,
                layout = o(
                    "visibility" to adminVis,
                    "text-field" to get("label"),
                    "text-font" to font,
                    "text-size" to 10.5,
                    "text-max-width" to 12.0,
                    "text-pitch-alignment" to "viewport",
                    "text-rotation-alignment" to "viewport",
                    "text-optional" to true
                ),
                paint = o(
                    "text-color" to ink,
                    "text-halo-color" to halo,
                    "text-halo-width" to 1.6,
                    "text-opacity" to 0.88
                )
            )
        )
        (adminAndParcelLayers + listOf(
            // A route to follow: the other routes offered under it, in grey, then the chosen one with a white edge.
            layer("$NAV_ROUTES-alt", "line", NAV_ROUTES, filter = a("==", get("sel"), false), layout = routeLine,
                paint = o("line-color" to NAV_ALT_COLOR, "line-width" to 6.0, "line-opacity" to 0.85)),
            layer("$NAV_ROUTES-edge", "line", NAV_ROUTES, filter = a("==", get("sel"), true), layout = routeLine,
                paint = o("line-color" to "#FFFFFF", "line-width" to 11.0)),
            layer("$NAV_ROUTES-line", "line", NAV_ROUTES, filter = a("==", get("sel"), true), layout = routeLine,
                paint = o("line-color" to NAV_ROUTE_COLOR, "line-width" to 7.0))
        ) + agencyHeatLayers + listOf(
            // Ephemeral faint dashed outer live-drift ring for fresh moving/sparse RF-only tracks
            // (strictly secondary beneath solid precision rings; agency-ranked via sortKey).
            layer("$PRECISION-drift-fill", "fill", PRECISION,
                filter = a("all", a("!=", get("droneDome"), true), a("==", get("ringKind"), RING_KIND_LIVE_DRIFT)),
                layout = o("fill-sort-key" to a("coalesce", get("sortKey"), 0)),
                paint = o("fill-color" to color, "fill-opacity" to get("fillOpacity"))),
            layer("$PRECISION-drift-line", "line", PRECISION,
                filter = a("all", a("!=", get("droneDome"), true), a("==", get("ringKind"), RING_KIND_LIVE_DRIFT)),
                layout = o("line-sort-key" to a("coalesce", get("sortKey"), 0), "line-cap" to "round", "line-join" to "round"),
                paint = o("line-color" to color, "line-width" to 1.6, "line-dasharray" to a(3.0, 3.0), "line-opacity" to get("lineOpacity"))),
            // Flagged signal radius / centroid bubbles + crisp solid innermost max-precision rings
            // (cumulative overlap capped; agency-ranked via fill-sort-key / line-sort-key so ICE renders above TPD).
            layer("$PRECISION-fill", "fill", PRECISION,
                filter = a("all", a("!=", get("droneDome"), true), a("!=", get("ringKind"), RING_KIND_LIVE_DRIFT)),
                layout = o("fill-sort-key" to a("coalesce", get("sortKey"), 0)),
                paint = o("fill-color" to color, "fill-opacity" to get("fillOpacity"))),
            layer("$PRECISION-line", "line", PRECISION,
                filter = a("all", a("!=", get("droneDome"), true), a("!=", get("ringKind"), RING_KIND_LIVE_DRIFT)),
                layout = o("line-sort-key" to a("coalesce", get("sortKey"), 0)),
                paint = o(
                    "line-color" to color,
                    "line-width" to a("case", a("==", get("ringKind"), RING_KIND_MAX_PRECISION), 2.8, 2.4),
                    "line-opacity" to get("lineOpacity")
                )),
            // Sliding distance-accuracy travel ribbons (3-lane roadway width max + terminal heading chevron).
            layer("$TRAVEL_CORRIDORS-fill", "fill", TRAVEL_CORRIDORS,
                paint = o("fill-color" to color, "fill-opacity" to a("coalesce", get("fillOpacity"), 0.24))),
            layer("$TRAVEL_CORRIDORS-line", "line", TRAVEL_CORRIDORS,
                paint = o("line-color" to color, "line-width" to 1.6, "line-opacity" to a("coalesce", get("lineOpacity"), 0.78))),
            // Unpinpointed drone 2D uncertainty circles (visible when pitch <= 4 deg; lifts into 3D dome when pitch > 4 deg).
            layer("$DRONE_DOME_2D-fill", "fill", PRECISION, filter = a("==", get("droneDome"), true),
                paint = o("fill-color" to color, "fill-opacity" to get("fillOpacity"))),
            layer("$DRONE_DOME_2D-line", "line", PRECISION, filter = a("==", get("droneDome"), true),
                paint = o("line-color" to color, "line-width" to 2.2, "line-opacity" to get("lineOpacity"))),
            // What each CCTV camera watches (zoomed in).
            layer("$CONES-fill", "fill", CONES, minzoom = CCTV_CONE_ZOOM, paint = o("fill-color" to color, "fill-opacity" to get("opacity"))),
            // Which way each plate, speed and red-light camera faces (when mapped), in its icon's colour.
            layer("$CAM_CONES-fill", "fill", CAM_CONES, minzoom = CAMERA_CONE_ZOOM, paint = o("fill-color" to color, "fill-opacity" to get("opacity"))),
            layer("$CAM_CONES-line", "line", CAM_CONES, minzoom = CAMERA_CONE_ZOOM,
                paint = o("line-color" to color, "line-width" to 1.2, "line-opacity" to a("*", get("opacity"), 2.5))),
            // Thin Chaikin-smoothed manned aircraft tracks: auto-hide at close street zoom (z >= 15.0) to keep street blocks clear.
            layer(FLIGHT_TRACKS, "line", FLIGHT_TRACKS, maxzoom = AIRCRAFT_TRACK_MAX_ZOOM,
                filter = a("!=", get("is_drone"), true),
                layout = o("line-cap" to "round", "line-join" to "round"),
                paint = o("line-color" to color, "line-width" to 2.5, "line-opacity" to a("coalesce", get("opacity"), AIRCRAFT_TRACK_OPACITY))),
            // Drone flight trails stay visible at all zoom levels (including close street zoom).
            layer(DRONE_TRACKS, "line", FLIGHT_TRACKS,
                filter = a("==", get("is_drone"), true),
                layout = o("line-cap" to "round", "line-join" to "round"),
                paint = o("line-color" to color, "line-width" to 2.5, "line-opacity" to a("coalesce", get("opacity"), 0.84))),
            // Curvature-aware forward kinematic trend / prediction path (dashed, anchored ahead of live manned aircraft pucks).
            layer(FLIGHT_TRENDS, "line", FLIGHT_TRENDS, maxzoom = AIRCRAFT_TRACK_MAX_ZOOM,
                layout = o("line-cap" to "round", "line-join" to "round"),
                paint = o("line-color" to color, "line-width" to 2.2, "line-dasharray" to a(2.2, 2.2), "line-opacity" to a("coalesce", get("opacity"), 0.64))),
            // Highlighted selected manned aircraft trace (auto-hides past close street zoom).
            layer(TRACE, "line", TRACE, maxzoom = AIRCRAFT_TRACK_MAX_ZOOM,
                filter = a("==", get("is_aircraft"), true),
                layout = o("line-cap" to "round", "line-join" to "round"),
                paint = o("line-color" to color, "line-width" to 5.0, "line-opacity" to a("coalesce", get("opacity"), AIRCRAFT_TRACK_OPACITY))),
            // Highlighted drone trail or recorded ground drive trace (visible at all zooms).
            layer(TRACE_CLOSE, "line", TRACE,
                filter = a("!=", get("is_aircraft"), true),
                layout = o("line-cap" to "round", "line-join" to "round"),
                paint = o("line-color" to color, "line-width" to 5.0, "line-opacity" to a("coalesce", get("opacity"), 1.0))),
            layer(DRONE_LINES, "line", layout = o("line-cap" to "round"),
                paint = o("line-color" to "#38BDF8", "line-width" to 2.5, "line-dasharray" to a(3.5, 2.2), "line-opacity" to 0.90)),
            layer(CCTV, "symbol", minzoom = CCTV_MIN_ZOOM, layout = o("icon-image" to get("icon"), *overlap)),
            // Plate, speed and red-light cameras; the ones whose alerts you turned off, faded.
            layer(CAMERAS, "symbol", minzoom = CAMERAS_MIN_ZOOM, layout = o("icon-image" to get("icon"), *overlap),
                paint = o("icon-opacity" to get("opacity"))),
            // A saved trace's every sighting of each device (Settings › Log every sighting in traces): small, under the devices.
            layer(PINGS, "circle", paint = o("circle-color" to color, "circle-radius" to 3.0, "circle-opacity" to 0.8)),
            // Devices: circular agency-colored icon badge when narrow enough to show a point (showDot == true).
            // Facility pucks (directory stations or emerged suspected facilities) always paint on top (sort key 2.0 > 1.0 > 0.0).
            // TRACK_CONSTRAINED (1D straight-road pass-by, side unconfirmed) renders as a hollow tappable ring marker
            // distinct from solid 2D/pinpoint pucks and from dotless OBSERVER_RING circles.
            layer(TRACK_MARKERS, "circle", DEVICES,
                filter = a("all", a("==", get("showDot"), true), a("==", get("isTrackConstrained"), true), a("!=", get("droneDome"), true)),
                paint = o("circle-radius" to 9.0, "circle-color" to "#0F172A", "circle-opacity" to a("*", get("opacity"), 0.26),
                    "circle-stroke-color" to color, "circle-stroke-width" to 3.0, "circle-stroke-opacity" to get("opacity"))),
            layer(DOTS, "symbol", DEVICES, filter = a("all", a("==", get("showDot"), true), a("!=", get("isTrackConstrained"), true), a("!=", get("droneDome"), true)),
                layout = o("icon-image" to get("icon"), "icon-size" to 0.92, *overlap,
                    "symbol-sort-key" to a("case", a("==", get("isFacility"), true), 2.0, flagged, 1.0, 0.0)),
                paint = o("icon-opacity" to get("opacity"))),
            layer(LABELS, "symbol", DEVICES, filter = a("all", flagged, a("!=", get("droneDome"), true)),
                layout = o("text-field" to get("label"), "text-font" to font, "text-size" to 13.0, "text-anchor" to "top",
                    "text-max-width" to 16.0, "text-offset" to a(0.0, 1.15), "text-optional" to true),
                paint = o("text-color" to ink, "text-halo-color" to halo, "text-halo-width" to 2.0, "text-opacity" to get("opacity"))),
            // Directory & Emerged Facility Locations rendered ABOVE ground vehicle/agent DOTS (facility-on-top rule).
            // Option A: Unsnapped SUSPECTED facilities render a translucent dashed agency-colored uncertainty
            // ring beneath the dashed-border facility badge at the posterior center.
            layer("$LOCATIONS_UNC-fill", "fill", LOCATIONS_UNC, minzoom = 8.0,
                paint = o("fill-color" to color, "fill-opacity" to 0.14)),
            layer("$LOCATIONS_UNC-line", "line", LOCATIONS_UNC, minzoom = 8.0,
                paint = o("line-color" to color, "line-width" to 2.0, "line-opacity" to 0.85,
                    "line-dasharray" to a(4.0, 3.0))),
            // DHS/Federal facilities visible from city/state zoom >= 7, municipal police/sheriff/fire from >= 10.5.
            layer("$LOCATIONS-fed", "symbol", LOCATIONS, minzoom = 7.0, filter = a("==", get("federal"), true),
                layout = o("icon-image" to get("icon"), "icon-size" to 0.96, *overlap)),
            layer("$LOCATIONS-local", "symbol", LOCATIONS, minzoom = 10.5, filter = a("==", get("federal"), false),
                layout = o("icon-image" to get("icon"), "icon-size" to 0.86, *overlap)),
            layer("$LOCATION_LABELS-fed", "symbol", LOCATIONS, minzoom = 11.0, filter = a("==", get("federal"), true),
                layout = o("text-field" to get("label"), "text-font" to font, "text-size" to 12.5, "text-anchor" to "top",
                    "text-offset" to a(0.0, 1.15), "text-optional" to true),
                paint = o("text-color" to ink, "text-halo-color" to halo, "text-halo-width" to 2.0)),
            layer("$LOCATION_LABELS-local", "symbol", LOCATIONS, minzoom = 13.0, filter = a("==", get("federal"), false),
                layout = o("text-field" to get("label"), "text-font" to font, "text-size" to 11.5, "text-anchor" to "top",
                    "text-offset" to a(0.0, 1.1), "text-optional" to true),
                paint = o("text-color" to ink, "text-halo-color" to halo, "text-halo-width" to 1.8)),
            layer("$DRONE_DOME_2D-dots", "symbol", DEVICES, filter = a("all", a("==", get("showDot"), true), a("==", get("droneDome"), true)),
                layout = o("icon-image" to get("icon"), "icon-size" to 0.92, *overlap, "symbol-sort-key" to 1.0),
                paint = o("icon-opacity" to get("opacity"))),
            layer("$DRONE_DOME_2D-labels", "symbol", DEVICES, filter = a("all", flagged, a("==", get("droneDome"), true)),
                layout = o("text-field" to get("label"), "text-font" to font, "text-size" to 13.0, "text-anchor" to "top",
                    "text-max-width" to 16.0, "text-offset" to a(0.0, 1.15), "text-optional" to true),
                paint = o("text-color" to ink, "text-halo-color" to halo, "text-halo-width" to 2.0, "text-opacity" to get("opacity"))),
            // Networks pinned from a WiGLE search: purple, with their name.
            layer(WIGLE, "circle", paint = o("circle-color" to WIGLE_COLOR, "circle-radius" to 7.0,
                "circle-stroke-color" to "#FFFFFF", "circle-stroke-width" to 2.0)),
            layer("$WIGLE-labels", "symbol", WIGLE,
                layout = o("text-field" to get("label"), "text-font" to font, "text-size" to 12.0, "text-anchor" to "top",
                    "text-offset" to a(0.0, 1.0), "text-optional" to true),
                paint = o("text-color" to ink, "text-halo-color" to halo, "text-halo-width" to 1.5)),
            // Where a requested network was asked for ("Show on map" in the list): teal, with when.
            layer(ASKED, "circle", paint = o("circle-color" to ASKED_COLOR, "circle-radius" to 7.0,
                "circle-stroke-color" to "#FFFFFF", "circle-stroke-width" to 2.0)),
            layer("$ASKED-labels", "symbol", ASKED,
                layout = o("text-field" to get("label"), "text-font" to font, "text-size" to 12.0, "text-anchor" to "top",
                    "text-offset" to a(0.0, 1.0), "text-optional" to true),
                paint = o("text-color" to ink, "text-halo-color" to halo, "text-halo-width" to 1.5)),
            // Waze reports: blue police, red accident, orange hazard, brown closure, purple jam.
            layer(WAZE, "circle", paint = o("circle-color" to color, "circle-radius" to 9.0,
                "circle-stroke-color" to "#FFFFFF", "circle-stroke-width" to 2.0)),
            // A drone's operator / ground controller position, and the airborne drone badge.
            layer(DRONE_OPS, "symbol",
                layout = o("icon-image" to "rf-pilot-badge", "icon-size" to 0.88,
                    "icon-rotation-alignment" to "viewport", *overlap,
                    "text-field" to get("label"), "text-font" to font, "text-size" to 11.5, "text-anchor" to "top",
                    "text-offset" to a(0.0, 1.35), "text-optional" to true),
                paint = o("text-color" to ink, "text-halo-color" to halo, "text-halo-width" to 2.2)),
            layer(DRONES, "symbol",
                layout = o("icon-image" to get("icon"), "icon-size" to 0.92,
                    "icon-rotation-alignment" to "viewport", *overlap,
                    "text-field" to get("label"), "text-font" to font, "text-size" to 12.0, "text-anchor" to "top",
                    "text-max-width" to 14.0, "text-offset" to a(0.0, 1.4), "text-optional" to true),
                paint = o("text-color" to ink, "text-halo-color" to halo, "text-halo-width" to 2.2)),
            // Where the route ends (red) and the stops on the way (white with a blue edge), above everything else.
            layer("$NAV_PLACES-pin", "circle", NAV_PLACES, paint = o(
                "circle-color" to a("case", a("==", get("end"), true), "#D93025", "#FFFFFF"), "circle-radius" to 9.0,
                "circle-stroke-color" to a("case", a("==", get("end"), true), "#FFFFFF", NAV_ROUTE_COLOR), "circle-stroke-width" to 3.0)),
            layer(AIRCRAFT, "symbol", layout = o("icon-image" to get("icon"), "icon-rotate" to get("track"),
                "icon-rotation-alignment" to "map",
                "icon-size" to a("interpolate", a("linear"), a("zoom"), 9, 0.82, 12, 0.98, 16, 1.2),
                *overlap, "symbol-sort-key" to a("case", flagged, 1.0, 0.0),
                "text-field" to get("label"), "text-font" to font, "text-size" to 12.0, "text-anchor" to "top",
                "text-max-width" to 14.0, "text-offset" to a(0.0, 1.5), "text-optional" to true),
                paint = o("text-color" to ink, "text-halo-color" to halo, "text-halo-width" to 2.2, "text-halo-blur" to 0.4)),
            // User-dropped map point & active map selection halo ring.
            layer(DROPPED_POINT, "symbol", layout = o("icon-image" to "rf-dropped-pin", "icon-size" to 1.0, *overlap)),
            layer(SELECTED_PIN, "symbol", layout = o("icon-image" to "rf-selection-ring", "icon-size" to 1.0, *overlap))
        )).forEach { map.addLayer(it) }
    }

    /** Device labels: text and halo colours on the light or night map. */
    private fun labelColors(dark: Boolean) = if (dark) "#FFFFFF" to "#1B1F27" else "#1B1F27" to "#FFFFFF"

    private fun ready() = map.styleLoaded

    private fun set(source: String, features: List<JSONObject>) {
        val json = GeoJson.collection(features)
        if (sourceJsonCache[source] == json) return
        sourceJsonCache[source] = json
        map.setData(source, json)
    }

    private fun setRaw(source: String, geoJson: String) {
        if (sourceJsonCache[source] == geoJson) return
        sourceJsonCache[source] = geoJson
        map.setData(source, geoJson)
    }

    /**
     * Toggles visibility of all administrative boundary and parcel layers.
     * Loads the offline `admin_boundaries_az.geojson` asset lazily on first enable.
     */
    fun setAdminBoundariesEnabled(enabled: Boolean) {
        if (!ready()) return
        if (enabled) {
            setRaw(ADMIN_BOUNDARIES_SRC, org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.rawGeoJson(activity))
            setRaw(ADMIN_LABELS_SRC, org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.labelPointsGeoJson(activity))
        } else {
            setRaw(PARCELS_SRC, GeoJson.EMPTY)
            setRaw(PARCEL_HIGHLIGHT_SRC, GeoJson.EMPTY)
            setRaw(PARCEL_LABELS_SRC, GeoJson.EMPTY)
        }
        for (layerId in ADMIN_BOUNDARY_LAYER_IDS) {
            map.setLayerVisible(layerId, enabled)
        }
    }

    /**
     * Updates the parcel GeoJSON sources for the current viewport when Boundaries are enabled
     * and camera zoom >= 15.0, highlighting [activeParcel] at the map center.
     */
    fun syncParcelLayers(activeParcel: org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.ParcelInfo?) {
        if (!ready()) return
        if (!Prefs.mapAdminBoundariesEnabled(activity)) {
            setRaw(PARCELS_SRC, GeoJson.EMPTY)
            setRaw(PARCEL_HIGHLIGHT_SRC, GeoJson.EMPTY)
            setRaw(PARCEL_LABELS_SRC, GeoJson.EMPTY)
            return
        }
        val cam = map.camera
        if (cam.zoom < org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.PARCEL_MIN_ZOOM) {
            setRaw(PARCELS_SRC, GeoJson.EMPTY)
            setRaw(PARCEL_HIGHLIGHT_SRC, GeoJson.EMPTY)
            setRaw(PARCEL_LABELS_SRC, GeoJson.EMPTY)
            return
        }
        val box = map.visibleBox() ?: return
        val (polyJson, lblJson, hlJson) = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.buildViewportParcelGeoJson(
            north = box.north,
            east = box.east,
            south = box.south,
            west = box.west,
            activeParcel = activeParcel
        )
        setRaw(PARCELS_SRC, polyJson)
        setRaw(PARCEL_LABELS_SRC, lblJson)
        setRaw(PARCEL_HIGHLIGHT_SRC, hlJson)
    }

    /** Devices (and their radius circles, plus any merged-agent honest centroid rings); returns what was drawn. */
    fun drawPins(shown: List<MapPin>, extraCircles: List<MapPin> = emptyList()) {
        if (!ready()) return
        pins = shown.associateBy { it.mac }
        set(DEVICES, shown.map { p ->
            // Place the text label on the north rim of the circle when rendered as a circle (!showDot), or at the point when pinpointed
            val (labelLat, labelLon) = if (!p.showDot && p.radiusM != null && p.radiusM > 0.0) {
                MapGeo.offset(p.lat, p.lon, p.radiusM, 0.0)
            } else {
                p.lat to p.lon
            }
            val iconId = p.customIconId ?: ensureBadgeIcon(p.iconKind, p.color, p.agencyId)
            val isFacPin = p.customIconId?.startsWith("rf-facility-") == true
            GeoJson.feature(
                GeoJson.point(labelLat, labelLon),
                "mac" to p.mac,
                "label" to p.label.take(110),
                "color" to hex(p.color),
                "icon" to iconId,
                "flagged" to p.flagged,
                "showDot" to p.showDot,
                "isTrackConstrained" to p.isTrackConstrained,
                "opacity" to p.opacity,
                "droneDome" to p.isDroneDome,
                "isFacility" to isFacPin
            )
        })
        val circlePins = (shown.filter { it.radiusM != null && it.radiusM > 0.0 } +
            extraCircles.filter { it.radiusM != null && it.radiusM > 0.0 })
            .sortedBy { p -> circlePinSortKey(p) }
        val streetZoom = map.camera.zoom >= 15.0
        val precisionFeatures = ArrayList<JSONObject>(circlePins.size * 2)
        for (p in circlePins) {
            val pRad = p.radiusM!!
            val pSortKey = circlePinSortKey(p, pRad)
            var overlapCount = 0
            for (q in circlePins) {
                val qRad = q.radiusM ?: continue
                if (p.isDroneDome != q.isDroneDome) continue
                val dM = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters(p.lat, p.lon, q.lat, q.lon)
                if (dM <= kotlin.math.max(pRad, qRad) * 0.85) {
                    overlapCount++
                }
            }
            val k = overlapCount.coerceAtLeast(1)
            // Keep street-level roads and buildings readable through stacked circles:
            // street zoom (>= 15.0) caps cumulative stacked fill at <= 0.24 (vs legacy 0.80 solid flood);
            // wider zoom caps cumulative fill at <= 0.38, while strokes stay crisp.
            val maxCumFill = if (streetZoom) 0.24 else 0.38
            val perCircleFillCap = 1.0 - Math.pow(1.0 - maxCumFill, 1.0 / k.toDouble())
            val baseOp = p.opacity.coerceIn(0.0, 1.0)
            val baseFill = (when {
                streetZoom && p.isDroneDome -> 0.14
                streetZoom -> 0.11
                p.isDroneDome -> 0.22
                else -> 0.20
            }) * baseOp
            val fillOpacity = kotlin.math.min(baseFill, perCircleFillCap).coerceIn(0.025, maxCumFill)
            val lineOpacity = ((if (streetZoom) 0.65 else 0.72) * baseOp / kotlin.math.sqrt(k.toDouble())).coerceIn(0.18, 0.76)

            // 1. Ephemeral faint dashed outer live-drift ring (strictly secondary to solid precision rings).
            val driftRad = p.liveDriftRadiusM
            if (!p.isDroneDome && driftRad != null && driftRad > pRad + org.tucsoncommunity.kokoho.posture.EvaluatedThreat.LIVE_DRIFT_RING_MARGIN_M) {
                val driftSortKey = circlePinSortKey(p, driftRad)
                val driftFillOpacity = (0.03 * baseOp).coerceIn(0.015, 0.035)
                val driftLineOpacity = (0.42 * baseOp).coerceIn(0.16, 0.44)
                precisionFeatures += GeoJson.feature(
                    GeoJson.polygon(MapGeo.circle(p.lat, p.lon, driftRad, n = 36)),
                    "color" to hex(p.color),
                    "mac" to p.mac,
                    "ringKind" to RING_KIND_LIVE_DRIFT,
                    "radiusM" to driftRad,
                    "opacity" to p.opacity,
                    "fillOpacity" to driftFillOpacity,
                    "lineOpacity" to driftLineOpacity,
                    "sortKey" to driftSortKey,
                    "droneDome" to false
                )
            }

            // 2. Primary observation precision circle at uncertaintyRadiusM.
            precisionFeatures += GeoJson.feature(
                GeoJson.polygon(MapGeo.circle(p.lat, p.lon, pRad, n = 32)),
                "color" to hex(p.color),
                "mac" to p.mac,
                "ringKind" to RING_KIND_PRIMARY,
                "radiusM" to pRad,
                "opacity" to p.opacity,
                "fillOpacity" to fillOpacity,
                "lineOpacity" to lineOpacity,
                "sortKey" to pSortKey,
                "droneDome" to p.isDroneDome
            )

            // 3. Crisp solid innermost max-precision ring anchored at minUncertaintyRadiusM.
            val minPrecRad = p.minPrecisionRadiusM
            if (!p.isDroneDome && minPrecRad != null && minPrecRad > 0.0 && minPrecRad < pRad - org.tucsoncommunity.kokoho.posture.EvaluatedThreat.MIN_PRECISION_RING_MARGIN_M) {
                val innerSortKey = circlePinSortKey(p, minPrecRad)
                val innerFillOpacity = kotlin.math.min(
                    (if (streetZoom) 0.14 else 0.18) * baseOp,
                    perCircleFillCap
                ).coerceIn(0.04, maxCumFill)
                val innerLineOpacity = ((if (streetZoom) 0.88 else 0.92) * baseOp / kotlin.math.sqrt(k.toDouble())).coerceIn(0.32, 0.95)
                precisionFeatures += GeoJson.feature(
                    GeoJson.polygon(MapGeo.circle(p.lat, p.lon, minPrecRad, n = 32)),
                    "color" to hex(p.color),
                    "mac" to p.mac,
                    "ringKind" to RING_KIND_MAX_PRECISION,
                    "radiusM" to minPrecRad,
                    "opacity" to p.opacity,
                    "fillOpacity" to innerFillOpacity,
                    "lineOpacity" to innerLineOpacity,
                    "sortKey" to innerSortKey,
                    "droneDome" to false
                )
            }
        }
        set(PRECISION, precisionFeatures)
    }

    private fun circlePinSortKey(p: MapPin, radiusOverrideM: Double? = p.radiusM): Int {
        val memberRank = p.groupMembers.minOfOrNull { it.agency.priorityRank }
        val agencyRank = memberRank
            ?: org.tucsoncommunity.kokoho.posture.KokohoAgency.entries
                .firstOrNull { it.id.equals(p.agencyId, ignoreCase = true) }
                ?.priorityRank
            ?: 10
        val clampedRank = agencyRank.coerceIn(1, 99)
        val clampedRad = (radiusOverrideM?.toInt() ?: 0).coerceIn(0, 9999)
        return (100 - clampedRank) * 10000 - clampedRad
    }

    /** Draws a single drone's operator pin and tether line on detail views (clears when opLat/opLon are null). */
    fun drawSingleDroneOperator(uuid: String, droneLat: Double, droneLon: Double, opLat: Double?, opLon: Double?) {
        if (!ready()) return
        if (opLat == null || opLon == null) {
            set(DRONE_OPS, emptyList())
            set(DRONE_LINES, emptyList())
            return
        }
        set(DRONE_OPS, listOf(GeoJson.feature(GeoJson.point(opLat, opLon), "mac" to uuid, "label" to "Drone Pilot")))
        set(DRONE_LINES, listOf(GeoJson.feature(GeoJson.line(listOf(opLat to opLon, droneLat to droneLon)), "mac" to uuid)))
    }

    /**
     * Routes to follow: [lines] as (lat, lon) lists, the one at [selected] on top in blue and the
     * others grey. Empty clears them.
     */
    fun drawRoutes(lines: List<List<Pair<Double, Double>>>, selected: Int) {
        if (!ready()) return
        set(NAV_ROUTES, lines.mapIndexedNotNull { i, pts ->
            if (pts.size < 2) null else GeoJson.feature(GeoJson.line(pts), "sel" to (i == selected), "idx" to i)
        })
    }

    /** The destination and the stops on the way ([stops] white, [end] red). Null clears them. */
    fun drawNavPlaces(stops: List<Pair<Double, Double>>, end: Pair<Double, Double>?) {
        if (!ready()) return
        set(NAV_PLACES, stops.map { GeoJson.feature(GeoJson.point(it.first, it.second), "end" to false) } +
            listOfNotNull(end?.let { GeoJson.feature(GeoJson.point(it.first, it.second), "end" to true) }))
    }

    /**
     * Dumb projection of engine-computed [KokohoGraphBridge.MotionCorridorDto] sliding travel
     * ribbons (capped to plausible 3-lane roadway width <= 6.0m half-width) + terminal heading arrow.
     */
    private fun drawTravelCorridors(threats: List<org.tucsoncommunity.kokoho.posture.EvaluatedThreat>) {
        if (!ready()) return
        val feats = ArrayList<JSONObject>()
        for (t in threats) {
            val corr = t.motionCorridor ?: continue
            if (!corr.regime.equals("SLIDING_CORRIDOR", ignoreCase = true) || corr.samples.size < 2) continue
            val pts = corr.samples
            val colorHex = String.format(java.util.Locale.US, "#%06X", t.agency.mapColorArgb and 0xFFFFFF)
            val leftEdge = ArrayList<Pair<Double, Double>>(pts.size)
            val rightEdge = ArrayList<Pair<Double, Double>>(pts.size)
            for (i in pts.indices) {
                val cur = pts[i]
                val prev = pts[(i - 1).coerceAtLeast(0)]
                val next = pts[(i + 1).coerceAtMost(pts.lastIndex)]
                val dLat = next.lat - prev.lat
                val dLon = (next.lon - prev.lon) * kotlin.math.cos(Math.toRadians(cur.lat))
                val segBrg = ((Math.toDegrees(kotlin.math.atan2(dLon, dLat)) % 360.0) + 360.0) % 360.0
                val hw = cur.halfWidthM.toDouble().coerceIn(2.0, 6.0)
                leftEdge += MapGeo.offset(cur.lat, cur.lon, hw, (segBrg + 270.0) % 360.0)
                rightEdge += MapGeo.offset(cur.lat, cur.lon, hw, (segBrg + 90.0) % 360.0)
            }
            val ring = ArrayList<Pair<Double, Double>>(pts.size * 2 + 1)
            ring.addAll(leftEdge)
            ring.addAll(rightEdge.reversed())
            ring.add(ring.first())
            feats += GeoJson.feature(
                GeoJson.polygon(ring),
                "color" to colorHex,
                "fillOpacity" to 0.24,
                "lineOpacity" to 0.72
            )
            val hdg = corr.terminalHeadingDeg?.toDouble()
            if (hdg != null && hdg.isFinite()) {
                val endPt = pts.last()
                val tip = MapGeo.offset(endPt.lat, endPt.lon, 10.0, hdg)
                val wingL = MapGeo.offset(endPt.lat, endPt.lon, 5.5, (hdg + 235.0) % 360.0)
                val wingR = MapGeo.offset(endPt.lat, endPt.lon, 5.5, (hdg + 125.0) % 360.0)
                feats += GeoJson.feature(
                    GeoJson.polygon(listOf(tip, wingL, wingR, tip)),
                    "color" to colorHex,
                    "fillOpacity" to 0.88,
                    "lineOpacity" to 0.95
                )
            }
        }
        set(TRAVEL_CORRIDORS, feats)
    }

    /** Draws or clears the active selection ring and optional dropped-point pin. */
    fun drawSelection(selection: MapSelection?) {
        activeSelection = selection
        val selectedUuid = (selection as? MapSelection.Detection)?.entityUuid
        if (selectedUuid == null || !selectedUuid.equals(selectedFlightTrackEntityUuid, ignoreCase = true)) {
            selectedFlightTrackEntityUuid = null
            selectedFlightTrackRecord = null
            selectedAmbientTrailPoints = emptyList()
            if (ready()) drawTrace(emptyList(), TRACE_COLOR)
        }
        airborneOverlay?.updateSelection(selectedUuid)
        if (!ready()) return
        when (selection) {
            null -> {
                set(DROPPED_POINT, emptyList())
                set(SELECTED_PIN, emptyList())
            }
            is MapSelection.DroppedPoint -> {
                set(DROPPED_POINT, listOf(GeoJson.feature(GeoJson.point(selection.lat, selection.lon))))
                set(SELECTED_PIN, listOf(GeoJson.feature(GeoJson.point(selection.lat, selection.lon))))
            }
            is MapSelection.Detection -> {
                set(DROPPED_POINT, emptyList())
                val isPilotSel = selection.title.startsWith("Drone Pilot", ignoreCase = true) ||
                    selection.entityUuid in standaloneOperatorUuids
                val latestPuck = if (!isPilotSel) {
                    renderedAirPuckCoordsByUuid[selection.entityUuid]
                        ?: renderedGroundPuckCoordsByUuid[selection.entityUuid]
                } else null
                val haloLat = latestPuck?.first ?: selection.lat
                val haloLon = latestPuck?.second ?: selection.lon
                if (latestPuck != null && (haloLat != selection.lat || haloLon != selection.lon)) {
                    activeSelection = selection.copy(lat = haloLat, lon = haloLon)
                }
                val is3dPointTarget = airborneOverlay?.is3dActive() == true &&
                    ((selection.entityUuid in airThreatsByUuid ||
                        selection.entityUuid in droneThreatsByUuid ||
                        selection.entityUuid in standaloneOperatorUuids) &&
                        selection.entityUuid !in unpinpointedAirspaceUuids)
                val is3dDomeTarget = airborneOverlay?.isDome3dActive() == true &&
                    selection.entityUuid in unpinpointedAirspaceUuids
                if (is3dPointTarget || is3dDomeTarget) {
                    // Selection halo is drawn around the elevated 3D puck, crisp operator dot, or 3D airspace dome in Airborne3dOverlayView
                    set(SELECTED_PIN, emptyList())
                } else {
                    set(SELECTED_PIN, listOf(GeoJson.feature(GeoJson.point(haloLat, haloLon))))
                }
            }
            is MapSelection.Facility -> {
                set(DROPPED_POINT, emptyList())
                set(SELECTED_PIN, listOf(GeoJson.feature(GeoJson.point(selection.location.lat, selection.location.lon))))
            }
        }
    }

    /** Draws civic/facility Location pins, skipping GeoJSON rebuilds whenever visibility filters and merged exclusions are unchanged. */
    fun drawLocations(
        excludedIds: Set<String> = emptySet(),
        presentAgentCountsByLocationId: Map<String, Int> = emptyMap()
    ) {
        if (!ready()) return
        val visible = org.tucsoncommunity.kokoho.posture.KokohoDirectory.visibleLocations(activity)
        locationsById = visible.associateBy { it.id }
        val excludedKey = if (excludedIds.isEmpty()) "" else excludedIds.sorted().joinToString(",")
        val presentKey = if (presentAgentCountsByLocationId.isEmpty()) {
            ""
        } else {
            presentAgentCountsByLocationId.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
        }
        val suspSig = visible.filter { it.isSuspected }
            .joinToString(";") { "${it.id}:${"%.5f".format(it.lat)},${"%.5f".format(it.lon)}:${it.positionMode}:${it.uncertaintyRadiusM?.toInt() ?: 0}" }
        val key = "${visible.size}|$suspSig|${visible.firstOrNull()?.id.orEmpty()}|${visible.lastOrNull()?.id.orEmpty()}|$excludedKey|$presentKey"
        if (key == locationsDrawnKey) return
        locationsDrawnKey = key
        val drawn = if (excludedIds.isEmpty()) visible else visible.filter { it.id !in excludedIds }
        val uncFeatures = ArrayList<JSONObject>()
        set(LOCATIONS, drawn.map { loc ->
            val isFire = loc.locationGroup.equals("FIRE", ignoreCase = true) ||
                loc.title.contains("Fire", ignoreCase = true) ||
                loc.description.contains("Fire", ignoreCase = true)
            val ag = loc.agency
            val iconId = when {
                isFire && loc.isSuspected -> "rf-facility-suspected-fire"
                isFire -> "rf-facility-fire"
                loc.isSuspected -> "rf-facility-suspected-${ag.id}"
                else -> "rf-facility-${ag.id}"
            }
            val isFed = loc.locationGroup.equals("FEDERAL", ignoreCase = true) || ag.isDhs
            if (loc.shouldShowUncertaintyRing) {
                val uncM = (loc.uncertaintyRadiusM ?: 110.0).coerceIn(30.0, 500.0)
                val hexColor = if (isFire) "#EF4444" else String.format(java.util.Locale.US, "#%06X", ag.mapColorArgb and 0xFFFFFF)
                uncFeatures += GeoJson.feature(
                    GeoJson.polygon(MapGeo.circle(loc.lat, loc.lon, uncM, n = 40)),
                    "id" to loc.id,
                    "color" to hexColor
                )
            }
            val presentAgents = presentAgentCountsByLocationId[loc.id] ?: 0
            val locLabel = if (presentAgents > 0) {
                "${loc.title.take(28)} · Present Agents ($presentAgents)"
            } else {
                loc.title.take(44)
            }
            GeoJson.feature(
                GeoJson.point(loc.lat, loc.lon),
                "id" to loc.id,
                "label" to locLabel,
                "icon" to iconId,
                "federal" to isFed
            )
        })
        set(LOCATIONS_UNC, uncFeatures)
    }

    /** A route: the trace being recorded (orange), a highlighted flight track, or a saved one (blue). */
    fun drawTrace(
        points: List<Pair<Double, Double>>,
        color: String,
        entityUuid: String? = null,
        isAircraft: Boolean = false,
        opacity: Double? = if (isAircraft) AIRCRAFT_TRACK_OPACITY else null
    ) {
        if (!ready()) return
        set(
            TRACE,
            if (points.size < 2) {
                emptyList()
            } else {
                val props = mutableListOf<Pair<String, Any?>>(
                    "color" to color,
                    "hex" to entityUuid,
                    "is_aircraft" to isAircraft
                )
                if (opacity != null) {
                    props += "opacity" to opacity
                }
                listOf(
                    GeoJson.feature(
                        GeoJson.line(points),
                        *props.toTypedArray()
                    )
                )
            }
        )
    }

    internal fun isStandaloneDroneOperator(t: org.tucsoncommunity.kokoho.posture.EvaluatedThreat): Boolean =
        !t.isAircraft &&
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isStandaloneDroneOperator(
                t.evidenceSources,
                t.hardwareIdentifier
            )

    internal fun isDroneDetection(t: org.tucsoncommunity.kokoho.posture.EvaluatedThreat): Boolean =
        !t.isAircraft &&
            !isStandaloneDroneOperator(t) && (
                t.isDrone ||
                    t.agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE ||
                    t.evidenceSources.any {
                        it.facetKey.startsWith("uas:", ignoreCase = true) ||
                            it.facetKey.startsWith("DRONE:", ignoreCase = true)
                    }
                )

    internal fun hasRemoteIdDroneEvidence(t: org.tucsoncommunity.kokoho.posture.EvaluatedThreat): Boolean =
        t.altitudeFtAgl != null ||
            t.operatorLat != null ||
            t.evidenceSources.any {
                it.facetKey.startsWith("uas:alt_ft_agl:", ignoreCase = true) ||
                    it.facetKey.startsWith("uas:op:", ignoreCase = true)
            }

    internal fun isPinpointedDrone(t: org.tucsoncommunity.kokoho.posture.EvaluatedThreat): Boolean =
        isDroneDetection(t) && (
            (t.isPinpointed && t.uncertaintyRadiusM <= 22) ||
                (hasRemoteIdDroneEvidence(t) && t.uncertaintyRadiusM <= 40)
            )

    internal fun isUnpinpointedDrone(t: org.tucsoncommunity.kokoho.posture.EvaluatedThreat): Boolean =
        isDroneDetection(t) && !isPinpointedDrone(t)

    internal fun isPinpointedAircraft(t: org.tucsoncommunity.kokoho.posture.EvaluatedThreat): Boolean =
        t.isAircraft && t.isPinpointed && t.uncertaintyRadiusM <= 65

    internal fun isUnpinpointedAircraft(t: org.tucsoncommunity.kokoho.posture.EvaluatedThreat): Boolean {
        if (isDroneDetection(t) || isStandaloneDroneOperator(t)) return false
        if (t.isAircraft) return !isPinpointedAircraft(t)
        return t.agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.DHS_AMO &&
            (!t.isPinpointed || t.uncertaintyRadiusM > 65) &&
            t.evidenceSources.none { it.kind.equals("WITNESS_REPORT", ignoreCase = true) }
    }

    /**
     * Fast-changing live layers: draws ONLY Kokoho's active flagged agency detections
     * (with overlapping radii collapsed into single circles labeled with comma-separated agencies,
     * rolling window radius/staleness fade, unpinpointed drone 3D airspace domes, pinpointed
     * Pro/Enterprise/RemoteID drones with altitude, and ADS-B aircraft with tap-to-view flight tracks).
     */
    /** Snapshot of track inputs for off-main-thread projection via [MapTrackProjector]. */
    fun trackProjectionInputs(): Triple<List<org.tucsoncommunity.kokoho.posture.KokohoHubClient.RemoteFlightTrack>, String?, String?> {
        val candidates = (
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.cachedFlightTracks() +
                flightTracksByEntityUuid.values +
                listOfNotNull(selectedFlightTrackRecord)
            ).distinctBy { it.trackUuid.ifBlank { "${it.entityUuid}:${it.startedAtMs}" } }
        val selTrackUuid = selectedFlightTrackRecord?.trackUuid?.takeIf { it.isNotBlank() }
        val selEntityId = (activeSelection as? MapSelection.Detection)?.entityUuid
        return Triple(candidates, selTrackUuid, selEntityId)
    }

    fun drawLive(
        @Suppress("UNUSED_PARAMETER") devices: List<DeviceRegistry.Snapshot>,
        precomputedSnap: org.tucsoncommunity.kokoho.posture.PostureSnapshot? = null,
        projectedTracks: org.tucsoncommunity.kokoho.posture.MapTrackProjector.ProjectedMapTracks? = null
    ): List<MapPin> {
        if (!ready()) return emptyList()
        val snap = precomputedSnap ?: org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peekImmediateMapSnapshot(activity)
        val nowMs = snap.evaluatedAtMs
        val fallbackLat = ScanForegroundService.lastFix?.latitude ?: map.camera.lat.takeIf { kotlin.math.abs(it) > 1e-4 } ?: 32.2226
        val fallbackLon = ScanForegroundService.lastFix?.longitude ?: map.camera.lon.takeIf { kotlin.math.abs(it) > 1e-4 } ?: -110.9747
        val timeWindow = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(activity)
        val heatOverlayEnabled = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapHeatOverlayEnabled(activity)

        val windowFilteredThreats = snap.mapThreats.filter { t ->
            val ageMs = (nowMs - t.lastSeenMs).coerceAtLeast(0L)
            val droneCautionOk = if (isDroneDetection(t) || isStandaloneDroneOperator(t)) {
                org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isDroneAllowedByCautionPolicy(activity, t, forAlert = false)
            } else {
                true
            }
            val milBranchOk = if (t.agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.MILITARY ||
                org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryOrPmcLabelOrCategory(t.agency.id, "${t.label} ${t.recurrenceSummary}")
            ) {
                val fKeys = t.evidenceSources.map { it.facetKey }
                val branchFacets = if (!t.aircraftHex.isNullOrBlank()) fKeys + "adsb:icao:${t.aircraftHex}" else fKeys
                if (t.isAircraft) {
                    org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryAircraftVisible(
                        activity, "${t.label} ${t.recurrenceSummary}", branchFacets, exactAgency = t.agency.id
                    )
                } else {
                    org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryEntityVisible(
                        activity, "${t.label} ${t.recurrenceSummary}", branchFacets, exactAgency = t.agency.id
                    )
                }
            } else {
                true
            }
            (t.whatCode.equals("FACILITY", ignoreCase = true) || ageMs <= timeWindow.windowMs) &&
                droneCautionOk &&
                milBranchOk &&
                org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchesMapConfirmationFilter(activity, t)
        }

        if (heatOverlayEnabled) {
            val heatFeatures = windowFilteredThreats.mapNotNull { t ->
                if (t.isAircraft) return@mapNotNull null
                if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isFlockCamera(t.hardwareIdentifier, t.title)) return@mapNotNull null
                val lat = t.lat ?: return@mapNotNull null
                val lon = t.lon ?: return@mapNotNull null
                val mass = (t.sightingCount.coerceAtLeast(1) * t.evidenceCount.coerceAtLeast(1)).toDouble()
                val weight = (0.65 + 0.35 * kotlin.math.ln(1.0 + mass)).coerceIn(0.65, 2.8)
                GeoJson.feature(GeoJson.point(lat, lon), "weight" to weight, "agency" to t.agency.id)
            }
            set(HEAT, heatFeatures)
            // Exclusive Heat mode: heatmap + facility locations ONLY; hide all detection centroids/points/circles/icons,
            // flight tracks, airborne 3D overlay, and 3D building extrusions.
            drawLocations(excludedIds = emptySet())
            drawPins(emptyList())
            set(WAZE, emptyList())
            set(WIGLE, emptyList())
            set(ASKED, emptyList())
            airThreatsByUuid = emptyMap()
            droneThreatsByUuid = emptyMap()
            drones = emptyMap()
            unpinpointedAirspaceUuids = emptySet()
            standaloneOperatorUuids = emptySet()
            flightTracksByEntityUuid = emptyMap()
            localDroneTrailsByUuid = emptyMap()
            renderedAirPuckCoordsByUuid = emptyMap()
        renderedGroundPuckCoordsByUuid = emptyMap()
            cachedTrendFeatures = emptyList()
            set(AIRCRAFT, emptyList())
            set(DRONES, emptyList())
            set(DRONE_OPS, emptyList())
            set(DRONE_LINES, emptyList())
            set(FLIGHT_TRACKS, emptyList())
            set(FLIGHT_TRENDS, emptyList())
            drawTrace(emptyList(), TRACE_COLOR)
            airborneOverlay?.updateScene(emptyList(), emptyList(), null, cameraTopPaddingPx, emptyList())
            airborneOverlay?.visibility = android.view.View.GONE
            map.setBuildings3d(false)
            if (activeSelection is MapSelection.Detection) {
                set(DROPPED_POINT, emptyList())
                set(SELECTED_PIN, emptyList())
            } else {
                drawSelection(activeSelection)
            }
            return emptyList()
        }

        set(HEAT, emptyList())
        airborneOverlay?.visibility = android.view.View.VISIBLE
        map.setBuildings3d(Prefs.mapBuildings3d(activity))

        val groundThreats = windowFilteredThreats.filter {
            !it.isAircraft &&
                !isUnpinpointedAircraft(it) &&
                !isDroneDetection(it) &&
                !isStandaloneDroneOperator(it) &&
                !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isFlockCamera(it.hardwareIdentifier, it.title)
        }
        val standaloneOperators = windowFilteredThreats.filter {
            isStandaloneDroneOperator(it) &&
                !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isFlockCamera(it.hardwareIdentifier, it.title)
        }
        val unpinpointedDrones = windowFilteredThreats.filter {
            isUnpinpointedDrone(it) &&
                !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isFlockCamera(it.hardwareIdentifier, it.title)
        }
        val mapAircraftVisible = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAircraftVisible(activity)
        val pinpointedAirThreats = if (mapAircraftVisible) {
            windowFilteredThreats.filter { isPinpointedAircraft(it) }
        } else {
            emptyList()
        }
        val unpinpointedAirThreats = if (mapAircraftVisible) {
            windowFilteredThreats.filter {
                isUnpinpointedAircraft(it) &&
                    !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isFlockCamera(it.hardwareIdentifier, it.title)
            }
        } else {
            emptyList()
        }
        val zoom = map.camera.zoom
        val zoomMergeM = org.tucsoncommunity.kokoho.posture.KokohoSignatures.zoomGravityMergeRadiusM(zoom)
        val clusterMergeM = kotlin.math.max(zoomMergeM, 12.0)
        val visibleFacilitiesForAgents = if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapLocationsVisible(activity)) {
            org.tucsoncommunity.kokoho.posture.KokohoDirectory.visibleLocations(activity)
        } else {
            emptyList()
        }
        val facilityAgentPartition = partitionFacilityPresentAgents(
            groundThreats = groundThreats,
            facilities = visibleFacilitiesForAgents,
            zoom = zoom
        )
        val activeGroundThreats = facilityAgentPartition.visibleGroundThreats
        val presentAgentCountsByLocationId = facilityAgentPartition.presentAgentsByFacilityId.mapValues { it.value.size }

        data class ThreatNode(
            val threat: org.tucsoncommunity.kokoho.posture.EvaluatedThreat,
            val lat: Double,
            val lon: Double,
            val radiusM: Double,
            val mass: Double
        )

        data class MergedCluster(
            val nodes: MutableList<ThreatNode>,
            var lat: Double,
            var lon: Double,
            var radiusM: Double,
            var totalMass: Double,
            val stations: MutableList<org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation> = mutableListOf()
        )

        val clusters = mutableListOf<MergedCluster>()
        for (t in activeGroundThreats) {
            val rawLat = t.lat ?: fallbackLat
            val rawLon = t.lon ?: fallbackLon
            val lat = rawLat
            val lon = rawLon
            val isPinpoint = t.spatialResolution == org.tucsoncommunity.kokoho.posture.SpatialResolution.PINPOINT
            val isObserverRingNode = t.spatialResolution == org.tucsoncommunity.kokoho.posture.SpatialResolution.OBSERVER_RING
            val r = if (isPinpoint) 0.0 else t.mapCircleRadiusM.toDouble()
            val mass = (t.sightingCount.coerceAtLeast(1) * t.evidenceCount.coerceAtLeast(1)).toDouble()
            val node = ThreatNode(t, lat, lon, r, mass)
            val match = clusters.firstOrNull { c ->
                val cIsObserverRing = c.nodes.all { it.threat.spatialResolution == org.tucsoncommunity.kokoho.posture.SpatialResolution.OBSERVER_RING }
                if (isObserverRingNode != cIsObserverRing) return@firstOrNull false
                val d = DeviceRegistry.metersBetween(lat, lon, c.lat, c.lon)
                d <= clusterMergeM
            }
            if (match != null) {
                val nextMass = match.totalMass + mass
                match.lat = ((match.lat * match.totalMass) + (lat * mass)) / nextMass
                match.lon = ((match.lon * match.totalMass) + (lon * mass)) / nextMass
                match.totalMass = nextMass
                match.nodes += node
                if (r > 0.0 && (match.radiusM == 0.0 || r < match.radiusM)) {
                    match.radiusM = r
                }
            } else {
                clusters += MergedCluster(mutableListOf(node), lat, lon, r, mass)
            }
        }

        // Second-pass gravity convergence: always stack colocated hits into one combined puck
        // (never fan colocated hits into an artificial radial ring; tap opens the selection sheet).
        // Never merge OBSERVER_RING threats into resolved (SHIFTED_AREA / PINPOINT) puck clusters.
        run {
            var i = 0
            while (i < clusters.size) {
                var j = i + 1
                while (j < clusters.size) {
                    val c1 = clusters[i]
                    val c2 = clusters[j]
                    val c1ObsRing = c1.nodes.all { it.threat.spatialResolution == org.tucsoncommunity.kokoho.posture.SpatialResolution.OBSERVER_RING }
                    val c2ObsRing = c2.nodes.all { it.threat.spatialResolution == org.tucsoncommunity.kokoho.posture.SpatialResolution.OBSERVER_RING }
                    val d = DeviceRegistry.metersBetween(c1.lat, c1.lon, c2.lat, c2.lon)
                    if (c1ObsRing == c2ObsRing && d <= clusterMergeM) {
                        val nextMass = c1.totalMass + c2.totalMass
                        c1.lat = ((c1.lat * c1.totalMass) + (c2.lat * c2.totalMass)) / nextMass
                        c1.lon = ((c1.lon * c1.totalMass) + (c2.lon * c2.totalMass)) / nextMass
                        c1.totalMass = nextMass
                        c1.nodes.addAll(c2.nodes)
                        if (c2.radiusM > 0.0 && (c1.radiusM == 0.0 || c2.radiusM < c1.radiusM)) {
                            c1.radiusM = c2.radiusM
                        }
                        clusters.removeAt(j)
                    } else {
                        j++
                    }
                }
                i++
            }
        }

        // Merge nearby visible Facility Locations (Stations) into overlapping/adjacent detection centroids
        // so the centroid shows the Station's icon above and lists the Station(s) FIRST in the comma-separated label!
        val mergedStationIds = HashSet<String>()
        if (zoomMergeM > 0.0 && clusters.isNotEmpty() &&
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapLocationsVisible(activity)
        ) {
            val candidateStations = org.tucsoncommunity.kokoho.posture.KokohoDirectory.visibleLocations(activity).filter { loc ->
                val isFed = loc.locationGroup.equals("FEDERAL", ignoreCase = true) || loc.agency.isDhs
                if (isFed) zoom >= 7.0 else zoom >= 10.5
            }
            for (loc in candidateStations) {
                var bestCluster: MergedCluster? = null
                var bestDist = Double.MAX_VALUE
                for (c in clusters) {
                    val thresholdM = kotlin.math.max(zoomMergeM, c.radiusM.coerceAtMost(150.0))
                    val d = DeviceRegistry.metersBetween(loc.lat, loc.lon, c.lat, c.lon)
                    if (d <= thresholdM && d < bestDist) {
                        bestDist = d
                        bestCluster = c
                    }
                }
                if (bestCluster != null) {
                    val stMass = kotlin.math.max(4.0, bestCluster.totalMass * 0.35)
                    val nextMass = bestCluster.totalMass + stMass
                    bestCluster.lat = ((bestCluster.lat * bestCluster.totalMass) + (loc.lat * stMass)) / nextMass
                    bestCluster.lon = ((bestCluster.lon * bestCluster.totalMass) + (loc.lon * stMass)) / nextMass
                    bestCluster.totalMass = nextMass
                    bestCluster.stations += loc
                    mergedStationIds += loc.id
                }
            }
        }

        drawLocations(
            excludedIds = mergedStationIds,
            presentAgentCountsByLocationId = presentAgentCountsByLocationId
        )

        val nextGroundCoords = HashMap<String, Pair<Double, Double>>(clusters.size * 2)
        for (c in clusters) {
            val pos = c.lat to c.lon
            for (n in c.nodes) {
                nextGroundCoords[n.threat.uuid] = pos
            }
        }
        renderedGroundPuckCoordsByUuid = nextGroundCoords
        (activeSelection as? MapSelection.Detection)?.let { sel ->
            val updated = nextGroundCoords[sel.entityUuid]
            if (updated != null && (updated.first != sel.lat || updated.second != sel.lon)) {
                drawSelection(sel.copy(lat = updated.first, lon = updated.second))
            }
        }

        val shown = clusters.map { c ->
            val sortedStations = c.stations
                .distinctBy { it.id }
                .sortedWith(
                    compareBy<org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation> { it.agency.priorityRank }
                        .thenBy { it.title }
                )
            val threats = c.nodes.map { it.threat }
            val sorted = threats.sortedWith(
                compareBy<org.tucsoncommunity.kokoho.posture.EvaluatedThreat> {
                    if (it.whatCode.equals("FACILITY", ignoreCase = true)) 0 else 1
                }
                    .thenBy { it.agency.priorityRank }
                    .thenBy { it.nearestEdgeDistanceM }
            )
            val lead = sorted.first()
            val leadStation = sortedStations.firstOrNull()
            val leadFacilityThreat = sorted.firstOrNull { it.whatCode.equals("FACILITY", ignoreCase = true) }
            val facilityDetectionIconId = leadFacilityThreat?.let { ft ->
                if (ft.agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.FIRE) {
                    "rf-facility-fire"
                } else {
                    "rf-facility-${ft.agency.id}"
                }
            }
            val stationIconId = leadStation?.let { st ->
                val isFire = st.locationGroup.equals("FIRE", ignoreCase = true) ||
                    st.title.contains("Fire", ignoreCase = true) ||
                    st.description.contains("Fire", ignoreCase = true)
                when {
                    isFire && st.isSuspected -> "rf-facility-suspected-fire"
                    isFire -> "rf-facility-fire"
                    st.isSuspected -> "rf-facility-suspected-${st.agency.id}"
                    else -> "rf-facility-${st.agency.id}"
                }
            } ?: facilityDetectionIconId
            val formatDetectionLabel: (org.tucsoncommunity.kokoho.posture.EvaluatedThreat) -> String = { t ->
                if (t.whatCode.equals("FACILITY", ignoreCase = true)) {
                    t.title.ifBlank { t.friendlyLabel }
                } else if (t.label != t.agency.friendlyLabel && t.label.isNotBlank()) {
                    t.label
                } else {
                    t.friendlyLabel
                }
            }
            val agenciesInline = when {
                sortedStations.isNotEmpty() -> {
                    val detectionLabels = sorted.map(formatDetectionLabel)
                    (sortedStations.map { it.title } + detectionLabels).distinct().joinToString(", ")
                }
                sorted.size == 1 -> lead.title.ifBlank { lead.friendlyLabel }
                else -> sorted.map(formatDetectionLabel).distinct().joinToString(", ")
            }
            val newestMs = sorted.maxOf { it.lastSeenMs }
            val ageMs = (nowMs - newestMs).coerceAtLeast(0L)
            val staleness = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(nowMs, newestMs)
            val totalSightings = sorted.sumOf { it.sightingCount.coerceAtLeast(1) }
            val distinctSignals = sorted.sumOf { it.evidenceCount.coerceAtLeast(1) }
            val effRadiusM = if (c.radiusM > 0.0) c.radiusM.toInt() else lead.uncertaintyRadiusM
            val opacity = org.tucsoncommunity.kokoho.posture.KokohoSignatures.mapCorroborationOpacity(
                activity,
                ageMs,
                totalSightings,
                distinctSignals,
                effRadiusM
            ).toDouble()
            val windowExpandedRadiusM = org.tucsoncommunity.kokoho.posture.KokohoSignatures.projectRollingRadiusM(
                timeWindow,
                ageMs,
                effRadiusM,
                isPinpointed = false
            )
            val accText = "±${org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(activity, windowExpandedRadiusM)}"
            val isPinpointed = sorted.all { it.spatialResolution == org.tucsoncommunity.kokoho.posture.SpatialResolution.PINPOINT }
            val hasResolvedSpatial = sorted.any { it.spatialResolution != org.tucsoncommunity.kokoho.posture.SpatialResolution.OBSERVER_RING }
            val radius = if (isPinpointed) {
                null
            } else {
                org.tucsoncommunity.kokoho.posture.KokohoSignatures.projectRollingRadiusM(
                    timeWindow,
                    ageMs,
                    c.radiusM.coerceAtLeast(35.0).toInt(),
                    isPinpointed = false
                ).toDouble()
            }
            val fullDist = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatUserDistance(activity, lead.nearestEdgeDistanceM, lead.uncertaintyRadiusM)
            val note = when {
                !hasResolvedSpatial ->
                    "Confidence radius ($accText) · Last detected $staleness."
                !isPinpointed ->
                    "Triangulated area ($accText) · Last detected $staleness."
                else ->
                    "Pinpointed position · Last detected $staleness."
            }
            val stationLines = sortedStations.joinToString("\n") { st ->
                "• Station: ${st.title} (${st.agency.friendlyLabel})"
            }
            val detectionLines = sorted.joinToString("\n") { t ->
                val st = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(nowMs, t.lastSeenMs)
                val nameStr = if (t.label != t.agency.friendlyLabel && t.label.isNotBlank()) "${t.friendlyLabel} (${t.label})" else t.friendlyLabel
                "• $nameStr: ${t.title} ($st)"
            }
            val unitLines = listOf(stationLines, detectionLines).filter { it.isNotBlank() }.joinToString("\n")
            val isLeadAgent = lead.whatCode.equals("AGENT", ignoreCase = true) ||
                (lead.evidenceSources.isNotEmpty() && lead.evidenceSources.all { b ->
                    b.kind == "COMPANION_BODY_CAM" || b.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true)
                })
            val hasVehicleOuiOrKit = sorted.any { u ->
                !u.whatCode.equals("AGENT", ignoreCase = true) &&
                    u.evidenceSources.any {
                        it.facetKey.startsWith("hw:mac:", ignoreCase = true) ||
                            it.kind == "WIFI_BLE_OUI" ||
                            (it.kind.startsWith("COMPANION_") && it.kind != "COMPANION_BODY_CAM")
                    }
            }
            val badgeKind = when {
                lead.isDrone -> MapIcons.BadgeIconKind.DRONE
                lead.agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.DHS_AMO -> {
                    if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isHelicopterAirframe(null, lead.agency.id, lead.title, lead.agency)) {
                        MapIcons.BadgeIconKind.HELICOPTER
                    } else {
                        MapIcons.BadgeIconKind.SMALL_PLANE
                    }
                }
                isLeadAgent && !hasVehicleOuiOrKit -> MapIcons.BadgeIconKind.AGENT
                hasVehicleOuiOrKit -> MapIcons.BadgeIconKind.CAR
                isLeadAgent -> MapIcons.BadgeIconKind.AGENT
                else -> MapIcons.BadgeIconKind.RADIO
            }
            // Compute colocated agency gravity weights relative to cluster's center of gravity (c.lat, c.lon)
            val colocationScaleM = kotlin.math.max(100.0, kotlin.math.max(zoomMergeM * 0.75, c.radiusM * 0.85))
            val agencyGravity = mutableMapOf<org.tucsoncommunity.kokoho.posture.KokohoAgency, Double>()
            for (st in sortedStations) {
                agencyGravity[st.agency] = (agencyGravity[st.agency] ?: 0.0) + 3.0
            }
            for (n in c.nodes) {
                val distToCog = DeviceRegistry.metersBetween(n.lat, n.lon, c.lat, c.lon)
                val baseWeight = if (n.threat.whatCode.equals("FACILITY", ignoreCase = true)) {
                    kotlin.math.max(3.0, n.mass)
                } else {
                    n.mass
                }
                val colocWeight = baseWeight * kotlin.math.exp(-(distToCog * distToCog) / (2.0 * colocationScaleM * colocationScaleM))
                agencyGravity[n.threat.agency] = (agencyGravity[n.threat.agency] ?: 0.0) + colocWeight
            }
            val mixedColorArgb = if (leadStation == null && leadFacilityThreat != null && sorted.size == 1) {
                leadFacilityThreat.agency.mapColorArgb
            } else {
                org.tucsoncommunity.kokoho.posture.KokohoSignatures.mixAgencyColorsArgb(agencyGravity)
            }
            // Dumb projection over reduced SpatialResolution: OBSERVER_RING never shows a center puck at any zoom;
            // TRACK_CONSTRAINED (1D pass-by, side unconfirmed) renders a hollow tappable ring marker.
            val showCenterDot = (stationIconId != null) || sorted.any { it.spatialResolution != org.tucsoncommunity.kokoho.posture.SpatialResolution.OBSERVER_RING }
            val isTrackConstrainedPin = (stationIconId == null) && showCenterDot &&
                sorted.none {
                    it.spatialResolution == org.tucsoncommunity.kokoho.posture.SpatialResolution.SHIFTED_AREA ||
                        it.spatialResolution == org.tucsoncommunity.kokoho.posture.SpatialResolution.PINPOINT
                }
            val countTag = if (sorted.size > 1) {
                val facCnt = sorted.count { it.whatCode.equals("FACILITY", ignoreCase = true) }
                val agentCnt = sorted.count {
                    !it.whatCode.equals("FACILITY", ignoreCase = true) && (
                        it.whatCode.equals("AGENT", ignoreCase = true) ||
                            (it.evidenceSources.isNotEmpty() && it.evidenceSources.all { b ->
                                b.kind == "COMPANION_BODY_CAM" || b.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true)
                            })
                        )
                }
                val vehCnt = (sorted.size - agentCnt - facCnt).coerceAtLeast(0)
                val parts = ArrayList<String>(3)
                if (facCnt > 0) parts += "$facCnt ${if (facCnt == 1) "Facility" else "Facilities"}"
                if (vehCnt > 0) parts += "$vehCnt ${if (vehCnt == 1) "Vehicle" else "Vehicles"}"
                if (agentCnt > 0) parts += "$agentCnt ${if (agentCnt == 1) "Agent" else "Agents"}"
                if (parts.isNotEmpty()) " (${parts.joinToString(", ")})" else ""
            } else {
                ""
            }
            val minPrecisionRadiusM = if (radius == null) {
                null
            } else {
                sorted.mapNotNull { it.effectiveMinPrecisionRadiusM(radius.toInt()) }
                    .minOrNull()
                    ?.toDouble()
            }
            val liveDriftRadiusM = if (radius == null || sortedStations.isNotEmpty()) {
                null
            } else {
                sorted.filter { it.isEligibleForLiveDriftRing(nowMs, radius.toInt()) }
                    .mapNotNull { it.liveDriftRadiusM }
                    .maxOrNull()
                    ?.toDouble()
            }
            MapPin(
                mac = "kokoho:${lead.uuid}",
                lat = c.lat,
                lon = c.lon,
                label = "$agenciesInline$countTag · $accText · $staleness",
                flagged = true,
                color = mixedColorArgb,
                details = "${lead.agency.friendlyLabel} · ${lead.posture.badgeLabel}\n$fullDist · Last seen $staleness\n$unitLines",
                radiusM = radius,
                whereNote = note,
                showDot = showCenterDot,
                opacity = opacity,
                iconKind = badgeKind,
                agencyId = (leadStation?.agency ?: leadFacilityThreat?.agency ?: lead.agency).id,
                customIconId = stationIconId,
                groupFacilities = sortedStations,
                groupMembers = sorted,
                isTrackConstrained = isTrackConstrainedPin,
                minPrecisionRadiusM = minPrecisionRadiusM,
                liveDriftRadiusM = liveDriftRadiusM
            )
        }
        val dp = activity.resources.displayMetrics.density
        val droneDomePins = unpinpointedDrones.map { t ->
            val lat = t.lat ?: fallbackLat
            val lon = t.lon ?: fallbackLon
            val ageMs = (nowMs - t.lastSeenMs).coerceAtLeast(0L)
            val staleness = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(nowMs, t.lastSeenMs)
            val baseR = t.mapCircleRadiusM.coerceAtLeast(30)
            val expandedR = org.tucsoncommunity.kokoho.posture.KokohoSignatures.projectRollingRadiusM(
                timeWindow,
                ageMs,
                baseR,
                isPinpointed = false
            )
            val opacity = org.tucsoncommunity.kokoho.posture.KokohoSignatures.mapCorroborationOpacity(
                activity,
                ageMs,
                t.sightingCount.coerceAtLeast(1),
                t.evidenceCount.coerceAtLeast(1),
                baseR
            ).toDouble()
            val accText = "±${org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(activity, expandedR)}"
            val fullDist = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatUserDistance(activity, t.nearestEdgeDistanceM, t.uncertaintyRadiusM)
            val compactDroneDomeLabel = formatCompactAirbornePuckLabel(
                agency = t.agency,
                rawLabel = t.title.ifBlank { t.friendlyLabel },
                hardwareIdentifier = t.hardwareIdentifier,
                altitudeFt = t.altitudeFtAgl,
                isDrone = true,
                isLive = ageMs <= 180_000L
            )
            MapPin(
                mac = "kokoho:${t.uuid}",
                lat = lat,
                lon = lon,
                label = compactDroneDomeLabel,
                flagged = true,
                color = t.agency.mapColorArgb,
                details = "${t.agency.friendlyLabel} · ${t.posture.badgeLabel}\n$fullDist · Last seen $staleness",
                radiusM = expandedR.toDouble(),
                whereNote = "Unpinpointed sUAS airspace volume ($accText, <=400 ft AGL) · Last detected $staleness.",
                showDot = (t.spatialResolution != org.tucsoncommunity.kokoho.posture.SpatialResolution.OBSERVER_RING),
                opacity = opacity,
                iconKind = MapIcons.BadgeIconKind.DRONE,
                agencyId = t.agency.id,
                groupMembers = listOf(t),
                isDroneDome = true
            )
        }
        val aircraftDomePins = unpinpointedAirThreats.map { t ->
            val lat = t.lat ?: fallbackLat
            val lon = t.lon ?: fallbackLon
            val ageMs = (nowMs - t.lastSeenMs).coerceAtLeast(0L)
            val staleness = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(nowMs, t.lastSeenMs)
            val baseR = t.mapCircleRadiusM.coerceAtLeast(100)
            val expandedR = org.tucsoncommunity.kokoho.posture.KokohoSignatures.projectRollingRadiusM(
                timeWindow,
                ageMs,
                baseR,
                isPinpointed = false
            )
            val opacity = org.tucsoncommunity.kokoho.posture.KokohoSignatures.mapCorroborationOpacity(
                activity,
                ageMs,
                t.sightingCount.coerceAtLeast(1),
                t.evidenceCount.coerceAtLeast(1),
                baseR
            ).toDouble()
            val accText = "±${org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(activity, expandedR)}"
            val fullDist = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatUserDistance(activity, t.nearestEdgeDistanceM, t.uncertaintyRadiusM)
            val isHeli = t.isHelicopter || org.tucsoncommunity.kokoho.posture.KokohoSignatures.isHelicopterAirframe(
                null,
                t.agency.id,
                t.title,
                t.agency,
                t.aircraftHex
            )
            val kind = if (isHeli) MapIcons.BadgeIconKind.HELICOPTER else MapIcons.BadgeIconKind.SMALL_PLANE
            val ceilingDesc = t.altitudeFtAgl?.takeIf { it > 0 }?.let { "${it} ft MSL" } ?: "<=8,000 ft AGL"
            val compactAirDomeLabel = formatCompactAirbornePuckLabel(
                agency = t.agency,
                rawLabel = t.label.ifBlank { t.title },
                hardwareIdentifier = t.hardwareIdentifier,
                aircraftHex = t.aircraftHex,
                altitudeFt = t.altitudeFtAgl,
                isDrone = false,
                isLive = ageMs <= 180_000L
            )
            MapPin(
                mac = "kokoho:${t.uuid}",
                lat = lat,
                lon = lon,
                label = compactAirDomeLabel,
                flagged = true,
                color = t.agency.mapColorArgb,
                details = "${t.agency.friendlyLabel} · ${t.posture.badgeLabel}\n$fullDist · Last seen $staleness",
                radiusM = expandedR.toDouble(),
                whereNote = "Unpinpointed aircraft airspace volume ($accText, $ceilingDesc) · Last detected $staleness.",
                showDot = (t.spatialResolution != org.tucsoncommunity.kokoho.posture.SpatialResolution.OBSERVER_RING),
                opacity = opacity,
                iconKind = kind,
                agencyId = t.agency.id,
                groupMembers = listOf(t),
                isDroneDome = true
            )
        }
        val panicNowMs = System.currentTimeMillis()
        val panicPins = org.tucsoncommunity.kokoho.posture.KokohoHubClient.cachedActivePanics()
            .filter { it.status.equals("ACTIVE", ignoreCase = true) && it.expiresAtMs > panicNowMs }
            .map { p ->
                val summary = p.upgradedSummary.ifBlank {
                    org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, "PANIC ALARM", "ALARMA DE PANICO")
                }
                MapPin(
                    mac = "panic:${p.panicId}",
                    lat = p.lat,
                    lon = p.lon,
                    label = "$summary (${p.allClearCount}/${p.allClearRequired.coerceAtLeast(3)})",
                    flagged = true,
                    color = 0xFFFF1744.toInt(),
                    details = p.upgradedDetails.ifBlank {
                        org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                            activity,
                            "Tap to upgrade panic alert with sighting details.",
                            "Toca para actualizar la alerta de panico con detalles."
                        )
                    },
                    radiusM = org.tucsoncommunity.kokoho.posture.PanicAlertManager.PANIC_RADIUS_METERS,
                    whereNote = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                        activity,
                        "Active Panic Alert area (~150 ft radius).",
                        "Zona de Alerta de Panico activa (~150 pies)."
                    ),
                    showDot = true,
                    opacity = 1.0,
                    iconKind = MapIcons.BadgeIconKind.RADIO,
                    agencyId = "PANIC"
                )
            }
        val mergedAgentRingPins = facilityAgentPartition.mergedAgentRings.mapNotNull { t ->
            val aLat = t.lat ?: return@mapNotNull null
            val aLon = t.lon ?: return@mapNotNull null
            val ageMs = (nowMs - t.lastSeenMs).coerceAtLeast(0L)
            val baseR = t.mapCircleRadiusM.coerceAtLeast(24)
            val ringOpacity = org.tucsoncommunity.kokoho.posture.KokohoSignatures.mapCorroborationOpacity(
                activity,
                ageMs,
                t.sightingCount.coerceAtLeast(1),
                t.evidenceCount.coerceAtLeast(1),
                baseR
            ).toDouble()
            MapPin(
                mac = "kokoho:agent-ring:${t.uuid}",
                lat = aLat,
                lon = aLon,
                label = "",
                flagged = false,
                color = t.agency.mapColorArgb,
                details = "",
                radiusM = baseR.toDouble(),
                whereNote = "",
                showDot = false,
                opacity = ringOpacity,
                iconKind = MapIcons.BadgeIconKind.AGENT,
                agencyId = t.agency.id,
                minPrecisionRadiusM = t.effectiveMinPrecisionRadiusM(baseR)?.toDouble(),
                liveDriftRadiusM = if (t.isEligibleForLiveDriftRing(nowMs, baseR)) t.liveDriftRadiusM?.toDouble() else null
            )
        }
        val allShownPins = shown + droneDomePins + aircraftDomePins + panicPins
        drawPins(allShownPins, extraCircles = mergedAgentRingPins)
        drawTravelCorridors(windowFilteredThreats)

        set(WAZE, emptyList())
        set(WIGLE, emptyList())
        set(ASKED, emptyList())

        // Pinpointed Pro/Enterprise/RemoteID Drones with Altitude and Operator Tether
        val droneThreats = windowFilteredThreats.filter { isPinpointedDrone(it) }
        unpinpointedAirspaceUuids = (unpinpointedDrones.map { it.uuid } + unpinpointedAirThreats.map { it.uuid }).toSet()
        standaloneOperatorUuids = standaloneOperators.map { it.uuid }.toSet()
        val droneThreatsMap = LinkedHashMap<String, org.tucsoncommunity.kokoho.posture.EvaluatedThreat>()
        for (dtItem in (droneThreats + unpinpointedDrones + standaloneOperators)) {
            droneThreatsMap[dtItem.uuid] = dtItem
        }
        drones = emptyMap()
        val puckCoords = LinkedHashMap<String, Pair<Double, Double>>()
        val droneFeatures = ArrayList<JSONObject>(droneThreats.size + 4)
        for (t in droneThreats) {
            val lat = t.lat ?: fallbackLat
            val lon = t.lon ?: fallbackLon
            puckCoords[t.uuid] = lat to lon
            val compactDroneLabel = formatCompactAirbornePuckLabel(
                agency = t.agency,
                rawLabel = t.label,
                hardwareIdentifier = t.hardwareIdentifier,
                altitudeFt = t.altitudeFtAgl,
                isDrone = true,
                isLive = true
            )
            droneFeatures += GeoJson.feature(
                GeoJson.point(lat, lon),
                "mac" to t.uuid,
                "icon" to "rf-badge-${MapIcons.BadgeIconKind.DRONE.id}-${t.agency.id}",
                "dir" to (t.aircraftTrackDeg ?: 0.0),
                "label" to compactDroneLabel
            )
        }
        // Visually separate pilot badge from drone badge when < 18 m apart (keeps exact GPS in details)
        fun visualPilotCoords(opLat: Double, opLon: Double, droneLat: Double?, droneLon: Double?): Pair<Double, Double> {
            if (droneLat == null || droneLon == null || !droneLat.isFinite() || !droneLon.isFinite()) {
                return opLat to opLon
            }
            val distM = DeviceRegistry.metersBetween(opLat, opLon, droneLat, droneLon)
            if (!distM.isFinite() || distM >= 18.0) return opLat to opLon
            val cosLat = kotlin.math.cos(Math.toRadians(opLat)).coerceAtLeast(0.1)
            val offsetM = 14.0
            var dLat = opLat - droneLat
            var dLon = (opLon - droneLon) * cosLat
            val norm = kotlin.math.hypot(dLat, dLon)
            if (norm < 1e-7) {
                dLat = -0.7071
                dLon = -0.7071
            } else {
                dLat /= norm
                dLon /= norm
            }
            return (droneLat + (dLat * offsetM) / 111132.0) to (droneLon + (dLon * offsetM) / (111320.0 * cosLat))
        }

        // Operators NEVER have a bubble: render crisp pilot badges + dashed tethers for pinpointed drones,
        // unpinpointed drones with pilot GPS, standalone `uas:op:*` operator entities, and historical drone tracks.
        val operatorFeatures = ArrayList<JSONObject>(droneThreats.size + standaloneOperators.size + 4)
        val emittedOpUuids = HashSet<String>()
        for (t in (droneThreats + unpinpointedDrones)) {
            val opLat = t.operatorLat ?: continue
            val opLon = t.operatorLon ?: continue
            val (visOpLat, visOpLon) = visualPilotCoords(opLat, opLon, t.lat, t.lon)
            if (emittedOpUuids.add(t.uuid)) {
                operatorFeatures += GeoJson.feature(GeoJson.point(visOpLat, visOpLon), "mac" to t.uuid, "label" to "Drone Pilot")
            }
        }
        for (op in standaloneOperators) {
            val opLat = op.operatorLat ?: op.lat ?: continue
            val opLon = op.operatorLon ?: op.lon ?: continue
            if (emittedOpUuids.add(op.uuid)) {
                operatorFeatures += GeoJson.feature(GeoJson.point(opLat, opLon), "mac" to op.uuid, "label" to "Drone Pilot")
            }
        }
        val droneLineFeatures = ArrayList<JSONObject>(droneThreats.size + 4)
        for (t in (droneThreats + unpinpointedDrones)) {
            val lat = t.lat ?: continue
            val lon = t.lon ?: continue
            val opLat = t.operatorLat ?: continue
            val opLon = t.operatorLon ?: continue
            val (visOpLat, visOpLon) = visualPilotCoords(opLat, opLon, lat, lon)
            droneLineFeatures += GeoJson.feature(GeoJson.line(listOf(visOpLat to visOpLon, lat to lon)), "mac" to t.uuid)
        }

        // Pinpointed ADS-B & Circling Spy Planes (unpinpointed aircraft render in DRONE_DOME_2D / 3D spheres)
        val airThreatsMap = LinkedHashMap<String, org.tucsoncommunity.kokoho.posture.EvaluatedThreat>()
        for (at in (pinpointedAirThreats + unpinpointedAirThreats)) {
            airThreatsMap[at.uuid] = at
        }
        val aircraftFeatures = ArrayList<JSONObject>(pinpointedAirThreats.size + 16)
        for (t in pinpointedAirThreats) {
            val lat = t.lat ?: fallbackLat
            val lon = t.lon ?: fallbackLon
            puckCoords[t.uuid] = lat to lon
            val isLiveAirHead = (nowMs - t.lastSeenMs) <= org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LIVE_AIRCRAFT_HEAD_MAX_AGE_MS
            val compactAirLabel = formatCompactAirbornePuckLabel(
                agency = t.agency,
                rawLabel = t.label,
                hardwareIdentifier = t.hardwareIdentifier,
                aircraftHex = t.aircraftHex,
                altitudeFt = t.altitudeFtAgl,
                isDrone = false,
                isLive = isLiveAirHead
            )
            val kind = if (t.isHelicopter) MapIcons.BadgeIconKind.HELICOPTER else MapIcons.BadgeIconKind.SMALL_PLANE
            ensureBadgeIcon(kind, t.agency.mapColorArgb, t.agency.id)
            aircraftFeatures += GeoJson.feature(
                GeoJson.point(lat, lon),
                "hex" to t.uuid,
                "icon" to "rf-badge-${kind.id}-${t.agency.id}",
                "track" to (if (t.isHelicopter) 0.0 else (t.aircraftTrackDeg ?: 0.0)),
                "color" to t.agency.mapColorHex,
                "flagged" to true,
                "clear" to true,
                "label" to compactAirLabel
            )
        }

        // Build 3D airborne overlay scene (live + historical pinpointed aircraft/drone pucks + unpinpointed 3D domes)
        val airborneTargets = ArrayList<Airborne3dOverlayView.AirborneTarget>(pinpointedAirThreats.size + droneThreats.size + 8)
        val airborneTargetUuids = HashSet<String>()
        for (t in pinpointedAirThreats) {
            if ((nowMs - t.lastSeenMs) > org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LIVE_AIRCRAFT_HEAD_MAX_AGE_MS) continue
            val lat = t.lat ?: fallbackLat
            val lon = t.lon ?: fallbackLon
            val compactAirLabel = formatCompactAirbornePuckLabel(
                agency = t.agency,
                rawLabel = t.label,
                hardwareIdentifier = t.hardwareIdentifier,
                aircraftHex = t.aircraftHex,
                altitudeFt = t.altitudeFtAgl,
                isDrone = false,
                isLive = true
            )
            val kind = if (t.isHelicopter) MapIcons.BadgeIconKind.HELICOPTER else MapIcons.BadgeIconKind.SMALL_PLANE
            val iconId = ensureBadgeIcon(kind, t.agency.mapColorArgb, t.agency.id)
            val bmp = badgeBitmapsById[iconId] ?: MapIcons.classificationBadgeIcon(dp, kind, t.agency.mapColorArgb).also {
                badgeBitmapsById[iconId] = it
            }
            airborneTargetUuids += t.uuid
            airborneTargets += Airborne3dOverlayView.AirborneTarget(
                entityUuid = t.uuid,
                lat = lat,
                lon = lon,
                isAircraft = true,
                isDrone = false,
                rotateWithMap = !t.isHelicopter,
                trackDeg = if (t.isHelicopter) 0.0 else (t.aircraftTrackDeg ?: 0.0),
                altitudeFtRaw = t.altitudeFtAgl,
                colorArgb = t.agency.mapColorArgb,
                badgeBitmap = bmp,
                label = compactAirLabel
            )
        }
        for (t in droneThreats) {
            val lat = t.lat ?: fallbackLat
            val lon = t.lon ?: fallbackLon
            val compactDroneLabel = formatCompactAirbornePuckLabel(
                agency = t.agency,
                rawLabel = t.label,
                hardwareIdentifier = t.hardwareIdentifier,
                altitudeFt = t.altitudeFtAgl,
                isDrone = true,
                isLive = true
            )
            val iconId = ensureBadgeIcon(MapIcons.BadgeIconKind.DRONE, t.agency.mapColorArgb, t.agency.id)
            val bmp = badgeBitmapsById[iconId] ?: MapIcons.classificationBadgeIcon(dp, MapIcons.BadgeIconKind.DRONE, t.agency.mapColorArgb).also {
                badgeBitmapsById[iconId] = it
            }
            val visOp = if (t.operatorLat != null && t.operatorLon != null) {
                visualPilotCoords(t.operatorLat, t.operatorLon, lat, lon)
            } else {
                null
            }
            airborneTargetUuids += t.uuid
            airborneTargets += Airborne3dOverlayView.AirborneTarget(
                entityUuid = t.uuid,
                lat = lat,
                lon = lon,
                isAircraft = false,
                isDrone = true,
                rotateWithMap = false,
                trackDeg = t.aircraftTrackDeg ?: 0.0,
                altitudeFtRaw = t.altitudeFtAgl,
                colorArgb = t.agency.mapColorArgb,
                badgeBitmap = bmp,
                label = compactDroneLabel,
                operatorLat = visOp?.first,
                operatorLon = visOp?.second
            )
        }
        val unpinpointedDronesByUuid = unpinpointedDrones.associateBy { it.uuid }
        val droneDomes = droneDomePins.map { dpPin ->
            val rawUuid = dpPin.mac.removePrefix("kokoho:")
            val srcDrone = unpinpointedDronesByUuid[rawUuid]
            val iconId = ensureBadgeIcon(MapIcons.BadgeIconKind.DRONE, dpPin.color, dpPin.agencyId)
            val bmp = badgeBitmapsById[iconId] ?: MapIcons.classificationBadgeIcon(dp, MapIcons.BadgeIconKind.DRONE, dpPin.color).also {
                badgeBitmapsById[iconId] = it
            }
            Airborne3dOverlayView.DroneAirspaceDome(
                entityUuid = rawUuid,
                lat = dpPin.lat,
                lon = dpPin.lon,
                radiusM = (dpPin.radiusM ?: 60.0).coerceAtLeast(25.0),
                colorArgb = dpPin.color,
                opacity = dpPin.opacity.toFloat(),
                badgeBitmap = bmp,
                label = dpPin.label,
                maxCeilingM = TerrainElevationSampler.MAX_DRONE_AIRSPACE_M,
                isAircraft = false,
                operatorLat = srcDrone?.operatorLat,
                operatorLon = srcDrone?.operatorLon
            )
        }
        val unpinpointedAirByUuid = unpinpointedAirThreats.associateBy { it.uuid }
        val aircraftDomes = aircraftDomePins.map { airPin ->
            val rawUuid = airPin.mac.removePrefix("kokoho:")
            val srcAir = unpinpointedAirByUuid[rawUuid]
            val iconId = ensureBadgeIcon(airPin.iconKind, airPin.color, airPin.agencyId)
            val bmp = badgeBitmapsById[iconId] ?: MapIcons.classificationBadgeIcon(dp, airPin.iconKind, airPin.color).also {
                badgeBitmapsById[iconId] = it
            }
            val maxCeilingM = if (srcAir?.altitudeFtAgl != null && srcAir.altitudeFtAgl > 0) {
                val groundElevM = TerrainElevationSampler.sampleElevationM(activity, airPin.lat, airPin.lon)
                TerrainElevationSampler.computeAirborneHeightAboveGroundM(
                    isAircraft = true,
                    altitudeFtRaw = srcAir.altitudeFtAgl,
                    groundElevM = groundElevM
                )
            } else {
                TerrainElevationSampler.MAX_AIRCRAFT_AIRSPACE_M
            }
            Airborne3dOverlayView.DroneAirspaceDome(
                entityUuid = rawUuid,
                lat = airPin.lat,
                lon = airPin.lon,
                radiusM = (airPin.radiusM ?: 800.0).coerceAtLeast(65.0),
                colorArgb = airPin.color,
                opacity = airPin.opacity.toFloat(),
                badgeBitmap = bmp,
                label = airPin.label,
                maxCeilingM = maxCeilingM,
                isAircraft = true
            )
        }
        val standaloneOpPins = standaloneOperators.mapNotNull { op ->
            val opLat = op.operatorLat ?: op.lat ?: return@mapNotNull null
            val opLon = op.operatorLon ?: op.lon ?: return@mapNotNull null
            Airborne3dOverlayView.StandaloneOperatorPin(op.uuid, opLat, opLon)
        }
        val selectedEntityId = (activeSelection as? MapSelection.Detection)?.entityUuid
        // Note: airborneOverlay?.updateScene(...) runs AFTER historical & local drone tracks are extracted below
        // so historical drones (e.g. Jacobs Park) remain visible when tilting into 3D mode.

        // Pre-projected aircraft & pinpoint drone flight tracks (filtered, decimated, and ledger-resolved
        // off-main in MapTrackProjector so drawLive never blocks the UI thread on SQLite, prefs, or 4x Chaikin).
        val trackFeatures = mutableListOf<JSONObject>()
        val trackWindowMs = timeWindow.windowMs
        val enabledAirAgencies = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getEnabledAircraftAgencies(activity)
        val enabledGroundAgencies = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getEnabledAgencies(activity)
        val mapVisibleAgencies = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapVisibleAgencies(activity)
        val liveAirAndDroneEntities = (pinpointedAirThreats.map { it.uuid } + droneThreats.map { it.uuid }).toSet()
        fun extractNormAirHex(raw: String?): String? {
            val s = raw?.trim()?.ifEmpty { null } ?: return null
            val cand = when {
                s.startsWith("adsb:icao:", ignoreCase = true) || s.startsWith("ICAO:", ignoreCase = true) ->
                    s.substringAfterLast(':').trim().removePrefix("~").uppercase(java.util.Locale.US)
                else -> s.removePrefix("~").uppercase(java.util.Locale.US)
            }
            return cand.takeIf { it.length == 6 && it.all { c -> c.isDigit() || c in 'A'..'F' } }
        }
        val liveAirByHex = LinkedHashMap<String, org.tucsoncommunity.kokoho.posture.EvaluatedThreat>()
        for (at in (pinpointedAirThreats + unpinpointedAirThreats)) {
            extractNormAirHex(at.aircraftHex)?.let { liveAirByHex.putIfAbsent(it, at) }
            for (ev in at.evidenceSources) {
                extractNormAirHex(ev.facetKey)?.let { liveAirByHex.putIfAbsent(it, at) }
            }
        }
        val coveredEntities = HashSet<String>()
        val placedHistoricalAirHeads = HashSet<String>()
        val placedHistoricalDroneHeads = HashSet<String>()
        val activeTracksByEntity = LinkedHashMap<String, org.tucsoncommunity.kokoho.posture.KokohoHubClient.RemoteFlightTrack>()
        val resolvedProjection = projectedTracks ?: run {
            val (cands, selTrk, selEnt) = trackProjectionInputs()
            org.tucsoncommunity.kokoho.posture.MapTrackProjector.projectTracks(
                context = activity,
                snap = snap,
                cachedTracks = cands,
                selectedTrackUuid = selTrk,
                selectedEntityId = selEnt,
                nowMs = nowMs
            )
        }
        projectedLedgerByUuid = resolvedProjection.ledgerByUuid

        for (pt in resolvedProjection.tracks) {
            val tr = pt.track
            val ag = pt.agency
            val effectiveEntityUuid = pt.effectiveEntityUuid
            val isLive = pt.isLive
            val trackPrimaryFacet = pt.trackPrimaryFacet
            val trackHex = pt.trackHex
            if (effectiveEntityUuid.isNotBlank()) {
                coveredEntities += effectiveEntityUuid
                if (tr.entityUuid.isNotBlank()) coveredEntities += tr.entityUuid
                val prev = activeTracksByEntity[effectiveEntityUuid]
                if (prev == null || tr.endedAtMs >= prev.endedAtMs) {
                    activeTracksByEntity[effectiveEntityUuid] = tr
                }
            }
            val isDroneTrack = ag == org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE
            trackFeatures += GeoJson.feature(
                GeoJson.line(pt.renderedPoints),
                "hex" to effectiveEntityUuid,
                "color" to ag.mapColorHex,
                "opacity" to if (isDroneTrack) (if (isLive) 0.88 else 0.58) else AIRCRAFT_TRACK_OPACITY,
                "is_drone" to isDroneTrack
            )
            // Always emit a Drone badge at the latest clipped vertex for historical drone tracks so drone vs. pilot is clear
            if (ag == org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE &&
                effectiveEntityUuid.isNotBlank() &&
                !isLive &&
                effectiveEntityUuid !in unpinpointedAirspaceUuids &&
                placedHistoricalDroneHeads.add(effectiveEntityUuid)
            ) {
                val endPt = pt.clippedEndPt
                puckCoords[effectiveEntityUuid] = endPt
                val compactHistDroneLbl = formatCompactAirbornePuckLabel(
                    agency = ag,
                    rawLabel = tr.label,
                    isDrone = true,
                    isLive = false
                )
                droneFeatures += GeoJson.feature(
                    GeoJson.point(endPt.first, endPt.second),
                    "mac" to effectiveEntityUuid,
                    "icon" to "rf-badge-${MapIcons.BadgeIconKind.DRONE.id}-${ag.id}",
                    "dir" to 0.0,
                    "label" to compactHistDroneLbl
                )
                val histLedgerDrone = pt.historicalLedgerThreat
                val histOpLat = histLedgerDrone?.operatorLat
                val histOpLon = histLedgerDrone?.operatorLon
                val histVisOp = if (histOpLat != null && histOpLon != null) {
                    visualPilotCoords(histOpLat, histOpLon, endPt.first, endPt.second)
                } else {
                    null
                }
                if (histLedgerDrone != null) {
                    droneThreatsMap.putIfAbsent(effectiveEntityUuid, histLedgerDrone.copy(lat = endPt.first, lon = endPt.second))
                    if (histVisOp != null && emittedOpUuids.add(effectiveEntityUuid)) {
                        operatorFeatures += GeoJson.feature(
                            GeoJson.point(histVisOp.first, histVisOp.second),
                            "mac" to effectiveEntityUuid,
                            "label" to "Drone Pilot"
                        )
                        droneLineFeatures += GeoJson.feature(
                            GeoJson.line(listOf(histVisOp.first to histVisOp.second, endPt.first to endPt.second)),
                            "mac" to effectiveEntityUuid
                        )
                    }
                }
                if (airborneTargetUuids.add(effectiveEntityUuid)) {
                    val iconId = ensureBadgeIcon(MapIcons.BadgeIconKind.DRONE, ag.mapColorArgb, ag.id)
                    val bmp = badgeBitmapsById[iconId] ?: MapIcons.classificationBadgeIcon(dp, MapIcons.BadgeIconKind.DRONE, ag.mapColorArgb).also {
                        badgeBitmapsById[iconId] = it
                    }
                    airborneTargets += Airborne3dOverlayView.AirborneTarget(
                        entityUuid = effectiveEntityUuid,
                        lat = endPt.first,
                        lon = endPt.second,
                        isAircraft = false,
                        isDrone = true,
                        rotateWithMap = false,
                        trackDeg = 0.0,
                        altitudeFtRaw = histLedgerDrone?.altitudeFtAgl,
                        colorArgb = ag.mapColorArgb,
                        badgeBitmap = bmp,
                        label = compactHistDroneLbl,
                        operatorLat = histVisOp?.first,
                        operatorLon = histVisOp?.second
                    )
                }
            } else if (ag != org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE &&
                effectiveEntityUuid.isNotBlank() &&
                !isLive &&
                effectiveEntityUuid !in unpinpointedAirspaceUuids &&
                (trackHex == null || trackHex !in liveAirByHex) &&
                placedHistoricalAirHeads.add(effectiveEntityUuid)
            ) {
                val endPt = pt.clippedEndPt
                puckCoords[effectiveEntityUuid] = endPt
                val trackHdg = pt.headingDeg
                val isHeli = pt.isHelicopter
                val kind = if (isHeli) MapIcons.BadgeIconKind.HELICOPTER else MapIcons.BadgeIconKind.SMALL_PLANE
                ensureBadgeIcon(kind, ag.mapColorArgb, ag.id)
                val trkLabel = tr.label.ifBlank { ag.friendlyLabel }
                val endTs = tr.endedAtMs.takeIf { it > 0L } ?: nowMs
                val compactHistAirLbl = formatCompactAirbornePuckLabel(
                    agency = ag,
                    rawLabel = trkLabel,
                    hardwareIdentifier = trackPrimaryFacet,
                    aircraftHex = trackHex,
                    isDrone = false,
                    isLive = false
                )
                aircraftFeatures += GeoJson.feature(
                    GeoJson.point(endPt.first, endPt.second),
                    "hex" to effectiveEntityUuid,
                    "icon" to "rf-badge-${kind.id}-${ag.id}",
                    "track" to (if (isHeli) 0.0 else trackHdg),
                    "color" to ag.mapColorHex,
                    "flagged" to true,
                    "clear" to true,
                    "label" to compactHistAirLbl
                )
                if (!airThreatsMap.containsKey(effectiveEntityUuid)) {
                    val foundThreat = pt.historicalLedgerThreat
                    val baseSynth = foundThreat?.copy(
                        lat = endPt.first,
                        lon = endPt.second,
                        updatedAtMs = maxOf(foundThreat.updatedAtMs, endTs),
                        isPinpointed = true,
                        uncertaintyRadiusM = minOf(foundThreat.uncertaintyRadiusM, 35),
                        aircraftTrackDeg = trackHdg
                    ) ?: org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
                        uuid = effectiveEntityUuid,
                        trackUuid = tr.trackUuid.ifBlank { effectiveEntityUuid },
                        agency = ag,
                        label = trkLabel,
                        posture = org.tucsoncommunity.kokoho.posture.PostureColor.YELLOW,
                        overallConfidence = 84,
                        classificationConfidence = 86,
                        spatialConfidence = 90,
                        estimatedDistanceM = DeviceRegistry.metersBetween(fallbackLat, fallbackLon, endPt.first, endPt.second).toInt(),
                        uncertaintyRadiusM = 35,
                        bearingDeg = trackHdg.toInt(),
                        closingVelocityMps = tr.avgVelocityMps.takeIf { it > 0.5 },
                        recurrenceSummary = trkLabel,
                        evidenceSources = listOf(
                            org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                                kind = "ADSB_AIR",
                                facetKey = trackPrimaryFacet?.ifBlank { null } ?: "adsb:track:${effectiveEntityUuid.take(8)}",
                                detail = trkLabel,
                                weight = 0.85,
                                lastSeenMs = endTs
                            )
                        ),
                        updatedAtMs = endTs,
                        lat = endPt.first,
                        lon = endPt.second,
                        isApproximatedPosition = true,
                        isPinpointed = true,
                        isAircraft = true,
                        isHelicopter = isHeli,
                        aircraftTrackDeg = trackHdg,
                        aircraftHex = trackHex,
                        shouldPersistLedger = false,
                        whatCode = if (isHeli) "HELICOPTER" else "FIXED_WING"
                    )
                    airThreatsMap[effectiveEntityUuid] = baseSynth
                }
            }
        }
        flightTracksByEntityUuid = activeTracksByEntity

        // Local ADS-B trails within `[nowMs - trackWindowMs, nowMs]` for pinpointed aircraft not already covered by Hub tracks
        for (t in pinpointedAirThreats) {
            if (t.uuid in coveredEntities) continue
            val hexKey = t.aircraftHex ?: continue
            val localPts = PoliceAircraft.recentAirborneTrail(
                hex = hexKey,
                nowMs = nowMs,
                maxAgeMs = trackWindowMs,
                includeLandedWithinWindow = true
            )
            if (localPts.size >= 2) {
                val smoothed = org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(localPts)
                coveredEntities += t.uuid
                trackFeatures += GeoJson.feature(
                    GeoJson.line(smoothed),
                    "hex" to t.uuid,
                    "color" to t.agency.mapColorHex,
                    "opacity" to AIRCRAFT_TRACK_OPACITY,
                    "is_drone" to false
                )
            }
        }

        // Local pinpoint drone trails within `[nowMs - trackWindowMs, nowMs]`
        fun projectedConfirmOk(entityUuid: String): Boolean {
            if (!resolvedProjection.mapDetectionsEnabled) return false
            val isConf = entityUuid in resolvedProjection.confirmedEntityUuids
            return if (isConf) resolvedProjection.mapConfirmedEnabled else resolvedProjection.mapUnconfirmedEnabled
        }
        val localDroneMap = LinkedHashMap<String, PoliceAircraft.LocalDroneTrail>()
        if (org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE in enabledGroundAgencies) {
            for (dt in PoliceAircraft.recentDroneTrailsForWindow(nowMs, trackWindowMs)) {
                if (!projectedConfirmOk(dt.entityUuid)) continue
                val knownDroneThreat = droneThreatsMap[dt.entityUuid]
                if (knownDroneThreat != null && !org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isDroneAllowedByCautionPolicy(activity, knownDroneThreat, forAlert = false)) {
                    continue
                }
                if (knownDroneThreat == null &&
                    Prefs.cautionLevel(activity) != Prefs.FlightCautionLevel.PARANOID &&
                    (dt.label.contains("Consumer", ignoreCase = true) || dt.label.contains("DJI", ignoreCase = true))
                ) {
                    continue
                }
                localDroneMap[dt.entityUuid] = dt
                if (dt.entityUuid in coveredEntities) continue
                val smoothed = org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(dt.points)
                val isLive = dt.entityUuid in liveAirAndDroneEntities
                trackFeatures += GeoJson.feature(
                    GeoJson.line(smoothed),
                    "hex" to dt.entityUuid,
                    "color" to org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE.mapColorHex,
                    "opacity" to if (isLive) 0.86 else 0.56,
                    "is_drone" to true
                )
                if (!isLive && dt.entityUuid !in unpinpointedAirspaceUuids && dt.points.isNotEmpty()) {
                    val endPt = dt.points.last()
                    puckCoords[dt.entityUuid] = endPt
                    val cleanDtLbl = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
                        .sanitizeDroneOperatorSuffix(dt.label)
                        .ifBlank { org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.defaultDroneLabelForThreatLevel(knownDroneThreat?.threatLevel ?: 2) }
                    val ageStr = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(nowMs, dt.endedAtMs)
                    val prefix = if (cleanDtLbl.contains("drone", ignoreCase = true)) cleanDtLbl else "Drone · $cleanDtLbl"
                    droneFeatures += GeoJson.feature(
                        GeoJson.point(endPt.first, endPt.second),
                        "mac" to dt.entityUuid,
                        "icon" to "rf-badge-${MapIcons.BadgeIconKind.DRONE.id}-${org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE.id}",
                        "dir" to 0.0,
                        "label" to "$prefix · $ageStr"
                    )
                    if (airborneTargetUuids.add(dt.entityUuid)) {
                        val drAg = org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE
                        val iconId = ensureBadgeIcon(MapIcons.BadgeIconKind.DRONE, drAg.mapColorArgb, drAg.id)
                        val bmp = badgeBitmapsById[iconId] ?: MapIcons.classificationBadgeIcon(dp, MapIcons.BadgeIconKind.DRONE, drAg.mapColorArgb).also {
                            badgeBitmapsById[iconId] = it
                        }
                        val locVisOp = if (knownDroneThreat?.operatorLat != null && knownDroneThreat.operatorLon != null) {
                            visualPilotCoords(knownDroneThreat.operatorLat, knownDroneThreat.operatorLon, endPt.first, endPt.second)
                        } else {
                            null
                        }
                        airborneTargets += Airborne3dOverlayView.AirborneTarget(
                            entityUuid = dt.entityUuid,
                            lat = endPt.first,
                            lon = endPt.second,
                            isAircraft = false,
                            isDrone = true,
                            rotateWithMap = false,
                            trackDeg = 0.0,
                            altitudeFtRaw = knownDroneThreat?.altitudeFtAgl,
                            colorArgb = drAg.mapColorArgb,
                            badgeBitmap = bmp,
                            label = "$prefix · $ageStr",
                            operatorLat = locVisOp?.first,
                            operatorLon = locVisOp?.second
                        )
                    }
                }
            }
        }

        // Now that live + historical + local drones are all collected, push the complete 3D scene
        airborneOverlay?.updateScene(
            airborneTargets,
            droneDomes + aircraftDomes,
            selectedEntityId,
            cameraTopPaddingPx,
            standaloneOpPins,
            isDark = isDark
        )
        syncAirbornePitchState(cameraTopPaddingPx)

        // Curvature-aware forward kinematic trend / prediction paths for live airborne aircraft (45s horizon, dashed)
        val trendFeatures = ArrayList<JSONObject>(pinpointedAirThreats.size)
        for (t in pinpointedAirThreats) {
            if (nowMs - t.lastSeenMs > 90_000L) continue
            val aLat = t.lat ?: continue
            val aLon = t.lon ?: continue
            val hubFixes = activeTracksByEntity[t.uuid]?.fixesForWindow(nowMs, 120_000L).orEmpty()
            val localFixes = t.aircraftHex?.let { PoliceAircraft.recentFlightFixes4D(it, nowMs, 120_000L) }
                ?: PoliceAircraft.recentFlightFixes4D(t.uuid, nowMs, 120_000L)
            val mergedFixes = PoliceAircraft.mergeMultiSourceFlightFixes(
                primaryFixes = if (hubFixes.isNotEmpty() && t.uncertaintyRadiusM <= 30) hubFixes else localFixes,
                secondaryFixes = if (hubFixes.isNotEmpty() && t.uncertaintyRadiusM <= 30) localFixes else hubFixes,
                nowMs = nowMs,
                windowMs = 120_000L
            )
            val trendPts = PoliceAircraft.projectKinematicTrendPath(
                anchorLat = aLat,
                anchorLon = aLon,
                recentFixes = mergedFixes,
                nowMs = nowMs,
                fallbackTrackDeg = t.aircraftTrackDeg,
                fallbackSpeedMps = t.closingVelocityMps,
                horizonSec = 45.0
            )
            if (trendPts.size >= 2) {
                trendFeatures += GeoJson.feature(
                    GeoJson.line(trendPts),
                    "hex" to t.uuid,
                    "color" to t.agency.mapColorHex,
                    "opacity" to 0.64
                )
            }
        }

        renderedAirPuckCoordsByUuid = puckCoords
        cachedTrendFeatures = trendFeatures
        airThreatsByUuid = airThreatsMap
        val renderedLiveHexes = HashSet<String>(airThreatsMap.size + 8)
        for (at in airThreatsMap.values) {
            at.aircraftHex?.trim()?.removePrefix("~")?.uppercase(java.util.Locale.US)?.takeIf { it.isNotEmpty() }?.let {
                renderedLiveHexes += it
            }
        }
        appendAmbientAircraftFeatures(
            aircraftFeatures = aircraftFeatures,
            renderedHexes = renderedLiveHexes,
            nowMs = nowMs,
            fallbackLat = fallbackLat,
            fallbackLon = fallbackLon,
            triggerFetch = false
        )
        set(AIRCRAFT, aircraftFeatures)
        droneThreatsByUuid = droneThreatsMap
        set(DRONES, droneFeatures)
        set(DRONE_OPS, operatorFeatures)
        set(DRONE_LINES, droneLineFeatures)
        localDroneTrailsByUuid = localDroneMap
        set(FLIGHT_TRACKS, trackFeatures)
        set(FLIGHT_TRENDS, trendFeatures)

        val selUuid = selectedFlightTrackEntityUuid
        val selRecord = selectedFlightTrackRecord
        val selIsAmbient = selUuid != null && selUuid.startsWith("ambient:")
        val selIsDrone = selRecord?.category.equals("DRONE", ignoreCase = true) ||
            (selUuid != null && (droneThreatsMap.containsKey(selUuid) || localDroneMap.containsKey(selUuid)))
        val selClipped = when {
            selIsAmbient -> if (mapAircraftVisible) selectedAmbientTrailPoints else emptyList()
            selUuid != null && !projectedConfirmOk(selUuid) -> emptyList()
            !mapAircraftVisible && !selIsDrone -> emptyList()
            selRecord != null -> selRecord.clippedPointsForWindow(nowMs, trackWindowMs)
            selUuid != null -> {
                val liveAir = airThreatsByUuid[selUuid]
                val hubTr = flightTracksByEntityUuid[selUuid]
                when {
                    hubTr != null -> hubTr.clippedPointsForWindow(nowMs, trackWindowMs)
                    liveAir?.aircraftHex != null -> PoliceAircraft.recentAirborneTrail(
                        hex = liveAir.aircraftHex,
                        nowMs = nowMs,
                        maxAgeMs = trackWindowMs,
                        includeLandedWithinWindow = true
                    )
                    localDroneMap[selUuid] != null -> localDroneMap[selUuid]!!.points
                    else -> emptyList()
                }
            }
            else -> emptyList()
        }
        if (selClipped.size >= 2) {
            drawTrace(
                org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(selClipped),
                selectedFlightTrackColorHex,
                selUuid,
                isAircraft = !selIsDrone
            )
        } else {
            drawTrace(emptyList(), TRACE_COLOR)
        }
        // Keep selection ring synced with moved entity coordinates (always centered on latest puck for aircraft/drones)
        val curSel = activeSelection
        if (curSel is MapSelection.Detection) {
            val isPilotSelection = curSel.title.startsWith("Drone Pilot", ignoreCase = true) ||
                curSel.entityUuid in standaloneOperatorUuids
            val latestAirPuck = if (!isPilotSelection) puckCoords[curSel.entityUuid] else null
            val updated = airThreatsMap[curSel.entityUuid]
                ?: droneThreatsMap[curSel.entityUuid]
                ?: snap.mapThreats.firstOrNull { it.uuid.equals(curSel.entityUuid, ignoreCase = true) }
            if (latestAirPuck != null || (updated?.lat != null && updated.lon != null)) {
                val baseTitle = if (updated != null) {
                    if (updated.isDrone || isPilotSelection) {
                        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.sanitizeDroneOperatorSuffix(
                            updated.title.ifBlank { curSel.title }
                        )
                    } else {
                        updated.title.ifBlank { curSel.title }
                    }
                } else {
                    curSel.title
                }
                val cleanTitle = if (curSel.title.startsWith("Drone Pilot ·", ignoreCase = true) && !baseTitle.startsWith("Drone Pilot", ignoreCase = true)) {
                    "Drone Pilot · ${baseTitle.ifBlank { org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.defaultDroneLabelForThreatLevel(updated?.threatLevel ?: 2) }}"
                } else {
                    baseTitle
                }
                val targetLat = latestAirPuck?.first
                    ?: (if (isPilotSelection) (updated?.operatorLat ?: updated?.lat) else updated?.lat)
                    ?: curSel.lat
                val targetLon = latestAirPuck?.second
                    ?: (if (isPilotSelection) (updated?.operatorLon ?: updated?.lon) else updated?.lon)
                    ?: curSel.lon
                activeSelection = curSel.copy(
                    title = cleanTitle,
                    lat = targetLat,
                    lon = targetLon,
                    radiusM = if (isPilotSelection) null else (updated?.uncertaintyRadiusM ?: curSel.radiusM)
                )
            }
        }
        drawSelection(activeSelection)
        return allShownPins
    }

    /** Where the network picked in the requested-networks list was asked for, when it changed. */
    fun drawAsked() {
        if (!ready()) return
        val ssid = ProbeLog.onMap
        val key = "${ProbeLog.version}|$ssid"
        if (key == askedDrawn) return
        askedDrawn = key
        val spots = if (ssid == null) emptyList() else ProbeLog.network(activity, ssid)?.spots.orEmpty()
        val df = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        asked = spots.withIndex().associate { (i, s) -> "asked-$i" to s }
        set(ASKED, asked.map { (id, s) ->
            GeoJson.feature(GeoJson.point(s.lat, s.lon), "id" to id, "label" to df.format(java.util.Date(s.at)))
        })
    }

    fun maybeRedrawStatic(force: Boolean = false) {
        if (!ready()) return
        if (!staticCleared || force) {
            clearStatic()
            staticCleared = true
        }
    }

    private fun clearStatic() {
        listOf(CAMERAS, CAM_CONES, CCTV, CONES, WAZE, WIGLE).forEach { set(it, emptyList()) }
        staticBox = null
    }

    /** What's under the finger: the topmost kind of thing wins; several devices at one spot give a list. */
    fun onTap(x: Float, y: Float, me: Pair<Double, Double>?) {
        val r = 22f * activity.resources.displayMetrics.density
        // When 3D airborne projection is active (`pitch > 6 deg`), hit-test elevated 3D aircraft & drone pucks first!
        val hit3d = airborneOverlay?.hitTest(x, y, r)
        if (hit3d != null) {
            safe("tap3d") {
                if (hit3d.isPilotHit) {
                    selectOrOpenPilotUuid(hit3d.entityUuid, hit3d.lat, hit3d.lon)
                } else {
                    selectOrOpenAirborneUuid(hit3d.entityUuid, hit3d.lat, hit3d.lon, me)
                }
            }
            return
        }
        val tapCoord = map.toLatLon(x, y)
        val box = RectF(x - r, y - r, x + r, y + r)
        val asked = listOf(
            AIRCRAFT to "hex",
            WAZE to "id",
            DRONES to "mac",
            DRONE_OPS to "mac",
            DOTS to "mac",
            TRACK_MARKERS to "mac",
            "$DRONE_DOME_2D-dots" to "mac",
            "$LOCATIONS-fed" to "id",
            "$LOCATIONS-local" to "id",
            FLIGHT_TRACKS to "hex",
            DRONE_TRACKS to "hex",
            TRACE to "hex",
            TRACE_CLOSE to "hex",
            CAMERAS to "id",
            CCTV to "id",
            WIGLE to "id",
            ASKED to "id",
            "$DRONE_DOME_2D-fill" to "mac",
            "$PRECISION-fill" to "mac"
        )
        map.query(box, asked) { found ->
            if (activity.isFinishing || activity.isDestroyed) return@query
            safe("tap") { showTapped(found, me, tapCoord) }
        }
    }

    private fun nearestPointOnTrack(
        pts: List<Pair<Double, Double>>,
        tapLat: Double?,
        tapLon: Double?
    ): Pair<Double, Double> {
        if (pts.isEmpty()) return map.camera.lat to map.camera.lon
        if (tapLat == null || tapLon == null) return pts.last()
        return pts.minByOrNull { DeviceRegistry.metersBetween(tapLat, tapLon, it.first, it.second) } ?: pts.last()
    }

    private fun highlightAmbientTrack(ambientKey: String, plane: PoliceAircraft.Plane) {
        selectedFlightTrackEntityUuid = ambientKey
        selectedFlightTrackRecord = null
        selectedFlightTrackColorHex = "#94A3B8"
        selectedAmbientTrailPoints = emptyList()
        val nowMs = System.currentTimeMillis()
        val localPts = PoliceAircraft.recentAirborneTrail(
            hex = plane.hex,
            nowMs = nowMs,
            maxAgeMs = 15 * 60_000L,
            includeLandedWithinWindow = false
        )
        if (localPts.size >= 2) {
            selectedAmbientTrailPoints = localPts
            drawTrace(org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(localPts), "#94A3B8", ambientKey, isAircraft = true)
        }
        org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchAmbientAircraftTrail(activity, plane.hex) { pts ->
            if (activity.isFinishing || activity.isDestroyed) return@fetchAmbientAircraftTrail
            if (selectedFlightTrackEntityUuid != ambientKey) return@fetchAmbientAircraftTrail
            if (!org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAircraftVisible(activity)) {
                selectedAmbientTrailPoints = emptyList()
                drawTrace(emptyList(), TRACE_COLOR)
                return@fetchAmbientAircraftTrail
            }
            if (pts.size >= 2) {
                selectedAmbientTrailPoints = pts
                drawTrace(org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(pts), "#94A3B8", ambientKey, isAircraft = true)
            }
        }
    }

    private fun highlightTrackForEntity(entityUuid: String, targetQuery: String, colorHex: String) {
        selectedFlightTrackEntityUuid = entityUuid
        selectedFlightTrackColorHex = colorHex
        selectedAmbientTrailPoints = emptyList()
        val activeWin = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(activity)
        val winMs = activeWin.windowMs
        val nowMs = System.currentTimeMillis()
        flightTracksByEntityUuid[entityUuid]?.let { cached ->
            selectedFlightTrackRecord = cached
            val clipped = cached.clippedPointsForWindow(nowMs, winMs)
            if (clipped.size >= 2) {
                drawTrace(
                    org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(clipped),
                    colorHex,
                    entityUuid,
                    isAircraft = !cached.category.equals("DRONE", ignoreCase = true)
                )
            }
        }
        org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(
            context = activity,
            target = targetQuery,
            windowMs = winMs
        ) { tracks ->
            if (activity.isFinishing || activity.isDestroyed) return@fetchFlightTracks
            if (selectedFlightTrackEntityUuid != entityUuid) return@fetchFlightTracks
            val curWin = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(activity)
            val best = tracks.maxByOrNull { it.endedAtMs } ?: return@fetchFlightTracks
            if (!org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAircraftVisible(activity) &&
                !best.category.equals("DRONE", ignoreCase = true)
            ) {
                drawTrace(emptyList(), TRACE_COLOR)
                return@fetchFlightTracks
            }
            selectedFlightTrackRecord = best
            val clipped = best.clippedPointsForWindow(System.currentTimeMillis(), curWin.windowMs)
            if (clipped.size >= 2) {
                drawTrace(
                    org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(clipped),
                    colorHex,
                    entityUuid,
                    isAircraft = !best.category.equals("DRONE", ignoreCase = true)
                )
            } else {
                drawTrace(emptyList(), TRACE_COLOR)
            }
        }
    }

    private fun selectOrOpenPilotUuid(
        entityUuid: String,
        tapLat: Double?,
        tapLon: Double?
    ): Boolean {
        val selectCb = onSelectTarget
        val t = droneThreatsByUuid[entityUuid]
            ?: projectedLedgerByUuid[entityUuid]
        if (t != null) {
            highlightTrackForEntity(t.uuid, t.uuid, t.agency.mapColorHex)
            val opLat = t.operatorLat ?: tapLat ?: t.lat ?: map.camera.lat
            val opLon = t.operatorLon ?: tapLon ?: t.lon ?: map.camera.lon
            val droneLat = t.lat
            val droneLon = t.lon
            val distTxt = if (droneLat != null && droneLon != null && !isStandaloneDroneOperator(t)) {
                val distM = DeviceRegistry.metersBetween(opLat, opLon, droneLat, droneLon).toInt()
                " · ${org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(activity, distM)} from drone"
            } else {
                ""
            }
            val fallbackDroneLbl = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.defaultDroneLabelForThreatLevel(t.threatLevel)
            val cleanDroneLbl = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
                .sanitizeDroneOperatorSuffix(t.title.ifBlank { t.label.ifBlank { fallbackDroneLbl } })
                .ifBlank { fallbackDroneLbl }
            val ageStr = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(System.currentTimeMillis(), t.lastSeenMs)
            if (selectCb != null) {
                selectCb(
                    MapSelection.Detection(
                        entityUuid = t.uuid,
                        title = "Drone Pilot · $cleanDroneLbl",
                        subtitle = "Ground Controller$distTxt · $ageStr",
                        agencyCode = t.agency.id,
                        lat = opLat,
                        lon = opLon,
                        radiusM = null
                    )
                )
            } else {
                DeviceActions.openDetails(activity, "kokoho:${t.uuid}")
            }
            return true
        }
        return false
    }

    private fun selectOrOpenAirborneUuid(
        entityUuid: String,
        tapLat: Double?,
        tapLon: Double?,
        me: Pair<Double, Double>?
    ): Boolean {
        val selectCb = onSelectTarget
        airThreatsByUuid[entityUuid]?.let { t ->
            val targetHex = t.aircraftHex ?: t.uuid
            highlightTrackForEntity(t.uuid, targetHex, t.agency.mapColorHex)
            if (selectCb != null) {
                selectCb(toDetectionSelection(t, tapLat ?: map.camera.lat, tapLon ?: map.camera.lon))
            } else {
                DeviceActions.openDetails(activity, "kokoho:${t.uuid}")
            }
            return true
        }
        droneThreatsByUuid[entityUuid]?.let { t ->
            if (isStandaloneDroneOperator(t)) {
                return selectOrOpenPilotUuid(entityUuid, tapLat, tapLon)
            }
            highlightTrackForEntity(t.uuid, t.uuid, t.agency.mapColorHex)
            if (selectCb != null) {
                selectCb(toDetectionSelection(t, tapLat ?: map.camera.lat, tapLon ?: map.camera.lon))
            } else {
                DeviceActions.openDetails(activity, "kokoho:${t.uuid}")
            }
            return true
        }
        planes[entityUuid]?.let { s ->
            MapDialogs.showAircraft(activity, s.plane, s.hit, me)
            return true
        }
        ambientPlanesByKey[entityUuid]?.let { p ->
            highlightAmbientTrack(entityUuid, p)
            MapDialogs.showAircraft(activity, p, null, me)
            return true
        }
        flightTracksByEntityUuid[entityUuid]?.let { tr ->
            val ag = org.tucsoncommunity.kokoho.posture.KokohoAgency.fromCode(tr.category)
                ?: org.tucsoncommunity.kokoho.posture.KokohoAgency.DHS_AMO
            highlightTrackForEntity(tr.entityUuid, tr.entityUuid, ag.mapColorHex)
            val nowMs = System.currentTimeMillis()
            val winMs = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(activity).windowMs
            val latestPuckAnchor = renderedAirPuckCoordsByUuid[tr.entityUuid]
                ?: tr.clippedPointsForWindow(nowMs, winMs).lastOrNull()
                ?: tr.points.lastOrNull()
                ?: (map.camera.lat to map.camera.lon)
            val ledgerHit = projectedLedgerByUuid[tr.entityUuid]
            if (ledgerHit != null) {
                if (selectCb != null) {
                    val anchoredHit = ledgerHit.copy(lat = latestPuckAnchor.first, lon = latestPuckAnchor.second)
                    selectCb(toDetectionSelection(anchoredHit, latestPuckAnchor.first, latestPuckAnchor.second))
                } else {
                    DeviceActions.openDetails(activity, "kokoho:${tr.entityUuid}")
                }
                return true
            }
            val endRef = tr.endedAtMs.takeIf { it > 0L } ?: nowMs
            val ageStr = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(nowMs, endRef)
            val cleanRawLbl = if (ag == org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE) {
                org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.sanitizeDroneOperatorSuffix(tr.label)
            } else {
                tr.label
            }
            val displayTitle = cleanRawLbl.ifBlank {
                if (ag == org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE) "Drone" else "${ag.friendlyLabel} Aircraft"
            }
            val pathSubtitle = if (ag == org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE) {
                "Drone Flight Path · $ageStr"
            } else {
                "${ag.friendlyLabel} · Flight path · $ageStr"
            }
            if (selectCb != null) {
                selectCb(
                    MapSelection.Detection(
                        entityUuid = tr.entityUuid,
                        title = displayTitle,
                        subtitle = pathSubtitle,
                        agencyCode = ag.id,
                        lat = latestPuckAnchor.first,
                        lon = latestPuckAnchor.second,
                        radiusM = 25
                    )
                )
            } else {
                DeviceActions.openDetails(activity, "kokoho:${tr.entityUuid}")
            }
            return true
        }
        localDroneTrailsByUuid[entityUuid]?.let { dt ->
            val ag = org.tucsoncommunity.kokoho.posture.KokohoAgency.fromCode(dt.agencyId)
                ?: org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE
            selectedFlightTrackEntityUuid = dt.entityUuid
            selectedFlightTrackRecord = null
            selectedFlightTrackColorHex = ag.mapColorHex
            if (dt.points.size >= 2) {
                drawTrace(org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(dt.points), ag.mapColorHex, dt.entityUuid)
            }
            val latestDronePuck = renderedAirPuckCoordsByUuid[dt.entityUuid]
                ?: dt.points.lastOrNull()
                ?: (map.camera.lat to map.camera.lon)
            val ageStr = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(System.currentTimeMillis(), dt.endedAtMs)
            val cleanDtTitle = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
                .sanitizeDroneOperatorSuffix(dt.label)
                .ifBlank { "Drone" }
            if (selectCb != null) {
                selectCb(
                    MapSelection.Detection(
                        entityUuid = dt.entityUuid,
                        title = cleanDtTitle,
                        subtitle = "Drone Flight Path · $ageStr",
                        agencyCode = ag.id,
                        lat = latestDronePuck.first,
                        lon = latestDronePuck.second,
                        radiusM = 20
                    )
                )
            } else {
                DeviceActions.openDetails(activity, "kokoho:${dt.entityUuid}")
            }
            return true
        }
        return false
    }

    private fun toDetectionSelection(t: org.tucsoncommunity.kokoho.posture.EvaluatedThreat, fallbackLat: Double, fallbackLon: Double): MapSelection.Detection {
        val nowMs = System.currentTimeMillis()
        val ageStr = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(nowMs, t.lastSeenMs)
        val extra = when {
            isPinpointedAircraft(t) -> t.altitudeFtAgl?.let { "${it} ft" } ?: "ADS-B"
            isUnpinpointedAircraft(t) -> {
                val rStr = "±${org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(activity, t.uncertaintyRadiusM)}"
                t.altitudeFtAgl?.takeIf { it > 0 }?.let { "$rStr · ${it} ft" } ?: rStr
            }
            isPinpointedDrone(t) -> t.altitudeFtAgl?.let { "${it} ft AGL" } ?: "Remote ID"
            isStandaloneDroneOperator(t) -> "Pilot / Operator GPS"
            else -> "±${org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(activity, t.uncertaintyRadiusM)}"
        }
        val cleanTitle = if (t.isDrone || isStandaloneDroneOperator(t)) {
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.sanitizeDroneOperatorSuffix(t.title.ifBlank { t.friendlyLabel })
        } else {
            t.title.ifBlank { t.friendlyLabel }
        }
        val latestAirPuck = if (!isStandaloneDroneOperator(t)) renderedAirPuckCoordsByUuid[t.uuid] else null
        return MapSelection.Detection(
            entityUuid = t.uuid,
            title = cleanTitle,
            subtitle = "${t.agency.friendlyLabel} · $extra · $ageStr",
            agencyCode = t.agency.id,
            lat = latestAirPuck?.first ?: (if (isStandaloneDroneOperator(t)) (t.operatorLat ?: t.lat) else t.lat) ?: fallbackLat,
            lon = latestAirPuck?.second ?: (if (isStandaloneDroneOperator(t)) (t.operatorLon ?: t.lon) else t.lon) ?: fallbackLon,
            radiusM = if (isStandaloneDroneOperator(t)) null else t.uncertaintyRadiusM
        )
    }

    private fun showTapped(found: List<List<String>>, me: Pair<Double, Double>?, tapCoord: Pair<Double, Double>? = null) {
        val air = found[0]
        val waze = found[1]
        val drone = found[2]
        val op = found[3]
        val dots = (found[4] + found[5] + found[6]).distinct()
        val locHits = (found[7] + found[8]).distinct()
        val trackHits = (found[9] + found[10] + found[11] + found[12]).filter { it.isNotBlank() }.distinct()
        val cams = found[13]
        val cctv = found[14]
        val wigleHits = found[15]
        val askedHits = found[16]
        val precisionHits = (found[17] + found[18]).distinct()

        val selectCb = onSelectTarget
        val tapLat = tapCoord?.first
        val tapLon = tapCoord?.second

        for (id in air) {
            if (selectOrOpenAirborneUuid(id, tapLat, tapLon, me)) return
        }
        askedHits.firstNotNullOfOrNull { asked[it] }?.let { s ->
            val ssid = ProbeLog.onMap ?: return
            MapDialogs.showAsked(activity, ssid, s, me) { ProbeLog.showOnMap(null); drawAsked() }
            return
        }
        for (id in drone) {
            if (selectOrOpenAirborneUuid(id, tapLat, tapLon, me)) return
        }
        for (id in op) {
            if (selectOrOpenPilotUuid(id, tapLat, tapLon)) return
        }
        (drone + op).firstNotNullOfOrNull { drones[it] }?.let { s ->
            DeviceActions.openDetails(activity, s.mac)
            return
        }
        // Check direct puck dots BEFORE facility locations, facility locations BEFORE flight tracks, and flight tracks BEFORE wide precision bubbles!
        val dotPins = dots.distinct().mapNotNull { pins[it] }
        dotPins.firstOrNull { it.mac.startsWith("panic:") }?.let { panicPin ->
            val pid = panicPin.mac.removePrefix("panic:")
            val actCompat = activity as? androidx.appcompat.app.AppCompatActivity
            if (actCompat != null) {
                showPanicDetailsModal(actCompat, panicPin.lat, panicPin.lon, pid)
            }
            return
        }
        if (dotPins.isNotEmpty()) {
            val allFacilities = dotPins.flatMap { it.groupFacilities }.distinctBy { it.id }
            val allMembers = dotPins.flatMap { it.groupMembers }.distinctBy { it.uuid }
            if (allFacilities.isNotEmpty() || allMembers.size > 1) {
                MapDialogs.showGroupClusterModal(
                    a = activity,
                    facilities = allFacilities,
                    members = allMembers,
                    onPickFacility = { loc ->
                        if (selectCb != null) selectCb(MapSelection.Facility(loc))
                        else DeviceDetailActivity.openLocation(activity, loc.id)
                    },
                    onPickDetection = { chosen ->
                        if (selectCb != null) selectCb(toDetectionSelection(chosen, dotPins.first().lat, dotPins.first().lon))
                        else DeviceActions.openDetails(activity, "kokoho:${chosen.uuid}")
                    }
                )
            } else if (selectCb != null && allMembers.size == 1) {
                selectCb(toDetectionSelection(allMembers.first(), dotPins.first().lat, dotPins.first().lon))
            } else if (dotPins.size > 1) {
                MapDialogs.showPins(activity, dotPins)
            } else {
                DeviceActions.openDetails(activity, dotPins.first().mac)
            }
            return
        }
        locHits.firstNotNullOfOrNull { locationsById[it] }?.let { loc ->
            if (selectCb != null) {
                selectCb(MapSelection.Facility(loc))
            } else {
                DeviceDetailActivity.openLocation(activity, loc.id)
            }
            return
        }
        for (trackEntityUuid in trackHits) {
            if (selectOrOpenAirborneUuid(trackEntityUuid, tapLat, tapLon, me)) return
        }
        val bubblePins = precisionHits.distinct().mapNotNull { pins[it] }
            .sortedByDescending { circlePinSortKey(it) }
        if (bubblePins.isNotEmpty()) {
            val allFacilities = bubblePins.flatMap { it.groupFacilities }.distinctBy { it.id }
            val allMembers = bubblePins.flatMap { it.groupMembers }.distinctBy { it.uuid }
            if (allFacilities.isNotEmpty() || allMembers.size > 1) {
                MapDialogs.showGroupClusterModal(
                    a = activity,
                    facilities = allFacilities,
                    members = allMembers,
                    onPickFacility = { loc ->
                        if (selectCb != null) selectCb(MapSelection.Facility(loc))
                        else DeviceDetailActivity.openLocation(activity, loc.id)
                    },
                    onPickDetection = { chosen ->
                        if (selectCb != null) selectCb(toDetectionSelection(chosen, bubblePins.first().lat, bubblePins.first().lon))
                        else DeviceActions.openDetails(activity, "kokoho:${chosen.uuid}")
                    }
                )
            } else if (selectCb != null && allMembers.size == 1) {
                selectCb(toDetectionSelection(allMembers.first(), bubblePins.first().lat, bubblePins.first().lon))
            } else if (bubblePins.size > 1) {
                MapDialogs.showPins(activity, bubblePins)
            } else {
                DeviceActions.openDetails(activity, bubblePins.first().mac)
            }
            return
        }
        onTapEmpty?.invoke()
    }

    /**
     * Tapping a Panic marker on the Android map opens read-only Panic Details.
     * Only the panic originator or an enrolled seated responder gets a Confirm / Adjust action.
     */
    private fun showPanicDetailsModal(
        act: androidx.appcompat.app.AppCompatActivity,
        fallbackLat: Double,
        fallbackLon: Double,
        panicId: String
    ) {
        val rec = org.tucsoncommunity.kokoho.posture.KokohoHubClient.cachedActivePanics()
            .firstOrNull { it.panicId == panicId }
        val status = rec?.status?.uppercase() ?: "ACTIVE"
        val summary = rec?.upgradedSummary?.trim().orEmpty().ifBlank {
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                act,
                "Urgent neighborhood warning (no agency details reported yet).",
                "Alerta vecinal urgente (sin detalles de agencia todavia)."
            )
        }
        val agency = rec?.upgradedAgency?.trim().orEmpty()
        val entityType = rec?.upgradedEntityType?.trim().orEmpty()
        val details = rec?.upgradedDetails?.trim().orEmpty()
        val lat = rec?.lat ?: fallbackLat
        val lon = rec?.lon ?: fallbackLon
        val acCount = rec?.allClearCount ?: 0
        val acReq = rec?.allClearRequired ?: 3
        val canAdjust = org.tucsoncommunity.kokoho.posture.PanicAlertManager.canAdjustPanic(act, panicId)

        val sb = StringBuilder()
        sb.append(org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "Status: ", "Estado: "))
            .append(status).append("\n")
        sb.append(org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "Summary: ", "Resumen: "))
            .append(summary).append("\n")
        if (agency.isNotBlank()) {
            sb.append(org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "Affiliation: ", "Afiliacion: "))
                .append(agency).append("\n")
        }
        if (entityType.isNotBlank()) {
            sb.append(org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "Entity Type: ", "Tipo de Entidad: "))
                .append(entityType).append("\n")
        }
        if (details.isNotBlank()) {
            sb.append(org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "Details: ", "Detalles: "))
                .append(details).append("\n")
        }
        sb.append(
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                act,
                "Approximate Area: %.5f, %.5f (25 ft privacy offset)\n",
                "Zona Aproximada: %.5f, %.5f (desfase de privacidad de 25 pies)\n"
            ).format(java.util.Locale.US, lat, lon)
        )
        sb.append(
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                act,
                "All Clear Votes: %d / %d",
                "Votos de Despejado: %d / %d"
            ).format(java.util.Locale.US, acCount, acReq)
        )

        KokohoJourneyUi.showModal(
            activity = act,
            title = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "Panic Alert Details", "Detalles de Alerta de Panico"),
            subtitle = if (status == "ACTIVE") {
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "PANIC ALARM ACTIVE", "ALARMA DE PANICO ACTIVA")
            } else status
        ) { body, dismiss ->
            val dpPx = act.resources.displayMetrics.density
            val tv = android.widget.TextView(act).apply {
                text = sb.toString()
                textSize = 14.5f
                setTextColor(KokohoJourneyUi.inkPrimary(act))
                setLineSpacing(0f, 1.3f)
                setPadding(0, (4 * dpPx).toInt(), 0, (14 * dpPx).toInt())
            }
            body.addView(tv)

            val kyrRow = KokohoJourneyUi.buildActionRow(
                ctx = act,
                title = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "Know Your Rights", "Conoce Tus Derechos"),
                subtitle = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                    act,
                    "Read bilingual guidance for urgent encounters",
                    "Lee guia bilingue para encuentros urgentes"
                ),
                onClick = {
                    dismiss()
                    KokohoJourneyUi.showModal(
                        activity = act,
                        title = org.tucsoncommunity.kokoho.posture.KokohoLocale.kyrTitle(act)
                    ) { kBody, kDismiss ->
                        val msgTv = android.widget.TextView(act).apply {
                            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.kyrBody(act)
                            textSize = 14.5f
                            setTextColor(KokohoJourneyUi.inkPrimary(act))
                            setLineSpacing(0f, 1.3f)
                            setPadding(0, (2 * dpPx).toInt(), 0, (14 * dpPx).toInt())
                        }
                        kBody.addView(msgTv)
                        val closeBtn = KokohoJourneyUi.primaryActionButton(
                            act,
                            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "Close", "Cerrar")
                        ) { kDismiss() }
                        kBody.addView(closeBtn)
                    }
                }
            )
            body.addView(kyrRow)

            if (canAdjust && status == "ACTIVE") {
                val adjRow = KokohoJourneyUi.buildActionRow(
                    ctx = act,
                    title = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(act, "Confirm / Adjust", "Confirmar / Ajustar"),
                    subtitle = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                        act,
                        "Update live panic details (originator or seated responder)",
                        "Actualizar alerta en vivo (originador o respondedor)"
                    ),
                    onClick = {
                        dismiss()
                        KokohoReportWizard.open(
                            activity = act,
                            mode = KokohoReportWizard.Mode.CONFIRM_ADJUST,
                            droppedLat = lat,
                            droppedLon = lon,
                            panicId = panicId
                        ) {}
                    }
                )
                body.addView(adjRow)
            }
        }
    }

    /** Opens what an aircraft / Waze link points at, when it's on the map now. */
    fun showAircraft(seen: PoliceAircraft.Seen, me: Pair<Double, Double>?) = MapDialogs.showAircraft(activity, seen.plane, seen.hit, me)

    /** A blue arrow pointing north, turned to the drone's heading by the layer. */
    private fun droneArrow(dp: Float): android.graphics.Bitmap {
        val size = (30 * dp).toInt()
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val path = android.graphics.Path().apply {
            moveTo(size / 2f, 2 * dp); lineTo(size - 5 * dp, size - 4 * dp)
            lineTo(size / 2f, size * 0.68f); lineTo(5 * dp, size - 4 * dp); close()
        }
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        c.drawPath(path, paint.apply { color = android.graphics.Color.parseColor(DRONE_COLOR); style = android.graphics.Paint.Style.FILL })
        c.drawPath(path, paint.apply { color = android.graphics.Color.WHITE; style = android.graphics.Paint.Style.STROKE; strokeWidth = 2 * dp })
        return bmp
    }
}
