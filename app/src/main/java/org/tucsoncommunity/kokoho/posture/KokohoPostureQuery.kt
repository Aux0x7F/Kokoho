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
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.PINPOINT_POINT_RADIUS_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastPostureColor
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.latestSnapshot
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.latestSnapshotWindow
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveUserLocation
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.effectiveNowMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isRealAndroidMainThread
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.sanitizeDroneOperatorSuffix
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.extractDroneTelemetryFromFacets
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isStandaloneDroneOperator
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.defaultDroneLabelForThreatLevel
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isDroneAllowedByCautionPolicy
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.spatiallyCompatible
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.bearingDeg
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isAircraftAgencyAllowedForMap
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isAircraftAllowedOnMapByCautionPolicy
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.canonicalUnificationKeys
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.buildFallbackDerivedCard
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.mergeOrFindExistingWitnessTarget

/**
 * Read-only posture snapshot, immediate map peek, searchable entity aggregation, and UUID/agency
 * lookup projections.
 */
object KokohoPostureQuery {
    fun peekImmediateMapSnapshot(context: Context, nowMs: Long = System.currentTimeMillis()): PostureSnapshot {
        val activeWindow = KokohoSignatures.getMapTimeWindow(context)
        val cachedSnap = latestSnapshot
        if (cachedSnap != null && latestSnapshotWindow == activeWindow && abs(nowMs - cachedSnap.evaluatedAtMs) <= 20_000L) {
            return cachedSnap
        }
        val mapVisible = KokohoSignatures.getMapVisibleAgencies(context)
        val airEnabled = KokohoSignatures.getEnabledAircraftAgencies(context)
        val alarmEnabled = KokohoSignatures.getEnabledAgencies(context)
        val mapVisibilityMs = activeWindow.windowMs
        val byUuid = LinkedHashMap<String, EvaluatedThreat>()

        if (cachedSnap != null) {
            for (t in cachedSnap.mapThreats) byUuid[t.uuid] = t
            for (t in cachedSnap.activeThreats) byUuid.putIfAbsent(t.uuid, t)
        }
        for ((id, t) in localThreatCache) {
            if (!KokohoEntityLedger.isSuppressedFalsePositiveThreat(t, forLedgerPersistence = false)) {
                byUuid.putIfAbsent(id, t)
            }
        }
        for (p in KokohoEntityLedger.peekMemoryMirrorWithinWindow(context, nowMs, mapVisibilityMs)) {
            if (!KokohoEntityLedger.isSuppressedFalsePositiveThreat(p, forLedgerPersistence = true)) {
                byUuid.putIfAbsent(p.uuid, p)
            }
        }
        if (KokohoSignatures.isAuxnetEnabled(context)) {
            val existingCanonKeys = HashSet<String>()
            for (t in byUuid.values) {
                existingCanonKeys.addAll(canonicalUnificationKeys(t))
            }
            for (remote in KokohoHubClient.activeObjects(nowMs, mapVisibilityMs)) {
                if (remote.uuid in byUuid) continue
                val remoteCanon = canonicalUnificationKeys(
                    facets = remote.classification.evidenceSources.map { it.facetKey },
                    hardwareIdentifier = remote.classification.evidenceSources.firstOrNull()?.facetKey
                )
                if (remoteCanon.isNotEmpty() && remoteCanon.any { it in existingCanonKeys }) continue
                if (remote.location.propagationClass.equals("REPEATER_INFRASTRUCTURE", ignoreCase = true)) continue
                val remoteWhat = remote.whatCode?.trim()?.uppercase(Locale.US)
                val remoteSubj = remote.derivedCard?.subjectKindHint?.trim()?.uppercase(Locale.US)
                val isAir = !remote.classification.category.equals("DRONE", ignoreCase = true) &&
                    remoteWhat != "UAS" && remoteWhat != "DRONE" &&
                    remote.classification.evidenceSources.none { it.facetKey.startsWith("uas:", ignoreCase = true) } && (
                        remote.location.propagationClass.equals("AIRBORNE", ignoreCase = true) ||
                            remoteWhat == "AIRCRAFT" || remoteWhat == "HELICOPTER" || remoteWhat == "FIXED_WING" ||
                            remoteSubj == "AIRCRAFT" ||
                            remote.classification.evidenceSources.any {
                                it.kind.contains("ADSB", ignoreCase = true) ||
                                    it.facetKey.startsWith("adsb:", ignoreCase = true) ||
                                    it.facetKey.startsWith("ICAO:", ignoreCase = true)
                            }
                        )
                if (isAir && nowMs - remote.updatedAtMs > mapVisibilityMs) continue
                val ag = KokohoAgency.fromCode(remote.classification.category) ?: KokohoAgency.UNKNOWN
                val uncertM = remote.location.uncertaintyRadiusM.roundToInt().coerceAtLeast(15)
                val badges = remote.classification.evidenceSources.map {
                    EvidenceBadge(it.kind, it.facetKey, it.detail, it.weight, it.lastSeenMs)
                }
                val isDroneObj = !isAir && (ag == KokohoAgency.DRONE || badges.any { it.facetKey.startsWith("uas:", true) })
                val droneMeta = if (isDroneObj) extractDroneTelemetryFromFacets(badges.map { it.facetKey }) else null
                val remoteHex = badges.firstOrNull {
                    it.facetKey.startsWith("adsb:icao:", true) || it.facetKey.startsWith("ICAO:", true)
                }?.facetKey?.substringAfterLast(':')?.uppercase(Locale.US)
                val remoteThreatLevel = if (remote.threatLevel in 1..5) remote.threatLevel else 1
                val remoteMinUncertM = (remote.minUncertaintyRadiusM ?: remote.location.minUncertaintyRadiusM)
                    ?.takeIf { it.isFinite() && it > 0.0 }
                    ?.roundToInt()
                    ?.coerceIn(1, uncertM)
                val remoteLiveDriftM = if (isAir || isDroneObj || remoteWhat == "FACILITY" ||
                    badges.any { it.kind.equals("WITNESS_REPORT", true) || it.facetKey.startsWith("witness:", true) } ||
                    (nowMs - remote.updatedAtMs) > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS
                ) {
                    null
                } else {
                    (remote.liveDriftRadiusM ?: remote.location.liveDriftRadiusM)
                        ?.takeIf { it.isFinite() && it > 0.0 }
                        ?.roundToInt()
                }
                byUuid[remote.uuid] = EvaluatedThreat(
                    uuid = remote.uuid,
                    trackUuid = remote.trackUuid,
                    agency = ag,
                    label = remote.classification.label.ifBlank {
                        if (isDroneObj) defaultDroneLabelForThreatLevel(remoteThreatLevel) else ag.friendlyLabel
                    },
                    posture = PostureColor.YELLOW,
                    overallConfidence = (remote.confidence.overall * 100).roundToInt().coerceIn(1, 99),
                    classificationConfidence = (remote.confidence.classification * 100).roundToInt().coerceIn(1, 99),
                    spatialConfidence = (remote.confidence.spatial * 100).roundToInt().coerceIn(1, 99),
                    estimatedDistanceM = 9_999,
                    uncertaintyRadiusM = uncertM,
                    bearingDeg = remote.location.bearingDeg?.roundToInt(),
                    closingVelocityMps = remote.location.velocityMps,
                    recurrenceSummary = remote.classification.recurrenceSummary,
                    evidenceSources = badges,
                    updatedAtMs = remote.updatedAtMs,
                    lat = remote.location.lat,
                    lon = remote.location.lon,
                    isApproximatedPosition = true,
                    isPinpointed = if (isAir) uncertM <= 65 else uncertM <= PINPOINT_POINT_RADIUS_M,
                    isAircraft = isAir,
                    aircraftTrackDeg = droneMeta?.headingDeg ?: remote.location.bearingDeg,
                    aircraftHex = remoteHex,
                    isDrone = isDroneObj,
                    altitudeFtAgl = remote.location.altitudeFtAgl
                        ?: remote.location.altitudeFt
                        ?: remote.location.altitudeM?.let { (it * 3.28084).roundToInt() }
                        ?: droneMeta?.altFtAgl,
                    operatorLat = droneMeta?.operatorLat,
                    operatorLon = droneMeta?.operatorLon,
                    hardwareIdentifier = badges.firstOrNull()?.facetKey,
                    sightingCount = max(remote.sightingCount, remote.corroborationCount).coerceAtLeast(1),
                    derivedCard = remote.derivedCard?.normalized(),
                    activePlate = remote.activePlate,
                    priorPlates = remote.priorPlates.orEmpty(),
                    shouldPersistLedger = !isAir && remote.shouldPersistLedger,
                    whatCode = remote.whatCode,
                    operationId = remote.operationId,
                    spatialResolution = (remote.spatialResolution as SpatialResolution?) ?: SpatialResolution.OBSERVER_RING,
                    threatLevel = remoteThreatLevel,
                    orbitActive = remote.orbitActive,
                    orbitCenterLat = remote.orbitCenterLat,
                    orbitCenterLon = remote.orbitCenterLon,
                    aircraftSpeedMps = remote.speedMps ?: remote.location.velocityMps,
                    isCombGrid = remote.isCombGrid == true || badges.any {
                        it.facetKey.equals("ALERT:COMB_GRID_SURVEY", ignoreCase = true) ||
                            it.facetKey.equals("air:comb_grid", ignoreCase = true)
                    },
                    epistemicStatus = remote.epistemicStatus,
                    suspicionWeight = remote.suspicionWeight,
                    minUncertaintyRadiusM = remoteMinUncertM,
                    liveDriftRadiusM = remoteLiveDriftM
                )
                existingCanonKeys.addAll(remoteCanon)
            }
        }

        val milAllowed = KokohoSignatures.isMapMilitaryEnabled(context)
        val mapThreats = byUuid.values
            .filter { t ->
                if (KokohoSignatures.isEntityWhitelisted(context, t.uuid)) return@filter false
                val combinedMilLabel = "${t.label} ${t.recurrenceSummary}"
                val isMilitaryThreat = t.agency == KokohoAgency.MILITARY ||
                    KokohoSignatures.isMilitaryOrPmcLabelOrCategory(t.agency.id, combinedMilLabel)
                val facetKeys = t.evidenceSources.map { it.facetKey }
                if (isMilitaryThreat) {
                    val branchFacets = if (!t.aircraftHex.isNullOrBlank()) facetKeys + "adsb:icao:${t.aircraftHex}" else facetKeys
                    val milBranchVisible = if (t.isAircraft) {
                        KokohoSignatures.isMilitaryAircraftVisible(context, combinedMilLabel, branchFacets, exactAgency = t.agency.id)
                    } else {
                        KokohoSignatures.isMilitaryEntityVisible(context, combinedMilLabel, branchFacets, exactAgency = t.agency.id)
                    }
                    if (!milAllowed || !milBranchVisible) return@filter false
                }
                val ageMs = (nowMs - t.updatedAtMs).coerceAtLeast(0L)
                val withinWindow = ageMs <= mapVisibilityMs
                withinWindow && when {
                    isMilitaryThreat && t.isAircraft -> isAircraftAllowedOnMapByCautionPolicy(context, t)
                    isMilitaryThreat -> true
                    t.isAircraft -> isAircraftAgencyAllowedForMap(t.agency, t.label, airEnabled, mapVisible) &&
                        isAircraftAllowedOnMapByCautionPolicy(context, t)
                    t.isDrone -> KokohoAgency.DRONE in mapVisible &&
                        isDroneAllowedByCautionPolicy(context, t, forAlert = false) &&
                        KokohoSignatures.suspicionFeedbackWeight(context, t.uuid, t.aircraftHex, facetKeys) > -0.85
                    t.agency == KokohoAgency.SUSPICIOUS -> (KokohoSignatures.suspicionFeedbackWeight(context, t.uuid, t.aircraftHex, facetKeys) > -0.75) &&
                        (KokohoAgency.SUSPICIOUS in mapVisible || mapVisible.any { it.isDhs || it == KokohoAgency.FEDERAL })
                    else -> KokohoSignatures.isEntityAllowedByAgencies(t.agency, t.label, mapVisible)
                }
            }
            .map { t ->
                val ageMs = (nowMs - t.updatedAtMs).coerceAtLeast(0L)
                val projectedRadiusM = KokohoSignatures.projectRollingRadiusM(
                    window = activeWindow,
                    ageMs = ageMs,
                    baseRadiusM = t.uncertaintyRadiusM,
                    isPinpointed = t.isPinpointed
                )
                t.copy(
                    uncertaintyRadiusM = projectedRadiusM,
                    liveDriftRadiusM = if (t.isEligibleForLiveDriftRing(nowMs, projectedRadiusM)) t.liveDriftRadiusM else null
                )
            }

        val enabledScopeText = if (alarmEnabled.isEmpty()) {
            "No monitor alerts selected"
        } else {
            alarmEnabled.sortedBy { it.priorityRank }.joinToString(" · ") { it.friendlyLabel }
        }
        return PostureSnapshot(
            color = cachedSnap?.color ?: lastPostureColor,
            headline = cachedSnap?.headline ?: "No threats detected",
            subheadline = cachedSnap?.subheadline.orEmpty(),
            distanceAndBearingText = cachedSnap?.distanceAndBearingText.orEmpty(),
            bottomConfidenceText = cachedSnap?.bottomConfidenceText.orEmpty(),
            primaryThreat = cachedSnap?.primaryThreat,
            activeThreats = cachedSnap?.activeThreats.orEmpty(),
            monitorGroups = cachedSnap?.monitorGroups.orEmpty(),
            mapThreats = mapThreats,
            enabledScopeText = enabledScopeText,
            sectorTempoText = cachedSnap?.sectorTempoText,
            activeOperations = cachedSnap?.activeOperations.orEmpty(),
            evaluatedAtMs = nowMs
        )
    }

