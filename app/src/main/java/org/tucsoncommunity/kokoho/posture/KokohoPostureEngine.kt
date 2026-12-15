package org.tucsoncommunity.kokoho.posture

import android.content.Context
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Central posture orchestrator and facade coordinating Kokoho's modular sensor evaluation,
 * spatial localization, aircraft caution, `kokoho-graph` fusion, entity reconciliation,
 * snapshot publishing, query projections, and epistemic migrations.
 */
object KokohoPostureEngine {

    const val MIGRATION_V1446_EPISTEMIC_REBUILD = "migration_v1446_epistemic_rebuild_r4"


    internal const val COLOCATION_WINDOW_MS = 15_000L
    internal const val COLOCATION_MAX_DIST_M = 100.0
    internal const val KIT_FUSION_MAX_DIST_M = 80.0
    /** Minimum GPS spread (meters) across client observations before transitioning from a user-centered distance circle to an approximated source circle. */
    const val MIN_TRIANGULATION_BASELINE_M = 60.0
    /** Minimum 2D cross-track spread (meters) perpendicular to the travel line before collapsing a 1D road drive into a 2D approximated position. */
    internal const val MIN_2D_CROSS_TRACK_M = 25.0
    /** Maximum uncertainty radius (meters) at which an approximated circle is considered narrow enough to show a point dot. */
    const val PINPOINT_POINT_RADIUS_M = 25

    /** Strips legacy `"+ Operator"` / `"[Drone Operator]"` suffixes from drone display titles and summaries. */

    data class ExtractedDroneTelemetry(
        val operatorLat: Double?,
        val operatorLon: Double?,
        val altFtAgl: Int?,
        val headingDeg: Double?,
        val isDroneFacet: Boolean
    )

    data class SpatialSample(
        var lat: Double,
        var lon: Double,
        var signalDb: Int,
        var estDistanceM: Int,
        var timestampMs: Long
    )

    data class TriangulationResult(
        val centerLat: Double?,
        val centerLon: Double?,
        val estimatedDistanceM: Int,
        val uncertaintyRadiusM: Int,
        val spatialConfidence: Int,
        val isApproximatedPosition: Boolean,
        val isPinpointed: Boolean,
        val isClosing: Boolean,
        val sampleCount: Int = 1
    )

    internal data class CachedTriangulation(
        val sampleCount: Int,
        val lastLat: Double,
        val lastLon: Double,
        val lastSignalDb: Int,
        val result: TriangulationResult,
        val peakSignalDb: Int = lastSignalDb
    )

    data class RawSensorReportCandidate(
        val facetKey: String,
        val rawLat: Double,
        val rawLon: Double,
        val signalDb: Double,
        val modality: String,
        val additionalFacets: List<String>,
        val agency: KokohoAgency,
        val label: String,
        val propClass: String,
        val uncertaintyRadiusM: Double?,
        val isDerived: Boolean,
        val localSightings: Int,
        val ssidHint: String?,
        val isFlagged: Boolean = true,
        val obsTimestampMs: Long = 0L,
        val tier: KokohoSignatures.WatchlistTier = KokohoSignatures.WatchlistTier.TIER_A,
        val rssiCorr: Double? = null,
        val tpmsDisambig: String? = null,
        val adapterSource: String = "INTERNAL_WIFI",
        val uptimeMs: Long? = null,
        val epochId: Long = if (obsTimestampMs > 0L) obsTimestampMs / 10_000L else 0L
    )

    internal data class PeakCpaAnchor(
        val lat: Double,
        val lon: Double,
        val peakNormalizedDb: Int,
        val radiusM: Int,
        val timestampMs: Long
    )

    internal data class RemoteHubEntityMeta(
        val uuid: String,
        val lat: Double?,
        val lon: Double?,
        val sigmaM: Double,
        val externalObserverCount: Int,
        val observerCount: Int,
        val updatedAtMs: Long,
        val canonicalKeys: Set<String>
    )

    const val USB_WIFI_GAIN_OFFSET_DB = -10


    internal data class LastRawReportState(
        val atMs: Long,
        val lat: Double,
        val lon: Double,
        val signalDb: Double,
        val lastObsTsMs: Long = 0L
    )

    internal data class CoMovingTrackState(
        val lastLat: Double,
        val lastLon: Double,
        val lastHeadingDeg: Double,
        val lastTrailDistM: Double,
        val updatedAtMs: Long
    )

    internal data class LrrpRadioFix(
        val pos: org.tucsoncommunity.kokoho.sdr.P25Tsbk.Position,
        val hz: Long?,
        val nac: Int?,
        val atMs: Long
    )

    internal val spatialHistory = ConcurrentHashMap<String, MutableList<SpatialSample>>()
    internal val triangulationCache = ConcurrentHashMap<String, CachedTriangulation>()
    internal val coMovingState = ConcurrentHashMap<String, CoMovingTrackState>()
    internal val localThreatCache = ConcurrentHashMap<String, EvaluatedThreat>()
    internal val seenRemoteIdDroneMacs = ConcurrentHashMap.newKeySet<String>()
    internal val lastHeardByLocalHardwareAtMs = ConcurrentHashMap<String, Long>()
    @Volatile
    internal var lastSdrDisconnectAtMs: Long = 0L
    internal val usbWifiDisconnectedAtByMac = ConcurrentHashMap<String, Long>()
    internal val priorPeakRssiByUuid = ConcurrentHashMap<String, Int>()
    internal val firstObsCoordsByUuid = ConcurrentHashMap<String, Pair<Double, Double>>()
    internal val settledGraphCoordsByUuid = ConcurrentHashMap<String, Pair<Double, Double>>()
    internal val peakCpaByUuid = ConcurrentHashMap<String, PeakCpaAnchor>()
    internal val lrrpRadioFixes = ConcurrentHashMap<Int, LrrpRadioFix>()
    internal val lastSharedAtByUuid = ConcurrentHashMap<String, Long>()
    internal val lastRawReportByFacet = ConcurrentHashMap<String, LastRawReportState>()
    internal val graphToPostureUuidMap = ConcurrentHashMap<String, String>()
    internal val disconfirmedLocalUuids: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile
    internal var lastPostureColor: PostureColor = PostureColor.GREEN
    @Volatile
    internal var lastEvaluateNowMs: Long = 0L
    @Volatile
    internal var lastEvaluateCompletedWallMs: Long = 0L
    @Volatile
    internal var latestSnapshot: PostureSnapshot? = null
    @Volatile
    internal var latestSnapshotWindow: KokohoSignatures.MapTimeWindow? = null
    @Volatile
    internal var latestRawObservationsSnapshot: List<RawSensorReportCandidate> = emptyList()

    internal val evalLock = Any()
    internal val inEvaluateOnThread = ThreadLocal<Boolean>()
    internal val _snapshotFlow = kotlinx.coroutines.flow.MutableStateFlow<PostureSnapshot?>(null)
    val snapshotFlow: kotlinx.coroutines.flow.StateFlow<PostureSnapshot?> get() = _snapshotFlow

