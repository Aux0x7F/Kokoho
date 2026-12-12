package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.os.Build
import android.os.Looper
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Off-main-thread map flight-track projection engine (Dumb-UI presentation boundary).
 *
 * Moves ALL flight-track filtering, witness/confirmation/caution policy evaluation,
 * ledger lookups, bounded LRU polyline caching, and scale-aware Douglas-Peucker vertex
 * decimation onto `Dispatchers.Default` so `RfMap.drawLive()` on `"main"` NEVER touches
 * SQLite, `SharedPreferences`, `@Synchronized` catalogs, or 4x Chaikin vertex inflation
 * on multi-week / 1-month windows (preventing 1.2 GB RSS spikes and 5-second ANRs).
 */
object MapTrackProjector {

    /** Hard ceiling on cached polylines (true LRU eviction, never clears the entire map at 512). */
    const val MAX_POLYLINE_LRU_ENTRIES = 2_048

    /** Max rendered polyline vertices per track under multi-day (> 24h) windows (keeps multi-loop orbits round). */
    const val MAX_VERTICES_PER_TRACK_DENSE = 120

    /** Max rendered polyline vertices per track under short windows (<= 24h). */
    const val MAX_VERTICES_PER_TRACK_SHORT = 240

    /** Global rendered vertex ceiling across all tracks in a single map frame (~< 1.8 MB GeoJSON). */
    const val MAX_TOTAL_VERTICES_PER_FRAME = 45_000

    /** Geometric tolerance (~18 m) for <= 24h windows: collapses collinear points while keeping orbits smooth. */
    const val EPSILON_DEG_SHORT = 0.00018

    /** Geometric tolerance (~55 m) for 1wk/1mo windows: preserves ~14-18 pts per helicopter orbit loop. */
    const val EPSILON_DEG_DENSE = 0.00055

    /** Threshold above which dense multi-day decimation engages even inside 24h. */
    const val DENSE_TRACK_COUNT_THRESHOLD = 180

