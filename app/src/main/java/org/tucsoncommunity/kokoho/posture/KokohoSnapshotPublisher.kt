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
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LastRawReportState
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastHeardByLocalHardwareAtMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastRawReportByFacet
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastPostureColor
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastEvaluateNowMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastEvaluateCompletedWallMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.latestSnapshot
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.latestSnapshotWindow
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.latestRawObservationsSnapshot
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine._snapshotFlow
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.enrichmentWorker
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isSynchronousTestEnv
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LIVE_AIRCRAFT_MAX_AGE_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isDisconnectedExternalSensorThreat
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.TRANSIENT_PASSBY_SILENCE_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MONITOR_UNCORROBORATED_LOCAL_MAX_AGE_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.sanitizeDroneOperatorSuffix
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isGenericDroneLabel
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isStandaloneDroneOperator
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.defaultDroneLabelForThreatLevel
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isDroneAllowedByCautionPolicy
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deduplicateRemoteRfEchoes
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatUserDistance
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.bearingDeg
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluateThreatFlightCaution
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isAircraftAgencyAllowedForMap
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveEffectiveAircraftThreatLevel
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isAircraftAllowedOnMapByCautionPolicy
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isSoloRfChanOnlyThreat
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isTransientGroundPassBy
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.shouldEvictLocalCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isGroundOrDroneNearbyForMonitor
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isFacilityEvaluatedThreat

/**
 * Fallback derived card synthesis, witness target merging, final posture snapshot assembly,
 * monitor group clustering, and post-snapshot async enrichment/publishing.
 */
object KokohoSnapshotPublisher {
    fun buildFallbackDerivedCard(
        context: Context?,
        threat: EvaluatedThreat
    ): DerivedEntityCardInfo {
        val witness = if (context != null) {
            KokohoSignatures.getWitnessReport(context, threat.uuid, approvedOnly = false)?.takeIf { it.isSighting }
        } else {
            null
        }
        val effectiveAgency = witness?.agencyCode?.let { KokohoAgency.fromCode(it) } ?: threat.agency
        val isStandaloneOp = !threat.isAircraft && isStandaloneDroneOperator(threat.evidenceSources, threat.hardwareIdentifier)
        val whatResolution = when {
            threat.isHelicopter -> "Helicopter"
            threat.isAircraft -> "Fixed-Wing Aircraft"
            threat.isDrone -> defaultDroneLabelForThreatLevel(threat.threatLevel)
            isStandaloneOp -> "Drone Operator"
            threat.whatCode.equals("FACILITY", ignoreCase = true) -> "Facility"
            threat.whatCode.equals("AGENT", ignoreCase = true) ||
                threat.evidenceSources.any { it.kind == "COMPANION_BODY_CAM" || it.facetKey.startsWith("hw:kit:bwc:", true) } -> "Agent"
            threat.whatCode.equals("TACTICAL_RADIO", ignoreCase = true) ||
                (threat.evidenceSources.isNotEmpty() && threat.evidenceSources.all { it.facetKey.startsWith("rf:", true) || it.facetKey.startsWith("p25:", true) }) -> "Tactical Radio"
            threat.whatCode.equals("VEHICLE", ignoreCase = true) -> "Vehicle"
            else -> "Equipped Vehicle"
        }
        val isUnattributed = effectiveAgency == KokohoAgency.SUSPICIOUS ||
            effectiveAgency == KokohoAgency.UNKNOWN ||
            effectiveAgency == KokohoAgency.DRONE
        val whoResolution = when {
            isUnattributed -> "Unattributed · Suspicious (${threat.classificationConfidence}%)"
            witness != null -> "${effectiveAgency.shortName} (Clamped 100%)"
            effectiveAgency.isDhs && effectiveAgency != KokohoAgency.DHS_INTEROP -> "DHS · ${effectiveAgency.shortName} (${threat.classificationConfidence}%)"
            else -> "${effectiveAgency.shortName} (${threat.classificationConfidence}%)"
        }
        val subjectKindHint = when {
            threat.isDrone -> "DRONE"
            threat.isAircraft -> "AIRCRAFT"
            whatResolution == "Agent" || whatResolution == "Drone Operator" -> "AGENT"
            whatResolution == "Facility" -> "FACILITY"
            else -> "VEHICLE"
        }
        val agencyPillsHint = if (isUnattributed) {
            emptyList()
        } else {
            listOf(effectiveAgency.id)
        }
        val (derivedMake, derivedModel) = run {
            val wMake = witness?.vehicleMake?.trim()?.takeIf { it.isNotEmpty() }
            val wModel = witness?.vehicleModel?.trim()?.takeIf { it.isNotEmpty() }
            if (wMake != null || wModel != null) {
                wMake to wModel
            } else if (threat.isAircraft) {
                val refAir = KokohoReferenceTables.lookupAircraft(threat.aircraftHex)
                val seenPlane = threat.aircraftHex?.let { hx ->
                    PoliceAircraft.all().firstOrNull { it.plane.hex.equals(hx, ignoreCase = true) }?.plane
                }
                val mm = KokohoReferenceTables.resolveIcaoTypeMakeModel(refAir?.icaoType ?: seenPlane?.type)
                val airMake = refAir?.make?.takeIf { it.isNotBlank() } ?: mm?.first
                val airModel = refAir?.model?.takeIf { it.isNotBlank() } ?: mm?.second
                airMake to airModel
            } else if (threat.isDrone && !isGenericDroneLabel(threat.label)) {
                val baseCleaned = threat.label
                    .removePrefix("Confirmed ")
                    .removePrefix("Likely ")
                    .trim()
                val cleaned = listOf(" · ", " - ", ": ").firstNotNullOfOrNull { sep ->
                    val sIdx = baseCleaned.indexOf(sep)
                    if (sIdx > 0) {
                        val lhs = baseCleaned.substring(0, sIdx).trim().lowercase(Locale.US)
                        val rhs = baseCleaned.substring(sIdx + sep.length).trim()
                        if (rhs.isNotEmpty() && (lhs.contains("drone") || lhs.contains("dron") || lhs == "uas" || lhs == "uav")) rhs else null
                    } else null
                } ?: baseCleaned
                val idx = cleaned.indexOf(' ')
                if (idx > 0) cleaned.substring(0, idx).trim() to cleaned.substring(idx + 1).trim() else (null to cleaned)
            } else if (subjectKindHint == "VEHICLE") {
                val vehMake = KokohoSignatures.extractVehicleMakeFromFacets(
                    facets = threat.evidenceSources.map { it.facetKey },
                    details = threat.evidenceSources.map { it.detail } + listOf(threat.recurrenceSummary, threat.label)
                )
                vehMake to null
            } else {
                null to null
            }
        }
        val derivedIdentifier = threat.activePlate?.takeIf { it.isNotBlank() }
            ?: witness?.plateNumber?.takeIf { it.isNotBlank() }?.let { pn ->
                if (witness.plateState.isNotBlank()) "${witness.plateState.uppercase()} ${pn.uppercase()}" else pn.uppercase()
            }
            ?: witness?.vehicleNumber?.takeIf { it.isNotBlank() }
            ?: threat.aircraftHex?.let { hx ->
                KokohoReferenceTables.lookupAircraft(hx)?.registration?.takeIf { it.isNotBlank() && it != "PIA" }
                    ?: "ICAO ${hx.uppercase()}"
            }
            ?: threat.hardwareIdentifier?.takeIf { it.isNotBlank() }
        val kinematicState = when {
            threat.isCircling -> "Orbiting"
            isStandaloneOp || whatResolution == "Agent" -> "Dismounted"
            whatResolution == "Facility" -> "Stationary"
            (threat.closingVelocityMps ?: 0.0) >= 2.0 -> "Mobile"
            else -> "Active"
        }
        val constituentKeys = threat.evidenceSources.map { it.facetKey }.ifEmpty {
            listOfNotNull(threat.hardwareIdentifier)
        }.distinct()
        val count = constituentKeys.size.coerceAtLeast(1)
        val summaryParts = ArrayList<String>()
        val routerCount = threat.evidenceSources.count { it.kind == "WIFI_BLE_OUI" }
        val tpmsCount = threat.evidenceSources.count { it.kind == "TPMS_CHASSIS" }
        val bwcCount = threat.evidenceSources.count { it.kind == "COMPANION_BODY_CAM" }
        val rfCount = threat.evidenceSources.count { it.kind.startsWith("RF_") || it.kind == "P25_UNIT" || it.kind == "COMPANION_RADIO" }
        if (routerCount > 0) summaryParts += if (routerCount == 1) "1 Fleet Router" else "$routerCount Fleet Routers"
        if (tpmsCount > 0) summaryParts += if (tpmsCount == 1) "1 TPMS Sensor" else "$tpmsCount TPMS Sensors"
        if (bwcCount > 0) summaryParts += if (bwcCount == 1) "1 Bodycam" else "$bwcCount Bodycams"
        if (rfCount > 0) summaryParts += if (rfCount == 1) "1 Tactical Radio" else "$rfCount Tactical Radios"
        if (threat.isAircraft) summaryParts += "1 Transponder"
        if (threat.isDrone) summaryParts += "1 UAS Beacon"
        if (witness != null) summaryParts += "1 Witness Report"
        val affirmingSummary = if (summaryParts.isNotEmpty()) {
            summaryParts.joinToString(" · ")
        } else {
            "$count submerged ${if (count == 1) "signal" else "signals"}"
        }
        val rfByHz = if (threat.evidenceSources.any { it.facetKey.startsWith("rf:chan:", ignoreCase = true) }) {
            RadioLog.peekEntries().associateBy { it.freqHz }
        } else {
            emptyMap()
        }
        val fallbackDescriptors = threat.evidenceSources.map { b ->
            val rfEntry = if (b.facetKey.startsWith("rf:chan:", ignoreCase = true)) {
                val hz = b.facetKey.removePrefix("rf:chan:").removePrefix("RF:CHAN:").substringBefore(':').toLongOrNull()
                hz?.let { targetHz -> rfByHz[targetHz] }
            } else {
                null
            }
            KokohoSignatures.describeEvidenceOntologically(
                context = context,
                facetKey = b.facetKey,
                badgeOrSnap = b,
                rfEntry = rfEntry
            ).toEvidenceDescriptor(
                weight = b.weight.toFloat(),
                lastSeenMs = b.lastSeenMs
            )
        }
        val fallbackOntologyTags = buildSet {
            add(whatResolution)
            derivedMake?.takeIf { it.isNotBlank() }?.let {
                add(it)
                if (subjectKindHint == "VEHICLE") add("Equipped $it")
            }
            derivedModel?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (!isUnattributed) {
                add(effectiveAgency.id)
                add(effectiveAgency.shortName)
                add(effectiveAgency.friendlyLabel)
            }
            for (d in fallbackDescriptors) {
                addAll(d.ontologyTags)
            }
        }.filter { it.isNotBlank() }
        val fallbackEvidenceRefs = org.tucsoncommunity.kokoho.ui.OntologyEvidenceRenderer
            .resolveOrSynthesizeEvidenceRefs(
                existingRefs = emptyList(),
                descriptors = fallbackDescriptors,
                badges = threat.evidenceSources,
                threat = threat,
                isSpanish = context?.let { KokohoLocale.isSpanish(it) } == true
            )
        return DerivedEntityCardInfo(
            whatResolution = whatResolution,
            whoResolution = whoResolution,
            subjectKindHint = subjectKindHint,
            agencyPillsHint = agencyPillsHint,
            derivedMake = derivedMake,
            derivedModel = derivedModel,
            derivedIdentifier = derivedIdentifier,
            kinematicState = kinematicState,
            affirmingEmittersCount = count,
            affirmingSummary = affirmingSummary,
            constituentEmitterKeys = constituentKeys,
            evidenceDescriptors = fallbackDescriptors,
            evidenceRefs = fallbackEvidenceRefs,
            ontologyTags = fallbackOntologyTags
        )
    }