    internal val postureWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-posture-worker").apply { isDaemon = true }
    }
    internal val enrichmentWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-enrich-worker").apply { isDaemon = true }
    }
    internal val evalQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    internal var pendingEvalContext: Context? = null

    internal val MOTOROLA_APX_PORTABLE_REGEX =
        Regex("(?i)\\b(MOTOROLA\\s+SOLUTIONS|APX|XL-?200P|XL-?185P)\\b")
    internal val AXON_NON_NET_REGEX =
        Regex("\\b(axon|taser)\\b(?!\\s+networks)", RegexOption.IGNORE_CASE)

    internal fun isSynchronousTestEnv(): Boolean {
        val fp = android.os.Build.FINGERPRINT
        if (fp == null || fp.contains("robolectric", ignoreCase = true)) return true
        return runCatching { android.os.Looper.getMainLooper() == null }.getOrDefault(true)
    }

    fun peekLatestSnapshot(): PostureSnapshot? = latestSnapshot

    internal const val NON_URGENT_EVAL_COALESCE_MS = 1_500L
    internal const val STATIONARY_QUIET_EVAL_COALESCE_MS = 45_000L

    internal fun shouldCoalesceNonUrgentEval(
        elapsedMs: Long,
        hasSnapshot: Boolean,
        isStationary: Boolean = false,
        hasActiveThreats: Boolean = true
    ): Boolean {
        if (!hasSnapshot) return false
        val floorMs = if (isStationary && !hasActiveThreats) {
            STATIONARY_QUIET_EVAL_COALESCE_MS
        } else {
            NON_URGENT_EVAL_COALESCE_MS
        }
        return elapsedMs in 0L..floorMs
    }

    fun requestEvaluationAsync(context: Context, urgent: Boolean = false) {
        val appCtx = context.applicationContext ?: context
        pendingEvalContext = appCtx
        if (!urgent) {
            val snap = latestSnapshot
            val elapsed = System.currentTimeMillis() - lastEvaluateCompletedWallMs
            val isStationary = org.tucsoncommunity.kokoho.runtime.KokohoRuntime.travelModeFlow.value ==
                org.tucsoncommunity.kokoho.capture.TravelMode.STOPPED
            val hasActiveThreats = snap != null && snap.activeThreats.isNotEmpty()
            if (shouldCoalesceNonUrgentEval(elapsed, snap != null, isStationary, hasActiveThreats)) return
        }
        if (evalQueued.compareAndSet(false, true)) {
            postureWorker.execute {
                do {
                    evalQueued.set(false)
                    val ctx = pendingEvalContext ?: break
                    val snap = runCatching { evaluate(ctx) }.getOrNull()
                    if (snap != null && (urgent || snap.posture == PostureColor.GREEN)) {
                        runCatching {
                            org.tucsoncommunity.kokoho.util.NotificationHelper.updateServiceNotification(
                                ctx,
                                precomputedSnapshot = snap,
                                force = urgent
                            )
                        }
                    }
                } while (evalQueued.get())
            }
        }
    }
    @Volatile
    internal var cachedFallbackLocation: android.location.Location? = null
    @Volatile
    internal var cachedFallbackLocationAtMs: Long = 0L

    internal const val LOCAL_RF_ONLY_CACHE_TTL_MS = 24 * 3_600_000L
    internal const val LOCAL_SENSOR_CACHE_TTL_MS = 24 * 3_600_000L
    internal const val LOCAL_AIRCRAFT_CACHE_TTL_MS = 5 * 60_000L
    const val LIVE_AIRCRAFT_MAX_AGE_MS = 5 * 60_000L
    const val LIVE_AIRCRAFT_HEAD_MAX_AGE_MS = 10 * 60_000L
    internal const val LOCAL_TRIANGULATION_DECAY_MS = 45 * 60_000L
    internal const val KIT_FUSION_WINDOW_MS = 15_000L

    /** Minimum uncertainty radius (meters): 200 ft ≈ 61 m: before a wide uncorroborated circle is jittered. */
    const val WIDE_CIRCLE_JITTER_MIN_M = 61

    /**
     * Spatial jitter has been deprecated in favor of exact accuracy; privacy is governed explicitly by
     * toggling Sharing ON / paused in the top header. Always returns exact `(lat, lon)`.
     */
    @Suppress("UNUSED_PARAMETER")
    fun deriveJitteredCenter(uuid: String, lat: Double, lon: Double, radiusM: Int): Pair<Double, Double> =
        lat to lon

    /** Deterministic UUIDv5 matching kokoho-hub's namespace. */
    internal val KOKOHO_NS = byteArrayOf(
        0x6b, 0x6f, 0x6b, 0x6f, 0x68, 0x6f, 0x2d, 0x74,
        0x63, 0x6f, 0x2d, 0x61, 0x75, 0x78, 0x6e, 0x74
    )

    fun deterministicUuidV5(canonicalFacetKey: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(KOKOHO_NS)
        md.update(canonicalFacetKey.toByteArray(StandardCharsets.UTF_8))
        val hash = md.digest()
        val b = hash.copyOf(16)
        b[6] = ((b[6].toInt() and 0x0f) or 0x50).toByte()
        b[8] = ((b[8].toInt() and 0x3f) or 0x80.toInt()).toByte()
        return "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x".format(
            b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
            b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]
        )
    }

    fun clearLocalState() {
        spatialHistory.clear()
        triangulationCache.clear()
        coMovingState.clear()
        localThreatCache.clear()
        seenRemoteIdDroneMacs.clear()
        lastHeardByLocalHardwareAtMs.clear()
        priorPeakRssiByUuid.clear()
        firstObsCoordsByUuid.clear()
        settledGraphCoordsByUuid.clear()
        peakCpaByUuid.clear()
        lrrpRadioFixes.clear()
        org.tucsoncommunity.kokoho.sdr.TpmsLog.clear()
        CoMovingTpmsTracker.clear()
        RecentSignalRingBuffer.clear()
        KinematicPrivacyGate.reset()
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.resetForTest()
        KokohoGraphBridge.reset()
        graphToPostureUuidMap.clear()
        disconfirmedLocalUuids.clear()
        KokohoEntityLedger.clearAll()
        KokohoSightingsStore.clearAll()
        PostureAlertSubscriber.reset()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoSignatures.invalidateSignatureMemoCaches()
        lastSharedAtByUuid.clear()
        lastRawReportByFacet.clear()
        lastPostureColor = PostureColor.GREEN
        lastEvaluateNowMs = 0L
        lastEvaluateCompletedWallMs = 0L
        latestSnapshot = null
        _snapshotFlow.value = null
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.clearPostureState()
        latestSnapshotWindow = null
        latestRawObservationsSnapshot = emptyList()
        PoliceAircraft.clearAirborneTrailsForTest()
        if (!ScanForegroundService.isRunning) {
            ScanForegroundService.setLastFixForTest(null)
        }
        cachedFallbackLocation = null
        cachedFallbackLocationAtMs = 0L
    }

    fun recentPinpointFlightTrack4D(
        keyOrUuid: String,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = 90 * 60_000L
    ): List<PoliceAircraft.FlightFix> = PoliceAircraft.recentFlightFixes4D(keyOrUuid, nowMs, maxAgeMs)

    internal fun latestRawObservationsForTest(): List<RawSensorReportCandidate> = latestRawObservationsSnapshot

    /** Non-recursive lookup of an entity's evidence facets and hardwareIdentifier when a report is saved on it. */
    fun peekThreatFacets(context: Context?, keyOrUuid: String): Pair<List<String>, String?> {
        val norm = KokohoSignatures.normalizeEntityId(keyOrUuid)
        val local = localThreatCache[norm] ?: (if (context != null) KokohoEntityLedger.findByUuid(context, norm) else null)
        if (local != null) {
            return local.evidenceSources.map { it.facetKey } to local.hardwareIdentifier
        }
        val remote = KokohoHubClient.activeObjects(System.currentTimeMillis(), KokohoSignatures.MapTimeWindow.HEAT.windowMs)
            .firstOrNull { it.uuid.equals(norm, ignoreCase = true) }
        if (remote != null) {
            val facets = remote.classification.evidenceSources.map { it.facetKey }
            return facets to facets.firstOrNull()
        }
        return emptyList<String>() to null
    }

    /** Immediately updates matching cached threats in RAM when a confirmation arrives. */
    fun applyConfirmedAgencyInMemory(
        entityUuid: String?,
        expandedFacets: Set<String>,
        agency: KokohoAgency
    ) {
        val normUuid = entityUuid?.takeIf { it.isNotBlank() }?.let { KokohoSignatures.normalizeEntityId(it) }
        val upperFacets = expandedFacets.map { it.trim().uppercase(Locale.US) }.filter { it.isNotEmpty() }.toSet()
        if (normUuid == null && upperFacets.isEmpty()) return
        for ((uid, existing) in localThreatCache.entries.toList()) {
            val matchUuid = normUuid != null && uid.equals(normUuid, ignoreCase = true)
            val matchHw = !matchUuid && upperFacets.isNotEmpty() && run {
                val hw = existing.hardwareIdentifier?.trim().orEmpty()
                val hwHit = hw.isNotEmpty() && (
                    hw.uppercase(Locale.US) in upperFacets ||
                        KokohoWitnessStore.expandConfirmedHardwareKeys(listOf(hw), null)
                            .any { it.uppercase(Locale.US) in upperFacets }
                    )
                hwHit || existing.evidenceSources.any { b ->
                    val fk = b.facetKey.trim()
                    fk.isNotEmpty() && (
                        fk.uppercase(Locale.US) in upperFacets ||
                            KokohoWitnessStore.expandConfirmedHardwareKeys(listOf(fk), null)
                                .any { it.uppercase(Locale.US) in upperFacets }
                        )
                }
            }
            if (!matchUuid && !matchHw) continue
            val base = existing.copy(
                agency = agency,
                classificationConfidence = 100,
                overallConfidence = 100,
                epistemicStatus = "CONFIRMED"
            )
            localThreatCache[uid] = base.copy(label = KokohoTitleFormatter.formatHighestOrderTitle(base, null))
        }
    }

    fun clearRamOnlyForTest() {
        spatialHistory.clear()
        triangulationCache.clear()
        coMovingState.clear()
        localThreatCache.clear()
        seenRemoteIdDroneMacs.clear()
        lastHeardByLocalHardwareAtMs.clear()
        priorPeakRssiByUuid.clear()
        firstObsCoordsByUuid.clear()
        settledGraphCoordsByUuid.clear()
        peakCpaByUuid.clear()
        lrrpRadioFixes.clear()
        org.tucsoncommunity.kokoho.sdr.TpmsLog.clear()
        CoMovingTpmsTracker.clear()
        RecentSignalRingBuffer.clear()
        KinematicPrivacyGate.reset()
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.resetForTest()
        KokohoGraphBridge.reset()
        graphToPostureUuidMap.clear()
        disconfirmedLocalUuids.clear()
        PostureAlertSubscriber.reset()
        lastEvaluateNowMs = 0L
        lastEvaluateCompletedWallMs = 0L
        latestSnapshot = null
        _snapshotFlow.value = null
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.clearPostureState()
        latestSnapshotWindow = null
        latestRawObservationsSnapshot = emptyList()
        PoliceAircraft.clearAirborneTrailsForTest()
        if (!ScanForegroundService.isRunning) {
            ScanForegroundService.setLastFixForTest(null)
        }
        cachedFallbackLocation = null
        cachedFallbackLocationAtMs = 0L
    }

    /**
     * Ingests an actual hardware GPS coordinate transmitted by a P25 radio over Motorola LRRP (`P25Pdu`).
     * Validated by CRC-9, OP25 packet CRC-32, and IPv4 header checksum before reaching here.
     */
    fun ingestP25RadioGps(
        context: Context?,
        pos: org.tucsoncommunity.kokoho.sdr.P25Tsbk.Position,
        hz: Long? = null,
        nac: Int? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (pos.radio <= 0) return
        if (pos.lat !in -90.0..90.0 || pos.lon !in -180.0..180.0) return
        if (abs(pos.lat) < 0.001 && abs(pos.lon) < 0.001) return
        lrrpRadioFixes[pos.radio] = LrrpRadioFix(pos, hz, nac, nowMs)
        lastEvaluateNowMs = 0L
        lastEvaluateCompletedWallMs = 0L
        if (context != null) {
            if (isSynchronousTestEnv()) {
                runCatching { evaluate(context, nowMs) }
            } else {
                requestEvaluationAsync(context, urgent = true)
            }
        }
    }

    /** Returns the cached snapshot if evaluated within [maxAgeMs], otherwise evaluates fresh. */
    fun latestOrEvaluate(context: Context, maxAgeMs: Long = 3_000L): PostureSnapshot {
        val now = System.currentTimeMillis()
        val snap = latestSnapshot
        if (snap != null && (abs(now - lastEvaluateNowMs) <= maxAgeMs || (now - lastEvaluateCompletedWallMs) in 0L..maxAgeMs)) {
            return snap
        }
        return evaluate(context, now)
    }

    /**
     * Zero-I/O UI-thread snapshot (`< 5ms`) for immediate MapFragment icon rendering on tab switch,
     * reading strictly from in-memory caches ([latestSnapshot], [localThreatCache], [KokohoEntityLedger.peekMemoryMirrorWithinWindow],
     * and [KokohoHubClient.activeObjects]) before background [evaluate] runs.
     */

    fun onSdrDisconnected(nowMs: Long = System.currentTimeMillis()) {
        lastSdrDisconnectAtMs = nowMs
        lastEvaluateNowMs = 0L
        latestSnapshot = null
        latestSnapshotWindow = null
        cachedFallbackLocation = null
        cachedFallbackLocationAtMs = 0L
    }

    /**
     * Non-destructively marks USB Wi-Fi hardware disconnected for MACs only heard via external
     * USB Wi-Fi (never wiping logs or Map history).
     */
    fun onUsbWifiDisconnected(usbExclusiveMacs: Set<String>, nowMs: Long = System.currentTimeMillis()) {
        for (rawMac in usbExclusiveMacs) {
            val norm = KokohoSignatures.normalizeMac(rawMac)
            if (norm.isNotEmpty()) {
                usbWifiDisconnectedAtByMac[norm] = nowMs
            }
        }
        lastEvaluateNowMs = 0L
        latestSnapshot = null
        latestSnapshotWindow = null
    }

    internal fun clearExternalSensorDisconnectStateForTests() {
        lastSdrDisconnectAtMs = 0L
        usbWifiDisconnectedAtByMac.clear()
    }

    internal fun isDisconnectedExternalSensorThreat(threat: EvaluatedThreat): Boolean {
        if (threat.evidenceSources.isEmpty()) return false
        val sdrOnly = threat.evidenceSources.all {
            it.kind.startsWith("RF_") || it.kind == "P25_UNIT" || it.kind == "TPMS_CHASSIS"
        }
        if (sdrOnly) {
            val sdrDisc = lastSdrDisconnectAtMs
            if (sdrDisc > 0L && threat.updatedAtMs <= sdrDisc) return true
        }
        val wifiOrDroneOnly = threat.evidenceSources.all {
            it.kind.startsWith("WIFI_") ||
                it.kind == "REMOTE_ID_UAS" ||
                it.kind == "REMOTE_ID_OP" ||
                it.kind == "TACTICAL_DRONE_OUI"
        }
        if (wifiOrDroneOnly && usbWifiDisconnectedAtByMac.isNotEmpty()) {
            val candidateMacs = buildList {
                threat.hardwareIdentifier?.let { add(it) }
                for (ev in threat.evidenceSources) {
                    val fk = ev.facetKey.trim()
                    if (fk.startsWith("hw:mac:", ignoreCase = true) || fk.startsWith("uas:mac:", ignoreCase = true)) {
                        add(fk.substringAfterLast(':'))
                    } else if (fk.count { it == ':' } == 5) {
                        add(fk)
                    }
                }
            }
            for (raw in candidateMacs) {
                val norm = KokohoSignatures.normalizeMac(raw)
                val discAt = usbWifiDisconnectedAtByMac[norm] ?: continue
                if (threat.updatedAtMs <= discAt) return true
            }
        }
        return false
    }

    internal fun resolveUserLocation(context: Context, refNowMs: Long = System.currentTimeMillis()): android.location.Location? {
        val now = refNowMs
        org.tucsoncommunity.kokoho.ui.MapGps.best(
            listOf(
                ScanForegroundService.lastFix
            ),
            now
        )?.takeIf { abs(now - it.time) <= 15 * 60_000L }?.let { return it }
        ScanForegroundService.lastFix?.let { return it }
        if (cachedFallbackLocation != null && now - cachedFallbackLocationAtMs < 10_000L) {
            return cachedFallbackLocation
        }
        cachedFallbackLocationAtMs = now
        val lm = runCatching {
            context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
        }.getOrNull() ?: return null
        val providers = runCatching { lm.getProviders(true) }.getOrNull().orEmpty().ifEmpty {
            listOf(
                android.location.LocationManager.GPS_PROVIDER,
                android.location.LocationManager.NETWORK_PROVIDER
            )
        }
        val candidates = providers
            .mapNotNull { provider -> runCatching { lm.getLastKnownLocation(provider) }.getOrNull() }
            .filter { abs(now - it.time) <= 15 * 60_000L }
        val resolved = org.tucsoncommunity.kokoho.ui.MapGps.pick(candidates, now)
        cachedFallbackLocation = resolved
        return resolved
    }

    /**
     * Immediately evicts disconfirmed stationary/ISP/False-Positive entity UUIDs (and any mapped posture UUIDs)
     * from RAM caches and SQLite `ledger.db` so disconfirmed blips leave zero ghosts.
     */

    internal const val UNLOCATED_LOCAL_CACHE_TTL_MS = 3 * 60_000L
    const val TRANSIENT_PASSBY_SILENCE_MS = 150_000L
    const val SUSPICIOUS_TRANSIENT_EVICT_MS = 180_000L


    const val AIRCRAFT_NEARBY_DIRECT_MAX_M = 2_414

    /** Unified default aircraft alert distance: 3 miles (4,828 m) (flattened with direct/entering airspace). */
    const val AIRCRAFT_NEARBY_CIRCLING_MAX_M = 4_828


    const val MONITOR_GROUND_NEARBY_MAX_EDGE_M = 1_050.0
    const val MONITOR_GROUND_NEARBY_MAX_CENTER_M = 1_200
    const val MONITOR_STALE_GROUND_NEARBY_MAX_CENTER_M = 450
    const val MONITOR_UNCORROBORATED_LOCAL_MAX_AGE_MS = 60_000L

    /** Wide-area air-to-ground RF detections alert Monitor and Notifications within 1.5 mi (2,414 m) nearest edge and 2.5 mi (4,023 m) center. */
    const val MONITOR_AIR_RF_NEARBY_MAX_EDGE_M = 2_414.0
    const val MONITOR_AIR_RF_NEARBY_MAX_CENTER_M = 4_023


    fun evaluate(context: Context): PostureSnapshot =
        evaluateInternal(context, explicitNowMs = null)

    fun evaluate(context: Context, nowMs: Long): PostureSnapshot =
        evaluateInternal(context, explicitNowMs = nowMs)

    internal fun evaluateInternal(context: Context, explicitNowMs: Long?): PostureSnapshot {
        val requestedNowMs = explicitNowMs ?: System.currentTimeMillis()
        if (inEvaluateOnThread.get() == true) {
            return latestSnapshot ?: peekImmediateMapSnapshot(context, requestedNowMs)
        }
        synchronized(evalLock) {
            if (!isSynchronousTestEnv() && explicitNowMs == null) {
                val fresh = latestSnapshot
                if (fresh != null &&
                    latestSnapshotWindow == KokohoSignatures.getMapTimeWindow(context) &&
                    (System.currentTimeMillis() - lastEvaluateCompletedWallMs) in 0L..180L
                ) {
                    return fresh
                }
            }
            inEvaluateOnThread.set(true)
            try {
                val nowMs = explicitNowMs ?: System.currentTimeMillis()
                return evaluateLocked(context, nowMs)
            } finally {
                inEvaluateOnThread.set(false)
            }
        }
    }

    internal data class AttestedSignalRef(
        val agency: KokohoAgency,
        val ts: Long,
        val lat: Double?,
        val lon: Double?
    )

    internal data class LocalOuiCandidate(
        val mac: String,
        val groupKey: String,
        val agency: KokohoAgency,
        val label: String,
        val ssid: String?,
        val confidence: Int,
        val rssi: Int,
        val sightings: Int,
        val rising: Boolean,
        val firstSeen: Long,
        val lastSeen: Long,
        val lat: Double?,
        val lon: Double?,
        val obsLat: Double?,
        val obsLon: Double?,
        val isGenericRouter: Boolean = false,
        val hasCorroboratedLearnedMac: Boolean = false,
        val broadcastPos: DeviceRegistry.GeoSample? = null,
        val locatedFit: org.tucsoncommunity.kokoho.detect.Locator.Estimate? = null,
        val adapterSource: String = "INTERNAL_WIFI",
        val uptimeMs: Long? = null,
        val isFacility: Boolean = false,
        val rssiMeasured: Boolean = true
    )

    internal data class KitEntry(
        val capLabel: String,
        val isBodycam: Boolean,
        val isPrinter: Boolean,
        val facetPrefix: String,
        val badge: EvidenceBadge,
        val lastSeen: Long,
        val normMac: String?,
        val obsLat: Double?,
        val obsLon: Double?,
        val snap: DeviceRegistry.Snapshot?
    )

    internal data class LocalOuiStageResult(
        val groupedOuis: List<LocalOuiCandidate>,
        val ouiThreatUuids: List<String>,
        val emittedOuiGroupKeys: Set<String>,
        val explicitCatalogRfByTime: List<AttestedSignalRef>
    )

    internal fun snapshotObsCoordsAt(
        snap: DeviceRegistry.Snapshot,
        userLoc: android.location.Location?,
        nowMs: Long
    ): Pair<Double?, Double?> {
        val freshUserLoc = userLoc?.takeIf { abs(nowMs - snap.lastSeen) <= 5_000L }
        val oLat = snap.lastPosition?.lat ?: snap.place?.lat ?: freshUserLoc?.latitude
        val oLon = snap.lastPosition?.lon ?: snap.place?.lon ?: freshUserLoc?.longitude
        return oLat to oLon
    }

    internal fun evaluateLocked(context: Context, nowMs: Long): PostureSnapshot {
        KokohoSignatures.ensureLoaded(context)
        val alarmEnabled = KokohoSignatures.getEnabledAgencies(context)
        val mapVisible = KokohoSignatures.getMapVisibleAgencies(context)
        val enabled = alarmEnabled + mapVisible
        val activeMapWindow = KokohoSignatures.getMapTimeWindow(context)
        val mapVisibilityMs = activeMapWindow.windowMs
        val monitorWindowMs = KokohoSignatures.MONITOR_ACTIVE_WINDOW_MS
        val retentionWindowMs = max(mapVisibilityMs, monitorWindowMs)
        val auxnetOn = KokohoSignatures.isAuxnetEnabled(context)

        val enabledScopeText = if (alarmEnabled.isEmpty()) {
            "No monitor alerts selected"
        } else {
            alarmEnabled.sortedBy { it.priorityRank }.joinToString(" · ") { it.friendlyLabel }
        }

        val userLoc = resolveUserLocation(context, nowMs)
        val evaluated = mutableMapOf<String, EvaluatedThreat>()
        val localRawObservations = mutableListOf<RawSensorReportCandidate>()

        // Pre-scan ADS-B feed to evict landed helicopters / grounded aircraft immediately and record landing pads
        if (KokohoSignatures.isAdsbEnabled(context)) {
            for (seen in org.tucsoncommunity.kokoho.online.PoliceAircraft.all(nowMs)) {
                val p = seen.plane
                if (!org.tucsoncommunity.kokoho.online.PoliceAircraft.isGroundedOrParked(p)) continue
                if (org.tucsoncommunity.kokoho.online.PoliceAircraft.isGliderOrExcludedTrainer(p)) continue
                val agency = KokohoSignatures.classifyAircraftAgency(
                    owner = p.owner,
                    registration = p.registration,
                    callsign = p.callsign,
                    hitLabel = seen.hit?.label,
                    type = p.type,
                    hex = p.hex,
                    speedKt = null,
                    isCircling = false
                )
                if (agency != null) {
                    org.tucsoncommunity.kokoho.online.PoliceAircraft.markGroundedAndRecordLanding(
                        context = context,
                        hex = p.hex,
                        agencyId = agency.id,
                        lat = p.lat,
                        lon = p.lon,
                        nowMs = nowMs
                    )
                    localThreatCache.remove(deterministicUuidV5("adsb:icao:${p.hex.uppercase()}"))
                }
            }
        }
        val groundedHexes = org.tucsoncommunity.kokoho.online.PoliceAircraft.currentlyGroundedHexes(nowMs)

        // Prune expired local threat cache entries using bounded local TTLs (never let All Time pin transient RF on the user)
        localThreatCache.entries.removeIf {
            KokohoEntityLedger.isSuppressedFalsePositiveThreat(it.value, forLedgerPersistence = false) ||
                shouldEvictLocalCache(it.value, nowMs, retentionWindowMs, groundedHexes)
        }

        // 1. Evaluate remote sanitized ThreatObjects from Auxnet kokoho-hub
        val remoteThreats = LinkedHashMap<String, EvaluatedThreat>()
        val remoteMetaByUuid = LinkedHashMap<String, RemoteHubEntityMeta>()
        if (auxnetOn) {
            evaluateRemoteHubObjects(
                context = context,
                nowMs = nowMs,
                mapVisibilityMs = retentionWindowMs,
                enabled = enabled,
                groundedHexes = groundedHexes,
                userLoc = userLoc,
                evaluated = remoteThreats,
                remoteMetaOut = remoteMetaByUuid
            )
        }

        // 2. Evaluate local RTL-SDR RF hits, Pro/Enterprise/RemoteID Drones, and close-range Fleet OUI devices
        val rfWindowMs = min(retentionWindowMs, LOCAL_RF_ONLY_CACHE_TTL_MS)
        val devWindowMs = min(retentionWindowMs, LOCAL_SENSOR_CACHE_TTL_MS)
        val triDecayMs = min(retentionWindowMs, LOCAL_TRIANGULATION_DECAY_MS)
        val localRfHits = RadioLog.current(nowMs).filter { nowMs - it.lastSeen <= rfWindowMs }
        val localDevices = DeviceRegistry.snapshot(nowMs).filter { nowMs - it.lastSeen <= devWindowMs }
        for (snap in localDevices) {
            if (snap.remoteId == null && KokohoSignatures.isDjiConsumerHandheld(snap.mac, snap.name, snap.vendor)) {
                val normMac = KokohoSignatures.normalizeMac(snap.mac)
                val groupKey = KokohoSignatures.routerRadioGroupKey(normMac)
                val staleIds = setOf(
                    deterministicUuidV5("uas:mac:$normMac"),
                    deterministicUuidV5("hw:mac:$normMac"),
                    deterministicUuidV5("hw:mac:$groupKey")
                )
                for (sid in staleIds) {
                    if (evaluated[sid]?.isDrone == true || evaluated[sid]?.agency == KokohoAgency.DRONE) {
                        evaluated.remove(sid)
                    }
                    if (remoteThreats[sid]?.isDrone == true || remoteThreats[sid]?.agency == KokohoAgency.DRONE) {
                        remoteThreats.remove(sid)
                    }
                    if (localThreatCache[sid]?.isDrone == true || localThreatCache[sid]?.agency == KokohoAgency.DRONE) {
                        localThreatCache.remove(sid)
                    }
                    val persisted = KokohoEntityLedger.findByUuid(context, sid)
                    if (persisted != null && (persisted.isDrone || persisted.agency == KokohoAgency.DRONE)) {
                        KokohoEntityLedger.remove(context, sid)
                    }
                }
            }
        }

        val useNativeSingleBrain = KokohoGraphBridge.isNativeAvailable
        val mintLegacyLocalEntities = !useNativeSingleBrain

        // 2a. Pro / Enterprise / Military / Remote ID Drones (#24)
        if (KokohoSignatures.isDroneDetectionEnabled(context)) {
            evaluateLocalDrones(
                userLoc = userLoc,
                localDevices = localDevices,
                evaluated = evaluated,
                localRawObservations = localRawObservations,
                mintEntities = mintLegacyLocalEntities,
                nowMs = nowMs
            )
        }

        val snapshotsByRouterGroup = localDevices.groupBy { KokohoSignatures.routerRadioGroupKey(it.mac) }
        val ouiStage = evaluateLocalOuiStage(
            context = context,
            nowMs = nowMs,
            triDecayMs = triDecayMs,
            enabled = enabled,
            userLoc = userLoc,
            localDevices = localDevices,
            snapshotsByRouterGroup = snapshotsByRouterGroup,
            localRfHits = localRfHits,
            mintLegacyLocalEntities = mintLegacyLocalEntities,
            evaluated = evaluated,
            localRawObservations = localRawObservations
        )
        val groupedOuis = ouiStage.groupedOuis
        val ouiThreatUuids = ouiStage.ouiThreatUuids
        val explicitCatalogRfByTime = ouiStage.explicitCatalogRfByTime
        val hasKitMacs = evaluateLocalCompanionKitStage(
            context = context,
            nowMs = nowMs,
            triDecayMs = triDecayMs,
            enabled = enabled,
            userLoc = userLoc,
            localDevices = localDevices,
            snapshotsByRouterGroup = snapshotsByRouterGroup,
            groupedOuis = groupedOuis,
            ouiThreatUuids = ouiThreatUuids,
            emittedOuiGroupKeys = ouiStage.emittedOuiGroupKeys,
            explicitCatalogRfByTime = explicitCatalogRfByTime,
            mintLegacyLocalEntities = mintLegacyLocalEntities,
            evaluated = evaluated,
            localRawObservations = localRawObservations
        )
        val hasNonRfGroundScene = groupedOuis.isNotEmpty() || hasKitMacs

        val pendingInteropBadges = mutableListOf<EvidenceBadge>()
        val consumedRfUnitUuids = mutableSetOf<String>()
        val primaryRfPresence = run {
            val weights = mutableMapOf<KokohoAgency, Double>()
            for (t in evaluated.values) {
                if (t.isAircraft || t.isDrone || t.agency == KokohoAgency.DRONE || t.agency == KokohoAgency.DHS_INTEROP || t.agency == KokohoAgency.SUSPICIOUS || t.agency == KokohoAgency.UNKNOWN) continue
                if (userLoc != null && t.lat != null && t.lon != null && haversineMeters(userLoc.latitude, userLoc.longitude, t.lat, t.lon) > 500.0) continue
                weights[t.agency] = (weights[t.agency] ?: 0.0) + (t.overallConfidence / 100.0).coerceIn(0.4, 1.0)
            }
            for (ref in explicitCatalogRfByTime) {
                if (ref.agency != KokohoAgency.DHS_INTEROP &&
                    (userLoc == null || ref.lat == null || ref.lon == null || haversineMeters(userLoc.latitude, userLoc.longitude, ref.lat, ref.lon) <= 500.0)
                ) {
                    weights[ref.agency] = (weights[ref.agency] ?: 0.0) + 0.85
                }
            }
            weights.entries
                .sortedWith(compareByDescending<Map.Entry<KokohoAgency, Double>> { it.value }.thenBy { it.key.priorityRank })
                .firstOrNull()
                ?.key
        }

        if (KokohoSignatures.isAdsbEnabled(context)) {
            evaluateAdsbAircraft(
                context = context,
                nowMs = nowMs,
                userLoc = userLoc,
                remoteThreats = remoteThreats,
                evaluated = evaluated,
                localRawObservations = localRawObservations
            )
        }

        evaluateLocalRfAndP25(
            context = context,
            nowMs = nowMs,
            mapVisibilityMs = mapVisibilityMs,
            rfWindowMs = rfWindowMs,
            triDecayMs = triDecayMs,
            enabled = enabled,
            primaryRfPresence = primaryRfPresence,
            userLoc = userLoc,
            localRfHits = localRfHits,
            ouiThreatUuids = ouiThreatUuids,
            pendingInteropBadges = pendingInteropBadges,
            consumedRfUnitUuids = consumedRfUnitUuids,
            remoteThreats = remoteThreats,
            evaluated = evaluated,
            localRawObservations = localRawObservations,
            mintEntities = mintLegacyLocalEntities,
            hasNonRfGroundScene = hasNonRfGroundScene
        )

        if (!useNativeSingleBrain) {
            evaluateLocalTpmsAgentCorroboration(
                context = context,
                nowMs = nowMs,
                triDecayMs = triDecayMs,
                enabled = enabled,
                userLoc = userLoc,
                evaluated = evaluated,
                localRawObservations = localRawObservations
            )
        }

        KokohoGraphBridge.ensureClutterSeedLoaded(context)
        val (localGraphOperations, localGraphDelta) = runGraphFusionPass(
            context = context,
            nowMs = nowMs,
            retentionWindowMs = retentionWindowMs,
            rfWindowMs = rfWindowMs,
            devWindowMs = devWindowMs,
            enabled = enabled,
            userLoc = userLoc,
            localDevices = localDevices,
            localRfHits = localRfHits,
            evaluated = evaluated,
            localRawObservations = localRawObservations,
            remoteThreats = remoteThreats
        )

        if (useNativeSingleBrain) {
            evaluateLocalTpmsAgentCorroboration(
                context = context,
                nowMs = nowMs,
                triDecayMs = triDecayMs,
                enabled = enabled,
                userLoc = userLoc,
                evaluated = evaluated,
                localRawObservations = localRawObservations
            )
        }

        reconcileRemoteAndLocalEntities(
            context = context,
            userLoc = userLoc,
            evaluated = evaluated,
            remoteThreats = remoteThreats,
            remoteMetaByUuid = remoteMetaByUuid,
            nowMs = nowMs
        )

        return finalizeSnapshotAndPublish(
            context = context,
            nowMs = nowMs,
            mapVisibilityMs = mapVisibilityMs,
            monitorWindowMs = monitorWindowMs,
            activeMapWindow = activeMapWindow,
            alarmEnabled = alarmEnabled,
            mapVisible = mapVisible,
            enabled = enabled,
            enabledScopeText = enabledScopeText,
            groundedHexes = groundedHexes,
            userLoc = userLoc,
            evaluated = evaluated,
            localRawObservations = localRawObservations,
            localGraphOperations = localGraphOperations,
            localGraphDelta = localGraphDelta
        )
    }


    internal data class LocalFacilityFallback(
        val groupKey: String,
        val agency: KokohoAgency,
        val summary: String,
        val ssid: String?,
        val confidence: Int,
        val rssiDbm: Int,
        val sightings: Int,
        val lastSeenMs: Long,
        val lat: Double?,
        val lon: Double?
    )

    internal data class PreindexedKitSnap(
        val normMac: String,
        val groupKey: String,
        val snap: DeviceRegistry.Snapshot,
        val bleKind: KokohoSignatures.BleTacticalKind?,
        val lat: Double?,
        val lon: Double?
    )

    internal data class SynthesizedGraphConstituents(
        val richCaps: MutableSet<String>,
        val dedupedRichBadges: List<EvidenceBadge>,
        val resolvedRouterGroupMac: String?,
        val resolvedKitMac: String?,
        val resolvedDroneMac: String?,
        val resolvedDroneIdOrMac: String?,
        val resolvedLrrpRid: Int?,
        val resolvedAirHex: String?,
        val bestLocalSsid: String?,
        val bestLocalRssiDbm: Int?,
        val bestLocalRfSnrDb: Int?,
        val bestAttestedOuiConf: Int,
        val hasLocalHardwareHit: Boolean,
        val latestLocalLat: Double?,
        val latestLocalLon: Double?,
        val latestLocalTs: Long,
        val maxSightings: Int,
        val exactHardwareGpsRadiusM: Int?,
        val bestLocatedFit: org.tucsoncommunity.kokoho.detect.Locator.Estimate?,
        val entityAltFtAgl: Int?,
        val isFacilityEntity: Boolean,
        val effectiveWhatCode: String
    )


    internal fun effectiveNowMs(explicitNowMs: Long?): Long {
        if (explicitNowMs != null) return explicitNowMs
        val sys = System.currentTimeMillis()
        return if (lastEvaluateNowMs > 0L && abs(sys - lastEvaluateNowMs) > 60_000L) {
            lastEvaluateNowMs
        } else {
            sys
        }
    }

    internal fun isRealAndroidMainThread(): Boolean {
        val fp = android.os.Build.FINGERPRINT
        if (fp == null || fp.equals("robolectric", ignoreCase = true)) return false
        val mainLooper = runCatching { android.os.Looper.getMainLooper() }.getOrNull() ?: return false
        return android.os.Looper.myLooper() === mainLooper
    }

    /** Returns the active posture background color ARGB so all activities maintain a stable status background color. */
    fun currentPostureColorArgb(context: Context, nowMs: Long? = null): Int {
        val effNow = effectiveNowMs(nowMs)
        val snap = latestSnapshot
        if (isRealAndroidMainThread() || (snap != null && nowMs == null && abs(effNow - snap.evaluatedAtMs) <= 60_000L)) {
            return snap?.color?.colorArgb ?: lastPostureColor.colorArgb
        }
        return evaluate(context, effNow).color.colorArgb
    }


    // ---- Facade Delegates -> KokohoDroneClassifier ----

    fun sanitizeDroneOperatorSuffix(raw: String): String = KokohoDroneClassifier.sanitizeDroneOperatorSuffix(raw)
    fun isGenericDroneLabel(label: String?): Boolean = KokohoDroneClassifier.isGenericDroneLabel(label)
    fun extractUasRidFromFacets(facets: Iterable<String>): String? = KokohoDroneClassifier.extractUasRidFromFacets(facets)
    fun resolveDroneRidLabel(rid: String?): String? = KokohoDroneClassifier.resolveDroneRidLabel(rid)
    fun extractDroneTelemetryFromFacets(facets: Iterable<String>): ExtractedDroneTelemetry = KokohoDroneClassifier.extractDroneTelemetryFromFacets(facets)
    fun isStandaloneDroneOperator(
        badges: List<EvidenceBadge>,
        hardwareIdentifier: String? = null
    ): Boolean = KokohoDroneClassifier.isStandaloneDroneOperator(badges, hardwareIdentifier)
    internal fun defaultDroneLabelForThreatLevel(threatLevel: Int): String = KokohoDroneClassifier.defaultDroneLabelForThreatLevel(threatLevel)
    internal fun isEnterpriseDroneLabel(raw: String): Boolean = KokohoDroneClassifier.isEnterpriseDroneLabel(raw)
    internal fun isDroneAllowedByCautionPolicy(
        context: Context,
        threat: EvaluatedThreat,
        forAlert: Boolean
    ): Boolean = KokohoDroneClassifier.isDroneAllowedByCautionPolicy(context, threat, forAlert)
    internal fun evaluateLocalDrones(
        userLoc: android.location.Location?,
        localDevices: List<DeviceRegistry.Snapshot>,
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>,
        mintEntities: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ) = KokohoDroneClassifier.evaluateLocalDrones(userLoc, localDevices, evaluated, localRawObservations, mintEntities, nowMs)

    // ---- Facade Delegates -> KokohoSpatialLocalization ----

    fun recordAndTriangulate(
        uuid: String,
        gpsLat: Double?,
        gpsLon: Double?,
        signalDb: Int,
        estDistanceM: Int,
        nowMs: Long,
        decayMs: Long,
        userLat: Double? = gpsLat,
        userLon: Double? = gpsLon,
        evalNowMs: Long = nowMs
    ): TriangulationResult = KokohoSpatialLocalization.recordAndTriangulate(uuid, gpsLat, gpsLon, signalDb, estDistanceM, nowMs, decayMs, userLat, userLon, evalNowMs)
    internal fun computeMaxCrossTrackMeters(
        samples: List<SpatialSample>,
        a: SpatialSample,
        b: SpatialSample
    ): Double = KokohoSpatialLocalization.computeMaxCrossTrackMeters(samples, a, b)
    internal fun spatiallyCompatible(lat1: Double?, lon1: Double?, lat2: Double?, lon2: Double?, maxDistM: Double): Boolean = KokohoSpatialLocalization.spatiallyCompatible(lat1, lon1, lat2, lon2, maxDistM)
    internal fun resolveRfCoords(
        rf: RadioLog.Entry,
        userLoc: android.location.Location?,
        nowMs: Long
    ): Pair<Double?, Double?> = KokohoSpatialLocalization.resolveRfCoords(rf, userLoc, nowMs)
    internal fun deduplicateRemoteRfEchoes(
        evaluated: MutableMap<String, EvaluatedThreat>,
        keepUuid: String,
        freqHz: Long,
        refLat: Double?,
        refLon: Double?,
        refTsMs: Long
    ) = KokohoSpatialLocalization.deduplicateRemoteRfEchoes(evaluated, keepUuid, freqHz, refLat, refLon, refTsMs)
    fun formatStalenessAge(ageMs: Long): String = KokohoSpatialLocalization.formatStalenessAge(ageMs)
    fun formatStaleness(nowMs: Long, lastSeenMs: Long): String = KokohoSpatialLocalization.formatStaleness(nowMs, lastSeenMs)
    fun formatAccuracyOrEdge(context: Context, threat: EvaluatedThreat): String = KokohoSpatialLocalization.formatAccuracyOrEdge(context, threat)
    fun formatUserDistance(context: Context, distM: Int): String = KokohoSpatialLocalization.formatUserDistance(context, distM)
    fun formatUserDistance(context: Context, nearestEdgeDistM: Number, uncertaintyRadiusM: Int): String = KokohoSpatialLocalization.formatUserDistance(context, nearestEdgeDistM, uncertaintyRadiusM)
    fun formatShortDistance(context: Context, distM: Int): String = KokohoSpatialLocalization.formatShortDistance(context, distM)
    fun formatAccuracyRadius(context: Context, radiusM: Int): String = KokohoSpatialLocalization.formatAccuracyRadius(context, radiusM)
    fun formatDistanceValue(distM: Int, imperial: Boolean, withPrefix: Boolean, symbol: String = "~"): String = KokohoSpatialLocalization.formatDistanceValue(distM, imperial, withPrefix, symbol)
    internal fun estimateRfDistanceMeters(snrDb: Int, role: String): Int = KokohoSpatialLocalization.estimateRfDistanceMeters(snrDb, role)
    internal fun estimateRssiDistanceMeters(rssiDbm: Int): Int = KokohoSpatialLocalization.estimateRssiDistanceMeters(rssiDbm)
    internal fun solvePolarAnnulus2d(
        best: SpatialSample,
        samples: List<SpatialSample>
    ): Triple<Double, Double, Int>? = KokohoSpatialLocalization.solvePolarAnnulus2d(best, samples)
    internal fun isHeadingTowardUser(
        userLat: Double?,
        userLon: Double?,
        objLat: Double,
        objLon: Double,
        objBearingDeg: Double?,
        objVelocityMps: Double?
    ): Boolean = KokohoSpatialLocalization.isHeadingTowardUser(userLat, userLon, objLat, objLon, objBearingDeg, objVelocityMps)
    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double = KokohoSpatialLocalization.haversineMeters(lat1, lon1, lat2, lon2)
    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double = KokohoSpatialLocalization.bearingDeg(lat1, lon1, lat2, lon2)
    internal fun angularDiffDeg(a: Double, b: Double): Double = KokohoSpatialLocalization.angularDiffDeg(a, b)

    // ---- Facade Delegates -> KokohoAircraftEvaluator ----

    fun evaluateThreatFlightCaution(
        context: Context,
        threat: EvaluatedThreat,
        userLoc: android.location.Location?,
        nowMs: Long,
        extraRfSideWeight: Double = 0.0
    ): PoliceAircraft.FlightSuspicionAssessment = KokohoAircraftEvaluator.evaluateThreatFlightCaution(context, threat, userLoc, nowMs, extraRfSideWeight)
    fun isAircraftAgencyAllowedForMap(
        agency: KokohoAgency,
        label: String,
        airEnabled: Set<KokohoAgency>,
        surfaceAgencies: Set<KokohoAgency>
    ): Boolean = KokohoAircraftEvaluator.isAircraftAgencyAllowedForMap(agency, label, airEnabled, surfaceAgencies)
    fun deriveFallbackThreatLevel(
        agency: KokohoAgency,
        label: String,
        isConfirmed: Boolean = false,
        isCircling: Boolean = false,
        isCombGrid: Boolean = false
    ): Int = KokohoAircraftEvaluator.deriveFallbackThreatLevel(agency, label, isConfirmed, isCircling, isCombGrid)
    fun resolveEffectiveAircraftThreatLevel(
        explicitThreatLevel: Int?,
        entityUuid: String,
        agency: KokohoAgency,
        label: String,
        isConfirmed: Boolean = false,
        isCircling: Boolean = false,
        isCombGrid: Boolean = false
    ): Int = KokohoAircraftEvaluator.resolveEffectiveAircraftThreatLevel(explicitThreatLevel, entityUuid, agency, label, isConfirmed, isCircling, isCombGrid)
    fun isAircraftAllowedOnMapByCautionPolicy(
        context: Context,
        threat: EvaluatedThreat
    ): Boolean = KokohoAircraftEvaluator.isAircraftAllowedOnMapByCautionPolicy(context, threat)
    fun isRemoteTrackAllowedOnMapByCautionPolicy(
        context: Context,
        track: KokohoHubClient.RemoteFlightTrack,
        ledgerMirror: Map<String, EvaluatedThreat>? = null
    ): Boolean = KokohoAircraftEvaluator.isRemoteTrackAllowedOnMapByCautionPolicy(context, track, ledgerMirror)
    fun prewarmRemoteTracksCautionAsync(
        context: Context,
        tracks: List<KokohoHubClient.RemoteFlightTrack> = KokohoHubClient.cachedFlightTracks()
    ) = KokohoAircraftEvaluator.prewarmRemoteTracksCautionAsync(context, tracks)
    fun qualifiesRemoteTrackForFlightCaution(
        context: Context,
        track: KokohoHubClient.RemoteFlightTrack,
        @Suppress("UNUSED_PARAMETER") userLat: Double?,
        @Suppress("UNUSED_PARAMETER") userLon: Double?,
        @Suppress("UNUSED_PARAMETER") nowMs: Long,
        @Suppress("UNUSED_PARAMETER") windowMs: Long
    ): Boolean = KokohoAircraftEvaluator.qualifiesRemoteTrackForFlightCaution(context, track, userLat, userLon, nowMs, windowMs)
    fun isAircraftNearbyForMonitor(
        distM: Int,
        isCircling: Boolean,
        hasUserLoc: Boolean,
        maxAlertM: Int = AIRCRAFT_NEARBY_CIRCLING_MAX_M
    ): Boolean = KokohoAircraftEvaluator.isAircraftNearbyForMonitor(distM, isCircling, hasUserLoc, maxAlertM)
    internal fun evaluateAdsbAircraft(
        context: Context,
        nowMs: Long,
        userLoc: android.location.Location?,
        remoteThreats: Map<String, EvaluatedThreat> = emptyMap(),
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>
    ) = KokohoAircraftEvaluator.evaluateAdsbAircraft(context, nowMs, userLoc, remoteThreats, evaluated, localRawObservations)

    // ---- Facade Delegates -> KokohoThreatFusionHelpers ----

    fun normalizeWifiSignalDbForAdapter(
        rawRssiDbm: Int,
        adapterSource: String?,
        freqMhz: Int? = null,
        mac: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Int = KokohoThreatFusionHelpers.normalizeWifiSignalDbForAdapter(rawRssiDbm, adapterSource, freqMhz, mac, nowMs)
    fun calibratedGraphAdapterSource(rawAdapterSource: String?): String =
        KokohoThreatFusionHelpers.calibratedGraphAdapterSource(rawAdapterSource)
    fun resolveDeviceAdapterSource(
        snap: DeviceRegistry.Snapshot,
        nowMs: Long = snap.lastSeen
    ): String = KokohoThreatFusionHelpers.resolveDeviceAdapterSource(snap, nowMs)
    fun snapshotUptimeMs(snap: DeviceRegistry.Snapshot): Long? = KokohoThreatFusionHelpers.snapshotUptimeMs(snap)
    fun canonicalUnificationKeys(
        facets: Iterable<String>,
        hardwareIdentifier: String? = null,
        aircraftHex: String? = null
    ): Set<String> = KokohoThreatFusionHelpers.canonicalUnificationKeys(facets, hardwareIdentifier, aircraftHex)
    fun canonicalUnificationKeys(threat: EvaluatedThreat): Set<String> = KokohoThreatFusionHelpers.canonicalUnificationKeys(threat)
    internal fun hasOverlappingActiveLocalEntity(
        canonKeys: Set<String>,
        eventTsMs: Long,
        windowMs: Long = 15 * 60_000L
    ): Boolean = KokohoThreatFusionHelpers.hasOverlappingActiveLocalEntity(canonKeys, eventTsMs, windowMs)
    internal fun updatePeakCpaAnchor(
        key: String,
        obsLat: Double?,
        obsLon: Double?,
        normalizedDb: Int,
        estRadiusM: Int,
        obsTsMs: Long,
        isCoMoving: Boolean = false
    ): PeakCpaAnchor? = KokohoThreatFusionHelpers.updatePeakCpaAnchor(key, obsLat, obsLon, normalizedDb, estRadiusM, obsTsMs, isCoMoving)
    internal fun upsertAndFuseThreat(
        evaluated: MutableMap<String, EvaluatedThreat>,
        incoming: EvaluatedThreat
    ) = KokohoThreatFusionHelpers.upsertAndFuseThreat(evaluated, incoming)
    fun isRepeaterCapableVhfUhfHz(hz: Long, toleranceHz: Long = 6_250L): Boolean = KokohoThreatFusionHelpers.isRepeaterCapableVhfUhfHz(hz, toleranceHz)
    internal fun isSoloRfChanOnlyBadges(badges: List<EvidenceBadge>, activePlate: String?): Boolean = KokohoThreatFusionHelpers.isSoloRfChanOnlyBadges(badges, activePlate)
    fun isSoloRfChanOnlyThreat(t: EvaluatedThreat): Boolean = KokohoThreatFusionHelpers.isSoloRfChanOnlyThreat(t)
    fun isTransientGroundPassBy(
        t: EvaluatedThreat,
        context: Context? = null,
        requireLocalOrigin: Boolean = true
    ): Boolean = KokohoThreatFusionHelpers.isTransientGroundPassBy(t, context, requireLocalOrigin)
    internal fun isStationary20MinUnattributedWifiGroup(
        groupSnaps: List<DeviceRegistry.Snapshot>,
        allLocalDevices: List<DeviceRegistry.Snapshot>,
        groupUuid: String,
        uptimeMs: Long?,
        isWatchedGroup: Boolean,
        hasCorroboratedLearned: Boolean
    ): Boolean = KokohoThreatFusionHelpers.isStationary20MinUnattributedWifiGroup(groupSnaps, allLocalDevices, groupUuid, uptimeMs, isWatchedGroup, hasCorroboratedLearned)
    internal fun shouldEvictLocalCache(
        t: EvaluatedThreat,
        nowMs: Long,
        retentionWindowMs: Long,
        groundedHexes: Set<String> = emptySet()
    ): Boolean = KokohoThreatFusionHelpers.shouldEvictLocalCache(t, nowMs, retentionWindowMs, groundedHexes)
    fun isGroundOrDroneNearbyForMonitor(
        threat: EvaluatedThreat,
        hasUserLoc: Boolean,
        nowMs: Long,
        heardLocallyLive: Boolean,
        maxRadiusM: Double = MONITOR_GROUND_NEARBY_MAX_CENTER_M.toDouble()
    ): Boolean = KokohoThreatFusionHelpers.isGroundOrDroneNearbyForMonitor(threat, hasUserLoc, nowMs, heardLocallyLive, maxRadiusM)
    fun evictDisconfirmedUuids(context: Context?, uuids: Collection<String>) = KokohoThreatFusionHelpers.evictDisconfirmedUuids(context, uuids)
    fun purgeCachedMilitary(context: Context?) = KokohoThreatFusionHelpers.purgeCachedMilitary(context)

    // ---- Facade Delegates -> KokohoLocalOuiStage ----

    internal fun evaluateLocalOuiStage(
        context: Context,
        nowMs: Long,
        triDecayMs: Long,
        enabled: Set<KokohoAgency>,
        userLoc: android.location.Location?,
        localDevices: List<DeviceRegistry.Snapshot>,
        snapshotsByRouterGroup: Map<String, List<DeviceRegistry.Snapshot>>,
        localRfHits: List<RadioLog.Entry>,
        mintLegacyLocalEntities: Boolean,
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>
    ): LocalOuiStageResult = KokohoLocalOuiStage.evaluateLocalOuiStage(context, nowMs, triDecayMs, enabled, userLoc, localDevices, snapshotsByRouterGroup, localRfHits, mintLegacyLocalEntities, evaluated, localRawObservations)
    internal fun evaluateLocalCompanionKitStage(
        context: Context,
        nowMs: Long,
        triDecayMs: Long,
        enabled: Set<KokohoAgency>,
        userLoc: android.location.Location?,
        localDevices: List<DeviceRegistry.Snapshot>,
        snapshotsByRouterGroup: Map<String, List<DeviceRegistry.Snapshot>>,
        groupedOuis: List<LocalOuiCandidate>,
        ouiThreatUuids: List<String>,
        emittedOuiGroupKeys: Set<String>,
        explicitCatalogRfByTime: List<AttestedSignalRef>,
        mintLegacyLocalEntities: Boolean,
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>
    ): Boolean = KokohoLocalOuiStage.evaluateLocalCompanionKitStage(context, nowMs, triDecayMs, enabled, userLoc, localDevices, snapshotsByRouterGroup, groupedOuis, ouiThreatUuids, emittedOuiGroupKeys, explicitCatalogRfByTime, mintLegacyLocalEntities, evaluated, localRawObservations)
    internal fun evaluateRemoteHubObjects(
        context: Context,
        nowMs: Long,
        mapVisibilityMs: Long,
        enabled: Set<KokohoAgency>,
        groundedHexes: Set<String>,
        userLoc: android.location.Location?,
        evaluated: MutableMap<String, EvaluatedThreat>,
        remoteMetaOut: MutableMap<String, RemoteHubEntityMeta> = LinkedHashMap()
    ) = KokohoLocalOuiStage.evaluateRemoteHubObjects(context, nowMs, mapVisibilityMs, enabled, groundedHexes, userLoc, evaluated, remoteMetaOut)

    // ---- Facade Delegates -> KokohoLocalRfTpmsStage ----

    internal fun evaluateLocalRfAndP25(
        context: Context,
        nowMs: Long,
        mapVisibilityMs: Long,
        rfWindowMs: Long,
        triDecayMs: Long,
        enabled: Set<KokohoAgency>,
        primaryRfPresence: KokohoAgency?,
        userLoc: android.location.Location?,
        localRfHits: List<RadioLog.Entry>,
        ouiThreatUuids: List<String>,
        pendingInteropBadges: MutableList<EvidenceBadge>,
        consumedRfUnitUuids: MutableSet<String>,
        remoteThreats: Map<String, EvaluatedThreat> = emptyMap(),
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>,
        mintEntities: Boolean = true,
        hasNonRfGroundScene: Boolean = false
    ) = KokohoLocalRfTpmsStage.evaluateLocalRfAndP25(context, nowMs, mapVisibilityMs, rfWindowMs, triDecayMs, enabled, primaryRfPresence, userLoc, localRfHits, ouiThreatUuids, pendingInteropBadges, consumedRfUnitUuids, remoteThreats, evaluated, localRawObservations, mintEntities, hasNonRfGroundScene)
    internal fun isFacilityEvaluatedThreat(t: EvaluatedThreat): Boolean = KokohoLocalRfTpmsStage.isFacilityEvaluatedThreat(t)
    internal fun evaluateLocalTpmsAgentCorroboration(
        context: Context,
        nowMs: Long,
        triDecayMs: Long,
        enabled: Set<KokohoAgency>,
        userLoc: android.location.Location?,
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>
    ) = KokohoLocalRfTpmsStage.evaluateLocalTpmsAgentCorroboration(context, nowMs, triDecayMs, enabled, userLoc, evaluated, localRawObservations)
    internal fun preindexTacticalKitSnapshots(
        localDevices: List<DeviceRegistry.Snapshot>,
        userLoc: android.location.Location?,
        nowMs: Long
    ): List<PreindexedKitSnap> = KokohoLocalRfTpmsStage.preindexTacticalKitSnapshots(localDevices, userLoc, nowMs)

    // ---- Facade Delegates -> KokohoGraphIngestAdapter ----

    internal fun runGraphFusionPass(
        context: Context,
        nowMs: Long,
        retentionWindowMs: Long,
        rfWindowMs: Long,
        devWindowMs: Long,
        enabled: Set<KokohoAgency>,
        userLoc: android.location.Location?,
        localDevices: List<DeviceRegistry.Snapshot>,
        localRfHits: List<RadioLog.Entry>,
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate> = mutableListOf(),
        remoteThreats: Map<String, EvaluatedThreat> = emptyMap()
    ): Pair<List<SurfacedOperationInfo>, KokohoGraphBridge.GraphDelta> = KokohoGraphIngestAdapter.runGraphFusionPass(context, nowMs, retentionWindowMs, rfWindowMs, devWindowMs, enabled, userLoc, localDevices, localRfHits, evaluated, localRawObservations, remoteThreats)
    internal fun collectWifiBleGraphObservations(
        context: Context,
        nowMs: Long,
        userLoc: android.location.Location?,
        observerSpeedMps: Double?,
        localDevices: List<DeviceRegistry.Snapshot>,
        snapshotsByGroup: Map<String, List<DeviceRegistry.Snapshot>>,
        snapshotsByNormMac: Map<String, DeviceRegistry.Snapshot>,
        preindexedTacticalKits: List<PreindexedKitSnap>,
        explicitDhsRfScene: Boolean,
        defaultLocalLeAgency: KokohoAgency,
        facilityFallbacksByGroupKey: MutableMap<String, LocalFacilityFallback>,
        obsBatch: MutableList<KokohoGraphBridge.Observation>
    ) = KokohoGraphIngestAdapter.collectWifiBleGraphObservations(context, nowMs, userLoc, observerSpeedMps, localDevices, snapshotsByGroup, snapshotsByNormMac, preindexedTacticalKits, explicitDhsRfScene, defaultLocalLeAgency, facilityFallbacksByGroupKey, obsBatch)
    internal fun collectRfTpmsAndWitnessGraphObservations(
        context: Context,
        nowMs: Long,
        retentionWindowMs: Long,
        rfWindowMs: Long,
        devWindowMs: Long,
        enabled: Set<KokohoAgency>,
        userLoc: android.location.Location?,
        observerSpeedMps: Double?,
        dodTrunkActive: Boolean,
        defaultLocalLeAgency: KokohoAgency,
        localRfHits: List<RadioLog.Entry>,
        evaluated: Map<String, EvaluatedThreat>,
        remoteThreats: Map<String, EvaluatedThreat>,
        obsBatch: MutableList<KokohoGraphBridge.Observation>
    ) = KokohoGraphIngestAdapter.collectRfTpmsAndWitnessGraphObservations(context, nowMs, retentionWindowMs, rfWindowMs, devWindowMs, enabled, userLoc, observerSpeedMps, dodTrunkActive, defaultLocalLeAgency, localRfHits, evaluated, remoteThreats, obsBatch)
    internal fun synthesizeGraphEntityConstituents(
        context: Context,
        nowMs: Long,
        ge: KokohoGraphBridge.SurfacedEntity,
        rawConstituentKeys: List<String>,
        whatUp: String,
        isAirEntity: Boolean,
        isDroneEntity: Boolean,
        snapshotsByGroup: Map<String, List<DeviceRegistry.Snapshot>>,
        snapshotsByNormMac: Map<String, DeviceRegistry.Snapshot>,
        localRfByHz: Map<Long, RadioLog.Entry>
    ): SynthesizedGraphConstituents = KokohoGraphIngestAdapter.synthesizeGraphEntityConstituents(context, nowMs, ge, rawConstituentKeys, whatUp, isAirEntity, isDroneEntity, snapshotsByGroup, snapshotsByNormMac, localRfByHz)

    // ---- Facade Delegates -> KokohoEntityReconciler ----

    internal fun reconcileSingleGraphEntity(
        context: Context,
        nowMs: Long,
        enabled: Set<KokohoAgency>,
        userLoc: android.location.Location?,
        ge: KokohoGraphBridge.SurfacedEntity,
        activeGraphUuids: Set<String>,
        snapshotsByGroup: Map<String, List<DeviceRegistry.Snapshot>>,
        snapshotsByNormMac: Map<String, DeviceRegistry.Snapshot>,
        localRfByHz: Map<Long, RadioLog.Entry>,
        facilityFallbacksByGroupKey: Map<String, LocalFacilityFallback>,
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>
    ) = KokohoEntityReconciler.reconcileSingleGraphEntity(context, nowMs, enabled, userLoc, ge, activeGraphUuids, snapshotsByGroup, snapshotsByNormMac, localRfByHz, facilityFallbacksByGroupKey, evaluated, localRawObservations)
    internal fun reconcileColocatedKitsAndAirborneCues(
        context: Context,
        nowMs: Long,
        rfWindowMs: Long,
        enabled: Set<KokohoAgency>,
        userLoc: android.location.Location?,
        preindexedTacticalKits: List<PreindexedKitSnap>,
        localRfHits: List<RadioLog.Entry>,
        explicitDhsRfScene: Boolean,
        defaultLocalLeAgency: KokohoAgency,
        graphSnap: KokohoGraphBridge.GraphSnapshot,
        evaluated: MutableMap<String, EvaluatedThreat>,
        remoteThreats: Map<String, EvaluatedThreat>
    ) = KokohoEntityReconciler.reconcileColocatedKitsAndAirborneCues(context, nowMs, rfWindowMs, enabled, userLoc, preindexedTacticalKits, localRfHits, explicitDhsRfScene, defaultLocalLeAgency, graphSnap, evaluated, remoteThreats)
    internal fun reconcileRemoteAndLocalForTest(
        context: Context,
        evaluated: MutableMap<String, EvaluatedThreat>,
        remoteThreats: Map<String, EvaluatedThreat>,
        nowMs: Long = System.currentTimeMillis()
    ) = KokohoEntityReconciler.reconcileRemoteAndLocalForTest(context, evaluated, remoteThreats, nowMs)
    internal fun reconcileRemoteAndLocalEntities(
        context: Context,
        userLoc: android.location.Location?,
        evaluated: MutableMap<String, EvaluatedThreat>,
        remoteThreats: Map<String, EvaluatedThreat>,
        remoteMetaByUuid: Map<String, RemoteHubEntityMeta>,
        nowMs: Long
    ) = KokohoEntityReconciler.reconcileRemoteAndLocalEntities(context, userLoc, evaluated, remoteThreats, remoteMetaByUuid, nowMs)

    // ---- Facade Delegates -> KokohoSnapshotPublisher ----

    fun buildFallbackDerivedCard(
        context: Context?,
        threat: EvaluatedThreat
    ): DerivedEntityCardInfo = KokohoSnapshotPublisher.buildFallbackDerivedCard(context, threat)
    internal fun mergeOrFindExistingWitnessTarget(
        targetMap: MutableMap<String, EvaluatedThreat>,
        wr: WitnessReportRecord,
        wrUuid: String,
        canonWitnessFacet: String,
        wrAgency: KokohoAgency
    ): EvaluatedThreat? = KokohoSnapshotPublisher.mergeOrFindExistingWitnessTarget(targetMap, wr, wrUuid, canonWitnessFacet, wrAgency)
    internal fun finalizeSnapshotAndPublish(
        context: Context,
        nowMs: Long,
        mapVisibilityMs: Long,
        monitorWindowMs: Long,
        activeMapWindow: KokohoSignatures.MapTimeWindow,
        alarmEnabled: Set<KokohoAgency>,
        mapVisible: Set<KokohoAgency>,
        enabled: Set<KokohoAgency>,
        enabledScopeText: String,
        groundedHexes: Set<String>,
        userLoc: android.location.Location?,
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: List<RawSensorReportCandidate>,
        localGraphOperations: List<SurfacedOperationInfo> = emptyList(),
        localGraphDelta: KokohoGraphBridge.GraphDelta? = null
    ): PostureSnapshot = KokohoSnapshotPublisher.finalizeSnapshotAndPublish(context, nowMs, mapVisibilityMs, monitorWindowMs, activeMapWindow, alarmEnabled, mapVisible, enabled, enabledScopeText, groundedHexes, userLoc, evaluated, localRawObservations, localGraphOperations, localGraphDelta)
    internal fun runPostSnapshotEnrichment(
        context: Context,
        nowMs: Long,
        userLoc: android.location.Location?,
        allRetained: List<EvaluatedThreat>,
        monitorThreats: List<EvaluatedThreat>,
        rawObservations: List<RawSensorReportCandidate>,
        hasLiveGroundEval: Boolean,
        localGraphDelta: KokohoGraphBridge.GraphDelta?
    ) = KokohoSnapshotPublisher.runPostSnapshotEnrichment(context, nowMs, userLoc, allRetained, monitorThreats, rawObservations, hasLiveGroundEval, localGraphDelta)
    internal fun buildMonitorGroups(activeThreats: List<EvaluatedThreat>): List<AgencyMonitorGroup> = KokohoSnapshotPublisher.buildMonitorGroups(activeThreats)

    // ---- Facade Delegates -> KokohoEpistemicMigrations ----

    fun ensureEpistemicRebuildMigrationIfDue(context: Context): Boolean = KokohoEpistemicMigrations.ensureEpistemicRebuildMigrationIfDue(context)
    fun runEpistemicRebuildMigration(context: Context) = KokohoEpistemicMigrations.runEpistemicRebuildMigration(context)

    // ---- Facade Delegates -> KokohoPostureQuery ----

    fun peekImmediateMapSnapshot(context: Context, nowMs: Long = System.currentTimeMillis()): PostureSnapshot = KokohoPostureQuery.peekImmediateMapSnapshot(context, nowMs)
    fun hasActiveNonRfVehicleOrAgent(
        context: Context? = null,
        nowMs: Long = System.currentTimeMillis(),
        lat: Double? = null,
        lon: Double? = null
    ): Boolean = KokohoPostureQuery.hasActiveNonRfVehicleOrAgent(context, nowMs, lat, lon)
    fun hasActiveGroundOrVehicleDetection(
        context: Context? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = KokohoPostureQuery.hasActiveGroundOrVehicleDetection(context, nowMs)
    fun allSearchableThreats(context: Context, nowMs: Long? = null): List<EvaluatedThreat> = KokohoPostureQuery.allSearchableThreats(context, nowMs)
    fun findThreatByUuid(context: Context, rawId: String, nowMs: Long? = null): EvaluatedThreat? = KokohoPostureQuery.findThreatByUuid(context, rawId, nowMs)
    fun findThreatsForAgency(context: Context, agency: KokohoAgency, nowMs: Long? = null): List<EvaluatedThreat> = KokohoPostureQuery.findThreatsForAgency(context, agency, nowMs)
}