    private val lruLock = Any()
    private val polylineLru = object : LinkedHashMap<String, Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>>>(
        512,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>>>?
        ): Boolean = size > MAX_POLYLINE_LRU_ENTRIES
    }

    data class ProjectedTrack(
        val track: KokohoHubClient.RemoteFlightTrack,
        val agency: KokohoAgency,
        val effectiveEntityUuid: String,
        val isLive: Boolean,
        val trackPrimaryFacet: String?,
        val trackHex: String?,
        val clippedEndPt: Pair<Double, Double>,
        val clippedPrevPt: Pair<Double, Double>,
        val renderedPoints: List<Pair<Double, Double>>,
        val headingDeg: Double,
        val isHelicopter: Boolean,
        val historicalLedgerThreat: EvaluatedThreat?
    )

    data class ProjectedMapTracks(
        val tracks: List<ProjectedTrack>,
        val ledgerByUuid: Map<String, EvaluatedThreat>,
        val confirmedEntityUuids: Set<String>,
        val mapDetectionsEnabled: Boolean,
        val mapConfirmedEnabled: Boolean,
        val mapUnconfirmedEnabled: Boolean,
        val totalOutputVertices: Int,
        val projectedAtMs: Long,
        val trackWindowMs: Long
    ) {
        companion object {
            val EMPTY = ProjectedMapTracks(
                tracks = emptyList(),
                ledgerByUuid = emptyMap(),
                confirmedEntityUuids = emptySet(),
                mapDetectionsEnabled = true,
                mapConfirmedEnabled = true,
                mapUnconfirmedEnabled = true,
                totalOutputVertices = 0,
                projectedAtMs = 0L,
                trackWindowMs = 0L
            )
        }
    }

    @Volatile
    var latestProjectedTracks: ProjectedMapTracks = ProjectedMapTracks.EMPTY
        private set

    fun clearCache() {
        synchronized(lruLock) {
            polylineLru.clear()
        }
        latestProjectedTracks = ProjectedMapTracks.EMPTY
    }

    private fun isRobolectricRuntime(): Boolean =
        Build.FINGERPRINT == null || Build.FINGERPRINT.equals("robolectric", ignoreCase = true)

    private fun extractNormAirHex(raw: String?): String? {
        val s = raw?.trim()?.ifEmpty { null } ?: return null
        val cand = when {
            s.startsWith("adsb:icao:", ignoreCase = true) || s.startsWith("ICAO:", ignoreCase = true) ->
                s.substringAfterLast(':').trim().removePrefix("~").uppercase(Locale.US)
            else -> s.removePrefix("~").uppercase(Locale.US)
        }
        return cand.takeIf { it.length == 6 && it.all { c -> c.isDigit() || c in 'A'..'F' } }
    }

    /**
     * Pure tolerance-and-cap Douglas-Peucker polyline decimation: collapses collinear flight segments
     * while preserving circular helicopter orbits, turns, and corners cleanly.
     */
    fun decimatePolyline(
        points: List<Pair<Double, Double>>,
        maxPoints: Int,
        epsilonDeg: Double = 0.0
    ): List<Pair<Double, Double>> {
        val n = points.size
        if (n <= 2 || maxPoints < 2) return points
        if (epsilonDeg <= 0.0 && n <= maxPoints) return points

        val epsSq = epsilonDeg * epsilonDeg
        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true
        var keptCount = 2

        data class Segment(val start: Int, val end: Int, val bestIdx: Int, val maxDistSq: Double)

        fun evaluateSegment(s: Int, e: Int): Segment? {
            if (e - s <= 1) return null
            val p1 = points[s]
            val p2 = points[e]
            val dx = p2.first - p1.first
            val dy = p2.second - p1.second
            val lenSq = dx * dx + dy * dy
            var bestIdx = -1
            var bestDistSq = -1.0
            for (i in (s + 1) until e) {
                val p = points[i]
                val distSq = if (lenSq <= 1e-18) {
                    val ax = p.first - p1.first
                    val ay = p.second - p1.second
                    ax * ax + ay * ay
                } else {
                    val t = (((p.first - p1.first) * dx + (p.second - p1.second) * dy) / lenSq).coerceIn(0.0, 1.0)
                    val projX = p1.first + t * dx
                    val projY = p1.second + t * dy
                    val rx = p.first - projX
                    val ry = p.second - projY
                    rx * rx + ry * ry
                }
                if (distSq > bestDistSq) {
                    bestDistSq = distSq
                    bestIdx = i
                }
            }
            return if (bestIdx > s) Segment(s, e, bestIdx, bestDistSq) else null
        }

        val pq = java.util.PriorityQueue<Segment>(compareByDescending { it.maxDistSq })
        evaluateSegment(0, n - 1)?.let { pq.add(it) }
        while (keptCount < maxPoints && pq.isNotEmpty()) {
            val seg = pq.poll() ?: break
            if (epsSq > 0.0 && seg.maxDistSq < epsSq) break
            keep[seg.bestIdx] = true
            keptCount++
            evaluateSegment(seg.start, seg.bestIdx)?.let { pq.add(it) }
            evaluateSegment(seg.bestIdx, seg.end)?.let { pq.add(it) }
        }

        val out = ArrayList<Pair<Double, Double>>(keptCount)
        for (i in 0 until n) {
            if (keep[i]) out.add(points[i])
        }
        return out
    }

    /**
     * Bounds and smooths a single polyline for display:
     * - Short/normal windows (`<= 24h`): tight 18m tolerance + up to 240 pts + 1-pass Chaikin smoothing
     *   so circular helicopter orbits stay smooth and round.
     * - Dense/multi-day windows (`1wk`/`1mo`): 55m tolerance + up to 120 pts (preserves round orbits
     *   while collapsing straight legs and bounding memory well under 2 MB).
     */
    fun prepareDisplayPolyline(
        points: List<Pair<Double, Double>>,
        denseMode: Boolean = false
    ): List<Pair<Double, Double>> {
        if (points.size < 2) return points
        if (denseMode) {
            return decimatePolyline(points, MAX_VERTICES_PER_TRACK_DENSE, EPSILON_DEG_DENSE)
        }
        val simplified = decimatePolyline(points, MAX_VERTICES_PER_TRACK_SHORT, EPSILON_DEG_SHORT)
        return if (simplified.size <= 140) {
            PoliceAircraft.chaikinSmooth(simplified, 1)
        } else {
            simplified
        }
    }

    /**
     * Projects, filters, decimates, and pre-resolves all flight/drone tracks for map rendering.
     *
     * Guardrail: On real Android devices, if accidentally invoked on the main UI thread, refuses
     * to execute SQLite/policy/decimation work and immediately returns [latestProjectedTracks]
     * (never causing an ANR).
     */
    fun projectTracks(
        context: Context,
        snap: PostureSnapshot,
        cachedTracks: List<KokohoHubClient.RemoteFlightTrack>,
        selectedTrackUuid: String? = null,
        selectedEntityId: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): ProjectedMapTracks {
        if (!isRobolectricRuntime() && Looper.myLooper() == Looper.getMainLooper()) {
            return latestProjectedTracks
        }
        val app = context.applicationContext ?: context
        KokohoSignatures.ensureLoaded(app)

        val timeWindow = KokohoSignatures.getMapTimeWindow(app)
        val trackWindowMs = timeWindow.windowMs
        val mapDetectionsEnabled = KokohoSignatures.isMapDetectionsEnabled(app)
        val mapConfirmedEnabled = KokohoSignatures.isMapConfirmedEnabled(app)
        val mapUnconfirmedEnabled = KokohoSignatures.isMapUnconfirmedEnabled(app)
        val confirmedEntityUuids = HashSet<String>(snap.mapThreats.size + 16)
        for (mt in snap.mapThreats) {
            if (KokohoSignatures.isThreatConfirmedForMap(app, mt)) {
                confirmedEntityUuids += mt.uuid
            }
        }
        if (!mapDetectionsEnabled || cachedTracks.isEmpty()) {
            val empty = ProjectedMapTracks(
                tracks = emptyList(),
                ledgerByUuid = emptyMap(),
                confirmedEntityUuids = confirmedEntityUuids,
                mapDetectionsEnabled = mapDetectionsEnabled,
                mapConfirmedEnabled = mapConfirmedEnabled,
                mapUnconfirmedEnabled = mapUnconfirmedEnabled,
                totalOutputVertices = 0,
                projectedAtMs = nowMs,
                trackWindowMs = trackWindowMs
            )
            latestProjectedTracks = empty
            return empty
        }

        val mapAircraftVisible = KokohoSignatures.isMapAircraftVisible(app)
        val milAllowed = KokohoSignatures.isMapMilitaryEnabled(app)
        val enabledAirAgencies = KokohoSignatures.getEnabledAircraftAgencies(app)
        val mapVisibleAgencies = KokohoSignatures.getMapVisibleAgencies(app)

        val threatsByUuid = HashMap<String, EvaluatedThreat>(snap.mapThreats.size * 2 + 16)
        val pinpointedAir = ArrayList<EvaluatedThreat>()
        val unpinpointedAir = ArrayList<EvaluatedThreat>()
        val droneThreats = ArrayList<EvaluatedThreat>()
        val unpinpointedDrones = ArrayList<EvaluatedThreat>()
        val unpinpointedAirspaceUuids = HashSet<String>()
        val airThreatsMap = HashMap<String, EvaluatedThreat>()
        val droneThreatsMap = HashMap<String, EvaluatedThreat>()

        for (mt in snap.mapThreats) {
            threatsByUuid[mt.uuid] = mt
            val hasPos = mt.lat != null && mt.lon != null && mt.lat.isFinite() && mt.lon.isFinite()
            if (mt.isDrone) {
                droneThreatsMap[mt.uuid] = mt
                if (hasPos && mt.isPinpointed) droneThreats += mt else {
                    unpinpointedDrones += mt
                    unpinpointedAirspaceUuids += mt.uuid
                }
            } else if (mt.isAircraft) {
                airThreatsMap[mt.uuid] = mt
                if (hasPos && mt.isPinpointed) pinpointedAir += mt else {
                    unpinpointedAir += mt
                    unpinpointedAirspaceUuids += mt.uuid
                }
            }
        }

        val liveAirAndDroneEntities = HashSet<String>(pinpointedAir.size + droneThreats.size + 8).apply {
            for (t in pinpointedAir) add(t.uuid)
            for (t in droneThreats) add(t.uuid)
        }
        val liveAirByHex = LinkedHashMap<String, EvaluatedThreat>()
        for (at in (pinpointedAir + unpinpointedAir)) {
            extractNormAirHex(at.aircraftHex)?.let { liveAirByHex.putIfAbsent(it, at) }
            for (ev in at.evidenceSources) {
                extractNormAirHex(ev.facetKey)?.let { liveAirByHex.putIfAbsent(it, at) }
            }
        }
        val liveDroneByCanonKey = LinkedHashMap<String, EvaluatedThreat>()
        for (dt in (droneThreats + unpinpointedDrones)) {
            val keys = KokohoPostureEngine.canonicalUnificationKeys(
                facets = dt.evidenceSources.map { it.facetKey },
                hardwareIdentifier = dt.hardwareIdentifier
            )
            for (ck in keys) {
                if (ck.startsWith("uas:", true) || ck.startsWith("hw:mac:", true)) {
                    liveDroneByCanonKey.putIfAbsent(ck.lowercase(Locale.US), dt)
                }
            }
        }

        val denseMode = cachedTracks.size > DENSE_TRACK_COUNT_THRESHOLD || trackWindowMs > 24L * 3_600_000L
        val perTrackCap = if (denseMode) MAX_VERTICES_PER_TRACK_DENSE else MAX_VERTICES_PER_TRACK_SHORT
        val winBucket = if (trackWindowMs >= 6L * 3_600_000L) trackWindowMs else (nowMs / 30_000L)

        // Most recent tracks first so global vertex budget prioritizes newest activity if truncated
        val orderedTracks = if (cachedTracks.size > DENSE_TRACK_COUNT_THRESHOLD) {
            cachedTracks.sortedByDescending { it.endedAtMs }
        } else {
            cachedTracks
        }

        val ledgerMirror = KokohoEntityLedger.snapshotMemoryMirror(app)
        val ledgerByUuid = HashMap<String, EvaluatedThreat>()
        val projected = ArrayList<ProjectedTrack>(orderedTracks.size.coerceAtMost(512))
        var totalVertices = 0

        for (tr in orderedTracks) {
            val ag = KokohoAgency.fromCode(tr.category) ?: KokohoAgency.DHS_AMO
            if (!mapAircraftVisible && ag != KokohoAgency.DRONE) continue
            val isMilitaryTrack = ag == KokohoAgency.MILITARY ||
                KokohoSignatures.isMilitaryOrPmcLabelOrCategory(tr.category, tr.label)
            if (isMilitaryTrack) {
                val primaryFacet = KokohoHubClient.primaryFacetForEntity(tr.entityUuid)
                if (!milAllowed || !KokohoSignatures.isMilitaryAircraftVisible(
                        context = app,
                        label = tr.label,
                        facets = listOfNotNull(primaryFacet),
                        exactAgency = tr.category
                    )
                ) {
                    continue
                }
            }
            val allowed = when {
                isMilitaryTrack -> true
                ag == KokohoAgency.DRONE -> ag in mapVisibleAgencies
                ag == KokohoAgency.SUSPICIOUS ->
                    (ag in enabledAirAgencies || enabledAirAgencies.any { it.isDhs || it == KokohoAgency.FEDERAL }) &&
                        (ag in mapVisibleAgencies || mapVisibleAgencies.any { it.isDhs || it == KokohoAgency.FEDERAL })
                ag.isDhs -> enabledAirAgencies.any { it.isDhs } && mapVisibleAgencies.any { it.isDhs }
                else -> ag in enabledAirAgencies && ag in mapVisibleAgencies
            }
            if (!allowed) continue

            val isExplicitlySelectedTrack =
                selectedTrackUuid?.equals(tr.trackUuid, ignoreCase = true) == true ||
                    (selectedEntityId != null && selectedEntityId.equals(tr.entityUuid, ignoreCase = true))
            if (!isExplicitlySelectedTrack &&
                ag != KokohoAgency.DRONE &&
                !KokohoPostureEngine.isRemoteTrackAllowedOnMapByCautionPolicy(app, tr, ledgerMirror)
            ) {
                continue
            }

            // Confirmation filter (computed off-main using one-shot RAM ledger mirror + cached witness map)
            val matchedThreat = if (tr.entityUuid.isNotBlank()) {
                threatsByUuid[tr.entityUuid]
                    ?: airThreatsMap[tr.entityUuid]
                    ?: droneThreatsMap[tr.entityUuid]
                    ?: ledgerByUuid[tr.entityUuid]
                    ?: ledgerMirror[KokohoSignatures.normalizeEntityId(tr.entityUuid)]?.also { ledgerByUuid[tr.entityUuid] = it }
            } else {
                null
            }
            val confirmed = when {
                matchedThreat != null -> KokohoSignatures.isThreatConfirmedForMap(app, matchedThreat)
                tr.entityUuid.isNotBlank() && KokohoSignatures.hasApprovedWitnessReportForUuid(app, tr.entityUuid) -> true
                tr.category.isNotBlank() &&
                    !tr.category.equals("DRONE", ignoreCase = true) &&
                    !tr.category.equals("SUSPICIOUS", ignoreCase = true) &&
                    !tr.category.equals("UNKNOWN", ignoreCase = true) &&
                    KokohoSignatures.hasConfirmedAgencyTailLabelOrFacets(tr.label, emptyList()) -> true
                else -> false
            }
            if (confirmed && tr.entityUuid.isNotBlank()) {
                confirmedEntityUuids += tr.entityUuid
            }
            val passesConfirm = if (confirmed) mapConfirmedEnabled else mapUnconfirmedEnabled
            if (!passesConfirm) continue

            // Clipped & decimated polyline via bounded LRU (never clears entire cache at 512)
            val modeTag = if (denseMode) "D$perTrackCap" else "S$perTrackCap"
            val cacheKey = "${tr.trackUuid.ifBlank { tr.entityUuid }}|${tr.endedAtMs}|$trackWindowMs|$winBucket|$modeTag"
            val cachedPair = synchronized(lruLock) { polylineLru[cacheKey] }
            val endpoints: List<Pair<Double, Double>>
            val renderedPts: List<Pair<Double, Double>>
            if (cachedPair != null) {
                endpoints = cachedPair.first
                renderedPts = cachedPair.second
                if (endpoints.size < 2 || renderedPts.size < 2) continue
            } else {
                val clippedPts = tr.clippedPointsForWindow(nowMs, trackWindowMs)
                if (clippedPts.size < 2) {
                    synchronized(lruLock) {
                        polylineLru[cacheKey] = emptyList<Pair<Double, Double>>() to emptyList()
                    }
                    continue
                }
                val simplified = prepareDisplayPolyline(clippedPts, denseMode = denseMode)
                endpoints = listOf(clippedPts[clippedPts.size - 2], clippedPts.last())
                renderedPts = simplified
                synchronized(lruLock) {
                    polylineLru[cacheKey] = endpoints to renderedPts
                }
            }

            // Enforce global vertex budget across the entire map frame so 1MO cannot OOM
            val finalPts = if (!isExplicitlySelectedTrack && totalVertices + renderedPts.size > MAX_TOTAL_VERTICES_PER_FRAME) {
                val remaining = MAX_TOTAL_VERTICES_PER_FRAME - totalVertices
                if (remaining < 2) continue
                decimatePolyline(renderedPts, remaining.coerceAtMost(8))
            } else {
                renderedPts
            }
            totalVertices += finalPts.size

            val trackPrimaryFacet = KokohoHubClient.primaryFacetForEntity(tr.entityUuid)
            val trackAllFacets = KokohoHubClient.facetsForEntity(tr.entityUuid)
            val trackHex = extractNormAirHex(trackPrimaryFacet)
            val matchedLiveAir = airThreatsMap[tr.entityUuid]?.takeIf {
                it.uuid in liveAirAndDroneEntities || it.uuid in unpinpointedAirspaceUuids
            } ?: trackHex?.let { liveAirByHex[it] }
            val matchedLiveDrone = if (ag == KokohoAgency.DRONE) {
                droneThreatsMap[tr.entityUuid]?.takeIf {
                    it.uuid in liveAirAndDroneEntities || it.uuid in unpinpointedAirspaceUuids
                } ?: run {
                    val trDroneKeys = KokohoPostureEngine.canonicalUnificationKeys(
                        facets = trackAllFacets + listOfNotNull(trackPrimaryFacet),
                        hardwareIdentifier = trackPrimaryFacet
                    )
                    trDroneKeys.firstNotNullOfOrNull { ck -> liveDroneByCanonKey[ck.lowercase(Locale.US)] }
                        ?: run {
                            val endPtCheck = endpoints.last()
                            (droneThreats + unpinpointedDrones).firstOrNull { dt ->
                                dt.lat != null && dt.lon != null &&
                                    abs(dt.updatedAtMs - tr.endedAtMs) <= 15 * 60_000L &&
                                    DeviceRegistry.metersBetween(dt.lat, dt.lon, endPtCheck.first, endPtCheck.second) <= 45.0
                            }
                        }
                }
            } else {
                null
            }
            val effectiveEntityUuid = matchedLiveDrone?.uuid ?: matchedLiveAir?.uuid ?: tr.entityUuid
            val isLive = effectiveEntityUuid in liveAirAndDroneEntities || matchedLiveAir != null || matchedLiveDrone != null

            val prevPt = endpoints[0]
            val endPt = endpoints[1]
            val trackHdg = if (DeviceRegistry.metersBetween(prevPt.first, prevPt.second, endPt.first, endPt.second) >= 15.0) {
                val dLon = Math.toRadians(endPt.second - prevPt.second)
                val lat1 = Math.toRadians(prevPt.first)
                val lat2 = Math.toRadians(endPt.first)
                val y = sin(dLon) * cos(lat2)
                val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
                ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0)
            } else {
                0.0
            }
            val isHeli = ag != KokohoAgency.DRONE &&
                KokohoSignatures.isHelicopterAirframe(null, ag.id, tr.label, ag, trackHex)

            val histThreat = if (!isLive && effectiveEntityUuid.isNotBlank()) {
                matchedThreat?.takeIf { it.uuid == effectiveEntityUuid }
                    ?: ledgerByUuid[effectiveEntityUuid]
                    ?: ledgerMirror[KokohoSignatures.normalizeEntityId(effectiveEntityUuid)]?.also { ledgerByUuid[effectiveEntityUuid] = it }
            } else {
                null
            }

            projected += ProjectedTrack(
                track = tr,
                agency = ag,
                effectiveEntityUuid = effectiveEntityUuid,
                isLive = isLive,
                trackPrimaryFacet = trackPrimaryFacet,
                trackHex = trackHex,
                clippedEndPt = endPt,
                clippedPrevPt = prevPt,
                renderedPoints = finalPts,
                headingDeg = trackHdg,
                isHelicopter = isHeli,
                historicalLedgerThreat = histThreat
            )
        }

        val result = ProjectedMapTracks(
            tracks = projected,
            ledgerByUuid = ledgerByUuid,
            confirmedEntityUuids = confirmedEntityUuids,
            mapDetectionsEnabled = mapDetectionsEnabled,
            mapConfirmedEnabled = mapConfirmedEnabled,
            mapUnconfirmedEnabled = mapUnconfirmedEnabled,
            totalOutputVertices = totalVertices,
            projectedAtMs = nowMs,
            trackWindowMs = trackWindowMs
        )
        latestProjectedTracks = result
        return result
    }
}
