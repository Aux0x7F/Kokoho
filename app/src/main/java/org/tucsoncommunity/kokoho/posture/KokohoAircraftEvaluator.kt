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
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.RawSensorReportCandidate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.AIRCRAFT_NEARBY_CIRCLING_MAX_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.bearingDeg
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.upsertAndFuseThreat

/**
 * Airborne ADS-B flight track evaluation, flight caution gating, circling/comb-grid approach
 * checks, and map visibility filtering for live aircraft and tracks.
 */
object KokohoAircraftEvaluator {
    fun evaluateThreatFlightCaution(
        context: Context,
        threat: EvaluatedThreat,
        userLoc: android.location.Location?,
        nowMs: Long,
        extraRfSideWeight: Double = 0.0
    ): PoliceAircraft.FlightSuspicionAssessment {
        val hexUpper = threat.aircraftHex?.trim()?.removePrefix("~")?.uppercase(Locale.US)
            ?: threat.evidenceSources.firstNotNullOfOrNull { b ->
                val fk = b.facetKey.trim()
                if (fk.startsWith("adsb:icao:", ignoreCase = true) || fk.startsWith("ICAO:", ignoreCase = true)) {
                    fk.substringAfterLast(':').trim().removePrefix("~").uppercase(Locale.US).takeIf { it.length == 6 }
                } else null
            }
        val seenPlane = hexUpper?.let { PoliceAircraft.current(it, nowMs)?.plane }
        val refAir = hexUpper?.let { KokohoReferenceTables.lookupAircraft(it) }
        val explicitLe = threat.agency != KokohoAgency.SUSPICIOUS &&
            threat.agency != KokohoAgency.UNKNOWN &&
            !threat.label.contains("Unattributed", ignoreCase = true)
        val isHeli = threat.isHelicopter || KokohoSignatures.isHelicopterAirframe(
            seenPlane?.type ?: refAir?.icaoType,
            seenPlane?.category,
            "${threat.label} ${seenPlane?.owner.orEmpty()} ${refAir?.owner.orEmpty()}",
            agency = if (explicitLe) threat.agency else null,
            hex = hexUpper
        )

        val orbitEval: PoliceAircraft.OrbitEvaluation = run {
            val peeked = hexUpper?.let {
                synchronized(PoliceAircraft.sharedOrbitTracker) {
                    PoliceAircraft.sharedOrbitTracker.peekOrbit(it, nowMs, isHelicopter = isHeli)
                }
            }
            if (peeked != null && (peeked.pattern != PoliceAircraft.OrbitPattern.NONE || peeked.recentSustainedOrbitScore > 0.0)) {
                peeked
            } else {
                val localPts = hexUpper?.let {
                    PoliceAircraft.recentAirborneTrail(it, nowMs, 20 * 60_000L, includeLandedWithinWindow = false)
                }.orEmpty()
                if (localPts.size >= 5) {
                    PoliceAircraft.evaluatePolylineOrbitKinematics(
                        localPts,
                        explicitLeOrGov = explicitLe,
                        altitudeFt = threat.altitudeFtAgl,
                        isHelicopter = isHeli
                    )
                } else if (threat.orbitActive == true || (threat.orbitActive == null && threat.isCircling)) {
                    PoliceAircraft.OrbitEvaluation(
                        pattern = PoliceAircraft.OrbitPattern.SUSTAINED_ORBIT,
                        orbitScore = 0.78,
                        recentSustainedOrbitScore = 0.78,
                        orbitCenterLat = threat.orbitCenterLat ?: threat.lat,
                        orbitCenterLon = threat.orbitCenterLon ?: threat.lon,
                        terminalHeadingDeg = threat.aircraftTrackDeg,
                        orbitRadiusM = threat.orbitRadiusM
                    )
                } else {
                    PoliceAircraft.OrbitEvaluation(terminalHeadingDeg = threat.aircraftTrackDeg)
                }
            }
        }

        val hasAirRfBadge = threat.evidenceSources.any {
            it.kind == "RF_AIRBAND" || it.kind == "MODE_S_AIR" || it.facetKey.startsWith("rf:air:", ignoreCase = true)
        }
        val rfWeight = maxOf(extraRfSideWeight, if (hasAirRfBadge) 0.28 else 0.0)
        val facetKeys = threat.evidenceSources.map { it.facetKey }
        val fbWeight = KokohoSignatures.suspicionFeedbackWeight(context, threat.uuid, hexUpper, facetKeys)
        val fbMuted = KokohoSignatures.isEntityFeedbackMuted(context, threat.uuid, hexUpper, facetKeys)
        val speedMps = threat.closingVelocityMps ?: seenPlane?.speedKt?.let { it * 0.514444 }
        val trackDeg = threat.aircraftTrackDeg ?: seenPlane?.trackDeg ?: orbitEval.terminalHeadingDeg

        return PoliceAircraft.evaluateFlightSuspicion(
            owner = seenPlane?.owner ?: refAir?.owner,
            registration = seenPlane?.registration ?: refAir?.registration,
            callsign = seenPlane?.callsign,
            type = seenPlane?.type ?: refAir?.icaoType,
            hex = hexUpper,
            label = "${threat.label} ${threat.recurrenceSummary}",
            agency = threat.agency,
            orbit = orbitEval,
            observerLat = userLoc?.latitude,
            observerLon = userLoc?.longitude,
            aircraftLat = threat.lat,
            aircraftLon = threat.lon,
            speedMps = speedMps,
            trackDeg = trackDeg,
            observerRadiusM = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertDistanceMeters(context),
            cautionLevel = org.tucsoncommunity.kokoho.util.Prefs.flightCautionLevel(context),
            rfSideWeight = rfWeight,
            feedbackWeight = fbWeight,
            feedbackMuted = fbMuted
        )
    }