    internal fun mergeOrFindExistingWitnessTarget(
        targetMap: MutableMap<String, EvaluatedThreat>,
        wr: WitnessReportRecord,
        wrUuid: String,
        canonWitnessFacet: String,
        wrAgency: KokohoAgency
    ): EvaluatedThreat? {
        val witnessGraphUuid = deterministicUuidV5(canonWitnessFacet)
        val normPlate = wr.plateNumber.trim().uppercase(Locale.US)
        val wrIsAir = KokohoEntityLedger.isAircraftWitnessRecord(wr)
        val wrTailUpper = (wr.vehicleNumber.trim().removePrefix("#").takeIf { it.isNotEmpty() }
            ?: wr.callsign.trim().takeIf { it.isNotEmpty() })?.uppercase(Locale.US)
        val existing = targetMap[wrUuid]
            ?: targetMap[witnessGraphUuid]
            ?: targetMap.values.firstOrNull { t ->
                t.uuid.equals(wrUuid, ignoreCase = true) ||
                    t.uuid.equals(witnessGraphUuid, ignoreCase = true) ||
                    t.evidenceSources.any { b ->
                        b.facetKey.startsWith("witness:", ignoreCase = true) &&
                            KokohoSignatures.canonicalWitnessFacetKey(b.facetKey) == canonWitnessFacet
                    } ||
                    (wrIsAir && t.isAircraft && !wrTailUpper.isNullOrBlank() && (
                        t.label.contains(wrTailUpper, ignoreCase = true) ||
                            t.recurrenceSummary.contains(wrTailUpper, ignoreCase = true) ||
                            t.hardwareIdentifier.orEmpty().contains(wrTailUpper, ignoreCase = true)
                        )) ||
                    (normPlate.isNotEmpty() && !t.activePlate.isNullOrBlank() &&
                        t.activePlate.replace(" ", "").uppercase(Locale.US).endsWith(normPlate)) ||
                    (!wrIsAir &&
                        !t.isAircraft && !t.isDrone &&
                        wr.lat != null && wr.lon != null &&
                        t.lat != null && t.lon != null &&
                        abs(t.updatedAtMs - wr.updatedAtMs) <= 5 * 60_000L &&
                        haversineMeters(wr.lat, wr.lon, t.lat, t.lon) <= 65.0)
            }
            ?: return null

        val witnessBadge = EvidenceBadge(
            kind = "WITNESS_REPORT",
            facetKey = canonWitnessFacet,
            detail = wr.notes.ifBlank { "Field Witness Report" },
            weight = 0.95,
            lastSeenMs = wr.updatedAtMs
        )
        val normalizedBadges = existing.evidenceSources.map { b ->
            if (b.facetKey.startsWith("witness:", ignoreCase = true)) {
                b.copy(facetKey = KokohoSignatures.canonicalWitnessFacetKey(b.facetKey))
            } else {
                b
            }
        }
        val mergedBadges = (normalizedBadges + witnessBadge).distinctBy { it.facetKey }
        val resolvedAgency = if (wrAgency != KokohoAgency.UNKNOWN && wrAgency != KokohoAgency.SUSPICIOUS) {
            wrAgency
        } else {
            existing.agency
        }
        val merged = existing.copy(
            agency = resolvedAgency,
            evidenceSources = mergedBadges,
            updatedAtMs = max(existing.updatedAtMs, wr.updatedAtMs),
            overallConfidence = max(existing.overallConfidence, 92),
            classificationConfidence = max(existing.classificationConfidence, 94),
            shouldPersistLedger = existing.shouldPersistLedger || !existing.isAircraft
        )
        targetMap[existing.uuid] = merged
        return merged
    }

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
    ): PostureSnapshot {
        val retentionWindowMs = max(mapVisibilityMs, monitorWindowMs)
        for (fresh in evaluated.values) {
            if (fresh.shouldPersistLedger && !fresh.isAircraft && !isSoloRfChanOnlyThreat(fresh) && fresh.lat != null && fresh.lon != null && localThreatCache.containsKey(fresh.uuid)) {
                KokohoEntityLedger.upsert(context, fresh, nowMs)
            }
        }
        for (persisted in KokohoEntityLedger.getWithinRollingWindow(context, nowMs, retentionWindowMs)) {
            if (KokohoEntityLedger.isSuppressedFalsePositiveThreat(persisted, forLedgerPersistence = true)) continue
            val persistedAllowed = if (persisted.isDrone) {
                KokohoSignatures.isDroneDetectionEnabled(context) || KokohoAgency.DRONE in mapVisible
            } else {
                persisted.agency in enabled
            }
            if (persisted.uuid !in evaluated && persistedAllowed) {
                val existingCached = localThreatCache[persisted.uuid]
                val heardLocally = (lastHeardByLocalHardwareAtMs[persisted.uuid] ?: 0L) > 0L
                if (existingCached == null || (!heardLocally && persisted.updatedAtMs >= existingCached.updatedAtMs)) {
                    localThreatCache[persisted.uuid] = persisted
                }
            }
        }
        for (wr in KokohoSignatures.getAllWitnessReports(context)) {
            if (!wr.isSighting || wr.lat == null || wr.lon == null) continue
            if (nowMs - wr.updatedAtMs > retentionWindowMs) continue
            val wrUuid = KokohoSignatures.normalizeEntityId(wr.entityUuid ?: wr.targetKey)
            val canonWitnessFacet = KokohoSignatures.canonicalWitnessFacetKey(wr.entityUuid ?: wr.targetKey)
            val wrAgency = KokohoAgency.fromCode(wr.agencyCode) ?: KokohoAgency.UNKNOWN
            val mergedExisting = mergeOrFindExistingWitnessTarget(evaluated, wr, wrUuid, canonWitnessFacet, wrAgency)
            if (mergedExisting != null) {
                if (!mergedExisting.isAircraft && mergedExisting.shouldPersistLedger) {
                    KokohoEntityLedger.upsert(context, mergedExisting, nowMs)
                }
                continue
            }
            if (wrAgency !in enabled) continue
            val distM = if (userLoc != null) {
                haversineMeters(userLoc.latitude, userLoc.longitude, wr.lat, wr.lon).roundToInt()
            } else 9_999
            val wrAgeMs = (nowMs - wr.updatedAtMs).coerceAtLeast(0L)
            val rawWrPosture = when {
                userLoc == null -> PostureColor.YELLOW
                distM <= 300 -> PostureColor.RED
                distM <= 850 -> PostureColor.ORANGE
                else -> PostureColor.YELLOW
            }
            val wrIsAir = KokohoEntityLedger.isAircraftWitnessRecord(wr)
            val wrAirHex = listOfNotNull(wr.targetKey, wr.entityUuid)
                .firstNotNullOfOrNull { k ->
                    val clean = k.trim()
                    if (clean.startsWith("adsb:icao:", ignoreCase = true) || clean.startsWith("icao:", ignoreCase = true)) {
                        clean.substringAfterLast(':').trim().removePrefix("~").uppercase(Locale.US)
                            .takeIf { it.length == 6 && it.all { c -> c.isDigit() || c in 'A'..'F' } }
                    } else null
                }
            val wrIsHeli = wrIsAir && (
                wr.subjectKind.equals("HELICOPTER", ignoreCase = true) ||
                    wr.subjectKind.equals("ROTORCRAFT", ignoreCase = true) ||
                    KokohoSignatures.isHelicopterAirframe(
                        wr.icaoType.takeIf { it.isNotBlank() },
                        null,
                        "${wr.notes} ${wr.vehicleMake} ${wr.vehicleModel} ${wr.vehicleNumber}",
                        agency = wrAgency,
                        hex = wrAirHex
                    )
                )
            val pointEntity = EvaluatedThreat(
                uuid = wrUuid,
                trackUuid = wrUuid,
                agency = wrAgency,
                label = wrAgency.friendlyLabel,
                posture = if (wrAgeMs <= monitorWindowMs) KokohoSignatures.capMonitorPostureByAge(rawWrPosture, wrAgeMs) else PostureColor.YELLOW,
                overallConfidence = 92,
                classificationConfidence = 94,
                spatialConfidence = 90,
                estimatedDistanceM = distM,
                uncertaintyRadiusM = 35,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = wr.agentName.ifBlank { wr.vehicleNumber.ifBlank { wr.accessoryKind.ifBlank { "${wrAgency.friendlyLabel} Sighting" } } },
                evidenceSources = listOf(
                    EvidenceBadge(
                        kind = "WITNESS_REPORT",
                        facetKey = canonWitnessFacet,
                        detail = wr.notes.ifBlank { "Visual witness point report" },
                        weight = 0.95,
                        lastSeenMs = wr.updatedAtMs
                    )
                ),
                updatedAtMs = wr.updatedAtMs,
                lat = wr.lat,
                lon = wr.lon,
                isApproximatedPosition = true,
                isPinpointed = false,
                isAircraft = wrIsAir,
                isHelicopter = wrIsHeli,
                aircraftHex = wrAirHex,
                whatCode = if (wrIsAir) "AIRCRAFT" else null,
                sightingCount = 1,
                shouldPersistLedger = !wrIsAir
            )
            evaluated[wrUuid] = pointEntity
            if (!wrIsAir) {
                KokohoEntityLedger.upsert(context, pointEntity, nowMs)
            }
        }

        localThreatCache.entries.removeIf {
            KokohoEntityLedger.isSuppressedFalsePositiveThreat(it.value, forLedgerPersistence = false) ||
                shouldEvictLocalCache(it.value, nowMs, retentionWindowMs, groundedHexes)
        }
        for ((uuid, cached) in localThreatCache) {
            if (uuid !in evaluated && !shouldEvictLocalCache(cached, nowMs, retentionWindowMs, groundedHexes)) {
                val allowed = when {
                    cached.isAircraft -> {
                        val airEnabled = KokohoSignatures.getEnabledAircraftAgencies(context)
                        KokohoSignatures.isAdsbEnabled(context) &&
                            ((cached.isCircling && cached.agency != KokohoAgency.MILITARY) ||
                                if (cached.agency.isDhs) airEnabled.any { it.isDhs } else cached.agency in airEnabled)
                    }
                    cached.isDrone -> KokohoSignatures.isDroneDetectionEnabled(context) || KokohoAgency.DRONE in mapVisible
                    else -> cached.agency in enabled
                }
                if (allowed) {
                    val refreshed = if (userLoc != null && cached.lat != null && cached.lon != null) {
                        val rawLiveDistM = haversineMeters(userLoc.latitude, userLoc.longitude, cached.lat, cached.lon).roundToInt()
                        if (cached.isAircraft) {
                            cached.copy(estimatedDistanceM = rawLiveDistM)
                        } else {
                            val liveDistM = rawLiveDistM
                            val ageMs = (nowMs - cached.updatedAtMs).coerceAtLeast(0L)
                            val isSoftUncorroborated = cached.classificationConfidence <= 58 &&
                                !cached.shouldPersistLedger &&
                                cached.evidenceSources.size == 1 &&
                                cached.evidenceSources.first().kind == "WIFI_BLE_OUI"
                            val centroidPosture = when {
                                isSoftUncorroborated -> PostureColor.YELLOW
                                rawLiveDistM <= 300 -> PostureColor.RED
                                rawLiveDistM <= 850 -> PostureColor.ORANGE
                                else -> PostureColor.YELLOW
                            }
                            val rawProximityPosture = if (ageMs <= 20_000L && cached.posture.ordinal > centroidPosture.ordinal) {
                                cached.posture
                            } else {
                                centroidPosture
                            }
                            val refreshedPosture = if (ageMs <= monitorWindowMs) {
                                KokohoSignatures.capMonitorPostureByAge(rawProximityPosture, ageMs)
                            } else {
                                PostureColor.YELLOW
                            }
                            cached.copy(estimatedDistanceM = liveDistM, posture = refreshedPosture)
                        }
                    } else if (userLoc == null && cached.lat != null && cached.lon != null) {
                        val ageMs = (nowMs - cached.updatedAtMs).coerceAtLeast(0L)
                        if (ageMs > 90_000L) {
                            cached.copy(estimatedDistanceM = 9_999, posture = PostureColor.YELLOW)
                        } else {
                            cached
                        }
                    } else {
                        cached
                    }
                    evaluated[uuid] = refreshed
                    val cachedRfChan = refreshed.evidenceSources
                        .firstOrNull { it.facetKey.startsWith("rf:chan:") }
                        ?.facetKey
                        ?.removePrefix("rf:chan:")
                        ?.substringBefore(':')
                        ?.toLongOrNull()
                    if (cachedRfChan != null) {
                        deduplicateRemoteRfEchoes(evaluated, uuid, cachedRfChan, refreshed.lat, refreshed.lon, refreshed.updatedAtMs)
                    }
                }
            }
        }

        // Suppress all unverified FACILITY / INFRASTRUCTURE RF detections before ledger persistence or UI surfacing.
        evaluated.entries.removeIf { (_, t) ->
            val isFacOrInfra = isFacilityEvaluatedThreat(t) || t.whatCode.equals("INFRASTRUCTURE", ignoreCase = true)
            if (!isFacOrInfra) {
                false
            } else {
                val wr = KokohoSignatures.getWitnessReport(context, t.uuid, approvedOnly = false)
                val hasConfirm = KokohoSignatures.hasConfirmingReport(wr) ||
                    !t.activePlate.isNullOrBlank() ||
                    t.evidenceSources.any { it.kind == "WITNESS_REPORT" || it.facetKey.startsWith("witness:", ignoreCase = true) }
                if (!hasConfirm) {
                    localThreatCache.remove(t.uuid)
                    true
                } else {
                    false
                }
            }
        }
        val allRetained = evaluated.values
            .filter { !KokohoSignatures.isEntityWhitelisted(context, it.uuid) }
            .map { t ->
                val witness = KokohoSignatures.getWitnessReport(context, t.uuid, approvedOnly = false)
                    ?: t.evidenceSources.firstNotNullOfOrNull { b ->
                        if (b.facetKey.startsWith("witness:", ignoreCase = true)) {
                            KokohoSignatures.getWitnessReport(context, b.facetKey.substringAfter(':'), approvedOnly = false)
                        } else null
                    }
                val threatFacets = t.evidenceSources.map { it.facetKey }
                val isExoneratedFacet = KokohoWitnessStore.isFacetExonerated(context, threatFacets, t.hardwareIdentifier, t.uuid)
                val isFalsePositiveWitness = isExoneratedFacet ||
                    (witness != null && witness.reportKind.equals("FALSE_POSITIVE", ignoreCase = true))
                val confirmedAuthorityHit = if (isFalsePositiveWitness) {
                    null
                } else {
                    KokohoWitnessStore.lookupConfirmedAuthorityForFacets(context, threatFacets, t.hardwareIdentifier, t.uuid)
                }
                val confirmedThreatAgency = if (isFalsePositiveWitness) {
                    null
                } else {
                    confirmedAuthorityHit?.agencyCode?.let { KokohoAgency.fromCode(it) }
                        ?.takeIf { it != KokohoAgency.UNKNOWN && it != KokohoAgency.SUSPICIOUS }
                        ?: KokohoWitnessStore.lookupConfirmedAgencyForThreat(context, t)
                }
                val effectiveAgency = witness
                    ?.takeIf { it.isSighting && it.isApproved }
                    ?.agencyCode
                    ?.let { KokohoAgency.fromCode(it) }
                    ?.takeUnless { (t.isDrone || t.agency == KokohoAgency.DRONE) && (it == KokohoAgency.UNKNOWN || it == KokohoAgency.SUSPICIOUS) }
                    ?: confirmedThreatAgency
                    ?: witness
                        ?.takeIf { it.isSighting }
                        ?.agencyCode
                        ?.let { KokohoAgency.fromCode(it) }
                        ?.takeUnless { (t.isDrone || t.agency == KokohoAgency.DRONE) && (it == KokohoAgency.UNKNOWN || it == KokohoAgency.SUSPICIOUS) }
                    ?: t.agency
                val isConfirmedEntity = !isFalsePositiveWitness && (
                    (witness != null && KokohoSignatures.hasConfirmingReport(witness)) ||
                        confirmedThreatAgency != null ||
                        t.epistemicStatus.equals("CONFIRMED", ignoreCase = true)
                    )
                val isFac = isFacilityEvaluatedThreat(t)
                val inferredCaps = (t.capabilities + KokohoSignatures.inferCapabilitiesFromEvidence(
                    t.evidenceSources.map { it.facetKey },
                    t.evidenceSources.map { it.detail } + listOf(t.recurrenceSummary, t.label)
                )).distinct().let { list ->
                    if (isFac) list.filterNot { it.contains("TPMS", ignoreCase = true) } else list
                }
                val witnessIsAir = KokohoEntityLedger.isAircraftWitnessRecord(witness)
                val effectiveIsAircraft = t.isAircraft || witnessIsAir
                val rawHighestTitle = KokohoSignatures.formatHighestOrderTitle(
                    t.copy(
                        agency = effectiveAgency,
                        capabilities = inferredCaps,
                        isAircraft = effectiveIsAircraft,
                        classificationConfidence = if (isConfirmedEntity) 100 else t.classificationConfidence,
                        epistemicStatus = if (isConfirmedEntity) "CONFIRMED" else t.epistemicStatus
                    ),
                    witness
                )
                val isStandaloneOp = !effectiveIsAircraft && isStandaloneDroneOperator(t.evidenceSources, t.hardwareIdentifier)
                val highestOrderTitle = if (t.isDrone || isStandaloneOp) sanitizeDroneOperatorSuffix(rawHighestTitle) else rawHighestTitle
                val rawSummary = if (t.recurrenceSummary.isBlank()) highestOrderTitle else t.recurrenceSummary
                val cleanedSummary = if (t.isDrone || isStandaloneOp) sanitizeDroneOperatorSuffix(rawSummary) else rawSummary
                val ageMs = (nowMs - t.updatedAtMs).coerceAtLeast(0L)
                val isSilentTransientPassBy = isTransientGroundPassBy(t, context) && ageMs > TRANSIENT_PASSBY_SILENCE_MS
                val cappedPosture = when {
                    isSilentTransientPassBy -> PostureColor.YELLOW
                    ageMs <= monitorWindowMs -> KokohoSignatures.capMonitorPostureByAge(t.posture, ageMs)
                    else -> PostureColor.YELLOW
                }
                val effUncertM = if (isStandaloneOp) 15 else t.uncertaintyRadiusM
                val suppressLiveDrift = witness != null ||
                    t.hasWitnessReportEvidence ||
                    isFac ||
                    isStandaloneOp ||
                    effectiveIsAircraft ||
                    t.isDrone ||
                    t.isPinpointed ||
                    t.spatialResolution == SpatialResolution.PINPOINT ||
                    (isConfirmedEntity && t.isWitnessOrConfirmedPin) ||
                    ageMs > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS
                val updatedBase = t.copy(
                    agency = effectiveAgency,
                    label = highestOrderTitle,
                    posture = cappedPosture,
                    overallConfidence = if (isConfirmedEntity) 100 else t.overallConfidence,
                    classificationConfidence = if (isConfirmedEntity) 100 else t.classificationConfidence,
                    epistemicStatus = if (isConfirmedEntity) "CONFIRMED" else t.epistemicStatus,
                    recurrenceSummary = cleanedSummary,
                    uncertaintyRadiusM = effUncertM,
                    isPinpointed = if (isStandaloneOp) true else t.isPinpointed,
                    isAircraft = effectiveIsAircraft,
                    shouldPersistLedger = if (effectiveIsAircraft) false else t.shouldPersistLedger,
                    capabilities = inferredCaps,
                    whatCode = when {
                        isFac -> "FACILITY"
                        effectiveIsAircraft -> "AIRCRAFT"
                        else -> t.whatCode
                    },
                    minUncertaintyRadiusM = if (isStandaloneOp) null else t.minUncertaintyRadiusM?.coerceIn(1, effUncertM),
                    liveDriftRadiusM = if (suppressLiveDrift) null else t.liveDriftRadiusM
                )
                val fallbackCard = buildFallbackDerivedCard(context, updatedBase)
                val existingCard = updatedBase.derivedCard
                val mergedCard = if (existingCard == null || (witness != null && effectiveAgency != t.agency) || isFac) {
                    fallbackCard
                } else {
                    val splitMangledAirMake = updatedBase.isAircraft &&
                        !fallbackCard.derivedMake.isNullOrBlank() &&
                        !existingCard.derivedMake.isNullOrBlank() &&
                        fallbackCard.derivedMake.startsWith("${existingCard.derivedMake} ", ignoreCase = true)
                    existingCard.copy(
                        whatRef = existingCard.whatRef.ifBlank { fallbackCard.whatRef },
                        whoRef = existingCard.whoRef.ifBlank { fallbackCard.whoRef },
                        derivedMake = if (splitMangledAirMake) fallbackCard.derivedMake else (existingCard.derivedMake?.takeIf { it.isNotBlank() } ?: fallbackCard.derivedMake),
                        derivedModel = if (splitMangledAirMake && !fallbackCard.derivedModel.isNullOrBlank()) fallbackCard.derivedModel else (existingCard.derivedModel?.takeIf { it.isNotBlank() } ?: fallbackCard.derivedModel),
                        derivedIdentifier = existingCard.derivedIdentifier?.takeIf { it.isNotBlank() } ?: fallbackCard.derivedIdentifier,
                        evidenceDescriptors = existingCard.evidenceDescriptors.ifEmpty { fallbackCard.evidenceDescriptors },
                        evidenceRefs = existingCard.evidenceRefs.ifEmpty { fallbackCard.evidenceRefs },
                        ontologyTags = (existingCard.ontologyTags + fallbackCard.ontologyTags).distinct()
                    )
                }
                val updated = updatedBase.copy(derivedCard = mergedCard)
                if (localThreatCache.containsKey(t.uuid)) {
                    localThreatCache[t.uuid] = updated
                }
                updated
            }


        val milAllowed = KokohoSignatures.isMapMilitaryEnabled(context)
        val airEnabled = KokohoSignatures.getEnabledAircraftAgencies(context)
        val airAssessmentsByUuid = HashMap<String, PoliceAircraft.FlightSuspicionAssessment>()
        for (t in allRetained) {
            if (t.isAircraft) {
                airAssessmentsByUuid[t.uuid] = evaluateThreatFlightCaution(context, t, userLoc, nowMs)
            }
        }
        val mapThreats = allRetained
            .filter { t ->
                val lat = t.lat
                val lon = t.lon
                if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite()) return@filter false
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
                val fbWeight = KokohoSignatures.suspicionFeedbackWeight(
                    context, t.uuid, t.aircraftHex, facetKeys
                )
                val ageMs = (nowMs - t.updatedAtMs).coerceAtLeast(0L)
                val withinMapWindow = ageMs <= mapVisibilityMs
                withinMapWindow && when {
                    isMilitaryThreat && t.isAircraft -> isAircraftAllowedOnMapByCautionPolicy(context, t)
                    isMilitaryThreat -> true
                    t.isAircraft -> isAircraftAgencyAllowedForMap(t.agency, t.label, airEnabled, mapVisible) &&
                        isAircraftAllowedOnMapByCautionPolicy(context, t)
                    t.isDrone -> KokohoAgency.DRONE in mapVisible &&
                        isDroneAllowedByCautionPolicy(context, t, forAlert = false) &&
                        fbWeight > -0.85
                    t.agency == KokohoAgency.SUSPICIOUS -> fbWeight > -0.75 && (
                        KokohoAgency.SUSPICIOUS in mapVisible ||
                            mapVisible.any { it.isDhs || it == KokohoAgency.FEDERAL }
                        )
                    else -> KokohoSignatures.isEntityAllowedByAgencies(t.agency, t.label, mapVisible)
                }
            }
            .map { t ->
                val ageMs = (nowMs - t.updatedAtMs).coerceAtLeast(0L)
                val projectedRadiusM = KokohoSignatures.projectRollingRadiusM(
                    window = activeMapWindow,
                    ageMs = ageMs,
                    baseRadiusM = t.uncertaintyRadiusM,
                    isPinpointed = t.isPinpointed
                )
                t.copy(
                    uncertaintyRadiusM = projectedRadiusM,
                    liveDriftRadiusM = if (t.isEligibleForLiveDriftRing(nowMs, projectedRadiusM)) t.liveDriftRadiusM else null
                )
            }
            .sortedWith(
                compareBy<EvaluatedThreat> { it.agency.priorityRank }
                    .thenBy { it.effectiveProximityM }
                    .thenByDescending { it.updatedAtMs }
            )

        // Monitor threats: strictly filtered by Alarm (`alarmEnabled`), user-relative proximity / caution level, and the 3-hour Monitor window.
        // Posture is RED only within 30 minutes and capped at ORANGE from 30 minutes to 3 hours.
        val monitorThreats = allRetained
            .filter { t ->
                if (nowMs - t.updatedAtMs > monitorWindowMs) return@filter false
                val combinedMilLabel = "${t.label} ${t.recurrenceSummary}"
                val isMilitaryThreat = t.agency == KokohoAgency.MILITARY ||
                    KokohoSignatures.isMilitaryOrPmcLabelOrCategory(t.agency.id, combinedMilLabel)
                val facetKeys = t.evidenceSources.map { it.facetKey }
                if (isMilitaryThreat) {
                    val branchFacets = if (!t.aircraftHex.isNullOrBlank()) facetKeys + "adsb:icao:${t.aircraftHex}" else facetKeys
                    if (!KokohoSignatures.isMilitaryAlertEnabled(context, combinedMilLabel, branchFacets, exactAgency = t.agency.id)) {
                        return@filter false
                    }
                }
                if (KokohoSignatures.isEntityFeedbackMuted(context, t.uuid, t.aircraftHex, facetKeys)) {
                    return@filter false
                }
                if (t.isAircraft) {
                    if (nowMs - t.updatedAtMs > LIVE_AIRCRAFT_MAX_AGE_MS) return@filter false
                    val airAlarmAllowed = isMilitaryThreat || isAircraftAgencyAllowedForMap(t.agency, t.label, airEnabled, alarmEnabled)
                    if (!airAlarmAllowed) return@filter false
                    val isConfirmed = KokohoSignatures.isThreatConfirmedForMap(context, t)
                    val resolvedTl = resolveEffectiveAircraftThreatLevel(
                        explicitThreatLevel = t.threatLevel.takeIf { it in 2..5 },
                        entityUuid = t.uuid,
                        agency = t.agency,
                        label = "${t.label} ${t.recurrenceSummary}",
                        isConfirmed = isConfirmed,
                        isCircling = t.isCircling || t.orbitActive == true,
                        isCombGrid = t.isCombGrid
                    )
                    val policyAlert = CautionPolicy.evaluateFlight(
                        threatLevel = resolvedTl,
                        isConfirmed = isConfirmed,
                        distanceM = t.effectiveProximityM.toDouble(),
                        radiusM = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertDistanceMeters(context),
                        caution = org.tucsoncommunity.kokoho.util.Prefs.cautionLevel(context),
                        isCircling = t.isCircling,
                        orbitActive = t.orbitActive,
                        orbitCenterLat = t.orbitCenterLat,
                        orbitCenterLon = t.orbitCenterLon,
                        isCombGrid = t.isCombGrid,
                        aircraftLat = t.lat,
                        aircraftLon = t.lon,
                        headingDeg = t.aircraftTrackDeg,
                        speedMps = t.aircraftSpeedMps ?: t.closingVelocityMps,
                        observerLat = userLoc?.latitude,
                        observerLon = userLoc?.longitude,
                        orbitRadiusM = t.orbitRadiusM ?: airAssessmentsByUuid[t.uuid]?.orbit?.orbitRadiusM
                    ).alert
                    (airAssessmentsByUuid[t.uuid]?.qualifiesForAlert == true) && policyAlert
                } else {
                    if (isDisconnectedExternalSensorThreat(t) || KokohoEntityLedger.isPermanentFacilityFixture(t)) {
                        return@filter false
                    }
                    val whatUp = t.whatCode?.trim()?.uppercase().orEmpty()
                    val isDroneMonitor = t.isDrone || whatUp == "UAS" || whatUp == "DRONE"
                    if (isDroneMonitor && nowMs - t.updatedAtMs > LIVE_AIRCRAFT_MAX_AGE_MS) {
                        return@filter false
                    }
                    if (isDroneMonitor && !isDroneAllowedByCautionPolicy(context, t, forAlert = true)) {
                        return@filter false
                    }
                    val fbWeight = KokohoSignatures.suspicionFeedbackWeight(context, t.uuid, null, facetKeys)
                    if (t.agency == KokohoAgency.SUSPICIOUS && fbWeight <= -0.50) return@filter false
                    if (isTransientGroundPassBy(t, context) && (nowMs - t.updatedAtMs) > TRANSIENT_PASSBY_SILENCE_MS) {
                        return@filter false
                    }
                    val localHeardAt = lastHeardByLocalHardwareAtMs[t.uuid] ?: 0L
                    val hasWitnessEvidence = t.evidenceSources.any { it.kind.equals("WITNESS_REPORT", ignoreCase = true) }
                    val isWitnessOnlyGround = hasWitnessEvidence &&
                        !t.whatCode.equals("FACILITY", ignoreCase = true) &&
                        (localHeardAt <= 0L || (nowMs - localHeardAt) > KokohoSignatures.MONITOR_WITNESS_MAX_AGE_MS)
                    if (isWitnessOnlyGround && (nowMs - t.updatedAtMs) > KokohoSignatures.MONITOR_WITNESS_MAX_AGE_MS) {
                        return@filter false
                    }
                    val isConfirmedForMonitor = t.threatLevel >= CautionPolicy.THREAT_VERY_HIGH ||
                        KokohoSignatures.isThreatConfirmedForMap(context, t) ||
                        hasWitnessEvidence
                    val ageMs = (nowMs - t.updatedAtMs).coerceAtLeast(0L)
                    val isSingleUncorrobSuspicious = !isConfirmedForMonitor &&
                        t.agency == KokohoAgency.SUSPICIOUS &&
                        t.evidenceSources.size < 2 &&
                        t.sightingCount <= 2
                    if (isSingleUncorrobSuspicious && ageMs > 180_000L) {
                        return@filter false
                    }
                    if (!isConfirmedForMonitor &&
                        localHeardAt > 0L &&
                        ageMs > MONITOR_UNCORROBORATED_LOCAL_MAX_AGE_MS
                    ) {
                        return@filter false
                    }
                    val heardLocallyLive = localHeardAt > 0L && (nowMs - localHeardAt) <= MONITOR_UNCORROBORATED_LOCAL_MAX_AGE_MS
                    // Non-witness ground detections older than 5 min and no longer heard locally
                    // expire off Monitor once user moves > 450 m away (still visible on Map).
                    if (!isConfirmedForMonitor &&
                        !hasWitnessEvidence &&
                        !heardLocallyLive &&
                        ageMs > 5 * 60_000L &&
                        t.estimatedDistanceM > KokohoPostureEngine.MONITOR_STALE_GROUND_NEARBY_MAX_CENTER_M
                    ) {
                        return@filter false
                    }
                    val anyLeAlarmEnabled = alarmEnabled.any {
                        it.isDhs || it == KokohoAgency.FEDERAL || it == KokohoAgency.STATE_POLICE ||
                            it == KokohoAgency.CITY_POLICE || it == KokohoAgency.CAMPUS_POLICE ||
                            it == KokohoAgency.COUNTY_SHERIFF
                    }
                    val isVerifiedLiveBodycamAgent = t.agency == KokohoAgency.SUSPICIOUS &&
                        t.whatCode.equals("AGENT", ignoreCase = true) &&
                        t.evidenceSources.any { it.kind == "COMPANION_BODY_CAM" } &&
                        anyLeAlarmEnabled
                    val groundAlarmAllowed = isMilitaryThreat ||
                        KokohoSignatures.isEntityAllowedByAgencies(t.agency, t.label, alarmEnabled) ||
                        (t.agency == KokohoAgency.SUSPICIOUS && (t.evidenceSources.size >= 2 || t.shouldPersistLedger) && anyLeAlarmEnabled) ||
                        isVerifiedLiveBodycamAgent
                    val monitorRadiusM = org.tucsoncommunity.kokoho.util.Prefs.cautionRadiusMeters(context)
                    val effMonitorRadiusM = if (isSingleUncorrobSuspicious) {
                        minOf(monitorRadiusM, 750.0)
                    } else {
                        monitorRadiusM
                    }
                    groundAlarmAllowed && isGroundOrDroneNearbyForMonitor(
                        threat = t,
                        hasUserLoc = userLoc != null,
                        nowMs = nowMs,
                        heardLocallyLive = heardLocallyLive,
                        maxRadiusM = effMonitorRadiusM
                    )
                }
            }
            .map { t ->
                val ageMs = (nowMs - t.updatedAtMs).coerceAtLeast(0L)
                when {
                    t.isAircraft && userLoc != null && (t.orbitActive == true || (t.orbitActive == null && t.isCircling)) -> {
                        val assess = airAssessmentsByUuid[t.uuid]
                        val cLat = t.orbitCenterLat ?: assess?.orbit?.orbitCenterLat ?: t.lat
                        val cLon = t.orbitCenterLon ?: assess?.orbit?.orbitCenterLon ?: t.lon
                        val effOrbitR = t.orbitRadiusM ?: assess?.orbit?.orbitRadiusM
                        if (cLat != null && cLon != null && cLat.isFinite() && cLon.isFinite()) {
                            val alertR = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertDistanceMeters(context)
                            val orbitPosture = CautionPolicy.evaluateOrbitFocusGeometry(
                                observerLat = userLoc.latitude,
                                observerLon = userLoc.longitude,
                                orbitCenterLat = cLat,
                                orbitCenterLon = cLon,
                                orbitRadiusM = effOrbitR,
                                alertRadiusM = alertR
                            ).posture
                            val withRadius = if (t.orbitRadiusM == null && effOrbitR != null) {
                                t.copy(orbitRadiusM = effOrbitR, posture = orbitPosture)
                            } else if (orbitPosture != t.posture) {
                                t.copy(posture = orbitPosture)
                            } else {
                                t
                            }
                            withRadius
                        } else {
                            t
                        }
                    }
                    !t.isAircraft && !t.isDrone && userLoc != null -> {
                        // Dynamically re-grade ground posture from current distance & staleness
                        // so departing a detection immediately clears RED/ORANGE lock-in,
                        // while close-range (<= 250 m / <= 450 m) detections follow MONITOR_RED_MAX_AGE_MS.
                        val dynamicPosture = when {
                            t.estimatedDistanceM > 750 -> PostureColor.YELLOW
                            ageMs > 5 * 60_000L && t.estimatedDistanceM > 450 -> PostureColor.YELLOW
                            t.estimatedDistanceM <= 250 && ageMs <= KokohoSignatures.MONITOR_RED_MAX_AGE_MS -> PostureColor.RED
                            t.estimatedDistanceM <= 450 -> PostureColor.ORANGE
                            t.estimatedDistanceM <= 750 && ageMs <= 5 * 60_000L -> PostureColor.ORANGE
                            else -> PostureColor.YELLOW
                        }
                        val downgraded = if (dynamicPosture.ordinal < t.posture.ordinal) dynamicPosture else t.posture
                        if (downgraded != t.posture) t.copy(posture = downgraded) else t
                    }
                    else -> t
                }
            }
            .sortedWith(
                compareBy<EvaluatedThreat> { it.agency.priorityRank }
                    .thenByDescending { KokohoSignatures.isEntityWatched(context, it.uuid) }
                    .thenBy { it.effectiveProximityM }
            )

        val monitorGroups = buildMonitorGroups(monitorThreats)

        val mergedActiveOperations = run {
            val remoteOps = if (KokohoSignatures.isAuxnetEnabled(context)) {
                KokohoHubClient.cachedActiveOperations()
            } else {
                emptyList()
            }
            (localGraphOperations + remoteOps)
                .distinctBy { it.operationId }
                .filter { op ->
                    val opAgencies = op.agencyCodes.mapNotNull { KokohoAgency.fromCode(it) }
                    val categoryMatch = opAgencies.isEmpty() || opAgencies.any { it in alarmEnabled || it in enabled }
                    val nearbyMatch = if (userLoc != null && (op.centerLat != 0.0 || op.centerLon != 0.0)) {
                        haversineMeters(userLoc.latitude, userLoc.longitude, op.centerLat, op.centerLon) <= 6_500.0
                    } else {
                        true
                    }
                    val freshOp = op.updatedAtMs <= 0L || (nowMs - op.updatedAtMs) <= monitorWindowMs
                    categoryMatch && nearbyMatch && freshOp
                }
        }

        val sectorTempo = org.tucsoncommunity.kokoho.sdr.RadioLog.sectorTempoLabel(nowMs)
        val primary = monitorThreats.firstOrNull()
        val rawSnapshotCopy = localRawObservations.toList()
        val hasLiveGroundEval = evaluated.values.any {
            !it.isAircraft && !it.isDrone && it.agency != KokohoAgency.DRONE && (nowMs - it.updatedAtMs) <= 45_000L
        }
        val snapshot = if (primary == null) {
            KokohoPostureEngine.lastPostureColor = PostureColor.GREEN
            PostureSnapshot(
                color = PostureColor.GREEN,
                headline = "No threats detected",
                subheadline = "",
                distanceAndBearingText = "",
                bottomConfidenceText = "",
                primaryThreat = null,
                activeThreats = emptyList(),
                monitorGroups = emptyList(),
                mapThreats = mapThreats,
                enabledScopeText = enabledScopeText,
                sectorTempoText = sectorTempo,
                activeOperations = mergedActiveOperations,
                evaluatedAtMs = nowMs
            )
        } else {
            val highestPosture = monitorThreats.maxByOrNull { it.posture.ordinal }?.posture ?: primary.posture
            KokohoPostureEngine.lastPostureColor = highestPosture
            val distFormatted = formatUserDistance(context, primary.effectiveProximityM)
            val bottomConfidenceText =
                "${primary.combinedConfidence}% confidence · ${primary.evidenceCount} ${if (primary.evidenceCount == 1) "signal" else "signals"}"
            PostureSnapshot(
                color = highestPosture,
                headline = primary.agency.friendlyLabel,
                subheadline = monitorGroups.firstOrNull()?.formatMonitorSubtext(context, nowMs).orEmpty(),
                distanceAndBearingText = distFormatted,
                bottomConfidenceText = bottomConfidenceText,
                primaryThreat = primary,
                activeThreats = monitorThreats,
                monitorGroups = monitorGroups,
                mapThreats = mapThreats,
                enabledScopeText = enabledScopeText,
                sectorTempoText = sectorTempo,
                activeOperations = mergedActiveOperations,
                evaluatedAtMs = nowMs
            )
        }

        KokohoPostureEngine.lastEvaluateNowMs = nowMs
        KokohoPostureEngine.lastEvaluateCompletedWallMs = System.currentTimeMillis()
        KokohoPostureEngine.latestRawObservationsSnapshot = rawSnapshotCopy
        KokohoPostureEngine.latestSnapshotWindow = activeMapWindow
        KokohoPostureEngine.latestSnapshot = snapshot
        _snapshotFlow.value = snapshot
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishPosture(
            snapshot = snapshot,
            context = context,
            dispatchAlerts = ScanForegroundService.isRunning
        )

        val appCtx = context.applicationContext ?: context
        if (isSynchronousTestEnv()) {
            runPostSnapshotEnrichment(
                context = appCtx,
                nowMs = nowMs,
                userLoc = userLoc,
                allRetained = allRetained,
                monitorThreats = monitorThreats,
                rawObservations = rawSnapshotCopy,
                hasLiveGroundEval = hasLiveGroundEval,
                localGraphDelta = localGraphDelta
            )
        } else {
            enrichmentWorker.execute {
                runCatching {
                    runPostSnapshotEnrichment(
                        context = appCtx,
                        nowMs = nowMs,
                        userLoc = userLoc,
                        allRetained = allRetained,
                        monitorThreats = monitorThreats,
                        rawObservations = rawSnapshotCopy,
                        hasLiveGroundEval = hasLiveGroundEval,
                        localGraphDelta = localGraphDelta
                    )
                }
            }
        }
        return snapshot
    }

    internal fun runPostSnapshotEnrichment(
        context: Context,
        nowMs: Long,
        userLoc: android.location.Location?,
        allRetained: List<EvaluatedThreat>,
        monitorThreats: List<EvaluatedThreat>,
        rawObservations: List<RawSensorReportCandidate>,
        hasLiveGroundEval: Boolean,
        localGraphDelta: KokohoGraphBridge.GraphDelta?
    ) {
        KokohoSightingsStore.ingestEvaluation(context, localGraphDelta, allRetained, nowMs)

        if (ScanForegroundService.isRunning) {
            FieldTelemetryLogger.recordEvaluationPass(
                context = context,
                nowMs = nowMs,
                userLoc = userLoc,
                rawObservations = rawObservations,
                activeThreats = monitorThreats
            )
        }

        if (ScanForegroundService.isRunning && KokohoSignatures.isSharingActive(context) && rawObservations.isNotEmpty()) {
            val continuousDebugShare = KinematicPrivacyGate.shouldShareAllSignalsContinuously(context)
            val shareNonTpmsTierB = KinematicPrivacyGate.shouldShareNonTpmsTierB(context, nowMs)
            val hasActiveGroundDetection = hasLiveGroundEval || rawObservations.any {
                it.propClass == "GROUND_DIRECT" && !it.facetKey.startsWith("uas:", ignoreCase = true) && !it.facetKey.startsWith("hw:kit:tpms:", ignoreCase = true)
            }
            val collectNonOwnTpms = KinematicPrivacyGate.shouldCollectNonOwnTpms(hasActiveGroundDetection, nowMs)

            val surfacedFacetSet = HashSet<String>()
            for (surfaced in allRetained) {
                if (surfaced.isAircraft || nowMs - surfaced.updatedAtMs > 45_000L) continue
                surfaced.hardwareIdentifier?.trim()?.takeIf { it.isNotEmpty() }?.let { hw ->
                    surfacedFacetSet += hw.uppercase(Locale.US)
                    surfacedFacetSet += "HW:MAC:${hw.uppercase(Locale.US)}"
                    if (hw.length == 17 && hw.count { it == ':' } == 5) {
                        val grp = KokohoSignatures.routerRadioGroupKey(hw).uppercase(Locale.US)
                        surfacedFacetSet += grp
                        surfacedFacetSet += "HW:MAC:$grp"
                    }
                }
                for (b in surfaced.evidenceSources) {
                    val fkUp = b.facetKey.trim().uppercase(Locale.US)
                    if (fkUp.isEmpty()) continue
                    surfacedFacetSet += fkUp
                    val tailMac = fkUp.substringAfterLast(':')
                    if (tailMac.length == 17 && tailMac.count { it == ':' } == 5) {
                        surfacedFacetSet += tailMac
                        surfacedFacetSet += "HW:MAC:$tailMac"
                    }
                }
            }

            val bestByFacet = linkedMapOf<String, RawSensorReportCandidate>()
            for (cand in rawObservations) {
                val candUp = cand.facetKey.trim().uppercase(Locale.US)
                val candMac = candUp.removePrefix("HW:MAC:").substringAfterLast(':')
                val isSurfacedConstituent = candUp in surfacedFacetSet ||
                    (candMac.length == 17 && candMac.count { it == ':' } == 5 &&
                        (candMac in surfacedFacetSet || KokohoSignatures.routerRadioGroupKey(candMac).uppercase(Locale.US) in surfacedFacetSet))
                if ((!cand.isFlagged && !isSurfacedConstituent) ||
                    cand.modality.equals("WIFI_PASSIVE_INFRA", ignoreCase = true) ||
                    (!isSurfacedConstituent && cand.modality.equals("WIFI_BLE_TIER_B", ignoreCase = true)) ||
                    cand.modality.equals("RF_TIER_B", ignoreCase = true) ||
                    cand.modality.equals("TPMS_CANDIDATE", ignoreCase = true) ||
                    cand.label.startsWith("Suppressed Stationary", ignoreCase = true)
                ) {
                    continue
                }
                val isTpmsCand = KokohoSignatures.canonicalTpmsFacetKey(cand.facetKey) != null
                val allowedToShare = when {
                    isTpmsCand && KokohoSignatures.isOwnVehicleTpms(context, cand.facetKey) -> false
                    isSurfacedConstituent -> true
                    cand.tier == KokohoSignatures.WatchlistTier.TIER_A -> true
                    continuousDebugShare -> true
                    isTpmsCand -> collectNonOwnTpms
                    cand.tier == KokohoSignatures.WatchlistTier.TIER_B -> shareNonTpmsTierB
                    else -> false
                }
                if (!allowedToShare) continue
                val existing = bestByFacet[cand.facetKey]
                if (existing == null || cand.signalDb > existing.signalDb) {
                    bestByFacet[cand.facetKey] = cand
                }
            }
            val dueCandidates = mutableListOf<RawSensorReportCandidate>()
            for (cand in bestByFacet.values) {
                val prev = lastRawReportByFacet[cand.facetKey]
                if (prev != null && cand.obsTimestampMs > 0L && cand.obsTimestampMs <= prev.lastObsTsMs) continue
                val elapsed = if (prev != null) nowMs - prev.atMs else Long.MAX_VALUE
                val movedDistM = if (prev != null) haversineMeters(prev.lat, prev.lon, cand.rawLat, cand.rawLon) else Double.MAX_VALUE
                val movedEnough = prev != null && movedDistM >= 25.0
                val pinpointDroneMoved = prev != null && cand.modality == "REMOTE_ID" && cand.isDerived && elapsed >= 4_000L && movedDistM >= 15.0
                val signalChanged = prev != null && abs(cand.signalDb - prev.signalDb) >= 6.0
                val shouldSend = prev == null || elapsed >= 30_000L || pinpointDroneMoved || (elapsed >= 8_000L && (movedEnough || signalChanged))
                if (!shouldSend) continue
                lastRawReportByFacet[cand.facetKey] = LastRawReportState(nowMs, cand.rawLat, cand.rawLon, cand.signalDb, cand.obsTimestampMs)
                dueCandidates += cand
            }
            if (dueCandidates.size >= 2) {
                val anchor = dueCandidates.first()
                val sliceObs = dueCandidates.map { cand ->
                    KokohoHubClient.EncounterSliceObsWire(
                        modality = cand.modality,
                        primaryFacet = cand.facetKey,
                        agency = cand.agency,
                        label = cand.label,
                        ssidHint = cand.ssidHint,
                        signalDb = cand.signalDb.toInt(),
                        peakSignalDb = cand.signalDb.toInt(),
                        lat = cand.rawLat,
                        lon = cand.rawLon,
                        uncertaintyRadiusM = cand.uncertaintyRadiusM,
                        timestampMs = if (cand.obsTimestampMs > 0L) cand.obsTimestampMs else nowMs,
                        additionalFacets = cand.additionalFacets,
                        isSubmergedContext = false
                    )
                }
                KokohoHubClient.publishEncounterSliceIfEnabled(
                    context = context,
                    observerLat = anchor.rawLat,
                    observerLon = anchor.rawLon,
                    observations = sliceObs,
                    windowMs = 15_000L,
                    observerAccuracyM = anchor.uncertaintyRadiusM,
                    adapterClass = anchor.adapterSource,
                    sliceEpochMs = nowMs
                )
            } else {
                for (cand in dueCandidates) {
                    KokohoHubClient.publishSensorReportIfEnabled(
                        context = context,
                        lat = cand.rawLat,
                        lon = cand.rawLon,
                        snrDb = cand.signalDb,
                        modality = cand.modality,
                        primaryFacet = cand.facetKey,
                        additionalFacets = cand.additionalFacets,
                        agency = cand.agency,
                        label = cand.label,
                        propagationClass = cand.propClass,
                        uncertaintyRadiusM = cand.uncertaintyRadiusM,
                        isDerived = cand.isDerived,
                        localSightings = cand.localSightings,
                        ssidHint = cand.ssidHint,
                        adapterSource = KokohoPostureEngine.calibratedGraphAdapterSource(cand.adapterSource),
                        obsTimestampMs = cand.obsTimestampMs
                    )
                }
            }
        }
    }

    internal fun buildMonitorGroups(activeThreats: List<EvaluatedThreat>): List<AgencyMonitorGroup> {
        if (activeThreats.isEmpty()) return emptyList()
        return activeThreats
            .groupBy { it.agency }
            .entries
            .sortedBy { it.key.priorityRank }
            .map { (agency, units) ->
                val ordered = units.sortedBy { it.effectiveProximityM }
                val lead = ordered.first()
                // Split units into primary proximity cluster vs incrementally farther units by center-centroid distance
                val clusterCutoffM = max((lead.estimatedDistanceM * 1.8).roundToInt(), lead.estimatedDistanceM + 400)
                val primaryCluster = ordered.filter {
                    it.estimatedDistanceM <= clusterCutoffM
                }
                val widerCluster = ordered.drop(primaryCluster.size)
                val highestPosture = ordered.maxByOrNull { it.posture.ordinal }?.posture ?: lead.posture
                val newestMs = ordered.maxOf { it.updatedAtMs }
                AgencyMonitorGroup(
                    agency = agency,
                    posture = highestPosture,
                    distinctUnits = ordered,
                    primaryCount = primaryCluster.size.coerceAtLeast(1),
                    primaryRadiusM = lead.uncertaintyRadiusM,
                    primaryEdgeDistanceM = lead.nearestEdgeDistanceM,
                    widerCount = widerCluster.size,
                    widerRadiusM = widerCluster.firstOrNull()?.estimatedDistanceM,
                    lastSeenMs = newestMs
                )
            }
    }

}
