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
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.PINPOINT_POINT_RADIUS_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.RawSensorReportCandidate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.RemoteHubEntityMeta
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.seenRemoteIdDroneMacs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MOTOROLA_APX_PORTABLE_REGEX
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.AXON_NON_NET_REGEX
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.KIT_FUSION_WINDOW_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.AttestedSignalRef
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LocalOuiCandidate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.KitEntry
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LocalOuiStageResult
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.snapshotObsCoordsAt
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.sanitizeDroneOperatorSuffix
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isGenericDroneLabel
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.extractUasRidFromFacets
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveDroneRidLabel
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isStandaloneDroneOperator
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.recordAndTriangulate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.spatiallyCompatible
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveRfCoords
import org.tucsoncommunity.kokoho.posture.KokohoSpatialLocalization.estimateBleRssiDistanceMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.estimateRssiDistanceMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isHeadingTowardUser
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.bearingDeg
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.calibratedGraphAdapterSource
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.normalizeWifiSignalDbForAdapter
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveDeviceAdapterSource
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.snapshotUptimeMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.canonicalUnificationKeys
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.updatePeakCpaAnchor
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.upsertAndFuseThreat
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isSoloRfChanOnlyBadges
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isStationary20MinUnattributedWifiGroup

/**
 * Local Wi-Fi/BLE OUI fleet stage, companion tactical kit stage, and synced Hub remote object
 * evaluation stage.
 */