    /**
     * Checks whether a manned aircraft agency is allowed on the Map (or Monitor alarm set).
     * Mirrors `/app`: `SUSPICIOUS` aircraft show when `SUSPICIOUS` or DHS/Federal is enabled.
     */
    fun isAircraftAgencyAllowedForMap(
        agency: KokohoAgency,
        label: String,
        airEnabled: Set<KokohoAgency>,
        surfaceAgencies: Set<KokohoAgency>
    ): Boolean {
        if (agency == KokohoAgency.SUSPICIOUS) {
            val airOk = KokohoAgency.SUSPICIOUS in airEnabled ||
                airEnabled.any { it.isDhs || it == KokohoAgency.FEDERAL }
            val surfaceOk = KokohoAgency.SUSPICIOUS in surfaceAgencies ||
                surfaceAgencies.any { it.isDhs || it == KokohoAgency.FEDERAL }
            return airOk && surfaceOk
        }
        return KokohoSignatures.isEntityAllowedByAgencies(agency, label, airEnabled) &&
            KokohoSignatures.isEntityAllowedByAgencies(agency, label, surfaceAgencies)
    }

    /**
     * Deterministic fallback ThreatLevel (1..5) matching Hub `derive_hub_threat_level` when a
     * local or legacy aircraft record lacks an explicit Hub `threat_level`.
     */
    fun deriveFallbackThreatLevel(
        agency: KokohoAgency,
        label: String,
        isConfirmed: Boolean = false,
        isCircling: Boolean = false,
        isCombGrid: Boolean = false
    ): Int {
        if (isConfirmed) return CautionPolicy.THREAT_VERY_HIGH
        val isAttributed = agency != KokohoAgency.SUSPICIOUS &&
            agency != KokohoAgency.UNKNOWN &&
            agency != KokohoAgency.DRONE &&
            !label.contains("Unattributed", ignoreCase = true)
        if (isAttributed) return CautionPolicy.THREAT_HIGH
        if (isCombGrid || isCircling) return CautionPolicy.THREAT_MEDIUM
        return CautionPolicy.THREAT_LOW
    }

    fun resolveEffectiveAircraftThreatLevel(
        explicitThreatLevel: Int?,
        entityUuid: String,
        agency: KokohoAgency,
        label: String,
        isConfirmed: Boolean = false,
        isCircling: Boolean = false,
        isCombGrid: Boolean = false
    ): Int {
        if (isConfirmed) return CautionPolicy.THREAT_VERY_HIGH
        explicitThreatLevel?.takeIf { it in 2..5 }?.let { return it }
        if (entityUuid.isNotBlank()) {
            KokohoHubClient.threatLevelForEntity(entityUuid)?.takeIf { it in 2..5 }?.let { return it }
        }
        return deriveFallbackThreatLevel(
            agency = agency,
            label = label,
            isConfirmed = false,
            isCircling = isCircling,
            isCombGrid = isCombGrid
        )
    }

