package org.tucsoncommunity.kokoho.posture

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Zero-GMS client for `kokoho.tucsoncommunity.online`:
 *  1. Anonymous subscriber SSE stream (`GET /v1/stream`) + 5-minute Auxnet check-in (`POST /v1/checkin`).
 *     Never transmits subscriber GPS coordinates.
 *  2. Optional trusted Sensor Room contributor (`POST /v1/room/ingest`) for nodes with RTL-SDR / OUI sensors.
 */
object KokohoHubClient {

    const val PROD_HUB_URL = "https://kokoho.tucsoncommunity.online"
    const val NEXT_HUB_URL = "https://kokoho-next.tucsoncommunity.online"
    val DEFAULT_HUB_URL: String = org.tucsoncommunity.kokoho.BuildConfig.DEFAULT_HUB_URL
    private const val PREFS = "kokoho_hub_prefs"
    private const val KEY_HUB_URL = "hub_url"
    private const val KEY_HUB_URL_CUSTOM = "hub_url_custom"
    private const val KEY_SENSOR_CONTRIBUTE = "sensor_contribute"
    private const val KEY_ROOM_ID = "room_id"
    private const val KEY_ROOM_KEY = "room_key"
    private const val KEY_SENSOR_SLOT = "sensor_slot"

    private const val CHECKIN_INTERVAL_MS = 5 * 60_000L
    private const val OBJECT_TTL_MS = 3 * 3_600_000L
    /** Keep idle SSE quietly open well above Hub heartbeat cadence so TLS does not churn every 28s. */
    internal const val SSE_READ_TIMEOUT_MS = 90_000
    /** Coalesce burst outbound observations over a 5s window while keeping the first push immediate. */
    internal const val OUTBOUND_COALESCE_WINDOW_MS = 5_000L
    internal const val PERIODIC_TRENDS_INTERACTIVE_INTERVAL_MS = 180_000L
    internal const val SSE_TRIGGERED_TRENDS_COOLDOWN_MS = 30_000L

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var screenInteractiveOverrideForTest: Boolean? = null

    @Volatile
    private var trendsDeferredWhileScreenOff: Boolean = false

    @Volatile
    private var lastSseTriggeredTrendsAtMs: Long = 0L

