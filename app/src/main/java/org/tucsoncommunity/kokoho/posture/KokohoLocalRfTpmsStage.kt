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
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.COLOCATION_WINDOW_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.COLOCATION_MAX_DIST_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.RawSensorReportCandidate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LrrpRadioFix
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastHeardByLocalHardwareAtMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lrrpRadioFixes
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.PreindexedKitSnap
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.recordAndTriangulate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.spatiallyCompatible
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveRfCoords
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deduplicateRemoteRfEchoes
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.estimateRfDistanceMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.bearingDeg
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.upsertAndFuseThreat
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isRepeaterCapableVhfUhfHz
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.hasActiveGroundOrVehicleDetection

/**
 * Local SDR RF/P25 evaluation, TPMS corroborated agent chassis matching, and tactical kit
 * preindexing stage.
 */
object KokohoLocalRfTpmsStage {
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
    ) {
        val dodTrunkActive = RadioLog.activeDodTrunkChannelCount(nowMs) >= 3

        // 3. Evaluate local RTL-SDR RF Hits: suppress wide-area non-localizing emissions along user travel,
        // corroborate colocated OUI units of the SAME agency (<= 15s & <= 100m, at most 1 RF channel per OUI unit),
        // and anchor standalone RF entities to their initial episode coordinates (zero moving-userLoc grid clones).
        for (rf in localRfHits) {
            val nacHexStr = rf.p25Nac?.let { "%03X".format(Locale.US, it) }
            val isDodTrunkFreq = dodTrunkActive && rf.freqHz in 406_100_000L..411_000_000L
            val sig = KokohoSignatures.matchFrequency(
                rf.freqHz,
                nacHex = nacHexStr,
                snrDb = rf.peakSnrDb,
                lat = userLoc?.latitude,
                lon = userLoc?.longitude
            )
                ?: KokohoSignatures.matchPublicSafetyMobileUplink(
                    rf.freqHz,
                    rf.peakSnrDb,
                    enabledAgencies = enabled,
                    primaryPresenceAgency = primaryRfPresence
                )
                ?: (if (!isDodTrunkFreq) KokohoSignatures.matchCloseRangeFederalBand(
                    rf.freqHz,
                    rf.peakSnrDb,
                    enabledAgencies = enabled,
                    nacHex = nacHexStr,
                    lat = userLoc?.latitude,
                    lon = userLoc?.longitude
                ) else null)
            val isP25Verified = rf.p25 || rf.p25Nac != null
            if (abs(rf.freqHz - 171_250_000L) <= 12_500L && !isP25Verified) {
                continue
            }
            if (rf.freqHz in 799_000_000L..816_000_000L && !isP25Verified && !hasNonRfGroundScene) {
                // Unverified solo 799-816 MHz :ANY FM energy hits: keep local-only deduplication against Hub echoes,
                // never upload to Hub or mint standalone Monitor/Notification entities.
                val (rfObsLat, rfObsLon) = resolveRfCoords(rf, userLoc, nowMs)
                val existingRemoteEcho = evaluated.keys.firstOrNull { k ->
                    evaluated[k]?.evidenceSources?.any { b -> b.facetKey.startsWith("rf:chan:${rf.freqHz}:") } == true
                }
                if (existingRemoteEcho != null) {
                    deduplicateRemoteRfEchoes(evaluated, existingRemoteEcho, rf.freqHz, rfObsLat, rfObsLon, rf.lastSeen)
                }
                continue
            }
            if (sig == null) {
                val invRf = KokohoSignatures.matchInvestigativeRfRange(context, rf.freqHz)
                if (invRf != null) {
                    val (invLat, invLon) = resolveRfCoords(rf, userLoc, nowMs)
                    val invFacet = "rf:inv:${rf.freqHz}:${invRf.mode}"
                    val invUuid = deterministicUuidV5(invFacet)
                    CoMovingTpmsTracker.recordEmitterSample(
                        emitterKey = invUuid,
                        timestampMs = rf.lastSeen,
                        signalDb = rf.peakSnrDb.toDouble(),
                        obsLat = invLat,
                        obsLon = invLon
                    )
                    if (invLat != null && invLon != null) {
                        localRawObservations += RawSensorReportCandidate(
                            facetKey = invFacet,
                            rawLat = invLat,
                            rawLon = invLon,
                            signalDb = rf.peakSnrDb.toDouble(),
                            modality = "RF_TIER_B",
                            additionalFacets = emptyList(),
                            agency = KokohoAgency.UNKNOWN,
                            label = invRf.mode,
                            propClass = "GROUND_DIRECT",
                            uncertaintyRadiusM = estimateRfDistanceMeters(rf.peakSnrDb, "DIRECT_TACTICAL").toDouble(),
                            isDerived = false,
                            localSightings = 1,
                            ssidHint = invRf.mode,
                            isFlagged = false,
                            obsTimestampMs = rf.lastSeen,
                            tier = KokohoSignatures.WatchlistTier.TIER_B,
                            adapterSource = "SDR_SWEEP"
                        )
                    }
                }
                continue
            }
            if (!sig.isAlertableDirectOrMobile) continue
            if (nacHexStr != null && !sig.nac.isNullOrBlank() && !sig.nac.equals(nacHexStr, ignoreCase = true)) continue

            val (rfObsLat, rfObsLon) = resolveRfCoords(rf, userLoc, nowMs)
            val agency = sig.agencyEnum

            // Along-track wide-area / non-localizing RF rejection:
            // Ground channels heard across >= 600m of observer travel without a sharp close-range SNR peak
            // (>= 38 dB and >= 10 dB contrast) or colocated co-moving fleet router are hilltop repeaters / wide-area carriers.
            if (sig.role != "AIR_ASSET" && rf.travelSpanM >= 600.0) {
                val snrContrast = rf.peakSnrDb - rf.minSnrDb
                val hasSharpClosePeak = rf.peakSnrDb >= 38 && snrContrast >= 10
                val hasColocatedAgencyRouter = ouiThreatUuids
                    .mapNotNull { evaluated[it] }
                    .any { target ->
                        target.agency == agency &&
                            abs(target.updatedAtMs - rf.lastSeen) <= COLOCATION_WINDOW_MS &&
                            spatiallyCompatible(rfObsLat, rfObsLon, target.lat, target.lon, COLOCATION_MAX_DIST_M)
                    }
                if (!hasSharpClosePeak && !hasColocatedAgencyRouter) {
                    RadioLog.recordRepeaterBurst(rf.lastSeen)
                    continue
                }
            }

            val resolvedNac = nacHexStr ?: if (rf.p25) (sig.nac ?: "P25") else "ANY"
            val facetKey = "rf:chan:${rf.freqHz}:$resolvedNac"
            val digitalSuffix = rf.digital?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            val rfBadge = EvidenceBadge(
                kind = "RF_${sig.mode}",
                facetKey = facetKey,
                detail = "${sig.alpha} (${"%.4f".format(Locale.US, rf.freqHz / 1e6)} MHz · ${rf.peakSnrDb} dB SNR$digitalSuffix)",
                weight = if (agency == KokohoAgency.DHS_INTEROP) 0.45 else 0.70,
                lastSeenMs = rf.lastSeen
            )

            if (agency == KokohoAgency.DHS_INTEROP && agency !in enabled) {
                if (isP25Verified) {
                    pendingInteropBadges += rfBadge.copy(detail = "${sig.alpha} Interop (${rf.peakSnrDb} dB SNR)")
                }
                continue
            }
            if (agency !in enabled) continue

            // Enrich an active co-located vehicle within <= 65 m (<= 150 m for unverified 799-816 MHz uplinks) & <= 45 s;
            // never mint standalone threats for unverified :ANY 799-816 MHz bursts or single-hit / repeater-capable < 30 dB bursts!
            val isUnverifiedPs700Or800Uplink = rf.freqHz in 799_000_000L..816_000_000L && !isP25Verified
            val maxColocDistM = if (isUnverifiedPs700Or800Uplink) 150.0 else 65.0
            val colocatedUuid: String? = evaluated.values
                .filter { target ->
                    target.uuid !in consumedRfUnitUuids &&
                        !target.isAircraft &&
                        !target.isDrone &&
                        !target.whatCode.equals("FACILITY", ignoreCase = true) &&
                        target.evidenceSources.any { b ->
                            val fk = b.facetKey.lowercase()
                            !fk.startsWith("rf:chan:") && !fk.startsWith("hw:kit:tpms:")
                        } &&
                        abs(target.updatedAtMs - rf.lastSeen) <= 45_000L &&
                        rfObsLat != null && rfObsLon != null &&
                        target.lat != null && target.lon != null &&
                        haversineMeters(rfObsLat, rfObsLon, target.lat, target.lon) <= maxColocDistM
                }
                .minByOrNull { target ->
                    haversineMeters(rfObsLat!!, rfObsLon!!, target.lat!!, target.lon!!)
                }
                ?.uuid

            if (colocatedUuid != null) {
                consumedRfUnitUuids += colocatedUuid
                val target = evaluated[colocatedUuid]!!
                val mergedBadges = (listOf(rfBadge) + target.evidenceSources).distinctBy { it.facetKey }
                val mergedCaps = (target.capabilities + KokohoSignatures.inferCapabilitiesFromEvidence(
                    mergedBadges.map { it.facetKey },
                    mergedBadges.map { it.detail } + target.recurrenceSummary
                )).distinct()
                val bumpedPosture = when {
                    (nowMs - rf.lastSeen <= 15_000L) && rf.peakSnrDb >= 38 && target.posture == PostureColor.YELLOW -> PostureColor.ORANGE
                    else -> target.posture
                }
                val updated = target.copy(
                    posture = bumpedPosture,
                    classificationConfidence = min(98, max(target.classificationConfidence + 8, 92)),
                    overallConfidence = ((min(98, max(target.classificationConfidence + 8, 92)) + target.spatialConfidence) / 2.0)
                        .roundToInt().coerceIn(1, 99),
                    evidenceSources = mergedBadges,
                    updatedAtMs = max(target.updatedAtMs, rf.lastSeen),
                    sightingCount = target.sightingCount + 1,
                    capabilities = mergedCaps
                )
                upsertAndFuseThreat(evaluated, updated)
                deduplicateRemoteRfEchoes(evaluated, colocatedUuid, rf.freqHz, rfObsLat, rfObsLon, rf.lastSeen)
                target.hardwareIdentifier?.let { macId ->
                    val targetFacet = "hw:mac:$macId"
                    for (idx in localRawObservations.indices) {
                        if (localRawObservations[idx].facetKey == targetFacet && !localRawObservations[idx].isFlagged) {
                            localRawObservations[idx] = localRawObservations[idx].copy(isFlagged = true)
                        }
                    }
                    KokohoSignatures.recordLocalMacCorroboration(
                        context = context,
                        mac = macId,
                        agency = updated.agency,
                        label = updated.recurrenceSummary,
                        isCorroborated = true,
                        capabilities = mergedCaps,
                        nowMs = nowMs
                    )
                }
                if (rfObsLat != null && rfObsLon != null) {
                    localRawObservations += RawSensorReportCandidate(
                        facetKey = facetKey,
                        rawLat = rfObsLat,
                        rawLon = rfObsLon,
                        signalDb = rf.peakSnrDb.toDouble(),
                        modality = "RF_${sig.mode}",
                        // Never bind shared RF channels into hardware MAC facets on the Hub across space/time!
                        additionalFacets = emptyList(),
                        agency = agency,
                        label = agency.friendlyLabel,
                        propClass = if (sig.role == "AIR_ASSET") "AIRBORNE" else "GROUND_DIRECT",
                        uncertaintyRadiusM = target.uncertaintyRadiusM.toDouble(),
                        isDerived = false,
                        localSightings = updated.sightingCount,
                        ssidHint = sig.alpha,
                        obsTimestampMs = rf.lastSeen,
                        adapterSource = "SDR_SWEEP"
                    )
                }
                continue
            }

            val isAirAssetRf = sig.role.equals("AIR_ASSET", ignoreCase = true) ||
                rf.freqHz in 118_000_000L..136_999_999L ||
                rf.freqHz in 225_000_000L..399_999_999L
            if (isAirAssetRf) {
                // Airband / AIR_ASSET RF must NEVER spawn a ground circle centered on the observer's own GPS dot!
                // Route onto active candidate airborne tracks in sector as a Bayesian side-input (`w_rf_side`) + co-occurrence log.
                val airRfBadge = rfBadge.copy(kind = "RF_AIRBAND")
                val candidateAir = (evaluated.values + remoteThreats.values.filter { it.uuid !in evaluated })
                    .filter { it.isAircraft && it.isPinpointed }
                    .filter { air ->
                        rfObsLat == null || rfObsLon == null || air.lat == null || air.lon == null ||
                            haversineMeters(rfObsLat, rfObsLon, air.lat, air.lon) <= 35_000.0
                    }
                if (candidateAir.isNotEmpty()) {
                    val sortedCands = candidateAir.sortedBy { air ->
                        val sameFam = (agency.isDhs && air.agency.isDhs) || agency == air.agency
                        (if (sameFam) 0 else 50_000) + air.estimatedDistanceM
                    }
                    val hexTuple = sortedCands.mapNotNull { it.aircraftHex }.distinct().take(6).joinToString(",")
                    if (hexTuple.isNotEmpty()) {
                        FieldTelemetryLogger.recordUserInteraction(
                            context = context,
                            action = "AIR_RF_COOCCURRENCE",
                            targetKey = "rf:${rf.freqHz}",
                            detail = "snr=${rf.peakSnrDb};agency=${agency.id};hexes=$hexTuple"
                        )
                    }
                    for (cand in sortedCands.take(2)) {
                        val baseAir = evaluated[cand.uuid] ?: cand
                        val mergedBadges = (baseAir.evidenceSources + airRfBadge).distinctBy { it.facetKey }
                        val mergedCaps = (baseAir.capabilities + "Tactical RF").distinct()
                        val bumpedConf = min(99, max(baseAir.classificationConfidence + 5, 90))
                        evaluated[baseAir.uuid] = baseAir.copy(
                            classificationConfidence = bumpedConf,
                            overallConfidence = ((bumpedConf + baseAir.spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99),
                            evidenceSources = mergedBadges,
                            updatedAtMs = max(baseAir.updatedAtMs, rf.lastSeen),
                            capabilities = mergedCaps,
                            shouldPersistLedger = false
                        )
                    }
                } else if (org.tucsoncommunity.kokoho.util.Prefs.flightCautionLevel(context) ==
                    org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID && rf.peakSnrDb >= 28
                ) {
                    val wideRadiusM = max(estimateRfDistanceMeters(rf.peakSnrDb, "AIR_ASSET"), 2_400)
                    val airCueUuid = deterministicUuidV5("aircue:$facetKey")
                    evaluated[airCueUuid] = EvaluatedThreat(
                        uuid = airCueUuid,
                        trackUuid = airCueUuid,
                        agency = agency,
                        label = agency.friendlyLabel,
                        posture = PostureColor.YELLOW,
                        overallConfidence = 64,
                        classificationConfidence = 88,
                        spatialConfidence = 40,
                        estimatedDistanceM = wideRadiusM,
                        uncertaintyRadiusM = wideRadiusM,
                        bearingDeg = null,
                        closingVelocityMps = null,
                        recurrenceSummary = "${sig.alpha} (${sig.description})",
                        evidenceSources = listOf(airRfBadge),
                        updatedAtMs = rf.lastSeen,
                        lat = rfObsLat,
                        lon = rfObsLon,
                        isApproximatedPosition = false,
                        isPinpointed = false,
                        isAircraft = true,
                        hardwareIdentifier = "${sig.alpha} · ${"%.4f".format(Locale.US, rf.freqHz / 1e6)} MHz",
                        sightingCount = rf.hitCount.coerceAtLeast(1),
                        capabilities = listOf("Tactical RF"),
                        shouldPersistLedger = false,
                        whatCode = "AIRCRAFT_CUE"
                    )
                }
                if (rfObsLat != null && rfObsLon != null) {
                    localRawObservations += RawSensorReportCandidate(
                        facetKey = facetKey,
                        rawLat = rfObsLat,
                        rawLon = rfObsLon,
                        signalDb = rf.peakSnrDb.toDouble(),
                        modality = "RF_${sig.mode}",
                        additionalFacets = candidateAir.mapNotNull { it.aircraftHex?.let { hx -> "adsb:icao:$hx" } }.distinct().take(4),
                        agency = agency,
                        label = agency.friendlyLabel,
                        propClass = "AIRBORNE",
                        uncertaintyRadiusM = 2_400.0,
                        isDerived = false,
                        localSightings = rf.hitCount.coerceAtLeast(1),
                        ssidHint = sig.alpha,
                        obsTimestampMs = rf.lastSeen,
                        adapterSource = "SDR_SWEEP"
                    )
                }
                continue
            }
            // Unverified 799-816 MHz uplinks require colocated vehicle corroboration (never mint solo RF entity, even on ramp).
            if (isUnverifiedPs700Or800Uplink) continue
            val isSustainedHostileProximityRamp =
                !KokohoSignatures.isDmAfbTrunkChannel(rf.freqHz) &&
                rf.hitCount >= 3 &&
                rf.peakSnrDb >= 42 &&
                (rf.peakSnrDb - rf.minSnrDb) >= 8
            // Unverified :ANY RF hits stay submerged unless they form a sustained hostile-band proximity ramp.
            if (!isP25Verified && !isSustainedHostileProximityRamp) continue
            // On repeater-capable VHF/UHF channels or any single-hit RF channel, < 30 dB stays submerged!
            if ((isRepeaterCapableVhfUhfHz(rf.freqHz) || rf.hitCount < 2) && rf.peakSnrDb < 30) continue

            // Standalone RF entity scoped to fixed initial episode coordinates (NEVER moving userLoc, preventing grid-boundary clones!)
            val rfAnchorLat = rf.firstLat ?: rfObsLat
            val rfAnchorLon = rf.firstLon ?: rfObsLon
            val gridSuffix = if (rfAnchorLat != null && rfAnchorLon != null) {
                "@${(rfAnchorLat * 100.0).roundToInt()},${(rfAnchorLon * 100.0).roundToInt()}"
            } else {
                ""
            }
            val uuid = deterministicUuidV5(facetKey + gridSuffix)
            val rawEstDistM = estimateRfDistanceMeters(rf.peakSnrDb, sig.role)

            val tri = recordAndTriangulate(
                uuid = uuid,
                gpsLat = rfObsLat,
                gpsLon = rfObsLon,
                signalDb = rf.peakSnrDb,
                estDistanceM = rawEstDistM,
                nowMs = rf.lastSeen,
                decayMs = triDecayMs,
                userLat = userLoc?.latitude,
                userLon = userLoc?.longitude,
                evalNowMs = nowMs
            )

            val isLiveRf = nowMs - rf.lastSeen <= 15_000L
            val isApproaching = !isAirAssetRf && isLiveRf && (rf.trend == RadioLog.Trend.CLOSER || tri.isClosing)
            val effectiveRfDistM = if (isAirAssetRf) max(tri.estimatedDistanceM, max(rawEstDistM, 1500)) else tri.estimatedDistanceM
            val effectiveRfRadiusM = if (isAirAssetRf) max(tri.uncertaintyRadiusM, max(rawEstDistM, 1500)) else tri.uncertaintyRadiusM
            val posture = when {
                !isAirAssetRf && effectiveRfDistM <= 250 -> PostureColor.RED
                isApproaching && effectiveRfDistM <= 600 -> PostureColor.ORANGE
                else -> PostureColor.YELLOW
            }

            val classConf = 88
            val spatConf = if (isAirAssetRf) min(tri.spatialConfidence, 40) else tri.spatialConfidence
            val combinedConf = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99)

            val branchFacets = sig.branch?.takeIf { it.isNotBlank() }?.let { listOf("who:$it") }.orEmpty()
            val rfBadges = if (branchFacets.isNotEmpty()) {
                listOf(
                    rfBadge,
                    EvidenceBadge(
                        kind = "MIL_BRANCH",
                        facetKey = branchFacets.first(),
                        detail = sig.alpha.ifBlank { sig.branch.orEmpty() },
                        weight = 0.70,
                        lastSeenMs = rf.lastSeen
                    )
                )
            } else {
                listOf(rfBadge)
            }
            val threat = EvaluatedThreat(
                uuid = uuid,
                trackUuid = uuid,
                agency = agency,
                label = if (agency == KokohoAgency.MILITARY && sig.alpha.isNotBlank()) sig.alpha else agency.friendlyLabel,
                posture = posture,
                overallConfidence = combinedConf,
                classificationConfidence = classConf,
                spatialConfidence = spatConf,
                estimatedDistanceM = effectiveRfDistM,
                uncertaintyRadiusM = effectiveRfRadiusM,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = "${sig.alpha} (${sig.description})",
                evidenceSources = rfBadges,
                updatedAtMs = rf.lastSeen,
                lat = tri.centerLat,
                lon = tri.centerLon,
                isApproximatedPosition = !isAirAssetRf && tri.isApproximatedPosition,
                isPinpointed = !isAirAssetRf && tri.isPinpointed,
                hardwareIdentifier = "${sig.alpha} · ${"%.4f".format(Locale.US, rf.freqHz / 1e6)} MHz",
                sightingCount = max(rf.hitCount, tri.sampleCount),
                capabilities = KokohoSignatures.inferCapabilitiesFromEvidence(listOf(facetKey), listOf(rfBadge.detail, sig.description)),
                shouldPersistLedger = false
            )
            if (mintEntities || (!isP25Verified && isSustainedHostileProximityRamp)) {
                upsertAndFuseThreat(evaluated, threat)
                if (!isAirAssetRf) {
                    localThreatCache[uuid] = evaluated[uuid] ?: threat
                }
                deduplicateRemoteRfEchoes(evaluated, uuid, rf.freqHz, rfAnchorLat, rfAnchorLon, rf.lastSeen)
            }
            if (!isAirAssetRf) {
                CoMovingTpmsTracker.recordEmitterSample(
                    emitterKey = uuid,
                    timestampMs = rf.lastSeen,
                    signalDb = rf.peakSnrDb.toDouble(),
                    obsLat = rfObsLat,
                    obsLon = rfObsLon
                )
            }
            if (rfObsLat != null && rfObsLon != null) {
                localRawObservations += RawSensorReportCandidate(
                    facetKey = facetKey,
                    rawLat = rfObsLat,
                    rawLon = rfObsLon,
                    signalDb = rf.peakSnrDb.toDouble(),
                    modality = "RF_${sig.mode}",
                    additionalFacets = branchFacets,
                    agency = agency,
                    label = agency.friendlyLabel,
                    propClass = if (sig.role == "AIR_ASSET") "AIRBORNE" else "GROUND_DIRECT",
                    uncertaintyRadiusM = tri.uncertaintyRadiusM.toDouble(),
                    isDerived = tri.isApproximatedPosition,
                    localSightings = tri.sampleCount.coerceAtLeast(1),
                    ssidHint = sig.alpha,
                    obsTimestampMs = rf.lastSeen,
                    adapterSource = "SDR_SWEEP"
                )
            }
        }

        // Fold any concurrent Federal Interop evidence into active specific DHS agency threats at the SAME scene (<= 300m & <= 60s)
        if (pendingInteropBadges.isNotEmpty()) {
            val dhsTargets = evaluated.values.filter {
                it.agency.isDhs &&
                    it.agency != KokohoAgency.DHS_INTEROP &&
                    !it.isAircraft &&
                    it.effectiveProximityM <= 400
            }
            for (target in dhsTargets) {
                val relevantInterop = pendingInteropBadges.filter { abs(target.updatedAtMs - it.lastSeenMs) <= 60_000L }
                if (relevantInterop.isEmpty()) continue
                val mergedBadges = (target.evidenceSources + relevantInterop).distinctBy { it.facetKey }
                val updated = target.copy(
                    classificationConfidence = min(99, target.classificationConfidence + 4),
                    evidenceSources = mergedBadges,
                    capabilities = (target.capabilities + KokohoSignatures.inferCapabilitiesFromEvidence(
                        mergedBadges.map { it.facetKey },
                        mergedBadges.map { it.detail }
                    )).distinct()
                )
                evaluated[target.uuid] = updated
                localThreatCache[target.uuid] = updated
            }
        }

        // 4. Active P25 talkgroups with direct mobile input heard recently (excluding repeater-only trunk traffic)
        for (tgRow in SdrRadio.p25Log.rows()) {
            val tgId = tgRow.tg ?: continue
            val inputHeardRecently = tgRow.inputAt > 0L && (nowMs - tgRow.inputAt <= rfWindowMs)
            if (!inputHeardRecently) continue
            val tgSig = KokohoSignatures.matchTalkgroup(tgId) ?: continue
            val agency = tgSig.agencyEnum
            if (agency !in enabled) continue

            val srcUnit = tgRow.lastSource ?: tgId
            val facetKey = "rf:rid:$srcUnit"
            val uuid = deterministicUuidV5(facetKey)
            val rawEstDistM = estimateRfDistanceMeters(if (tgRow.inputSnr > 0) tgRow.inputSnr else 25, "MOBILE_INPUT")
            val p25ObsLat = userLoc?.takeIf { abs(nowMs - tgRow.inputAt) <= 5_000L }?.latitude
            val p25ObsLon = userLoc?.takeIf { abs(nowMs - tgRow.inputAt) <= 5_000L }?.longitude
            val tri = recordAndTriangulate(
                uuid = uuid,
                gpsLat = p25ObsLat,
                gpsLon = p25ObsLon,
                signalDb = if (tgRow.inputSnr > 0) tgRow.inputSnr else 25,
                estDistanceM = rawEstDistM,
                nowMs = tgRow.inputAt,
                decayMs = triDecayMs,
                userLat = userLoc?.latitude,
                userLon = userLoc?.longitude,
                evalNowMs = nowMs
            )

            val posture = when {
                tri.estimatedDistanceM <= 300 -> PostureColor.RED
                (nowMs - tgRow.inputAt <= 15_000L && tri.isClosing) || tri.estimatedDistanceM <= 800 -> PostureColor.ORANGE
                else -> PostureColor.YELLOW
            }

            val classConf = 92
            val spatConf = max(tri.spatialConfidence, 72)
            val combinedConf = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99)

            val threat = EvaluatedThreat(
                uuid = uuid,
                trackUuid = uuid,
                agency = agency,
                label = agency.friendlyLabel,
                posture = posture,
                overallConfidence = combinedConf,
                classificationConfidence = classConf,
                spatialConfidence = spatConf,
                estimatedDistanceM = tri.estimatedDistanceM,
                uncertaintyRadiusM = tri.uncertaintyRadiusM,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = "${tgSig.label} (RID $srcUnit)",
                evidenceSources = listOf(
                    EvidenceBadge(
                        kind = "P25_UNIT",
                        facetKey = facetKey,
                        detail = "${agency.friendlyLabel} TG $tgId · RID $srcUnit (${tgRow.inputSnr} dB SNR)",
                        weight = 0.85,
                        lastSeenMs = tgRow.inputAt
                    )
                ),
                updatedAtMs = tgRow.inputAt,
                lat = tri.centerLat,
                lon = tri.centerLon,
                isApproximatedPosition = tri.isApproximatedPosition,
                isPinpointed = tri.isPinpointed,
                hardwareIdentifier = "RID $srcUnit (TG $tgId)",
                capabilities = listOf("Tactical RF")
            )
            if (mintEntities) {
                upsertAndFuseThreat(evaluated, threat)
            }
            if (p25ObsLat != null && p25ObsLon != null) {
                localRawObservations += RawSensorReportCandidate(
                    facetKey = facetKey,
                    rawLat = p25ObsLat,
                    rawLon = p25ObsLon,
                    signalDb = (if (tgRow.inputSnr > 0) tgRow.inputSnr else 25).toDouble(),
                    modality = "P25_UNIT",
                    additionalFacets = listOf("p25:tg:$tgId"),
                    agency = agency,
                    label = agency.friendlyLabel,
                    propClass = "GROUND_DIRECT",
                    uncertaintyRadiusM = tri.uncertaintyRadiusM.toDouble(),
                    isDerived = tri.isApproximatedPosition,
                    localSightings = tri.sampleCount.coerceAtLeast(1),
                    ssidHint = tgSig.label,
                    obsTimestampMs = tgRow.inputAt,
                    adapterSource = "SDR_SWEEP"
                )
            }
        }

        // 4B. Actual hardware GPS coordinates broadcast by P25 radios via Motorola LRRP PDU (`P25Pdu`)
        for (logFix in SdrRadio.p25Log.fixes()) {
            val pos = logFix.position
            if (pos.radio > 0 && pos.lat in -90.0..90.0 && pos.lon in -180.0..180.0 && !(abs(pos.lat) < 0.001 && abs(pos.lon) < 0.001)) {
                val existingFix = lrrpRadioFixes[pos.radio]
                if (existingFix == null || logFix.at >= existingFix.atMs) {
                    lrrpRadioFixes[pos.radio] = LrrpRadioFix(pos, logFix.hz ?: existingFix?.hz, logFix.nac ?: existingFix?.nac, logFix.at)
                }
            }
        }
        val retentionWindowMs = max(mapVisibilityMs, KokohoSignatures.MONITOR_ACTIVE_WINDOW_MS)
        lrrpRadioFixes.entries.removeIf { nowMs - it.value.atMs > retentionWindowMs }
        for ((radioId, fix) in lrrpRadioFixes) {
            if (nowMs - fix.atMs > retentionWindowMs) continue
            val pos = fix.pos
            val tg = SdrRadio.p25Log.talkgroupOf(radioId)
            if (tg != null && KokohoReferenceTables.lookupTalkgroup(tg)?.agencyCode == "IGNORE") continue
            val tgSig = tg?.let { KokohoSignatures.matchTalkgroup(it) }
            val freqSig = fix.hz?.let { KokohoSignatures.matchFrequency(it, includeRepeaters = true) }
            val resolvedPair: Pair<KokohoAgency, String> = when {
                tgSig != null -> tgSig.agencyEnum to "${tgSig.label} · LRRP GPS (RID $radioId)"
                freqSig != null -> freqSig.agencyEnum to "${freqSig.alpha} (${freqSig.description}) · LRRP GPS (RID $radioId)"
                fix.hz != null && fix.hz in 162_000_000L..174_000_000L -> {
                    val fedAgency = if (KokohoAgency.FEDERAL in enabled) KokohoAgency.FEDERAL else KokohoAgency.SUSPICIOUS
                    fedAgency to "Federal VHF P25 LRRP GPS (RID $radioId · ${"%.4f".format(Locale.US, fix.hz / 1e6)} MHz)"
                }
                fix.hz != null && fix.hz in 406_100_000L..420_000_000L -> {
                    val fedAgency = if (KokohoAgency.FEDERAL in enabled) KokohoAgency.FEDERAL else KokohoAgency.SUSPICIOUS
                    fedAgency to "Federal UHF P25 LRRP GPS (RID $radioId · ${"%.4f".format(Locale.US, fix.hz / 1e6)} MHz)"
                }
                fix.hz != null && fix.hz in 769_000_000L..861_000_000L -> {
                    val leAgency = if (KokohoAgency.POLICE in enabled) KokohoAgency.POLICE else if (KokohoAgency.SHERIFF in enabled) KokohoAgency.SHERIFF else KokohoAgency.SUSPICIOUS
                    leAgency to "P25 LRRP Radio GPS (RID $radioId · ${"%.4f".format(Locale.US, fix.hz / 1e6)} MHz)"
                }
                else -> {
                    val fallbackAgency = listOf(KokohoAgency.POLICE, KokohoAgency.SHERIFF, KokohoAgency.FEDERAL, KokohoAgency.SUSPICIOUS)
                        .firstOrNull { it in enabled } ?: continue
                    fallbackAgency to "P25 LRRP Radio GPS (RID $radioId)"
                }
            }
            val agency = resolvedPair.first
            val lrrpSuspiciousAllowed = agency == KokohoAgency.SUSPICIOUS && (
                KokohoAgency.SUSPICIOUS in enabled ||
                    enabled.any { it.isDhs || it == KokohoAgency.FEDERAL }
                )
            if (agency !in enabled && !lrrpSuspiciousAllowed) continue
            val summaryLabel = resolvedPair.second
            val radiusM = (pos.radiusM?.roundToInt() ?: 18).coerceIn(10, 150)
            val isPinpointed = radiusM <= 35
            val distM = if (userLoc != null) {
                haversineMeters(userLoc.latitude, userLoc.longitude, pos.lat, pos.lon).roundToInt().coerceAtLeast(10)
            } else {
                250
            }
            val bearingFromUser = if (userLoc != null) {
                bearingDeg(userLoc.latitude, userLoc.longitude, pos.lat, pos.lon).roundToInt()
            } else {
                null
            }
            val isLiveFix = nowMs - fix.atMs <= 30_000L
            val posture = when {
                isLiveFix && distM <= 300 -> PostureColor.RED
                distM <= 180 || (isLiveFix && distM <= 850) -> PostureColor.ORANGE
                else -> PostureColor.YELLOW
            }
            val classConf = if (tgSig != null || freqSig != null) 96 else 86
            val spatConf = if (isPinpointed) 97 else 88
            val combinedConf = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99)
            val altFt = pos.altitudeM?.let { (it * 3.28084).roundToInt() }
            val facetKey = "rf:rid:$radioId"
            val uuid = deterministicUuidV5(facetKey)
            val hzNote = fix.hz?.let { " · ${"%.4f".format(Locale.US, it / 1e6)} MHz" }.orEmpty()
            val tgNote = tg?.let { " · TG $it" }.orEmpty()
            val badgeDetail = "${agency.friendlyLabel} RID $radioId$tgNote$hzNote · GPS ${"%.5f".format(Locale.US, pos.lat)}, ${"%.5f".format(Locale.US, pos.lon)} (±${radiusM}m)"
            val lrrpThreat = EvaluatedThreat(
                uuid = uuid,
                trackUuid = uuid,
                agency = agency,
                label = agency.friendlyLabel,
                posture = posture,
                overallConfidence = combinedConf,
                classificationConfidence = classConf,
                spatialConfidence = spatConf,
                estimatedDistanceM = distM,
                uncertaintyRadiusM = radiusM,
                bearingDeg = bearingFromUser,
                closingVelocityMps = null,
                recurrenceSummary = summaryLabel,
                evidenceSources = listOf(
                    EvidenceBadge(
                        kind = "P25_LRRP_GPS",
                        facetKey = facetKey,
                        detail = badgeDetail,
                        weight = 0.96,
                        lastSeenMs = fix.atMs
                    )
                ),
                updatedAtMs = fix.atMs,
                lat = pos.lat,
                lon = pos.lon,
                isApproximatedPosition = true,
                isPinpointed = isPinpointed,
                altitudeFtAgl = altFt,
                hardwareIdentifier = "RID $radioId${tg?.let { " (TG $it)" }.orEmpty()}",
                sightingCount = 1,
                capabilities = listOf("Tactical RF", "LRRP GPS")
            )
            if (mintEntities) {
                upsertAndFuseThreat(evaluated, lrrpThreat)
            }
            localRawObservations += RawSensorReportCandidate(
                facetKey = facetKey,
                rawLat = pos.lat,
                rawLon = pos.lon,
                signalDb = 45.0,
                modality = "P25_LRRP_GPS",
                additionalFacets = listOfNotNull(
                    tg?.let { "p25:tg:$it" },
                    fix.hz?.let { "rf:chan:$it:${fix.nac ?: "ANY"}" }
                ),
                agency = agency,
                label = agency.friendlyLabel,
                propClass = "GROUND_DIRECT",
                uncertaintyRadiusM = radiusM.toDouble(),
                isDerived = true,
                localSightings = 1,
                ssidHint = summaryLabel,
                obsTimestampMs = fix.atMs,
                adapterSource = "SDR_SWEEP"
            )
        }

    }


    internal fun isFacilityEvaluatedThreat(t: EvaluatedThreat): Boolean =
        t.whatCode.equals("FACILITY", ignoreCase = true) ||
            t.derivedCard?.subjectKindHint.equals("FACILITY", ignoreCase = true) ||
            t.hardwareIdentifier?.let { KokohoSignatures.isFacilityCandidate(it, t.label) } == true ||
            t.evidenceSources.any { b ->
                val maybeMac = b.facetKey.removePrefix("hw:mac:").removePrefix("HW:MAC:")
                maybeMac.length == 17 && KokohoSignatures.isFacilityCandidate(maybeMac, b.detail)
            }

    internal fun evaluateLocalTpmsAgentCorroboration(
        context: Context,
        nowMs: Long,
        triDecayMs: Long,
        enabled: Set<KokohoAgency>,
        userLoc: android.location.Location?,
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>
    ) {
        val allGroundThreats = evaluated.values.filter { t ->
            !t.isAircraft &&
                !t.isDrone &&
                t.agency != KokohoAgency.DRONE &&
                !isFacilityEvaluatedThreat(t)
        }
        val activeLocalGroundEmitters = allGroundThreats.filter { t ->
            (lastHeardByLocalHardwareAtMs[t.uuid] ?: 0L).let { it > 0L && (nowMs - it) <= 45_000L } &&
                t.estimatedDistanceM <= 350
        }
        val hasAnyPossibleVehicleOrGroundDetection = activeLocalGroundEmitters.isNotEmpty() ||
            localRawObservations.any {
                it.propClass == "GROUND_DIRECT" &&
                    !it.facetKey.startsWith("uas:", ignoreCase = true) &&
                    !it.facetKey.startsWith("adsb:", ignoreCase = true) &&
                    !KokohoSignatures.isFacilityCandidate(it.facetKey.removePrefix("hw:mac:"), it.ssidHint) &&
                    (nowMs - it.obsTimestampMs) <= 45_000L
            }
        val closeGroundAgents = activeLocalGroundEmitters.filter { t ->
            t.agency != KokohoAgency.DHS_INTEROP &&
                (lastHeardByLocalHardwareAtMs[t.uuid] ?: 0L).let { it > 0L && (nowMs - it) <= 25_000L } &&
                t.estimatedDistanceM <= 180
        }
        if (hasAnyPossibleVehicleOrGroundDetection) {
            org.tucsoncommunity.kokoho.sdr.SdrRadio.requestTpmsHarvest(nowMs)
        }

        val liveTpms = org.tucsoncommunity.kokoho.sdr.TpmsLog.current(nowMs)
            .filter { nowMs - it.lastSeen <= 45_000L }
        val collectNonOwnTpmsNow = KinematicPrivacyGate.shouldCollectNonOwnTpms(
            hasActiveGroundOrVehicleDetection = hasAnyPossibleVehicleOrGroundDetection,
            nowMs = nowMs
        )

        val standaloneVerifiedByEntity = LinkedHashMap<String, MutableList<Pair<org.tucsoncommunity.kokoho.sdr.TpmsLog.Entry, KokohoSignatures.LearnedTpmsIntel>>>()

        for (entry in liveTpms) {
            val freshUserLoc = userLoc?.takeIf { abs(nowMs - entry.lastSeen) <= 5_000L }
            val obsLat = entry.lastLat ?: entry.firstLat ?: freshUserLoc?.latitude
            val obsLon = entry.lastLon ?: entry.firstLon ?: freshUserLoc?.longitude

            KokohoSignatures.observeTpmsAmbient(
                context = context,
                rawFacetKey = entry.facetKey,
                lat = obsLat,
                lon = obsLon,
                hasNearbyAgent = hasAnyPossibleVehicleOrGroundDetection,
                nowMs = entry.lastSeen
            )
            if (KokohoSignatures.isOwnVehicleTpms(context, entry.facetKey)) continue

            if (collectNonOwnTpmsNow) {
                CoMovingTpmsTracker.recordTpmsSample(
                    context = context,
                    rawTpmsFacetKey = entry.facetKey,
                    timestampMs = entry.lastSeen,
                    rssiDb = entry.lastSnrDb.toDouble()
                )
                val tpmsTier = KokohoSignatures.classifySignalTier(context, entry.facetKey)
                RecentSignalRingBuffer.record(
                    context = context,
                    facetKey = entry.facetKey,
                    tier = tpmsTier,
                    modality = "TPMS",
                    signalDb = entry.peakSnrDb.toDouble(),
                    label = "${entry.reading.protocol} ${entry.reading.id}",
                    lat = obsLat,
                    lon = obsLon,
                    timestampMs = entry.lastSeen
                )
                if (tpmsTier == KokohoSignatures.WatchlistTier.TIER_B && obsLat != null && obsLon != null) {
                    val tpmsAdapter = if (entry.reading.protocol.equals("BLE", ignoreCase = true)) "BLE" else "SDR_SWEEP"
                    localRawObservations += RawSensorReportCandidate(
                        facetKey = entry.facetKey,
                        rawLat = obsLat,
                        rawLon = obsLon,
                        signalDb = entry.peakSnrDb.toDouble(),
                        modality = "TPMS_CANDIDATE",
                        additionalFacets = emptyList(),
                        agency = KokohoAgency.UNKNOWN,
                        label = "Vehicle TPMS (${entry.reading.protocol})",
                        propClass = "GROUND_DIRECT",
                        uncertaintyRadiusM = 65.0,
                        isDerived = false,
                        localSightings = entry.sightings.coerceAtLeast(1),
                        ssidHint = "${entry.reading.protocol} ${entry.reading.id}",
                        isFlagged = false,
                        obsTimestampMs = entry.lastSeen,
                        tier = KokohoSignatures.WatchlistTier.TIER_B,
                        adapterSource = tpmsAdapter
                    )
                }
            }

            val colocatedCandidates = if (nowMs - entry.lastSeen <= 30_000L) {
                closeGroundAgents.filter { t ->
                    t.estimatedDistanceM <= 120 &&
                        spatiallyCompatible(obsLat, obsLon, t.lat, t.lon, 120.0)
                }
            } else {
                emptyList()
            }

            if (colocatedCandidates.size == 1) {
                val target = evaluated[colocatedCandidates.single().uuid] ?: colocatedCandidates.single()
                val stableEntityUuid = target.hardwareIdentifier
                    ?.removePrefix("hw:mac:")
                    ?.removePrefix("HW:MAC:")
                    ?.takeIf { it.length == 17 && it.count { c -> c == ':' } == 5 }
                    ?.let { deterministicUuidV5("hw:mac:${KokohoSignatures.routerRadioGroupKey(it)}") }
                    ?: target.uuid
                val wr = KokohoSignatures.getWitnessReport(context, target.uuid, approvedOnly = false)
                    ?: KokohoSignatures.getWitnessReport(context, stableEntityUuid, approvedOnly = false)
                val intel = KokohoSignatures.recordTpmsAgentCorroboration(
                    context = context,
                    reading = entry.reading,
                    entityUuid = stableEntityUuid,
                    agency = target.agency,
                    label = target.label,
                    lat = obsLat ?: target.lat,
                    lon = obsLon ?: target.lon,
                    witnessVerified = false,
                    nowMs = entry.lastSeen
                )
                if (intel != null && KokohoSignatures.isTpmsVerifiedAgentChassis(context, intel)) {
                    val psiPart = entry.reading.psi?.let { " · ${it.roundToInt()} psi" }.orEmpty()
                    val badge = EvidenceBadge(
                        kind = "TPMS_CHASSIS",
                        facetKey = entry.facetKey,
                        detail = "Vehicle TPMS ${entry.reading.protocol} ${entry.reading.id}$psiPart",
                        weight = 0.65,
                        lastSeenMs = entry.lastSeen
                    )
                    val mergedBadges = (target.evidenceSources + badge).distinctBy { it.facetKey }
                    val mergedCaps = (target.capabilities + "Vehicle TPMS").distinct()
                    val updatedTarget = target.copy(
                        classificationConfidence = min(99, max(target.classificationConfidence + 4, 92)),
                        overallConfidence = ((min(99, max(target.classificationConfidence + 4, 92)) + target.spatialConfidence) / 2.0)
                            .roundToInt().coerceIn(1, 99),
                        evidenceSources = mergedBadges,
                        updatedAtMs = max(target.updatedAtMs, entry.lastSeen),
                        capabilities = mergedCaps
                    )
                    upsertAndFuseThreat(evaluated, updatedTarget)
                    val targetPrimaryKey = target.hardwareIdentifier?.let { "hw:mac:$it" }
                        ?: target.evidenceSources.firstOrNull()?.facetKey
                    if (targetPrimaryKey != null) {
                        for (idx in localRawObservations.indices) {
                            if (localRawObservations[idx].facetKey == targetPrimaryKey) {
                                val prevAdd = localRawObservations[idx].additionalFacets
                                if (entry.facetKey !in prevAdd) {
                                    localRawObservations[idx] = localRawObservations[idx].copy(
                                        additionalFacets = prevAdd + entry.facetKey
                                    )
                                }
                            }
                        }
                    }
                }
                continue
            }

            // No unambiguous active router/kit/RF signal right now: ONLY surface standalone alert if this TPMS sensor
            // has already graduated to verified agent chassis status (`learned_tpms_v1` Tier A).
            val verified = KokohoSignatures.lookupVerifiedAgentTpms(context, entry.facetKey) ?: continue
            if (verified.agencyEnum !in enabled) continue
            standaloneVerifiedByEntity.getOrPut(verified.boundEntityUuid) { mutableListOf() }.add(entry to verified)
        }

        // Apply Co-Moving TPMS RSSI narrowing & Mobile Vehicle vs Fixed Infrastructure disambiguation
        for (groundUuid in evaluated.keys.toList()) {
            val target = evaluated[groundUuid] ?: continue
            if (target.isAircraft || target.isDrone || target.agency == KokohoAgency.DRONE || isFacilityEvaluatedThreat(target)) continue
            val candidateEmitterKeys = buildList {
                add(target.uuid)
                target.hardwareIdentifier?.let { hw ->
                    val cleanMac = hw.removePrefix("hw:mac:").removePrefix("HW:MAC:")
                    if (cleanMac.length == 17 && cleanMac.count { it == ':' } == 5) {
                        add(deterministicUuidV5("hw:mac:${KokohoSignatures.routerRadioGroupKey(cleanMac)}"))
                        add(deterministicUuidV5("hw:mac:${KokohoSignatures.normalizeMac(cleanMac)}"))
                    }
                }
                for (b in target.evidenceSources) {
                    add(deterministicUuidV5(b.facetKey))
                }
            }.distinct()
            val isExplicitVehOrShiftFresh = target.hardwareIdentifier?.let { hw ->
                val cleanMac = hw.removePrefix("hw:mac:").removePrefix("HW:MAC:")
                val grp = if (cleanMac.length == 17 && cleanMac.count { it == ':' } == 5) {
                    KokohoSignatures.routerRadioGroupKey(cleanMac)
                } else null
                grp != null && DeviceRegistry.hasExplicitVehicleOrShiftFreshInGroup(grp)
            } == true
            val disambig = candidateEmitterKeys.asSequence()
                .map { key ->
                    CoMovingTpmsTracker.evaluateEmitter(
                        context = context,
                        emitterKey = key,
                        nowMs = nowMs,
                        stationaryCentroidLocked = target.isApproximatedPosition && target.uncertaintyRadiusM <= 120,
                        isExplicitVehicleOrShiftFresh = isExplicitVehOrShiftFresh
                    )
                }
                .firstOrNull { it.posture != CoMovingTpmsTracker.ChassisPosture.UNKNOWN }
                ?: CoMovingTpmsTracker.evaluateEmitter(
                    context = context,
                    emitterKey = target.uuid,
                    nowMs = nowMs,
                    stationaryCentroidLocked = target.isApproximatedPosition && target.uncertaintyRadiusM <= 120,
                    isExplicitVehicleOrShiftFresh = isExplicitVehOrShiftFresh
                )
            when (disambig.posture) {
                CoMovingTpmsTracker.ChassisPosture.MOBILE_VEHICLE -> {
                    val tpmsBadges = disambig.coMovingMatches.take(4).map { m ->
                        EvidenceBadge(
                            kind = "TPMS_CHASSIS",
                            facetKey = m.tpmsFacetKey,
                            detail = String.format(
                                Locale.US,
                                "Co-Moving TPMS %s (score=%.2f · r=%.2f)",
                                m.tpmsFacetKey.removePrefix("hw:kit:tpms:"),
                                m.coMovingScore,
                                m.rssiCorrelation
                            ),
                            weight = 0.80,
                            lastSeenMs = target.updatedAtMs
                        )
                    }
                    val mergedBadges = (target.evidenceSources + tpmsBadges).distinctBy { it.facetKey }
                    val cleanedCaps = target.capabilities.filterNot { it == CoMovingTpmsTracker.ChassisPosture.FIXED_INFRA.label }
                    val mergedCaps = (cleanedCaps + listOf("Vehicle TPMS", CoMovingTpmsTracker.ChassisPosture.MOBILE_VEHICLE.label)).distinct()
                    val bumpedClass = min(99, max(target.classificationConfidence + 6, 86))
                    val updated = target.copy(
                        classificationConfidence = bumpedClass,
                        overallConfidence = ((bumpedClass + target.spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99),
                        evidenceSources = mergedBadges,
                        capabilities = mergedCaps
                    )
                    evaluated[target.uuid] = updated
                    localThreatCache[target.uuid] = updated
                }
                CoMovingTpmsTracker.ChassisPosture.FIXED_INFRA -> {
                    if (CoMovingTpmsTracker.ChassisPosture.MOBILE_VEHICLE.label !in target.capabilities &&
                        "Vehicle TPMS" !in target.capabilities
                    ) {
                        val mergedCaps = (target.capabilities + CoMovingTpmsTracker.ChassisPosture.FIXED_INFRA.label).distinct()
                        val updated = target.copy(capabilities = mergedCaps)
                        evaluated[target.uuid] = updated
                        localThreatCache[target.uuid] = updated
                    }
                }
                CoMovingTpmsTracker.ChassisPosture.UNKNOWN -> Unit
            }

            if (disambig.posture != CoMovingTpmsTracker.ChassisPosture.UNKNOWN) {
                val extraFacets = disambig.toAdditionalFacets()
                val topCorr = disambig.bestRssiCorrelation
                val targetFacetSet = buildSet {
                    target.hardwareIdentifier?.let { add("hw:mac:$it") }
                    target.evidenceSources.forEach { add(it.facetKey) }
                }
                for (idx in localRawObservations.indices) {
                    val obs = localRawObservations[idx]
                    if (obs.facetKey in targetFacetSet || deterministicUuidV5(obs.facetKey) == target.uuid) {
                        localRawObservations[idx] = obs.copy(
                            additionalFacets = (obs.additionalFacets + extraFacets).distinct(),
                            rssiCorr = topCorr ?: obs.rssiCorr,
                            tpmsDisambig = disambig.posture.code
                        )
                    }
                }
            }
        }

        // Also enrich non-alerting Tier B ground observations with any co-moving TPMS or fixed-infra disambiguation
        for (idx in localRawObservations.indices) {
            val obs = localRawObservations[idx]
            if (obs.tier != KokohoSignatures.WatchlistTier.TIER_B || obs.facetKey.startsWith("hw:kit:tpms:")) continue
            val obsUuid = deterministicUuidV5(obs.facetKey)
            val disambig = CoMovingTpmsTracker.evaluateEmitter(context, obsUuid, nowMs)
            if (disambig.posture != CoMovingTpmsTracker.ChassisPosture.UNKNOWN) {
                localRawObservations[idx] = obs.copy(
                    additionalFacets = (obs.additionalFacets + disambig.toAdditionalFacets()).distinct(),
                    rssiCorr = disambig.bestRssiCorrelation ?: obs.rssiCorr,
                    tpmsDisambig = disambig.posture.code
                )
            }
        }

        for ((entityUuid, wheelItems) in standaloneVerifiedByEntity) {
            val leadIntel = wheelItems.first().second
            val agency = leadIntel.agencyEnum
            val newestSeen = wheelItems.maxOf { it.first.lastSeen }
            val peakSnr = wheelItems.maxOf { it.first.peakSnrDb }
            val sampleWithLoc = wheelItems.firstOrNull { (it.first.lastLat ?: it.first.firstLat) != null }?.first
                ?: wheelItems.first().first
            val freshUserLoc = userLoc?.takeIf { abs(nowMs - newestSeen) <= 5_000L }
            val obsLat = sampleWithLoc.lastLat ?: sampleWithLoc.firstLat ?: freshUserLoc?.latitude
            val obsLon = sampleWithLoc.lastLon ?: sampleWithLoc.firstLon ?: freshUserLoc?.longitude

            val rawEstDistM = when {
                peakSnr >= 26 -> 30
                peakSnr >= 18 -> 55
                else -> 85
            }
            val tri = recordAndTriangulate(
                uuid = entityUuid,
                gpsLat = obsLat,
                gpsLon = obsLon,
                signalDb = peakSnr,
                estDistanceM = rawEstDistM,
                nowMs = newestSeen,
                decayMs = triDecayMs,
                userLat = userLoc?.latitude,
                userLon = userLoc?.longitude,
                evalNowMs = nowMs
            )

            val badges = wheelItems.map { (e, intel) ->
                val psiVal = e.reading.psi?.roundToInt() ?: intel.lastPsi
                val psiPart = psiVal?.let { " · $it psi" }.orEmpty()
                EvidenceBadge(
                    kind = "TPMS_CHASSIS",
                    facetKey = e.facetKey,
                    detail = "Corroborated ${agency.friendlyLabel} vehicle TPMS (${e.reading.protocol} ${e.reading.id}$psiPart)",
                    weight = 0.85,
                    lastSeenMs = e.lastSeen
                )
            }
            val posture = when {
                tri.estimatedDistanceM <= 250 -> PostureColor.RED
                tri.estimatedDistanceM <= 600 -> PostureColor.ORANGE
                else -> PostureColor.YELLOW
            }
            val classConf = if (wheelItems.any { it.second.witnessVerified } || wheelItems.size >= 2) 94 else 88
            val spatConf = max(tri.spatialConfidence, 68)
            val combinedConf = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99)
            val wheelSummary = wheelItems.joinToString(", ") { "${it.first.reading.protocol} ${it.first.reading.id}" }

            val threat = EvaluatedThreat(
                uuid = entityUuid,
                trackUuid = entityUuid,
                agency = agency,
                label = agency.friendlyLabel,
                posture = posture,
                overallConfidence = combinedConf,
                classificationConfidence = classConf,
                spatialConfidence = spatConf,
                estimatedDistanceM = tri.estimatedDistanceM,
                uncertaintyRadiusM = tri.uncertaintyRadiusM.coerceAtMost(120),
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = "${agency.friendlyLabel} Vehicle (TPMS $wheelSummary)",
                evidenceSources = badges,
                updatedAtMs = newestSeen,
                lat = tri.centerLat,
                lon = tri.centerLon,
                isApproximatedPosition = tri.isApproximatedPosition,
                isPinpointed = tri.isPinpointed,
                hardwareIdentifier = badges.first().facetKey,
                sightingCount = max(tri.sampleCount, wheelItems.maxOf { it.first.sightings }),
                capabilities = listOf("Vehicle TPMS")
            )
            upsertAndFuseThreat(evaluated, threat)
            if (obsLat != null && obsLon != null) {
                val verifiedTpmsAdapter = if (wheelItems.any { it.first.reading.protocol.equals("BLE", ignoreCase = true) }) "BLE" else "SDR_SWEEP"
                localRawObservations += RawSensorReportCandidate(
                    facetKey = badges.first().facetKey,
                    rawLat = obsLat,
                    rawLon = obsLon,
                    signalDb = peakSnr.toDouble(),
                    modality = "TPMS_CHASSIS",
                    additionalFacets = badges.drop(1).map { it.facetKey },
                    agency = agency,
                    label = agency.friendlyLabel,
                    propClass = "GROUND_DIRECT",
                    uncertaintyRadiusM = tri.uncertaintyRadiusM.coerceAtMost(120).toDouble(),
                    isDerived = tri.isApproximatedPosition,
                    localSightings = threat.sightingCount,
                    ssidHint = "${wheelItems.first().first.reading.protocol} TPMS",
                    isFlagged = true,
                    obsTimestampMs = newestSeen,
                    adapterSource = verifiedTpmsAdapter
                )
            }
        }
    }


    internal fun preindexTacticalKitSnapshots(
        localDevices: List<DeviceRegistry.Snapshot>,
        userLoc: android.location.Location?,
        nowMs: Long
    ): List<PreindexedKitSnap> {
        val out = ArrayList<PreindexedKitSnap>()
        for (snap in localDevices) {
            if (KokohoSignatures.isFixedRoomOrBuildingWifiAp(snap)) continue
            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            if (KokohoSignatures.isAxonNetworksConsumerRouter(normMac, snap.name, snap.vendor)) continue
            if (KokohoSignatures.isHiddenWifiAxonOuiInfra(normMac, snap.source, snap.name, snap.advert, snap.sources)) continue
            val bleKind = KokohoSignatures.classifyBleTacticalPayload(snap.advert)
            if (bleKind == null && !KokohoSignatures.isCompanionKitDevice(normMac, snap.name, snap.vendor, snap.advert)) continue
            if (KokohoSignatures.isRetailZebraClusterMember(normMac, snap.name, localDevices, true)) continue
            val freshLoc = userLoc?.takeIf { abs(nowMs - snap.lastSeen) <= 5_000L }
            val kLat = snap.broadcast?.lat ?: snap.located?.lat ?: snap.lastPosition?.lat ?: snap.place?.lat ?: freshLoc?.latitude
            val kLon = snap.broadcast?.lon ?: snap.located?.lon ?: snap.lastPosition?.lon ?: snap.place?.lon ?: freshLoc?.longitude
            out += PreindexedKitSnap(
                normMac = normMac,
                groupKey = KokohoSignatures.routerRadioGroupKey(normMac),
                snap = snap,
                bleKind = bleKind,
                lat = kLat,
                lon = kLon
            )
        }
        return out
    }

}