    /**
     * Single-source Map visibility gate for manned aircraft aligned 1:1 with Hub and `/app`.
     * Evaluates `CautionPolicy.evaluate(..., distanceM = 0.0, ...).showOnMap` so Map visibility
     * is NEVER gated by observer distance, while still honoring Military toggle and user mute.
     */
    fun isAircraftAllowedOnMapByCautionPolicy(
        context: Context,
        threat: EvaluatedThreat
    ): Boolean {
        val combinedLabel = "${threat.label} ${threat.recurrenceSummary}"
        if (KokohoAviationRules.isBenign(hex = threat.aircraftHex, label = combinedLabel)) {
            return false
        }
        val facetKeys = threat.evidenceSources.map { it.facetKey }
        val isPmc = KokohoAviationRules.isPmc(hex = threat.aircraftHex, label = combinedLabel)
        val isMilitary = isPmc ||
            threat.agency == KokohoAgency.MILITARY ||
            KokohoSignatures.isMilitaryOrPmcLabelOrCategory(threat.agency.id, combinedLabel)
        if (isMilitary) {
            val branchFacets = if (!threat.aircraftHex.isNullOrBlank()) facetKeys + "adsb:icao:${threat.aircraftHex}" else facetKeys
            if (!KokohoSignatures.isMilitaryAircraftVisible(
                    context = context,
                    label = combinedLabel,
                    facets = branchFacets,
                    exactAgency = if (isPmc) "DOD_PMC" else threat.agency.id
                )
            ) {
                return false
            }
        }
        if (KokohoSignatures.isEntityFeedbackMuted(context, threat.uuid, threat.aircraftHex, facetKeys)) {
            return false
        }
        val isConfirmed = KokohoSignatures.isThreatConfirmedForMap(context, threat)
        val resolvedTl = resolveEffectiveAircraftThreatLevel(
            explicitThreatLevel = threat.threatLevel.takeIf { it in 2..5 },
            entityUuid = threat.uuid,
            agency = threat.agency,
            label = "${threat.label} ${threat.recurrenceSummary}",
            isConfirmed = isConfirmed,
            isCircling = threat.isCircling || threat.orbitActive == true,
            isCombGrid = threat.isCombGrid
        )
        val cautionLevel = org.tucsoncommunity.kokoho.util.Prefs.cautionLevel(context)
        val radiusM = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertDistanceMeters(context)
        return CautionPolicy.evaluate(
            threatLevel = resolvedTl,
            isConfirmed = isConfirmed,
            distanceM = 0.0,
            radiusM = radiusM,
            caution = cautionLevel
        ).showOnMap
    }

    /**
     * Single-source Map visibility gate for remote Hub flight tracks aligned 1:1 with Hub and `/app`.
     * Preserves Hub `threat_level` (from track, entity metadata, or ledger) with fallback to
     * [deriveFallbackThreatLevel], and NEVER drops flights outside the user's alert radius.
     */
    fun isRemoteTrackAllowedOnMapByCautionPolicy(
        context: Context,
        track: KokohoHubClient.RemoteFlightTrack,
        ledgerMirror: Map<String, EvaluatedThreat>? = null
    ): Boolean {
        val ag = KokohoAgency.fromCode(track.category) ?: KokohoAgency.DHS_AMO
        if (ag == KokohoAgency.DRONE) return true
        val primaryFacet = KokohoHubClient.primaryFacetForEntity(track.entityUuid)
        val hexUpper = primaryFacet?.let { s ->
            val cand = s.substringAfterLast(':').trim().removePrefix("~").uppercase(Locale.US)
            cand.takeIf { it.length == 6 && it.all { c -> c.isDigit() || c in 'A'..'F' } }
        }
        if (KokohoAviationRules.isBenign(hex = hexUpper, label = track.label)) {
            return false
        }
        val isPmc = KokohoAviationRules.isPmc(hex = hexUpper, label = track.label)
        val isMilitary = isPmc ||
            ag == KokohoAgency.MILITARY ||
            KokohoSignatures.isMilitaryOrPmcLabelOrCategory(track.category, track.label)
        if (isMilitary) {
            if (!KokohoSignatures.isMilitaryAircraftVisible(
                    context = context,
                    label = track.label,
                    facets = listOfNotNull(primaryFacet),
                    exactAgency = if (isPmc) "DOD_PMC" else track.category
                )
            ) {
                return false
            }
        }
        if (KokohoSignatures.isEntityFeedbackMuted(context, track.entityUuid, hexUpper, listOfNotNull(primaryFacet))) {
            return false
        }
        val isConfirmed = track.entityUuid.isNotBlank() &&
            KokohoSignatures.hasApprovedWitnessReportForUuid(context, track.entityUuid)
        val ledgerTl = if (track.entityUuid.isNotBlank()) {
            val fromMirror = ledgerMirror?.get(KokohoSignatures.normalizeEntityId(track.entityUuid))
            val entry = fromMirror ?: if (ledgerMirror == null) KokohoEntityLedger.findByUuid(context, track.entityUuid) else null
            entry?.threatLevel?.takeIf { it in 2..5 }
        } else {
            null
        }
        val explicitTl = track.threatLevel?.takeIf { it in 2..5 }
            ?: KokohoHubClient.threatLevelForEntity(track.entityUuid)?.takeIf { it in 2..5 }
            ?: ledgerTl
        val resolvedTl = resolveEffectiveAircraftThreatLevel(
            explicitThreatLevel = explicitTl,
            entityUuid = track.entityUuid,
            agency = ag,
            label = track.label,
            isConfirmed = isConfirmed,
            isCircling = track.orbitActive == true,
            isCombGrid = track.isCombGrid == true
        )
        val cautionLevel = org.tucsoncommunity.kokoho.util.Prefs.cautionLevel(context)
        val radiusM = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertDistanceMeters(context)
        return CautionPolicy.evaluate(
            threatLevel = resolvedTl,
            isConfirmed = isConfirmed,
            distanceM = 0.0,
            radiusM = radiusM,
            caution = cautionLevel
        ).showOnMap
    }