object KokohoLocalOuiStage {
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
    ): LocalOuiStageResult {
        // 2b. Curated Fleet OUI / Tactical candidates (collapse dual-band BSSIDs, weight unit vs factory SSIDs)
        fun snapshotObsCoords(snap: DeviceRegistry.Snapshot): Pair<Double?, Double?> = snapshotObsCoordsAt(snap, userLoc, nowMs)



        val rawOuiCandidates = localDevices.mapNotNull { snap ->
            val rawNormMac = KokohoSignatures.normalizeMac(snap.mac)
            if (snap.remoteId != null ||
                rawNormMac in seenRemoteIdDroneMacs ||
                KokohoSignatures.routerRadioGroupKey(rawNormMac) in seenRemoteIdDroneMacs ||
                KokohoSignatures.isTacticalOrRemoteIdDrone(snap.mac, snap.name, snap.vendor, false)
            ) {
                return@mapNotNull null
            }
            if (KokohoSignatures.isIgnoredInfrastructureOrRetail(snap.mac, snap.name, snap.vendor)) {
                return@mapNotNull null
            }
            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            val groupKey = KokohoSignatures.routerRadioGroupKey(normMac)
            val groupUuid = deterministicUuidV5("hw:mac:$groupKey")
            val isWatchedGroup = KokohoSignatures.isEntityWatched(context, groupUuid)
            val groupSnaps = snapshotsByRouterGroup[groupKey].orEmpty()
            val (snapObsLat, snapObsLon) = snapshotObsCoords(snap)
            val snapAdapter = resolveDeviceAdapterSource(snap, nowMs)
            val snapFreqMhz = snap.advert?.wifi?.frequencyMhz
            val snapHasMeasuredRssi = snap.rssiMeasured && snap.rawRssi > -127
            val snapNormRssi = if (snapHasMeasuredRssi) {
                normalizeWifiSignalDbForAdapter(snap.rawRssi, snapAdapter, snapFreqMhz, normMac, nowMs)
            } else {
                -127
            }
            val snapNormBestRssi = if (snapHasMeasuredRssi && snap.bestRssi > -127) {
                normalizeWifiSignalDbForAdapter(snap.bestRssi, snapAdapter, snapFreqMhz, normMac, nowMs)
            } else {
                snapNormRssi
            }
            val upSince = snap.upSince ?: snap.advert?.wifi?.upSince
            val uptimeMs = if (upSince != null && snap.lastSeen >= upSince) (snap.lastSeen - upSince) else null
            // Suppress traffic cabinets, >16h TSF uptime fixed routers, and Open [ESS] commercial guest VAP groups
            // while still queuing fresh measured hits as passive observations for bulk telemetry batch upload.
            if (!isWatchedGroup && KokohoSignatures.isStationaryOrCommercialRouterGroup(groupSnaps, context)) {
                val passiveLat = snap.place?.lat ?: snapObsLat
                val passiveLon = snap.place?.lon ?: snapObsLon
                if (snapHasMeasuredRssi && abs(nowMs - snap.lastSeen) <= 5_000L && passiveLat != null && passiveLon != null) {
                    localRawObservations += RawSensorReportCandidate(
                        facetKey = "hw:mac:$groupKey",
                        rawLat = passiveLat,
                        rawLon = passiveLon,
                        signalDb = snapNormRssi.toDouble(),
                        modality = "WIFI_PASSIVE_INFRA",
                        additionalFacets = emptyList(),
                        agency = KokohoAgency.UNKNOWN,
                        label = "Suppressed Stationary/Cabinet Router",
                        propClass = "GROUND_DIRECT",
                        uncertaintyRadiusM = estimateRssiDistanceMeters(snapNormRssi).toDouble(),
                        isDerived = false,
                        localSightings = snap.sightings.coerceAtLeast(1),
                        ssidHint = snap.name,
                        isFlagged = false,
                        obsTimestampMs = snap.lastSeen,
                        adapterSource = calibratedGraphAdapterSource(snapAdapter),
                        uptimeMs = uptimeMs
                    )
                }
                return@mapNotNull null
            }
            val learnedMac = KokohoSignatures.lookupMacIntel(context, normMac)
            val hasCorroboratedLearned = learnedMac != null &&
                learnedMac.corroboratedHits >= 3 &&
                learnedMac.distinctDays >= 2 &&
                learnedMac.reputationScore >= 0.88
            // Ensure Tier-B investigative OUIs (00:1E:42 Teltonika, E4:3E:D7 Digi, etc.) never enter rawOuiCandidates
            // unless they have an explicit agency SSID or multi-day corroborated learnedMac.
            if (KokohoSignatures.isTierBInvestigativeOuiOnly(normMac) &&
                !KokohoSignatures.isExplicitAgencyOrTacticalSsid(snap.name, normMac) &&
                !hasCorroboratedLearned
            ) {
                return@mapNotNull null
            }
            val ouiSig = KokohoSignatures.matchOui(normMac, snap.name)
            val bySsid = KokohoSignatures.matchOuiOrSsid(normMac, snap.name, snap.vendor, hasRemoteId = false)
            val isGenericRouter = KokohoSignatures.isGenericUnmarkedFleetRouter(normMac, snap.name)
            val isFacility = KokohoSignatures.isFacilityCandidate(normMac, snap.name) ||
                groupSnaps.any { KokohoSignatures.isFacilityCandidate(it.mac, it.name) }
            // Explicit SSID agency (e.g. TPD, PCSO, PCSD, Sheriff, AZDPS, Fire, CBP_) always takes precedence over generic OUI defaults!
            val matchedPair = if (bySsid != null && !isGenericRouter) {
                val baseLabel = ouiSig?.label ?: bySsid.second
                Triple(bySsid.first, baseLabel, max(ouiSig?.confidence ?: 78, 86))
            } else if (ouiSig != null) {
                Triple(ouiSig.agencyEnum, ouiSig.label, ouiSig.confidence)
            } else if (bySsid != null) {
                val desc = if (!snap.name.isNullOrBlank()) "${bySsid.second} (${snap.name})" else bySsid.second
                Triple(bySsid.first, desc, 78)
            } else if (hasCorroboratedLearned) {
                Triple(
                    learnedMac!!.agencyEnum,
                    learnedMac.label.ifBlank { "${learnedMac.agencyEnum.friendlyLabel} Learned Unit" },
                    (learnedMac.reputationScore * 100).roundToInt().coerceIn(60, 96)
                )
            } else {
                return@mapNotNull null
            }
            var agencyResolved = matchedPair.first
            var conf = matchedPair.third
            // Only allow multi-day corroborated learnedMac to refine a generic DHS/Suspicious router; NEVER overwrite Police/Sheriff/Fire/SAR
            if (hasCorroboratedLearned &&
                isGenericRouter &&
                (agencyResolved.isDhs || agencyResolved == KokohoAgency.SUSPICIOUS) &&
                learnedMac!!.agencyEnum.isDhs
            ) {
                if (learnedMac.agencyEnum.priorityRank < agencyResolved.priorityRank || agencyResolved == KokohoAgency.DHS_INTEROP || agencyResolved == KokohoAgency.SUSPICIOUS) {
                    agencyResolved = learnedMac.agencyEnum
                }
                conf = max(conf, (learnedMac.reputationScore * 100).roundToInt().coerceIn(70, 96))
            }
            val isStaticBaseline = !isFacility && KokohoSignatures.isStaticBaselineRouter(context, normMac, snapObsLat, snapObsLon) && !isWatchedGroup
            if (!isFacility &&
                (agencyResolved == KokohoAgency.SUSPICIOUS || agencyResolved == KokohoAgency.UNKNOWN) &&
                isStationary20MinUnattributedWifiGroup(groupSnaps, localDevices, groupUuid, uptimeMs, isWatchedGroup, hasCorroboratedLearned)
            ) {
                val passiveLat = snap.place?.lat ?: snapObsLat
                val passiveLon = snap.place?.lon ?: snapObsLon
                if (snapHasMeasuredRssi && abs(nowMs - snap.lastSeen) <= 5_000L && passiveLat != null && passiveLon != null) {
                    localRawObservations += RawSensorReportCandidate(
                        facetKey = "hw:mac:$groupKey",
                        rawLat = passiveLat,
                        rawLon = passiveLon,
                        signalDb = snapNormRssi.toDouble(),
                        modality = "WIFI_PASSIVE_INFRA",
                        additionalFacets = emptyList(),
                        agency = KokohoAgency.UNKNOWN,
                        label = "Suppressed Stationary Wi-Fi AP (>=20m)",
                        propClass = "GROUND_DIRECT",
                        uncertaintyRadiusM = estimateRssiDistanceMeters(snapNormRssi).toDouble(),
                        isDerived = false,
                        localSightings = snap.sightings.coerceAtLeast(1),
                        ssidHint = snap.name,
                        isFlagged = false,
                        obsTimestampMs = snap.lastSeen,
                        adapterSource = calibratedGraphAdapterSource(snapAdapter),
                        uptimeMs = uptimeMs
                    )
                }
                evaluated.remove(groupUuid)
                localThreatCache.remove(groupUuid)
                return@mapNotNull null
            }
            val isIgnitionFreshMobile = upSince != null &&
                snap.lastSeen > upSince &&
                (snap.lastSeen - upSince) <= 12L * 3600_000L &&
                !KokohoSignatures.isOpenPublicWifiCapabilities(snap.advert?.wifi?.capabilities)
            val isMobileRouterModel = KokohoSignatures.isMobileVehicleRouterModelSsid(snap.name)
            if (isStaticBaseline) {
                conf = min(conf, 35)
            } else if (KokohoSignatures.isHighValueUnitSsid(snap.name)) {
                conf = min(96, conf + 18)
            } else if (!isGenericRouter || isFacility) {
                // Confidently attested NIC sub-block, facility AP, or explicit agency SSID: never cap down to default-router floor!
                conf = max(conf, matchedPair.third)
            } else if (isIgnitionFreshMobile) {
                // Shift-fresh 802.11 TSF boot epoch (<= 12h) on WPA2/WPA3 fleet router qualifies as Likely mobile unit
                conf = max(min(conf, 68), 66)
            } else if (KokohoSignatures.isLowConfidenceDefaultRouterSsid(snap.name)) {
                conf = min(conf, 54)
            } else if (isGenericRouter && learnedMac == null) {
                // Uncorroborated generic fleet router: stay soft <= 58% YELLOW until corroborated
                conf = min(conf, 58)
            }
            LocalOuiCandidate(
                mac = normMac,
                groupKey = groupKey,
                agency = agencyResolved,
                label = if (!snap.name.isNullOrBlank() && !matchedPair.second.contains(snap.name!!)) {
                    "${matchedPair.second} · ${snap.name}"
                } else {
                    matchedPair.second
                },
                ssid = snap.name,
                confidence = conf,
                // Strictly use live `snapNormRssi` measured at `(obsLat, obsLon)`: NEVER substitute all-time `snapNormBestRssi`,
                // which was recorded at an earlier location and would poison receding path-loss gradients!
                rssi = snapNormRssi,
                sightings = snap.sightings.coerceAtLeast(1),
                rising = snapHasMeasuredRssi && !isFacility && (nowMs - snap.lastSeen <= 15_000L) && snapNormRssi >= snapNormBestRssi - 3 && snap.sightings >= 2 && snapNormRssi >= -74,
                firstSeen = snap.firstSeen,
                lastSeen = snap.lastSeen,
                lat = snap.place?.lat ?: snapObsLat,
                lon = snap.place?.lon ?: snapObsLon,
                obsLat = snapObsLat,
                obsLon = snapObsLon,
                isGenericRouter = isGenericRouter && !isFacility,
                hasCorroboratedLearnedMac = hasCorroboratedLearned,
                broadcastPos = snap.broadcast,
                locatedFit = snap.located,
                adapterSource = snapAdapter,
                uptimeMs = uptimeMs,
                isFacility = isFacility,
                rssiMeasured = snapHasMeasuredRssi
            )
        }

        // Collapse dual-band and sibling VAP BSSIDs (e.g. `00:30:44:74:AD:37` + `00:30:44:74:AD:39` + `06:30:44:74:AD:39`,
        // AND nibble-rollover siblings like `00:30:44:74:AB:AF` + `00:30:44:74:AB:B1` within <=4 MAC offset & <=380 m) into one distinct unit.
        val chassisGroups = mutableListOf<MutableList<LocalOuiCandidate>>()
        for (cand in rawOuiCandidates.sortedBy { it.mac }) {
            val matchGroup = chassisGroups.firstOrNull { grp ->
                grp.any { existing ->
                    val sameKeyOrChassis = existing.groupKey == cand.groupKey ||
                        KokohoSignatures.sameMultiRadioFleetChassis(existing.mac, cand.mac)
                    if (!sameKeyOrChassis) {
                        false
                    } else {
                        val lat1 = existing.obsLat ?: existing.lat
                        val lon1 = existing.obsLon ?: existing.lon
                        val lat2 = cand.obsLat ?: cand.lat
                        val lon2 = cand.obsLon ?: cand.lon
                        lat1 == null || lon1 == null || lat2 == null || lon2 == null ||
                            haversineMeters(lat1, lon1, lat2, lon2) <= 380.0
                    }
                }
            }
            if (matchGroup != null) {
                matchGroup += cand
            } else {
                chassisGroups += mutableListOf(cand)
            }
        }
        val groupedOuis = chassisGroups
            .map { group ->
                val strongest = group.maxBy { it.rssi }
                val latestInGroup = group.maxBy { it.lastSeen }
                // Pair live observation coordinates with the SAME radio's RSSI so receding GPS is never paired with an earlier peak RSSI.
                val obsRadio = if (latestInGroup.obsLat != null && latestInGroup.obsLon != null) latestInGroup else strongest
                val explicitAgencySibling = group.filter { !it.isGenericRouter && !it.ssid.isNullOrBlank() }.maxByOrNull { it.confidence }
                val bestNamed = explicitAgencySibling ?: group.filter { !it.ssid.isNullOrBlank() }.maxByOrNull { it.confidence }
                val primary = bestNamed ?: group.maxBy { it.confidence }
                val canonicalGroupKey = group.minOf { it.groupKey }
                val radiosNote = if (group.size > 1) " [${group.size} radios]" else ""
                val groupAdapter = if (group.any { it.adapterSource == "USB_WIFI" }) "USB_WIFI" else obsRadio.adapterSource
                val groupUptime = group.mapNotNull { it.uptimeMs }.maxOrNull()
                primary.copy(
                    mac = canonicalGroupKey,
                    groupKey = canonicalGroupKey,
                    label = "${primary.label}$radiosNote",
                    confidence = group.maxOf { it.confidence },
                    rssi = obsRadio.rssi,
                    sightings = group.maxOf { it.sightings },
                    rising = group.any { it.rising },
                    firstSeen = group.minOf { it.firstSeen },
                    lastSeen = latestInGroup.lastSeen,
                    lat = strongest.lat ?: primary.lat,
                    lon = strongest.lon ?: primary.lon,
                    obsLat = obsRadio.obsLat ?: obsRadio.lat,
                    obsLon = obsRadio.obsLon ?: obsRadio.lon,
                    isGenericRouter = group.all { it.isGenericRouter },
                    hasCorroboratedLearnedMac = group.any { it.hasCorroboratedLearnedMac },
                    broadcastPos = group.mapNotNull { it.broadcastPos }.maxByOrNull { it.time },
                    locatedFit = group.mapNotNull { it.locatedFit }.minByOrNull { it.radiusM },
                    adapterSource = groupAdapter,
                    uptimeMs = groupUptime,
                    isFacility = group.any { it.isFacility }
                )
            }



        // Pre-scan explicit cataloged RF hits (with true sighting coordinates) to know whether DHS is the attested primary presence at this scene
        val explicitCatalogRfByTime = localRfHits.mapNotNull { rf ->
            KokohoSignatures.matchFrequency(rf.freqHz, snrDb = rf.peakSnrDb)?.takeIf { it.isAlertableDirectOrMobile }?.let { sig ->
                val (rLat, rLon) = resolveRfCoords(rf, userLoc, nowMs)
                AttestedSignalRef(sig.agencyEnum, rf.lastSeen, rLat, rLon)
            }
        }
        val hasConcurrentExplicitDhsRf = explicitCatalogRfByTime.any { it.agency.isDhs && it.agency != KokohoAgency.DHS_INTEROP }

        // Pre-scan local LE citation printer kits (excluding agency-agnostic Axon bodycams/APX accessories, which
        // are used by DHS/CBP/ICE/HSI as well as PD/Sheriff and must NEVER force a router to POLICE)
        val concurrentLeKitTimestamps = localDevices.mapNotNull { snap ->
            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            val bleKind = KokohoSignatures.classifyBleTacticalPayload(snap.advert)
            if (bleKind == null && !KokohoSignatures.isCompanionKitDevice(normMac, snap.name, snap.vendor, snap.advert)) return@mapNotNull null
            if (KokohoSignatures.isRetailZebraClusterMember(normMac, snap.name, localDevices, false)) return@mapNotNull null
            if (KokohoSignatures.isAxonOrAgencyAgnosticAccessory(normMac, snap.name, snap.vendor, snap.advert)) return@mapNotNull null
            val nameUp = (snap.name ?: "").uppercase()
            val explicitSheriff = nameUp.contains("SHERIFF") || nameUp.contains("PCSO") || nameUp.contains("PCSD")
            val (sLat, sLon) = snapshotObsCoords(snap)
            val localDhsScene = explicitCatalogRfByTime.any {
                it.agency.isDhs && it.agency != KokohoAgency.DHS_INTEROP &&
                    abs(it.ts - snap.lastSeen) <= 5 * 60_000L &&
                    spatiallyCompatible(sLat, sLon, it.lat, it.lon, 500.0)
            }
            if (!explicitSheriff && localDhsScene) return@mapNotNull null
            val kitAgency = if (explicitSheriff) KokohoAgency.SHERIFF else KokohoAgency.POLICE
            AttestedSignalRef(kitAgency, snap.lastSeen, sLat, sLon)
        }
        val concurrentLeRfSignals = localRfHits.mapNotNull { rf ->
            val isP25Verified = rf.p25 || rf.p25Nac != null
            if (!isP25Verified && abs(rf.freqHz - 171_250_000L) <= 12_500L) return@mapNotNull null
            val nacHex = rf.p25Nac?.let { "%03X".format(Locale.US, it) }
            val explicitSig = KokohoSignatures.matchFrequency(rf.freqHz, nacHex = nacHex, snrDb = rf.peakSnrDb)
                ?.takeIf { isP25Verified || rf.freqHz !in 799_000_000L..814_000_000L || it.nac != null }
            val rfSig = explicitSig
                ?: if (!hasConcurrentExplicitDhsRf && isP25Verified) {
                    KokohoSignatures.matchPublicSafetyMobileUplink(rf.freqHz, rf.peakSnrDb, enabled)
                } else {
                    null
                }
                ?: return@mapNotNull null
            if (rfSig.agencyEnum == KokohoAgency.POLICE || rfSig.agencyEnum == KokohoAgency.SHERIFF) {
                val (rLat, rLon) = resolveRfCoords(rf, userLoc, nowMs)
                AttestedSignalRef(rfSig.agencyEnum, rf.lastSeen, rLat, rLon)
            } else {
                null
            }
        }
        val concurrentLeAll = concurrentLeKitTimestamps + concurrentLeRfSignals

        // 2c. Emit individuated OUI units and fuse bidirectionally with Hub ThreatObjects
        val ouiThreatUuids = mutableListOf<String>()
        val ouiLatestObsCoords = mutableMapOf<String, Pair<Double, Double>>()
        val emittedOuiGroupKeys = mutableSetOf<String>()
        for (ouiRaw in groupedOuis) {
            var oui = ouiRaw
            var corroboratedByLe = false
            var isSuspiciousUnknownRouter = false
            if (!oui.isFacility && oui.isGenericRouter && (
                oui.agency.isDhs ||
                    oui.agency == KokohoAgency.DHS_INTEROP ||
                    oui.agency == KokohoAgency.SUSPICIOUS ||
                    oui.agency == KokohoAgency.UNKNOWN
                )
            ) {
                val matchedLe = concurrentLeAll.filter { ref ->
                    abs(oui.lastSeen - ref.ts) <= COLOCATION_WINDOW_MS &&
                        spatiallyCompatible(oui.obsLat ?: oui.lat, oui.obsLon ?: oui.lon, ref.lat, ref.lon, COLOCATION_MAX_DIST_M)
                }
                if (matchedLe.isNotEmpty()) {
                    val targetLeAgency = when {
                        matchedLe.any { it.agency == KokohoAgency.SHERIFF } &&
                            KokohoAgency.SHERIFF in enabled &&
                            KokohoAgency.POLICE !in enabled -> KokohoAgency.SHERIFF
                        matchedLe.any { it.agency == KokohoAgency.POLICE } -> KokohoAgency.POLICE
                        KokohoAgency.POLICE in enabled -> KokohoAgency.POLICE
                        KokohoAgency.SHERIFF in enabled -> KokohoAgency.SHERIFF
                        else -> KokohoAgency.POLICE
                    }
                    oui = oui.copy(
                        agency = targetLeAgency,
                        label = "${targetLeAgency.friendlyLabel} (Fleet LE Kit · ${oui.mac})",
                        confidence = max(oui.confidence, 84)
                    )
                    corroboratedByLe = true
                } else if (!oui.hasCorroboratedLearnedMac) {
                    val ssidSuffix = oui.ssid?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    oui = oui.copy(
                        agency = KokohoAgency.SUSPICIOUS,
                        label = "Suspicious Unknown Vehicle$ssidSuffix",
                        confidence = min(oui.confidence, 58)
                    )
                    isSuspiciousUnknownRouter = true
                }
            }
            val suspiciousAllowed = oui.agency == KokohoAgency.SUSPICIOUS && (
                KokohoAgency.SUSPICIOUS in enabled ||
                    enabled.any { it.isDhs || it == KokohoAgency.FEDERAL }
                )
            if (oui.agency !in enabled && !suspiciousAllowed) continue
            emittedOuiGroupKeys += oui.groupKey
            val facetKey = "hw:mac:${oui.mac}"
            val uuid = deterministicUuidV5(facetKey)

            val rawEstDistM = estimateRssiDistanceMeters(oui.rssi)
            val obsLat = oui.obsLat ?: oui.lat
            val obsLon = oui.obsLon ?: oui.lon
            val rawTri = recordAndTriangulate(
                uuid = uuid,
                gpsLat = obsLat,
                gpsLon = obsLon,
                signalDb = oui.rssi,
                estDistanceM = rawEstDistM,
                nowMs = oui.lastSeen,
                decayMs = triDecayMs,
                userLat = userLoc?.latitude,
                userLon = userLoc?.longitude,
                evalNowMs = nowMs
            )
            updatePeakCpaAnchor(facetKey, obsLat, obsLon, oui.rssi, rawEstDistM, oui.lastSeen)
            updatePeakCpaAnchor(uuid, obsLat, obsLon, oui.rssi, rawEstDistM, oui.lastSeen)
            val tri = when {
                oui.broadcastPos != null -> {
                    val bDist = if (userLoc != null) {
                        haversineMeters(userLoc.latitude, userLoc.longitude, oui.broadcastPos.lat, oui.broadcastPos.lon).roundToInt().coerceAtLeast(10)
                    } else rawTri.estimatedDistanceM
                    rawTri.copy(
                        centerLat = oui.broadcastPos.lat,
                        centerLon = oui.broadcastPos.lon,
                        estimatedDistanceM = bDist,
                        uncertaintyRadiusM = 15,
                        spatialConfidence = 96,
                        isApproximatedPosition = true,
                        isPinpointed = true
                    )
                }
                else -> rawTri
            }

            val isLiveSighting = nowMs - oui.lastSeen <= 15_000L
            val posture = when {
                oui.confidence <= 58 && !corroboratedByLe -> PostureColor.YELLOW
                tri.estimatedDistanceM <= 60 || (isLiveSighting && tri.estimatedDistanceM <= 120 && oui.rssi >= -65) -> PostureColor.RED
                (isLiveSighting && oui.rising && tri.estimatedDistanceM <= 250) || (isLiveSighting && tri.isClosing && tri.estimatedDistanceM <= 300) -> PostureColor.ORANGE
                else -> PostureColor.YELLOW
            }

            val classConf = oui.confidence
            val spatConf = tri.spatialConfidence
            val combinedConf = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99)
            val badge = EvidenceBadge(
                kind = "WIFI_BLE_OUI",
                facetKey = facetKey,
                detail = "${oui.label} (${oui.mac} · ${oui.rssi} dBm)",
                weight = if (oui.confidence <= 40) 0.35 else 0.75,
                lastSeenMs = oui.lastSeen
            )

            val threat = EvaluatedThreat(
                uuid = uuid,
                trackUuid = uuid,
                agency = oui.agency,
                label = when {
                    oui.isFacility -> "${KokohoSignatures.tacticalAgencyShortLabel(oui.agency)} Facility"
                    isSuspiciousUnknownRouter -> "Suspicious Unknown Vehicle"
                    else -> oui.agency.friendlyLabel
                },
                posture = posture,
                overallConfidence = combinedConf,
                classificationConfidence = classConf,
                spatialConfidence = spatConf,
                estimatedDistanceM = tri.estimatedDistanceM,
                uncertaintyRadiusM = tri.uncertaintyRadiusM,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = oui.label,
                evidenceSources = listOf(badge),
                updatedAtMs = oui.lastSeen,
                lat = tri.centerLat,
                lon = tri.centerLon,
                isApproximatedPosition = tri.isApproximatedPosition,
                isPinpointed = tri.isPinpointed,
                hardwareIdentifier = oui.mac,
                sightingCount = max(oui.sightings, tri.sampleCount),
                shouldPersistLedger = !isSuspiciousUnknownRouter,
                whatCode = if (oui.isFacility) "FACILITY" else "EQUIPPED_VEHICLE"
            )
            if (mintLegacyLocalEntities) {
                upsertAndFuseThreat(evaluated, threat)
                if (!oui.isFacility) {
                    ouiThreatUuids += uuid
                }
            }
            if (!oui.isFacility) {
                val rawInstRssi = localDevices
                    .filter { KokohoSignatures.routerRadioGroupKey(it.mac) == oui.groupKey && abs(it.lastSeen - oui.lastSeen) <= 2_000L }
                    .maxOfOrNull {
                        normalizeWifiSignalDbForAdapter(
                            rawRssiDbm = it.advert?.rssi ?: it.rssi,
                            adapterSource = resolveDeviceAdapterSource(it, nowMs),
                            freqMhz = it.advert?.wifi?.frequencyMhz,
                            mac = KokohoSignatures.normalizeMac(it.mac),
                            nowMs = nowMs
                        )
                    }
                    ?: oui.rssi
                CoMovingTpmsTracker.recordEmitterSample(
                    emitterKey = uuid,
                    timestampMs = oui.lastSeen,
                    signalDb = rawInstRssi.toDouble(),
                    obsLat = obsLat,
                    obsLon = obsLon
                )
                for (gs in localDevices) {
                    val gsNorm = KokohoSignatures.normalizeMac(gs.mac)
                    if (gsNorm != oui.mac && KokohoSignatures.routerRadioGroupKey(gsNorm) == oui.groupKey) {
                        CoMovingTpmsTracker.recordEmitterSample(
                            emitterKey = deterministicUuidV5("hw:mac:$gsNorm"),
                            timestampMs = oui.lastSeen,
                            signalDb = rawInstRssi.toDouble(),
                            obsLat = obsLat,
                            obsLon = obsLon
                        )
                    }
                }
            }
            if (obsLat != null && obsLon != null) {
                ouiLatestObsCoords[uuid] = obsLat to obsLon
            }

            // Stream genuine RAW local sensor position & RSSI (strictly anchored to the sighting's own GPS, never moving userLoc!):
            // Recognized facility APs (e.g., HSI - Arizona - Staff, DHS-WiFi, 7400 N Oracle) upload to Hub
            // `emitter_solver_obs` so multi-pass laps refine SUSPECTED facilities and quietly reinforce CONFIRMED ones,
            // while local Monitor/vehicle alerts remain suppressed by KokohoSnapshotPublisher.
            val staticUnconfirmed = !oui.isFacility && KokohoSignatures.isStaticBaselineRouter(context, oui.mac, obsLat, obsLon) && oui.confidence <= 40
            val isFacilityUpload = oui.isFacility && (!oui.ssid.isNullOrBlank() || oui.confidence >= 60)
            val isFlaggedOui = isFacilityUpload || (!oui.isFacility && !staticUnconfirmed && (
                oui.confidence >= 70 ||
                    corroboratedByLe ||
                    !oui.isGenericRouter ||
                    (tri.isApproximatedPosition && tri.sampleCount >= 2)
                ))
            if (oui.rssiMeasured && abs(nowMs - oui.lastSeen) <= 5_000L && obsLat != null && obsLon != null) {
                localRawObservations += RawSensorReportCandidate(
                    facetKey = facetKey,
                    rawLat = obsLat,
                    rawLon = obsLon,
                    signalDb = oui.rssi.toDouble(),
                    modality = "WIFI_BLE_OUI",
                    additionalFacets = emptyList(),
                    agency = oui.agency,
                    label = if (oui.isFacility) "${KokohoSignatures.tacticalAgencyShortLabel(oui.agency)} Facility" else oui.agency.friendlyLabel,
                    propClass = "GROUND_DIRECT",
                    uncertaintyRadiusM = rawEstDistM.toDouble(),
                    isDerived = false,
                    localSightings = max(oui.sightings, tri.sampleCount),
                    ssidHint = oui.ssid,
                    isFlagged = isFlaggedOui,
                    obsTimestampMs = oui.lastSeen,
                    adapterSource = calibratedGraphAdapterSource(oui.adapterSource),
                    uptimeMs = oui.uptimeMs
                )
            }
        }

        // 2c-bis. Non-alerting Tier B investigative MAC candidates (`investigative_watchlists.mac_prefixes`):
        // Never emit Monitor/Map alerts on their own; feed CoMovingTpmsTracker and queue as TIER_B observations.
        for (snap in localDevices) {
            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            val groupKey = KokohoSignatures.routerRadioGroupKey(normMac)
            if (snap.remoteId != null ||
                normMac in seenRemoteIdDroneMacs ||
                groupKey in seenRemoteIdDroneMacs ||
                KokohoSignatures.isTacticalOrRemoteIdDrone(snap.mac, snap.name, snap.vendor, false)
            ) continue
            if (groupKey in emittedOuiGroupKeys) continue
            if (!KokohoSignatures.isTierBInvestigativeCandidate(context, normMac, snap.name, snap.vendor, snap.advert)) continue
            val facetKey = "hw:mac:$groupKey"
            val tierBUuid = deterministicUuidV5(facetKey)
            val (sLat, sLon) = snapshotObsCoords(snap)
            val tierBAdapter = resolveDeviceAdapterSource(snap, nowMs)
            val tierBHasMeasuredRssi = snap.rssiMeasured && snap.rssi > -127
            val tierBNormRssi = if (tierBHasMeasuredRssi) {
                normalizeWifiSignalDbForAdapter(
                    rawRssiDbm = snap.rssi,
                    adapterSource = tierBAdapter,
                    freqMhz = snap.advert?.wifi?.frequencyMhz,
                    mac = normMac,
                    nowMs = nowMs
                )
            } else {
                -127
            }
            if (tierBHasMeasuredRssi) {
                CoMovingTpmsTracker.recordEmitterSample(
                    emitterKey = tierBUuid,
                    timestampMs = snap.lastSeen,
                    signalDb = tierBNormRssi.toDouble(),
                    obsLat = sLat,
                    obsLon = sLon
                )
            }
            if (tierBHasMeasuredRssi && abs(nowMs - snap.lastSeen) <= 5_000L && sLat != null && sLon != null) {
                val invPrefix = KokohoSignatures.matchInvestigativeMac(context, normMac, snap.name)
                localRawObservations += RawSensorReportCandidate(
                    facetKey = facetKey,
                    rawLat = sLat,
                    rawLon = sLon,
                    signalDb = tierBNormRssi.toDouble(),
                    modality = "WIFI_BLE_TIER_B",
                    additionalFacets = emptyList(),
                    agency = KokohoAgency.UNKNOWN,
                    label = invPrefix?.vendor ?: "Investigative Candidate",
                    propClass = "GROUND_DIRECT",
                    uncertaintyRadiusM = estimateRssiDistanceMeters(tierBNormRssi).toDouble(),
                    isDerived = false,
                    localSightings = snap.sightings.coerceAtLeast(1),
                    ssidHint = snap.name,
                    isFlagged = false,
                    obsTimestampMs = snap.lastSeen,
                    tier = KokohoSignatures.WatchlistTier.TIER_B,
                    adapterSource = calibratedGraphAdapterSource(tierBAdapter),
                    uptimeMs = snapshotUptimeMs(snap)
                )
            }
        }


        return LocalOuiStageResult(
            groupedOuis = groupedOuis,
            ouiThreatUuids = ouiThreatUuids,
            emittedOuiGroupKeys = emittedOuiGroupKeys,
            explicitCatalogRfByTime = explicitCatalogRfByTime
        )
    }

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
    ): Boolean {
        // 2d. Deterministic Companion Kit Evaluation (`hw:kit:bwc:*`, `hw:kit:printer:*`, `hw:kit:radio:*`):
        //     - Suppresses fixed `[ESS]` room/WPA-TKIP/long-uptime infrastructure APs (e.g. "101" room APs).
        //     - Matches raw BLE Company IDs (`0x034D` Axon/TASER, `0x04EC` Motorola, `0x01F1` Zebra) & 16-bit Service UUIDs.
        //     - Strict deterministic entity correlation: merges into a router entity ONLY on exact MAC, exact non-generic SSID,
        //       or matching adjusted 802.11 TSF boot epoch (`|ΔupSince| <= 2000ms`): never speculative spatial assumptions!
        fun snapshotObsCoords(snap: DeviceRegistry.Snapshot): Pair<Double?, Double?> = snapshotObsCoordsAt(snap, userLoc, nowMs)
        val kitEntries = mutableListOf<KitEntry>()
        for (snap in localDevices) {
            if (KokohoSignatures.isFixedRoomOrBuildingWifiAp(snap)) continue
            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            if (KokohoSignatures.isAxonNetworksConsumerRouter(normMac, snap.name, snap.vendor)) continue
            val kitUpSince = snap.upSince ?: snap.advert?.wifi?.upSince
            val kitUptimeMs = kitUpSince?.takeIf { snap.lastSeen > it }?.let { snap.lastSeen - it }
            if (KokohoSignatures.isHiddenWifiAxonOuiInfra(normMac, snap.source, snap.name, snap.advert, snap.sources, uptimeMs = kitUptimeMs)) continue
            val bleKind = KokohoSignatures.classifyBleTacticalPayload(snap.advert)
            if (bleKind == null && !KokohoSignatures.isCompanionKitDevice(normMac, snap.name, snap.vendor, snap.advert)) continue
            val (kCheckLat, kCheckLon) = snapshotObsCoords(snap)
            val hasNearbyRouter = groupedOuis.any { oui ->
                !oui.isFacility && spatiallyCompatible(kCheckLat, kCheckLon, oui.obsLat ?: oui.lat, oui.obsLon ?: oui.lon, 60.0)
            }
            if (KokohoSignatures.isRetailZebraClusterMember(normMac, snap.name, localDevices, hasNearbyRouter)) continue
            val snapAdapter = resolveDeviceAdapterSource(snap, nowMs)
            val snapNormRssi = normalizeWifiSignalDbForAdapter(
                rawRssiDbm = snap.rssi,
                adapterSource = snapAdapter,
                freqMhz = snap.advert?.wifi?.frequencyMhz,
                mac = normMac,
                nowMs = nowMs
            )
            val isPrinter = bleKind == KokohoSignatures.BleTacticalKind.ZEBRA_PRINTER ||
                KokohoSignatures.isZebraCitationPrinter(normMac, snap.name, snap.vendor)
            val isRandomStaticBle = snap.advert?.isBle == true && KokohoSignatures.isRandomStaticBleMac(normMac)
            val looksLikeMotorolaRadio = bleKind == KokohoSignatures.BleTacticalKind.MOTOROLA_RADIO ||
                (!isPrinter && MOTOROLA_APX_PORTABLE_REGEX.containsMatchIn("${snap.name.orEmpty()} ${snap.vendor.orEmpty()}"))
            if (isRandomStaticBle && looksLikeMotorolaRadio) continue
            val isPortableRadio = !isRandomStaticBle && looksLikeMotorolaRadio
            val isPatrolMdt = !isPrinter && !isPortableRadio &&
                KokohoSignatures.isPatrolMdtDevice(normMac, snap.name, snap.vendor)
            val isBodycam = !isPrinter && !isPortableRadio && !isPatrolMdt && (
                bleKind == KokohoSignatures.BleTacticalKind.AXON_BODYCAM ||
                    normMac.startsWith("00:25:DF") ||
                    normMac.startsWith("D8:1F:65") ||
                    normMac.startsWith("D8:96:E0") ||
                    normMac.startsWith("FC:01:9E") ||
                    normMac.startsWith("00:1D:96") ||
                    normMac.startsWith("00:23:BD") ||
                    normMac.startsWith("48:46:8D") ||
                    normMac.startsWith("00:09:BC") ||
                    normMac.startsWith("00:16:ED") ||
                    (snap.name ?: "").contains("BWC", ignoreCase = true) ||
                    (snap.name ?: "").contains("BodyWorn", ignoreCase = true) ||
                    AXON_NON_NET_REGEX.containsMatchIn("${snap.name.orEmpty()} ${snap.vendor.orEmpty()}")
                )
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
            val defaultName = bleKind?.defaultSummary ?: capLabel
            val (kLat, kLon) = snapshotObsCoords(snap)
            val badge = EvidenceBadge(
                kind = kindTag,
                facetKey = "$facetPrefix:$normMac",
                detail = "${snap.name ?: snap.vendor ?: defaultName} ($normMac · $snapNormRssi dBm)",
                weight = 0.76,
                lastSeenMs = snap.lastSeen
            )
            kitEntries += KitEntry(
                capLabel = capLabel,
                isBodycam = isBodycam,
                isPrinter = isPrinter,
                facetPrefix = facetPrefix,
                badge = badge,
                lastSeen = snap.lastSeen,
                normMac = normMac,
                obsLat = kLat,
                obsLon = kLon,
                snap = snap
            )
        }
        if (kitEntries.isNotEmpty()) {
            val attachedKitMacs = mutableSetOf<String>()
            val kitsByVehicleUuid = linkedMapOf<String, MutableList<KitEntry>>()
            for (entry in kitEntries) {
                val entryMac = entry.normMac
                val entryGroup = entryMac?.let { KokohoSignatures.routerRadioGroupKey(it) }
                val entrySsid = entry.snap?.name?.trim()?.takeIf { it.isNotEmpty() && !KokohoSignatures.isLowConfidenceDefaultRouterSsid(it) }
                val entryUpSince = entry.snap?.upSince ?: entry.snap?.advert?.wifi?.upSince
                val isBleCompanion = entry.snap?.source == org.tucsoncommunity.kokoho.detect.Advert.Source.BLE
                val deterministicAnchor = ouiThreatUuids
                    .mapNotNull { evaluated[it] }
                    .filterNot { it.whatCode.equals("FACILITY", ignoreCase = true) }
                    .firstOrNull { anchor ->
                        val anchorMac = anchor.hardwareIdentifier
                        val anchorGroup = anchorMac?.let { KokohoSignatures.routerRadioGroupKey(it) }
                        val sameHardwareGroup = entryGroup != null && anchorGroup != null && entryGroup == anchorGroup
                        val sameExplicitSsid = entrySsid != null && anchor.recurrenceSummary.contains(entrySsid, ignoreCase = true)
                        val anchorUpSince = anchorGroup?.let { gk ->
                            snapshotsByRouterGroup[gk]?.mapNotNull { it.upSince ?: it.advert?.wifi?.upSince }?.firstOrNull()
                        }
                        val sameAdjustedBootEpoch = entryUpSince != null && anchorUpSince != null && abs(entryUpSince - anchorUpSince) <= 2_000L &&
                            spatiallyCompatible(entry.obsLat, entry.obsLon, anchor.lat, anchor.lon, 35.0)
                        sameHardwareGroup || sameExplicitSsid || sameAdjustedBootEpoch
                    }
                    ?: if (isBleCompanion) {
                        // BLE tactical kits (Axon BWC, Zebra printer, Motorola APX) have no 802.11 TSF field;
                        // attach ONLY when a single unambiguous vehicle router is heard simultaneously (`<= 10s`) at the same spot (`<= 45m` raw obs or `<= 110m` co-moving centroid).
                        val nearbyVehicles = ouiThreatUuids.mapNotNull { evaluated[it] }
                            .filterNot { it.whatCode.equals("FACILITY", ignoreCase = true) }
                            .filter { anchor ->
                                val anchorGroup = anchor.hardwareIdentifier?.let { KokohoSignatures.routerRadioGroupKey(it) }
                                val anchorSnap = anchorGroup?.let { snapshotsByRouterGroup[it]?.firstOrNull() }
                                val (anchorObsLat, anchorObsLon) = if (anchorSnap != null) snapshotObsCoords(anchorSnap) else (anchor.lat to anchor.lon)
                                abs(entry.lastSeen - anchor.updatedAtMs) <= 10_000L && (
                                    spatiallyCompatible(entry.obsLat, entry.obsLon, anchorObsLat, anchorObsLon, 45.0) ||
                                        spatiallyCompatible(entry.obsLat, entry.obsLon, anchor.lat, anchor.lon, 110.0)
                                    )
                            }
                        nearbyVehicles.singleOrNull()
                    } else null
                if (deterministicAnchor != null) {
                    kitsByVehicleUuid.getOrPut(deterministicAnchor.uuid) { mutableListOf() }.add(entry)
                }
            }
            for ((vehUuid, concurrentKits) in kitsByVehicleUuid) {
                val anchorUnit = evaluated[vehUuid] ?: continue
                val merged = (anchorUnit.evidenceSources + concurrentKits.map { it.badge }).distinctBy { it.facetKey }
                val newCaps = (anchorUnit.capabilities + concurrentKits.map { it.capLabel }).distinct()
                val bumpedClass = min(98, max(anchorUnit.classificationConfidence + 10, 88))
                val updated = anchorUnit.copy(
                    classificationConfidence = bumpedClass,
                    overallConfidence = ((bumpedClass + anchorUnit.spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99),
                    evidenceSources = merged,
                    capabilities = newCaps
                )
                evaluated[anchorUnit.uuid] = updated
                localThreatCache[anchorUnit.uuid] = updated
                for (kit in concurrentKits) {
                    val kMac = kit.normMac ?: continue
                    attachedKitMacs += kMac
                    val staleKitUuid = deterministicUuidV5("${kit.facetPrefix}:$kMac")
                    if (staleKitUuid != anchorUnit.uuid) {
                        evaluated.remove(staleKitUuid)
                        localThreatCache.remove(staleKitUuid)
                        KokohoEntityLedger.remove(context, staleKitUuid)
                    }
                }
                anchorUnit.hardwareIdentifier?.let { macId ->
                    val anchorFacet = "hw:mac:$macId"
                    for (idx in localRawObservations.indices) {
                        if (localRawObservations[idx].facetKey == anchorFacet && !localRawObservations[idx].isFlagged) {
                            localRawObservations[idx] = localRawObservations[idx].copy(isFlagged = true)
                        }
                    }
                    if (updated.agency != KokohoAgency.SUSPICIOUS && updated.agency != KokohoAgency.UNKNOWN) {
                        KokohoSignatures.recordLocalMacCorroboration(
                            context = context,
                            mac = macId,
                            agency = updated.agency,
                            label = updated.recurrenceSummary,
                            isCorroborated = true,
                            capabilities = newCaps,
                            nowMs = nowMs
                        )
                    }
                }
            }

            fun resolvePrimaryAgencyPresence(refTsMs: Long, refLat: Double?, refLon: Double?): KokohoAgency? {
                val weights = mutableMapOf<KokohoAgency, Double>()
                for (t in evaluated.values) {
                    if (t.isAircraft || t.isDrone || t.agency == KokohoAgency.DRONE || t.agency == KokohoAgency.SUSPICIOUS || t.agency == KokohoAgency.UNKNOWN) continue
                    if (abs(t.updatedAtMs - refTsMs) > 5 * 60_000L) continue
                    if (!spatiallyCompatible(refLat, refLon, t.lat, t.lon, 500.0)) continue
                    val w = if (t.agency == KokohoAgency.DHS_INTEROP) 0.35 else (t.overallConfidence / 100.0).coerceIn(0.4, 1.0)
                    weights[t.agency] = (weights[t.agency] ?: 0.0) + w
                }
                for (ref in explicitCatalogRfByTime) {
                    if (abs(ref.ts - refTsMs) <= 5 * 60_000L && spatiallyCompatible(refLat, refLon, ref.lat, ref.lon, 500.0)) {
                        val w = if (ref.agency == KokohoAgency.DHS_INTEROP) 0.35 else 0.85
                        weights[ref.agency] = (weights[ref.agency] ?: 0.0) + w
                    }
                }
                val specific = weights.filterKeys { it != KokohoAgency.DHS_INTEROP }
                if (specific.isNotEmpty()) {
                    return specific.entries
                        .sortedWith(compareByDescending<Map.Entry<KokohoAgency, Double>> { it.value }.thenBy { it.key.priorityRank })
                        .first()
                        .key
                }
                return if (KokohoAgency.DHS_INTEROP in weights) KokohoAgency.DHS_INTEROP else null
            }

            // Emit standalone officer kits (`hw:kit:*` is 1:1 per bodycam; two bodycams NEVER merge into one entity!)
            val standaloneBodycamUuids = mutableListOf<String>()
            val unattachedKits = kitEntries.filter { entry ->
                val kitMac = entry.normMac ?: return@filter false
                val kitGroup = KokohoSignatures.routerRadioGroupKey(kitMac)
                kitMac !in attachedKitMacs && kitGroup !in emittedOuiGroupKeys
            }.sortedByDescending { it.isBodycam }

            for (entry in unattachedKits) {
                val kitMac = entry.normMac ?: continue
                val kitSnap = entry.snap ?: continue
                if (entry.isPrinter) {
                    val cleanNameUp = (kitSnap.name ?: "").uppercase()
                    val hasExplicitAgencyName = cleanNameUp.contains("SHERIFF") || cleanNameUp.contains("PCSO") ||
                        cleanNameUp.contains("PCSD") || cleanNameUp.contains("TPD") || cleanNameUp.contains("POLICE")
                    // Desktop/retail Zebra printers (e.g. ZD421) and standalone unattached printers without
                    // a co-located patrol router or explicit agency naming must NOT bypass graph suppression.
                    if (KokohoSignatures.isDesktopOrRetailZebraPrinter(kitSnap.name, kitSnap.vendor) || !hasExplicitAgencyName) {
                        continue
                    }
                }
                val kitAdapter = resolveDeviceAdapterSource(kitSnap, nowMs)
                val kitHasMeasuredRssi = kitSnap.rssiMeasured && kitSnap.rssi > -127
                val kitNormRssi = if (kitHasMeasuredRssi) {
                    normalizeWifiSignalDbForAdapter(
                        rawRssiDbm = kitSnap.rssi,
                        adapterSource = kitAdapter,
                        freqMhz = kitSnap.advert?.wifi?.frequencyMhz,
                        mac = kitMac,
                        nowMs = nowMs
                    )
                } else {
                    -127
                }
                val isBleBodycam = entry.isBodycam &&
                    (kitSnap.advert?.isBle == true || kitSnap.source == org.tucsoncommunity.kokoho.detect.Advert.Source.BLE)
                val nameUp = (kitSnap.name ?: "").uppercase()
                val isAgnostic = KokohoSignatures.isAxonOrAgencyAgnosticAccessory(kitMac, kitSnap.name, kitSnap.vendor, kitSnap.advert)
                val primaryPresence = resolvePrimaryAgencyPresence(kitSnap.lastSeen, entry.obsLat, entry.obsLon)
                val kitAgency = when {
                    nameUp.contains("SHERIFF") || nameUp.contains("PCSO") || nameUp.contains("PCSD") -> KokohoAgency.SHERIFF
                    nameUp.contains("TPD") || nameUp.contains("POLICE") -> KokohoAgency.POLICE
                    primaryPresence != null && primaryPresence != KokohoAgency.DHS_INTEROP && primaryPresence in enabled -> primaryPresence
                    entry.facetPrefix == "hw:kit:mdt" && KokohoAgency.POLICE in enabled -> KokohoAgency.POLICE
                    entry.facetPrefix == "hw:kit:mdt" && KokohoAgency.SHERIFF in enabled -> KokohoAgency.SHERIFF
                    isAgnostic -> KokohoAgency.SUSPICIOUS
                    KokohoAgency.POLICE in enabled -> KokohoAgency.POLICE
                    KokohoAgency.SHERIFF in enabled -> KokohoAgency.SHERIFF
                    else -> KokohoAgency.SUSPICIOUS
                }
                val kitSuspiciousAllowed = kitAgency == KokohoAgency.SUSPICIOUS && (
                    KokohoAgency.SUSPICIOUS in enabled ||
                        enabled.any { it.isDhs || it == KokohoAgency.FEDERAL }
                    )
                if (kitAgency !in enabled && !kitSuspiciousAllowed) continue
                val kitFacetKey = "${entry.facetPrefix}:$kitMac"
                val kitUuid = deterministicUuidV5(kitFacetKey)
                val kitEstDistM = if (isBleBodycam) {
                    if (kitHasMeasuredRssi) estimateBleRssiDistanceMeters(kitNormRssi) else 45
                } else {
                    if (kitHasMeasuredRssi) estimateRssiDistanceMeters(kitNormRssi) else 145
                }
                val obsLat = entry.obsLat ?: kitSnap.place?.lat
                val obsLon = entry.obsLon ?: kitSnap.place?.lon
                val rawKitTri = recordAndTriangulate(
                    uuid = kitUuid,
                    gpsLat = obsLat,
                    gpsLon = obsLon,
                    signalDb = kitNormRssi,
                    estDistanceM = kitEstDistM,
                    nowMs = kitSnap.lastSeen,
                    decayMs = triDecayMs,
                    userLat = userLoc?.latitude,
                    userLon = userLoc?.longitude,
                    evalNowMs = nowMs
                ).let { raw ->
                    if (isBleBodycam) raw.copy(uncertaintyRadiusM = raw.uncertaintyRadiusM.coerceAtMost(60)) else raw
                }
                if (kitHasMeasuredRssi) {
                    updatePeakCpaAnchor(kitFacetKey, obsLat, obsLon, kitNormRssi, kitEstDistM, kitSnap.lastSeen)
                    updatePeakCpaAnchor(kitUuid, obsLat, obsLon, kitNormRssi, kitEstDistM, kitSnap.lastSeen)
                }
                val tri = when {
                    kitSnap.broadcast != null -> {
                        val bDist = if (userLoc != null) {
                            haversineMeters(userLoc.latitude, userLoc.longitude, kitSnap.broadcast.lat, kitSnap.broadcast.lon).roundToInt().coerceAtLeast(10)
                        } else rawKitTri.estimatedDistanceM
                        rawKitTri.copy(
                            centerLat = kitSnap.broadcast.lat,
                            centerLon = kitSnap.broadcast.lon,
                            estimatedDistanceM = bDist,
                            uncertaintyRadiusM = 15,
                            spatialConfidence = 96,
                            isApproximatedPosition = true,
                            isPinpointed = true
                        )
                    }
                    else -> rawKitTri
                }
                val isLiveKit = nowMs - kitSnap.lastSeen <= 15_000L
                val posture = when {
                    tri.estimatedDistanceM <= 45 || (isLiveKit && tri.estimatedDistanceM <= 90 && kitNormRssi >= -62) -> PostureColor.RED
                    (isLiveKit && tri.estimatedDistanceM <= 200 && kitNormRssi >= -74) || (isLiveKit && tri.isClosing && tri.estimatedDistanceM <= 250) -> PostureColor.ORANGE
                    else -> PostureColor.YELLOW
                }
                val classConf = 82
                val spatConf = tri.spatialConfidence
                val kitThreat = EvaluatedThreat(
                    uuid = kitUuid,
                    trackUuid = kitUuid,
                    agency = kitAgency,
                    label = kitAgency.friendlyLabel,
                    posture = posture,
                    overallConfidence = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99),
                    classificationConfidence = classConf,
                    spatialConfidence = spatConf,
                    estimatedDistanceM = tri.estimatedDistanceM,
                    uncertaintyRadiusM = tri.uncertaintyRadiusM,
                    bearingDeg = null,
                    closingVelocityMps = null,
                    recurrenceSummary = kitSnap.name ?: kitSnap.vendor ?: "${kitAgency.friendlyLabel} ${entry.capLabel}",
                    evidenceSources = listOf(entry.badge),
                    updatedAtMs = kitSnap.lastSeen,
                    lat = tri.centerLat,
                    lon = tri.centerLon,
                    isApproximatedPosition = tri.isApproximatedPosition,
                    isPinpointed = tri.isPinpointed,
                    hardwareIdentifier = kitMac,
                    sightingCount = max(kitSnap.sightings, tri.sampleCount),
                    capabilities = listOf(entry.capLabel),
                    shouldPersistLedger = kitAgency != KokohoAgency.SUSPICIOUS && kitAgency != KokohoAgency.UNKNOWN,
                    whatCode = if (entry.isBodycam) "AGENT" else null
                )
                if (mintLegacyLocalEntities) {
                    upsertAndFuseThreat(evaluated, kitThreat)
                }
                if (kitHasMeasuredRssi) {
                    CoMovingTpmsTracker.recordEmitterSample(
                        emitterKey = kitUuid,
                        timestampMs = kitSnap.lastSeen,
                        signalDb = kitNormRssi.toDouble(),
                        obsLat = obsLat,
                        obsLon = obsLon
                    )
                }
                if (entry.isBodycam) standaloneBodycamUuids += kitUuid
                if (kitHasMeasuredRssi && abs(nowMs - kitSnap.lastSeen) <= 5_000L && obsLat != null && obsLon != null) {
                    localRawObservations += RawSensorReportCandidate(
                        facetKey = kitFacetKey,
                        rawLat = obsLat,
                        rawLon = obsLon,
                        signalDb = kitNormRssi.toDouble(),
                        modality = entry.badge.kind,
                        additionalFacets = emptyList(),
                        agency = kitAgency,
                        label = kitAgency.friendlyLabel,
                        propClass = "GROUND_DIRECT",
                        uncertaintyRadiusM = kitEstDistM.toDouble(),
                        isDerived = false,
                        localSightings = max(kitSnap.sightings, tri.sampleCount),
                        ssidHint = kitSnap.name,
                        obsTimestampMs = kitSnap.lastSeen,
                        adapterSource = calibratedGraphAdapterSource(kitAdapter),
                        uptimeMs = snapshotUptimeMs(kitSnap)
                    )
                }
            }
        }
        // Attach nearby drone operator GPS facets within 15s & <= 250m onto closest ground vehicle unit
        val nearbyDroneOps = evaluated.values.filter { it.isDrone && it.operatorLat != null && it.operatorLon != null }
        for (droneUnit in nearbyDroneOps) {
            val opBadge = droneUnit.evidenceSources.firstOrNull { it.facetKey.startsWith("uas:op:", ignoreCase = true) } ?: continue
            val groundPeer = ouiThreatUuids
                .mapNotNull { evaluated[it] }
                .filterNot { it.whatCode.equals("FACILITY", ignoreCase = true) }
                .filter {
                    abs(it.updatedAtMs - droneUnit.updatedAtMs) <= KIT_FUSION_WINDOW_MS &&
                        spatiallyCompatible(droneUnit.operatorLat, droneUnit.operatorLon, it.lat, it.lon, 250.0)
                }
                .minByOrNull { it.effectiveProximityM } ?: continue
            val updated = groundPeer.copy(
                evidenceSources = (groundPeer.evidenceSources + opBadge).distinctBy { it.facetKey },
                capabilities = (groundPeer.capabilities + "Drone Operator").distinct()
            )
            evaluated[groundPeer.uuid] = updated
            localThreatCache[groundPeer.uuid] = updated
        }



        return kitEntries.any { it.normMac != null }
    }


    internal fun evaluateRemoteHubObjects(
        context: Context,
        nowMs: Long,
        mapVisibilityMs: Long,
        enabled: Set<KokohoAgency>,
        groundedHexes: Set<String>,
        userLoc: android.location.Location?,
        evaluated: MutableMap<String, EvaluatedThreat>,
        remoteMetaOut: MutableMap<String, RemoteHubEntityMeta> = LinkedHashMap()
    ) {
        for (remote in KokohoHubClient.activeObjects(nowMs, mapVisibilityMs)) {
            if (KokohoSignatures.isFlockCamera(remote.uuid, remote.classification.label) ||
                remote.classification.evidenceSources.any { KokohoSignatures.isFlockCamera(it.facetKey, it.detail) }
            ) {
                continue
            }
            val remoteWhatUp = remote.whatCode?.trim()?.uppercase(Locale.US).orEmpty()
            val isAir = !remote.classification.category.equals("DRONE", ignoreCase = true) &&
                remote.classification.evidenceSources.none { it.facetKey.startsWith("uas:", ignoreCase = true) } && (
                    remoteWhatUp == "AIRCRAFT" ||
                        remoteWhatUp == "HELICOPTER" ||
                        remoteWhatUp == "FIXED_WING" ||
                        remote.derivedCard?.subjectKindHint.equals("AIRCRAFT", ignoreCase = true) ||
                        remote.location.propagationClass.equals("AIRBORNE", ignoreCase = true) ||
                        remote.classification.evidenceSources.any {
                            it.kind.contains("ADSB", ignoreCase = true) ||
                                it.facetKey.startsWith("adsb:", ignoreCase = true) ||
                                it.facetKey.startsWith("ICAO:", ignoreCase = true)
                        }
                    )
            val remoteHex = remote.classification.evidenceSources
                .firstOrNull { it.facetKey.startsWith("adsb:icao:", ignoreCase = true) || it.facetKey.startsWith("ICAO:", ignoreCase = true) }
                ?.facetKey?.substringAfterLast(':')?.uppercase()
            if (isAir) {
                if (nowMs - remote.updatedAtMs > mapVisibilityMs) continue
                if (remoteHex != null && remoteHex in groundedHexes) continue
            }
            val agency = KokohoAgency.fromCode(remote.classification.category) ?: KokohoAgency.UNKNOWN
            if (isAir) {
                if (!KokohoSignatures.isAdsbEnabled(context)) continue
                val airEnabled = KokohoSignatures.getEnabledAircraftAgencies(context)
                val allowed = when {
                    agency == KokohoAgency.SUSPICIOUS -> KokohoAgency.SUSPICIOUS in airEnabled ||
                        airEnabled.any { it.isDhs || it == KokohoAgency.FEDERAL }
                    agency.isDhs -> airEnabled.any { it.isDhs }
                    else -> agency in airEnabled
                }
                if (!allowed) continue
            } else {
                if (agency !in enabled) continue
            }

            if (remote.location.propagationClass.equals("REPEATER_INFRASTRUCTURE", ignoreCase = true)) {
                continue
            }

            val uncertM = remote.location.uncertaintyRadiusM.roundToInt().coerceAtLeast(15)
            val hasUserLoc = userLoc != null
            val centerDistM = if (userLoc != null) {
                haversineMeters(userLoc.latitude, userLoc.longitude, remote.location.lat, remote.location.lon).roundToInt()
            } else {
                9_999
            }

            val bearingFromUser = if (userLoc != null) {
                bearingDeg(userLoc.latitude, userLoc.longitude, remote.location.lat, remote.location.lon).roundToInt()
            } else {
                remote.location.bearingDeg?.roundToInt()
            }

            val headingTowardUser = isHeadingTowardUser(
                userLat = userLoc?.latitude,
                userLon = userLoc?.longitude,
                objLat = remote.location.lat,
                objLon = remote.location.lon,
                objBearingDeg = remote.location.bearingDeg,
                objVelocityMps = remote.location.velocityMps
            )

            val rawBadges = remote.classification.evidenceSources.map {
                val normFacet = KokohoSignatures.canonicalFacetKey(it.facetKey)
                EvidenceBadge(
                    kind = it.kind,
                    facetKey = normFacet,
                    detail = it.detail,
                    weight = it.weight,
                    lastSeenMs = it.lastSeenMs
                )
            }
            val isRemoteFacility = !isAir && (
                remoteWhatUp == "FACILITY" ||
                    remote.derivedCard?.subjectKindHint.equals("FACILITY", ignoreCase = true) ||
                    rawBadges.any { b ->
                        val maybeMac = b.facetKey.removePrefix("hw:mac:").removePrefix("HW:MAC:")
                        maybeMac.length == 17 && KokohoSignatures.isFacilityCandidate(maybeMac, remote.classification.label)
                    }
                )
            val badges = if (isRemoteFacility) {
                rawBadges.filterNot { it.kind == "TPMS_CHASSIS" || it.facetKey.startsWith("hw:kit:tpms:", ignoreCase = true) }
            } else {
                rawBadges
            }
            val remoteIsCombGrid = isAir && (
                remote.isCombGrid == true ||
                    badges.any {
                        it.facetKey.equals("ALERT:COMB_GRID_SURVEY", ignoreCase = true) ||
                            it.facetKey.equals("air:comb_grid", ignoreCase = true)
                    }
                )
            val remoteIsCircling = isAir && !remoteIsCombGrid && (
                remote.orbitActive == true ||
                    (remote.orbitActive == null && (
                        remote.classification.label.contains("circling", ignoreCase = true) ||
                            remote.classification.label.contains("orbit", ignoreCase = true) ||
                            remote.classification.recurrenceSummary.contains("circling", ignoreCase = true) ||
                            remote.classification.recurrenceSummary.contains("orbit", ignoreCase = true) ||
                            badges.any {
                                it.detail.contains("circling", ignoreCase = true) ||
                                    it.facetKey.contains("ORBIT", ignoreCase = true)
                            }
                        ))
                )

            val airAlertMaxM = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertDistanceMeters(context, isCircling = remoteIsCircling).toInt()
            val airRedM = minOf(1_609, (airAlertMaxM / 2).coerceAtLeast(805))
            val posture = if (isAir) {
                when {
                    !hasUserLoc -> PostureColor.YELLOW
                    centerDistM <= airRedM -> PostureColor.RED
                    centerDistM <= airAlertMaxM -> PostureColor.ORANGE
                    else -> PostureColor.YELLOW
                }
            } else {
                when {
                    !hasUserLoc -> PostureColor.YELLOW
                    centerDistM <= 300 -> PostureColor.RED
                    headingTowardUser || centerDistM <= 850 -> PostureColor.ORANGE
                    else -> PostureColor.YELLOW
                }
            }

            var remoteOpLat: Double? = null
            var remoteOpLon: Double? = null
            var remoteIsDrone = agency == KokohoAgency.DRONE
            var remoteAltFt: Int? = remote.location.altitudeFtAgl
                ?: remote.location.altitudeFt
                ?: remote.location.altitudeM?.let { (it * 3.28084).roundToInt() }
            var remoteFacetHdgDeg: Double? = null
            for (b in badges) {
                val fk = b.facetKey.trim()
                if (fk.startsWith("uas:mac:", ignoreCase = true)) remoteIsDrone = true
                if (fk.startsWith("uas:op:", ignoreCase = true)) {
                    remoteIsDrone = true
                    val parts = fk.substringAfter("uas:op:", "").split(',')
                    if (parts.size == 2) {
                        val olat = parts[0].trim().toDoubleOrNull()
                        val olon = parts[1].trim().toDoubleOrNull()
                        if (olat != null && olon != null && olat in -90.0..90.0 && olon in -180.0..180.0) {
                            remoteOpLat = olat
                            remoteOpLon = olon
                        }
                    }
                }
                if (remoteAltFt == null && fk.startsWith("air:alt_ft_msl:", ignoreCase = true)) {
                    remoteAltFt = fk.substringAfterLast(':').trim().toIntOrNull()
                }
                if (remoteAltFt == null && fk.startsWith("uas:alt_ft_agl:", ignoreCase = true)) {
                    remoteIsDrone = true
                    remoteAltFt = fk.substringAfterLast(':').trim().toIntOrNull()
                }
                if (remoteFacetHdgDeg == null && fk.startsWith("air:hdg:", ignoreCase = true)) {
                    remoteFacetHdgDeg = fk.substringAfterLast(':').trim().toDoubleOrNull()
                }
            }

            val isStandaloneOp = !isAir && isStandaloneDroneOperator(badges, badges.firstOrNull()?.facetKey)
            val hasRemoteIdDroneEvidence = remoteIsDrone && !isStandaloneOp && (
                remoteAltFt != null ||
                    remoteOpLat != null ||
                    badges.any {
                        it.facetKey.startsWith("uas:alt_ft_agl:", ignoreCase = true) ||
                            it.facetKey.startsWith("uas:op:", ignoreCase = true)
                    }
                )
            val effectiveUncertM = if (isStandaloneOp) 15 else uncertM
            val resolvedRemoteSpatialRes = when {
                isStandaloneOp -> SpatialResolution.PINPOINT
                else -> (remote.spatialResolution as SpatialResolution?) ?: SpatialResolution.OBSERVER_RING
            }
            val resolvedRemoteThreatLevel = if (remote.threatLevel in 1..5) remote.threatLevel else 1
            val effectiveIsPinpointed = resolvedRemoteSpatialRes == SpatialResolution.PINPOINT
            val cleanedRecurrence = if (remoteIsDrone || isStandaloneOp) {
                sanitizeDroneOperatorSuffix(remote.classification.recurrenceSummary)
            } else {
                remote.classification.recurrenceSummary
            }
            val cleanedRemoteLabel = if (remoteIsDrone || isStandaloneOp) {
                sanitizeDroneOperatorSuffix(remote.classification.label)
            } else {
                remote.classification.label
            }
            val resolvedRemoteDroneLabel = when {
                isRemoteFacility -> "${KokohoSignatures.tacticalAgencyShortLabel(agency)} Facility"
                remoteIsDrone && !isStandaloneOp -> {
                    val hubLabel = cleanedRemoteLabel.takeIf { !isGenericDroneLabel(it) }
                    val ridFromBadges = extractUasRidFromFacets(badges.map { it.facetKey })
                    hubLabel ?: resolveDroneRidLabel(ridFromBadges) ?: agency.friendlyLabel
                }
                isAir && cleanedRemoteLabel.isNotBlank() && !cleanedRemoteLabel.equals(agency.id, ignoreCase = true) -> {
                    cleanedRemoteLabel
                }
                else -> agency.friendlyLabel
            }

            val classConf = (remote.confidence.classification * 100).roundToInt().coerceIn(1, 99)
            val spatConf = (remote.confidence.spatial * 100).roundToInt().coerceIn(1, 99)
            val combinedConf = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99)

            val remoteSightings = max(remote.sightingCount, remote.corroborationCount).coerceAtLeast(1)
            val isRemoteDerived = resolvedRemoteSpatialRes != SpatialResolution.OBSERVER_RING

            val remoteHeli = isAir && KokohoSignatures.isHelicopterAirframe(
                null,
                remote.classification.category,
                "$cleanedRemoteLabel ${badges.joinToString(" ") { it.detail }}",
                agency = agency,
                hex = remoteHex
            )
            val inferredRemoteCaps = KokohoSignatures.inferCapabilitiesFromEvidence(
                badges.map { it.facetKey },
                badges.map { it.detail } + cleanedRemoteLabel
            ).let { caps ->
                if (isRemoteFacility) caps.filterNot { it.contains("TPMS", ignoreCase = true) } else caps
            }
            val remoteMinUncertM = (remote.minUncertaintyRadiusM ?: remote.location.minUncertaintyRadiusM)
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.roundToInt()
                ?.coerceIn(1, effectiveUncertM)
            val isRemoteWitnessOrNonLive = isAir || remoteIsDrone || isRemoteFacility || isStandaloneOp ||
                effectiveIsPinpointed ||
                badges.any {
                    it.kind.equals("WITNESS_REPORT", ignoreCase = true) ||
                        it.facetKey.startsWith("witness:", ignoreCase = true)
                } ||
                (remote.epistemicStatus.equals("CONFIRMED", ignoreCase = true) && badges.none { b ->
                    val fk = b.facetKey.lowercase(Locale.US)
                    fk.startsWith("hw:") || fk.startsWith("rf:") || fk.startsWith("ble:") || fk.startsWith("wifi:")
                }) ||
                (nowMs - remote.updatedAtMs) > EvaluatedThreat.LIVE_DRIFT_MAX_AGE_MS
            val remoteLiveDriftM = if (isRemoteWitnessOrNonLive) {
                null
            } else {
                (remote.liveDriftRadiusM ?: remote.location.liveDriftRadiusM)
                    ?.takeIf { it.isFinite() && it > 0.0 }
                    ?.roundToInt()
            }
            val evaluatedRemote = EvaluatedThreat(
                uuid = remote.uuid,
                trackUuid = remote.trackUuid,
                agency = agency,
                label = resolvedRemoteDroneLabel,
                posture = posture,
                overallConfidence = combinedConf,
                classificationConfidence = classConf,
                spatialConfidence = spatConf,
                estimatedDistanceM = centerDistM,
                uncertaintyRadiusM = effectiveUncertM,
                bearingDeg = bearingFromUser,
                closingVelocityMps = remote.location.velocityMps,
                recurrenceSummary = cleanedRecurrence,
                evidenceSources = badges,
                updatedAtMs = remote.updatedAtMs,
                lat = remote.location.lat,
                lon = remote.location.lon,
                isApproximatedPosition = isRemoteDerived,
                isPinpointed = effectiveIsPinpointed,
                isAircraft = isAir,
                isHelicopter = remoteHeli,
                aircraftTrackDeg = remote.headingDeg ?: remote.location.bearingDeg ?: remoteFacetHdgDeg,
                aircraftHex = remoteHex,
                isCircling = remoteIsCircling,
                isDrone = remoteIsDrone,
                altitudeFtAgl = remoteAltFt,
                operatorLat = if (isStandaloneOp) (remoteOpLat ?: remote.location.lat) else remoteOpLat,
                operatorLon = if (isStandaloneOp) (remoteOpLon ?: remote.location.lon) else remoteOpLon,
                hardwareIdentifier = badges.firstOrNull()?.facetKey,
                sightingCount = remoteSightings,
                capabilities = inferredRemoteCaps,
                derivedCard = remote.derivedCard?.normalized(),
                activePlate = remote.activePlate,
                priorPlates = remote.priorPlates.orEmpty(),
                shouldPersistLedger = if (isAir || isSoloRfChanOnlyBadges(badges, remote.activePlate)) false else remote.shouldPersistLedger,
                whatCode = if (isRemoteFacility) "FACILITY" else remote.whatCode,
                operationId = remote.operationId,
                spatialResolution = resolvedRemoteSpatialRes,
                threatLevel = resolvedRemoteThreatLevel,
                orbitActive = remote.orbitActive,
                orbitCenterLat = remote.orbitCenterLat,
                orbitCenterLon = remote.orbitCenterLon,
                aircraftSpeedMps = remote.speedMps ?: remote.location.velocityMps,
                isCombGrid = remoteIsCombGrid,
                epistemicStatus = remote.epistemicStatus,
                suspicionWeight = remote.suspicionWeight,
                minUncertaintyRadiusM = if (isStandaloneOp) null else remoteMinUncertM,
                liveDriftRadiusM = remoteLiveDriftM
            )
            if (!KokohoEntityLedger.isSuppressedFalsePositiveThreat(evaluatedRemote, forLedgerPersistence = false)) {
                evaluated[remote.uuid] = evaluatedRemote
                val extObs = remote.externalObserverCount
                    ?: (if (remote.observerCount != null && remote.observerCount >= 2) remote.observerCount - 1 else 0)
                val obsCnt = remote.observerCount ?: (if (extObs > 0) extObs + 1 else 1)
                remoteMetaOut[remote.uuid] = RemoteHubEntityMeta(
                    uuid = remote.uuid,
                    lat = remote.location.lat,
                    lon = remote.location.lon,
                    sigmaM = effectiveUncertM.toDouble(),
                    externalObserverCount = extObs,
                    observerCount = obsCnt,
                    updatedAtMs = remote.updatedAtMs,
                    canonicalKeys = canonicalUnificationKeys(evaluatedRemote)
                )
            }
            if (isAir && remoteHex != null) {
                if (remote.location.recentTrail.size >= 2) {
                    for (pt in remote.location.recentTrail) {
                        if (pt.size >= 2) {
                            val ptLat = pt[0]
                            val ptLon = pt[1]
                            val ptTs = if (pt.size >= 3 && pt[2] > 1_000_000_000_000.0) pt[2].toLong() else remote.updatedAtMs
                            val ptAltM = if (pt.size >= 4 && pt[3] > 0.0) pt[3] else remoteAltFt?.let { it * 0.3048 }
                            org.tucsoncommunity.kokoho.online.PoliceAircraft.recordAirborneFix(
                                hex = remoteHex,
                                lat = ptLat,
                                lon = ptLon,
                                nowMs = ptTs,
                                altM = ptAltM,
                                entityUuid = remote.uuid
                            )
                        }
                    }
                } else {
                    org.tucsoncommunity.kokoho.online.PoliceAircraft.recordAirborneFix(
                        hex = remoteHex,
                        lat = remote.location.lat,
                        lon = remote.location.lon,
                        nowMs = remote.updatedAtMs,
                        altM = remoteAltFt?.let { it * 0.3048 },
                        entityUuid = remote.uuid
                    )
                }
            }
            if (remoteIsDrone && !isStandaloneOp && effectiveIsPinpointed) {
                org.tucsoncommunity.kokoho.online.PoliceAircraft.recordPinpointDroneFix(
                    entityUuid = remote.uuid,
                    agencyId = agency.id,
                    label = resolvedRemoteDroneLabel,
                    lat = remote.location.lat,
                    lon = remote.location.lon,
                    nowMs = remote.updatedAtMs
                )
            }
        }
    }

}
