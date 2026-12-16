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
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.RawSensorReportCandidate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.RemoteHubEntityMeta
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.spatialHistory
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastHeardByLocalHardwareAtMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.priorPeakRssiByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.settledGraphCoordsByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.graphToPostureUuidMap
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MOTOROLA_APX_PORTABLE_REGEX
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.KIT_FUSION_WINDOW_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.SUSPICIOUS_TRANSIENT_EVICT_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LocalFacilityFallback
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.PreindexedKitSnap
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.spatiallyCompatible
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveRfCoords
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deduplicateRemoteRfEchoes
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.estimateRfDistanceMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.estimateRssiDistanceMeters
import org.tucsoncommunity.kokoho.posture.KokohoSpatialLocalization.estimateBleRssiDistanceMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.bearingDeg
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.normalizeWifiSignalDbForAdapter
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveDeviceAdapterSource
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.canonicalUnificationKeys
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.updatePeakCpaAnchor
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isRepeaterCapableVhfUhfHz
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isSoloRfChanOnlyBadges
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isTransientGroundPassBy
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evictDisconfirmedUuids
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isFacilityEvaluatedThreat
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.synthesizeGraphEntityConstituents
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.buildFallbackDerivedCard

/**
 * Graph entity reconciliation, co-located kit & airborne cue fusion, and remote/local entity
 * deduplication and merging.
 */
object KokohoEntityReconciler {
    internal fun isStandalonePrinterOnlyConstituents(constituentKeys: Collection<String>, activePlate: String?): Boolean {
        if (!activePlate.isNullOrBlank() || constituentKeys.isEmpty()) return false
        return constituentKeys.all { k ->
            k.trim().startsWith("hw:kit:printer:", ignoreCase = true)
        }
    }