    @Suppress("UNUSED_PARAMETER")
    fun prewarmRemoteTracksCautionAsync(
        context: Context,
        tracks: List<KokohoHubClient.RemoteFlightTrack> = KokohoHubClient.cachedFlightTracks()
    ) {
        // Map track visibility now runs O(1) CautionPolicy evaluation without background orbit prewarm.
    }

    fun qualifiesRemoteTrackForFlightCaution(
        context: Context,
        track: KokohoHubClient.RemoteFlightTrack,
        @Suppress("UNUSED_PARAMETER") userLat: Double?,
        @Suppress("UNUSED_PARAMETER") userLon: Double?,
        @Suppress("UNUSED_PARAMETER") nowMs: Long,
        @Suppress("UNUSED_PARAMETER") windowMs: Long
    ): Boolean = isRemoteTrackAllowedOnMapByCautionPolicy(context, track)


    fun isAircraftNearbyForMonitor(
        distM: Int,
        isCircling: Boolean,
        hasUserLoc: Boolean,
        maxAlertM: Int = AIRCRAFT_NEARBY_CIRCLING_MAX_M
    ): Boolean {
        if (!hasUserLoc) return false
        return distM <= maxAlertM.coerceAtLeast(1_609)
    }

    /** Ground and drone Monitor liveness defaults (user Caution radius + 1-minute local hardware cutoff). */