    internal fun isScreenInteractive(context: Context): Boolean {
        screenInteractiveOverrideForTest?.let { return it }
        return runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive != false
        }.getOrDefault(true)
    }

    internal fun shouldFetchTrendsHistory(
        screenInteractive: Boolean,
        explicitWindowMs: Long? = null,
        triggeredByInboundPush: Boolean = false
    ): Boolean {
        if (explicitWindowMs != null) return true
        if (triggeredByInboundPush) return true
        return screenInteractive
    }

    internal data class PendingOutboundPush(
        val app: Context,
        val json: String,
        val roomKey: String,
        val primaryFacet: String,
        val allowInvestigativeFlush: Boolean
    )

    /**
     * Event-driven outbound push coalescer:
     * - Empty ticks schedule zero work and never wake the modem.
     * - First pending observation after idle wakes immediately (`delayMs == 0L`).
     * - Rapid follow-up detections within [windowMs] coalesce by key into a single flush.
     */
    internal class OutboundPushCoalescer(
        private val windowMs: Long = OUTBOUND_COALESCE_WINDOW_MS
    ) {
        private val lock = Any()
        private val pending = LinkedHashMap<String, PendingOutboundPush>()
        private var flushScheduled: Boolean = false
        private var lastFlushAtMs: Long = 0L

        fun enqueue(key: String, item: PendingOutboundPush, nowMs: Long): Long? = synchronized(lock) {
            pending[key] = item
            if (flushScheduled) return null
            flushScheduled = true
            val sinceLast = if (lastFlushAtMs > 0L) (nowMs - lastFlushAtMs).coerceAtLeast(0L) else windowMs
            if (sinceLast >= windowMs) 0L else (windowMs - sinceLast).coerceAtLeast(1L)
        }

        fun drainDue(nowMs: Long): List<PendingOutboundPush> = synchronized(lock) {
            flushScheduled = false
            if (pending.isEmpty()) return emptyList()
            val items = ArrayList(pending.values)
            pending.clear()
            lastFlushAtMs = nowMs
            items
        }

        fun pendingCount(): Int = synchronized(lock) { pending.size }

        fun reset() = synchronized(lock) {
            pending.clear()
            flushScheduled = false
            lastFlushAtMs = 0L
        }
    }

    private val outboundCoalescer = OutboundPushCoalescer()

    /** Called when the user returns to interactive foreground so any screen-off deferred trends sync catches up immediately. */
    fun onAppInteractiveResumed(context: Context) {
        val app = context.applicationContext ?: context
        if (!trendsDeferredWhileScreenOff) return
        if (!KokohoSignatures.isAuxnetEnabled(app)) return
        trendsDeferredWhileScreenOff = false
        syncHistoricalEntities(app)
    }

    data class RemoteFlightTrack(
        @SerializedName("track_uuid") val trackUuid: String = "",
        @SerializedName("entity_uuid") val entityUuid: String = "",
        val category: String = "DHS_AMO",
        val label: String = "",
        @SerializedName("started_at_ms") val startedAtMs: Long = 0L,
        @SerializedName("ended_at_ms") val endedAtMs: Long = 0L,
        @SerializedName("avg_velocity_mps") val avgVelocityMps: Double = 0.0,
        @SerializedName("simplified_polyline") val simplifiedPolyline: List<List<Double>> = emptyList(),
        @SerializedName("threat_level") val threatLevel: Int? = null,
        @SerializedName("orbit_active") val orbitActive: Boolean? = null,
        @SerializedName("orbit_center_lat") val orbitCenterLat: Double? = null,
        @SerializedName("orbit_center_lon") val orbitCenterLon: Double? = null,
        @SerializedName("heading_deg") val headingDeg: Double? = null,
        @SerializedName("speed_mps") val speedMps: Double? = null,
        @SerializedName("is_comb_grid") val isCombGrid: Boolean? = null,
        @SerializedName("flight_phase") val flightPhase: String? = null,
        @SerializedName("alt_agl_ft") val altAglFt: Double? = null,
        @SerializedName("behavior_summary") val behaviorSummary: String? = null
    ) {
        val points: List<Pair<Double, Double>>
            get() = simplifiedPolyline.mapNotNull { if (it.size >= 2) it[0] to it[1] else null }

        /** Extracts timestamped 4D [org.tucsoncommunity.kokoho.online.PoliceAircraft.FlightFix] samples within `[nowMs - windowMs, nowMs + 5000]`. */
        fun fixesForWindow(nowMs: Long, windowMs: Long): List<org.tucsoncommunity.kokoho.online.PoliceAircraft.FlightFix> {
            if (windowMs <= 0L || simplifiedPolyline.size < 2) return emptyList()
            val cutoffMs = nowMs - windowMs
            val maxMs = nowMs + 5_000L
            val hasVertexTimestamps = simplifiedPolyline.all { it.size >= 3 && it[2] > 1_000_000_000_000.0 }
            if (hasVertexTimestamps) {
                val out = ArrayList<org.tucsoncommunity.kokoho.online.PoliceAircraft.FlightFix>(simplifiedPolyline.size)
                for (cur in simplifiedPolyline) {
                    if (cur.size < 3) continue
                    val tCur = cur[2].toLong()
                    if (tCur in cutoffMs..maxMs) {
                        val altM = cur.getOrNull(3)?.takeIf { it.isFinite() && it > -500.0 }
                        out += org.tucsoncommunity.kokoho.online.PoliceAircraft.FlightFix(tCur, cur[0], cur[1], altM)
                    }
                }
                return out
            }
            val effEnd = if (endedAtMs > 0L) endedAtMs else startedAtMs
            val effStart = if (startedAtMs in 1L..effEnd) startedAtMs else effEnd
            if (effEnd <= 0L || effEnd < cutoffMs) return emptyList()
            val n = simplifiedPolyline.size
            val span = (effEnd - effStart).coerceAtLeast(0L)
            val out = ArrayList<org.tucsoncommunity.kokoho.online.PoliceAircraft.FlightFix>(n)
            for (i in 0 until n) {
                val cur = simplifiedPolyline[i]
                if (cur.size < 2) continue
                val ts = if (n > 1 && span > 0L) effStart + ((i.toDouble() / (n - 1).toDouble()) * span).toLong() else effEnd
                if (ts in cutoffMs..maxMs) {
                    out += org.tucsoncommunity.kokoho.online.PoliceAircraft.FlightFix(ts, cur[0], cur[1], null)
                }
            }
            return out
        }

        /**
         * Strictly filters and vertex-clips this flight track to `[nowMs - windowMs, nowMs]`.
         * Supports both `[lat, lon, timestampMs]` 3-tuples and `[lat, lon]` polylines spanned across
         * `[startedAtMs, endedAtMs]`, linearly interpolating the boundary vertex at `cutoffMs`.
         */
        fun clippedPointsForWindow(nowMs: Long, windowMs: Long): List<Pair<Double, Double>> {
            if (windowMs <= 0L || simplifiedPolyline.size < 2) return emptyList()
            val cutoffMs = nowMs - windowMs

            // 1. Per-vertex epoch-ms timestamps when present in 3-tuples `[lat, lon, tsMs]`
            val hasVertexTimestamps = simplifiedPolyline.all { it.size >= 3 && it[2] > 1_000_000_000_000.0 }
            if (hasVertexTimestamps) {
                val out = ArrayList<Pair<Double, Double>>(simplifiedPolyline.size)
                for (i in simplifiedPolyline.indices) {
                    val cur = simplifiedPolyline[i]
                    val tCur = cur[2].toLong()
                    if (i > 0) {
                        val prev = simplifiedPolyline[i - 1]
                        val tPrev = prev[2].toLong()
                        if (tPrev < cutoffMs && tCur >= cutoffMs && tCur > tPrev) {
                            val alpha = ((cutoffMs - tPrev).toDouble() / (tCur - tPrev).toDouble()).coerceIn(0.0, 1.0)
                            val lat = prev[0] + (cur[0] - prev[0]) * alpha
                            val lon = prev[1] + (cur[1] - prev[1]) * alpha
                            out += lat to lon
                        }
                    }
                    if (tCur in cutoffMs..nowMs) {
                        out += cur[0] to cur[1]
                    } else if (i > 0) {
                        val prev = simplifiedPolyline[i - 1]
                        val tPrev = prev[2].toLong()
                        if (tPrev <= nowMs && tCur > nowMs && tCur > tPrev) {
                            val alpha = ((nowMs - tPrev).toDouble() / (tCur - tPrev).toDouble()).coerceIn(0.0, 1.0)
                            val lat = prev[0] + (cur[0] - prev[0]) * alpha
                            val lon = prev[1] + (cur[1] - prev[1]) * alpha
                            out += lat to lon
                        }
                    }
                }
                return if (out.size >= 2) out else emptyList()
            }

            // 2. `[lat, lon]` polyline spanned across `[startedAtMs, endedAtMs]`
            val rawPts = points
            if (rawPts.size < 2) return emptyList()
            val effEnd = if (endedAtMs > 0L) endedAtMs else startedAtMs
            val effStart = if (startedAtMs in 1L..effEnd) startedAtMs else effEnd
            if (effEnd > 0L && effEnd < cutoffMs) return emptyList()
            if (effStart <= 0L || (effStart >= cutoffMs && effEnd <= nowMs) || effEnd <= effStart) {
                return rawPts
            }

            val startFrac = if (effStart < cutoffMs) {
                ((cutoffMs - effStart).toDouble() / (effEnd - effStart).toDouble()).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            val endFrac = if (effEnd > nowMs) {
                ((nowMs - effStart).toDouble() / (effEnd - effStart).toDouble()).coerceIn(0.0, 1.0)
            } else {
                1.0
            }
            if (endFrac <= startFrac) return emptyList()

            val cumDist = DoubleArray(rawPts.size)
            var totalDist = 0.0
            for (i in 1 until rawPts.size) {
                val a = rawPts[i - 1]
                val b = rawPts[i]
                totalDist += org.tucsoncommunity.kokoho.service.DeviceRegistry.metersBetween(a.first, a.second, b.first, b.second)
                cumDist[i] = totalDist
            }
            if (totalDist < 1.0) {
                val i0 = (startFrac * (rawPts.size - 1)).toInt().coerceIn(0, rawPts.size - 1)
                val i1 = kotlin.math.ceil(endFrac * (rawPts.size - 1)).toInt().coerceIn(i0, rawPts.size - 1)
                val slice = rawPts.subList(i0, i1 + 1)
                return if (slice.size >= 2) slice else emptyList()
            }

            fun pointAtDistance(dTarget: Double): Pair<Double, Double> {
                if (dTarget <= 0.0) return rawPts.first()
                if (dTarget >= totalDist) return rawPts.last()
                for (i in 1 until rawPts.size) {
                    val d0 = cumDist[i - 1]
                    val d1 = cumDist[i]
                    if (dTarget <= d1 && d1 > d0) {
                        val t = ((dTarget - d0) / (d1 - d0)).coerceIn(0.0, 1.0)
                        val p0 = rawPts[i - 1]
                        val p1 = rawPts[i]
                        return (p0.first + (p1.first - p0.first) * t) to (p0.second + (p1.second - p0.second) * t)
                    }
                }
                return rawPts.last()
            }

            val dStart = startFrac * totalDist
            val dEnd = endFrac * totalDist
            val clipped = ArrayList<Pair<Double, Double>>(rawPts.size + 2)
            clipped += pointAtDistance(dStart)
            for (i in 1 until rawPts.size - 1) {
                val d = cumDist[i]
                if (d > dStart + 0.25 && d < dEnd - 0.25) {
                    clipped += rawPts[i]
                }
            }
            val endPt = pointAtDistance(dEnd)
            val prev = clipped.last()
            if (kotlin.math.abs(endPt.first - prev.first) > 1e-7 || kotlin.math.abs(endPt.second - prev.second) > 1e-7) {
                clipped += endPt
            }
            return if (clipped.size >= 2) clipped else emptyList()
        }
    }

    private data class RemoteWitnessDto(
        @SerializedName("target_key") val targetKey: String = "",
        @SerializedName("entity_uuid") val entityUuid: String? = null,
        @SerializedName("agency_code") val agencyCode: String = "DHS_ICE",
        val department: String = "",
        @SerializedName("agency_pills") val agencyPills: List<String>? = null,
        @SerializedName("suspicion_rating") val suspicionRating: Double? = null,
        @SerializedName("badge_number") val badgeNumber: String = "",
        @SerializedName("agent_name") val agentName: String = "",
        @SerializedName("vehicle_number") val vehicleNumber: String = "",
        val notes: String = "",
        @SerializedName("photo_data_url") val photoDataUrl: String? = null,
        @SerializedName("photo_data_urls") val photoDataUrls: List<String>? = null,
        @SerializedName("photo_thumb_urls") val photoThumbUrls: List<String>? = null,
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L,
        @SerializedName("observed_at_ms") val observedAtMs: Long? = null,
        val status: String = "PENDING",
        @SerializedName("report_kind") val reportKind: String = "SIGHTING",
        @SerializedName("confidence_pct") val confidencePct: Int = 85,
        @SerializedName("subject_kind") val subjectKind: String = "VEHICLE",
        @SerializedName("plate_number") val plateNumber: String = "",
        @SerializedName("plate_state") val plateState: String = "AZ",
        @SerializedName("partial_plate") val partialPlate: Boolean = false,
        @SerializedName("vehicle_year") val vehicleYear: String = "",
        @SerializedName("vehicle_color") val vehicleColor: String = "",
        @SerializedName("vehicle_body_type") val vehicleBodyType: String = "",
        @SerializedName("vehicle_make") val vehicleMake: String = "",
        @SerializedName("vehicle_model") val vehicleModel: String = "",
        @SerializedName("vehicle_version") val vehicleVersion: String = "",
        @SerializedName("icao_type") val icaoType: String = "",
        @SerializedName("owner_name") val ownerName: String = "",
        @SerializedName("callsign") val callsign: String = "",
        @SerializedName("custom_tags") val customTags: List<String>? = null,
        @SerializedName("accessory_kind") val accessoryKind: String = "",
        @SerializedName("location_mode") val locationMode: String = "",
        val location: String = "",
        @SerializedName("facility_address") val facilityAddress: String = "",
        val lat: Double? = null,
        val lon: Double? = null,
        @SerializedName("nearby_signals") val nearbySignals: List<RecentSignalRingBuffer.NearbySignalDto>? = null,
        @SerializedName("verification_basis") val verificationBasis: String? = null,
        @SerializedName("packet_snapshot_json") val packetSnapshotJson: String? = null
    )

    data class SyncedPlateRecord(
        @SerializedName("plate_id") val plateId: String = "",
        @SerializedName("plate_number") val plateNumber: String = "",
        @SerializedName("state_code") val stateCode: String = "AZ",
        @SerializedName("partial_plate") val partialPlate: Boolean = false,
        @SerializedName("confidence_pct") val confidencePct: Int = 80,
        @SerializedName("agency_code") val agencyCode: String = "UNKNOWN",
        @SerializedName("suspected_agency") val suspectedAgency: String = "Unknown",
        @SerializedName("color") val color: String = "",
        @SerializedName("body_type") val bodyType: String = "",
        @SerializedName("make") val make: String = "",
        @SerializedName("model") val model: String = "",
        @SerializedName("details") val details: String = "",
        @SerializedName("observed_date") val observedDate: String = "",
        @SerializedName("entity_uuid") val entityUuid: String? = null,
        @SerializedName("detected") val detected: Boolean = false,
        @SerializedName("sighting_count") val sightingCount: Int = 1,
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L
    )

    data class BugReportSubmission(
        @SerializedName("report_id") val reportId: String = java.util.UUID.randomUUID().toString(),
        @SerializedName("created_at_ms") val createdAtMs: Long = System.currentTimeMillis(),
        val category: String = "App / UI",
        val summary: String = "",
        @SerializedName("target_key") val targetKey: String? = null,
        @SerializedName("app_version") val appVersion: String = "",
        @SerializedName("release_channel") val releaseChannel: String = "",
        @SerializedName("device_info") val deviceInfo: String = "",
        val diagnostics: String = "",
        val lat: Double? = null,
        val lon: Double? = null,
        val status: String = "OPEN"
    )

    private data class RemoteEntityDetailsDto(
        @SerializedName("target_key") val targetKey: String = "",
        val entity: RemoteTrendEntity? = null,
        @SerializedName("approved_witness") val approvedWitness: RemoteWitnessDto? = null,
        @SerializedName("pending_review_count") val pendingReviewCount: Int = 0,
        val capabilities: List<String> = emptyList(),
        @SerializedName("recent_tracks") val recentTracks: List<RemoteFlightTrack> = emptyList(),
        @SerializedName("epistemic_status") val epistemicStatus: String? = null,
        @SerializedName("suspicion_weight") val suspicionWeight: Double? = null,
        @SerializedName("display_title") val displayTitle: String? = null,
        @SerializedName("role_noun") val roleNoun: String? = null,
        @SerializedName("epistemic_tier") val epistemicTier: String? = null,
        @SerializedName("epistemic_badge") val epistemicBadge: String? = null,
        @SerializedName("gallery_photos") val galleryPhotos: List<GalleryPhotoRecord>? = null
    )

    data class FetchedEntityDetails(
        val targetKey: String,
        val approvedWitness: WitnessReportRecord?,
        val pendingReviewCount: Int,
        val sightingCount: Int,
        val corroborationCount: Int,
        val capabilities: List<String>,
        val recentTracks: List<RemoteFlightTrack>,
        val derivedCard: DerivedEntityCardInfo? = null,
        val epistemicStatus: String? = null,
        val suspicionWeight: Double? = null,
        val galleryPhotos: List<GalleryPhotoRecord> = emptyList()
    )

    data class RemoteConfidence(
        val overall: Double = 0.8,
        val classification: Double = 0.8,
        val spatial: Double = 0.7,
        @SerializedName("temporal_freshness") val temporalFreshness: Double = 1.0
    )

    data class RemoteLocation(
        val lat: Double = 0.0,
        val lon: Double = 0.0,
        @SerializedName("uncertainty_radius_m") val uncertaintyRadiusM: Double = 500.0,
        @SerializedName("min_uncertainty_radius_m") val minUncertaintyRadiusM: Double? = null,
        @SerializedName("live_drift_radius_m") val liveDriftRadiusM: Double? = null,
        @SerializedName("altitude_m") val altitudeM: Double? = null,
        @SerializedName("h3_res8") val h3Res8: Long = 0L,
        @SerializedName("bearing_deg") val bearingDeg: Double? = null,
        @SerializedName("velocity_mps") val velocityMps: Double? = null,
        @SerializedName("altitude_ft") val altitudeFt: Int? = null,
        @SerializedName("altitude_ft_agl") val altitudeFtAgl: Int? = null,
        @SerializedName("propagation_class") val propagationClass: String = "GROUND_DIRECT",
        @SerializedName("recent_trail") val recentTrail: List<List<Double>> = emptyList()
    )

    data class RemoteEvidence(
        val kind: String = "",
        @SerializedName("facet_key") val facetKey: String = "",
        val detail: String = "",
        val weight: Double = 0.5,
        @SerializedName("last_seen_ms") val lastSeenMs: Long = 0L
    )

    data class RemoteClassification(
        @SerializedName("master_group") val masterGroup: String = "DHS",
        val category: String = "DHS_CBP",
        val label: String = "",
        @SerializedName("recurrence_summary") val recurrenceSummary: String = "",
        @SerializedName("evidence_sources") val evidenceSources: List<RemoteEvidence> = emptyList()
    )

    data class RemoteThreatObject(
        val uuid: String = "",
        @SerializedName("track_uuid") val trackUuid: String = "",
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L,
        @SerializedName("observed_at_ms") val observedAtMs: Long? = null,
        val confidence: RemoteConfidence = RemoteConfidence(),
        val location: RemoteLocation = RemoteLocation(),
        val classification: RemoteClassification = RemoteClassification(),
        val sightingCount: Int = 1,
        val corroborationCount: Int = 1,
        @SerializedName("external_observer_count") val externalObserverCount: Int? = null,
        @SerializedName("observer_count") val observerCount: Int? = null,
        @SerializedName("collect_investigative_context") val collectInvestigativeContext: Boolean = false,
        @SerializedName("derived_card") val derivedCard: DerivedEntityCardInfo? = null,
        @SerializedName("active_plate") val activePlate: String? = null,
        @SerializedName("prior_plates") val priorPlates: List<String> = emptyList(),
        @SerializedName("should_persist_ledger") val shouldPersistLedger: Boolean = true,
        @SerializedName("what_code") val whatCode: String? = null,
        @SerializedName("operation_id") val operationId: String? = null,
        @SerializedName("spatial_resolution") val spatialResolution: SpatialResolution = SpatialResolution.OBSERVER_RING,
        @SerializedName("threat_level") val threatLevel: Int = 1,
        @SerializedName("orbit_active") val orbitActive: Boolean? = null,
        @SerializedName("orbit_center_lat") val orbitCenterLat: Double? = null,
        @SerializedName("orbit_center_lon") val orbitCenterLon: Double? = null,
        @SerializedName("heading_deg") val headingDeg: Double? = null,
        @SerializedName("speed_mps") val speedMps: Double? = null,
        @SerializedName("is_comb_grid") val isCombGrid: Boolean? = null,
        @SerializedName("flight_phase") val flightPhase: String? = null,
        @SerializedName("alt_agl_ft") val altAglFt: Double? = null,
        @SerializedName("behavior_summary") val behaviorSummary: String? = null,
        @SerializedName("epistemic_status") val epistemicStatus: String? = null,
        @SerializedName("suspicion_weight") val suspicionWeight: Double? = null,
        @SerializedName("display_title") val displayTitle: String? = null,
        @SerializedName("role_noun") val roleNoun: String? = null,
        @SerializedName("epistemic_tier") val epistemicTier: String? = null,
        @SerializedName("epistemic_badge") val epistemicBadge: String? = null,
        @SerializedName("gallery_photos") val galleryPhotos: List<GalleryPhotoRecord> = emptyList(),
        @SerializedName("min_uncertainty_radius_m") val minUncertaintyRadiusM: Double? = null,
        @SerializedName("live_drift_radius_m") val liveDriftRadiusM: Double? = null
    )

    private data class RemoteTrendEntity(
        @SerializedName("entity_uuid") val entityUuid: String = "",
        @SerializedName("primary_facet_key") val primaryFacetKey: String = "",
        val category: String = "DHS_CBP",
        val label: String = "",
        @SerializedName("first_seen_ms") val firstSeenMs: Long = 0L,
        @SerializedName("last_seen_ms") val lastSeenMs: Long = 0L,
        @SerializedName("sighting_count") val sightingCount: Int = 1,
        @SerializedName("estimated_lat") val estimatedLat: Double = 32.2226,
        @SerializedName("estimated_lon") val estimatedLon: Double = -110.9747,
        @SerializedName("uncertainty_radius_m") val uncertaintyRadiusM: Double = 350.0,
        @SerializedName("min_uncertainty_radius_m") val minUncertaintyRadiusM: Double? = null,
        @SerializedName("live_drift_radius_m") val liveDriftRadiusM: Double? = null,
        @SerializedName("corroboration_count") val corroborationCount: Int = 1,
        @SerializedName("external_observer_count") val externalObserverCount: Int? = null,
        @SerializedName("observer_count") val observerCount: Int? = null,
        val facets: List<String> = emptyList(),
        @SerializedName("derived_card") val derivedCard: DerivedEntityCardInfo? = null,
        @SerializedName("what_code") val whatCode: String? = null,
        @SerializedName("visibility_set") val visibilitySet: String = "OPTIMIZED",
        @SerializedName("spatial_resolution") val spatialResolution: String? = null,
        @SerializedName("threat_level") val threatLevel: Int = 1,
        @SerializedName("orbit_active") val orbitActive: Boolean? = null,
        @SerializedName("orbit_center_lat") val orbitCenterLat: Double? = null,
        @SerializedName("orbit_center_lon") val orbitCenterLon: Double? = null,
        @SerializedName("heading_deg") val headingDeg: Double? = null,
        @SerializedName("speed_mps") val speedMps: Double? = null,
        @SerializedName("is_comb_grid") val isCombGrid: Boolean? = null,
        @SerializedName("flight_phase") val flightPhase: String? = null,
        @SerializedName("alt_agl_ft") val altAglFt: Double? = null,
        @SerializedName("behavior_summary") val behaviorSummary: String? = null,
        @SerializedName("epistemic_status") val epistemicStatus: String? = null,
        @SerializedName("suspicion_weight") val suspicionWeight: Double? = null,
        @SerializedName("display_title") val displayTitle: String? = null,
        @SerializedName("role_noun") val roleNoun: String? = null,
        @SerializedName("epistemic_tier") val epistemicTier: String? = null,
        @SerializedName("epistemic_badge") val epistemicBadge: String? = null,
        @SerializedName("gallery_photos") val galleryPhotos: List<GalleryPhotoRecord>? = null
    )

    data class RemoteFacetAuthorityEntry(
        @SerializedName("facet_key_norm") val facetKeyNorm: String = "",
        @SerializedName("rule_id") val ruleId: String = "",
        @SerializedName("identity_scope") val identityScope: String = "",
        @SerializedName("entity_continuity") val entityContinuity: String = "SAME_ENTITY",
        @SerializedName("agency_inheritance") val agencyInheritance: String = "ABSOLUTE",
        @SerializedName("cross_link_mode") val crossLinkMode: String = "NONE",
        val verdict: String = "CONFIRMED",
        @SerializedName("agency_code") val agencyCode: String = "",
        @SerializedName("entity_uuid") val entityUuid: String = "",
        @SerializedName("witness_target_key") val witnessTargetKey: String = "",
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L
    )

    data class RemoteFacetAuthorityResponse(
        @SerializedName("schema_version") val schemaVersion: String = "",
        @SerializedName("version_ms") val versionMs: Long = 0L,
        val count: Int = 0,
        val entries: List<RemoteFacetAuthorityEntry> = emptyList()
    )

    data class RemoteHeatmapCell(
        @SerializedName("h3_res8") val h3Res8: Long = 0L,
        @SerializedName("center_lat") val centerLat: Double = 0.0,
        @SerializedName("center_lon") val centerLon: Double = 0.0,
        val category: String = "DHS_CBP",
        @SerializedName("hit_count") val hitCount: Int = 1,
        @SerializedName("max_confidence") val maxConfidence: Double = 0.5
    )

    private data class RemoteLearnedMacDto(
        val mac: String = "",
        @SerializedName("oui_prefix") val ouiPrefix: String = "",
        @SerializedName("nic_u24") val nicU24: Long = 0L,
        @SerializedName("inferred_category") val inferredCategory: String = "DHS_CBP",
        @SerializedName("inferred_label") val inferredLabel: String = "",
        @SerializedName("reputation_score") val reputationScore: Double = 0.5,
        @SerializedName("corroborated_hits") val corroboratedHits: Int = 0,
        @SerializedName("total_hits") val totalHits: Int = 1,
        @SerializedName("distinct_days") val distinctDays: Int = 1,
        @SerializedName("distinct_h3_res10") val distinctH3Res10: Int = 1,
        @SerializedName("association_pattern") val associationPattern: String = "TRANSIENT",
        val capabilities: List<String> = emptyList(),
        @SerializedName("ssid_hint") val ssidHint: String = "",
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L
    )

    private data class RemoteMacBlockDto(
        @SerializedName("oui_prefix") val ouiPrefix: String = "",
        @SerializedName("start_mac") val startMac: String = "",
        @SerializedName("end_mac") val endMac: String = "",
        @SerializedName("min_nic_u24") val minNicU24: Long = 0L,
        @SerializedName("max_nic_u24") val maxNicU24: Long = 0L,
        @SerializedName("inferred_category") val inferredCategory: String = "DHS_CBP",
        @SerializedName("inferred_label") val inferredLabel: String = "",
        @SerializedName("confirmed_count") val confirmedCount: Int = 0,
        @SerializedName("confidence_boost") val confidenceBoost: Double = 0.5
    )

    private data class TrendsSnapshot(
        @SerializedName("server_time_ms") val serverTimeMs: Long = 0L,
        @SerializedName("catalog_revision") val catalogRevision: Long = 0L,
        val tracks: List<RemoteFlightTrack> = emptyList(),
        @SerializedName("heatmap_cells") val heatmapCells: List<RemoteHeatmapCell> = emptyList(),
        val entities: List<RemoteTrendEntity> = emptyList(),
        val checkpoints: List<KokohoGraphBridge.EpochCheckpoint> = emptyList(),
        @SerializedName("learned_macs") val learnedMacs: List<RemoteLearnedMacDto> = emptyList(),
        @SerializedName("mac_blocks") val macBlocks: List<RemoteMacBlockDto> = emptyList()
    )

    data class CachedTrendSummary(
        val entityUuid: String,
        val primaryFacetKey: String,
        val category: String,
        val label: String,
        val whatCode: String?,
        val lastSeenMs: Long,
        val estimatedLat: Double,
        val estimatedLon: Double,
        val uncertaintyRadiusM: Double,
        val flightPhase: String?,
        val altAglFt: Double?,
        val speedMps: Double?,
        val behaviorSummary: String?,
        val epistemicStatus: String? = null,
        val suspicionWeight: Double? = null,
        val displayTitle: String? = null,
        val roleNoun: String? = null,
        val epistemicTier: String? = null,
        val epistemicBadge: String? = null,
        val minUncertaintyRadiusM: Double? = null,
        val liveDriftRadiusM: Double? = null
    )

    @Volatile private var latestTrendsTracks: List<RemoteFlightTrack> = emptyList()
    @Volatile private var latestHeatmapCells: List<RemoteHeatmapCell> = emptyList()
    @Volatile private var latestCheckpoints: List<KokohoGraphBridge.EpochCheckpoint> = emptyList()
    private val entityPrimaryFacetByUuid = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val entityFacetsByUuid = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private val entityThreatLevelByUuid = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val entityDerivedCardByUuid = java.util.concurrent.ConcurrentHashMap<String, DerivedEntityCardInfo>()
    private val entityTrendSummaryByUuid = java.util.concurrent.ConcurrentHashMap<String, CachedTrendSummary>()
    private val entityGalleryPhotosByUuid = java.util.concurrent.ConcurrentHashMap<String, List<GalleryPhotoRecord>>()
    private val entityEpistemicByUuid = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, Double?>>()

    fun cachedFlightTracks(): List<RemoteFlightTrack> = latestTrendsTracks
    fun cachedHeatmapCells(): List<RemoteHeatmapCell> = latestHeatmapCells
    fun cachedCheckpoints(): List<KokohoGraphBridge.EpochCheckpoint> = latestCheckpoints
    fun galleryPhotosForEntity(entityUuid: String): List<GalleryPhotoRecord> {
        val norm = KokohoSignatures.normalizeEntityId(entityUuid)
        if (norm.isBlank()) return emptyList()
        entityGalleryPhotosByUuid[norm]?.takeIf { it.isNotEmpty() }?.let { return it }
        entityGalleryPhotosByUuid[entityUuid]?.takeIf { it.isNotEmpty() }?.let { return it }
        objects[norm]?.galleryPhotos?.takeIf { it.isNotEmpty() }?.let { return it }
        objects[entityUuid]?.galleryPhotos?.takeIf { it.isNotEmpty() }?.let { return it }
        return emptyList()
    }
    fun epistemicStatusForEntity(entityUuid: String): Pair<String?, Double?> {
        val norm = KokohoSignatures.normalizeEntityId(entityUuid)
        if (norm.isBlank()) return null to null
        entityEpistemicByUuid[norm]?.let { return it }
        entityEpistemicByUuid[entityUuid]?.let { return it }
        val obj = objects[norm] ?: objects[entityUuid]
        if (obj != null && (!obj.epistemicStatus.isNullOrBlank() || obj.suspicionWeight != null)) {
            return obj.epistemicStatus to obj.suspicionWeight
        }
        val ts = entityTrendSummaryByUuid[norm] ?: entityTrendSummaryByUuid[entityUuid]
        if (ts != null && (!ts.epistemicStatus.isNullOrBlank() || ts.suspicionWeight != null)) {
            return ts.epistemicStatus to ts.suspicionWeight
        }
        return null to null
    }
    fun derivedCardForEntity(entityUuid: String): DerivedEntityCardInfo? {
        val norm = KokohoSignatures.normalizeEntityId(entityUuid)
        if (norm.isBlank()) return null
        entityDerivedCardByUuid[norm]?.let { return it }
        entityDerivedCardByUuid[entityUuid]?.let { return it }
        objects[norm]?.derivedCard?.normalized()?.let { return it }
        objects[entityUuid]?.derivedCard?.normalized()?.let { return it }
        return null
    }
    fun trendSummaryForEntity(entityUuid: String): CachedTrendSummary? {
        val norm = KokohoSignatures.normalizeEntityId(entityUuid)
        if (norm.isBlank()) return null
        return entityTrendSummaryByUuid[norm] ?: entityTrendSummaryByUuid[entityUuid]
    }
    fun threatLevelForEntity(entityUuid: String): Int? {
        if (entityUuid.isBlank()) return null
        entityThreatLevelByUuid[entityUuid]?.takeIf { it in 1..5 }?.let { return it }
        objects[entityUuid]?.threatLevel?.takeIf { it in 1..5 }?.let { return it }
        return null
    }
    fun clearFlightTracksForFilterChange() {
        latestTrendsTracks = emptyList()
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishHubFlights(emptyList())
    }
    fun primaryFacetForEntity(entityUuid: String): String? {
        if (entityUuid.isBlank()) return null
        entityPrimaryFacetByUuid[entityUuid]?.let { return it }
        objects[entityUuid]?.classification?.evidenceSources?.firstOrNull { it.facetKey.isNotBlank() }?.facetKey?.let { return it }
        return null
    }
    fun facetsForEntity(entityUuid: String): List<String> {
        if (entityUuid.isBlank()) return emptyList()
        entityFacetsByUuid[entityUuid]?.let { return it }
        objects[entityUuid]?.classification?.evidenceSources?.mapNotNull { it.facetKey.takeIf(String::isNotBlank) }?.let {
            if (it.isNotEmpty()) return it
        }
        return listOfNotNull(entityPrimaryFacetByUuid[entityUuid])
    }

    data class RemotePanicAlert(
        @SerializedName("panic_id") val panicId: String = "",
        val lat: Double = 0.0,
        val lon: Double = 0.0,
        @SerializedName("hex_id") val hexId: String = "",
        val flags: List<String> = emptyList(),
        val status: String = "ACTIVE",
        @SerializedName("all_clear_count") val allClearCount: Int = 0,
        @SerializedName("all_clear_required") val allClearRequired: Int = 3,
        @SerializedName("upgraded_agency") val upgradedAgency: String = "",
        @SerializedName("upgraded_entity_type") val upgradedEntityType: String = "",
        @SerializedName("upgraded_summary") val upgradedSummary: String = "",
        @SerializedName("upgraded_details") val upgradedDetails: String = "",
        @SerializedName("created_at_ms") val createdAtMs: Long = 0L,
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L,
        @SerializedName("observed_at_ms") val observedAtMs: Long? = null,
        @SerializedName("expires_at_ms") val expiresAtMs: Long = 0L
    )

    private data class PanicSingleResponse(
        val ok: Boolean = false,
        val panic: RemotePanicAlert? = null
    )

    private data class PanicListResponse(
        val ok: Boolean = false,
        val panics: List<RemotePanicAlert> = emptyList()
    )

    @Volatile private var latestActivePanics: List<RemotePanicAlert> = emptyList()
    @Volatile private var latestActiveOperations: List<SurfacedOperationInfo> = emptyList()

    fun cachedActivePanics(): List<RemotePanicAlert> = latestActivePanics
    fun cachedActiveOperations(): List<SurfacedOperationInfo> = latestActiveOperations

    data class StateSnapshot(
        val seq: Long = 0L,
        @SerializedName("server_time_ms") val serverTimeMs: Long = 0L,
        @SerializedName("catalog_revision") val catalogRevision: Long = 0L,
        @SerializedName("active_objects") val activeObjects: List<RemoteThreatObject> = emptyList(),
        val checkpoints: List<KokohoGraphBridge.EpochCheckpoint> = emptyList(),
        @SerializedName("active_panics") val activePanics: List<RemotePanicAlert> = emptyList(),
        @SerializedName("active_operations") val activeOperations: List<SurfacedOperationInfo> = emptyList(),
        @SerializedName("disconfirmed_entity_uuids") val disconfirmedEntityUuids: List<String> = emptyList()
    )

    internal fun ingestEpochCheckpointsForTest(context: Context?, incoming: List<KokohoGraphBridge.EpochCheckpoint>) {
        ingestEpochCheckpoints(context, incoming)
    }

    private fun ingestEpochCheckpoints(
        context: Context?,
        incoming: List<KokohoGraphBridge.EpochCheckpoint>,
        referenceNowMs: Long? = null
    ) {
        if (incoming.isEmpty()) return
        val merged = LinkedHashMap<String, KokohoGraphBridge.EpochCheckpoint>()
        for (cp in latestCheckpoints) {
            val k = cp.resolvedUuid.ifBlank { "${cp.epochId}:${cp.allFacetKeys().firstOrNull().orEmpty()}" }
            merged[k] = cp
        }
        val latestIncomingTs = incoming.maxOfOrNull { it.resolvedTimestampMs }?.takeIf { it > 0L }
        val nowMs = referenceNowMs?.takeIf { it > 0L } ?: latestIncomingTs ?: System.currentTimeMillis()
        for (cp in incoming) {
            val resolvedId = cp.resolvedUuid
            val allKeys = cp.allFacetKeys().map { KokohoSignatures.canonicalFacetKey(it) }.filter { it.isNotEmpty() }
            val k = resolvedId.ifBlank { "${cp.epochId}:${allKeys.firstOrNull().orEmpty()}" }
            val prev = merged[k]
            if (prev == null || cp.epochId >= prev.epochId || cp.resolvedTimestampMs >= prev.resolvedTimestampMs) {
                merged[k] = cp
            }
        }
        latestCheckpoints = merged.values.toList()
        val delta = KokohoGraphBridge.reconcileCheckpoints(incoming, emptyList(), nowMs)
        if (delta != null && delta.disconfirmedEntityUuids.isNotEmpty()) {
            KokohoPostureEngine.evictDisconfirmedUuids(context, delta.disconfirmedEntityUuids)
        }
    }

    private fun applyStateSnapshot(context: Context?, snap: StateSnapshot) {
        if (snap.seq > lastSeq) lastSeq = snap.seq
        val disconfirmed = snap.disconfirmedEntityUuids.orEmpty()
        if (disconfirmed.isNotEmpty()) {
            for (uid in disconfirmed) {
                objects.remove(KokohoSignatures.normalizeEntityId(uid))
                objects.remove(uid)
            }
            KokohoPostureEngine.evictDisconfirmedUuids(context, disconfirmed)
        }
        val milAllowed = context == null || KokohoSignatures.isMapMilitaryEnabled(context)
        for (o in snap.activeObjects.orEmpty()) {
            val normObj = normalizeRemoteThreatObject(o)
            if (!milAllowed && KokohoSignatures.isMilitaryOrPmcLabelOrCategory(normObj.classification.category, normObj.classification.label)) {
                objects.remove(normObj.uuid)
                continue
            }
            if (normObj.uuid.isNotBlank()) {
                objects[normObj.uuid] = normObj
                if (normObj.threatLevel in 1..5) {
                    entityThreatLevelByUuid[normObj.uuid] = normObj.threatLevel
                }
                if (normObj.galleryPhotos.isNotEmpty()) {
                    entityGalleryPhotosByUuid[normObj.uuid] = normObj.galleryPhotos
                }
                if (!normObj.epistemicStatus.isNullOrBlank() || normObj.suspicionWeight != null) {
                    entityEpistemicByUuid[normObj.uuid] = normObj.epistemicStatus to normObj.suspicionWeight
                }
                if (context != null && normObj.epistemicStatus.equals("CONFIRMED", ignoreCase = true)) {
                    val confirmedAg = KokohoWitnessStore.canonicalConfirmedAgencyCode(normObj.classification.category)
                    if (confirmedAg != null) {
                        val facets = (normObj.classification.evidenceSources.map { it.facetKey } +
                            normObj.derivedCard?.constituentEmitterKeys.orEmpty())
                            .filter { it.isNotBlank() && !KokohoWitnessStore.isAmbientTpmsKey(it) }
                            .distinct()
                        KokohoWitnessStore.recordConfirmedHardwareAgency(context, facets, confirmedAg, normObj.uuid)
                        KokohoDatabaseV2.propagateConfirmedAgency(context, normObj.uuid, facets, confirmedAg)
                    }
                }
            }
        }
        val filteredCps = if (milAllowed) {
            snap.checkpoints.orEmpty()
        } else {
            snap.checkpoints.orEmpty().filterNot { cp ->
                KokohoSignatures.isMilitaryOrPmcLabelOrCategory(cp.resolvedAgencyCode, cp.resolvedTitle)
            }
        }
        ingestEpochCheckpoints(
            context = context,
            incoming = filteredCps,
            referenceNowMs = snap.serverTimeMs.takeIf { it > 0L }
        )
        latestActivePanics = snap.activePanics.orEmpty()
        latestActiveOperations = snap.activeOperations.orEmpty()
            .filter { milAllowed || it.agencyCodes.none { c -> KokohoAgency.fromCode(c) == KokohoAgency.MILITARY } }
            .map { it.normalized() }
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishPanics(latestActivePanics, context)
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishSyncCompleted(
            source = "state_snapshot",
            seq = lastSeq,
            context = context
        )
        if (context != null && snap.catalogRevision > 0L) {
            triggerFullCatalogReconcileIfNeeded(context, snap.catalogRevision)
        }
    }

    fun ingestStateSnapshotJson(context: Context?, json: String): StateSnapshot? {
        val snap = gson.fromJson(json, StateSnapshot::class.java) ?: return null
        applyStateSnapshot(context, snap)
        return snap
    }

    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val objects = ConcurrentHashMap<String, RemoteThreatObject>()

    @Volatile
    var lastSeq: Long = 0L
        private set

    const val HUB_FLIGHT_SYNC_FRESH_MS = 90_000L

    @Volatile
    var lastCheckinMs: Long = 0L
        private set

    @Volatile
    var lastHubFlightSyncAtMs: Long = 0L
        internal set

    fun hasFreshHubFlightSync(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!KokohoSignatures.isAuxnetEnabled(context)) return false
        val syncedAt = lastHubFlightSyncAtMs
        return syncedAt > 0L && (nowMs - syncedAt) in 0L..HUB_FLIGHT_SYNC_FRESH_MS
    }

    internal fun executePublicOrEnvelopedGet(
        context: Context,
        pathAndQuery: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): DeviceTrustManager.EnvelopedHttpResponse? {
        val app = context.applicationContext ?: context
        val cleanPath = if (pathAndQuery.startsWith("/")) pathAndQuery else "/$pathAndQuery"
        if (DeviceTrustManager.isEnrolled(app)) {
            return DeviceTrustManager.executeEnvelopedGet(app, cleanPath, extraHeaders = extraHeaders)
        }
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true) {
            val host = runCatching { URL(hubUrl(app)).host.lowercase(java.util.Locale.US) }.getOrNull()
            if (host != "127.0.0.1" && host != "localhost") {
                return null
            }
        }
        return runCatching {
            val base = hubUrl(app)
            val conn = (URL("$base$cleanPath").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/json")
                for ((k, v) in extraHeaders) setRequestProperty(k, v)
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                DeviceTrustManager.EnvelopedHttpResponse(
                    code = code,
                    body = body,
                    etag = conn.getHeaderField("ETag")
                )
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    internal fun executePublicOrEnvelopedPost(
        context: Context,
        pathAndQuery: String,
        plainJson: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): DeviceTrustManager.EnvelopedHttpResponse? {
        val app = context.applicationContext ?: context
        val cleanPath = if (pathAndQuery.startsWith("/")) pathAndQuery else "/$pathAndQuery"
        if (DeviceTrustManager.isEnrolled(app)) {
            return DeviceTrustManager.executeEnvelopedPost(app, cleanPath, plainJson, extraHeaders = extraHeaders)
        }
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true) {
            val host = runCatching { URL(hubUrl(app)).host.lowercase(java.util.Locale.US) }.getOrNull()
            if (host != "127.0.0.1" && host != "localhost") {
                return null
            }
        }
        return runCatching {
            val base = hubUrl(app)
            val conn = (URL("$base$cleanPath").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                for ((k, v) in extraHeaders) setRequestProperty(k, v)
            }
            try {
                conn.outputStream.use { it.write(plainJson.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                DeviceTrustManager.EnvelopedHttpResponse(
                    code = code,
                    body = body,
                    etag = conn.getHeaderField("ETag")
                )
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    @Volatile
    var statusLabel: String = "standby"
        private set

    /** True when the Hub SSE stream is connected/live and heard from within [staleThresholdMs] (default 30 s). */
    fun isAdsbFeedOnline(
        nowMs: Long = System.currentTimeMillis(),
        staleThresholdMs: Long = 30_000L
    ): Boolean {
        val label = statusLabel
        val connected = label.startsWith("connected") || label.startsWith("live")
        return connected && lastCheckinMs > 0L && (nowMs - lastCheckinMs) in 0L..staleThresholdMs
    }

    private var streamJob: Job? = null

    internal fun resolveHubUrl(
        savedUrl: String?,
        hasCustomOverride: Boolean,
        isDebugBuild: Boolean = org.tucsoncommunity.kokoho.BuildConfig.DEBUG
    ): String {
        val defaultForBuild = if (isDebugBuild) NEXT_HUB_URL else PROD_HUB_URL
        val cleaned = savedUrl?.trim()?.trimEnd('/').orEmpty()
        if (cleaned.isEmpty()) return defaultForBuild
        if (!hasCustomOverride) {
            if (isDebugBuild && cleaned.equals(PROD_HUB_URL, ignoreCase = true)) return NEXT_HUB_URL
            if (!isDebugBuild && cleaned.equals(NEXT_HUB_URL, ignoreCase = true)) return PROD_HUB_URL
        }
        return cleaned
    }

    fun hubUrl(context: Context): String {
        val prefs = KokohoPrefsStore.settings(context)
        val saved = prefs.getString(KEY_HUB_URL, null)
        val hasCustom = prefs.getBoolean(KEY_HUB_URL_CUSTOM, false)
        return resolveHubUrl(saved, hasCustom, org.tucsoncommunity.kokoho.BuildConfig.DEBUG)
    }

    fun setHubUrl(context: Context, url: String) {
        val cleaned = url.trim().trimEnd('/')
        KokohoPrefsStore.settings(context).edit {
            if (cleaned.isEmpty() || cleaned.equals(DEFAULT_HUB_URL, ignoreCase = true)) {
                remove(KEY_HUB_URL)
                putBoolean(KEY_HUB_URL_CUSTOM, false)
            } else {
                putString(KEY_HUB_URL, cleaned)
                putBoolean(KEY_HUB_URL_CUSTOM, true)
            }
        }
    }

    fun isSensorContributor(context: Context): Boolean =
        KokohoSignatures.isContributeObservationsEnabled(context)

    fun setSensorContributor(context: Context, enabled: Boolean, roomId: String, roomKey: String) {
        val prefs = KokohoPrefsStore.settings(context)
        val existingSlot = prefs.getString(KEY_SENSOR_SLOT, null)
            ?: "owl-${java.util.UUID.randomUUID().toString().take(8)}"
        prefs.edit {
            putBoolean(KEY_SENSOR_CONTRIBUTE, enabled)
            putString(KEY_ROOM_ID, roomId.trim().ifEmpty { "tucson-sector-1" })
            putString(KEY_ROOM_KEY, roomKey.trim())
            putString(KEY_SENSOR_SLOT, existingSlot)
        }
        KokohoSignatures.setContributeObservationsEnabled(context, enabled)
    }

    fun roomId(context: Context): String =
        KokohoPrefsStore.settings(context)
            .getString(KEY_ROOM_ID, "tucson-sector-1") ?: "tucson-sector-1"

    fun roomKey(context: Context): String =
        KokohoPrefsStore.settings(context)
            .getString(KEY_ROOM_KEY, "") ?: ""

    private fun sensorSlot(context: Context): String {
        val prefs = KokohoPrefsStore.settings(context)
        val existing = prefs.getString(KEY_SENSOR_SLOT, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = "owl-${java.util.UUID.randomUUID().toString().take(8)}"
        prefs.edit { putString(KEY_SENSOR_SLOT, generated) }
        return generated
    }

    /**
     * Immediately stops contributing and clears the local ephemeral session slot.
     * Server-side observations are processed exclusively in volatile memory and decay ephemerally.
     */
    fun purgeContributedObservations(context: Context) {
        val app = context.applicationContext
        val prefs = KokohoPrefsStore.settings(app)
        prefs.edit { remove(KEY_SENSOR_SLOT) }
    }

    private fun normalizeRemoteThreatObject(raw: RemoteThreatObject): RemoteThreatObject {
        val normUuid = KokohoSignatures.normalizeEntityId(raw.uuid)
        val normTrack = KokohoSignatures.normalizeEntityId(raw.trackUuid).ifBlank { normUuid }
        val normSources = raw.classification.evidenceSources.orEmpty().map { ev ->
            val normFk = KokohoSignatures.canonicalFacetKey(ev.facetKey)
            if (normFk != ev.facetKey) ev.copy(facetKey = normFk) else ev
        }
        val normRes = (raw.spatialResolution as SpatialResolution?) ?: SpatialResolution.OBSERVER_RING
        val normThreat = if (raw.threatLevel in 1..5) raw.threatLevel else 1
        val hasCombGridFacet = normSources.any {
            it.facetKey.equals("ALERT:COMB_GRID_SURVEY", ignoreCase = true) ||
                it.facetKey.equals("air:comb_grid", ignoreCase = true)
        }
        val hasTightOrbitFacet = normSources.any {
            it.facetKey.equals("ALERT:TIGHT_ORBIT", ignoreCase = true)
        }
        val resolvedHeading = raw.headingDeg ?: raw.location.bearingDeg
        val resolvedSpeed = raw.speedMps ?: raw.location.velocityMps
        val resolvedCombGrid = raw.isCombGrid ?: if (hasCombGridFacet) true else null
        val resolvedOrbitActive = raw.orbitActive ?: if (hasTightOrbitFacet) true else null
        @Suppress("USELESS_CAST")
        val normGallery = (raw.galleryPhotos as List<GalleryPhotoRecord>?)
            ?.filter { it.dedupKey().isNotEmpty() }
            ?: emptyList()
        val normEpistemic = EpistemicBadgeFormatter.normalizeStatus(raw.epistemicStatus)
        val rawUncertM = raw.location.uncertaintyRadiusM.takeIf { it.isFinite() && it > 0.0 }
        val resolvedMinUncert = (raw.minUncertaintyRadiusM ?: raw.location.minUncertaintyRadiusM)
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { m -> if (rawUncertM != null) minOf(m, rawUncertM) else m }
        val isWitnessRemote = normSources.any {
            it.kind.equals("WITNESS_REPORT", ignoreCase = true) ||
                it.facetKey.startsWith("witness:", ignoreCase = true)
        } || (normEpistemic.equals("CONFIRMED", ignoreCase = true) && (
            normRes == SpatialResolution.PINPOINT ||
                normSources.none { ev ->
                    val fk = ev.facetKey.lowercase()
                    fk.startsWith("hw:") || fk.startsWith("rf:") || fk.startsWith("ble:") || fk.startsWith("wifi:")
                }
            ))
        val isFacilityRemote = raw.whatCode.equals("FACILITY", ignoreCase = true) ||
            raw.derivedCard?.subjectKindHint.equals("FACILITY", ignoreCase = true)
        val resolvedLiveDrift = if (isWitnessRemote || isFacilityRemote) {
            null
        } else {
            (raw.liveDriftRadiusM ?: raw.location.liveDriftRadiusM)?.takeIf { it.isFinite() && it > 0.0 }
        }
        return raw.copy(
            uuid = normUuid,
            trackUuid = normTrack,
            location = raw.location.copy(
                minUncertaintyRadiusM = resolvedMinUncert,
                liveDriftRadiusM = resolvedLiveDrift
            ),
            classification = raw.classification.copy(evidenceSources = normSources),
            spatialResolution = normRes,
            threatLevel = normThreat,
            orbitActive = resolvedOrbitActive,
            headingDeg = resolvedHeading,
            speedMps = resolvedSpeed,
            isCombGrid = resolvedCombGrid,
            epistemicStatus = normEpistemic,
            galleryPhotos = normGallery,
            minUncertaintyRadiusM = resolvedMinUncert,
            liveDriftRadiusM = resolvedLiveDrift
        )
    }

    fun activeObjects(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = OBJECT_TTL_MS): List<RemoteThreatObject> {
        return objects.values.filter { nowMs - it.updatedAtMs <= ttlMs }
    }

    fun ingestThreatObjectJson(json: String): RemoteThreatObject? {
        val parsed = gson.fromJson(json, RemoteThreatObject::class.java) ?: return null
        val obj = normalizeRemoteThreatObject(parsed)
        if (obj.uuid.isNotBlank()) {
            objects[obj.uuid] = obj
            if (obj.threatLevel in 1..5) {
                entityThreatLevelByUuid[obj.uuid] = obj.threatLevel
            }
            if (obj.galleryPhotos.isNotEmpty()) {
                entityGalleryPhotosByUuid[obj.uuid] = obj.galleryPhotos
            }
            if (!obj.epistemicStatus.isNullOrBlank() || obj.suspicionWeight != null) {
                entityEpistemicByUuid[obj.uuid] = obj.epistemicStatus to obj.suspicionWeight
            }
        }
        return obj
    }

    private const val KEY_LAST_AIRCRAFT_DELTA_MS = "last_aircraft_delta_ms"
    private const val KEY_LAST_CLUTTER_EPOCH = "last_clutter_epoch"

    fun purgeCachedMilitary() {
        objects.entries.removeIf { (_, obj) ->
            KokohoSignatures.isMilitaryOrPmcLabelOrCategory(obj.classification.category, obj.classification.label)
        }
        latestTrendsTracks = latestTrendsTracks.filterNot { tr ->
            KokohoSignatures.isMilitaryOrPmcLabelOrCategory(tr.category, tr.label)
        }
        latestHeatmapCells = latestHeatmapCells.filterNot { cell ->
            KokohoAgency.fromCode(cell.category) == KokohoAgency.MILITARY
        }
        latestCheckpoints = latestCheckpoints.filterNot { cp ->
            KokohoSignatures.isMilitaryOrPmcLabelOrCategory(cp.resolvedAgencyCode, cp.resolvedTitle)
        }
        latestActiveOperations = latestActiveOperations.filterNot { op ->
            op.agencyCodes.any { KokohoAgency.fromCode(it) == KokohoAgency.MILITARY }
        }
        latestAmbientAircraft = latestAmbientAircraft.filterNot { rec ->
            rec.military || KokohoSignatures.isMilitaryOrPmcLabelOrCategory(rec.category, rec.owner)
        }
    }

    private fun isBlockedExternalHubInRobolectric(urlOrBase: String): Boolean {
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) != true) return false
        val host = runCatching { URL(urlOrBase).host.lowercase(java.util.Locale.US) }.getOrNull()
        return host != "127.0.0.1" && host != "localhost"
    }

    fun clearCachedObjects() {
        streamJob?.cancel()
        streamJob = null
        scope.coroutineContext.cancelChildren()
        objects.clear()
        entityPrimaryFacetByUuid.clear()
        entityFacetsByUuid.clear()
        entityThreatLevelByUuid.clear()
        entityDerivedCardByUuid.clear()
        entityTrendSummaryByUuid.clear()
        entityGalleryPhotosByUuid.clear()
        entityEpistemicByUuid.clear()
        latestTrendsTracks = emptyList()
        latestHeatmapCells = emptyList()
        latestCheckpoints = emptyList()
        latestActiveOperations = emptyList()
        latestActivePanics = emptyList()
        latestAmbientAircraft = emptyList()
        latestAmbientUpdatedAtMs = 0L
        lastAmbientFetchAttemptAtMs = 0L
        lastPublishedSensorPayloadJsonForTest = null
        lastLinkEntityJsonForTest = null
        lastSilentTierBFlushForTest = emptyList()
        lastSeq = 0L
        lastHubFlightSyncAtMs = 0L
        trendsDeferredWhileScreenOff = false
        lastSseTriggeredTrendsAtMs = 0L
        lastFacetAuthoritySyncAtMs = 0L
        screenInteractiveOverrideForTest = null
        outboundCoalescer.reset()
    }

    fun clearAllOnRevocation(context: Context) {
        objects.clear()
        entityPrimaryFacetByUuid.clear()
        entityFacetsByUuid.clear()
        entityThreatLevelByUuid.clear()
        entityDerivedCardByUuid.clear()
        entityTrendSummaryByUuid.clear()
        entityGalleryPhotosByUuid.clear()
        entityEpistemicByUuid.clear()
        latestCheckpoints = emptyList()
        lastSeq = 0L
        lastHubFlightSyncAtMs = 0L
        latestTrendsTracks = emptyList()
        latestHeatmapCells = emptyList()
        latestActiveOperations = emptyList()
        RecentSignalRingBuffer.clear()
        CoMovingTpmsTracker.clear()
        KinematicPrivacyGate.reset()
        val app = context.applicationContext ?: context
        clearMediaCacheForTest(app)
        KokohoSignatures.clearMilitaryOnRevocation(app)
        KokohoPrefsStore.settings(app).edit {
            remove(KEY_SYNCED_PLATES)
            remove("synced_plates_json")
            remove(KEY_LAST_AIRCRAFT_DELTA_MS)
            remove(KEY_LAST_CLUTTER_EPOCH)
        }
        KokohoPrefsStore.purgeLegacyKeys(app, "kokoho_hub_prefs", listOf(KEY_SYNCED_PLATES, "synced_plates_json"))
    }

    internal fun parseAndApplyAircraftDeltaJson(body: String): Pair<Int, Long> {
        if (body.isBlank()) return 0 to 0L
        return runCatching {
            val parsedVal = org.json.JSONTokener(body).nextValue()
            var maxTs = 0L
            val arr: org.json.JSONArray = when (parsedVal) {
                is org.json.JSONArray -> parsedVal
                is org.json.JSONObject -> {
                    maxTs = parsedVal.optLong("server_time_ms", parsedVal.optLong("since_ms", 0L))
                    parsedVal.optJSONArray("records")
                        ?: parsedVal.optJSONArray("aircraft")
                        ?: parsedVal.optJSONArray("deltas")
                        ?: org.json.JSONArray()
                }
                else -> org.json.JSONArray()
            }
            val refs = ArrayList<KokohoReferenceTables.AircraftRef>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val hex = item.optString("icao_hex", item.optString("hex", "")).trim().uppercase()
                val tail = item.optString("tail", item.optString("registration", item.optString("reg", ""))).trim().uppercase()
                if (hex.isEmpty() && tail.isEmpty()) continue
                val icaoType = item.optString("icao_type", item.optString("type", "")).trim().uppercase()
                val (fallbackMake, fallbackModel) = KokohoReferenceTables.resolveIcaoTypeMakeModel(icaoType) ?: ("" to "")
                val make = item.optString("make", "").trim().ifBlank { fallbackMake }
                val model = item.optString("model", "").trim().ifBlank { fallbackModel }
                val owner = item.optString("owner", "").trim()
                val rawKind = item.optString("airframe_kind", item.optString("kind", "")).trim().uppercase()
                val kindChar = rawKind.firstOrNull() ?: if (
                    KokohoSignatures.isHelicopterAirframe(icaoType, null, "$make $model $owner")
                ) 'H' else 'F'
                val regKind = item.optString("registrant_kind", "G").trim().uppercase().firstOrNull() ?: 'G'
                val disp = item.optString("disposition", "LE").trim().uppercase().ifBlank { "LE" }
                val agRaw = item.optString(
                    "agency",
                    item.optString("agency_code", item.optString("agency_hint", item.optString("category", "")))
                ).trim()
                val agHint = KokohoAgency.fromCode(agRaw)
                val itemTs = item.optLong("updated_at_ms", 0L)
                if (itemTs > maxTs) maxTs = itemTs
                refs += KokohoReferenceTables.AircraftRef(
                    hex = hex,
                    registration = tail,
                    icaoType = icaoType,
                    airframeKind = kindChar,
                    registrantKind = regKind,
                    disposition = disp,
                    agencyHint = agHint,
                    owner = owner,
                    make = make,
                    model = model
                )
            }
            if (refs.isNotEmpty()) {
                KokohoReferenceTables.applyAircraftDelta(refs)
            }
            refs.size to maxTs
        }.getOrDefault(0 to 0L)
    }

    fun syncAircraftDelta(context: Context, onComplete: ((Int) -> Unit)? = null) {
        val app = context.applicationContext ?: context
        scope.launch {
            val appliedCount = runCatching {
                val prefs = KokohoPrefsStore.settings(app)
                val sinceMs = prefs.getLong(KEY_LAST_AIRCRAFT_DELTA_MS, 0L).coerceAtLeast(0L)
                val resp = executePublicOrEnvelopedGet(app, "/v1/aircraft/delta?since_ms=$sinceMs")
                if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
                    val (count, maxTs) = parseAndApplyAircraftDeltaJson(resp.body)
                    val nextSince = if (maxTs > sinceMs) maxTs else System.currentTimeMillis()
                    prefs.edit { putLong(KEY_LAST_AIRCRAFT_DELTA_MS, nextSince) }
                    count
                } else {
                    0
                }
            }.getOrDefault(0)
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) { onComplete(appliedCount) }
            }
        }
    }

    private const val DRONE_RID_CATALOG_SYNC_INTERVAL_MS = 6L * 3_600_000L

    /**
     * Synchronizes FAA Remote ID Declaration of Compliance catalog updates from Hub
     * (`GET /v1/drone/rid/catalog`) using `If-None-Match` ETag revalidation and merges
     * any new or updated entries into [FaaRidCatalog].
     */
    fun syncDroneRidCatalog(
        context: Context,
        force: Boolean = false,
        onComplete: ((Int) -> Unit)? = null
    ) {
        val app = context.applicationContext ?: context
        scope.launch {
            val mergedCount = syncDroneRidCatalogBlocking(app, force = force)
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) { onComplete(mergedCount) }
            }
        }
    }

    internal fun syncDroneRidCatalogBlocking(
        context: Context,
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val app = context.applicationContext ?: context
        FaaRidCatalog.ensureLoaded(app)
        val lastSynced = FaaRidCatalog.lastSyncedAtMs(app)
        if (!force && lastSynced > 0L && (nowMs - lastSynced) in 0L until DRONE_RID_CATALOG_SYNC_INTERVAL_MS) {
            return 0
        }
        return runCatching {
            val savedEtag = FaaRidCatalog.savedEtag(app)
            val headers = if (!savedEtag.isNullOrBlank()) {
                mapOf("If-None-Match" to savedEtag)
            } else {
                emptyMap()
            }
            val resp = executePublicOrEnvelopedGet(app, "/v1/drone/rid/catalog", extraHeaders = headers)
                ?: return@runCatching 0
            when {
                resp.code == 304 -> {
                    FaaRidCatalog.markSyncNotModified(app, etag = resp.etag ?: savedEtag, nowMs = nowMs)
                    0
                }
                resp.code in 200..299 && !resp.body.isNullOrBlank() -> {
                    FaaRidCatalog.mergeCatalogJson(app, resp.body, etag = resp.etag, nowMs = nowMs)
                }
                else -> 0
            }
        }.getOrDefault(0)
    }

    internal fun ingestClutterResponseBody(body: String): Pair<Boolean, Long> {
        if (body.isBlank()) return false to 0L
        return runCatching {
            val trimmed = body.trim()
            if (trimmed.startsWith("{")) {
                val obj = org.json.JSONObject(trimmed)
                val epoch = obj.optLong("epoch_id", obj.optLong("latest_epoch", 0L))
                val b64 = obj.optString(
                    "clutter_b64",
                    obj.optString("data_b64", obj.optString("bytes_b64", ""))
                ).trim()
                if (b64.isEmpty()) return@runCatching false to epoch
                val bytes = java.util.Base64.getDecoder().decode(b64)
                KokohoGraphBridge.loadClutterBin(bytes) to epoch
            } else {
                val bytes = java.util.Base64.getDecoder().decode(trimmed)
                KokohoGraphBridge.loadClutterBin(bytes) to 0L
            }
        }.getOrDefault(false to 0L)
    }

    fun syncClutter(context: Context, onComplete: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext ?: context
        scope.launch {
            KokohoGraphBridge.ensureClutterSeedLoaded(app)
            val ok = runCatching {
                val prefs = KokohoPrefsStore.settings(app)
                val sinceEpoch = prefs.getLong(KEY_LAST_CLUTTER_EPOCH, 0L).coerceAtLeast(0L)
                val sectors = resolveCoarseSectorLocation(app)?.let { loc ->
                    KokohoGraphBridge.hexRes5DiskCsv(loc.latitude, loc.longitude, 25_000.0)
                }.orEmpty()
                val encSectors = java.net.URLEncoder.encode(sectors, "UTF-8")
                val resp = executePublicOrEnvelopedGet(
                    app,
                    "/v1/clutter?sectors=$encSectors&since_epoch=$sinceEpoch"
                )
                if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
                    val (loaded, nextEpoch) = ingestClutterResponseBody(resp.body)
                    val stampEpoch = if (nextEpoch > sinceEpoch) nextEpoch else (System.currentTimeMillis() / 10_000L)
                    prefs.edit { putLong(KEY_LAST_CLUTTER_EPOCH, stampEpoch) }
                    loaded
                } else {
                    false
                }
            }.getOrDefault(false)
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) { onComplete(ok) }
            }
        }
    }

    @Synchronized
    fun start(context: Context) {
        val app = context.applicationContext
        if (!KokohoSignatures.isAuxnetEnabled(app)) {
            stop(app)
            statusLabel = "offline-first"
            return
        }
        if (isBlockedExternalHubInRobolectric(hubUrl(app))) {
            stop(app)
            statusLabel = "offline-first"
            return
        }
        if (streamJob?.isActive == true) return
        schedulePeriodicCheckin(app)
        flushPendingBugReports(app)
        streamJob = scope.launch {
            checkinNow(app)
            var lastTrendsRefreshAt = System.currentTimeMillis()
            while (isActive) {
                try {
                    val enrolled = DeviceTrustManager.isEnrolled(app)
                    val capStandard = enrolled && DeviceTrustManager.shouldCapScopeToStandard(app)
                    val nowLoop = System.currentTimeMillis()
                    if (nowLoop - lastTrendsRefreshAt >= PERIODIC_TRENDS_INTERACTIVE_INTERVAL_MS) {
                        C123ModelPackManager.syncAsync(app)
                        if (isScreenInteractive(app)) {
                            lastTrendsRefreshAt = nowLoop
                            syncHistoricalEntities(app)
                            syncFacetAuthority(app)
                            if (enrolled) {
                                syncWitnessReports(app)
                            }
                        } else {
                            trendsDeferredWhileScreenOff = true
                        }
                    }
                    val base = hubUrl(app)
                    val url = URL("$base${buildStreamRequestPath(app)}")
                    var streamTag: DeviceTrustManager.SignedRequestTag? = null
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10_000
                        readTimeout = SSE_READ_TIMEOUT_MS
                        setRequestProperty("Accept", "text/event-stream")
                        setRequestProperty("Connection", "keep-alive")
                        if (capStandard) {
                            setRequestProperty(DeviceTrustManager.HEADER_SCOPE_CAP, DeviceTrustManager.SCOPE_STANDARD)
                        }
                        if (lastSeq > 0) setRequestProperty("Last-Event-ID", lastSeq.toString())
                        if (enrolled) {
                            streamTag = DeviceTrustManager.attachSignedHeadersWithTag(app, this)
                        }
                    }
                    var keepAliveReusable = false
                    try {
                        val code = conn.responseCode
                        if (code in 200..299) {
                            statusLabel = if (enrolled) "connected" else "connected (public)"
                            lastCheckinMs = System.currentTimeMillis()
                            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.refreshShareState(app, sseStatusOverride = statusLabel)
                            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                                var currentId = lastSeq
                                var currentEvent = ""
                                var line: String?
                                while (reader.readLine().also { line = it } != null) {
                                    val l = line ?: break
                                    when {
                                        l.isEmpty() -> {
                                            currentEvent = ""
                                        }
                                        l.startsWith("id:") -> {
                                            l.removePrefix("id:").trim().toLongOrNull()?.let { currentId = it }
                                        }
                                        l.startsWith("event:") -> {
                                            currentEvent = l.removePrefix("event:").trim()
                                        }
                                        l.startsWith("data:") -> {
                                            val data = l.removePrefix("data:").trim()
                                            handleSseFrame(app, currentEvent, data, currentId)
                                        }
                                    }
                                }
                            }
                            keepAliveReusable = true
                        } else {
                            val seatHdr = conn.getHeaderField("x-kokoho-seat-status")
                            val err = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()
                            DeviceTrustManager.inspectResponseForRevocationIfCurrent(
                                context = app,
                                httpCode = code,
                                seatStatusHeader = seatHdr,
                                errorBody = err,
                                expectedEpoch = streamTag?.epoch,
                                expectedSeatId = streamTag?.seatId
                            )
                            statusLabel = "HTTP $code"
                            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.refreshShareState(app, sseStatusOverride = statusLabel)
                            delay(5_000L)
                        }
                    } finally {
                        if (!keepAliveReusable) {
                            conn.disconnect()
                        }
                    }
                } catch (_: Exception) {
                    statusLabel = "reconnecting"
                    org.tucsoncommunity.kokoho.runtime.KokohoRuntime.refreshShareState(app, sseStatusOverride = statusLabel)
                    delay(5_000L)
                }
            }
        }
    }

    /**
     * Parses a single `/v1/stream` SSE data frame (`panic_alert`, `entity_disconfirmed`,
     * or live [RemoteThreatObject]) and pushes immediately into [org.tucsoncommunity.kokoho.runtime.KokohoRuntime].
     */
    internal fun handleSseFrame(
        context: Context?,
        eventName: String,
        data: String,
        eventId: Long = 0L
    ): Boolean {
        if (data.isBlank()) return false
        return runCatching {
            when (eventName.trim().lowercase(java.util.Locale.US)) {
                "panic_alert" -> {
                    val panic = gson.fromJson(data, RemotePanicAlert::class.java)
                    if (panic != null && panic.panicId.isNotBlank()) {
                        latestActivePanics = if (
                            panic.status.equals("ALL_CLEAR", ignoreCase = true) ||
                            panic.status.equals("CLEARED", ignoreCase = true) ||
                            panic.status.equals("EXPIRED", ignoreCase = true)
                        ) {
                            latestActivePanics.filterNot { it.panicId == panic.panicId }
                        } else {
                            latestActivePanics.filterNot { it.panicId == panic.panicId } + panic
                        }
                        if (eventId > lastSeq) lastSeq = eventId
                        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishPanicUpdate(panic, context)
                        maybeTriggerTrendsOnInboundPush(context)
                        true
                    } else {
                        false
                    }
                }
                "entity_disconfirmed" -> {
                    val obj = com.google.gson.JsonParser.parseString(data).asJsonObject
                    val uid = obj.get("entity_uuid")?.asString
                        ?: obj.get("uuid")?.asString
                        ?: ""
                    if (uid.isNotBlank()) {
                        objects.remove(KokohoSignatures.normalizeEntityId(uid))
                        objects.remove(uid)
                        KokohoPostureEngine.evictDisconfirmedUuids(context, listOf(uid))
                        if (eventId > lastSeq) lastSeq = eventId
                        context?.let { KokohoPostureEngine.requestEvaluationAsync(it, urgent = true) }
                        true
                    } else {
                        false
                    }
                }
                else -> {
                    val parsedObj = gson.fromJson(data, RemoteThreatObject::class.java)
                    if (parsedObj != null && parsedObj.uuid.isNotBlank()) {
                        val obj = normalizeRemoteThreatObject(parsedObj)
                        objects[obj.uuid] = obj
                        if (obj.threatLevel in 1..5) {
                            entityThreatLevelByUuid[obj.uuid] = obj.threatLevel
                        }
                        if (eventId > lastSeq) lastSeq = eventId
                        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishSseThreatObject(obj, context)
                        if (obj.threatLevel >= 3) {
                            maybeTriggerTrendsOnInboundPush(context)
                        }
                        true
                    } else {
                        false
                    }
                }
            }
        }.getOrDefault(false)
    }

    private fun maybeTriggerTrendsOnInboundPush(context: Context?) {
        val ctx = context?.applicationContext ?: context ?: return
        if (!KokohoSignatures.isAuxnetEnabled(ctx)) return
        val now = System.currentTimeMillis()
        if (now - lastSseTriggeredTrendsAtMs < SSE_TRIGGERED_TRENDS_COOLDOWN_MS) return
        lastSseTriggeredTrendsAtMs = now
        syncHistoricalEntities(ctx, triggeredByInboundPush = true)
    }

    @Synchronized
    fun stop(context: Context) {
        streamJob?.cancel()
        streamJob = null
        statusLabel = "stopped"
        cancelPeriodicCheckin(context.applicationContext)
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.refreshShareState(
            context.applicationContext ?: context,
            sseStatusOverride = statusLabel
        )
    }

    /** Executes an immediate Auxnet check-in (`POST /v1/checkin?since=<lastSeq>`) over ECDH AEAD envelope. */
    fun checkinNow(context: Context) {
        val app = context.applicationContext ?: context
        if (!KokohoSignatures.isAuxnetEnabled(app)) {
            statusLabel = "offline-first"
            return
        }
        scope.launch {
            val enrolled = DeviceTrustManager.isEnrolled(app)
            runCatching {
                val resp = if (enrolled) {
                    DeviceTrustManager.executeEnvelopedPost(app, buildCheckinRequestPath(app), "{}")
                } else {
                    executePublicOrEnvelopedGet(app, buildStateRequestPath(app))
                }
                if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
                    val snap = gson.fromJson(resp.body, StateSnapshot::class.java)
                    if (snap != null) {
                        applyStateSnapshot(app, snap)
                        val syncedNow = System.currentTimeMillis()
                        lastCheckinMs = syncedNow
                        lastHubFlightSyncAtMs = syncedNow
                        statusLabel = if (enrolled) "live (seq ${snap.seq})" else "live (public seq ${snap.seq})"
                    }
                }
            }
            // C123 model pack manifest check is tiny (~200 bytes) and self-throttled to 15 min: run even when screen is off.
            C123ModelPackManager.syncAsync(app)
            syncFacetAuthority(app)
            val interactive = isScreenInteractive(app)
            if (enrolled) {
                if (interactive) {
                    PriorityVault.syncAllAsync(app)
                    KokohoGraphBridge.ensureClutterSeedLoaded(app)
                    syncAircraftDelta(app)
                    syncDroneRidCatalog(app)
                    syncClutter(app)
                    syncHistoricalEntities(app)
                    syncWitnessReports(app)
                } else {
                    trendsDeferredWhileScreenOff = true
                }
            } else {
                // Unseated users still receive live panics even when screen-off; heavy history downloads wait for screen-on.
                if (interactive) {
                    PriorityVault.syncP1PlatesAsync(app)
                    KokohoGraphBridge.ensureClutterSeedLoaded(app)
                    syncAircraftDelta(app)
                    syncDroneRidCatalog(app)
                    syncClutter(app)
                    syncHistoricalEntities(app)
                } else {
                    trendsDeferredWhileScreenOff = true
                }
                refreshActivePanicsAsync(app)
            }
        }
    }

    /** Fetches current state snapshot (`GET /v1/state`), using ECDH AEAD envelope when enrolled or public HTTPS otherwise. */
    fun fetchStateSnapshot(context: Context, onComplete: ((StateSnapshot?) -> Unit)? = null) {
        val app = context.applicationContext ?: context
        scope.launch {
            val parsed = runCatching {
                val resp = executePublicOrEnvelopedGet(app, buildStateRequestPath(app))
                if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
                    gson.fromJson(resp.body, StateSnapshot::class.java)?.also { snap ->
                        applyStateSnapshot(app, snap)
                        lastHubFlightSyncAtMs = System.currentTimeMillis()
                    }
                } else null
            }.getOrNull()
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) { onComplete(parsed) }
            }
        }
    }

    /** Fetches dynamic RF/OUI signature catalog (`GET /v1/signatures`) over ECDH AEAD envelope. */
    fun syncSignatures(context: Context, onComplete: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext ?: context
        scope.launch {
            val ok = runCatching {
                val resp = DeviceTrustManager.executeEnvelopedGet(app, "/v1/signatures")
                if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
                    KokohoSignatures.applyRemoteSignaturesJson(resp.body)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) { onComplete(ok) }
            }
        }
    }

    private fun resolveCoarseSectorLocation(context: Context): android.location.Location? {
        val now = System.currentTimeMillis()
        org.tucsoncommunity.kokoho.ui.MapGps.best(
            listOf(
                org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix
            ),
            now
        )?.let { return it }
        val lm = runCatching {
            context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
        }.getOrNull() ?: return null
        val providers = runCatching { lm.getProviders(true) }.getOrNull().orEmpty().ifEmpty {
            listOf(
                android.location.LocationManager.GPS_PROVIDER,
                android.location.LocationManager.NETWORK_PROVIDER
            )
        }
        return providers.mapNotNull { p ->
            runCatching {
                @Suppress("MissingPermission")
                lm.getLastKnownLocation(p)
            }.getOrNull()
        }.maxByOrNull { it.time }
    }

    private const val COLD_START_TRENDS_WINDOW_MS = 24L * 3_600_000L
    private const val MIN_ACTIVE_TRENDS_WINDOW_MS = 3L * 3_600_000L

    /**
     * Maps the active [KokohoSignatures.MapTimeWindow] 1:1 to `/app`'s `/v1/trends` window:
     * `ALL_TIME` -> `0L` (`since_ms=0`), otherwise `max(3h, windowMs)`.
     */
    internal fun activeMapTrendsWindowMs(context: Context): Long {
        val win = KokohoSignatures.getMapTimeWindow(context)
        return if (win == KokohoSignatures.MapTimeWindow.ALL_TIME) 0L else maxOf(MIN_ACTIVE_TRENDS_WINDOW_MS, win.windowMs)
    }

    internal fun minThreatForCurrentCaution(context: Context): Int {
        return when (org.tucsoncommunity.kokoho.util.Prefs.flightCautionLevel(context)) {
            org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID -> 2
            org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.ATTENTIVE,
            org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.CASUAL -> 3
        }
    }

    internal fun buildStreamRequestPath(context: Context): String {
        val minThreat = minThreatForCurrentCaution(context)
        val milQuery = if (KokohoSignatures.isMapMilitaryEnabled(context)) "&include_military=1" else ""
        return "/v1/stream?since=$lastSeq&wait_ms=20000&min_threat=$minThreat$milQuery"
    }

    internal fun buildCheckinRequestPath(context: Context): String {
        val minThreat = minThreatForCurrentCaution(context)
        val milQuery = if (KokohoSignatures.isMapMilitaryEnabled(context)) "&include_military=1" else ""
        return "/v1/checkin?since=$lastSeq&min_threat=$minThreat$milQuery"
    }

    internal fun buildStateRequestPath(context: Context): String {
        val minThreat = minThreatForCurrentCaution(context)
        val milQuery = if (KokohoSignatures.isMapMilitaryEnabled(context)) "&include_military=1" else ""
        return "/v1/state?min_threat=$minThreat$milQuery"
    }

    @Volatile private var inFlightCatalogReconcileScopeRev: String = ""

    internal fun effectiveTrendsScopeTag(context: Context): String {
        val app = context.applicationContext ?: context
        if (!DeviceTrustManager.isEnrolled(app)) return "public"
        if (DeviceTrustManager.hasElevatedRole(app) && !DeviceTrustManager.shouldCapScopeToStandard(app)) {
            return "elevated"
        }
        return "standard"
    }

    internal fun catalogRevisionMetaKey(scopeTag: String): String =
        "hub_full_catalog_revision_${scopeTag.lowercase(java.util.Locale.US)}"

    internal fun readCatalogRevision(context: Context, scopeTag: String = effectiveTrendsScopeTag(context)): Long =
        KokohoDatabaseV2.readMeta(context, catalogRevisionMetaKey(scopeTag))?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

    internal fun writeCatalogRevision(
        context: Context,
        revision: Long,
        nowMs: Long = System.currentTimeMillis(),
        scopeTag: String = effectiveTrendsScopeTag(context)
    ) {
        if (revision <= 0L) return
        KokohoDatabaseV2.writeMeta(context, catalogRevisionMetaKey(scopeTag), revision.toString(), nowMs)
    }

    private fun triggerFullCatalogReconcileIfNeeded(
        context: Context,
        serverRevision: Long,
        scopeTag: String = effectiveTrendsScopeTag(context)
    ) {
        if (serverRevision <= 0L) return
        if (!isScreenInteractive(context)) {
            trendsDeferredWhileScreenOff = true
            return
        }
        val prevRev = readCatalogRevision(context, scopeTag)
        val token = "$scopeTag:$serverRevision"
        if (serverRevision <= prevRev || inFlightCatalogReconcileScopeRev == token) return
        inFlightCatalogReconcileScopeRev = token
        if (DeviceTrustManager.isEnrolled(context)) {
            PriorityVault.syncAllAsync(context)
        }
        syncHistoricalEntities(context, explicitWindowMs = 0L)
    }

    fun reviewFacilityLocation(
        context: Context,
        locationId: String,
        status: String,
        lat: Double? = null,
        lon: Double? = null,
        title: String? = null,
        address: String? = null,
        description: String? = null,
        onResult: (Boolean, String) -> Unit
    ) {
        val app = context.applicationContext ?: context
        val cleanId = locationId.trim()
        val cleanStatus = status.trim().uppercase(java.util.Locale.US)
        if (cleanId.isEmpty()) {
            onResult(false, "Missing location ID")
            return
        }
        scope.launch {
            val encodedId = runCatching { java.net.URLEncoder.encode(cleanId, "UTF-8") }.getOrDefault(cleanId)
            val payload = LinkedHashMap<String, Any>()
            payload["status"] = cleanStatus
            if (lat != null && lon != null && lat.isFinite() && lon.isFinite()) {
                payload["lat"] = lat
                payload["lon"] = lon
            }
            title?.trim()?.takeIf { it.isNotEmpty() }?.let { payload["title"] = it }
            address?.trim()?.takeIf { it.isNotEmpty() }?.let { payload["address"] = it }
            description?.trim()?.takeIf { it.isNotEmpty() }?.let { payload["description"] = it }
            val bodyJson = gson.toJson(payload)
            val resp = runCatching {
                executePublicOrEnvelopedPost(app, "/v1/hub/location/$encodedId/review", bodyJson)
            }.getOrNull()
            val ok = resp != null && resp.code in 200..299
            if (ok) {
                PriorityVault.syncAllAsync(app)
            }
            val msg = when {
                ok -> if (cleanStatus == "CONFIRMED") "Facility confirmed." else "Suspected facility dismissed."
                resp?.code == 403 -> "Intelligence role with VPN egress outside Tucson required."
                resp != null -> "Review failed (HTTP ${resp.code})."
                else -> "Could not reach Hub."
            }
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onResult(ok, msg)
            }
        }
    }

    internal fun trendsCursorMetaKey(
        minThreat: Int,
        includeMilitary: Boolean,
        scopeTag: String = "standard"
    ): String =
        "trends_cursor_ms_${minThreat}_${if (includeMilitary) 1 else 0}_${scopeTag.lowercase(java.util.Locale.US)}"

    internal fun readTrendsCursorMs(
        context: Context,
        minThreat: Int,
        includeMilitary: Boolean,
        scopeTag: String = effectiveTrendsScopeTag(context)
    ): Long? =
        KokohoDatabaseV2.readMeta(context, trendsCursorMetaKey(minThreat, includeMilitary, scopeTag))
            ?.toLongOrNull()
            ?.takeIf { it > 0L }

    internal fun writeTrendsCursorMs(
        context: Context,
        minThreat: Int,
        includeMilitary: Boolean,
        cursorMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        scopeTag: String = effectiveTrendsScopeTag(context)
    ) {
        if (cursorMs <= 0L) return
        KokohoDatabaseV2.writeMeta(context, trendsCursorMetaKey(minThreat, includeMilitary, scopeTag), cursorMs.toString(), nowMs)
    }

    internal fun buildTrendsRequestPath(
        context: Context,
        @Suppress("UNUSED_PARAMETER") locOverride: android.location.Location? = null,
        explicitWindowMs: Long? = null,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val includeMilitary = KokohoSignatures.isMapMilitaryEnabled(context)
        val minThreat = minThreatForCurrentCaution(context)
        val sinceMs = when {
            explicitWindowMs == 0L -> 0L
            explicitWindowMs != null && explicitWindowMs > 0L -> (nowMs - explicitWindowMs).coerceAtLeast(0L)
            else -> readTrendsCursorMs(context, minThreat, includeMilitary)
                ?: (nowMs - COLD_START_TRENDS_WINDOW_MS).coerceAtLeast(0L)
        }
        val milParam = if (includeMilitary) "&include_military=1" else ""
        return "/v1/trends?since_ms=$sinceMs&limit=2500&min_threat=$minThreat$milParam"
    }

    internal fun applyTrendsSnapshotJsonForTest(
        context: Context,
        body: String,
        nowMs: Long = System.currentTimeMillis(),
        explicitWindowMs: Long? = null
    ) {
        val includeMilitary = KokohoSignatures.isMapMilitaryEnabled(context)
        val minThreat = minThreatForCurrentCaution(context)
        applyTrendsSnapshotBody(context, body, nowMs, minThreat, includeMilitary, explicitWindowMs)
    }

    /** Synchronizes persisted derived entities from `/v1/trends` using persisted incremental cursor (or explicit active map window). */
    fun syncHistoricalEntities(
        context: Context,
        explicitWindowMs: Long? = null,
        triggeredByInboundPush: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        val app = context.applicationContext ?: context
        if (!KokohoSignatures.isAuxnetEnabled(app)) {
            onComplete?.invoke()
            return
        }
        if (!shouldFetchTrendsHistory(
                screenInteractive = isScreenInteractive(app),
                explicitWindowMs = explicitWindowMs,
                triggeredByInboundPush = triggeredByInboundPush
            )
        ) {
            trendsDeferredWhileScreenOff = true
            onComplete?.invoke()
            return
        }
        trendsDeferredWhileScreenOff = false
        scope.launch {
            runCatching {
                val nowStartMs = System.currentTimeMillis()
                val includeMilitary = KokohoSignatures.isMapMilitaryEnabled(app)
                val minThreat = minThreatForCurrentCaution(app)
                val trendsPath = buildTrendsRequestPath(app, explicitWindowMs = explicitWindowMs, nowMs = nowStartMs)
                val envResp = executePublicOrEnvelopedGet(app, trendsPath)
                if (envResp != null && envResp.code in 200..299 && !envResp.body.isNullOrBlank()) {
                    val syncedAtMs = System.currentTimeMillis()
                    lastHubFlightSyncAtMs = syncedAtMs
                    applyTrendsSnapshotBody(app, envResp.body, syncedAtMs, minThreat, includeMilitary, explicitWindowMs)
                }
                syncFacetAuthority(app)
            }
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onComplete.invoke()
                }
            }
        }
    }

    internal fun applyTrendsSnapshotBody(
        app: Context,
        body: String,
        nowMs: Long,
        minThreat: Int,
        includeMilitary: Boolean,
        explicitWindowMs: Long?
    ) {
        val snap = gson.fromJson(body, TrendsSnapshot::class.java)
        val milAllowed = KokohoSignatures.isMapMilitaryEnabled(app)
        if (snap != null) {
            val prevCursor = readTrendsCursorMs(app, minThreat, includeMilitary) ?: 0L
            val maxEntityTs = snap.entities.maxOfOrNull { it.lastSeenMs } ?: 0L
            val candidateCursor = maxOf(snap.serverTimeMs, maxEntityTs, nowMs)
            if (candidateCursor > prevCursor && (explicitWindowMs == null || prevCursor == 0L || candidateCursor > prevCursor)) {
                writeTrendsCursorMs(app, minThreat, includeMilitary, candidateCursor, nowMs)
            }
            val incomingTracks = snap.tracks.filterNot { tr ->
                !milAllowed && KokohoSignatures.isMilitaryOrPmcLabelOrCategory(tr.category, tr.label)
            }
            if (explicitWindowMs != null) {
                // Authoritative full-window response for the active (minThreat, includeMilitary, window):
                // replace cleanly so switching Caution Level or Military immediately drops lower-tier tracks.
                latestTrendsTracks = incomingTracks
            } else {
                // Incremental delta response: merge new/updated tracks without wiping cached window tracks.
                val merged = LinkedHashMap<String, RemoteFlightTrack>()
                for (t in incomingTracks) {
                    val k = t.trackUuid.ifBlank { "${t.entityUuid}:${t.startedAtMs}" }
                    merged[k] = t
                }
                for (t in latestTrendsTracks) {
                    if (!milAllowed && KokohoSignatures.isMilitaryOrPmcLabelOrCategory(t.category, t.label)) continue
                    val k = t.trackUuid.ifBlank { "${t.entityUuid}:${t.startedAtMs}" }
                    merged.putIfAbsent(k, t)
                }
                latestTrendsTracks = merged.values.toList()
            }
            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishHubFlights(latestTrendsTracks, app)
            val incomingHeatmap = if (milAllowed) {
                snap.heatmapCells
            } else {
                snap.heatmapCells.filterNot { KokohoAgency.fromCode(it.category) == KokohoAgency.MILITARY }
            }
            latestHeatmapCells = if (explicitWindowMs != null || incomingHeatmap.isNotEmpty()) {
                incomingHeatmap
            } else if (milAllowed) {
                latestHeatmapCells
            } else {
                latestHeatmapCells.filterNot { KokohoAgency.fromCode(it.category) == KokohoAgency.MILITARY }
            }
            if (snap.checkpoints.isNotEmpty()) {
                val cps = if (milAllowed) snap.checkpoints else snap.checkpoints.filterNot {
                    KokohoSignatures.isMilitaryOrPmcLabelOrCategory(it.resolvedAgencyCode, it.resolvedTitle)
                }
                ingestEpochCheckpoints(app, cps)
            }
            if (snap.learnedMacs.isNotEmpty() || snap.macBlocks.isNotEmpty()) {
                KokohoSignatures.mergeRemoteMacIntel(
                    app,
                    snap.learnedMacs.map {
                        KokohoSignatures.LearnedMacIntel(
                            mac = it.mac,
                            ouiPrefix = it.ouiPrefix,
                            nicU24 = it.nicU24,
                            agencyId = it.inferredCategory,
                            label = it.inferredLabel,
                            reputationScore = it.reputationScore,
                            corroboratedHits = it.corroboratedHits,
                            totalHits = it.totalHits,
                            distinctDays = it.distinctDays,
                            distinctH3Res10 = it.distinctH3Res10,
                            associationPattern = it.associationPattern,
                            capabilities = it.capabilities,
                            ssidHint = it.ssidHint,
                            updatedAtMs = it.updatedAtMs
                        )
                    },
                    snap.macBlocks.map {
                        KokohoSignatures.LearnedMacBlock(
                            ouiPrefix = it.ouiPrefix,
                            startMac = it.startMac,
                            endMac = it.endMac,
                            minNicU24 = it.minNicU24,
                            maxNicU24 = it.maxNicU24,
                            agencyId = it.inferredCategory,
                            label = it.inferredLabel,
                            confirmedCount = it.confirmedCount,
                            confidenceBoost = it.confidenceBoost
                        )
                    }
                )
            }
        }
        val activeScopeTag = effectiveTrendsScopeTag(app)
        val prevCatalogRev = readCatalogRevision(app, activeScopeTag)
        val incomingCatalogRev = snap?.catalogRevision ?: 0L
        val catalogRevAdvanced = incomingCatalogRev > 0L && incomingCatalogRev > prevCatalogRev
        val ledgerHydrated = ArrayList<EvaluatedThreat>()
        val confirmedHubPropagations = ArrayList<Triple<String, List<String>, String>>()
        for (e in snap?.entities.orEmpty()) {
            if (e.entityUuid.isBlank()) continue
            val normPrimaryFacet = KokohoSignatures.canonicalFacetKey(e.primaryFacetKey)
            val normFacetsList = e.facets.map { KokohoSignatures.canonicalFacetKey(it) }.filter { it.isNotEmpty() }
            val isIntelOnly = e.visibilitySet.equals("INTELLIGENCE", ignoreCase = true)
            if (!milAllowed && KokohoSignatures.isMilitaryOrPmcLabelOrCategory(e.category, e.label)) {
                objects.remove(e.entityUuid)
                KokohoEntityLedger.remove(app, e.entityUuid)
                continue
            }
            // Single-source suppression authority: Hub `/v1/trends` + `reconsider-v3` owns entity
            // suppression. Never run duplicate client-side OUI/sighting-count blacklists on
            // Hub-authoritative entities (apply only explicit user toggles such as Military/Flock).
            if (KokohoSignatures.isFlockCamera(normPrimaryFacet, e.label)) continue
            if (KokohoSignatures.isAnomalousUnattributedAirRecord(
                    primaryKey = normPrimaryFacet,
                    category = e.category,
                    label = e.label,
                    facets = normFacetsList
                )
            ) {
                objects.remove(e.entityUuid)
                continue
            }
            val pkClean = normPrimaryFacet.trim().removePrefix("hw:mac:").removePrefix("OUI:").uppercase()
            val resolvedCategory = when {
                (pkClean.startsWith("00:30:44:74:") || pkClean.startsWith("06:30:44:74:")) &&
                    KokohoSignatures.inPimaTucsonRegion(e.estimatedLat, e.estimatedLon) -> "COUNTY_SHERIFF"
                pkClean.startsWith("00:30:44:22:8") &&
                    KokohoSignatures.inPimaTucsonRegion(e.estimatedLat, e.estimatedLon) -> "FIRE"
                else -> KokohoDatabaseV2.normalizeAgencyCodeV2(e.category)
            }
            val whatUp = e.whatCode?.trim()?.uppercase().orEmpty()
            val isDroneEntity = (
                resolvedCategory.equals("DRONE", ignoreCase = true) ||
                    whatUp == "DRONE" ||
                    normPrimaryFacet.startsWith("uas:", ignoreCase = true) ||
                    normFacetsList.any { it.startsWith("uas:", ignoreCase = true) }
                ) && whatUp != "UAS"
            val isAir = !isDroneEntity && (
                resolvedCategory.equals("DHS_AMO", ignoreCase = true) ||
                    whatUp == "AIRCRAFT" || whatUp == "HELICOPTER" || whatUp == "FIXED_WING" || whatUp == "UAS" ||
                    normPrimaryFacet.startsWith("ICAO:", ignoreCase = true) ||
                    normPrimaryFacet.startsWith("adsb:", ignoreCase = true)
                )
            val allNormFacets = (listOf(normPrimaryFacet) + normFacetsList).filter { it.isNotEmpty() }.distinct()
            if (e.entityUuid.isNotBlank()) {
                val normUuid = KokohoSignatures.normalizeEntityId(e.entityUuid)
                if (normPrimaryFacet.isNotBlank()) {
                    entityPrimaryFacetByUuid[e.entityUuid] = normPrimaryFacet
                    if (normUuid.isNotBlank()) entityPrimaryFacetByUuid[normUuid] = normPrimaryFacet
                }
                if (allNormFacets.isNotEmpty()) {
                    entityFacetsByUuid[e.entityUuid] = allNormFacets
                    if (normUuid.isNotBlank()) entityFacetsByUuid[normUuid] = allNormFacets
                }
                e.derivedCard?.normalized()?.let { dc ->
                    entityDerivedCardByUuid[e.entityUuid] = dc
                    if (normUuid.isNotBlank()) entityDerivedCardByUuid[normUuid] = dc
                }
                val normGallery = e.galleryPhotos?.filter { it.dedupKey().isNotEmpty() }.orEmpty()
                if (normGallery.isNotEmpty()) {
                    entityGalleryPhotosByUuid[e.entityUuid] = normGallery
                    if (normUuid.isNotBlank()) entityGalleryPhotosByUuid[normUuid] = normGallery
                }
                val normEpistemic = EpistemicBadgeFormatter.normalizeStatus(e.epistemicStatus)
                if (normEpistemic != null || e.suspicionWeight != null) {
                    val pair = normEpistemic to e.suspicionWeight
                    entityEpistemicByUuid[e.entityUuid] = pair
                    if (normUuid.isNotBlank()) entityEpistemicByUuid[normUuid] = pair
                }
                if (normEpistemic.equals("CONFIRMED", ignoreCase = true)) {
                    val confirmedHubAgency = KokohoWitnessStore.canonicalConfirmedAgencyCode(resolvedCategory)
                    if (confirmedHubAgency != null) {
                        val hubFacets = (allNormFacets + e.derivedCard?.constituentEmitterKeys.orEmpty())
                            .filter { it.isNotBlank() && !KokohoWitnessStore.isAmbientTpmsKey(it) }
                            .distinct()
                        val targetId = normUuid.ifBlank { e.entityUuid }
                        KokohoWitnessStore.recordConfirmedHardwareAgency(app, hubFacets, confirmedHubAgency, targetId)
                        confirmedHubPropagations += Triple(targetId, hubFacets, confirmedHubAgency)
                    }
                }
                val normMinUncert = e.minUncertaintyRadiusM
                    ?.takeIf { it.isFinite() && it > 0.0 }
                    ?.let { m -> if (e.uncertaintyRadiusM.isFinite() && e.uncertaintyRadiusM > 0.0) minOf(m, e.uncertaintyRadiusM) else m }
                val isSummaryWitness = allNormFacets.any { it.startsWith("witness:", ignoreCase = true) } ||
                    (normEpistemic.equals("CONFIRMED", ignoreCase = true) && allNormFacets.none { fk ->
                        val low = fk.lowercase()
                        low.startsWith("hw:") || low.startsWith("rf:") || low.startsWith("ble:") || low.startsWith("wifi:")
                    })
                val isSummaryFacility = e.whatCode.equals("FACILITY", ignoreCase = true) ||
                    e.derivedCard?.subjectKindHint.equals("FACILITY", ignoreCase = true)
                val summaryAgeMs = (nowMs - e.lastSeenMs).coerceAtLeast(0L)
                val normLiveDrift = if (isAir || isDroneEntity || isSummaryWitness || isSummaryFacility || summaryAgeMs > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS) {
                    null
                } else {
                    e.liveDriftRadiusM?.takeIf { it.isFinite() && it > 0.0 }
                }
                val summary = CachedTrendSummary(
                    entityUuid = normUuid.ifBlank { e.entityUuid },
                    primaryFacetKey = normPrimaryFacet,
                    category = resolvedCategory,
                    label = e.label,
                    whatCode = e.whatCode,
                    lastSeenMs = e.lastSeenMs,
                    estimatedLat = e.estimatedLat,
                    estimatedLon = e.estimatedLon,
                    uncertaintyRadiusM = e.uncertaintyRadiusM,
                    flightPhase = e.flightPhase,
                    altAglFt = e.altAglFt,
                    speedMps = e.speedMps,
                    behaviorSummary = e.behaviorSummary,
                    epistemicStatus = normEpistemic,
                    suspicionWeight = e.suspicionWeight,
                    displayTitle = e.displayTitle?.takeIf { it.isNotBlank() },
                    roleNoun = e.roleNoun?.takeIf { it.isNotBlank() },
                    epistemicTier = e.epistemicTier?.takeIf { it.isNotBlank() },
                    epistemicBadge = e.epistemicBadge?.takeIf { it.isNotBlank() },
                    minUncertaintyRadiusM = normMinUncert,
                    liveDriftRadiusM = normLiveDrift
                )
                entityTrendSummaryByUuid[e.entityUuid] = summary
                if (normUuid.isNotBlank()) entityTrendSummaryByUuid[normUuid] = summary
            }
            val trendSpatialRes = SpatialResolution.fromWire(e.spatialResolution)
            val trendThreatLevel = if (e.threatLevel in 1..5) e.threatLevel else 1
            if (e.entityUuid.isNotBlank() && e.threatLevel in 1..5) {
                entityThreatLevelByUuid[e.entityUuid] = trendThreatLevel
            }
            if (isAir) {
                val latestTrack = latestTrendsTracks
                    .filter { it.entityUuid.equals(e.entityUuid, ignoreCase = true) && it.points.isNotEmpty() }
                    .maxByOrNull { it.endedAtMs }
                val latestAirTs = maxOf(e.lastSeenMs, latestTrack?.endedAtMs ?: 0L)
                if (nowMs - latestAirTs > KokohoPostureEngine.LIVE_AIRCRAFT_HEAD_MAX_AGE_MS) continue
                val existingAir = objects[e.entityUuid]
                if (existingAir != null && existingAir.updatedAtMs >= latestAirTs - 5_000L) continue
                val latestTrackHead = latestTrack?.points?.lastOrNull()
                val airLat = latestTrackHead?.first ?: e.estimatedLat
                val airLon = latestTrackHead?.second ?: e.estimatedLon
                val facetAltFt = normFacetsList.firstNotNullOfOrNull { f ->
                    if (f.startsWith("air:alt_ft_msl:", ignoreCase = true)) {
                        f.substringAfterLast(':').trim().toIntOrNull()
                    } else null
                }
                val facetHdg = normFacetsList.firstNotNullOfOrNull { f ->
                    if (f.startsWith("air:hdg:", ignoreCase = true)) {
                        f.substringAfterLast(':').trim().toDoubleOrNull()
                    } else null
                }
                val evidenceList = allNormFacets.map { fk ->
                    RemoteEvidence(
                        kind = "ADSB_AIR",
                        facetKey = fk,
                        detail = e.label.ifBlank { fk },
                        weight = 0.85,
                        lastSeenMs = latestAirTs
                    )
                }
                val confVal = when {
                    e.corroborationCount >= 3 || e.sightingCount >= 3 -> 0.92
                    e.corroborationCount == 2 || e.sightingCount == 2 -> 0.78
                    else -> 0.62
                }
                val trendCombGrid = e.isCombGrid ?: if (
                    allNormFacets.any {
                        it.equals("ALERT:COMB_GRID_SURVEY", ignoreCase = true) ||
                            it.equals("air:comb_grid", ignoreCase = true)
                    }
                ) true else null
                val trendOrbitActive = e.orbitActive ?: if (
                    allNormFacets.any { it.equals("ALERT:TIGHT_ORBIT", ignoreCase = true) }
                ) true else null
                val facetAltAglFt = normFacetsList.firstNotNullOfOrNull { f ->
                    if (f.startsWith("air:alt_ft_agl:", ignoreCase = true)) {
                        f.substringAfterLast(':').trim().toDoubleOrNull()
                    } else null
                }
                val facetFlightPhase = normFacetsList.firstNotNullOfOrNull { f ->
                    if (f.startsWith("air:flight_phase:", ignoreCase = true)) {
                        f.substringAfterLast(':').trim().uppercase().takeIf { it.isNotEmpty() }
                    } else null
                }
                val trendFlightPhase = e.flightPhase?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
                    ?: latestTrack?.flightPhase?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
                    ?: facetFlightPhase
                val trendAltAglFt = e.altAglFt ?: latestTrack?.altAglFt ?: facetAltAglFt
                val trendBehavior = e.behaviorSummary?.takeIf { it.isNotBlank() }
                    ?: latestTrack?.behaviorSummary?.takeIf { it.isNotBlank() }
                    ?: trendFlightPhase?.let { phase ->
                        when (phase) {
                            "HOVERING" -> "Hovering overhead"
                            "ORBITING" -> "Orbiting overhead"
                            "COMB_GRID" -> "Comb/grid survey"
                            "LOW_PASS" -> "Low-altitude pass"
                            "GROUNDED" -> "On ground"
                            else -> "In transit"
                        }
                    }
                val trendHeadingDeg = e.headingDeg ?: facetHdg
                val trendSpeedMps = e.speedMps ?: latestTrack?.avgVelocityMps?.takeIf { it > 0.5 }
                objects[e.entityUuid] = RemoteThreatObject(
                    uuid = e.entityUuid,
                    trackUuid = latestTrack?.trackUuid?.ifBlank { e.entityUuid } ?: e.entityUuid,
                    updatedAtMs = latestAirTs,
                    confidence = RemoteConfidence(
                        overall = confVal,
                        classification = confVal,
                        spatial = confVal,
                        temporalFreshness = 1.0
                    ),
                    location = RemoteLocation(
                        lat = airLat,
                        lon = airLon,
                        uncertaintyRadiusM = e.uncertaintyRadiusM,
                        bearingDeg = trendHeadingDeg,
                        velocityMps = trendSpeedMps,
                        altitudeFt = facetAltFt,
                        altitudeFtAgl = trendAltAglFt?.toInt(),
                        propagationClass = "AIRBORNE"
                    ),
                    classification = RemoteClassification(
                        masterGroup = if (resolvedCategory.startsWith("DHS")) "DHS" else "OTHER",
                        category = resolvedCategory,
                        label = e.label,
                        recurrenceSummary = e.label,
                        evidenceSources = evidenceList
                    ),
                    sightingCount = e.sightingCount.coerceAtLeast(1),
                    corroborationCount = e.corroborationCount.coerceAtLeast(1),
                    externalObserverCount = e.externalObserverCount,
                    observerCount = e.observerCount,
                    derivedCard = e.derivedCard?.normalized(),
                    shouldPersistLedger = false,
                    whatCode = e.whatCode,
                    spatialResolution = trendSpatialRes,
                    threatLevel = trendThreatLevel,
                    orbitActive = trendOrbitActive,
                    orbitCenterLat = e.orbitCenterLat,
                    orbitCenterLon = e.orbitCenterLon,
                    headingDeg = trendHeadingDeg,
                    speedMps = trendSpeedMps,
                    isCombGrid = trendCombGrid,
                    flightPhase = trendFlightPhase,
                    altAglFt = trendAltAglFt,
                    behaviorSummary = trendBehavior,
                    epistemicStatus = EpistemicBadgeFormatter.normalizeStatus(e.epistemicStatus),
                    suspicionWeight = e.suspicionWeight,
                    galleryPhotos = e.galleryPhotos?.filter { it.dedupKey().isNotEmpty() }.orEmpty()
                )
                continue
            }
            val trendCanonKeys = KokohoPostureEngine.canonicalUnificationKeys(allNormFacets, normPrimaryFacet)
            val extObs = e.externalObserverCount
                ?: (if (e.observerCount != null && e.observerCount >= 2) e.observerCount - 1 else 0)
            val overlapsActiveLocal = KokohoPostureEngine.hasOverlappingActiveLocalEntity(
                canonKeys = trendCanonKeys,
                eventTsMs = e.lastSeenMs,
                windowMs = 15 * 60_000L
            )
            if (overlapsActiveLocal && extObs < 1) {
                // Self-echo for an active local entity with zero external observers: never spawn or persist a clone!
                objects.remove(e.entityUuid)
                continue
            }
            val existing = objects[e.entityUuid]
            val isStaleDroneTrend = isDroneEntity && (nowMs - e.lastSeenMs > KokohoPostureEngine.LIVE_AIRCRAFT_MAX_AGE_MS)
            val propClass = if (isDroneEntity) "AIRBORNE" else "GROUND_DIRECT"
            val facetAltFt = normFacetsList.firstNotNullOfOrNull { f ->
                if (f.startsWith("air:alt_ft_msl:", ignoreCase = true)) {
                    f.substringAfterLast(':').trim().toIntOrNull()
                } else null
            }
            val facetHdg = normFacetsList.firstNotNullOfOrNull { f ->
                if (f.startsWith("air:hdg:", ignoreCase = true)) {
                    f.substringAfterLast(':').trim().toDoubleOrNull()
                } else null
            }
            val evidenceList = allNormFacets.map { fk ->
                RemoteEvidence(
                    kind = "DERIVED_ENTITY",
                    facetKey = fk,
                    detail = e.label.ifBlank { fk },
                    weight = 0.85,
                    lastSeenMs = e.lastSeenMs
                )
            }
            val confVal = when {
                e.corroborationCount >= 3 || e.sightingCount >= 3 -> 0.92
                e.corroborationCount == 2 || e.sightingCount == 2 -> 0.78
                else -> 0.62
            }
            val trendMinUncertM = e.minUncertaintyRadiusM
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.let { m -> if (e.uncertaintyRadiusM.isFinite() && e.uncertaintyRadiusM > 0.0) minOf(m, e.uncertaintyRadiusM) else m }
            val trendNormEpistemic = EpistemicBadgeFormatter.normalizeStatus(e.epistemicStatus)
            val isTrendWitness = allNormFacets.any { it.startsWith("witness:", ignoreCase = true) } ||
                (trendNormEpistemic.equals("CONFIRMED", ignoreCase = true) && allNormFacets.none { fk ->
                    val low = fk.lowercase()
                    low.startsWith("hw:") || low.startsWith("rf:") || low.startsWith("ble:") || low.startsWith("wifi:")
                })
            val isTrendFacility = e.whatCode.equals("FACILITY", ignoreCase = true) ||
                e.derivedCard?.subjectKindHint.equals("FACILITY", ignoreCase = true)
            val trendAgeMs = (nowMs - e.lastSeenMs).coerceAtLeast(0L)
            val trendLiveDriftM = if (isDroneEntity || isTrendWitness || isTrendFacility || trendAgeMs > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS) {
                null
            } else {
                e.liveDriftRadiusM?.takeIf { it.isFinite() && it > 0.0 }
            }
            if (!isStaleDroneTrend && (existing == null || existing.updatedAtMs <= e.lastSeenMs)) {
                objects[e.entityUuid] = RemoteThreatObject(
                    uuid = e.entityUuid,
                    trackUuid = e.entityUuid,
                    updatedAtMs = e.lastSeenMs,
                    confidence = RemoteConfidence(
                        overall = confVal,
                        classification = confVal,
                        spatial = confVal,
                        temporalFreshness = 1.0
                    ),
                    location = RemoteLocation(
                        lat = e.estimatedLat,
                        lon = e.estimatedLon,
                        uncertaintyRadiusM = e.uncertaintyRadiusM,
                        minUncertaintyRadiusM = trendMinUncertM,
                        liveDriftRadiusM = trendLiveDriftM,
                        bearingDeg = facetHdg,
                        altitudeFt = facetAltFt,
                        propagationClass = propClass
                    ),
                    classification = RemoteClassification(
                        masterGroup = if (resolvedCategory.startsWith("DHS")) "DHS" else "OTHER",
                        category = resolvedCategory,
                        label = e.label,
                        recurrenceSummary = e.label,
                        evidenceSources = evidenceList
                    ),
                    sightingCount = e.sightingCount.coerceAtLeast(1),
                    corroborationCount = e.corroborationCount.coerceAtLeast(1),
                    externalObserverCount = e.externalObserverCount,
                    observerCount = e.observerCount,
                    derivedCard = e.derivedCard,
                    shouldPersistLedger = !isAir && !overlapsActiveLocal,
                    whatCode = e.whatCode,
                    spatialResolution = trendSpatialRes,
                    threatLevel = trendThreatLevel,
                    epistemicStatus = trendNormEpistemic,
                    suspicionWeight = e.suspicionWeight,
                    galleryPhotos = e.galleryPhotos?.filter { it.dedupKey().isNotEmpty() }.orEmpty(),
                    minUncertaintyRadiusM = trendMinUncertM,
                    liveDriftRadiusM = trendLiveDriftM
                )
            } else if (isStaleDroneTrend) {
                objects.remove(e.entityUuid)
            }
            if (!isAir && !overlapsActiveLocal) {
                val ag = KokohoAgency.fromCode(resolvedCategory)
                if (ag != null) {
                    val normTrendEpistemic = EpistemicBadgeFormatter.normalizeStatus(e.epistemicStatus)
                    val cInt = if (normTrendEpistemic.equals("CONFIRMED", ignoreCase = true)) {
                        100
                    } else {
                        (confVal * 100.0).toInt().coerceIn(50, 96)
                    }
                    val uncertM = kotlin.math.round(e.uncertaintyRadiusM).toInt().coerceAtLeast(15)
                    val badges = evidenceList.map {
                        EvidenceBadge(
                            kind = it.kind,
                            facetKey = it.facetKey,
                            detail = it.detail,
                            weight = it.weight,
                            lastSeenMs = it.lastSeenMs
                        )
                    }
                    val droneMeta = KokohoPostureEngine.extractDroneTelemetryFromFacets(badges.map { it.facetKey })
                    val isDroneRow = ag == KokohoAgency.DRONE || droneMeta.isDroneFacet
                    val isStandaloneOp = KokohoPostureEngine.isStandaloneDroneOperator(badges, normPrimaryFacet)
                    val effTrendRes = if (isStandaloneOp) SpatialResolution.PINPOINT else trendSpatialRes
                    val cleanTrendLabel = if (isDroneRow || isStandaloneOp) {
                        KokohoPostureEngine.sanitizeDroneOperatorSuffix(e.label)
                    } else {
                        e.label
                    }
                    ledgerHydrated += EvaluatedThreat(
                        uuid = e.entityUuid,
                        trackUuid = e.entityUuid,
                        agency = ag,
                        label = ag.friendlyLabel,
                        posture = PostureColor.YELLOW,
                        overallConfidence = cInt,
                        classificationConfidence = cInt,
                        spatialConfidence = cInt,
                        estimatedDistanceM = 9_999,
                        uncertaintyRadiusM = if (isStandaloneOp) 15 else uncertM,
                        bearingDeg = null,
                        closingVelocityMps = null,
                        recurrenceSummary = cleanTrendLabel,
                        evidenceSources = badges,
                        updatedAtMs = e.lastSeenMs,
                        lat = e.estimatedLat,
                        lon = e.estimatedLon,
                        isApproximatedPosition = effTrendRes != SpatialResolution.OBSERVER_RING,
                        isPinpointed = effTrendRes == SpatialResolution.PINPOINT,
                        aircraftTrackDeg = droneMeta.headingDeg,
                        isDrone = isDroneRow,
                        altitudeFtAgl = droneMeta.altFtAgl,
                        operatorLat = if (isStandaloneOp) (droneMeta.operatorLat ?: e.estimatedLat) else droneMeta.operatorLat,
                        operatorLon = if (isStandaloneOp) (droneMeta.operatorLon ?: e.estimatedLon) else droneMeta.operatorLon,
                        hardwareIdentifier = normPrimaryFacet.ifBlank { null },
                        sightingCount = maxOf(e.sightingCount, e.corroborationCount).coerceAtLeast(1),
                        capabilities = KokohoSignatures.inferCapabilitiesFromEvidence(
                            badges.map { it.facetKey },
                            badges.map { it.detail } + cleanTrendLabel
                        ),
                        whatCode = e.whatCode,
                        spatialResolution = effTrendRes,
                        threatLevel = trendThreatLevel,
                        isIntelligenceOnly = isIntelOnly,
                        epistemicStatus = EpistemicBadgeFormatter.normalizeStatus(e.epistemicStatus),
                        suspicionWeight = e.suspicionWeight,
                        minUncertaintyRadiusM = if (isStandaloneOp) null else trendMinUncertM?.let { kotlin.math.round(it).toInt().coerceIn(1, uncertM) },
                        liveDriftRadiusM = if (isStandaloneOp) null else trendLiveDriftM?.let { kotlin.math.round(it).toInt().coerceAtLeast(1) }
                    )
                }
            }
        }
        val isAuthoritativeFullWindow = explicitWindowMs != null
        if (isAuthoritativeFullWindow) {
            val windowStartMs = when {
                explicitWindowMs == 0L -> 0L
                explicitWindowMs > 0L -> (nowMs - explicitWindowMs).coerceAtLeast(0L)
                else -> 0L
            }
            val prunedUuids = KokohoEntityLedger.reconcileAuthoritativeHubWindow(
                context = app,
                authoritativeThreats = ledgerHydrated,
                windowStartMs = windowStartMs,
                nowMs = nowMs
            )
            for (u in prunedUuids) {
                objects.remove(u)
            }
            if (explicitWindowMs == 0L && incomingCatalogRev > 0L) {
                // Only advance persisted full-catalog revision for the active caller scope once
                // the complete `since_ms=0` authoritative reconciliation has finished updating &
                // pruning the ledger (so a STANDARD-capped session without VPN never blocks an
                // ELEVATED full reconcile when VPN turns back on).
                writeCatalogRevision(app, incomingCatalogRev, nowMs, activeScopeTag)
                if (inFlightCatalogReconcileScopeRev == "$activeScopeTag:$incomingCatalogRev") {
                    inFlightCatalogReconcileScopeRev = ""
                }
            }
        } else if (ledgerHydrated.isNotEmpty()) {
            KokohoEntityLedger.upsertBatch(app, ledgerHydrated, nowMs)
        }
        for ((entUuid, hubFacets, confirmedHubAgency) in confirmedHubPropagations) {
            KokohoDatabaseV2.propagateConfirmedAgency(app, entUuid, hubFacets, confirmedHubAgency)
        }
        // Mutate-Before-Notify law: emit sync completion AFTER `objects` and
        // `KokohoEntityLedger.reconcileAuthoritativeHubWindow` have converged so an open
        // Map tab immediately redraws updated coordinates, radii, and catalog revisions.
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishSyncCompleted(
            source = "trends",
            seq = lastSeq,
            completedAtMs = nowMs,
            context = app
        )
        if (catalogRevAdvanced && explicitWindowMs != 0L) {
            // A windowed or incremental response observed a newer Hub catalog_revision for this
            // caller scope: trigger a complete `since_ms=0` authoritative reconciliation so older
            // reclassified/fused/purged entities converge automatically.
            triggerFullCatalogReconcileIfNeeded(app, incomingCatalogRev, activeScopeTag)
        }
    }

    internal fun buildFlightsRequestPath(
        context: Context,
        target: String? = null,
        windowMs: Long? = null,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val params = ArrayList<String>(4)
        if (!target.isNullOrBlank()) {
            params += "target=" + java.net.URLEncoder.encode(target.trim(), "UTF-8")
        }
        when {
            windowMs == 0L -> params += "since_ms=0"
            windowMs != null && windowMs > 0L -> {
                val sinceMs = (nowMs - windowMs).coerceAtLeast(0L)
                params += "since_ms=$sinceMs"
            }
        }
        params += "min_threat=${minThreatForCurrentCaution(context)}"
        if (KokohoSignatures.isMapMilitaryEnabled(context)) {
            params += "include_military=1"
        }
        val q = if (params.isNotEmpty()) "?" + params.joinToString("&") else ""
        return "/v1/flights$q"
    }

    /** Fetches recent aircraft/drone flight tracks from `/v1/flights`. */
    fun fetchFlightTracks(
        context: Context,
        target: String? = null,
        windowMs: Long? = null,
        onResult: (List<RemoteFlightTrack>) -> Unit
    ) {
        val app = context.applicationContext ?: context
        scope.launch {
            val nowMs = System.currentTimeMillis()
            val tracks = runCatching {
                val milAllowed = KokohoSignatures.isMapMilitaryEnabled(app)
                val flightsPath = buildFlightsRequestPath(app, target, windowMs, nowMs)
                val envResp = executePublicOrEnvelopedGet(app, flightsPath)
                if (envResp != null && envResp.code in 200..299 && !envResp.body.isNullOrBlank()) {
                    lastHubFlightSyncAtMs = nowMs
                    val type = object : com.google.gson.reflect.TypeToken<List<RemoteFlightTrack>>() {}.type
                    val parsed = (gson.fromJson<List<RemoteFlightTrack>>(envResp.body, type) ?: emptyList()).filterNot { tr ->
                        !milAllowed && KokohoSignatures.isMilitaryOrPmcLabelOrCategory(tr.category, tr.label)
                    }
                    if (parsed.isNotEmpty()) {
                        val merged = LinkedHashMap<String, RemoteFlightTrack>()
                        for (t in parsed) {
                            val k = t.trackUuid.ifBlank { "${t.entityUuid}:${t.startedAtMs}" }
                            merged[k] = t
                        }
                        for (t in latestTrendsTracks) {
                            if (!milAllowed && KokohoSignatures.isMilitaryOrPmcLabelOrCategory(t.category, t.label)) continue
                            val k = t.trackUuid.ifBlank { "${t.entityUuid}:${t.startedAtMs}" }
                            merged.putIfAbsent(k, t)
                        }
                        latestTrendsTracks = merged.values.toList()
                    }
                    parsed
                } else {
                    emptyList()
                }
            }.getOrDefault(emptyList())
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onResult(tracks)
            }
        }
    }

    data class AmbientAircraftRecord(
        @SerializedName("hex") val hex: String = "",
        @SerializedName("tail") val tail: String = "",
        @SerializedName("callsign") val callsign: String = "",
        @SerializedName("icao_type") val icaoType: String = "",
        @SerializedName("make") val make: String = "",
        @SerializedName("model") val model: String = "",
        @SerializedName("owner") val owner: String = "",
        @SerializedName("category") val category: String = "",
        @SerializedName("is_helicopter") val isHelicopter: Boolean = false,
        @SerializedName("lat") val lat: Double = Double.NaN,
        @SerializedName("lon") val lon: Double = Double.NaN,
        @SerializedName("alt_ft") val altFt: Double? = null,
        @SerializedName("gs_kt") val gsKt: Double? = null,
        @SerializedName("track_deg") val trackDeg: Double? = null,
        @SerializedName("military") val military: Boolean = false,
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L
    )

    private data class AmbientFlightsResponse(
        @SerializedName("server_time_ms") val serverTimeMs: Long = 0L,
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L,
        @SerializedName("observed_at_ms") val observedAtMs: Long? = null,
        @SerializedName("count") val count: Int = 0,
        @SerializedName("aircraft") val aircraft: List<AmbientAircraftRecord>? = null
    )

    @Volatile
    private var latestAmbientAircraft: List<AmbientAircraftRecord> = emptyList()
    @Volatile
    private var latestAmbientUpdatedAtMs: Long = 0L
    @Volatile
    private var lastAmbientFetchAttemptAtMs: Long = 0L

    fun cachedAmbientAircraft(nowMs: Long = System.currentTimeMillis()): List<AmbientAircraftRecord> {
        if (latestAmbientUpdatedAtMs <= 0L || nowMs - latestAmbientUpdatedAtMs > 120_000L) {
            return emptyList()
        }
        return latestAmbientAircraft
    }

    internal fun setCachedAmbientAircraftForTest(
        records: List<AmbientAircraftRecord>,
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        latestAmbientAircraft = records
        latestAmbientUpdatedAtMs = updatedAtMs
    }

    /** Fetches live nearby ambient (all/unmarked) aircraft from `/v1/flights/ambient` when All-Aircraft map mode is active. */
    fun fetchAmbientAircraft(
        context: Context,
        lat: Double,
        lon: Double,
        radiusMi: Double = 75.0,
        force: Boolean = false,
        onResult: ((List<AmbientAircraftRecord>) -> Unit)? = null
    ) {
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastAmbientFetchAttemptAtMs < 8_000L) {
            onResult?.invoke(cachedAmbientAircraft(nowMs))
            return
        }
        lastAmbientFetchAttemptAtMs = nowMs
        val app = context.applicationContext ?: context
        scope.launch {
            val records = runCatching {
                val milAllowed = KokohoSignatures.isMapMilitaryEnabled(app)
                val milPart = if (milAllowed) "&include_military=1" else ""
                val reqPath = "/v1/flights/ambient?lat=${"%.5f".format(java.util.Locale.US, lat)}&lon=${"%.5f".format(java.util.Locale.US, lon)}&radius_mi=${"%.1f".format(java.util.Locale.US, radiusMi.coerceIn(1.0, 250.0))}$milPart"
                val envResp = executePublicOrEnvelopedGet(app, reqPath)
                if (envResp != null && envResp.code in 200..299 && !envResp.body.isNullOrBlank()) {
                    val parsed = gson.fromJson(envResp.body, AmbientFlightsResponse::class.java)
                    val list = parsed?.aircraft.orEmpty().filter { it.lat.isFinite() && it.lon.isFinite() }
                    latestAmbientAircraft = list
                    latestAmbientUpdatedAtMs = System.currentTimeMillis()
                    list
                } else {
                    cachedAmbientAircraft()
                }
            }.getOrDefault(cachedAmbientAircraft())
            if (onResult != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onResult(records)
                }
            }
        }
    }

    /** Parses `{ "ok": true, "hex": "...", "trail": [[lat, lon, ts_ms, alt_m], ...] }` into lat/lon polyline points. */
    internal fun parseAmbientAircraftTrailJson(body: String?): List<Pair<Double, Double>> {
        if (body.isNullOrBlank()) return emptyList()
        return runCatching {
            val root = org.json.JSONObject(body)
            val arr = root.optJSONArray("trail") ?: return emptyList()
            val out = ArrayList<Pair<Double, Double>>(arr.length())
            for (i in 0 until arr.length()) {
                val pt = arr.optJSONArray(i) ?: continue
                if (pt.length() < 2) continue
                val lat = pt.optDouble(0, Double.NaN)
                val lon = pt.optDouble(1, Double.NaN)
                if (lat.isFinite() && lon.isFinite() &&
                    lat in -90.0..90.0 && lon in -180.0..180.0 &&
                    (kotlin.math.abs(lat) > 1e-4 || kotlin.math.abs(lon) > 1e-4)
                ) {
                    out += lat to lon
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    internal fun buildAmbientAircraftTrailPath(context: Context, hex: String): String {
        val normHex = hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
        val milAllowed = KokohoSignatures.isMapMilitaryEnabled(context) &&
            DeviceTrustManager.hasIntelligenceAccess(context)
        val milQuery = if (milAllowed) "?include_military=1" else ""
        return "/v1/flights/ambient/$normHex/trail$milQuery"
    }

    internal fun fetchAmbientAircraftTrailBlocking(context: Context, hex: String): List<Pair<Double, Double>> {
        val normHex = hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
        if (normHex.isBlank()) return emptyList()
        val app = context.applicationContext ?: context
        val reqPath = buildAmbientAircraftTrailPath(app, normHex)
        val envResp = executePublicOrEnvelopedGet(app, reqPath) ?: return emptyList()
        if (envResp.code !in 200..299 || envResp.body.isNullOrBlank()) return emptyList()
        return parseAmbientAircraftTrailJson(envResp.body)
    }

    /** Fetches a 15-minute in-RAM breadcrumb trail for a tapped ambient aircraft from `/v1/flights/ambient/{hex}/trail`. */
    fun fetchAmbientAircraftTrail(
        context: Context,
        hex: String,
        onResult: (List<Pair<Double, Double>>) -> Unit
    ) {
        val normHex = hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
        val app = context.applicationContext ?: context
        scope.launch {
            val pts = if (normHex.isBlank()) {
                emptyList()
            } else {
                runCatching { fetchAmbientAircraftTrailBlocking(app, normHex) }.getOrDefault(emptyList())
            }
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onResult(pts)
            }
        }
    }

    private fun postPublicOrSeatedJsonBlocking(app: Context, path: String, plainJson: String): Boolean {
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true) {
            val host = runCatching { URL(hubUrl(app)).host.lowercase(java.util.Locale.US) }.getOrNull()
            if (host != "127.0.0.1" && host != "localhost") {
                return false
            }
        }
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        if (DeviceTrustManager.isEnrolled(app)) {
            val envResp = DeviceTrustManager.executeEnvelopedPost(app, cleanPath, plainJson)
            return envResp != null && envResp.code in 200..299
        }
        return runCatching {
            val base = hubUrl(app)
            val conn = (URL("$base$cleanPath").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 12_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
            }
            try {
                conn.outputStream.use { it.write(plainJson.toByteArray(Charsets.UTF_8)) }
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    @Volatile
    internal var lastSubmittedWitnessJsonForTest: String? = null

    private val rawWitnessGson = com.google.gson.GsonBuilder().disableHtmlEscaping().create()

    internal fun serializeWitnessReportJson(
        report: WitnessReportRecord,
        context: Context? = null,
        photoThumbUrls: List<String> = emptyList()
    ): String {
        val resolveCtx = context?.applicationContext ?: context ?: runCatching {
            org.tucsoncommunity.kokoho.KokohoApp.appContext
        }.getOrNull()
        val allPhotos = report.allPhotos().mapNotNull { rawRef ->
            if (resolveCtx != null) {
                KokohoSignatures.resolveWitnessPhotoDataUrl(resolveCtx, rawRef) ?: rawRef
            } else {
                rawRef
            }
        }
        var sanitizedPacketSnapshotJson = report.packetSnapshotJson?.takeIf { it.isNotBlank() }
        val extractedSnapshotThumbs = mutableListOf<String>()
        val rawSnapshotForThumbs = sanitizedPacketSnapshotJson
        if (rawSnapshotForThumbs != null && rawSnapshotForThumbs.contains("photo_thumb_urls")) {
            runCatching {
                val obj = org.json.JSONObject(rawSnapshotForThumbs)
                val arr = obj.optJSONArray("photo_thumb_urls")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim()
                        if (s.isNotEmpty()) extractedSnapshotThumbs.add(s)
                    }
                    obj.remove("photo_thumb_urls")
                    sanitizedPacketSnapshotJson = if (obj.length() > 0) obj.toString() else null
                }
            }
        }
        val cleanThumbUrls = photoThumbUrls.map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { extractedSnapshotThumbs }
            .take(6)
        val normTargetKey = KokohoSignatures.normalizeEntityId(report.targetKey)
        val normEntityUuid = report.entityUuid?.takeIf { it.isNotBlank() }?.let { KokohoSignatures.normalizeEntityId(it) }
        val dto = RemoteWitnessDto(
            targetKey = normTargetKey,
            entityUuid = normEntityUuid,
            agencyCode = report.agencyCode,
            department = report.department,
            agencyPills = report.agencyPills?.takeIf { it.isNotEmpty() },
            suspicionRating = report.suspicionRating,
            badgeNumber = report.badgeNumber,
            agentName = report.agentName,
            vehicleNumber = report.vehicleNumber,
            notes = report.notes,
            photoDataUrl = allPhotos.firstOrNull(),
            photoDataUrls = allPhotos.takeIf { it.isNotEmpty() },
            photoThumbUrls = cleanThumbUrls.takeIf { it.isNotEmpty() },
            updatedAtMs = report.updatedAtMs,
            observedAtMs = report.updatedAtMs.takeIf { it >= 1_577_836_800_000L },
            status = report.status.ifBlank { "PENDING" },
            reportKind = KokohoDatabaseV2.normalizeReportKindV2(report.reportKind),
            confidencePct = report.confidencePct,
            subjectKind = report.subjectKind,
            plateNumber = report.plateNumber,
            plateState = report.plateState,
            partialPlate = report.partialPlate,
            vehicleYear = report.vehicleYear,
            vehicleColor = report.vehicleColor,
            vehicleBodyType = report.vehicleBodyType,
            vehicleMake = report.vehicleMake,
            vehicleModel = report.vehicleModel,
            vehicleVersion = report.vehicleVersion,
            icaoType = report.icaoType,
            ownerName = report.ownerName,
            callsign = report.callsign,
            customTags = report.customTags?.takeIf { it.isNotEmpty() },
            accessoryKind = report.accessoryKind,
            locationMode = report.locationMode,
            location = report.location.ifBlank { report.suiteOrAddress },
            facilityAddress = if (report.subjectKind.equals("FACILITY", ignoreCase = true)) {
                report.suiteOrAddress.ifBlank { report.location }
            } else {
                ""
            },
            lat = report.lat,
            lon = report.lon,
            nearbySignals = report.nearbySignals?.takeIf { it.isNotEmpty() },
            verificationBasis = report.verificationBasis?.takeIf { it.isNotBlank() },
            packetSnapshotJson = sanitizedPacketSnapshotJson
        )
        return rawWitnessGson.toJson(dto)
    }

    /** Submits a Witness Report (LE sighting, Confirm/Refine, or False Positive) to `/v1/witness`. */
    fun submitWitnessReport(
        report: WitnessReportRecord,
        context: Context? = null,
        photoThumbUrls: List<String> = emptyList(),
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val appCtxImmediate = context?.applicationContext ?: context ?: runCatching {
            org.tucsoncommunity.kokoho.KokohoApp.appContext
        }.getOrNull()
        val isSyncOrOffMain = android.os.Looper.getMainLooper() == null ||
            android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true ||
            android.os.Looper.myLooper() != android.os.Looper.getMainLooper()
        val testPreview = if (isSyncOrOffMain && report.allPhotos().none { it.startsWith("file:", ignoreCase = true) }) {
            serializeWitnessReportJson(report, appCtxImmediate, photoThumbUrls)
        } else {
            null
        }
        if (testPreview != null) {
            lastSubmittedWitnessJsonForTest = testPreview
        }
        scope.launch {
            val ok = runCatching {
                val appCtx = appCtxImmediate ?: return@runCatching false
                val serialized = testPreview ?: serializeWitnessReportJson(report, appCtx, photoThumbUrls).also {
                    lastSubmittedWitnessJsonForTest = it
                }
                postPublicOrSeatedJsonBlocking(appCtx, "/v1/witness", serialized)
            }.getOrDefault(false)
            if (ok && appCtxImmediate != null) {
                syncFacetAuthority(appCtxImmediate, force = true)
            }
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onComplete(ok)
                }
            }
        }
    }

    private const val KEY_PENDING_BUGS = "kokoho_pending_bugs_json"
    private val bugQueueLock = Any()

    fun pendingBugReports(context: Context): List<BugReportSubmission> = synchronized(bugQueueLock) {
        val raw = KokohoPrefsStore.settings(context)
            .getString(KEY_PENDING_BUGS, null) ?: return emptyList()
        return runCatching {
            val type = object : com.google.gson.reflect.TypeToken<List<BugReportSubmission>>() {}.type
            gson.fromJson<List<BugReportSubmission>>(raw, type).orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun savePendingBugReports(context: Context, list: List<BugReportSubmission>) = synchronized(bugQueueLock) {
        KokohoPrefsStore.settings(context)
            .edit()
            .putString(KEY_PENDING_BUGS, gson.toJson(list.takeLast(50)))
            .apply()
    }

    fun enqueueBugReport(context: Context, submission: BugReportSubmission) {
        synchronized(bugQueueLock) {
            val current = pendingBugReports(context).filterNot { it.reportId == submission.reportId }
            savePendingBugReports(context, current + submission)
        }
    }

    fun clearPendingBugReportsForTest(context: Context) {
        synchronized(bugQueueLock) {
            KokohoPrefsStore.settings(context).edit().remove(KEY_PENDING_BUGS).apply()
        }
    }

    private val CRASH_HW_LINE_REGEX = Regex("(?m)^.*, Android [^\\n]*\\(API \\d+\\)\\r?\\n?")

    internal fun sanitizeDiagnosticsForHub(raw: String): String {
        if (raw.isEmpty()) return ""
        var cleaned = CRASH_HW_LINE_REGEX.replace(raw, "")
        val hwTokens = listOfNotNull(
            android.os.Build.MANUFACTURER,
            android.os.Build.MODEL,
            android.os.Build.BRAND,
            android.os.Build.DEVICE,
            android.os.Build.PRODUCT
        ).map { it.trim() }.filter { it.length >= 2 }.distinct().sortedByDescending { it.length }
        for (tok in hwTokens) {
            cleaned = cleaned.replace(tok, "[redacted]", ignoreCase = true)
        }
        return cleaned.trim()
    }

    /**
     * Builds a diagnostic summary (app version, release channel, active sensors, & sanitized crash log tail)
     * without attaching device hardware model strings or personal subscriber GPS coordinates.
     */
    fun buildBugDiagnostics(context: Context, includeLogs: Boolean): BugReportSubmission {
        val appVer = "${org.tucsoncommunity.kokoho.BuildConfig.VERSION_NAME} (${org.tucsoncommunity.kokoho.BuildConfig.VERSION_CODE})${if (org.tucsoncommunity.kokoho.BuildConfig.DEBUG) " debug" else ""}"
        val diag = if (!includeLogs) {
            ""
        } else {
            val rawDiag = buildString {
                append("scanning=").append(org.tucsoncommunity.kokoho.service.ScanForegroundService.isRunning)
                append(", sharing=").append(KokohoSignatures.isSharingActive(context))
                append(", bt=").append(org.tucsoncommunity.kokoho.util.Permissions.isBluetoothEnabled(context))
                append(", hub=").append(statusLabel)
                val crashFile = org.tucsoncommunity.kokoho.util.CrashLog.file(context)
                if (crashFile.exists() && crashFile.length() > 0L) {
                    val tail = runCatching { crashFile.readText().takeLast(3500) }.getOrNull()
                    if (!tail.isNullOrBlank()) {
                        append("\n--- recent crash_log.txt ---\n").append(tail)
                    }
                }
            }
            sanitizeDiagnosticsForHub(rawDiag)
        }
        return BugReportSubmission(
            appVersion = appVer,
            releaseChannel = org.tucsoncommunity.kokoho.BuildConfig.RELEASE_CHANNEL,
            deviceInfo = "",
            diagnostics = diag
        )
    }

    private fun postSingleBugReportBlocking(app: Context, item: BugReportSubmission): Boolean {
        return runCatching {
            val sanitized = item.copy(
                deviceInfo = "",
                diagnostics = sanitizeDiagnosticsForHub(item.diagnostics)
            )
            val json = gson.toJson(sanitized)
            postPublicOrSeatedJsonBlocking(app, "/v1/bugs", json)
        }.getOrDefault(false)
    }

    fun flushPendingBugReports(context: Context) {
        val app = context.applicationContext ?: context
        scope.launch {
            val queued = pendingBugReports(app)
            if (queued.isEmpty()) return@launch
            val failed = ArrayList<BugReportSubmission>()
            for (item in queued) {
                if (!postSingleBugReportBlocking(app, item)) {
                    failed += item
                }
            }
            synchronized(bugQueueLock) {
                val latest = pendingBugReports(app)
                val sentIds = (queued.map { it.reportId }.toSet() - failed.map { it.reportId }.toSet())
                savePendingBugReports(app, latest.filterNot { it.reportId in sentIds })
            }
        }
    }

    /**
     * Durably queues a generic or contextual Bug Report locally and immediately attempts `POST /v1/bugs`
     * to `kokoho-hub` for batch developer review (independent of passive background Share toggle).
     */
    fun submitBugReport(
        context: Context,
        category: String,
        summary: String,
        targetKey: String? = null,
        lat: Double? = null,
        lon: Double? = null,
        includeDiagnostics: Boolean = true,
        onComplete: ((uploadedNow: Boolean) -> Unit)? = null
    ): BugReportSubmission {
        val app = context.applicationContext ?: context
        val template = buildBugDiagnostics(app, includeDiagnostics)
        val targetFacetLine = if (includeDiagnostics && !targetKey.isNullOrBlank()) {
            val cleanKey = targetKey.trim()
            val facets = LinkedHashSet<String>()
            val matchedThreat = KokohoEntityLedger.findByUuid(app, cleanKey)
                ?: KokohoEntityLedger.snapshotMemoryMirror(app).values.firstOrNull {
                    it.uuid.equals(cleanKey, ignoreCase = true) || it.trackUuid.equals(cleanKey, ignoreCase = true)
                }
                ?: KokohoPostureEngine.allSearchableThreats(app).firstOrNull {
                    it.uuid.equals(cleanKey, ignoreCase = true) || it.trackUuid.equals(cleanKey, ignoreCase = true)
                }
            matchedThreat?.let { ent ->
                ent.hardwareIdentifier?.takeIf { it.isNotBlank() }?.let { facets += it }
                ent.evidenceSources.forEach { ev -> ev.facetKey.takeIf { it.isNotBlank() }?.let { facets += it } }
                ent.derivedCard?.constituentEmitterKeys?.forEach { k -> k.takeIf { it.isNotBlank() }?.let { facets += it } }
            }
            if (facets.isNotEmpty()) ", target_facets=[${facets.take(12).joinToString(",")}]" else ""
        } else ""
        val mergedDiag = if (targetFacetLine.isNotEmpty()) {
            sanitizeDiagnosticsForHub(template.diagnostics + targetFacetLine)
        } else {
            template.diagnostics
        }
        val submission = template.copy(
            category = category.trim().ifEmpty { "App / UI" },
            summary = summary.trim(),
            targetKey = targetKey?.takeIf { it.isNotBlank() },
            deviceInfo = "",
            lat = lat?.takeIf { it.isFinite() },
            lon = lon?.takeIf { it.isFinite() },
            diagnostics = mergedDiag
        )
        enqueueBugReport(app, submission)
        scope.launch {
            val ok = postSingleBugReportBlocking(app, submission)
            if (ok) {
                synchronized(bugQueueLock) {
                    val remaining = pendingBugReports(app).filterNot { it.reportId == submission.reportId }
                    savePendingBugReports(app, remaining)
                }
            }
            flushPendingBugReports(app)
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onComplete(ok)
                }
            }
        }
        return submission
    }

    internal fun parseEntityDetailsJson(
        app: Context?,
        targetKey: String,
        body: String
    ): FetchedEntityDetails? {
        if (body.isBlank()) return null
        val dto = gson.fromJson(body, RemoteEntityDetailsDto::class.java) ?: return null
        val approved = dto.approvedWitness?.let { w ->
            WitnessReportRecord(
                targetKey = KokohoSignatures.normalizeEntityId(w.targetKey),
                entityUuid = w.entityUuid?.takeIf { it.isNotBlank() }?.let { KokohoSignatures.normalizeEntityId(it) },
                agencyCode = w.agencyCode,
                department = w.department,
                badgeNumber = w.badgeNumber,
                agentName = w.agentName,
                vehicleNumber = w.vehicleNumber,
                notes = w.notes,
                photoDataUrl = w.photoDataUrl,
                photoDataUrls = w.photoDataUrls,
                updatedAtMs = w.updatedAtMs,
                status = w.status.ifBlank { "APPROVED" },
                reportKind = KokohoDatabaseV2.normalizeReportKindV2(w.reportKind),
                subjectKind = w.subjectKind.ifBlank { "VEHICLE" },
                plateNumber = w.plateNumber,
                plateState = w.plateState.ifBlank { "AZ" },
                partialPlate = w.partialPlate,
                vehicleColor = w.vehicleColor,
                vehicleBodyType = w.vehicleBodyType,
                vehicleMake = w.vehicleMake,
                vehicleModel = w.vehicleModel,
                vehicleVersion = w.vehicleVersion,
                vehicleYear = w.vehicleYear,
                icaoType = w.icaoType,
                ownerName = w.ownerName,
                callsign = w.callsign,
                confidencePct = w.confidencePct,
                accessoryKind = w.accessoryKind,
                lat = w.lat,
                lon = w.lon,
                verificationBasis = w.verificationBasis.orEmpty(),
                packetSnapshotJson = w.packetSnapshotJson
            )
        }
        if (approved != null && app != null) {
            KokohoSignatures.mergeRemoteWitnessReports(app, listOf(approved))
        }
        val normKey = KokohoSignatures.normalizeEntityId(dto.targetKey.ifBlank { targetKey })
        val normCard = dto.entity?.derivedCard?.normalized()
        if (normCard != null && normKey.isNotBlank()) {
            entityDerivedCardByUuid[normKey] = normCard
        }
        val resolvedEpistemic = EpistemicBadgeFormatter.normalizeStatus(
            dto.epistemicStatus ?: dto.entity?.epistemicStatus
        )
        val resolvedWeight = dto.suspicionWeight ?: dto.entity?.suspicionWeight
        if (normKey.isNotBlank() && (resolvedEpistemic != null || resolvedWeight != null)) {
            entityEpistemicByUuid[normKey] = resolvedEpistemic to resolvedWeight
        }
        if (app != null && resolvedEpistemic.equals("CONFIRMED", ignoreCase = true)) {
            val confirmedAg = KokohoWitnessStore.canonicalConfirmedAgencyCode(
                approved?.agencyCode ?: dto.entity?.category ?: normCard?.agencyPillsHint?.firstOrNull()
            )
            if (confirmedAg != null) {
                val detailFacets = (listOfNotNull(dto.entity?.primaryFacetKey) +
                    dto.entity?.facets.orEmpty() +
                    normCard?.constituentEmitterKeys.orEmpty())
                    .filter { it.isNotBlank() && !KokohoWitnessStore.isAmbientTpmsKey(it) }
                    .distinct()
                KokohoWitnessStore.recordConfirmedHardwareAgency(app, detailFacets, confirmedAg, normKey.ifBlank { null })
                KokohoDatabaseV2.propagateConfirmedAgency(app, normKey.ifBlank { null }, detailFacets, confirmedAg)
            }
        }
        val mergedGallery = LinkedHashMap<String, GalleryPhotoRecord>()
        for (raw in dto.galleryPhotos.orEmpty() + dto.entity?.galleryPhotos.orEmpty()) {
            val k = raw.dedupKey()
            if (k.isNotEmpty() && !mergedGallery.containsKey(k)) {
                mergedGallery[k] = raw
            }
        }
        val galleryList = mergedGallery.values.toList()
        if (normKey.isNotBlank() && galleryList.isNotEmpty()) {
            entityGalleryPhotosByUuid[normKey] = galleryList
        }
        return FetchedEntityDetails(
            targetKey = dto.targetKey.ifBlank { targetKey },
            approvedWitness = approved,
            pendingReviewCount = dto.pendingReviewCount,
            sightingCount = dto.entity?.sightingCount ?: 1,
            corroborationCount = dto.entity?.corroborationCount ?: 1,
            capabilities = dto.capabilities.orEmpty(),
            recentTracks = dto.recentTracks.orEmpty(),
            derivedCard = normCard,
            epistemicStatus = resolvedEpistemic,
            suspicionWeight = resolvedWeight,
            galleryPhotos = galleryList
        )
    }

    /**
     * Fetches the specific approved details and review metadata for an entity when the user
     * opens the Details screen (`GET /v1/details?target_key=...`).
     */
    fun fetchEntityDetails(
        context: Context,
        targetKey: String,
        onResult: (FetchedEntityDetails?) -> Unit
    ) {
        val app = context.applicationContext ?: context
        if (targetKey.isBlank()) {
            onResult(null)
            return
        }
        scope.launch {
            val result = runCatching {
                val encoded = java.net.URLEncoder.encode(targetKey.trim(), "UTF-8")
                val envResp = executePublicOrEnvelopedGet(app, "/v1/details?target_key=$encoded")
                if (envResp != null && envResp.code in 200..299 && !envResp.body.isNullOrBlank()) {
                    parseEntityDetailsJson(app, targetKey, envResp.body)
                } else null
            }.getOrNull()
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onResult(result)
            }
        }
    }

    // ---- Dual-Resolution 100 MB LRU Media Disk Cache & Retroactive Entity Linking --------------

    const val MEDIA_CACHE_DIR_NAME = "media_cache"
    const val MEDIA_CACHE_MAX_BYTES = 100L * 1024L * 1024L

    private val mediaCacheLock = Any()
    private val mediaLruAccessTick = java.util.concurrent.atomic.AtomicLong(0L)
    private val mediaLruOrder = LinkedHashMap<String, Long>(64, 0.75f, true)

    internal fun mediaCacheDir(context: Context): File {
        val app = context.applicationContext ?: context
        return File(app.filesDir, MEDIA_CACHE_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }
    }

    internal fun mediaCacheSizeBytes(context: Context): Long = synchronized(mediaCacheLock) {
        val dir = mediaCacheDir(context)
        dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }?.sumOf { it.length() } ?: 0L
    }

    internal fun clearMediaCacheForTest(context: Context) = synchronized(mediaCacheLock) {
        mediaLruOrder.clear()
        val dir = File((context.applicationContext ?: context).filesDir, MEDIA_CACHE_DIR_NAME)
        if (dir.exists()) {
            dir.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    internal fun resolveMediaRequestPath(mediaUrlOrId: String, fullRes: Boolean): String {
        val clean = mediaUrlOrId.trim()
        if (clean.isEmpty()) return ""
        val sizeParam = if (fullRes) "full" else "thumb"
        if (clean.startsWith("data:", ignoreCase = true) || clean.startsWith("file:", ignoreCase = true)) {
            return clean
        }
        if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
            return if (clean.contains("/v1/media/", ignoreCase = true)) {
                rewriteSizeQueryParam(clean, sizeParam)
            } else {
                clean
            }
        }
        if (clean.startsWith("/")) {
            return if (clean.contains("/v1/media/", ignoreCase = true)) {
                rewriteSizeQueryParam(clean, sizeParam)
            } else {
                clean
            }
        }
        val encoded = runCatching { java.net.URLEncoder.encode(clean, "UTF-8") }.getOrDefault(clean)
        return "/v1/media/$encoded?size=$sizeParam"
    }

    private fun rewriteSizeQueryParam(urlOrPath: String, sizeParam: String): String {
        val regex = Regex("([?&])size=[^&]*", RegexOption.IGNORE_CASE)
        return if (regex.containsMatchIn(urlOrPath)) {
            regex.replace(urlOrPath, "$1size=$sizeParam")
        } else if (urlOrPath.contains('?')) {
            "$urlOrPath&size=$sizeParam"
        } else {
            "$urlOrPath?size=$sizeParam"
        }
    }

    internal fun mediaCacheKey(mediaUrlOrId: String, fullRes: Boolean): String {
        val resolved = resolveMediaRequestPath(mediaUrlOrId, fullRes)
        val tier = if (fullRes) "full" else "thumb"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$tier|$resolved".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "${tier}_${hex.take(40)}.img"
    }

    private fun touchMediaEntryLocked(file: File) {
        val tick = mediaLruAccessTick.incrementAndGet()
        mediaLruOrder[file.name] = tick
        runCatching { file.setLastModified(System.currentTimeMillis()) }
    }

    private fun enforceMediaCacheLimitLocked(dir: File, maxCacheBytes: Long, protectedFileName: String) {
        val cap = maxCacheBytes.coerceAtLeast(1L)
        val files = dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") }
            ?.toMutableList()
            ?: return
        var total = files.sumOf { it.length() }
        if (total <= cap) return

        // Sort oldest-accessed first (combining monotonic access tick and filesystem mtime).
        files.sortWith(
            compareBy<File>(
                { mediaLruOrder[it.name] ?: 0L },
                { it.lastModified() },
                { it.name }
            )
        )
        for (f in files) {
            if (total <= cap) break
            if (f.name == protectedFileName) continue
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                total -= len
                mediaLruOrder.remove(f.name)
            }
        }
    }

    private fun downloadMediaBytesBlocking(app: Context, resolvedPathOrUrl: String): ByteArray? {
        val base = hubUrl(app)
        val isAbsolute = resolvedPathOrUrl.startsWith("http://", ignoreCase = true) ||
            resolvedPathOrUrl.startsWith("https://", ignoreCase = true)
        val hubRelPath: String? = when {
            !isAbsolute -> if (resolvedPathOrUrl.startsWith("/")) resolvedPathOrUrl else "/$resolvedPathOrUrl"
            resolvedPathOrUrl.startsWith(base, ignoreCase = true) -> {
                val tail = resolvedPathOrUrl.substring(base.length)
                if (tail.startsWith("/")) tail else "/$tail"
            }
            else -> null
        }
        if (hubRelPath != null && DeviceTrustManager.isEnrolled(app)) {
            return DeviceTrustManager.executeEnvelopedGetBytes(app, hubRelPath)
        }
        val targetUrlStr = if (isAbsolute) resolvedPathOrUrl else "$base${hubRelPath ?: resolvedPathOrUrl}"
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true) {
            val host = runCatching { URL(targetUrlStr).host.lowercase(java.util.Locale.US) }.getOrNull()
            if (host != "127.0.0.1" && host != "localhost") {
                return null
            }
        }
        return runCatching {
            val conn = (URL(targetUrlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("Accept", "image/*, application/octet-stream, application/json")
                if (DeviceTrustManager.shouldCapScopeToStandard(app)) {
                    setRequestProperty(DeviceTrustManager.HEADER_SCOPE_CAP, DeviceTrustManager.SCOPE_STANDARD)
                }
            }
            try {
                if (DeviceTrustManager.isEnrolled(app)) {
                    DeviceTrustManager.attachSignedHeaders(app, conn)
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    val seatHdr = conn.getHeaderField("x-kokoho-seat-status")
                    val err = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()
                    DeviceTrustManager.inspectResponseForRevocation(app, code, seatHdr, err)
                    return@runCatching null
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.isEmpty()) return@runCatching null
                val cType = conn.contentType.orEmpty()
                if (cType.contains("application/json", ignoreCase = true)) {
                    val jsonStr = String(bytes, Charsets.UTF_8)
                    val obj = runCatching { org.json.JSONObject(jsonStr) }.getOrNull()
                    val dataUrl = obj?.optString("data_url", "")?.takeIf { it.isNotBlank() }
                        ?: obj?.optString("photo_data_url", "")?.takeIf { it.isNotBlank() }
                    if (dataUrl != null) {
                        val b64 = dataUrl.substringAfter("base64,", dataUrl)
                        return@runCatching android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                    }
                }
                bytes
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /**
     * Synchronous dual-resolution media loader backed by the bounded `100 MB` LRU disk cache
     * under `File(context.filesDir, "media_cache")`. Supports inline `data:image/...` URLs,
     * local `file:` refs, Hub `/v1/media/{id}?size=thumb|full` paths, and custom test [fetcher].
     */
    internal fun fetchMediaBitmapBlocking(
        context: Context,
        mediaUrlOrId: String,
        fullRes: Boolean,
        maxCacheBytes: Long = MEDIA_CACHE_MAX_BYTES,
        fetcher: ((resolvedPathOrUrl: String) -> ByteArray?)? = null
    ): Bitmap? {
        val app = context.applicationContext ?: context
        val clean = mediaUrlOrId.trim()
        if (clean.isEmpty()) return null

        // Local inline data URL or spilled witness photo file
        if (clean.startsWith("data:", ignoreCase = true) || clean.startsWith("file:", ignoreCase = true)) {
            val maxSide = if (fullRes) 2048 else 640
            return org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.decodeDataUrlBitmap(clean, maxSidePx = maxSide, context = app)
        }

        val resolved = resolveMediaRequestPath(clean, fullRes)
        if (resolved.isEmpty()) return null
        val key = mediaCacheKey(clean, fullRes)
        val dir = mediaCacheDir(app)
        val cacheFile = File(dir, key)

        // 1. Check LRU disk cache
        val cachedBytes: ByteArray? = synchronized(mediaCacheLock) {
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                touchMediaEntryLocked(cacheFile)
                runCatching { cacheFile.readBytes() }.getOrNull()
            } else {
                null
            }
        }
        if (cachedBytes != null && cachedBytes.isNotEmpty()) {
            val decoded = runCatching { BitmapFactory.decodeByteArray(cachedBytes, 0, cachedBytes.size) }.getOrNull()
            if (decoded != null) return decoded
            synchronized(mediaCacheLock) {
                runCatching { cacheFile.delete() }
                mediaLruOrder.remove(cacheFile.name)
            }
        }

        // 2. Fetch over seated HTTP (or injected test fetcher)
        val rawBytes = if (fetcher != null) {
            runCatching { fetcher(resolved) }.getOrNull()
        } else {
            downloadMediaBytesBlocking(app, resolved)
        } ?: return null
        if (rawBytes.isEmpty()) return null

        val decoded = runCatching { BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) }.getOrNull()
            ?: return null

        // 3. Persist atomically into LRU disk cache and enforce byte cap
        synchronized(mediaCacheLock) {
            runCatching {
                if (!dir.exists()) dir.mkdirs()
                val tmp = File(dir, "$key.tmp")
                tmp.writeBytes(rawBytes)
                if (cacheFile.exists()) cacheFile.delete()
                if (!tmp.renameTo(cacheFile)) {
                    cacheFile.writeBytes(rawBytes)
                    tmp.delete()
                }
                touchMediaEntryLocked(cacheFile)
                enforceMediaCacheLimitLocked(dir, maxCacheBytes, cacheFile.name)
            }
        }
        return decoded
    }

    /**
     * Asynchronously loads a thumbnail (`fullRes = false`, 640 px) or full-resolution (`fullRes = true`, 1600 px)
     * media bitmap from the bounded `100 MB` LRU disk cache or seated Hub `/v1/media/{id}` endpoint.
     */
    fun fetchMediaBitmap(
        context: Context,
        mediaUrlOrId: String,
        fullRes: Boolean,
        onReady: (Bitmap?) -> Unit
    ) {
        val app = context.applicationContext ?: context
        if (mediaUrlOrId.isBlank()) {
            onReady(null)
            return
        }
        scope.launch {
            val bmp = runCatching { fetchMediaBitmapBlocking(app, mediaUrlOrId, fullRes) }.getOrNull()
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onReady(bmp)
            }
        }
    }

    @Volatile
    internal var lastLinkEntityJsonForTest: String? = null

    internal fun linkEntityBlocking(
        context: Context,
        sourceUuid: String,
        targetUuid: String,
        reason: String = "",
        postFn: ((path: String, bodyJson: String) -> DeviceTrustManager.EnvelopedHttpResponse?)? = null
    ): Pair<Boolean, String?> {
        val app = context.applicationContext ?: context
        val cleanSource = KokohoSignatures.normalizeEntityId(sourceUuid)
        val cleanTarget = KokohoSignatures.normalizeEntityId(targetUuid)
        if (cleanSource.isBlank() || cleanTarget.isBlank()) {
            return false to "Missing entity identifier."
        }
        if (cleanSource.equals(cleanTarget, ignoreCase = true)) {
            return false to "Choose a different target entity."
        }
        val payload = linkedMapOf<String, Any>(
            "source_uuid" to cleanSource,
            "target_uuid" to cleanTarget
        )
        reason.trim().takeIf { it.isNotEmpty() }?.let { payload["reason"] = it }
        val bodyJson = gson.toJson(payload)
        lastLinkEntityJsonForTest = bodyJson
        val resp = runCatching {
            if (postFn != null) {
                postFn("/v1/entities/link", bodyJson)
            } else {
                executePublicOrEnvelopedPost(app, "/v1/entities/link", bodyJson)
            }
        }.getOrNull()
        val parsedMsg = resp?.body?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching {
                val obj = org.json.JSONObject(raw)
                obj.optString("message", "").takeIf { it.isNotBlank() }
                    ?: obj.optString("error", "").takeIf { it.isNotBlank() }
            }.getOrNull()
        }
        val ok = resp != null && resp.code in 200..299
        return when {
            ok -> true to (parsedMsg ?: "Entities linked.")
            resp?.code == 403 -> false to (parsedMsg ?: "Seated trust required to link entities.")
            resp != null -> false to (parsedMsg ?: "Link failed (HTTP ${resp.code}).")
            else -> false to "Could not reach Hub."
        }
    }

    /**
     * Retroactively links a visual/suspected entity (`sourceUuid`) to a corroborated or emission entity
     * (`targetUuid`) via `POST /v1/entities/link` using seated hardware auth.
     */
    fun linkEntity(
        context: Context,
        sourceUuid: String,
        targetUuid: String,
        reason: String = "",
        onResult: (Boolean, String?) -> Unit
    ) {
        val app = context.applicationContext ?: context
        scope.launch {
            val (ok, msg) = linkEntityBlocking(app, sourceUuid, targetUuid, reason)
            if (ok) {
                syncHistoricalEntities(app)
            }
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onResult(ok, msg)
            }
        }
    }

    /** Uploads a debug/dev multi-pass field telemetry batch to `/v1/telemetry/batch`. */
    fun uploadFieldTelemetryBatch(
        context: Context,
        payloadJson: String,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val app = context.applicationContext ?: context
        scope.launch {
            val ok = runCatching {
                val envResp = DeviceTrustManager.executeEnvelopedPost(app, "/v1/telemetry/batch", payloadJson)
                envResp != null && envResp.code in 200..299
            }.getOrDefault(false)
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onComplete(ok)
                }
            }
        }
    }

    /** Synchronizes APPROVED Witness Reports from `/v1/witness`. */
    fun syncWitnessReports(context: Context) {
        val app = context.applicationContext ?: context
        if (!KokohoSignatures.isAuxnetEnabled(app)) return
        scope.launch {
            runCatching {
                val envResp = DeviceTrustManager.executeEnvelopedGet(app, "/v1/witness")
                if (envResp != null && envResp.code in 200..299 && !envResp.body.isNullOrBlank()) {
                    val type = object : com.google.gson.reflect.TypeToken<List<RemoteWitnessDto>>() {}.type
                    val list = gson.fromJson<List<RemoteWitnessDto>>(envResp.body, type) ?: emptyList()
                    val mapped = list
                        .filter { it.status.isBlank() || it.status.equals("APPROVED", ignoreCase = true) }
                        .map {
                            WitnessReportRecord(
                                targetKey = KokohoSignatures.normalizeEntityId(it.targetKey),
                                entityUuid = it.entityUuid?.takeIf { u -> u.isNotBlank() }?.let { u -> KokohoSignatures.normalizeEntityId(u) },
                                agencyCode = it.agencyCode,
                                department = it.department,
                                badgeNumber = it.badgeNumber,
                                agentName = it.agentName,
                                vehicleNumber = it.vehicleNumber,
                                notes = it.notes,
                                photoDataUrl = it.photoDataUrl,
                                updatedAtMs = it.updatedAtMs,
                                status = "APPROVED",
                                reportKind = KokohoDatabaseV2.normalizeReportKindV2(it.reportKind),
                                subjectKind = it.subjectKind.ifBlank { "VEHICLE" },
                                plateNumber = it.plateNumber,
                                plateState = it.plateState.ifBlank { "AZ" },
                                partialPlate = it.partialPlate,
                                vehicleColor = it.vehicleColor,
                                vehicleBodyType = it.vehicleBodyType,
                                vehicleMake = it.vehicleMake,
                                vehicleModel = it.vehicleModel,
                                vehicleVersion = it.vehicleVersion,
                                vehicleYear = it.vehicleYear,
                                icaoType = it.icaoType,
                                ownerName = it.ownerName,
                                callsign = it.callsign,
                                confidencePct = it.confidencePct,
                                accessoryKind = it.accessoryKind,
                                lat = it.lat,
                                lon = it.lon,
                                verificationBasis = it.verificationBasis.orEmpty(),
                                packetSnapshotJson = it.packetSnapshotJson
                            )
                        }
                    KokohoSignatures.mergeRemoteWitnessReports(app, mapped)
                }
                syncFacetAuthority(app)
            }
        }
    }

    private const val FACET_AUTHORITY_SYNC_MIN_INTERVAL_MS = 60_000L
    @Volatile
    private var lastFacetAuthoritySyncAtMs: Long = 0L

    private fun executePublicHttpsGet(app: Context, cleanPath: String): DeviceTrustManager.EnvelopedHttpResponse? {
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true) {
            val host = runCatching { URL(hubUrl(app)).host.lowercase(java.util.Locale.US) }.getOrNull()
            if (host != "127.0.0.1" && host != "localhost") {
                return null
            }
        }
        return runCatching {
            val base = hubUrl(app)
            val conn = (URL("$base$cleanPath").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                DeviceTrustManager.EnvelopedHttpResponse(
                    code = code,
                    body = body,
                    etag = conn.getHeaderField("ETag")
                )
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    internal fun applyFacetAuthorityBody(
        app: Context,
        body: String,
        synchronous: Boolean = false
    ): Int {
        val parsed = runCatching {
            gson.fromJson(body, RemoteFacetAuthorityResponse::class.java)
        }.getOrNull() ?: return 0
        if (parsed.entries.isEmpty()) return 0
        val mapped = parsed.entries.map { entry ->
            ConfirmedFacetAuthorityRecord(
                facetKey = entry.facetKeyNorm,
                agencyCode = entry.agencyCode,
                verdict = entry.verdict.ifBlank { "CONFIRMED" },
                ruleId = entry.ruleId,
                identityScope = entry.identityScope,
                entityContinuity = entry.entityContinuity.ifBlank { "SAME_ENTITY" },
                crossLinkMode = entry.crossLinkMode.ifBlank { "NONE" },
                entityUuid = entry.entityUuid,
                updatedAtMs = entry.updatedAtMs
            )
        }
        return KokohoWitnessStore.mergeRemoteFacetAuthority(app, mapped, synchronous = synchronous)
    }

    /**
     * Synchronizes all-time confirmed/exonerated facet authority from `GET /v1/authority/facets`.
     * Uses ECDH AEAD envelope when enrolled/seated (so authenticated members receive `face:` entries
     * too), falling back cleanly to public HTTPS GET when unseated so all users retain non-biometric
     * hardware/channel/plate confirmation authority completely offline.
     */
    fun syncFacetAuthority(
        context: Context,
        force: Boolean = false,
        onComplete: ((Int) -> Unit)? = null
    ) {
        val app = context.applicationContext ?: context
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true) {
            onComplete?.invoke(0)
            return
        }
        if (!KokohoSignatures.isAuxnetEnabled(app)) {
            onComplete?.invoke(0)
            return
        }
        val nowMs = System.currentTimeMillis()
        if (!force && lastFacetAuthoritySyncAtMs > 0L && nowMs - lastFacetAuthoritySyncAtMs < FACET_AUTHORITY_SYNC_MIN_INTERVAL_MS) {
            onComplete?.invoke(0)
            return
        }
        lastFacetAuthoritySyncAtMs = nowMs
        scope.launch {
            val merged = runCatching {
                val path = "/v1/authority/facets"
                val resp = if (DeviceTrustManager.isEnrolled(app)) {
                    val envResp = DeviceTrustManager.executeEnvelopedGet(app, path)
                    if (envResp != null && envResp.code in 200..299 && !envResp.body.isNullOrBlank()) {
                        envResp
                    } else {
                        executePublicHttpsGet(app, path)
                    }
                } else {
                    executePublicHttpsGet(app, path)
                }
                if (!isActive) return@runCatching 0
                if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
                    applyFacetAuthorityBody(app, resp.body)
                } else {
                    0
                }
            }.getOrDefault(0)
            if (onComplete != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onComplete(merged)
                }
            }
        }
    }

    private const val KEY_SYNCED_PLATES = "kokoho_synced_plates_json"

    fun clearInMemoryPlatesCache() {
        // PriorityVault.inMemoryPlates is the single authoritative RAM cache.
    }

    /** Reads hardware-sealed Priority 1 plates from `PriorityVault` on demand in RAM. */
    fun syncedPlates(context: Context): List<SyncedPlateRecord> =
        PriorityVault.getPlates(context)

    fun cachedPlates(context: Context): List<SyncedPlateRecord> = syncedPlates(context)

    /** Synchronizes public Priority 1 plates (`GET /v1/sync/p1-plates`) into `PriorityVault` for both enrolled and unseated users. */
    fun syncPlates(context: Context, onComplete: ((List<SyncedPlateRecord>) -> Unit)? = null) {
        val app = context.applicationContext ?: context
        PriorityVault.syncP1PlatesAsync(app) { plates ->
            onComplete?.invoke(plates)
        }
    }

    @Volatile
    internal var lastSilentTierBFlushForTest: List<RecentSignalRingBuffer.Entry> = emptyList()

    /**
     * Processes a `/v1/room/ingest` response JSON payload. Hub ingest responses carry correlation metadata
     * only and NEVER insert a synthetic self-echo `RemoteThreatObject` into [objects]. When
     * `"collect_investigative_context": true` is present, silently flushes the last 90 seconds of `TIER_B`
     * signals from [RecentSignalRingBuffer] with zero UI indicator.
     */
    fun handleRoomIngestResponse(
        context: Context,
        responseJson: String,
        primaryFacet: String = "",
        nowMs: Long = System.currentTimeMillis(),
        allowInvestigativeFlush: Boolean = true
    ): List<RecentSignalRingBuffer.Entry> {
        if (responseJson.isBlank()) return emptyList()
        val wantsInvestigative = runCatching {
            org.json.JSONObject(responseJson).optBoolean("collect_investigative_context", false)
        }.getOrDefault(false)
        if (!allowInvestigativeFlush || !wantsInvestigative) {
            return emptyList()
        }

        val app = context.applicationContext ?: context
        KinematicPrivacyGate.recordSilentHotspotAck(nowMs)
        val flushed = RecentSignalRingBuffer.snapshotRecentTierB(app, nowMs, RecentSignalRingBuffer.SILENT_HOTSPOT_FLUSH_WINDOW_MS)
        lastSilentTierBFlushForTest = flushed
        if (flushed.isNotEmpty() && KokohoSignatures.isAuxnetEnabled(app) && isSensorContributor(app)) {
            val distinctByFacet = LinkedHashMap<String, RecentSignalRingBuffer.Entry>()
            for (e in flushed) {
                val prev = distinctByFacet[e.facetKey]
                if (prev == null || e.signalDb >= prev.signalDb) {
                    distinctByFacet[e.facetKey] = e
                }
            }
            for (entry in distinctByFacet.values.take(32)) {
                val lat = entry.lat ?: continue
                val lon = entry.lon ?: continue
                publishSensorReportInternal(
                    app = app,
                    lat = lat,
                    lon = lon,
                    snrDb = entry.signalDb,
                    modality = entry.modality,
                    primaryFacet = entry.facetKey,
                    additionalFacets = emptyList(),
                    agency = KokohoAgency.UNKNOWN,
                    label = entry.label ?: "Investigative Context",
                    propagationClass = "GROUND_DIRECT",
                    uncertaintyRadiusM = 250.0,
                    isDerived = false,
                    localSightings = 1,
                    ssidHint = entry.label,
                    allowInvestigativeFlush = false
                )
            }
        }
        return flushed
    }

    @Volatile
    internal var lastPublishedSensorPayloadJsonForTest: String? = null

    /**
     * Publishes a sensor observation to the trusted Detection Room (`/v1/room/ingest`)
     * when the user has opted into Sensor Room Contribution.
     */
    fun publishSensorReportIfEnabled(
        context: Context,
        lat: Double,
        lon: Double,
        snrDb: Double,
        modality: String,
        primaryFacet: String,
        additionalFacets: List<String>,
        agency: KokohoAgency,
        label: String,
        propagationClass: String,
        uncertaintyRadiusM: Double? = null,
        isDerived: Boolean = false,
        localSightings: Int = 1,
        ssidHint: String? = null,
        adapterSource: String? = null,
        obsTimestampMs: Long = 0L
    ) {
        val app = context.applicationContext ?: context
        if (!KokohoSignatures.isAuxnetEnabled(app) || !isSensorContributor(app)) return
        publishSensorReportInternal(
            app = app,
            lat = lat,
            lon = lon,
            snrDb = snrDb,
            modality = modality,
            primaryFacet = primaryFacet,
            additionalFacets = additionalFacets,
            agency = agency,
            label = label,
            propagationClass = propagationClass,
            uncertaintyRadiusM = uncertaintyRadiusM,
            isDerived = isDerived,
            localSightings = localSightings,
            ssidHint = ssidHint,
            allowInvestigativeFlush = true,
            adapterSource = adapterSource,
            obsTimestampMs = obsTimestampMs
        )
    }

    private fun publishSensorReportInternal(
        app: Context,
        lat: Double,
        lon: Double,
        snrDb: Double,
        modality: String,
        primaryFacet: String,
        additionalFacets: List<String>,
        agency: KokohoAgency,
        label: String,
        propagationClass: String,
        uncertaintyRadiusM: Double?,
        isDerived: Boolean,
        localSightings: Int,
        ssidHint: String?,
        allowInvestigativeFlush: Boolean,
        adapterSource: String? = null,
        obsTimestampMs: Long = 0L
    ) {
        val rId = roomId(app)
        val rKey = roomKey(app)
        val slot = sensorSlot(app)
        val effectiveTsMs = if (obsTimestampMs > 0L) obsTimestampMs else System.currentTimeMillis()
        val epochId = effectiveTsMs / 10_000L
        val normPrimary = KokohoSignatures.canonicalFacetKey(primaryFacet)
        val normAdditional = additionalFacets
            .map { KokohoSignatures.canonicalFacetKey(it) }
            .filter { it.isNotEmpty() && it != normPrimary }
            .distinct()
        val payload = mutableMapOf<String, Any>(
            "room_id" to rId,
            "sensor_slot" to slot,
            "sensor_lat" to lat,
            "sensor_lon" to lon,
            "snr_db" to snrDb,
            "modality" to modality,
            "primary_facet" to normPrimary,
            "additional_facets" to normAdditional,
            "category" to agency.id,
            "label" to label,
            "propagation_class" to propagationClass,
            "timestamp_ms" to effectiveTsMs,
            "epoch_id" to epochId,
            "is_derived" to isDerived,
            "local_sightings" to localSightings
        )
        if (!adapterSource.isNullOrBlank()) {
            payload["adapter_source"] = adapterSource
        }
        if (uncertaintyRadiusM != null) {
            payload["uncertainty_radius_m"] = uncertaintyRadiusM
        }
        if (!ssidHint.isNullOrBlank()) {
            payload["ssid_hint"] = ssidHint
        }
        val json = gson.toJson(payload)
        lastPublishedSensorPayloadJsonForTest = json
        val item = PendingOutboundPush(
            app = app,
            json = json,
            roomKey = rKey,
            primaryFacet = primaryFacet,
            allowInvestigativeFlush = allowInvestigativeFlush
        )
        val coalesceKey = "$modality|$normPrimary"
        val flushDelayMs = outboundCoalescer.enqueue(coalesceKey, item, System.currentTimeMillis())
        if (flushDelayMs != null) {
            scope.launch {
                if (flushDelayMs > 0L) {
                    delay(flushDelayMs)
                }
                val batch = outboundCoalescer.drainDue(System.currentTimeMillis())
                for (entry in batch) {
                    runCatching {
                        val headers = if (entry.roomKey.isNotEmpty()) mapOf("x-kokoho-room-key" to entry.roomKey) else emptyMap()
                        val envResp = executePublicOrEnvelopedPost(entry.app, "/v1/room/ingest", entry.json, extraHeaders = headers)
                        if (envResp != null && envResp.code in 200..299 && !envResp.body.isNullOrBlank()) {
                            handleRoomIngestResponse(
                                context = entry.app,
                                responseJson = envResp.body,
                                primaryFacet = entry.primaryFacet,
                                nowMs = System.currentTimeMillis(),
                                allowInvestigativeFlush = entry.allowInvestigativeFlush
                            )
                        }
                    }
                }
            }
        }
    }

    data class EncounterSliceObsWire(
        val modality: String,
        val primaryFacet: String,
        val agency: KokohoAgency = KokohoAgency.UNKNOWN,
        val label: String = "",
        val ssidHint: String? = null,
        val signalDb: Int? = null,
        val peakSignalDb: Int? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        val uncertaintyRadiusM: Double? = null,
        val timestampMs: Long = 0L,
        val additionalFacets: List<String> = emptyList(),
        val isSubmergedContext: Boolean = false
    )

    data class EncounterSliceLocalLinkWire(
        val fromEmitterKey: String,
        val toEmitterKey: String,
        val linkKind: String,
        val weight: Float
    )

    @Volatile
    internal var lastPublishedEncounterSliceJsonForTest: String? = null

    internal fun buildEncounterSlicePayloadJson(
        context: Context,
        observerLat: Double,
        observerLon: Double,
        observations: List<EncounterSliceObsWire>,
        localLinks: List<EncounterSliceLocalLinkWire> = emptyList(),
        windowMs: Long = 15_000L,
        observerAccuracyM: Double? = null,
        observerSpeedMps: Double? = null,
        observerHeadingDeg: Double? = null,
        adapterClass: String? = null,
        sliceEpochMs: Long = System.currentTimeMillis(),
        backSync: Boolean = false
    ): String {
        val app = context.applicationContext ?: context
        val slot = sensorSlot(app)
        val obsMaps = observations.take(64).map { obs ->
            val normPrimary = KokohoSignatures.canonicalFacetKey(obs.primaryFacet)
            val normAdditional = obs.additionalFacets
                .map { KokohoSignatures.canonicalFacetKey(it) }
                .filter { it.isNotEmpty() && it != normPrimary }
                .distinct()
            val m = mutableMapOf<String, Any>(
                "modality" to obs.modality,
                "primary_facet" to normPrimary,
                "category" to obs.agency.id,
                "label" to obs.label,
                "additional_facets" to normAdditional,
                "is_submerged_context" to obs.isSubmergedContext
            )
            if (!obs.ssidHint.isNullOrBlank()) m["ssid_hint"] = obs.ssidHint
            if (obs.signalDb != null) m["signal_db"] = obs.signalDb
            if (obs.peakSignalDb != null) m["peak_signal_db"] = obs.peakSignalDb
            if (obs.lat != null && obs.lat.isFinite()) m["lat"] = obs.lat
            if (obs.lon != null && obs.lon.isFinite()) m["lon"] = obs.lon
            if (obs.uncertaintyRadiusM != null && obs.uncertaintyRadiusM.isFinite()) {
                m["uncertainty_radius_m"] = obs.uncertaintyRadiusM
            }
            if (obs.timestampMs > 0L) m["timestamp_ms"] = obs.timestampMs
            m
        }
        val linkMaps = localLinks.take(64).map { lk ->
            mapOf(
                "from_emitter_key" to KokohoSignatures.canonicalFacetKey(lk.fromEmitterKey),
                "to_emitter_key" to KokohoSignatures.canonicalFacetKey(lk.toEmitterKey),
                "link_kind" to lk.linkKind,
                "weight" to lk.weight.coerceIn(0f, 1f)
            )
        }
        val payload = mutableMapOf<String, Any>(
            "sensor_slot" to slot,
            "slice_epoch_ms" to sliceEpochMs,
            "window_ms" to windowMs.coerceIn(1_000L, 60_000L),
            "observer_lat" to observerLat,
            "observer_lon" to observerLon,
            "back_sync" to backSync,
            "observations" to obsMaps,
            "local_links" to linkMaps
        )
        if (observerAccuracyM != null && observerAccuracyM.isFinite()) {
            payload["observer_accuracy_m"] = observerAccuracyM
        }
        if (observerSpeedMps != null && observerSpeedMps.isFinite()) {
            payload["observer_speed_mps"] = observerSpeedMps
        }
        if (observerHeadingDeg != null && observerHeadingDeg.isFinite()) {
            payload["observer_heading_deg"] = observerHeadingDeg
        }
        if (!adapterClass.isNullOrBlank()) {
            payload["adapter_class"] = adapterClass
        }
        return gson.toJson(payload)
    }

    /**
     * Publishes a bundled Tier-2 Encounter Slice (`/v1/room/encounter-slice`) containing co-observed
     * primary emitters, submerged context emitters, and local kinematic links. Falls back gracefully
     * to legacy `/v1/room/ingest` if connected to a pre-v0.5.3 Hub returning HTTP 404.
     */
    fun publishEncounterSliceIfEnabled(
        context: Context,
        observerLat: Double,
        observerLon: Double,
        observations: List<EncounterSliceObsWire>,
        localLinks: List<EncounterSliceLocalLinkWire> = emptyList(),
        windowMs: Long = 15_000L,
        observerAccuracyM: Double? = null,
        observerSpeedMps: Double? = null,
        observerHeadingDeg: Double? = null,
        adapterClass: String? = null,
        sliceEpochMs: Long = System.currentTimeMillis()
    ) {
        val app = context.applicationContext ?: context
        if (!KokohoSignatures.isAuxnetEnabled(app) || !isSensorContributor(app)) return
        if (observations.isEmpty() || !observerLat.isFinite() || !observerLon.isFinite()) return
        val json = buildEncounterSlicePayloadJson(
            context = app,
            observerLat = observerLat,
            observerLon = observerLon,
            observations = observations,
            localLinks = localLinks,
            windowMs = windowMs,
            observerAccuracyM = observerAccuracyM,
            observerSpeedMps = observerSpeedMps,
            observerHeadingDeg = observerHeadingDeg,
            adapterClass = adapterClass,
            sliceEpochMs = sliceEpochMs,
            backSync = false
        )
        lastPublishedEncounterSliceJsonForTest = json
        val rKey = roomKey(app)
        scope.launch {
            runCatching {
                val headers = if (rKey.isNotEmpty()) mapOf("x-kokoho-room-key" to rKey) else emptyMap()
                val envResp = executePublicOrEnvelopedPost(app, "/v1/room/encounter-slice", json, extraHeaders = headers)
                if (envResp != null && envResp.code == 404) {
                    observations.filterNot { it.isSubmergedContext }.forEach { obs ->
                        publishSensorReportInternal(
                            app = app,
                            lat = obs.lat ?: observerLat,
                            lon = obs.lon ?: observerLon,
                            snrDb = (obs.peakSignalDb ?: obs.signalDb ?: -65).toDouble(),
                            modality = obs.modality,
                            primaryFacet = obs.primaryFacet,
                            additionalFacets = obs.additionalFacets,
                            agency = obs.agency,
                            label = obs.label,
                            propagationClass = "GROUND_DIRECT",
                            uncertaintyRadiusM = obs.uncertaintyRadiusM ?: observerAccuracyM,
                            isDerived = false,
                            localSightings = 1,
                            ssidHint = obs.ssidHint,
                            allowInvestigativeFlush = true,
                            adapterSource = adapterClass,
                            obsTimestampMs = if (obs.timestampMs > 0L) obs.timestampMs else sliceEpochMs
                        )
                    }
                    return@runCatching
                }
                if (envResp != null && envResp.code in 200..299 && !envResp.body.isNullOrBlank()) {
                    val primaryFacet = observations.firstOrNull { !it.isSubmergedContext }?.primaryFacet
                        ?: observations.first().primaryFacet
                    handleRoomIngestResponse(
                        context = app,
                        responseJson = envResp.body,
                        primaryFacet = primaryFacet,
                        nowMs = System.currentTimeMillis(),
                        allowInvestigativeFlush = true
                    )
                }
            }
        }
    }

    data class BackSyncResult(
        val uploaded: Int,
        val alreadyShared: Int,
        val failed: Int,
        val totalCandidates: Int
    )

    internal fun buildBackSyncIngestPayloadJson(
        context: Context,
        obs: KokohoDatabaseV2.BackSyncObservation
    ): String {
        val app = context.applicationContext ?: context
        val rId = roomId(app)
        val slot = sensorSlot(app)
        val normPrimary = KokohoSignatures.canonicalFacetKey(obs.primaryFacet)
        val normAdditional = obs.additionalFacets
            .map { KokohoSignatures.canonicalFacetKey(it) }
            .filter { it.isNotEmpty() && it != normPrimary }
            .distinct()
        val payload = linkedMapOf<String, Any>(
            "room_id" to rId,
            "sensor_slot" to slot,
            "sensor_lat" to obs.lat,
            "sensor_lon" to obs.lon,
            "snr_db" to obs.signalDb,
            "modality" to obs.modality,
            "primary_facet" to normPrimary,
            "additional_facets" to normAdditional,
            "category" to obs.agencyCode,
            "label" to obs.label,
            "propagation_class" to obs.propagationClass,
            "timestamp_ms" to obs.timestampMs,
            "epoch_id" to (obs.timestampMs / 10_000L),
            "uncertainty_radius_m" to obs.uncertaintyRadiusM,
            "is_derived" to false,
            "local_sightings" to 1,
            "adapter_source" to "BACK_SYNC",
            "back_sync" to true
        )
        return gson.toJson(payload)
    }

    /**
     * Synchronous back-sync executor (usable directly in unit tests with a custom [postFn]).
     * Works for both seated and unseated users even when live sharing (`isSensorContributor`) is currently OFF.
     */
    internal fun runBackSyncBlocking(
        context: Context,
        windowMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        postFn: (path: String, jsonBody: String, headers: Map<String, String>) -> Pair<Int, String?>? = { path, body, headers ->
            val resp = executePublicOrEnvelopedPost(context.applicationContext ?: context, path, body, extraHeaders = headers)
            resp?.let { it.code to it.body }
        }
    ): BackSyncResult {
        val app = context.applicationContext ?: context
        if (!KokohoSignatures.isAuxnetEnabled(app)) {
            return BackSyncResult(uploaded = 0, alreadyShared = 0, failed = 0, totalCandidates = 0)
        }
        val candidates = KokohoDatabaseV2.queryBackSyncObservations(app, windowMs = windowMs, nowMs = nowMs)
        if (candidates.isEmpty()) {
            return BackSyncResult(uploaded = 0, alreadyShared = 0, failed = 0, totalCandidates = 0)
        }
        val rKey = roomKey(app)
        val headers = if (rKey.isNotEmpty()) mapOf("x-kokoho-room-key" to rKey) else emptyMap()
        var uploaded = 0
        var alreadyShared = 0
        var failed = 0
        for (obs in candidates) {
            val json = buildBackSyncIngestPayloadJson(app, obs)
            lastPublishedSensorPayloadJsonForTest = json
            val res = runCatching { postFn("/v1/room/ingest", json, headers) }.getOrNull()
            if (res == null) {
                failed++
                continue
            }
            val (code, body) = res
            val isDuplicate = code == 409 || (!body.isNullOrBlank() && runCatching {
                val obj = org.json.JSONObject(body)
                obj.optBoolean("already_shared", false) ||
                    obj.optBoolean("deduplicated", false) ||
                    obj.optBoolean("duplicate", false) ||
                    (obj.has("created") && !obj.optBoolean("created", true)) ||
                    obj.optString("status").equals("already_shared", ignoreCase = true) ||
                    obj.optString("status").equals("duplicate", ignoreCase = true)
            }.getOrDefault(false))
            when {
                isDuplicate -> alreadyShared++
                code in 200..299 -> uploaded++
                else -> failed++
            }
        }
        return BackSyncResult(
            uploaded = uploaded,
            alreadyShared = alreadyShared,
            failed = failed,
            totalCandidates = candidates.size
        )
    }

    /**
     * Asynchronously uploads local non-ephemeral observations in `[now - windowMs, now]`
     * to `/v1/room/ingest` with `"back_sync": true` for any seated user (even when live sharing is OFF).
     */
    fun backSyncRecentObservations(
        context: Context,
        windowMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        onComplete: (BackSyncResult) -> Unit
    ) {
        val app = context.applicationContext ?: context
        scope.launch {
            val result = runBackSyncBlocking(app, windowMs = windowMs, nowMs = nowMs)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                onComplete(result)
            }
        }
    }

    @Volatile private var cachedCheckinPi: PendingIntent? = null
    @Volatile private var lastScheduledAlarmAtMs: Long = 0L

    private fun getOrCreateCheckinPendingIntent(context: Context): PendingIntent {
        cachedCheckinPi?.let { return it }
        val app = context.applicationContext
        return PendingIntent.getBroadcast(
            app,
            48222,
            Intent(app, AuxnetCheckinReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ).also { cachedCheckinPi = it }
    }

    fun schedulePeriodicCheckin(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastScheduledAlarmAtMs < 60_000L) return
        lastScheduledAlarmAtMs = now
        val app = context.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = getOrCreateCheckinPendingIntent(app)
        val triggerAt = now + CHECKIN_INTERVAL_MS
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    internal fun cancelPeriodicCheckin(context: Context) {
        lastScheduledAlarmAtMs = 0L
        val app = context.applicationContext ?: context
        val am = app.getSystemService(AlarmManager::class.java)
        val pi = cachedCheckinPi ?: PendingIntent.getBroadcast(
            app,
            48222,
            Intent(app, AuxnetCheckinReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        cachedCheckinPi = null
        if (pi != null) {
            runCatching { am?.cancel(pi) }
            runCatching { pi.cancel() }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun clearCachedCheckinPiForTest() {
        cachedCheckinPi = null
    }

    fun triggerPanicAlert(
        context: Context,
        panicId: String,
        lat: Double,
        lon: Double,
        hexId: String,
        flags: List<String>,
        originatorToken: String
    ): RemotePanicAlert? = runCatching {
        val body = gson.toJson(
            mapOf(
                "panic_id" to panicId,
                "lat" to lat,
                "lon" to lon,
                "hex_id" to hexId,
                "flags" to flags,
                "originator_token" to originatorToken
            )
        )
        val resp = executePublicOrEnvelopedPost(context.applicationContext ?: context, "/v1/panic/trigger", body)
        if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
            gson.fromJson(resp.body, PanicSingleResponse::class.java)?.panic?.also { p ->
                val next = latestActivePanics.filterNot { it.panicId == p.panicId } + p
                latestActivePanics = next
                org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishPanicUpdate(p, context)
            }
        } else null
    }.getOrNull()

    fun upgradePanicAlert(
        context: Context,
        panicId: String,
        agency: String,
        entityType: String,
        summary: String,
        details: String,
        originatorToken: String = ""
    ): RemotePanicAlert? = runCatching {
        val body = gson.toJson(
            mapOf(
                "agency" to agency,
                "entity_type" to entityType,
                "summary" to summary,
                "details" to details,
                "originator_token" to originatorToken
            )
        )
        val resp = executePublicOrEnvelopedPost(context.applicationContext ?: context, "/v1/panic/$panicId/upgrade", body)
        if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
            gson.fromJson(resp.body, PanicSingleResponse::class.java)?.panic?.also { p ->
                latestActivePanics = latestActivePanics.filterNot { it.panicId == p.panicId } + p
                org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishPanicUpdate(p, context)
            }
        } else null
    }.getOrNull()

    fun votePanicAllClear(
        context: Context,
        panicId: String,
        voterId: String
    ): RemotePanicAlert? = runCatching {
        val body = gson.toJson(mapOf("voter_id" to voterId))
        val resp = executePublicOrEnvelopedPost(context.applicationContext ?: context, "/v1/panic/$panicId/all-clear", body)
        if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
            gson.fromJson(resp.body, PanicSingleResponse::class.java)?.panic?.also { p ->
                latestActivePanics = if (p.status == "ACTIVE") {
                    latestActivePanics.filterNot { it.panicId == p.panicId } + p
                } else {
                    latestActivePanics.filterNot { it.panicId == p.panicId }
                }
                org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishPanicUpdate(p, context)
            }
        } else null
    }.getOrNull()

    fun retractPanicFalseAlarm(
        context: Context,
        panicId: String,
        originatorToken: String
    ): RemotePanicAlert? = runCatching {
        val body = gson.toJson(mapOf("originator_token" to originatorToken))
        val resp = executePublicOrEnvelopedPost(context.applicationContext ?: context, "/v1/panic/$panicId/false-alarm", body)
        if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
            gson.fromJson(resp.body, PanicSingleResponse::class.java)?.panic?.also { p ->
                latestActivePanics = latestActivePanics.filterNot { it.panicId == p.panicId } + p
                org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishPanicUpdate(p, context)
            }
        } else null
    }.getOrNull()

    fun refreshActivePanicsAsync(context: Context, onUpdated: (() -> Unit)? = null) {
        val app = context.applicationContext ?: context
        scope.launch {
            val res = runCatching {
                val resp = executePublicOrEnvelopedGet(app, "/v1/panic/active")
                if (resp != null && resp.code in 200..299 && !resp.body.isNullOrBlank()) {
                    gson.fromJson(resp.body, PanicListResponse::class.java)?.panics
                } else null
            }.getOrNull()
            if (res != null) {
                latestActivePanics = res
                org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishPanics(res, app)
                if (onUpdated != null) {
                    kotlinx.coroutines.withContext(Dispatchers.Main) { onUpdated() }
                }
            }
        }
    }

    // ---- Unified Hub Search (`GET /v1/search` and `/v1/hub/search`) ------------------------------

    data class HubSearchProperty(
        val apn: String = "",
        val address: String = "",
        val owner: String = "",
        @SerializedName("parcel_type") val parcelType: String = "",
        @SerializedName("use_code") val useCode: String = "",
        val jurisdiction: String = "",
        val zoning: String = "",
        val acres: Double? = null,
        val lat: Double = Double.NaN,
        val lon: Double = Double.NaN
    ) {
        fun hasValidCoordinates(): Boolean = lat.isFinite() && lon.isFinite()
    }

    data class HubSearchItem(
        @SerializedName("item_kind") val itemKind: String = "",
        val id: String = "",
        val title: String = "",
        val subtitle: String = "",
        val meta: String = "",
        @SerializedName("agency_code") val agencyCode: String = "",
        val lat: Double? = null,
        val lon: Double? = null,
        val property: HubSearchProperty? = null
    ) {
        val isProperty: Boolean get() = itemKind.equals("PROPERTY", ignoreCase = true)

        fun resolvedProperty(): HubSearchProperty? {
            if (!isProperty) return property
            val p = property
            val apn = p?.apn?.takeIf { it.isNotBlank() }
                ?: id.removePrefix("parcel:").trim()
            val pLat = p?.lat?.takeIf { it.isFinite() } ?: lat ?: Double.NaN
            val pLon = p?.lon?.takeIf { it.isFinite() } ?: lon ?: Double.NaN
            return HubSearchProperty(
                apn = apn,
                address = p?.address?.takeIf { it.isNotBlank() } ?: title,
                owner = p?.owner.orEmpty(),
                parcelType = p?.parcelType.orEmpty(),
                useCode = p?.useCode.orEmpty(),
                jurisdiction = p?.jurisdiction.orEmpty(),
                zoning = p?.zoning.orEmpty(),
                acres = p?.acres?.takeIf { it.isFinite() && it > 0.0 },
                lat = pLat,
                lon = pLon
            )
        }
    }

    private data class CachedPropertySearch(
        val items: List<HubSearchItem>,
        val fetchedAtMs: Long
    )

    private const val PROPERTY_SEARCH_CACHE_TTL_MS = 30_000L
    private val propertySearchCacheLock = Any()
    private val propertySearchCache = object : LinkedHashMap<String, CachedPropertySearch>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPropertySearch>?): Boolean =
            size > 32
    }

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var hubSearchOverrideForTest: ((String) -> List<HubSearchItem>)? = null

    internal fun clearPropertySearchCacheForTest() {
        synchronized(propertySearchCacheLock) { propertySearchCache.clear() }
    }

    /**
     * Parses a JSON response from `GET /v1/search` or `GET /v1/hub/search` (top-level JSON array
     * or object wrapper containing `items` / `results`) into typed [HubSearchItem] records.
     */
    fun parseHubSearchResponse(rawJson: String): List<HubSearchItem> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val arr = runCatching {
            if (trimmed.startsWith("[")) {
                org.json.JSONArray(trimmed)
            } else {
                val obj = org.json.JSONObject(trimmed)
                obj.optJSONArray("items") ?: obj.optJSONArray("results") ?: org.json.JSONArray()
            }
        }.getOrNull() ?: return emptyList()

        fun optCleanStr(obj: org.json.JSONObject, key: String): String {
            if (!obj.has(key) || obj.isNull(key)) return ""
            val v = obj.optString(key, "").trim()
            return if (v.equals("null", ignoreCase = true)) "" else v
        }

        fun optFiniteDouble(obj: org.json.JSONObject, key: String): Double? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val v = obj.optDouble(key, Double.NaN)
            return if (v.isFinite()) v else null
        }

        val out = ArrayList<HubSearchItem>(arr.length())
        for (i in 0 until arr.length()) {
            val itemObj = arr.optJSONObject(i) ?: continue
            val itemKind = optCleanStr(itemObj, "item_kind")
            val id = optCleanStr(itemObj, "id")
            val title = optCleanStr(itemObj, "title")
            val subtitle = optCleanStr(itemObj, "subtitle")
            val meta = optCleanStr(itemObj, "meta")
            val agencyCode = optCleanStr(itemObj, "agency_code")
            val lat = optFiniteDouble(itemObj, "lat")
            val lon = optFiniteDouble(itemObj, "lon")
            val propObj = itemObj.optJSONObject("property")
            val prop = propObj?.let { p ->
                HubSearchProperty(
                    apn = optCleanStr(p, "apn"),
                    address = optCleanStr(p, "address"),
                    owner = optCleanStr(p, "owner"),
                    parcelType = optCleanStr(p, "parcel_type"),
                    useCode = optCleanStr(p, "use_code"),
                    jurisdiction = optCleanStr(p, "jurisdiction"),
                    zoning = optCleanStr(p, "zoning"),
                    acres = optFiniteDouble(p, "acres")?.takeIf { it > 0.0 },
                    lat = optFiniteDouble(p, "lat") ?: lat ?: Double.NaN,
                    lon = optFiniteDouble(p, "lon") ?: lon ?: Double.NaN
                )
            }
            out += HubSearchItem(
                itemKind = itemKind,
                id = id,
                title = title,
                subtitle = subtitle,
                meta = meta,
                agencyCode = agencyCode,
                lat = lat,
                lon = lon,
                property = prop
            )
        }
        return out
    }

    /**
     * Queries Hub `GET /v1/search?q=...&kinds=PROPERTY` (falling back to `/v1/hub/search` on 404)
     * synchronously on the caller's background thread, returning `PROPERTY` items (address, owner,
     * APN, zoning, acres, property type, coordinates) with a short 30-second in-memory LRU cache.
     */
    fun searchHubProperties(
        context: Context,
        query: String,
        limit: Int = 25
    ): List<HubSearchItem> {
        val clean = query.trim()
        if (clean.length < 2) return emptyList()
        hubSearchOverrideForTest?.let { hook ->
            return hook(clean).filter { it.isProperty }.take(limit)
        }
        val cacheKey = clean.lowercase(java.util.Locale.US)
        val nowMs = System.currentTimeMillis()
        synchronized(propertySearchCacheLock) {
            val cached = propertySearchCache[cacheKey]
            if (cached != null && nowMs - cached.fetchedAtMs <= PROPERTY_SEARCH_CACHE_TTL_MS) {
                return cached.items.take(limit)
            }
        }
        val app = context.applicationContext ?: context
        val encoded = runCatching { java.net.URLEncoder.encode(clean, "UTF-8") }.getOrDefault(clean)
        val primaryResp = executePublicOrEnvelopedGet(app, "/v1/search?q=$encoded&kinds=PROPERTY&limit=$limit")
        val resp = if (primaryResp != null && primaryResp.code == 404) {
            executePublicOrEnvelopedGet(app, "/v1/hub/search?q=$encoded&kinds=PROPERTY&limit=$limit")
        } else {
            primaryResp
        }
        if (resp == null || resp.code !in 200..299 || resp.body.isNullOrBlank()) {
            return emptyList()
        }
        val items = parseHubSearchResponse(resp.body).filter { it.isProperty }
        synchronized(propertySearchCacheLock) {
            propertySearchCache[cacheKey] = CachedPropertySearch(items, nowMs)
        }
        return items.take(limit)
    }
}