    internal fun hasColocatedPrinterCorroborationInScene(
        entityLat: Double?,
        entityLon: Double?,
        entityTsMs: Long,
        evaluated: Map<String, EvaluatedThreat>,
        snapshotsByNormMac: Map<String, DeviceRegistry.Snapshot>
    ): Boolean {
        val corroboratedByEvaluated = evaluated.values.any { other ->
            !other.isAircraft && !other.isDrone &&
                !isFacilityEvaluatedThreat(other) &&
                !isStandalonePrinterOnlyConstituents(other.evidenceSources.map { it.facetKey }, other.activePlate) &&
                abs(other.updatedAtMs - entityTsMs) <= KokohoGraphIngestAdapter.PRINTER_CORROBORATION_MAX_DT_MS &&
                (entityLat == null || entityLon == null || other.lat == null || other.lon == null ||
                    haversineMeters(entityLat, entityLon, other.lat, other.lon) <= KokohoGraphIngestAdapter.PRINTER_CORROBORATION_MAX_DIST_M)
        }
        if (corroboratedByEvaluated) return true
        return snapshotsByNormMac.values.any { snap ->
            val nm = KokohoSignatures.normalizeMac(snap.mac)
            if (KokohoSignatures.isIgnoredInfrastructureOrRetail(nm, snap.name, snap.vendor)) return@any false
            val bleKind = KokohoSignatures.classifyBleTacticalPayload(snap.advert)
            val isPrinter = bleKind == KokohoSignatures.BleTacticalKind.ZEBRA_PRINTER ||
                KokohoSignatures.isZebraCitationPrinter(nm, snap.name, snap.vendor)
            if (isPrinter) return@any false
            val isCorroborating = KokohoSignatures.isAttestedAgencySubblock(nm) ||
                (!KokohoSignatures.isFacilityCandidate(nm, snap.name) && (
                    KokohoSignatures.matchOui(nm, snap.name) != null ||
                        KokohoSignatures.matchOuiOrSsid(nm, snap.name, snap.vendor, hasRemoteId = false) != null
                    )) ||
                bleKind == KokohoSignatures.BleTacticalKind.AXON_BODYCAM ||
                bleKind == KokohoSignatures.BleTacticalKind.MOTOROLA_RADIO ||
                KokohoSignatures.isAxonOrAgencyAgnosticAccessory(nm, snap.name, snap.vendor, snap.advert)
            if (!isCorroborating) return@any false
            if (abs(snap.lastSeen - entityTsMs) > KokohoGraphIngestAdapter.PRINTER_CORROBORATION_MAX_DT_MS) return@any false
            val sLat = snap.broadcast?.lat ?: snap.lastPosition?.lat ?: snap.bestPosition?.lat
            val sLon = snap.broadcast?.lon ?: snap.lastPosition?.lon ?: snap.bestPosition?.lon
            entityLat == null || entityLon == null || sLat == null || sLon == null ||
                haversineMeters(entityLat, entityLon, sLat, sLon) <= KokohoGraphIngestAdapter.PRINTER_CORROBORATION_MAX_DIST_M
        }
    }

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
    ) {
            val rawConstituentKeys = ge.derivedCard.constituentEmitterKeys
            val constituentSet = rawConstituentKeys.map { it.trim().uppercase(Locale.US) }.toSet()
            val constituentGroups = constituentSet.mapNotNull { key ->
                val rawMac = key.removePrefix("HW:MAC:").removePrefix("UAS:MAC:")
                if (rawMac.length == 17 && rawMac.count { it == ':' } == 5) {
                    KokohoSignatures.routerRadioGroupKey(rawMac)
                } else {
                    null
                }
            }.toSet()

            val whatUp = ge.whatCode.trim().uppercase(Locale.US)
            val isDroneEntity = whatUp == "DRONE" ||
                ge.agencyCode.equals("DRONE", ignoreCase = true) ||
                rawConstituentKeys.any { it.startsWith("uas:", ignoreCase = true) }
            val isAirEntity = KokohoEntityLedger.isAircraftRow(
                isAircraftFlag = false,
                whatCode = ge.whatCode,
                subjectKindHint = ge.derivedCard.subjectKindHint,
                isDrone = isDroneEntity,
                facetKeys = rawConstituentKeys
            )

            // Evict any earlier standalone localThreatCache / ledger entity whose constituent embarked into this graph entity!
            if (!isAirEntity && !isDroneEntity && (whatUp == "EQUIPPED_VEHICLE" || whatUp == "VEHICLE")) {
                val staleMergedIds = localThreatCache.entries
                    .filter { (cid, ct) ->
                        cid != ge.entityUuid &&
                            cid !in activeGraphUuids &&
                            !ct.isAircraft &&
                            !ct.isDrone &&
                            (
                                ct.hardwareIdentifier?.uppercase(Locale.US)?.let { hw ->
                                    "HW:MAC:$hw" in constituentSet ||
                                        (hw.length == 17 && hw.count { it == ':' } == 5 && KokohoSignatures.routerRadioGroupKey(hw) in constituentGroups)
                                } == true ||
                                    ct.evidenceSources.any { b ->
                                        val fkUp = b.facetKey.trim().uppercase(Locale.US)
                                        fkUp in constituentSet ||
                                            "HW:MAC:${fkUp.substringAfterLast(':')}" in constituentSet
                                    }
                                )
                    }
                    .map { it.key }
                for (sid in staleMergedIds) {
                    evaluated.remove(sid)
                    localThreatCache.remove(sid)
                    KokohoEntityLedger.remove(context, sid)
                }
            }

            val graphDroneCanonKeys = if (isDroneEntity) {
                canonicalUnificationKeys(
                    facets = rawConstituentKeys + ge.derivedCard.evidenceDescriptors.map { it.facetKey },
                    hardwareIdentifier = ge.derivedCard.derivedIdentifier
                )
            } else {
                emptySet()
            }

            fun threatMatchesConstituents(t: EvaluatedThreat): Boolean {
                val tIsAgent = t.whatCode.equals("AGENT", ignoreCase = true) ||
                    (t.evidenceSources.isNotEmpty() && t.evidenceSources.all { b ->
                        b.kind == "COMPANION_BODY_CAM" || b.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true)
                    })
                if (whatUp == "AGENT" && !tIsAgent && (t.whatCode.equals("EQUIPPED_VEHICLE", ignoreCase = true) || t.whatCode.equals("VEHICLE", ignoreCase = true))) {
                    return false
                }
                if ((whatUp == "EQUIPPED_VEHICLE" || whatUp == "VEHICLE") && tIsAgent) {
                    return false
                }
                if (isDroneEntity && graphDroneCanonKeys.isNotEmpty()) {
                    val tKeys = canonicalUnificationKeys(t)
                    if (tKeys.any { it in graphDroneCanonKeys }) return true
                }
                fun stripHardwareMacPrefix(key: String): String = when {
                    key.startsWith("HW:MAC:") -> key.substring(7)
                    key.startsWith("HW:KIT:BWC:") -> key.substring(11)
                    key.startsWith("HW:KIT:RADIO:") -> key.substring(13)
                    key.startsWith("HW:KIT:PRINTER:") -> key.substring(15)
                    key.startsWith("HW:KIT:MDT:") -> key.substring(11)
                    key.startsWith("HW:KIT:ACC:") -> key.substring(11)
                    else -> key
                }
                val constituentBareMacs = constituentSet.mapNotNull { fk ->
                    val stripped = stripHardwareMacPrefix(fk)
                    stripped.takeIf { it.length == 17 && it.count { c -> c == ':' } == 5 }
                }.toSet()
                val hw = t.hardwareIdentifier?.uppercase(Locale.US)
                if (hw != null) {
                    val hwMac = stripHardwareMacPrefix(hw)
                    if (hw in constituentSet || hwMac in constituentBareMacs || "HW:MAC:$hwMac" in constituentSet ||
                        "HW:KIT:BWC:$hwMac" in constituentSet || "HW:KIT:RADIO:$hwMac" in constituentSet ||
                        "HW:KIT:PRINTER:$hwMac" in constituentSet || "HW:KIT:MDT:$hwMac" in constituentSet ||
                        "HW:KIT:ACC:$hwMac" in constituentSet || "UAS:MAC:$hw" in constituentSet ||
                        "UAS:ID:$hw" in constituentSet || "UAS:MAC:ID:$hw" in constituentSet
                    ) return true
                    if (hwMac.length == 17 && hwMac.count { it == ':' } == 5 && KokohoSignatures.routerRadioGroupKey(hwMac) in constituentGroups) return true
                }
                val airHex = t.aircraftHex?.uppercase(Locale.US)
                if (airHex != null && ("ADSB:ICAO:$airHex" in constituentSet || airHex in constituentSet)) return true
                return t.evidenceSources.any { b ->
                    val fk = b.facetKey.trim().uppercase(Locale.US)
                    val stripped = stripHardwareMacPrefix(fk)
                    fk in constituentSet ||
                        stripped in constituentSet ||
                        stripped in constituentBareMacs ||
                        "UAS:MAC:${fk.removePrefix("UAS:")}" in constituentSet
                }
            }

            val matchingThreats = evaluated.values.filter { threatMatchesConstituents(it) }
            val directMatch = evaluated[ge.entityUuid] ?: graphToPostureUuidMap[ge.entityUuid]?.let { evaluated[it] }
            val cachedOrLedgerDroneAnchor = if (isDroneEntity && directMatch == null && matchingThreats.isEmpty() && graphDroneCanonKeys.isNotEmpty()) {
                localThreatCache.values.firstOrNull { ex ->
                    ex.isDrone && canonicalUnificationKeys(ex).any { it in graphDroneCanonKeys }
                } ?: KokohoEntityLedger.peekMemoryMirrorWithinWindow(context, nowMs, 24 * 3_600_000L).firstOrNull { ex ->
                    ex.isDrone && canonicalUnificationKeys(ex).any { it in graphDroneCanonKeys }
                }
            } else {
                null
            }
            val primaryAnchor = directMatch ?: matchingThreats.sortedWith(
                compareBy<EvaluatedThreat> {
                    when {
                        it.isAircraft || it.isDrone -> 0
                        it.whatCode == "EQUIPPED_VEHICLE" || it.evidenceSources.any { b -> b.kind == "WIFI_BLE_OUI" } -> 1
                        else -> 2
                    }
                }.thenByDescending { it.evidenceSources.size }
            ).firstOrNull() ?: cachedOrLedgerDroneAnchor

            val synth = synthesizeGraphEntityConstituents(
                context = context,
                nowMs = nowMs,
                ge = ge,
                rawConstituentKeys = rawConstituentKeys,
                whatUp = whatUp,
                isAirEntity = isAirEntity,
                isDroneEntity = isDroneEntity,
                snapshotsByGroup = snapshotsByGroup,
                snapshotsByNormMac = snapshotsByNormMac,
                localRfByHz = localRfByHz
            )
            val richCaps = synth.richCaps
            val dedupedRichBadges = synth.dedupedRichBadges
            val resolvedRouterGroupMac = synth.resolvedRouterGroupMac
            val resolvedKitMac = synth.resolvedKitMac
            val resolvedDroneMac = synth.resolvedDroneMac
            val resolvedDroneIdOrMac = synth.resolvedDroneIdOrMac
            val resolvedLrrpRid = synth.resolvedLrrpRid
            val resolvedAirHex = synth.resolvedAirHex
            val bestLocalSsid = synth.bestLocalSsid
            val bestLocalRssiDbm = synth.bestLocalRssiDbm
            val bestLocalRfSnrDb = synth.bestLocalRfSnrDb
            val bestAttestedOuiConf = synth.bestAttestedOuiConf
            val hasLocalHardwareHit = synth.hasLocalHardwareHit
            val latestLocalLat = synth.latestLocalLat
            val latestLocalLon = synth.latestLocalLon
            val latestLocalTs = synth.latestLocalTs
            val maxSightings = synth.maxSightings
            val exactHardwareGpsRadiusM = synth.exactHardwareGpsRadiusM
            val bestLocatedFit = synth.bestLocatedFit
            val entityAltFtAgl = synth.entityAltFtAgl
            val isFacilityEntity = synth.isFacilityEntity
            val effectiveWhatCode = synth.effectiveWhatCode

            // Guard on standalone uncorroborated Zebra/TI BLE printer entities (`hw:kit:printer:*`):
            // require colocated corroboration (fleet router, tactical radio, bodycam, or attested agency
            // emitter within <= 80 m and <= 60 s) before promoting into a standalone police citation printer.
            if (!isAirEntity && !isDroneEntity &&
                isStandalonePrinterOnlyConstituents(rawConstituentKeys, ge.activePlate) &&
                !hasColocatedPrinterCorroborationInScene(
                    entityLat = ge.lat ?: latestLocalLat,
                    entityLon = ge.lon ?: latestLocalLon,
                    entityTsMs = ge.lastSeenMs,
                    evaluated = evaluated,
                    snapshotsByNormMac = snapshotsByNormMac
                )
            ) {
                evaluated.remove(ge.entityUuid)
                localThreatCache.remove(ge.entityUuid)
                return
            }

            // Guard on graph-surfaced solo RF-only ground entities:
            //  - Sustained hostile-band RF proximity ramps surfaced by kokoho-graph are preserved (never deleted by allUnverifiedAny).
            //  - Repeater-capable VHF/UHF or single-hit (< 2 sightings) solo RF with < 30 dB SNR stays submerged unless co-located.
            val isGraphSoloRfChanOnly = !isAirEntity &&
                !isDroneEntity &&
                ge.activePlate.isNullOrBlank() &&
                rawConstituentKeys.isNotEmpty() &&
                rawConstituentKeys.all { it.trim().startsWith("rf:chan:", ignoreCase = true) }
            if (isGraphSoloRfChanOnly) {
                val sliceSamples = ge.recentSlices.sumOf { it.sampleCount }.coerceAtLeast(1)
                val matchingLocalRf = rawConstituentKeys.mapNotNull { k ->
                    val hz = k.trim().removePrefix("rf:chan:").removePrefix("RF:CHAN:").substringBefore(':').toLongOrNull()
                    hz?.let { targetHz -> localRfByHz[targetHz] }
                }
                val rfHitTotal = max(matchingLocalRf.maxOfOrNull { it.hitCount } ?: 1, sliceSamples)
                val peakSnr = bestLocalRfSnrDb
                    ?: matchingLocalRf.maxOfOrNull { it.peakSnrDb }
                    ?: ge.recentSlices.maxOfOrNull { it.peakSignalDb }
                    ?: 0
                val isRepCapable = rawConstituentKeys.any { k ->
                    val hz = k.trim().removePrefix("rf:chan:").removePrefix("RF:CHAN:").substringBefore(':').toLongOrNull()
                    hz != null && isRepeaterCapableVhfUhfHz(hz)
                }
                if ((isRepCapable || rfHitTotal < 2) && peakSnr < 30) {
                    evaluated.remove(ge.entityUuid)
                    localThreatCache.remove(ge.entityUuid)
                    return
                }
            }

            val fallbackFacAgency = resolvedRouterGroupMac?.let { facilityFallbacksByGroupKey[it]?.agency }
            val graphAgency = KokohoAgency.fromCode(ge.agencyCode)?.takeIf {
                !(isFacilityEntity && (it == KokohoAgency.SUSPICIOUS || it == KokohoAgency.UNKNOWN) && fallbackFacAgency != null)
            } ?: fallbackFacAgency
            if (primaryAnchor != null) {
                graphToPostureUuidMap[ge.entityUuid] = primaryAnchor.uuid
                if (ge.entityUuid != primaryAnchor.uuid) {
                    evaluated.remove(ge.entityUuid)
                    localThreatCache.remove(ge.entityUuid)
                    if (isDroneEntity) {
                        KokohoEntityLedger.remove(context, ge.entityUuid)
                    }
                }
                var mergedBadges = (primaryAnchor.evidenceSources + dedupedRichBadges)
                    .distinctBy { it.facetKey }
                    .let { list ->
                        if (isFacilityEntity) list.filterNot { it.kind == "TPMS_CHASSIS" || it.facetKey.startsWith("hw:kit:tpms:", ignoreCase = true) } else list
                    }
                var mergedCaps = (primaryAnchor.capabilities + richCaps)
                    .distinct()
                    .let { list ->
                        if (isFacilityEntity) list.filterNot { it.contains("TPMS", ignoreCase = true) } else list
                    }
                for (other in matchingThreats) {
                    if (other.uuid == primaryAnchor.uuid) continue
                    val otherIsAgentOrBwc = other.whatCode.equals("AGENT", ignoreCase = true) ||
                        other.evidenceSources.any { b ->
                            b.kind == "COMPANION_BODY_CAM" || b.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true)
                        }
                    val otherOnlyRfOrNonAgentKit = !other.isAircraft && !other.isDrone && !otherIsAgentOrBwc &&
                        other.evidenceSources.isNotEmpty() &&
                        other.evidenceSources.all { b ->
                            b.facetKey.startsWith("rf:", ignoreCase = true) ||
                                b.facetKey.startsWith("hw:kit:", ignoreCase = true)
                        }
                    val otherSameDrone = isDroneEntity && other.isDrone
                    if (otherSameDrone || (!isFacilityEntity && otherOnlyRfOrNonAgentKit && (whatUp == "EQUIPPED_VEHICLE" || whatUp == "VEHICLE"))) {
                        mergedBadges = (mergedBadges + other.evidenceSources).distinctBy { it.facetKey }
                        mergedCaps = (mergedCaps + other.capabilities).distinct()
                        evaluated.remove(other.uuid)
                        localThreatCache.remove(other.uuid)
                        if (otherSameDrone) {
                            KokohoEntityLedger.remove(context, other.uuid)
                        }
                    }
                }

                val effectiveIsAir = primaryAnchor.isAircraft || isAirEntity
                val wasUnattributed = primaryAnchor.agency == KokohoAgency.SUSPICIOUS || primaryAnchor.agency == KokohoAgency.UNKNOWN
                val upgradedAgency = if (wasUnattributed && graphAgency != null && graphAgency != KokohoAgency.SUSPICIOUS && graphAgency != KokohoAgency.UNKNOWN) {
                    graphAgency
                } else {
                    primaryAnchor.agency
                }
                val upgradedClassConf = if (wasUnattributed && upgradedAgency != primaryAnchor.agency) {
                    max(primaryAnchor.classificationConfidence, (ge.whoConfidence * 100f).roundToInt().coerceIn(72, 98))
                } else {
                    max(primaryAnchor.classificationConfidence, bestAttestedOuiConf)
                }
                val upgradedPosture = if (wasUnattributed && upgradedAgency != primaryAnchor.agency && primaryAnchor.posture == PostureColor.YELLOW) {
                    when {
                        primaryAnchor.estimatedDistanceM <= 120 -> PostureColor.RED
                        primaryAnchor.estimatedDistanceM <= 300 -> PostureColor.ORANGE
                        else -> PostureColor.YELLOW
                    }
                } else {
                    primaryAnchor.posture
                }
                val mergedPriorPlates = (primaryAnchor.priorPlates + ge.priorPlates)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.equals(ge.activePlate ?: primaryAnchor.activePlate, ignoreCase = true) }
                    .distinct()
                val persistFlag = when {
                    effectiveIsAir || isSoloRfChanOnlyBadges(mergedBadges, ge.activePlate ?: primaryAnchor.activePlate) -> false
                    upgradedAgency == KokohoAgency.SUSPICIOUS || upgradedAgency == KokohoAgency.UNKNOWN -> ge.shouldPersistLedger
                    else -> primaryAnchor.shouldPersistLedger || ge.shouldPersistLedger || isFacilityEntity
                }
                // Single-source spatial ownership in `kokoho-graph` (never override with legacy `Locator.kt`).
                val rawAnchorRes = (ge.spatialResolution as SpatialResolution?) ?: primaryAnchor.spatialResolution
                val mergedRes = when {
                    rawAnchorRes == SpatialResolution.PINPOINT -> SpatialResolution.PINPOINT
                    primaryAnchor.spatialResolution == SpatialResolution.PINPOINT &&
                        (exactHardwareGpsRadiusM != null || effectiveIsAir || isDroneEntity || isFacilityEntity) -> SpatialResolution.PINPOINT
                    else -> rawAnchorRes
                }
                val mergedThreatLvl = if (ge.threatLevel in 1..5) ge.threatLevel else primaryAnchor.threatLevel
                val anchorLat = ge.lat ?: primaryAnchor.lat
                val anchorLon = ge.lon ?: primaryAnchor.lon
                val isBleBodycamAnchor = !effectiveIsAir && !isDroneEntity && !isFacilityEntity && (
                    whatUp == "AGENT" ||
                        primaryAnchor.whatCode.equals("AGENT", ignoreCase = true) ||
                        mergedBadges.any { b ->
                            b.kind == "COMPANION_BODY_CAM" || b.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true)
                        }
                    ) && mergedBadges.none { b ->
                    b.kind == "WIFI_BLE_OUI" || b.facetKey.startsWith("hw:mac:", ignoreCase = true)
                }
                val anchorUncertM = when {
                    exactHardwareGpsRadiusM != null -> exactHardwareGpsRadiusM
                    isBleBodycamAnchor -> ge.uncertaintyRadiusM.roundToInt().coerceIn(15, 60)
                    else -> ge.uncertaintyRadiusM.roundToInt().coerceAtLeast(15)
                }
                val geAnchorMinUncertM = ge.minUncertaintyRadiusM
                    ?.takeIf { it.isFinite() && it > 0.0 }
                    ?.roundToInt()
                    ?.coerceIn(1, anchorUncertM)
                val mergedAnchorMinUncertM = reconcileMinUncertaintyRadiusM(
                    prevLat = primaryAnchor.lat,
                    prevLon = primaryAnchor.lon,
                    prevUpdatedAtMs = primaryAnchor.updatedAtMs,
                    prevMinM = primaryAnchor.minUncertaintyRadiusM,
                    prevUncertaintyM = primaryAnchor.uncertaintyRadiusM,
                    newLat = anchorLat,
                    newLon = anchorLon,
                    newUpdatedAtMs = max(primaryAnchor.updatedAtMs, ge.lastSeenMs),
                    incomingMinM = geAnchorMinUncertM,
                    currentUncertaintyM = anchorUncertM
                )
                val isAnchorWitnessOrNonLiveRf = isFacilityEntity || effectiveIsAir || isDroneEntity ||
                    exactHardwareGpsRadiusM != null ||
                    primaryAnchor.isWitnessOrConfirmedPin ||
                    mergedBadges.any {
                        it.kind.equals("WITNESS_REPORT", ignoreCase = true) ||
                            it.facetKey.startsWith("witness:", ignoreCase = true)
                    } ||
                    (nowMs - ge.lastSeenMs) > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS
                val anchorLiveDriftM = if (isAnchorWitnessOrNonLiveRf) {
                    null
                } else {
                    ge.liveDriftRadiusM?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
                }
                val updated = primaryAnchor.copy(
                    agency = upgradedAgency,
                    label = when {
                        isFacilityEntity -> "${KokohoSignatures.resolveRegionalAgencyShortLabel(upgradedAgency, "", primaryAnchor.lat, primaryAnchor.lon)} Facility"
                        ge.displayTitle.isNotBlank() -> ge.displayTitle
                        else -> primaryAnchor.label
                    },
                    posture = upgradedPosture,
                    classificationConfidence = upgradedClassConf,
                    overallConfidence = ((upgradedClassConf + primaryAnchor.spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99),
                    uncertaintyRadiusM = anchorUncertM,
                    evidenceSources = mergedBadges,
                    capabilities = mergedCaps,
                    updatedAtMs = max(primaryAnchor.updatedAtMs, ge.lastSeenMs),
                    lat = anchorLat,
                    lon = anchorLon,
                    isApproximatedPosition = mergedRes != SpatialResolution.OBSERVER_RING,
                    isPinpointed = mergedRes == SpatialResolution.PINPOINT,
                    isAircraft = effectiveIsAir,
                    aircraftHex = primaryAnchor.aircraftHex ?: resolvedAirHex,
                    altitudeFtAgl = entityAltFtAgl ?: primaryAnchor.altitudeFtAgl,
                    operatorLat = ge.operatorLat ?: primaryAnchor.operatorLat,
                    operatorLon = ge.operatorLon ?: primaryAnchor.operatorLon,
                    derivedCard = if (isFacilityEntity) null else ge.derivedCard.normalized(),
                    activePlate = ge.activePlate ?: primaryAnchor.activePlate,
                    priorPlates = mergedPriorPlates,
                    shouldPersistLedger = persistFlag,
                    whatCode = effectiveWhatCode,
                    operationId = ge.operationId ?: primaryAnchor.operationId,
                    spatialResolution = mergedRes,
                    threatLevel = mergedThreatLvl,
                    isIntelligenceOnly = ge.isIntelligenceOnly,
                    motionCorridor = ge.motionCorridor,
                    minUncertaintyRadiusM = mergedAnchorMinUncertM,
                    liveDriftRadiusM = anchorLiveDriftM
                )
                evaluated[primaryAnchor.uuid] = updated
                if (!effectiveIsAir) {
                    localThreatCache[primaryAnchor.uuid] = updated
                    if (hasLocalHardwareHit) {
                        lastHeardByLocalHardwareAtMs[primaryAnchor.uuid] = max(
                            lastHeardByLocalHardwareAtMs[primaryAnchor.uuid] ?: 0L,
                            ge.lastSeenMs
                        )
                    }
                }
                if (isDroneEntity && ge.lat != null && ge.lon != null) {
                    val droneMacKey = resolvedDroneMac
                        ?: rawConstituentKeys
                            .firstOrNull { it.startsWith("uas:mac:", ignoreCase = true) }
                            ?.let { KokohoSignatures.normalizeMac(it.removePrefix("uas:mac:").removePrefix("UAS:MAC:")) }
                            ?.takeIf { it.length == 17 }
                        ?: resolvedDroneIdOrMac
                    if (!droneMacKey.isNullOrBlank()) {
                        org.tucsoncommunity.kokoho.online.PoliceAircraft.registerTrailAlias(primaryAnchor.uuid, droneMacKey)
                        org.tucsoncommunity.kokoho.online.PoliceAircraft.recordDroneFlightFix(
                            droneKey = droneMacKey,
                            lat = ge.lat,
                            lon = ge.lon,
                            altM = ge.altM ?: entityAltFtAgl?.let { it / 3.28084 },
                            nowMs = ge.lastSeenMs,
                            entityUuid = primaryAnchor.uuid
                        )
                    }
                    org.tucsoncommunity.kokoho.online.PoliceAircraft.recordPinpointDroneFix(
                        entityUuid = primaryAnchor.uuid,
                        agencyId = upgradedAgency.id,
                        label = updated.friendlyLabel,
                        lat = ge.lat,
                        lon = ge.lon,
                        nowMs = ge.lastSeenMs
                    )
                }
            } else if (ge.lat != null && ge.lon != null || hasLocalHardwareHit) {
                if (isAirEntity && !KokohoSignatures.isAdsbEnabled(context)) return
                if (isDroneEntity && !KokohoSignatures.isDroneDetectionEnabled(context)) return
                val resolvedAg = if (isDroneEntity && (graphAgency == null || graphAgency == KokohoAgency.SUSPICIOUS || graphAgency == KokohoAgency.UNKNOWN)) {
                    KokohoAgency.DRONE
                } else {
                    graphAgency ?: KokohoAgency.SUSPICIOUS
                }
                val allowed = when {
                    isAirEntity -> {
                        val airEnabled = KokohoSignatures.getEnabledAircraftAgencies(context)
                        (ge.isCircling && resolvedAg != KokohoAgency.MILITARY) ||
                            (if (resolvedAg.isDhs) airEnabled.any { it.isDhs } else resolvedAg in airEnabled)
                    }
                    isDroneEntity -> KokohoSignatures.isDroneDetectionEnabled(context) || KokohoAgency.DRONE in enabled
                    else -> resolvedAg in enabled || (
                        resolvedAg == KokohoAgency.SUSPICIOUS && (
                            KokohoAgency.SUSPICIOUS in enabled ||
                                enabled.any { it.isDhs || it == KokohoAgency.FEDERAL }
                            )
                        )
                }
                if (allowed) {
                    // Rule 1 + Peak-CPA Anti-Drift Lock:
                    // For unpinpointed ground entities (exactHardwareGpsRadiusM == null), never drag (effGeLat, effGeLon)
                    // along observer travel as weaker receding samples arrive unless bestLocalRssiDbm beats or approaches peak CPA
                    // OR the emitter genuinely co-moved > 500.0 m from its initial origin!
                    // Trust KokohoGraphBridge's CPA + Polar Half-Annulus position `(ge.lat, ge.lon)` and honest weak-signal
                    // uncertainty radius directly so weak `USB_WIFI` plug-ins shift into the stronger half-annulus instead of
                    // snapping back onto the `t=0` van parking stall!
                    val coMovingHistUuid = resolvedRouterGroupMac?.let { deterministicUuidV5("hw:mac:$it") }
                        ?: resolvedKitMac?.let { m ->
                            listOf("hw:kit:bwc:$m", "hw:kit:printer:$m", "hw:kit:radio:$m", "hw:kit:mdt:$m", "hw:kit:acc:$m", "hw:mac:$m")
                                .map { deterministicUuidV5(it) }
                                .firstOrNull { spatialHistory.containsKey(it) }
                        }
                    val isGenuineCoMovingTail = !isAirEntity &&
                        !isDroneEntity &&
                        exactHardwareGpsRadiusM == null &&
                        hasLocalHardwareHit &&
                        latestLocalLat != null &&
                        latestLocalLon != null &&
                        (nowMs - latestLocalTs) <= 15_000L &&
                        (bestLocalRssiDbm ?: -99) >= -70 &&
                        coMovingHistUuid?.let { v5Id ->
                            val hist = spatialHistory[v5Id]?.let { list -> synchronized(list) { list.toList() } }.orEmpty()
                            if (hist.size >= 4 && (hist.last().timestampMs - hist.first().timestampMs) >= 20_000L) {
                                val spreadM = haversineMeters(hist.first().lat, hist.first().lon, hist.last().lat, hist.last().lon)
                                val peakSig = hist.maxOf { it.signalDb }
                                spreadM > 500.0 && (peakSig - (bestLocalRssiDbm ?: -99)) <= 8
                            } else {
                                false
                            }
                        } == true
                    // Single-source spatial ownership in `kokoho-graph` (never override with legacy `Locator.kt`).
                    val (effGeLat, effGeLon) = if (isAirEntity && latestLocalLat != null && latestLocalLon != null) {
                        // Never dead-reckon local aircraft pucks along KokohoGraph tangent vectors; hold observed fix.
                        val obsAirCoords = latestLocalLat!! to latestLocalLon!!
                        settledGraphCoordsByUuid[ge.entityUuid] = obsAirCoords
                        obsAirCoords
                    } else if (isGenuineCoMovingTail) {
                        val liveCoords = latestLocalLat!! to latestLocalLon!!
                        settledGraphCoordsByUuid[ge.entityUuid] = liveCoords
                        if (bestLocalRssiDbm != null) {
                            priorPeakRssiByUuid[ge.entityUuid] = max(priorPeakRssiByUuid[ge.entityUuid] ?: bestLocalRssiDbm, bestLocalRssiDbm)
                        }
                        liveCoords
                    } else if (ge.lat != null && ge.lon != null) {
                        val gCoords = ge.lat to ge.lon
                        settledGraphCoordsByUuid[ge.entityUuid] = gCoords
                        if (bestLocalRssiDbm != null) {
                            priorPeakRssiByUuid[ge.entityUuid] = max(priorPeakRssiByUuid[ge.entityUuid] ?: bestLocalRssiDbm, bestLocalRssiDbm)
                        }
                        gCoords
                    } else {
                        latestLocalLat to latestLocalLon
                    }
                    val isBleBodycamEntity = !isAirEntity && !isDroneEntity && !isFacilityEntity && (
                        whatUp == "AGENT" ||
                            dedupedRichBadges.any { b ->
                                b.kind == "COMPANION_BODY_CAM" || b.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true)
                            }
                        ) && dedupedRichBadges.none { b ->
                        b.kind == "WIFI_BLE_OUI" || b.facetKey.startsWith("hw:mac:", ignoreCase = true)
                    }
                    val weakSignalFloorM = when {
                        exactHardwareGpsRadiusM != null -> 20
                        isBleBodycamEntity -> bestLocalRssiDbm?.let { estimateBleRssiDistanceMeters(it) }?.coerceIn(15, 60) ?: 35
                        bestLocalRssiDbm != null && bestLocalRssiDbm <= -80 ->
                            (estimateRssiDistanceMeters(bestLocalRssiDbm) * 0.70).roundToInt().coerceAtLeast(95)
                        else -> 20
                    }
                    val minAllowedRadius = exactHardwareGpsRadiusM ?: weakSignalFloorM
                    val uncertM = when {
                        exactHardwareGpsRadiusM != null -> exactHardwareGpsRadiusM
                        isBleBodycamEntity -> ge.uncertaintyRadiusM.roundToInt().coerceIn(minAllowedRadius.coerceAtMost(60), 60)
                        else -> ge.uncertaintyRadiusM.roundToInt().coerceAtLeast(minAllowedRadius)
                    }
                    if (!isAirEntity && !isDroneEntity && bestLocalRssiDbm != null && effGeLat != null && effGeLon != null) {
                        updatePeakCpaAnchor(ge.entityUuid, effGeLat, effGeLon, bestLocalRssiDbm, uncertM, ge.lastSeenMs)
                    }
                    val localEstRangeM = when {
                        isBleBodycamEntity && bestLocalRssiDbm != null -> estimateBleRssiDistanceMeters(bestLocalRssiDbm)
                        bestLocalRssiDbm != null -> estimateRssiDistanceMeters(bestLocalRssiDbm)
                        bestLocalRfSnrDb != null -> estimateRfDistanceMeters(bestLocalRfSnrDb, "DIRECT_TACTICAL")
                        else -> uncertM
                    }
                    val distM = when {
                        userLoc != null && effGeLat != null && effGeLon != null -> {
                            val gpsDistM = haversineMeters(userLoc.latitude, userLoc.longitude, effGeLat, effGeLon).roundToInt()
                            if (hasLocalHardwareHit && nowMs - ge.lastSeenMs <= 8_000L && gpsDistM < 10 && exactHardwareGpsRadiusM == null) {
                                max(gpsDistM, min(localEstRangeM, uncertM))
                            } else {
                                gpsDistM
                            }
                        }
                        hasLocalHardwareHit -> localEstRangeM
                        else -> 9_999
                    }
                    val graphClassConf = (max(ge.whatConfidence, ge.whoConfidence) * 100f).roundToInt().coerceIn(50, 96)
                    val classConf = max(graphClassConf, bestAttestedOuiConf).coerceIn(50, 98)
                    val spatConf = if (exactHardwareGpsRadiusM != null && exactHardwareGpsRadiusM <= 25) {
                        96
                    } else {
                        (92 - uncertM * 0.15).roundToInt().coerceIn(55, 94)
                    }
                    val isLiveLocal = hasLocalHardwareHit && (nowMs - ge.lastSeenMs <= 20_000L)
                    val isSoftSingleSuspicious = !isFacilityEntity &&
                        resolvedAg == KokohoAgency.SUSPICIOUS &&
                        !ge.hasSceneCorroboration &&
                        ge.derivedCard.affirmingEmittersCount < 2 &&
                        dedupedRichBadges.size < 2 &&
                        rawConstituentKeys.size < 2 &&
                        whatUp != "AGENT"
                    val posture = when {
                        isAirEntity -> {
                            val airAlertMaxM = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertDistanceMeters(context, isCircling = ge.isCircling).toInt()
                            val airRedM = minOf(1_609, (airAlertMaxM / 2).coerceAtLeast(805))
                            when {
                                userLoc == null -> PostureColor.YELLOW
                                distM <= airRedM -> PostureColor.RED
                                distM <= airAlertMaxM -> PostureColor.ORANGE
                                else -> PostureColor.YELLOW
                            }
                        }
                        isDroneEntity -> when {
                            distM <= 350 || (bestLocalRssiDbm ?: -99) >= -68 -> PostureColor.RED
                            distM <= 900 || (bestLocalRssiDbm ?: -99) >= -78 -> PostureColor.ORANGE
                            else -> PostureColor.YELLOW
                        }
                        isSoftSingleSuspicious -> PostureColor.YELLOW
                        !hasLocalHardwareHit && userLoc == null -> PostureColor.YELLOW
                        distM <= 250 || (isLiveLocal && distM <= 120) -> PostureColor.RED
                        distM <= 750 -> PostureColor.ORANGE
                        else -> PostureColor.YELLOW
                    }
                    val resolvedHwId = when {
                        !ge.activePlate.isNullOrBlank() -> ge.activePlate
                        isDroneEntity && resolvedDroneIdOrMac != null -> resolvedDroneIdOrMac
                        resolvedRouterGroupMac != null -> resolvedRouterGroupMac
                        resolvedKitMac != null -> resolvedKitMac
                        resolvedLrrpRid != null -> "RID $resolvedLrrpRid"
                        resolvedAirHex != null -> "ICAO $resolvedAirHex"
                        else -> ge.derivedCard.derivedIdentifier ?: rawConstituentKeys.firstOrNull()
                    }
                    val baseDisplayTitle = if (isFacilityEntity) {
                        "${KokohoSignatures.tacticalAgencyShortLabel(resolvedAg)} Facility"
                    } else {
                        ge.displayTitle
                    }
                    val summaryWithSsid = if (!bestLocalSsid.isNullOrBlank() && !baseDisplayTitle.contains(bestLocalSsid!!, ignoreCase = true)) {
                        "$baseDisplayTitle · $bestLocalSsid"
                    } else {
                        baseDisplayTitle
                    }
                    val isHeli = isAirEntity && (
                        whatUp == "HELICOPTER" ||
                            KokohoSignatures.isHelicopterAirframe(null, ge.agencyCode, ge.displayTitle, resolvedAg, resolvedAirHex)
                        )
                    val rawRes = (ge.spatialResolution as SpatialResolution?) ?: SpatialResolution.OBSERVER_RING
                    val res = if (rawRes == SpatialResolution.PINPOINT &&
                        exactHardwareGpsRadiusM == null &&
                        !isAirEntity &&
                        !isDroneEntity &&
                        !isFacilityEntity &&
                        uncertM > 25
                    ) {
                        SpatialResolution.SHIFTED_AREA
                    } else {
                        rawRes
                    }
                    val threatLvl = if (ge.threatLevel in 1..5) ge.threatLevel else 1
                    val isPinpointedFlag = res == SpatialResolution.PINPOINT
                    val isApproximatedFlag = res != SpatialResolution.OBSERVER_RING
                    val prevCachedSpawn = localThreatCache[ge.entityUuid]
                    val geSpawnMinUncertM = ge.minUncertaintyRadiusM
                        ?.takeIf { it.isFinite() && it > 0.0 }
                        ?.roundToInt()
                        ?.coerceIn(1, uncertM)
                    val mergedSpawnMinUncertM = reconcileMinUncertaintyRadiusM(
                        prevLat = prevCachedSpawn?.lat,
                        prevLon = prevCachedSpawn?.lon,
                        prevUpdatedAtMs = prevCachedSpawn?.updatedAtMs ?: 0L,
                        prevMinM = prevCachedSpawn?.minUncertaintyRadiusM,
                        prevUncertaintyM = prevCachedSpawn?.uncertaintyRadiusM,
                        newLat = effGeLat,
                        newLon = effGeLon,
                        newUpdatedAtMs = ge.lastSeenMs,
                        incomingMinM = geSpawnMinUncertM,
                        currentUncertaintyM = uncertM
                    )
                    val isSpawnWitnessOrNonLiveRf = isFacilityEntity || isAirEntity || isDroneEntity ||
                        isPinpointedFlag ||
                        exactHardwareGpsRadiusM != null ||
                        dedupedRichBadges.any {
                            it.kind.equals("WITNESS_REPORT", ignoreCase = true) ||
                                it.facetKey.startsWith("witness:", ignoreCase = true)
                        } ||
                        (nowMs - ge.lastSeenMs) > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS
                    val spawnLiveDriftM = if (isSpawnWitnessOrNonLiveRf) {
                        null
                    } else {
                        ge.liveDriftRadiusM?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
                    }
                    val spawned = EvaluatedThreat(
                        uuid = ge.entityUuid,
                        trackUuid = ge.entityUuid,
                        agency = resolvedAg,
                        label = if (isFacilityEntity) baseDisplayTitle else ge.displayTitle.ifBlank { resolvedAg.friendlyLabel },
                        posture = posture,
                        overallConfidence = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99),
                        classificationConfidence = classConf,
                        spatialConfidence = spatConf,
                        estimatedDistanceM = distM,
                        uncertaintyRadiusM = uncertM,
                        bearingDeg = ge.headingDeg?.roundToInt(),
                        closingVelocityMps = ge.speedMps,
                        recurrenceSummary = summaryWithSsid,
                        evidenceSources = dedupedRichBadges,
                        updatedAtMs = ge.lastSeenMs,
                        lat = effGeLat,
                        lon = effGeLon,
                        isApproximatedPosition = isApproximatedFlag,
                        isPinpointed = isPinpointedFlag,
                        isAircraft = isAirEntity,
                        isHelicopter = isHeli,
                        aircraftTrackDeg = ge.headingDeg,
                        aircraftHex = resolvedAirHex,
                        isCircling = ge.isCircling,
                        isDrone = isDroneEntity,
                        altitudeFtAgl = entityAltFtAgl,
                        operatorLat = ge.operatorLat,
                        operatorLon = ge.operatorLon,
                        hardwareIdentifier = resolvedHwId,
                        sightingCount = max(maxSightings, ge.recentSlices.sumOf { it.sampleCount }.coerceAtLeast(1)),
                        capabilities = richCaps.toList(),
                        derivedCard = if (isFacilityEntity) null else ge.derivedCard.normalized(),
                        activePlate = ge.activePlate,
                        priorPlates = ge.priorPlates,
                        shouldPersistLedger = if (isAirEntity || isGraphSoloRfChanOnly || isSoloRfChanOnlyBadges(dedupedRichBadges, ge.activePlate)) false else (ge.shouldPersistLedger || isFacilityEntity),
                        whatCode = effectiveWhatCode,
                        operationId = ge.operationId,
                        spatialResolution = res,
                        threatLevel = threatLvl,
                        isIntelligenceOnly = ge.isIntelligenceOnly,
                        motionCorridor = ge.motionCorridor,
                        minUncertaintyRadiusM = mergedSpawnMinUncertM,
                        liveDriftRadiusM = spawnLiveDriftM
                    )
                    val isExpiredSuspiciousTransient = spawned.agency == KokohoAgency.SUSPICIOUS &&
                        isTransientGroundPassBy(spawned, context, requireLocalOrigin = false) &&
                        (nowMs - spawned.updatedAtMs) > SUSPICIOUS_TRANSIENT_EVICT_MS
                    if (isExpiredSuspiciousTransient) {
                        evaluated.remove(ge.entityUuid)
                        localThreatCache.remove(ge.entityUuid)
                    } else if (!KokohoEntityLedger.isSuppressedFalsePositiveThreat(spawned, forLedgerPersistence = false)) {
                        evaluated[ge.entityUuid] = spawned
                        if (!isAirEntity) {
                            localThreatCache[ge.entityUuid] = spawned
                            if (hasLocalHardwareHit) {
                                lastHeardByLocalHardwareAtMs[ge.entityUuid] = max(
                                    lastHeardByLocalHardwareAtMs[ge.entityUuid] ?: 0L,
                                    ge.lastSeenMs
                                )
                            }
                        }
                        if (isDroneEntity && isPinpointedFlag && ge.lat != null && ge.lon != null) {
                            val droneMacKey = resolvedDroneMac
                                ?: rawConstituentKeys
                                    .firstOrNull { it.startsWith("uas:mac:", ignoreCase = true) }
                                    ?.let { KokohoSignatures.normalizeMac(it.removePrefix("uas:mac:").removePrefix("UAS:MAC:")) }
                                    ?.takeIf { it.length == 17 }
                                ?: resolvedDroneIdOrMac
                            if (!droneMacKey.isNullOrBlank()) {
                                org.tucsoncommunity.kokoho.online.PoliceAircraft.registerTrailAlias(ge.entityUuid, droneMacKey)
                                if (org.tucsoncommunity.kokoho.online.PoliceAircraft.recentFlightFixes4D(droneMacKey, ge.lastSeenMs).isEmpty()) {
                                    org.tucsoncommunity.kokoho.online.PoliceAircraft.recordDroneFlightFix(
                                        droneKey = droneMacKey,
                                        lat = ge.lat,
                                        lon = ge.lon,
                                        altM = ge.altM ?: entityAltFtAgl?.let { it / 3.28084 },
                                        nowMs = ge.lastSeenMs,
                                        entityUuid = ge.entityUuid
                                    )
                                }
                            }
                            org.tucsoncommunity.kokoho.online.PoliceAircraft.recordPinpointDroneFix(
                                entityUuid = ge.entityUuid,
                                agencyId = resolvedAg.id,
                                label = spawned.friendlyLabel,
                                lat = ge.lat,
                                lon = ge.lon,
                                nowMs = ge.lastSeenMs
                            )
                        }
                        for (b in dedupedRichBadges) {
                            if (b.facetKey.startsWith("rf:chan:", ignoreCase = true)) {
                                val hz = b.facetKey.removePrefix("rf:chan:").removePrefix("RF:CHAN:").substringBefore(':').toLongOrNull()
                                if (hz != null) {
                                    deduplicateRemoteRfEchoes(evaluated, ge.entityUuid, hz, ge.lat, ge.lon, ge.lastSeenMs)
                                }
                            }
                        }
                        if (ge.derivedCard.affirmingEmittersCount >= 2 && resolvedRouterGroupMac != null) {
                            val anchorFacet = "hw:mac:$resolvedRouterGroupMac"
                            for (idx in localRawObservations.indices) {
                                if (localRawObservations[idx].facetKey == anchorFacet && !localRawObservations[idx].isFlagged) {
                                    localRawObservations[idx] = localRawObservations[idx].copy(isFlagged = true)
                                }
                            }
                            if (resolvedAg != KokohoAgency.SUSPICIOUS && resolvedAg != KokohoAgency.UNKNOWN) {
                                KokohoSignatures.recordLocalMacCorroboration(
                                    context = context,
                                    mac = resolvedRouterGroupMac,
                                    agency = resolvedAg,
                                    label = summaryWithSsid,
                                    isCorroborated = true,
                                    capabilities = spawned.capabilities,
                                    nowMs = nowMs
                                )
                            }
                        }
                    }
                }
            }
    }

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
    ) {
        val userLat = userLoc?.latitude
        val userLon = userLoc?.longitude
        // Unverified local FACILITY / INFRASTRUCTURE RF detections stay suppressed instead of synthesizing unverified building icons.

        // Reconcile colocated companion kits (1:N officers/printers/MDTs in 1 cruiser) onto active ground vehicles!
        fun isStandaloneNonVehicleKitThreat(t: EvaluatedThreat): Boolean =
            t.activePlate.isNullOrBlank() &&
                t.evidenceSources.isNotEmpty() &&
                t.evidenceSources.all { b ->
                    b.facetKey.startsWith("hw:kit:", ignoreCase = true) &&
                        !b.facetKey.startsWith("hw:kit:mdt:", ignoreCase = true) &&
                        !b.facetKey.startsWith("hw:kit:tpms:", ignoreCase = true)
                }

        val activeVehicleEntries = evaluated.values.filter {
            !it.isAircraft && !it.isDrone &&
                !isFacilityEvaluatedThreat(it) &&
                (it.whatCode == "EQUIPPED_VEHICLE" || it.whatCode == "VEHICLE") &&
                !isStandaloneNonVehicleKitThreat(it)
        }
        if (activeVehicleEntries.isNotEmpty()) {
            // 1) Bidirectional scene co-presence corroboration between separate *Agent* (BODYCAM) and *Vehicle* entities:
            //    NEVER fold or delete AGENT entities into vehicles; keep both separate ("Agent near or in Vehicle")
            //    and mutually reinforce both entities when co-present within <= 120m & <= 15s!
            val agentEntities = evaluated.values.filter {
                !it.isAircraft && !it.isDrone &&
                    !isFacilityEvaluatedThreat(it) &&
                    (it.whatCode.equals("AGENT", ignoreCase = true) ||
                        it.evidenceSources.any { b -> b.kind == "COMPANION_BODY_CAM" || b.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true) })
            }
            for (agentEnt in agentEntities) {
                val matchingVehs = activeVehicleEntries.filter { veh ->
                    veh.uuid != agentEnt.uuid &&
                        abs(veh.updatedAtMs - agentEnt.updatedAtMs) <= 15_000L &&
                        spatiallyCompatible(agentEnt.lat, agentEnt.lon, veh.lat, veh.lon, 120.0)
                }
                val hostVeh = matchingVehs.firstOrNull()?.let { evaluated[it.uuid] } ?: continue
                val bumpedVehConf = min(98, max(hostVeh.classificationConfidence + 8, 86))
                val bumpedVehPosture = if (hostVeh.posture == PostureColor.YELLOW && hostVeh.estimatedDistanceM <= 250) {
                    PostureColor.RED
                } else {
                    hostVeh.posture
                }
                val updatedVeh = hostVeh.copy(
                    posture = bumpedVehPosture,
                    classificationConfidence = bumpedVehConf,
                    overallConfidence = ((bumpedVehConf + hostVeh.spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99),
                    shouldPersistLedger = true
                )
                evaluated[hostVeh.uuid] = updatedVeh
                localThreatCache[hostVeh.uuid] = updatedVeh

                val promotedAgentAg = if ((agentEnt.agency == KokohoAgency.SUSPICIOUS || agentEnt.agency == KokohoAgency.UNKNOWN) &&
                    hostVeh.agency != KokohoAgency.SUSPICIOUS && hostVeh.agency != KokohoAgency.UNKNOWN
                ) {
                    hostVeh.agency
                } else {
                    agentEnt.agency
                }
                val bumpedAgentConf = min(98, max(agentEnt.classificationConfidence + 8, 86))
                val bumpedAgentPosture = if (agentEnt.posture == PostureColor.YELLOW && agentEnt.estimatedDistanceM <= 250) {
                    PostureColor.RED
                } else {
                    agentEnt.posture
                }
                val baseAgent = agentEnt.copy(
                    agency = promotedAgentAg,
                    posture = bumpedAgentPosture,
                    classificationConfidence = bumpedAgentConf,
                    overallConfidence = ((bumpedAgentConf + agentEnt.spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99),
                    shouldPersistLedger = true
                )
                val updatedAgent = if (promotedAgentAg != agentEnt.agency || !baseAgent.label.contains("Agent", ignoreCase = true)) {
                    baseAgent.copy(label = KokohoSignatures.formatHighestOrderTitle(baseAgent, null))
                } else {
                    baseAgent
                }
                evaluated[agentEnt.uuid] = updatedAgent
                localThreatCache[agentEnt.uuid] = updatedAgent
            }
        }

        // 2) Attach non-bodycam embarked BLE/Wi-Fi companion kits (Citation Printer, Portable Radio, MDT) onto colocated ground vehicles
        //    or onto standalone motorcycle/foot AGENT entities. Bodycams remain on their own separate *Agent* entities.
        for (tk in preindexedTacticalKits) {
            val snap = tk.snap
            val normMac = tk.normMac
            val bleKind = tk.bleKind
            val kLat = tk.lat
            val kLon = tk.lon
            val isPrinter = bleKind == KokohoSignatures.BleTacticalKind.ZEBRA_PRINTER ||
                KokohoSignatures.isZebraCitationPrinter(normMac, snap.name, snap.vendor)
            val isRandomStaticBle = snap.advert?.isBle == true && KokohoSignatures.isRandomStaticBleMac(normMac)
            val looksLikeMotorolaRadio = bleKind == KokohoSignatures.BleTacticalKind.MOTOROLA_RADIO ||
                (!isPrinter && MOTOROLA_APX_PORTABLE_REGEX.containsMatchIn("${snap.name.orEmpty()} ${snap.vendor.orEmpty()}"))
            if (isRandomStaticBle && looksLikeMotorolaRadio) continue
            val isPortableRadio = !isRandomStaticBle && looksLikeMotorolaRadio
            val isPatrolMdt = !isPrinter && !isPortableRadio &&
                KokohoSignatures.isPatrolMdtDevice(normMac, snap.name, snap.vendor)
            val isBodycam = !isPrinter && !isPortableRadio && !isPatrolMdt
            if (isBodycam) continue

            val candidateVehs = evaluated.values.filter { veh ->
                !veh.isAircraft && !veh.isDrone &&
                    !isFacilityEvaluatedThreat(veh) &&
                    (veh.whatCode == "EQUIPPED_VEHICLE" || veh.whatCode == "VEHICLE") &&
                    !isStandaloneNonVehicleKitThreat(veh) &&
                    abs(veh.updatedAtMs - snap.lastSeen) <= 15_000L &&
                    spatiallyCompatible(kLat, kLon, veh.lat, veh.lon, 120.0)
            }
            val hostVeh = candidateVehs.singleOrNull() ?: if (!isBodycam && !isPrinter && !isPatrolMdt) {
                evaluated.values.filter { agEnt ->
                    !agEnt.isAircraft && !agEnt.isDrone &&
                        !isFacilityEvaluatedThreat(agEnt) &&
                        agEnt.whatCode.equals("AGENT", ignoreCase = true) &&
                        agEnt.hardwareIdentifier != normMac &&
                        abs(agEnt.updatedAtMs - snap.lastSeen) <= 15_000L &&
                        spatiallyCompatible(kLat, kLon, agEnt.lat, agEnt.lon, 80.0)
                }.singleOrNull()
            } else {
                null
            } ?: continue

            val facetPrefix = when {
                isBodycam -> "hw:kit:bwc"
                isPrinter -> "hw:kit:printer"
                isPortableRadio -> "hw:kit:radio"
                isPatrolMdt -> "hw:kit:mdt"
                else -> "hw:kit:acc"
            }
            val capLabel = when {
                isBodycam -> "Bodycam"
                isPrinter -> "Citation Printer"
                isPortableRadio -> "Portable Radio"
                isPatrolMdt -> "Patrol MDT"
                else -> "Tactical Kit"
            }
            val kindTag = when {
                isBodycam -> "COMPANION_BODY_CAM"
                isPrinter -> "COMPANION_PRINTER"
                isPortableRadio -> "COMPANION_RADIO"
                isPatrolMdt -> "COMPANION_MDT"
                else -> "COMPANION_KIT"
            }
            val snapNormRssi = normalizeWifiSignalDbForAdapter(snap.rssi, resolveDeviceAdapterSource(snap, nowMs))
            val kitBadge = EvidenceBadge(
                kind = kindTag,
                facetKey = "$facetPrefix:$normMac",
                detail = "${snap.name ?: snap.vendor ?: capLabel} ($normMac · $snapNormRssi dBm)",
                weight = 0.78,
                lastSeenMs = snap.lastSeen
            )
            val mergedBadges = (hostVeh.evidenceSources.filterNot {
                it.facetKey.equals("hw:mac:${KokohoSignatures.routerRadioGroupKey(normMac)}", ignoreCase = true) &&
                    hostVeh.hardwareIdentifier != KokohoSignatures.routerRadioGroupKey(normMac)
            } + kitBadge).distinctBy { it.facetKey }
            val mergedCaps = (hostVeh.capabilities + capLabel).distinct()
            val upgradedAg = if ((hostVeh.agency == KokohoAgency.SUSPICIOUS || hostVeh.agency == KokohoAgency.UNKNOWN) &&
                (isPrinter || isPatrolMdt) && !explicitDhsRfScene
            ) {
                defaultLocalLeAgency
            } else {
                hostVeh.agency
            }
            if (upgradedAg !in enabled && upgradedAg != KokohoAgency.SUSPICIOUS) {
                evaluated.remove(hostVeh.uuid)
                localThreatCache.remove(hostVeh.uuid)
                continue
            }
            val bumpedConf = min(98, max(hostVeh.classificationConfidence + 8, 86))
            val bumpedPosture = if (hostVeh.posture == PostureColor.YELLOW && mergedBadges.size >= 2 && hostVeh.estimatedDistanceM <= 250) {
                PostureColor.RED
            } else {
                hostVeh.posture
            }
            val updatedVeh = hostVeh.copy(
                agency = upgradedAg,
                label = if (upgradedAg != hostVeh.agency) upgradedAg.friendlyLabel else hostVeh.label,
                posture = bumpedPosture,
                classificationConfidence = bumpedConf,
                overallConfidence = ((bumpedConf + hostVeh.spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99),
                evidenceSources = mergedBadges,
                capabilities = mergedCaps,
                shouldPersistLedger = true
            )
            evaluated[hostVeh.uuid] = updatedVeh
            localThreatCache[hostVeh.uuid] = updatedVeh
        }

        // 3) Enrich active co-located ground vehicles or standalone motorcycle/foot AGENTs within <= 65 m & <= 45 s with alertable RF hits
        for (rf in localRfHits) {
            val nacHexStr = rf.p25Nac?.let { "%03X".format(Locale.US, it) }
            val sig = KokohoSignatures.matchFrequency(rf.freqHz, nacHex = nacHexStr, snrDb = rf.peakSnrDb)
                ?: KokohoSignatures.matchPublicSafetyMobileUplink(rf.freqHz, rf.peakSnrDb, enabledAgencies = enabled)
                ?: KokohoSignatures.matchCloseRangeFederalBand(rf.freqHz, rf.peakSnrDb, enabledAgencies = enabled, nacHex = nacHexStr)
                ?: continue
            if (!sig.isAlertableDirectOrMobile || sig.role == "AIR_ASSET") continue
            if (nacHexStr != null && !sig.nac.isNullOrBlank() && !sig.nac.equals(nacHexStr, ignoreCase = true)) continue
            val (rLat, rLon) = resolveRfCoords(rf, userLoc, nowMs)
            if (rLat == null || rLon == null) continue
            val candidateVehs = evaluated.values.filter { veh ->
                !veh.isAircraft && !veh.isDrone &&
                    !isFacilityEvaluatedThreat(veh) &&
                    (veh.whatCode == "EQUIPPED_VEHICLE" || veh.whatCode == "VEHICLE") &&
                    abs(veh.updatedAtMs - rf.lastSeen) <= 45_000L &&
                    veh.lat != null && veh.lon != null &&
                    haversineMeters(rLat, rLon, veh.lat, veh.lon) <= 65.0
            }
            val hostVeh = candidateVehs.singleOrNull() ?: evaluated.values.filter { agEnt ->
                !agEnt.isAircraft && !agEnt.isDrone &&
                    !isFacilityEvaluatedThreat(agEnt) &&
                    agEnt.whatCode.equals("AGENT", ignoreCase = true) &&
                    abs(agEnt.updatedAtMs - rf.lastSeen) <= 45_000L &&
                    agEnt.lat != null && agEnt.lon != null &&
                    haversineMeters(rLat, rLon, agEnt.lat, agEnt.lon) <= 65.0
            }.singleOrNull() ?: continue
            val resolvedNac = nacHexStr ?: if (rf.p25) (sig.nac ?: "P25") else "ANY"
            val rfFacet = "rf:chan:${rf.freqHz}:$resolvedNac"
            val rfBadge = EvidenceBadge(
                kind = "RF_${sig.mode}",
                facetKey = rfFacet,
                detail = "${sig.alpha} (${"%.4f".format(Locale.US, rf.freqHz / 1e6)} MHz · ${rf.peakSnrDb} dB SNR)",
                weight = 0.72,
                lastSeenMs = rf.lastSeen
            )
            val mergedBadges = (hostVeh.evidenceSources + rfBadge).distinctBy { it.facetKey }
            val mergedCaps = (hostVeh.capabilities + "Tactical RF").distinct()
            val rfAgency = sig.agencyEnum
            val upgradedAg = if ((hostVeh.agency == KokohoAgency.SUSPICIOUS || hostVeh.agency == KokohoAgency.UNKNOWN) &&
                rfAgency != KokohoAgency.DHS_INTEROP &&
                rfAgency != KokohoAgency.SUSPICIOUS &&
                rfAgency != KokohoAgency.UNKNOWN &&
                rfAgency in enabled
            ) {
                rfAgency
            } else {
                hostVeh.agency
            }
            val bumpedPosture = if (hostVeh.posture == PostureColor.YELLOW && mergedBadges.size >= 2 && hostVeh.estimatedDistanceM <= 250) {
                PostureColor.RED
            } else {
                hostVeh.posture
            }
            val updatedVeh = hostVeh.copy(
                agency = upgradedAg,
                label = if (upgradedAg != hostVeh.agency) upgradedAg.friendlyLabel else hostVeh.label,
                posture = bumpedPosture,
                evidenceSources = mergedBadges,
                capabilities = mergedCaps,
                updatedAtMs = max(hostVeh.updatedAtMs, rf.lastSeen),
                shouldPersistLedger = hostVeh.shouldPersistLedger || upgradedAg != KokohoAgency.SUSPICIOUS
            )
            evaluated[hostVeh.uuid] = updatedVeh
            localThreatCache[hostVeh.uuid] = updatedVeh
        }

        // Attach nearby drone operator GPS onto colocated ground vehicle unit (<= 15s & <= 250m)
        val nearbyDroneUnits = evaluated.values.filter { it.isDrone && it.operatorLat != null && it.operatorLon != null }
        for (droneUnit in nearbyDroneUnits) {
            val opBadge = droneUnit.evidenceSources.firstOrNull { it.facetKey.startsWith("uas:op:", ignoreCase = true) } ?: continue
            val groundPeer = evaluated.values
                .filter {
                    !it.isAircraft && !it.isDrone &&
                        !isFacilityEvaluatedThreat(it) &&
                        (it.whatCode == "EQUIPPED_VEHICLE" || it.whatCode == "VEHICLE") &&
                        abs(it.updatedAtMs - droneUnit.updatedAtMs) <= KIT_FUSION_WINDOW_MS &&
                        spatiallyCompatible(droneUnit.operatorLat, droneUnit.operatorLon, it.lat, it.lon, 250.0)
                }
                .minByOrNull { it.effectiveProximityM } ?: continue
            val updatedPeer = groundPeer.copy(
                evidenceSources = (groundPeer.evidenceSources + opBadge).distinctBy { it.facetKey },
                capabilities = (groundPeer.capabilities + "Drone Operator").distinct()
            )
            evaluated[groundPeer.uuid] = updatedPeer
            localThreatCache[groundPeer.uuid] = updatedPeer
        }

        // Correlate airborneRfCues (e.g. 169.1625 MHz DHS Air 4) onto in-range aircraft rather than dropping ground radio pins!
        for (cue in graphSnap.airborneRfCues) {
            if (nowMs - cue.lastSeenMs > rfWindowMs) continue
            val cueAgency = KokohoAgency.fromCode(cue.agencyCode) ?: KokohoAgency.DHS_AMO
            val freqMhzStr = String.format(Locale.US, "%.4f MHz", cue.freqMhz)
            val cueSnrDb = cue.snrDb ?: 25
            val cueBadge = EvidenceBadge(
                kind = "RF_AIRBAND",
                facetKey = cue.emitterKey.ifBlank { "rf:air:${(cue.freqMhz * 1_000_000.0).roundToInt()}" },
                detail = "${cue.label.ifBlank { cueAgency.friendlyLabel }} ($freqMhzStr · $cueSnrDb dB SNR)",
                weight = 0.78,
                lastSeenMs = cue.lastSeenMs
            )
            val refLat = cue.observerLat ?: userLat
            val refLon = cue.observerLon ?: userLon
            val allKnownAircraft = (evaluated.values + remoteThreats.values.filter { it.uuid !in evaluated })
                .filter { it.isAircraft }
            val matchedAir = cue.correlatedAircraftUuid?.let { cid ->
                evaluated[cid] ?: remoteThreats[cid] ?: allKnownAircraft.firstOrNull {
                    it.uuid.equals(cid, ignoreCase = true) || "adsb:icao:${it.aircraftHex}".equals(cid, ignoreCase = true)
                }
            } ?: allKnownAircraft
                .filter { air ->
                    refLat == null || refLon == null || air.lat == null || air.lon == null ||
                        haversineMeters(refLat, refLon, air.lat, air.lon) <= 30_000.0
                }
                .minByOrNull { air ->
                    val sameFam = (cueAgency.isDhs && air.agency.isDhs) || cueAgency == air.agency
                    (if (sameFam) 0 else 100_000) + air.estimatedDistanceM
                }

            if (matchedAir != null) {
                val mergedBadges = (matchedAir.evidenceSources + cueBadge).distinctBy { it.facetKey }
                val mergedCaps = (matchedAir.capabilities + "Tactical RF").distinct()
                val bumpedConf = min(99, max(matchedAir.classificationConfidence + 4, 92))
                evaluated[matchedAir.uuid] = matchedAir.copy(
                    classificationConfidence = bumpedConf,
                    overallConfidence = ((bumpedConf + matchedAir.spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99),
                    evidenceSources = mergedBadges,
                    updatedAtMs = max(matchedAir.updatedAtMs, cue.lastSeenMs),
                    capabilities = mergedCaps,
                    shouldPersistLedger = false
                )
            } else if (cueAgency in enabled) {
                // Transponder-off or ADS-B-offline wide-area airspace cue: NEVER pinpointed and NEVER persisted to ledger.db!
                val wideRadiusM = max(estimateRfDistanceMeters(cueSnrDb, "AIR_ASSET"), 2_400)
                val airCueUuid = deterministicUuidV5("aircue:${cueBadge.facetKey}")
                val airCueThreat = EvaluatedThreat(
                    uuid = airCueUuid,
                    trackUuid = airCueUuid,
                    agency = cueAgency,
                    label = cueAgency.friendlyLabel,
                    posture = PostureColor.YELLOW,
                    overallConfidence = 64,
                    classificationConfidence = 88,
                    spatialConfidence = 40,
                    estimatedDistanceM = wideRadiusM,
                    uncertaintyRadiusM = wideRadiusM,
                    bearingDeg = null,
                    closingVelocityMps = null,
                    recurrenceSummary = "${cue.label.ifBlank { "Airband RF" }} ($freqMhzStr)",
                    evidenceSources = listOf(cueBadge),
                    updatedAtMs = cue.lastSeenMs,
                    lat = refLat,
                    lon = refLon,
                    isApproximatedPosition = false,
                    isPinpointed = false,
                    hardwareIdentifier = "${cue.label.ifBlank { "AIR" }} · $freqMhzStr",
                    capabilities = listOf("Tactical RF"),
                    shouldPersistLedger = false,
                    whatCode = "AIRCRAFT_CUE"
                )
                evaluated[airCueUuid] = airCueThreat
                lastHeardByLocalHardwareAtMs[airCueUuid] = max(
                    lastHeardByLocalHardwareAtMs[airCueUuid] ?: 0L,
                    cue.lastSeenMs
                )
            }
        }

        for ((uuid, threat) in evaluated.entries.toList()) {
            if (threat.derivedCard == null) {
                val withCard = threat.copy(derivedCard = buildFallbackDerivedCard(context, threat))
                evaluated[uuid] = withCard
                if (!withCard.isAircraft && localThreatCache.containsKey(uuid)) {
                    localThreatCache[uuid] = withCard
                }
            }
        }

    }

    /**
     * Unifies remote Hub ThreatObjects and EpochCheckpoints with local hardware entities:
     *  - `0` duplicate `YELLOW` self-echo ghosts when `external_observer_count == 0` (single-observer self-echo).
     *  - `1/sigma^2` Covariance Intersection parallax anchor when `external_observer_count >= 1` (`observer_count >= 2`).
     */
    internal fun reconcileRemoteAndLocalForTest(
        context: Context,
        evaluated: MutableMap<String, EvaluatedThreat>,
        remoteThreats: Map<String, EvaluatedThreat>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        reconcileRemoteAndLocalEntities(context, null, evaluated, remoteThreats, emptyMap(), nowMs)
    }

    internal fun reconcileRemoteAndLocalEntities(
        context: Context,
        userLoc: android.location.Location?,
        evaluated: MutableMap<String, EvaluatedThreat>,
        remoteThreats: Map<String, EvaluatedThreat>,
        remoteMetaByUuid: Map<String, RemoteHubEntityMeta>,
        nowMs: Long
    ) {
        val checkpoints = if (KokohoSignatures.isAuxnetEnabled(context)) {
            KokohoHubClient.cachedCheckpoints()
        } else {
            emptyList()
        }
        if (checkpoints.isNotEmpty() && KokohoGraphBridge.isNativeAvailable) {
            val delta = KokohoGraphBridge.reconcileCheckpoints(checkpoints, emptyList(), nowMs)
            if (delta != null && delta.disconfirmedEntityUuids.isNotEmpty()) {
                evictDisconfirmedUuids(context, delta.disconfirmedEntityUuids)
            }
        }

        fun applyCovarianceIntersection(
            local: EvaluatedThreat,
            peerLat: Double,
            peerLon: Double,
            peerSigmaM: Double,
            mergedPlate: String?,
            mergedPrior: List<String>,
            peerMinUncertM: Int? = null
        ): EvaluatedThreat {
            val lLat = local.lat ?: return local.copy(activePlate = mergedPlate, priorPlates = mergedPrior)
            val lLon = local.lon ?: return local.copy(activePlate = mergedPlate, priorPlates = mergedPrior)
            val sigmaL = local.uncertaintyRadiusM.toDouble().coerceAtLeast(15.0)
            val sigmaP = peerSigmaM.coerceAtLeast(15.0)
            val wL = 1.0 / (sigmaL * sigmaL)
            val wP = 1.0 / (sigmaP * sigmaP)
            val wSum = (wL + wP).coerceAtLeast(1e-9)
            val fusedLat = (lLat * wL + peerLat * wP) / wSum
            val fusedLon = (lLon * wL + peerLon * wP) / wSum
            val fusedSigmaM = sqrt(1.0 / wSum).roundToInt().coerceAtLeast(12)
            val fusedDistM = if (userLoc != null) {
                haversineMeters(userLoc.latitude, userLoc.longitude, fusedLat, fusedLon).roundToInt()
            } else {
                local.estimatedDistanceM
            }
            val fusedSpatConf = max(local.spatialConfidence, (92 - fusedSigmaM * 0.15).roundToInt().coerceIn(58, 96))
            // Never promote Gaussian product of two rings to PINPOINT unless already PINPOINT
            // (protocol GPS / witness / confirmed 2D RF convergence <= 25 m).
            val fusedSpatialRes = if (local.spatialResolution == SpatialResolution.PINPOINT && fusedSigmaM <= 25) {
                SpatialResolution.PINPOINT
            } else {
                SpatialResolution.SHIFTED_AREA
            }
            val fusedMinUncertM = reconcileMinUncertaintyRadiusM(
                prevLat = lLat,
                prevLon = lLon,
                prevUpdatedAtMs = local.updatedAtMs,
                prevMinM = local.minUncertaintyRadiusM,
                prevUncertaintyM = local.uncertaintyRadiusM,
                newLat = fusedLat,
                newLon = fusedLon,
                newUpdatedAtMs = local.updatedAtMs,
                incomingMinM = peerMinUncertM,
                currentUncertaintyM = fusedSigmaM
            )
            val fusedLiveDriftM = if (fusedSpatialRes == SpatialResolution.PINPOINT || local.isWitnessOrConfirmedPin) {
                null
            } else {
                local.liveDriftRadiusM
            }
            return local.copy(
                lat = fusedLat,
                lon = fusedLon,
                uncertaintyRadiusM = fusedSigmaM,
                estimatedDistanceM = fusedDistM,
                spatialConfidence = fusedSpatConf,
                overallConfidence = ((local.classificationConfidence + fusedSpatConf) / 2.0).roundToInt().coerceIn(1, 99),
                isApproximatedPosition = fusedSpatialRes != SpatialResolution.OBSERVER_RING,
                isPinpointed = fusedSpatialRes == SpatialResolution.PINPOINT,
                spatialResolution = fusedSpatialRes,
                activePlate = mergedPlate,
                priorPlates = mergedPrior,
                minUncertaintyRadiusM = fusedMinUncertM,
                liveDriftRadiusM = fusedLiveDriftM
            )
        }

        val reconciledLocalUuids = HashSet<String>()
        for ((remoteUuid, remoteThreat) in remoteThreats) {
            val remoteMeta = remoteMetaByUuid[remoteUuid]
            val rKeys = remoteMeta?.canonicalKeys ?: canonicalUnificationKeys(remoteThreat)
            val remoteRfFreqs = remoteThreat.evidenceSources.mapNotNull { b ->
                if (b.facetKey.startsWith("rf:chan:", ignoreCase = true)) {
                    b.facetKey.removePrefix("rf:chan:").removePrefix("RF:CHAN:").substringBefore(':').toLongOrNull()
                } else null
            }.toSet()

            fun matchesLocalCandidate(local: EvaluatedThreat): Boolean {
                val lKeys = canonicalUnificationKeys(local)
                val withinEncounterWindow = local.updatedAtMs <= 0L ||
                    remoteThreat.updatedAtMs <= 0L ||
                    abs(local.updatedAtMs - remoteThreat.updatedAtMs) <= 15 * 60_000L
                return if (rKeys.isNotEmpty() && lKeys.any { it in rKeys } && (local.isAircraft || remoteThreat.isAircraft || withinEncounterWindow)) {
                    true
                } else if (remoteRfFreqs.isNotEmpty() && isSoloRfChanOnlyBadges(remoteThreat.evidenceSources, remoteThreat.activePlate)) {
                    local.evidenceSources.any { lb ->
                        val lHz = lb.facetKey.removePrefix("rf:chan:").removePrefix("RF:CHAN:").substringBefore(':').toLongOrNull()
                        lHz != null && lHz in remoteRfFreqs
                    } && abs(local.updatedAtMs - remoteThreat.updatedAtMs) <= 10 * 60_000L &&
                        spatiallyCompatible(local.lat, local.lon, remoteThreat.lat, remoteThreat.lon, 2_500.0)
                } else {
                    false
                }
            }

            val localMatch = evaluated[remoteUuid]
                ?: evaluated.values.firstOrNull { matchesLocalCandidate(it) }
                ?: localThreatCache.values.firstOrNull { cached ->
                    !cached.isAircraft &&
                        abs(nowMs - cached.updatedAtMs) <= 15 * 60_000L &&
                        matchesLocalCandidate(cached)
                }?.also { cached ->
                    evaluated.putIfAbsent(cached.uuid, cached)
                }

            if (localMatch == null) {
                evaluated[remoteUuid] = if (remoteThreat.derivedCard == null) {
                    remoteThreat.copy(derivedCard = buildFallbackDerivedCard(context, remoteThreat))
                } else {
                    remoteThreat
                }
                continue
            }

            if (localMatch.isAircraft || remoteThreat.isAircraft) {
                if (remoteUuid != localMatch.uuid) {
                    evaluated.remove(remoteUuid)
                    evaluated.remove(localMatch.uuid)
                    localThreatCache.remove(remoteUuid)
                    localThreatCache.remove(localMatch.uuid)
                }
                val canonUuid = if (remoteThreat.isAircraft && remoteUuid.isNotBlank()) remoteUuid else localMatch.uuid
                reconciledLocalUuids += localMatch.uuid
                reconciledLocalUuids += canonUuid

                fun isGenericAirLabel(lbl: String): Boolean {
                    val t = lbl.trim()
                    if (t.isEmpty()) return true
                    if (t.equals(KokohoAgency.SUSPICIOUS.friendlyLabel, ignoreCase = true) ||
                        t.equals(KokohoAgency.UNKNOWN.friendlyLabel, ignoreCase = true)
                    ) return true
                    return Regex("^(?i)aircraft(\\s*·\\s*~?[0-9a-f]{6})?$").matches(t)
                }

                val localPin = localMatch.isPinpointed && localMatch.lat != null && localMatch.lon != null
                val remotePin = remoteThreat.isPinpointed && remoteThreat.lat != null && remoteThreat.lon != null
                val preferRemoteSpatial = when {
                    remotePin && !localPin -> true
                    localPin && !remotePin -> false
                    remotePin && localPin -> {
                        val ageGapMs = abs(localMatch.updatedAtMs - remoteThreat.updatedAtMs)
                        when {
                            remoteThreat.uncertaintyRadiusM + 5 < localMatch.uncertaintyRadiusM && ageGapMs <= 90_000L -> true
                            localMatch.uncertaintyRadiusM + 5 < remoteThreat.uncertaintyRadiusM && ageGapMs <= 90_000L -> false
                            isGenericAirLabel(localMatch.label) && !isGenericAirLabel(remoteThreat.label) &&
                                remoteThreat.uncertaintyRadiusM <= localMatch.uncertaintyRadiusM + 5 -> true
                            else -> remoteThreat.updatedAtMs > localMatch.updatedAtMs + 10_000L
                        }
                    }
                    else -> remoteThreat.uncertaintyRadiusM < localMatch.uncertaintyRadiusM
                }
                val spatialWinner = if (preferRemoteSpatial) remoteThreat else localMatch
                val spatialSecondary = if (preferRemoteSpatial) localMatch else remoteThreat

                val chosenAgency = when {
                    localMatch.agency != KokohoAgency.SUSPICIOUS && localMatch.agency != KokohoAgency.UNKNOWN -> localMatch.agency
                    remoteThreat.agency != KokohoAgency.SUSPICIOUS && remoteThreat.agency != KokohoAgency.UNKNOWN -> remoteThreat.agency
                    else -> spatialWinner.agency
                }
                val chosenLabel = when {
                    !isGenericAirLabel(remoteThreat.label) && isGenericAirLabel(localMatch.label) -> remoteThreat.label
                    !isGenericAirLabel(localMatch.label) && isGenericAirLabel(remoteThreat.label) -> localMatch.label
                    preferRemoteSpatial && remoteThreat.label.isNotBlank() -> remoteThreat.label
                    localMatch.label.isNotBlank() -> localMatch.label
                    else -> chosenAgency.friendlyLabel
                }
                val chosenSummary = when {
                    !isGenericAirLabel(remoteThreat.recurrenceSummary) && isGenericAirLabel(localMatch.recurrenceSummary) -> remoteThreat.recurrenceSummary
                    preferRemoteSpatial && remoteThreat.recurrenceSummary.isNotBlank() -> remoteThreat.recurrenceSummary
                    localMatch.recurrenceSummary.isNotBlank() -> localMatch.recurrenceSummary
                    else -> remoteThreat.recurrenceSummary
                }

                // Compliment of source diversity: retain distinct multi-source badges across local SDR/feed + Hub gate/registry
                val combinedBadges = ArrayList<EvidenceBadge>(localMatch.evidenceSources.size + remoteThreat.evidenceSources.size)
                val seenBadgeSig = HashSet<String>()
                val orderedSources = if (preferRemoteSpatial) {
                    remoteThreat.evidenceSources + localMatch.evidenceSources
                } else {
                    localMatch.evidenceSources + remoteThreat.evidenceSources
                }
                for (b in orderedSources) {
                    val normFacet = if (b.facetKey.startsWith("adsb:icao:", ignoreCase = true) || b.facetKey.startsWith("ICAO:", ignoreCase = true)) {
                        "adsb:icao:${b.facetKey.substringAfterLast(':').trim().removePrefix("~").uppercase(Locale.US)}"
                    } else {
                        b.facetKey.trim()
                    }
                    val sig = "${b.kind.uppercase(Locale.US)}|${normFacet.lowercase(Locale.US)}|${b.detail.trim().lowercase(Locale.US)}"
                    if (seenBadgeSig.add(sig)) {
                        combinedBadges += b.copy(facetKey = normFacet)
                    }
                }
                val airHex = (localMatch.aircraftHex ?: remoteThreat.aircraftHex)
                    ?.trim()?.removePrefix("~")?.uppercase(Locale.US)?.takeIf { it.length == 6 }
                if (airHex != null) {
                    org.tucsoncommunity.kokoho.online.PoliceAircraft.registerTrailAlias(canonUuid, "adsb:icao:$airHex")
                }
                val mergedCaps = (localMatch.capabilities + remoteThreat.capabilities + listOf("Multi-Source Air Track")).distinct()
                val cleanLat = spatialWinner.lat ?: spatialSecondary.lat
                val cleanLon = spatialWinner.lon ?: spatialSecondary.lon
                val cleanUncertM = min(spatialWinner.uncertaintyRadiusM, spatialSecondary.uncertaintyRadiusM)
                val hasMultiSourceDiversity = (localMatch.evidenceSources.isNotEmpty() && remoteThreat.evidenceSources.isNotEmpty())
                val diversityBoost = if (hasMultiSourceDiversity) 6 else 0
                val fusedClassConf = (max(localMatch.classificationConfidence, remoteThreat.classificationConfidence) + diversityBoost).coerceIn(1, 98)
                val fusedSpatConf = (max(spatialWinner.spatialConfidence, spatialSecondary.spatialConfidence) + (diversityBoost / 2)).coerceIn(1, 98)
                val fusedOverall = ((fusedClassConf + fusedSpatConf) / 2.0).roundToInt().coerceIn(1, 98)
                val userFix = org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix
                val distM = if (cleanLat != null && cleanLon != null && userFix != null) {
                    haversineMeters(userFix.latitude, userFix.longitude, cleanLat, cleanLon).roundToInt()
                } else {
                    min(localMatch.estimatedDistanceM, remoteThreat.estimatedDistanceM)
                }
                val airAlertMaxM = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertDistanceMeters(
                    context,
                    isCircling = localMatch.isCircling || remoteThreat.isCircling
                ).toInt()
                val airRedM = minOf(1_609, (airAlertMaxM / 2).coerceAtLeast(805))
                val fusedPosture = when {
                    !(spatialWinner.isPinpointed || spatialSecondary.isPinpointed) || userFix == null -> PostureColor.YELLOW
                    distM <= airRedM -> PostureColor.RED
                    distM <= airAlertMaxM -> PostureColor.ORANGE
                    else -> PostureColor.YELLOW
                }
                val unifiedAir = spatialWinner.copy(
                    uuid = canonUuid,
                    trackUuid = canonUuid,
                    agency = chosenAgency,
                    label = chosenLabel,
                    posture = fusedPosture,
                    overallConfidence = fusedOverall,
                    classificationConfidence = fusedClassConf,
                    spatialConfidence = fusedSpatConf,
                    estimatedDistanceM = distM,
                    uncertaintyRadiusM = cleanUncertM,
                    closingVelocityMps = spatialWinner.closingVelocityMps ?: spatialSecondary.closingVelocityMps,
                    recurrenceSummary = chosenSummary,
                    evidenceSources = combinedBadges.take(8),
                    updatedAtMs = max(localMatch.updatedAtMs, remoteThreat.updatedAtMs),
                    lat = cleanLat,
                    lon = cleanLon,
                    isApproximatedPosition = spatialWinner.isApproximatedPosition || spatialSecondary.isApproximatedPosition,
                    isPinpointed = spatialWinner.isPinpointed || spatialSecondary.isPinpointed,
                    isAircraft = true,
                    isHelicopter = localMatch.isHelicopter || remoteThreat.isHelicopter,
                    aircraftTrackDeg = spatialWinner.aircraftTrackDeg ?: spatialSecondary.aircraftTrackDeg,
                    aircraftHex = airHex ?: spatialWinner.aircraftHex ?: spatialSecondary.aircraftHex,
                    isCircling = localMatch.isCircling || remoteThreat.isCircling,
                    altitudeFtAgl = spatialWinner.altitudeFtAgl ?: spatialSecondary.altitudeFtAgl,
                    hardwareIdentifier = spatialWinner.hardwareIdentifier ?: spatialSecondary.hardwareIdentifier,
                    sightingCount = max(localMatch.sightingCount, remoteThreat.sightingCount) + (if (hasMultiSourceDiversity) 1 else 0),
                    capabilities = mergedCaps,
                    derivedCard = remoteThreat.derivedCard ?: localMatch.derivedCard,
                    shouldPersistLedger = false,
                    whatCode = spatialWinner.whatCode ?: spatialSecondary.whatCode ?: if (localMatch.isHelicopter || remoteThreat.isHelicopter) "HELICOPTER" else "FIXED_WING",
                    orbitActive = remoteThreat.orbitActive ?: localMatch.orbitActive,
                    orbitCenterLat = remoteThreat.orbitCenterLat ?: localMatch.orbitCenterLat,
                    orbitCenterLon = remoteThreat.orbitCenterLon ?: localMatch.orbitCenterLon,
                    aircraftSpeedMps = spatialWinner.aircraftSpeedMps ?: spatialSecondary.aircraftSpeedMps,
                    isCombGrid = localMatch.isCombGrid || remoteThreat.isCombGrid
                )
                evaluated[canonUuid] = unifiedAir
                continue
            }

            if (remoteUuid != localMatch.uuid) {
                evaluated.remove(remoteUuid)
                localThreatCache.remove(remoteUuid)
                KokohoEntityLedger.remove(context, remoteUuid)
            }
            reconciledLocalUuids += localMatch.uuid

            val cpMatch = checkpoints.firstOrNull { cp ->
                cp.resolvedUuid.equals(remoteUuid, ignoreCase = true) ||
                    cp.resolvedUuid.equals(localMatch.uuid, ignoreCase = true) ||
                    (rKeys.isNotEmpty() && canonicalUnificationKeys(cp.allFacetKeys()).any { it in rKeys })
            }
            val extObs = max(
                remoteMeta?.externalObserverCount ?: 0,
                cpMatch?.resolvedExternalObserverCount ?: 0
            )
            val mergedPlate = localMatch.activePlate ?: cpMatch?.activePlate ?: remoteThreat.activePlate
            val mergedPrior = (localMatch.priorPlates + remoteThreat.priorPlates)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(mergedPlate, ignoreCase = true) }
                .distinct()
            val isDronePair = localMatch.isDrone || remoteThreat.isDrone
            val mergedBadges = if (remoteUuid == localMatch.uuid || isDronePair) {
                (localMatch.evidenceSources + remoteThreat.evidenceSources).distinctBy { it.facetKey.lowercase(Locale.US) }
            } else {
                localMatch.evidenceSources
            }
            val mergedCaps = if (remoteUuid == localMatch.uuid || isDronePair) {
                (localMatch.capabilities + remoteThreat.capabilities).distinct()
            } else {
                localMatch.capabilities
            }
            val mergedLabel = if (isDronePair) {
                listOf(localMatch.label, remoteThreat.label).firstOrNull { lbl ->
                    lbl.isNotBlank() &&
                        !lbl.equals("Drone", ignoreCase = true) &&
                        !lbl.equals("Tactical Drone", ignoreCase = true) &&
                        !lbl.equals(KokohoAgency.DRONE.friendlyLabel, ignoreCase = true)
                } ?: localMatch.label
            } else {
                localMatch.label
            }
            val mergedDerivedCard = localMatch.derivedCard ?: remoteThreat.derivedCard
            val mergedOpLat = localMatch.operatorLat ?: remoteThreat.operatorLat
            val mergedOpLon = localMatch.operatorLon ?: remoteThreat.operatorLon
            val mergedAltFt = localMatch.altitudeFtAgl ?: remoteThreat.altitudeFtAgl
            val cpMinUncertM = cpMatch?.minUncertaintyRadiusM?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
            val incomingPeerMinM = listOfNotNull(remoteThreat.minUncertaintyRadiusM, cpMinUncertM).minOrNull()
            val mergedMinUncertM = reconcileMinUncertaintyRadiusM(
                prevLat = localMatch.lat,
                prevLon = localMatch.lon,
                prevUpdatedAtMs = localMatch.updatedAtMs,
                prevMinM = localMatch.minUncertaintyRadiusM,
                prevUncertaintyM = localMatch.uncertaintyRadiusM,
                newLat = localMatch.lat ?: remoteThreat.lat,
                newLon = localMatch.lon ?: remoteThreat.lon,
                newUpdatedAtMs = max(localMatch.updatedAtMs, remoteThreat.updatedAtMs),
                incomingMinM = incomingPeerMinM,
                currentUncertaintyM = localMatch.uncertaintyRadiusM
            )
            val suppressReconciledDrift = localMatch.isWitnessOrConfirmedPin ||
                remoteThreat.isWitnessOrConfirmedPin ||
                localMatch.isFacilityEntity ||
                remoteThreat.isFacilityEntity ||
                isDronePair ||
                (nowMs - max(localMatch.updatedAtMs, remoteThreat.updatedAtMs)) > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS
            val mergedLiveDriftM = if (suppressReconciledDrift) {
                null
            } else {
                localMatch.liveDriftRadiusM ?: remoteThreat.liveDriftRadiusM
            }
            val baseLocal = if (mergedBadges.size != localMatch.evidenceSources.size ||
                mergedCaps.size != localMatch.capabilities.size ||
                mergedLabel != localMatch.label ||
                mergedDerivedCard != localMatch.derivedCard ||
                mergedOpLat != localMatch.operatorLat ||
                mergedOpLon != localMatch.operatorLon ||
                mergedAltFt != localMatch.altitudeFtAgl ||
                mergedMinUncertM != localMatch.minUncertaintyRadiusM ||
                mergedLiveDriftM != localMatch.liveDriftRadiusM
            ) {
                localMatch.copy(
                    label = mergedLabel,
                    evidenceSources = mergedBadges,
                    capabilities = mergedCaps,
                    derivedCard = mergedDerivedCard,
                    operatorLat = mergedOpLat,
                    operatorLon = mergedOpLon,
                    altitudeFtAgl = mergedAltFt,
                    minUncertaintyRadiusM = mergedMinUncertM,
                    liveDriftRadiusM = mergedLiveDriftM
                )
            } else {
                localMatch
            }

            if (extObs >= 1) {
                val peerLat = cpMatch?.lat ?: remoteMeta?.lat ?: remoteThreat.lat
                val peerLon = cpMatch?.lon ?: remoteMeta?.lon ?: remoteThreat.lon
                val peerSigma = cpMatch?.resolvedSigmaM ?: remoteMeta?.sigmaM ?: remoteThreat.uncertaintyRadiusM.toDouble()
                if (peerLat != null && peerLon != null) {
                    val anchored = applyCovarianceIntersection(
                        baseLocal,
                        peerLat,
                        peerLon,
                        peerSigma,
                        mergedPlate,
                        mergedPrior,
                        peerMinUncertM = incomingPeerMinM
                    )
                    evaluated[baseLocal.uuid] = anchored
                    if (!anchored.isAircraft) {
                        localThreatCache[baseLocal.uuid] = anchored
                    }
                }
            } else if (baseLocal !== localMatch || mergedPlate != baseLocal.activePlate || mergedPrior != baseLocal.priorPlates) {
                val updated = baseLocal.copy(activePlate = mergedPlate, priorPlates = mergedPrior)
                evaluated[baseLocal.uuid] = updated
                if (!updated.isAircraft) {
                    localThreatCache[baseLocal.uuid] = updated
                }
            }
        }

        // Apply any multi-observer checkpoints whose entities were not also in `remoteThreats`
        for (cp in checkpoints) {
            if (cp.resolvedExternalObserverCount < 1 || cp.lat == null || cp.lon == null) continue
            val cpKeys = canonicalUnificationKeys(cp.allFacetKeys())
            val localMatch = evaluated[cp.resolvedUuid]
                ?: evaluated.values.firstOrNull { l -> cpKeys.isNotEmpty() && canonicalUnificationKeys(l).any { it in cpKeys } }
                ?: continue
            if (localMatch.uuid in reconciledLocalUuids) continue
            reconciledLocalUuids += localMatch.uuid
            val mergedPlate = localMatch.activePlate ?: cp.activePlate
            val cpMinUncertM = cp.minUncertaintyRadiusM?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
            val anchored = applyCovarianceIntersection(
                localMatch,
                cp.lat,
                cp.lon,
                cp.resolvedSigmaM,
                mergedPlate,
                localMatch.priorPlates,
                peerMinUncertM = cpMinUncertM
            )
            evaluated[localMatch.uuid] = anchored
            if (!anchored.isAircraft) {
                localThreatCache[localMatch.uuid] = anchored
            }
        }
    }

    internal const val MIN_UNCERTAINTY_RELOCATION_RESET_M: Double = 250.0
    internal const val MIN_UNCERTAINTY_SESSION_GAP_MS: Long = 30 * 60_000L

    /**
     * Preserves the tightest observed precision ring (`minUncertaintyRadiusM`) across updates
     * within the same session and location (`<= 250 m` displacement and `<= 30 min` gap).
     * Resets cleanly to `incomingMinM` when the entity relocates significantly or starts a new
     * session, and always clamps to `<= currentUncertaintyM`.
     */
    internal fun reconcileMinUncertaintyRadiusM(
        prevLat: Double?,
        prevLon: Double?,
        prevUpdatedAtMs: Long,
        prevMinM: Int?,
        prevUncertaintyM: Int?,
        newLat: Double?,
        newLon: Double?,
        newUpdatedAtMs: Long,
        incomingMinM: Int?,
        currentUncertaintyM: Int
    ): Int? {
        val relocated = prevLat != null && prevLon != null && newLat != null && newLon != null &&
            haversineMeters(prevLat, prevLon, newLat, newLon) > MIN_UNCERTAINTY_RELOCATION_RESET_M
        val newSession = prevUpdatedAtMs > 0L && newUpdatedAtMs > 0L &&
            abs(newUpdatedAtMs - prevUpdatedAtMs) > MIN_UNCERTAINTY_SESSION_GAP_MS
        val preservedPrevMin = if (relocated || newSession) {
            null
        } else {
            listOfNotNull(prevMinM?.takeIf { it > 0 }, prevUncertaintyM?.takeIf { it > 0 }).minOrNull()
        }
        val cleanIncomingMin = incomingMinM?.takeIf { it > 0 }
        val best = listOfNotNull(preservedPrevMin, cleanIncomingMin).minOrNull() ?: return null
        return min(best, currentUncertaintyM.coerceAtLeast(1))
    }

}