    internal fun evaluateAdsbAircraft(
        context: Context,
        nowMs: Long,
        userLoc: android.location.Location?,
        remoteThreats: Map<String, EvaluatedThreat> = emptyMap(),
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>
    ) {
        val enabledAirAgencies = KokohoSignatures.getEnabledAircraftAgencies(context)
        val milAllowed = KokohoSignatures.isMapMilitaryEnabled(context)
        val intelAllowed = DeviceTrustManager.hasIntelligenceAccess(context)
        val cautionLevel = org.tucsoncommunity.kokoho.util.Prefs.flightCautionLevel(context)
        val observerRadiusM = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertDistanceMeters(context)
        val locatedHexes = HashSet<String>()
        for (seen in PoliceAircraft.all(nowMs)) {
            val p = seen.plane
            val hit = seen.hit
            if (PoliceAircraft.isGroundedOrParked(p) || PoliceAircraft.isGliderOrExcludedTrainer(p)) continue
            val hasExactGps = p.lat.isFinite() &&
                p.lon.isFinite() &&
                !(abs(p.lat) < 1e-4 && abs(p.lon) < 1e-4) &&
                hit?.label?.startsWith("Police aircraft in radio range", ignoreCase = true) != true
            val hexUpper = p.hex.trim().removePrefix("~").uppercase(Locale.US)
            val policyDecision = KokohoAviationRules.evaluate(
                hex = hexUpper,
                registration = p.registration,
                callsign = p.callsign,
                owner = p.owner,
                type = p.type,
                label = hit?.label,
                lat = p.lat.takeIf { hasExactGps },
                lon = p.lon.takeIf { hasExactGps }
            )
            if (policyDecision?.isBenign == true) continue
            val isPmc = policyDecision?.isPmc == true
            if (isPmc && (!milAllowed || (policyDecision?.requiresIntelligence == true && !intelAllowed))) {
                continue
            }
            val isHeliHint = KokohoSignatures.isHelicopterAirframe(
                p.type,
                p.category,
                "${hit?.label.orEmpty()} ${p.owner.orEmpty()} ${p.registration.orEmpty()}",
                agency = null,
                hex = hexUpper
            )
            val orbitEval = if (hasExactGps) {
                synchronized(PoliceAircraft.sharedOrbitTracker) {
                    PoliceAircraft.sharedOrbitTracker.peekOrbit(hexUpper, nowMs, isHelicopter = isHeliHint)
                } ?: if (hit?.label == PoliceAircraft.CIRCLING || hit?.evidence?.contains("circling", ignoreCase = true) == true) {
                    PoliceAircraft.OrbitEvaluation(
                        pattern = PoliceAircraft.OrbitPattern.SUSTAINED_ORBIT,
                        orbitScore = 0.78,
                        recentSustainedOrbitScore = 0.78,
                        orbitCenterLat = p.lat,
                        orbitCenterLon = p.lon,
                        terminalHeadingDeg = p.trackDeg
                    )
                } else {
                    PoliceAircraft.OrbitEvaluation(terminalHeadingDeg = p.trackDeg)
                }
            } else {
                PoliceAircraft.OrbitEvaluation()
            }
            val rawIsCircling = hasExactGps && (
                orbitEval.isSustainedCircling ||
                    (orbitEval.recentSustainedOrbitScore >= 0.65 &&
                        orbitEval.pattern != PoliceAircraft.OrbitPattern.FLIGHT_TRAINING &&
                        orbitEval.pattern != PoliceAircraft.OrbitPattern.GRID_SURVEY)
                )
            val suppressPmcAlerts = isPmc && policyDecision?.suppressCirclingAndSuspicious == true
            val isCircling = if (suppressPmcAlerts) false else rawIsCircling
            val agency = KokohoSignatures.classifyAircraftAgency(
                owner = p.owner,
                registration = p.registration,
                callsign = p.callsign,
                hitLabel = if (isCircling) (hit?.label ?: PoliceAircraft.CIRCLING) else hit?.label?.takeUnless { it == PoliceAircraft.CIRCLING },
                type = p.type,
                hex = p.hex,
                speedKt = p.speedKt,
                isCircling = isCircling,
                lat = p.lat.takeIf { hasExactGps },
                lon = p.lon.takeIf { hasExactGps }
            ) ?: if (!suppressPmcAlerts && cautionLevel == org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID && orbitEval.pattern == PoliceAircraft.OrbitPattern.TENTATIVE_LOITER) {
                KokohoAgency.SUSPICIOUS
            } else {
                continue
            }
            if (agency == KokohoAgency.MILITARY || p.military || isPmc) {
                val milLabel = "${hit?.label.orEmpty()} ${p.owner.orEmpty()} ${p.callsign.orEmpty()}".trim()
                if (!KokohoSignatures.isMilitaryAircraftVisible(
                        context = context,
                        label = milLabel,
                        facets = listOf("adsb:icao:$hexUpper"),
                        owner = p.owner,
                        exactAgency = if (isPmc) "DOD_PMC" else agency.id
                    )
                ) {
                    continue
                }
            }
            val allowed = isCircling ||
                agency == KokohoAgency.MILITARY ||
                (if (agency.isDhs) enabledAirAgencies.any { it.isDhs } else agency in enabledAirAgencies)
            if (!allowed) continue
            if (!hasExactGps && userLoc == null) continue

            if (hasExactGps) locatedHexes += hexUpper
            val facetKey = "adsb:icao:$hexUpper"
            val uuid = deterministicUuidV5(facetKey)
            val fbWeight = KokohoSignatures.suspicionFeedbackWeight(context, uuid, hexUpper, listOf(facetKey))
            val fbMuted = KokohoSignatures.isEntityFeedbackMuted(context, uuid, hexUpper, listOf(facetKey))
            val velMps = p.speedKt?.let { it * 0.514444 }
            val assessment = PoliceAircraft.evaluateFlightSuspicion(
                owner = p.owner,
                registration = p.registration,
                callsign = p.callsign,
                type = p.type,
                hex = hexUpper,
                label = "${hit?.label.orEmpty()} ${p.owner.orEmpty()}",
                agency = agency,
                orbit = orbitEval,
                observerLat = userLoc?.latitude,
                observerLon = userLoc?.longitude,
                aircraftLat = if (hasExactGps) p.lat else null,
                aircraftLon = if (hasExactGps) p.lon else null,
                speedMps = velMps,
                trackDeg = p.trackDeg,
                observerRadiusM = observerRadiusM,
                cautionLevel = cautionLevel,
                feedbackWeight = fbWeight,
                feedbackMuted = fbMuted
            )
            if (!assessment.qualifiesForVisibility) continue

            val distM = when {
                hasExactGps && userLoc != null -> haversineMeters(userLoc.latitude, userLoc.longitude, p.lat, p.lon).roundToInt()
                !hasExactGps -> 2_400
                else -> 9_999
            }
            val uncertM = if (!hasExactGps) 2_400 else if (p.nonIcaoTisb) 60 else 25
            val isUnattributedCircling = !suppressPmcAlerts && isCircling && (hit?.label == PoliceAircraft.CIRCLING || agency == KokohoAgency.SUSPICIOUS)
            val airAlertMaxM = observerRadiusM.toInt()
            val airRedM = minOf(1_609, (airAlertMaxM / 2).coerceAtLeast(805))
            val activeOrbitCenterLat = if (isCircling && !suppressPmcAlerts) orbitEval.orbitCenterLat ?: p.lat.takeIf { hasExactGps } else null
            val activeOrbitCenterLon = if (isCircling && !suppressPmcAlerts) orbitEval.orbitCenterLon ?: p.lon.takeIf { hasExactGps } else null
            val posture = when {
                suppressPmcAlerts || !hasExactGps || userLoc == null || fbMuted -> PostureColor.YELLOW
                !assessment.qualifiesForAlert -> PostureColor.YELLOW
                orbitEval.isSustainedCircling && activeOrbitCenterLat != null && activeOrbitCenterLon != null -> {
                    CautionPolicy.evaluateOrbitFocusGeometry(
                        observerLat = userLoc.latitude,
                        observerLon = userLoc.longitude,
                        orbitCenterLat = activeOrbitCenterLat,
                        orbitCenterLon = activeOrbitCenterLon,
                        orbitRadiusM = orbitEval.orbitRadiusM,
                        alertRadiusM = observerRadiusM
                    ).posture
                }
                distM <= airRedM -> PostureColor.RED
                distM <= airAlertMaxM -> PostureColor.ORANGE
                else -> PostureColor.YELLOW
            }
            val classConf = if (isUnattributedCircling) {
                (hit?.confidence ?: 55).coerceIn(45, 68)
            } else {
                hit?.confidence?.coerceIn(80, 99) ?: 92
            }
            val spatConf = when {
                !hasExactGps -> 42
                p.nonIcaoTisb -> 74
                isUnattributedCircling -> 78
                else -> 98
            }
            val combinedConf = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99)
            val identStr = listOfNotNull(
                p.registration?.takeIf { it.isNotBlank() },
                p.callsign?.takeIf { it.isNotBlank() },
                "ICAO $hexUpper"
            ).distinct().joinToString(" · ")
            val seenAtMs = max(PoliceAircraft.localAt, PoliceAircraft.latestAt).takeIf { it > 0L } ?: nowMs
            if (hasExactGps) {
                org.tucsoncommunity.kokoho.online.PoliceAircraft.recordAirborneFix(
                    hex = hexUpper,
                    lat = p.lat,
                    lon = p.lon,
                    nowMs = seenAtMs,
                    altM = p.altitudeFt?.let { it * 0.3048 },
                    entityUuid = uuid
                )
            }
            val isHeli = KokohoSignatures.isHelicopterAirframe(
                p.type,
                p.category,
                "${hit?.label.orEmpty()} ${p.owner.orEmpty()} ${p.registration.orEmpty()}",
                agency = if (isUnattributedCircling) null else agency,
                hex = hexUpper
            )
            val altSuffix = p.altitudeFt?.let { " · $it ft" }.orEmpty()
            val feedModeSuffix = if (p.nonIcaoTisb) " · TIS-B Radar" else ""
            val phaseAssessment = if (hasExactGps) {
                PoliceAircraft.evaluateFlightPhase(
                    p = p,
                    wasRecentlyAirborne = false,
                    isOrbiting = isCircling,
                    isCombGrid = orbitEval.pattern == PoliceAircraft.OrbitPattern.GRID_SURVEY
                )
            } else null
            val isHovering = phaseAssessment?.phase == "HOVERING"
            val airSummary = when {
                !hasExactGps -> "Mode-S Transponder in Radio Range ($identStr)"
                isHovering -> "Hovering Overhead ($identStr)"
                isUnattributedCircling -> "Unattributed Circling Aircraft: Verify ($identStr)"
                isCircling -> "Spy Plane / Orbiting Overhead ($identStr)"
                else -> "ADS-B Aircraft ($identStr)"
            }

            val policyLabel = policyDecision?.formattedLabel()
            val effectiveThreatLabel = policyLabel ?: agency.friendlyLabel
            val effectiveThreatLevel = policyDecision?.threatLevel
                ?: deriveFallbackThreatLevel(
                    agency = agency,
                    label = effectiveThreatLabel,
                    isConfirmed = false,
                    isCircling = isCircling,
                    isCombGrid = !suppressPmcAlerts && orbitEval.pattern == PoliceAircraft.OrbitPattern.GRID_SURVEY
                )
            val threat = EvaluatedThreat(
                uuid = uuid,
                trackUuid = uuid,
                agency = agency,
                label = effectiveThreatLabel,
                posture = posture,
                overallConfidence = combinedConf,
                classificationConfidence = classConf,
                spatialConfidence = spatConf,
                estimatedDistanceM = distM,
                uncertaintyRadiusM = uncertM,
                bearingDeg = null,
                closingVelocityMps = velMps,
                recurrenceSummary = airSummary,
                evidenceSources = listOf(
                    EvidenceBadge(
                        kind = if (hasExactGps) (if (p.nonIcaoTisb) "TISB_AIR" else "ADSB_AIR") else "MODE_S_AIR",
                        facetKey = facetKey,
                        detail = "${policyLabel ?: hit?.label ?: agency.friendlyLabel} ($identStr$feedModeSuffix$altSuffix)",
                        weight = if (isUnattributedCircling) 0.55 else if (hasExactGps) 0.95 else 0.78,
                        lastSeenMs = seenAtMs
                    )
                ),
                updatedAtMs = seenAtMs,
                lat = if (hasExactGps) p.lat else userLoc?.latitude,
                lon = if (hasExactGps) p.lon else userLoc?.longitude,
                isApproximatedPosition = hasExactGps,
                isPinpointed = hasExactGps,
                isAircraft = true,
                isHelicopter = isHeli,
                aircraftTrackDeg = p.trackDeg,
                aircraftHex = hexUpper,
                isCircling = isCircling,
                altitudeFtAgl = phaseAssessment?.altAglFt?.roundToInt() ?: p.altitudeFt,
                hardwareIdentifier = identStr,
                shouldPersistLedger = false,
                orbitActive = if (isCircling) orbitEval.isSustainedCircling else null,
                orbitCenterLat = if (suppressPmcAlerts) null else orbitEval.orbitCenterLat,
                orbitCenterLon = if (suppressPmcAlerts) null else orbitEval.orbitCenterLon,
                orbitRadiusM = if (suppressPmcAlerts) null else orbitEval.orbitRadiusM,
                aircraftSpeedMps = velMps,
                isCombGrid = !suppressPmcAlerts && orbitEval.pattern == PoliceAircraft.OrbitPattern.GRID_SURVEY,
                flightPhase = phaseAssessment?.phase,
                altAglFt = phaseAssessment?.altAglFt,
                behaviorSummary = phaseAssessment?.behaviorSummary(KokohoLocale.isSpanish(context)),
                threatLevel = effectiveThreatLevel
            )
            upsertAndFuseThreat(evaluated, threat)
            if (hasExactGps) {
                val airAdapter = if (PoliceAircraft.localAt > 0L && abs(seenAtMs - PoliceAircraft.localAt) <= 15_000L) {
                    "SDR_SWEEP"
                } else {
                    "HUB_PEER"
                }
                localRawObservations += RawSensorReportCandidate(
                    facetKey = facetKey,
                    rawLat = p.lat,
                    rawLon = p.lon,
                    signalDb = 42.0,
                    modality = "ADSB",
                    additionalFacets = listOfNotNull(
                        p.altitudeFt?.let { "air:alt_ft_msl:$it" },
                        phaseAssessment?.altAglFt?.roundToInt()?.let { "air:alt_ft_agl:$it" },
                        phaseAssessment?.phase?.let { "air:flight_phase:$it" },
                        p.trackDeg?.roundToInt()?.let { "air:hdg:$it" }
                    ),
                    agency = agency,
                    label = agency.friendlyLabel,
                    propClass = "AIRBORNE",
                    uncertaintyRadiusM = 25.0,
                    isDerived = true,
                    localSightings = 1,
                    ssidHint = p.callsign ?: p.registration,
                    isFlagged = !isUnattributedCircling,
                    obsTimestampMs = seenAtMs,
                    adapterSource = airAdapter
                )
            }
        }