    /**
     * Returns true when a surfaced non-RF ground vehicle or companion kit/agent is currently active locally,
     * allowing colocated 700/800 MHz `:ANY` uplinks to corroborate an active scene while blocking solo unverified noise.
     */
    fun hasActiveNonRfVehicleOrAgent(
        context: Context? = null,
        nowMs: Long = System.currentTimeMillis(),
        lat: Double? = null,
        lon: Double? = null
    ): Boolean {
        val activeCachedVehicleOrAgent = localThreatCache.values.any { t ->
            !t.isAircraft &&
                !t.isDrone &&
                t.agency != KokohoAgency.DRONE &&
                abs(nowMs - t.updatedAtMs) <= 45_000L &&
                spatiallyCompatible(lat, lon, t.lat, t.lon, 150.0) &&
                t.evidenceSources.any { b ->
                    val fk = b.facetKey.lowercase()
                    !fk.startsWith("hw:kit:tpms:") && (
                        !fk.startsWith("rf:chan:") || !fk.endsWith(":any")
                    )
                }
        }
        if (activeCachedVehicleOrAgent) return true

        val liveDevs = DeviceRegistry.snapshot(nowMs).filter { abs(nowMs - it.lastSeen) <= 45_000L }
        for (snap in liveDevs) {
            if (snap.remoteId != null || KokohoSignatures.isTacticalOrRemoteIdDrone(snap.mac, snap.name, snap.vendor, false)) continue
            if (KokohoSignatures.isIgnoredInfrastructureOrRetail(snap.mac, snap.name)) continue
            val sLat = snap.lastPosition?.lat ?: snap.place?.lat
            val sLon = snap.lastPosition?.lon ?: snap.place?.lon
            if (!spatiallyCompatible(lat, lon, sLat, sLon, 150.0)) continue
            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            if (KokohoEntityLedger.isSuppressedFalsePositiveRow("", normMac, snap.name, snap.vendor.orEmpty(), forLedgerPersistence = false)) continue
            val snapUpSince = snap.upSince ?: snap.advert?.wifi?.upSince
            val snapUptimeMs = snapUpSince?.takeIf { snap.lastSeen > it }?.let { snap.lastSeen - it }
            if (KokohoSignatures.isHiddenWifiAxonOuiInfra(normMac, snap.source, snap.name, snap.advert, snap.sources, uptimeMs = snapUptimeMs)) continue
            if (KokohoSignatures.isTierBInvestigativeOuiOnly(normMac) && !KokohoSignatures.isExplicitAgencyOrTacticalSsid(snap.name, normMac)) continue
            if (KokohoSignatures.classifyBleTacticalPayload(snap.advert) != null ||
                KokohoSignatures.isCompanionKitDevice(normMac, snap.name, snap.vendor, snap.advert)
            ) {
                return true
            }
            if (KokohoSignatures.matchOui(normMac, snap.name) != null ||
                KokohoSignatures.matchOuiOrSsid(normMac, snap.name, snap.vendor, hasRemoteId = false) != null
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Returns true whenever ANY possible ground or vehicle detection is active locally
     * (any active Tier A or candidate ground OUI / P25 / VHF-UHF / fleet router / camera emitter),
     * enabling always-on non-own TPMS collection & co-moving RSSI narrowing even while stationary.
     */
    fun hasActiveGroundOrVehicleDetection(
        context: Context? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val activeCachedGround = localThreatCache.values.any { t ->
            !t.isAircraft &&
                !t.isDrone &&
                t.agency != KokohoAgency.DRONE &&
                nowMs - t.updatedAtMs <= 45_000L
        }
        if (activeCachedGround) return true

        val liveRf = RadioLog.current(nowMs).any { entry ->
            if (nowMs - entry.lastSeen > 30_000L) return@any false
            val isVerifiedP25 = entry.p25 || entry.p25Nac != null
            if (!isVerifiedP25 && abs(entry.freqHz - 171_250_000L) <= 12_500L) return@any false
            if (!isVerifiedP25 && entry.freqHz in 799_000_000L..814_000_000L) {
                val catSig = KokohoSignatures.matchFrequency(entry.freqHz, snrDb = entry.peakSnrDb)
                if (catSig?.nac == null) return@any false
            }
            true
        }
        if (liveRf) return true

        val liveP25Input = SdrRadio.p25Log.rows().any { it.inputAt > 0L && nowMs - it.inputAt <= 30_000L }
        if (liveP25Input) return true

        val liveDevs = DeviceRegistry.snapshot(nowMs).filter { nowMs - it.lastSeen <= 30_000L }
        for (snap in liveDevs) {
            if (snap.remoteId != null || KokohoSignatures.isTacticalOrRemoteIdDrone(snap.mac, snap.name, snap.vendor, false)) {
                continue
            }
            if (KokohoSignatures.isFlockCamera(snap.mac, snap.name)) return true
            val tier = KokohoSignatures.classifySignalTier(
                context = context,
                macOrFacet = snap.mac,
                ssidOrName = snap.name,
                vendor = snap.vendor,
                advert = snap.advert,
                hasRemoteId = false
            )
            if (tier == KokohoSignatures.WatchlistTier.TIER_A || tier == KokohoSignatures.WatchlistTier.TIER_B) {
                return true
            }
        }
        return false
    }

    /**
     * Non-destructively marks SDR hardware disconnected so SDR-only detections immediately
     * clear off the Monitor alert surface without wiping RadioLog, TpmsLog, or Map history.
     */

    /**
     * Collects all known non-whitelisted [EvaluatedThreat] entities across live evaluation,
     * the all-time SQLite [KokohoEntityLedger], local LE Witness Reports, and synced Auxnet Hub objects,
     * regardless of the currently selected Map rolling window.
     */
    fun allSearchableThreats(context: Context, nowMs: Long? = null): List<EvaluatedThreat> {
        val effNow = effectiveNowMs(nowMs)
        val snap = evaluate(context, effNow)
        val byUuid = LinkedHashMap<String, EvaluatedThreat>()
        for (t in snap.activeThreats) byUuid[t.uuid] = t
        for (t in snap.mapThreats) byUuid.putIfAbsent(t.uuid, t)

        val existingCanonKeys = byUuid.values.flatMapTo(HashSet()) { canonicalUnificationKeys(it) }
        val allTimeWindowMs = KokohoSignatures.MapTimeWindow.HEAT.windowMs
        for (persisted in KokohoEntityLedger.getWithinRollingWindow(context, effNow, allTimeWindowMs)) {
            if (persisted.uuid in byUuid || KokohoSignatures.normalizeEntityId(persisted.uuid) in byUuid) continue
            if (KokohoSignatures.isEntityWhitelisted(context, persisted.uuid)) continue
            val persistedCanon = canonicalUnificationKeys(persisted)
            if (persistedCanon.isNotEmpty() && persistedCanon.any { it in existingCanonKeys }) continue
            val witness = KokohoSignatures.getWitnessReport(context, persisted.uuid, approvedOnly = false)
            val effectiveAgency = witness?.takeIf { it.isSighting }?.agencyCode?.let { KokohoAgency.fromCode(it) } ?: persisted.agency
            val title = KokohoSignatures.formatHighestOrderTitle(persisted.copy(agency = effectiveAgency), witness)
            val basePersisted = persisted.copy(agency = effectiveAgency, label = title)
            val enrichedPersisted = if (basePersisted.derivedCard == null) {
                basePersisted.copy(derivedCard = buildFallbackDerivedCard(context, basePersisted))
            } else {
                basePersisted
            }
            byUuid[persisted.uuid] = enrichedPersisted
            existingCanonKeys.addAll(canonicalUnificationKeys(enrichedPersisted))
        }

        if (KokohoSignatures.isAuxnetEnabled(context)) {
            val userLoc = resolveUserLocation(context, effNow)
            for (remote in KokohoHubClient.activeObjects(effNow, allTimeWindowMs)) {
                val normRemoteUuid = KokohoSignatures.normalizeEntityId(remote.uuid)
                if (remote.uuid in byUuid || normRemoteUuid in byUuid) continue
                if (KokohoSignatures.isEntityWhitelisted(context, remote.uuid)) continue
                if (KokohoSignatures.isFlockCamera(remote.uuid, remote.classification.label) ||
                    remote.classification.evidenceSources.any { KokohoSignatures.isFlockCamera(it.facetKey, it.detail) }
                ) continue
                if (remote.location.propagationClass.equals("REPEATER_INFRASTRUCTURE", ignoreCase = true)) continue
                val badges = remote.classification.evidenceSources.map {
                    val normFk = if (it.facetKey.startsWith("witness:", ignoreCase = true)) {
                        KokohoSignatures.canonicalWitnessFacetKey(it.facetKey)
                    } else {
                        it.facetKey
                    }
                    EvidenceBadge(it.kind, normFk, it.detail, it.weight, it.lastSeenMs)
                }
                val remoteCanon = canonicalUnificationKeys(
                    facets = badges.map { it.facetKey },
                    hardwareIdentifier = badges.firstOrNull()?.facetKey
                )
                if (remoteCanon.isNotEmpty() && remoteCanon.any { it in existingCanonKeys }) continue
                val agency = KokohoAgency.fromCode(remote.classification.category) ?: KokohoAgency.UNKNOWN
                val uncertM = remote.location.uncertaintyRadiusM.roundToInt().coerceAtLeast(15)
                val centerDistM = if (userLoc != null) {
                    haversineMeters(userLoc.latitude, userLoc.longitude, remote.location.lat, remote.location.lon).roundToInt()
                } else 9_999
                val classConf = (remote.confidence.classification * 100).roundToInt().coerceIn(1, 99)
                val spatConf = (remote.confidence.spatial * 100).roundToInt().coerceIn(1, 99)
                val caps = KokohoSignatures.inferCapabilitiesFromEvidence(
                    badges.map { it.facetKey },
                    badges.map { it.detail } + remote.classification.label
                )
                val isStandaloneOp = isStandaloneDroneOperator(badges, badges.firstOrNull()?.facetKey)
                val droneMeta = extractDroneTelemetryFromFacets(badges.map { it.facetKey })
                val hasRemoteIdMeta = droneMeta.operatorLat != null || droneMeta.altFtAgl != null
                val isDroneObj = agency == KokohoAgency.DRONE || badges.any { it.facetKey.startsWith("uas:", true) }
                val isAirObj = KokohoEntityLedger.isAircraftRow(
                    isAircraftFlag = remote.location.propagationClass.equals("AIRBORNE", ignoreCase = true),
                    whatCode = remote.whatCode,
                    subjectKindHint = remote.derivedCard?.subjectKindHint,
                    isDrone = isDroneObj,
                    facetKeys = badges.map { it.facetKey }
                )
                val effUncertM = if (isStandaloneOp) 15 else uncertM
                val rawMinUncertM = if (isStandaloneOp) {
                    null
                } else {
                    (remote.minUncertaintyRadiusM ?: remote.location.minUncertaintyRadiusM)
                        ?.takeIf { it.isFinite() && it > 0.0 }
                        ?.roundToInt()
                        ?.coerceIn(1, effUncertM)
                }
                val rawLiveDriftM = if (isAirObj || isDroneObj || isStandaloneOp ||
                    remote.whatCode.equals("FACILITY", ignoreCase = true) ||
                    badges.any { it.kind.equals("WITNESS_REPORT", true) || it.facetKey.startsWith("witness:", true) } ||
                    (effNow - remote.updatedAtMs) > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS
                ) {
                    null
                } else {
                    (remote.liveDriftRadiusM ?: remote.location.liveDriftRadiusM)
                        ?.takeIf { it.isFinite() && it > 0.0 }
                        ?.roundToInt()
                }
                val rawThreat = EvaluatedThreat(
                    uuid = remote.uuid,
                    trackUuid = remote.trackUuid,
                    agency = agency,
                    label = agency.friendlyLabel,
                    posture = PostureColor.YELLOW,
                    overallConfidence = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99),
                    classificationConfidence = classConf,
                    spatialConfidence = spatConf,
                    estimatedDistanceM = centerDistM,
                    uncertaintyRadiusM = effUncertM,
                    bearingDeg = remote.location.bearingDeg?.roundToInt(),
                    closingVelocityMps = remote.location.velocityMps,
                    recurrenceSummary = if (isDroneObj || isStandaloneOp) {
                        sanitizeDroneOperatorSuffix(remote.classification.recurrenceSummary)
                    } else {
                        remote.classification.recurrenceSummary
                    },
                    evidenceSources = badges,
                    updatedAtMs = remote.updatedAtMs,
                    lat = remote.location.lat,
                    lon = remote.location.lon,
                    isApproximatedPosition = true,
                    isPinpointed = isStandaloneOp || uncertM <= PINPOINT_POINT_RADIUS_M || (isDroneObj && hasRemoteIdMeta && uncertM <= 40),
                    isAircraft = isAirObj,
                    isDrone = isDroneObj,
                    altitudeFtAgl = droneMeta.altFtAgl,
                    operatorLat = droneMeta.operatorLat,
                    operatorLon = droneMeta.operatorLon,
                    aircraftTrackDeg = droneMeta.headingDeg,
                    hardwareIdentifier = badges.firstOrNull()?.facetKey,
                    sightingCount = max(remote.sightingCount, remote.corroborationCount).coerceAtLeast(1),
                    capabilities = caps,
                    derivedCard = remote.derivedCard?.normalized(),
                    activePlate = remote.activePlate,
                    priorPlates = remote.priorPlates.orEmpty(),
                    shouldPersistLedger = if (isAirObj) false else remote.shouldPersistLedger,
                    whatCode = remote.whatCode,
                    operationId = remote.operationId,
                    flightPhase = remote.flightPhase,
                    altAglFt = remote.altAglFt ?: remote.location.altitudeFtAgl?.toDouble(),
                    behaviorSummary = remote.behaviorSummary,
                    epistemicStatus = remote.epistemicStatus,
                    suspicionWeight = remote.suspicionWeight,
                    minUncertaintyRadiusM = rawMinUncertM,
                    liveDriftRadiusM = rawLiveDriftM
                )
                val witness = KokohoSignatures.getWitnessReport(context, rawThreat.uuid, approvedOnly = false)
                val effectiveAgency = witness?.takeIf { it.isSighting }?.agencyCode?.let { KokohoAgency.fromCode(it) } ?: rawThreat.agency
                val rawHighestTitle = KokohoSignatures.formatHighestOrderTitle(rawThreat.copy(agency = effectiveAgency), witness)
                val highestTitle = if (isDroneObj || isStandaloneOp) sanitizeDroneOperatorSuffix(rawHighestTitle) else rawHighestTitle
                val withAgency = rawThreat.copy(agency = effectiveAgency, label = highestTitle)
                val existingCard = withAgency.derivedCard
                val enrichedCard = when {
                    existingCard == null -> buildFallbackDerivedCard(context, withAgency)
                    existingCard.evidenceDescriptors.isEmpty() || existingCard.evidenceRefs.isEmpty() -> {
                        val fb = buildFallbackDerivedCard(context, withAgency)
                        existingCard.copy(
                            whatRef = existingCard.whatRef.ifBlank { fb.whatRef },
                            whoRef = existingCard.whoRef.ifBlank { fb.whoRef },
                            evidenceDescriptors = existingCard.evidenceDescriptors.ifEmpty { fb.evidenceDescriptors },
                            evidenceRefs = existingCard.evidenceRefs.ifEmpty { fb.evidenceRefs },
                            ontologyTags = (existingCard.ontologyTags + fb.ontologyTags).distinct()
                        )
                    }
                    else -> existingCard
                }
                val finalRemote = withAgency.copy(derivedCard = enrichedCard)
                byUuid[rawThreat.uuid] = finalRemote
                existingCanonKeys.addAll(canonicalUnificationKeys(finalRemote))
            }
        }

        for (wr in KokohoSignatures.getAllWitnessReports(context)) {
            if (!wr.isSighting || wr.lat == null || wr.lon == null) continue
            val wrUuid = KokohoSignatures.normalizeEntityId(wr.entityUuid ?: wr.targetKey)
            if (KokohoSignatures.isEntityWhitelisted(context, wrUuid)) continue
            val canonWitnessFacet = KokohoSignatures.canonicalWitnessFacetKey(wr.entityUuid ?: wr.targetKey)
            val wrAgency = KokohoAgency.fromCode(wr.agencyCode) ?: KokohoAgency.UNKNOWN
            val mergedExisting = mergeOrFindExistingWitnessTarget(byUuid, wr, wrUuid, canonWitnessFacet, wrAgency)
            if (mergedExisting != null) {
                val retitled = KokohoSignatures.formatHighestOrderTitle(mergedExisting, wr)
                byUuid[mergedExisting.uuid] = mergedExisting.copy(
                    label = retitled,
                    derivedCard = buildFallbackDerivedCard(context, mergedExisting.copy(label = retitled))
                )
                continue
            }
            val wrIsAir = KokohoEntityLedger.isAircraftWitnessRecord(wr)
            val pointEntity = EvaluatedThreat(
                uuid = wrUuid,
                trackUuid = wrUuid,
                agency = wrAgency,
                label = wrAgency.friendlyLabel,
                posture = PostureColor.YELLOW,
                overallConfidence = 92,
                classificationConfidence = 94,
                spatialConfidence = 90,
                estimatedDistanceM = 120,
                uncertaintyRadiusM = 35,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = wr.notes.ifBlank { "Witness Report (${wrAgency.friendlyLabel})" },
                evidenceSources = listOf(
                    EvidenceBadge("WITNESS_REPORT", canonWitnessFacet, wr.notes.ifBlank { "Field Witness Report" }, 0.95, wr.updatedAtMs)
                ),
                updatedAtMs = wr.updatedAtMs,
                lat = wr.lat,
                lon = wr.lon,
                isApproximatedPosition = true,
                isPinpointed = true,
                isAircraft = wrIsAir,
                sightingCount = 1,
                shouldPersistLedger = !wrIsAir
            )
            val highestTitle = KokohoSignatures.formatHighestOrderTitle(pointEntity, wr)
            val titledEntity = pointEntity.copy(label = highestTitle)
            byUuid[wrUuid] = titledEntity.copy(derivedCard = buildFallbackDerivedCard(context, titledEntity))
        }

        return byUuid.values.sortedWith(
            compareByDescending<EvaluatedThreat> { effNow - it.updatedAtMs <= KokohoSignatures.MONITOR_ACTIVE_WINDOW_MS }
                .thenBy { it.agency.priorityRank }
                .thenByDescending { it.updatedAtMs }
        )
    }


    /** Finds an active, historical ledger, or synced Hub [EvaluatedThreat] by its UUID (accepts `"kokoho:<uuid>"` or `<uuid>`). */
    fun findThreatByUuid(context: Context, rawId: String, nowMs: Long? = null): EvaluatedThreat? {
        val id = KokohoSignatures.normalizeEntityId(rawId)
        val effNow = effectiveNowMs(nowMs)
        val existingSnap = latestSnapshot
        if (existingSnap != null && (nowMs == null || abs(effNow - existingSnap.evaluatedAtMs) <= 5_000L)) {
            val fastHit = existingSnap.activeThreats.firstOrNull { it.uuid.equals(id, ignoreCase = true) }
                ?: existingSnap.mapThreats.firstOrNull { it.uuid.equals(id, ignoreCase = true) }
            if (fastHit != null) {
                return if (fastHit.derivedCard == null) fastHit.copy(derivedCard = buildFallbackDerivedCard(context, fastHit)) else fastHit
            }
        }
        val fastCached = localThreatCache[id] ?: KokohoEntityLedger.findByUuid(context, id)
        if (fastCached != null && (isRealAndroidMainThread() || existingSnap != null)) {
            val witness = KokohoSignatures.getWitnessReport(context, fastCached.uuid, approvedOnly = false)
            val effectiveAg = witness?.takeIf { it.isSighting }?.agencyCode?.let { KokohoAgency.fromCode(it) } ?: fastCached.agency
            val titled = fastCached.copy(
                agency = effectiveAg,
                label = KokohoSignatures.formatHighestOrderTitle(fastCached.copy(agency = effectiveAg), witness)
            )
            return if (titled.derivedCard == null) titled.copy(derivedCard = buildFallbackDerivedCard(context, titled)) else titled
        }
        if (isRealAndroidMainThread()) {
            val remote = KokohoHubClient.activeObjects(effNow, KokohoSignatures.MapTimeWindow.HEAT.windowMs)
                .firstOrNull { it.uuid.equals(id, ignoreCase = true) }
            if (remote != null) {
                val ag = KokohoAgency.fromCode(remote.classification.category) ?: KokohoAgency.UNKNOWN
                val badges = remote.classification.evidenceSources.map { EvidenceBadge(it.kind, it.facetKey, it.detail, it.weight, it.lastSeenMs) }
                val rtUncertM = remote.location.uncertaintyRadiusM.roundToInt().coerceAtLeast(15)
                val rtMinUncertM = (remote.minUncertaintyRadiusM ?: remote.location.minUncertaintyRadiusM)
                    ?.takeIf { it.isFinite() && it > 0.0 }
                    ?.roundToInt()
                    ?.coerceIn(1, rtUncertM)
                val rtLiveDriftM = if (remote.whatCode.equals("FACILITY", ignoreCase = true) ||
                    badges.any { it.kind.equals("WITNESS_REPORT", true) || it.facetKey.startsWith("witness:", true) } ||
                    (effNow - remote.updatedAtMs) > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS
                ) {
                    null
                } else {
                    (remote.liveDriftRadiusM ?: remote.location.liveDriftRadiusM)
                        ?.takeIf { it.isFinite() && it > 0.0 }
                        ?.roundToInt()
                }
                val rt = EvaluatedThreat(
                    uuid = remote.uuid,
                    trackUuid = remote.trackUuid,
                    agency = ag,
                    label = remote.classification.label.ifBlank { ag.friendlyLabel },
                    posture = PostureColor.YELLOW,
                    overallConfidence = (remote.confidence.overall * 100).roundToInt().coerceIn(1, 99),
                    classificationConfidence = (remote.confidence.classification * 100).roundToInt().coerceIn(1, 99),
                    spatialConfidence = (remote.confidence.spatial * 100).roundToInt().coerceIn(1, 99),
                    estimatedDistanceM = 9_999,
                    uncertaintyRadiusM = rtUncertM,
                    bearingDeg = remote.location.bearingDeg?.roundToInt(),
                    closingVelocityMps = remote.location.velocityMps,
                    recurrenceSummary = remote.classification.recurrenceSummary,
                    evidenceSources = badges,
                    updatedAtMs = remote.updatedAtMs,
                    lat = remote.location.lat,
                    lon = remote.location.lon,
                    isApproximatedPosition = true,
                    hardwareIdentifier = badges.firstOrNull()?.facetKey,
                    derivedCard = remote.derivedCard?.normalized(),
                    activePlate = remote.activePlate,
                    priorPlates = remote.priorPlates.orEmpty(),
                    shouldPersistLedger = remote.shouldPersistLedger,
                    whatCode = remote.whatCode,
                    operationId = remote.operationId,
                    epistemicStatus = remote.epistemicStatus,
                    suspicionWeight = remote.suspicionWeight,
                    minUncertaintyRadiusM = rtMinUncertM,
                    liveDriftRadiusM = rtLiveDriftM
                )
                return if (rt.derivedCard == null) rt.copy(derivedCard = buildFallbackDerivedCard(context, rt)) else rt
            }
            return null
        }
        val snap = evaluate(context, effNow)
        val active = snap.activeThreats.firstOrNull { it.uuid.equals(id, ignoreCase = true) }
            ?: snap.mapThreats.firstOrNull { it.uuid.equals(id, ignoreCase = true) }
        if (active != null) return active
        val cached = localThreatCache[id] ?: KokohoEntityLedger.findByUuid(context, id)
        if (cached != null) {
            val witness = KokohoSignatures.getWitnessReport(context, cached.uuid, approvedOnly = false)
            val titled = cached.copy(label = KokohoSignatures.formatHighestOrderTitle(cached, witness))
            return if (titled.derivedCard == null) titled.copy(derivedCard = buildFallbackDerivedCard(context, titled)) else titled
        }
        return allSearchableThreats(context, nowMs).firstOrNull { it.uuid.equals(id, ignoreCase = true) }
    }

    /** Returns all active/map threats for a given [KokohoAgency]. */
    fun findThreatsForAgency(context: Context, agency: KokohoAgency, nowMs: Long? = null): List<EvaluatedThreat> {
        val snap = evaluate(context, effectiveNowMs(nowMs))
        val active = snap.monitorGroups.firstOrNull { it.agency == agency }?.distinctUnits
        if (!active.isNullOrEmpty()) return active
        return snap.mapThreats.filter { it.agency == agency }
    }

    /** Formats staleness age concisely: e.g. `just now`, `25s ago`, `2m ago`, `1h 15m ago`, `5d ago`. */
}