        // Unlocated Mode-S transponders heard locally by RTL-SDR without CPR GPS (`heardNearby`):
        // Never plot on self-position when pinpointed aircraft are already tracked in sector!
        val hasLocatedSectorAircraft = locatedHexes.isNotEmpty() ||
            remoteThreats.values.any { it.isAircraft && it.isPinpointed }
        if (!hasLocatedSectorAircraft &&
            userLoc != null && PoliceAircraft.localAt > 0L && nowMs - PoliceAircraft.localAt <= 30_000L
        ) {
            val grounded = PoliceAircraft.currentlyGroundedHexes(nowMs)
            for (unloc in PoliceAircraft.localUnlocated) {
                val p = unloc.plane
                val hit = unloc.hit
                val hexUpper = p.hex.uppercase()
                if (hexUpper in locatedHexes || hexUpper in grounded) continue
                if (PoliceAircraft.isGroundedOrParked(p) || PoliceAircraft.isGliderOrExcludedTrainer(p)) continue
                val unlocPolicy = KokohoAviationRules.evaluate(
                    hex = hexUpper,
                    registration = p.registration,
                    callsign = p.callsign,
                    owner = p.owner,
                    type = p.type,
                    label = hit?.label
                )
                if (unlocPolicy?.isBenign == true) continue
                if (unlocPolicy?.isPmc == true && (!milAllowed || (unlocPolicy.requiresIntelligence && !intelAllowed))) continue
                val agency = KokohoSignatures.classifyAircraftAgency(
                    owner = p.owner,
                    registration = p.registration,
                    callsign = p.callsign,
                    hitLabel = hit?.label,
                    type = p.type,
                    hex = p.hex,
                    speedKt = p.speedKt,
                    isCircling = false
                ) ?: continue
                if (agency == KokohoAgency.MILITARY || p.military || unlocPolicy?.isPmc == true) {
                    val milLabel = "${hit?.label.orEmpty()} ${p.owner.orEmpty()} ${p.callsign.orEmpty()}".trim()
                    if (!KokohoSignatures.isMilitaryAircraftVisible(
                            context = context,
                            label = milLabel,
                            facets = listOf("adsb:icao:$hexUpper"),
                            owner = p.owner,
                            exactAgency = if (unlocPolicy?.isPmc == true) "DOD_PMC" else agency.id
                        )
                    ) {
                        continue
                    }
                }
                val allowed = agency == KokohoAgency.MILITARY ||
                    (if (agency.isDhs) enabledAirAgencies.any { it.isDhs } else agency in enabledAirAgencies)
                if (!allowed) continue

                val facetKey = "adsb:icao:$hexUpper"
                val uuid = deterministicUuidV5(facetKey)
                if (uuid in evaluated) continue
                val identStr = listOfNotNull(
                    p.registration?.takeIf { it.isNotBlank() },
                    p.callsign?.takeIf { it.isNotBlank() },
                    "ICAO $hexUpper"
                ).distinct().joinToString(" · ")
                val isHeli = KokohoSignatures.isHelicopterAirframe(
                    p.type,
                    p.category,
                    "${hit?.label.orEmpty()} ${p.owner.orEmpty()} ${p.registration.orEmpty()}",
                    agency = agency,
                    hex = p.hex
                )
                val altSuffix = p.altitudeFt?.let { " · $it ft" }.orEmpty()
                val seenAtMs = PoliceAircraft.localAt
                val classConf = hit?.confidence?.coerceIn(72, 92) ?: 82
                val spatConf = 42
                val combinedConf = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99)
                val unlocThreat = EvaluatedThreat(
                    uuid = uuid,
                    trackUuid = uuid,
                    agency = agency,
                    label = agency.friendlyLabel,
                    posture = PostureColor.YELLOW,
                    overallConfidence = combinedConf,
                    classificationConfidence = classConf,
                    spatialConfidence = spatConf,
                    estimatedDistanceM = 2_400,
                    uncertaintyRadiusM = 2_400,
                    bearingDeg = null,
                    closingVelocityMps = p.speedKt?.let { it * 0.514444 },
                    recurrenceSummary = "Mode-S Transponder in Radio Range ($identStr)",
                    evidenceSources = listOf(
                        EvidenceBadge(
                            kind = "MODE_S_AIR",
                            facetKey = facetKey,
                            detail = "${hit?.label ?: agency.friendlyLabel} ($identStr$altSuffix)",
                            weight = 0.78,
                            lastSeenMs = seenAtMs
                        )
                    ),
                    updatedAtMs = seenAtMs,
                    lat = userLoc.latitude,
                    lon = userLoc.longitude,
                    isApproximatedPosition = false,
                    isPinpointed = false,
                    isAircraft = true,
                    isHelicopter = isHeli,
                    aircraftTrackDeg = p.trackDeg,
                    aircraftHex = hexUpper,
                    isCircling = false,
                    altitudeFtAgl = p.altitudeFt,
                    hardwareIdentifier = identStr,
                    shouldPersistLedger = false
                )
                upsertAndFuseThreat(evaluated, unlocThreat)
            }
        }
    }

}
