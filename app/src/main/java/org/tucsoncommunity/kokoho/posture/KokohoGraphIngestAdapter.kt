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
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.seenRemoteIdDroneMacs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lrrpRadioFixes
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.graphToPostureUuidMap
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MOTOROLA_APX_PORTABLE_REGEX
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peekThreatFacets
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LocalFacilityFallback
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.PreindexedKitSnap
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.SynthesizedGraphConstituents
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveDroneRidLabel
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveRfCoords
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.estimateRssiDistanceMeters
import org.tucsoncommunity.kokoho.posture.KokohoSpatialLocalization.estimateBleRssiDistanceMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.calibratedGraphAdapterSource
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.normalizeWifiSignalDbForAdapter
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveDeviceAdapterSource
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.updatePeakCpaAnchor
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isStationary20MinUnattributedWifiGroup
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evictDisconfirmedUuids
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.preindexTacticalKitSnapshots
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.reconcileSingleGraphEntity
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.reconcileColocatedKitsAndAirborneCues

/**
 * Observation collection, native `kokoho-graph` JNI fusion pass, and graph entity constituent
 * synthesis adapter.
 */
object KokohoGraphIngestAdapter {
    internal const val PRINTER_CORROBORATION_MAX_DIST_M = 80.0
    internal const val PRINTER_CORROBORATION_MAX_DT_MS = 60_000L

    internal fun hasColocatedPrinterCorroboration(
        printerLat: Double?,
        printerLon: Double?,
        printerTsMs: Long,
        anchors: List<Triple<Double?, Double?, Long>>
    ): Boolean {
        if (anchors.isEmpty()) return false
        return anchors.any { (aLat, aLon, aTs) ->
            abs(printerTsMs - aTs) <= PRINTER_CORROBORATION_MAX_DT_MS &&
                (printerLat == null || printerLon == null || aLat == null || aLon == null ||
                    haversineMeters(printerLat, printerLon, aLat, aLon) <= PRINTER_CORROBORATION_MAX_DIST_M)
        }
    }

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
    ): Pair<List<SurfacedOperationInfo>, KokohoGraphBridge.GraphDelta> {
        val localeCode = KokohoLocale.getLocaleCode(context)
        val obsBatch = ArrayList<KokohoGraphBridge.Observation>()
        val snapshotsByGroup = localDevices.groupBy { KokohoSignatures.routerRadioGroupKey(it.mac) }
        val snapshotsByNormMac = localDevices.associateBy { KokohoSignatures.normalizeMac(it.mac) }
        val localRfByHz = localRfHits.associateBy { it.freqHz }
        val observerSpeedMps = userLoc
            ?.takeIf { it.hasSpeed() && abs(nowMs - it.time) <= 15_000L }
            ?.speed
            ?.toDouble()
        val dodTrunkActive = RadioLog.activeDodTrunkChannelCount(nowMs) >= 3
        val facilityFallbacksByGroupKey = LinkedHashMap<String, LocalFacilityFallback>()
        val explicitDhsRfScene = localRfHits.any { rf ->
            val nacHexStr = rf.p25Nac?.let { "%03X".format(Locale.US, it) }
            val sig = KokohoSignatures.matchFrequency(rf.freqHz, nacHex = nacHexStr, snrDb = rf.peakSnrDb)
            sig != null && sig.isAlertableDirectOrMobile && sig.agencyEnum.isDhs && sig.agencyEnum != KokohoAgency.DHS_INTEROP
        }
        val defaultLocalLeAgency = if (KokohoAgency.SHERIFF in enabled && KokohoAgency.POLICE !in enabled) {
            KokohoAgency.SHERIFF
        } else {
            KokohoAgency.POLICE
        }
        val preindexedTacticalKits = preindexTacticalKitSnapshots(localDevices, userLoc, nowMs)

        collectWifiBleGraphObservations(
            context = context,
            nowMs = nowMs,
            userLoc = userLoc,
            observerSpeedMps = observerSpeedMps,
            localDevices = localDevices,
            snapshotsByGroup = snapshotsByGroup,
            snapshotsByNormMac = snapshotsByNormMac,
            preindexedTacticalKits = preindexedTacticalKits,
            explicitDhsRfScene = explicitDhsRfScene,
            defaultLocalLeAgency = defaultLocalLeAgency,
            facilityFallbacksByGroupKey = facilityFallbacksByGroupKey,
            obsBatch = obsBatch
        )
        collectRfTpmsAndWitnessGraphObservations(
            context = context,
            nowMs = nowMs,
            retentionWindowMs = retentionWindowMs,
            rfWindowMs = rfWindowMs,
            devWindowMs = devWindowMs,
            enabled = enabled,
            userLoc = userLoc,
            observerSpeedMps = observerSpeedMps,
            dodTrunkActive = dodTrunkActive,
            defaultLocalLeAgency = defaultLocalLeAgency,
            localRfHits = localRfHits,
            evaluated = evaluated,
            remoteThreats = remoteThreats,
            obsBatch = obsBatch
        )

        val orderedObsBatch = obsBatch.sortedBy { obs ->
            when (obs.emitterKind) {
                KokohoGraphBridge.EmitterKind.BLE_BEACON,
                KokohoGraphBridge.EmitterKind.BODYCAM,
                KokohoGraphBridge.EmitterKind.PORTABLE_RADIO,
                KokohoGraphBridge.EmitterKind.TPMS_SENSOR -> 0
                KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                KokohoGraphBridge.EmitterKind.FACILITY_ANCHOR -> 1
                else -> 2
            }
        }
        val ingestDelta = KokohoGraphBridge.ingestIncremental(orderedObsBatch, nowMs)
        val tickDelta = KokohoGraphBridge.tick(nowMs)
        val disconfirmedIds = (ingestDelta.disconfirmedEntityUuids + tickDelta.disconfirmedEntityUuids).distinct()
        if (disconfirmedIds.isNotEmpty()) {
            for (did in disconfirmedIds) {
                val norm = KokohoSignatures.normalizeEntityId(did)
                evaluated.remove(norm)
                graphToPostureUuidMap[norm]?.let { evaluated.remove(it) }
            }
            evictDisconfirmedUuids(context, disconfirmedIds)
            KokohoSightingsStore.evictDisconfirmed(context, disconfirmedIds)
        }

        val graphSnap = KokohoGraphBridge.snapshot(nowMs, localeCode)
        val activeGraphUuids = graphSnap.entities.map { it.entityUuid }.toSet()
        for (ge in graphSnap.entities) {
            reconcileSingleGraphEntity(
                context = context,
                nowMs = nowMs,
                enabled = enabled,
                userLoc = userLoc,
                ge = ge,
                activeGraphUuids = activeGraphUuids,
                snapshotsByGroup = snapshotsByGroup,
                snapshotsByNormMac = snapshotsByNormMac,
                localRfByHz = localRfByHz,
                facilityFallbacksByGroupKey = facilityFallbacksByGroupKey,
                evaluated = evaluated,
                localRawObservations = localRawObservations
            )
        }

        reconcileColocatedKitsAndAirborneCues(
            context = context,
            nowMs = nowMs,
            rfWindowMs = rfWindowMs,
            enabled = enabled,
            userLoc = userLoc,
            preindexedTacticalKits = preindexedTacticalKits,
            localRfHits = localRfHits,
            explicitDhsRfScene = explicitDhsRfScene,
            defaultLocalLeAgency = defaultLocalLeAgency,
            graphSnap = graphSnap,
            evaluated = evaluated,
            remoteThreats = remoteThreats
        )

        val combinedDelta = KokohoGraphBridge.GraphDelta(
            disconfirmedEntityUuids = disconfirmedIds,
            bakedSightings = ingestDelta.bakedSightings + tickDelta.bakedSightings,
            bakedRelations = ingestDelta.bakedRelations + tickDelta.bakedRelations
        )
        return graphSnap.activeOperations.map { it.normalized() } to combinedDelta
    }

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
    ) {
        val userLat = userLoc?.latitude
        val userLon = userLoc?.longitude
        // Collect all MACs / radio groups that carry Remote ID or uas:* drone evidence so we NEVER
        // dual-mint a ground `hw:mac:*` fleet-router observation for a drone (e.g. DJI Air 3S).
        val droneNormMacs = HashSet<String>(seenRemoteIdDroneMacs)
        val droneGroupKeys = HashSet<String>()
        for (snap in localDevices) {
            val nm = KokohoSignatures.normalizeMac(snap.mac)
            if (snap.remoteId != null || KokohoSignatures.isTacticalOrRemoteIdDrone(snap.mac, snap.name, snap.vendor, hasRemoteId = false)) {
                droneNormMacs += nm
                droneGroupKeys += KokohoSignatures.routerRadioGroupKey(nm)
                if (snap.remoteId != null) {
                    seenRemoteIdDroneMacs += nm
                    seenRemoteIdDroneMacs += KokohoSignatures.routerRadioGroupKey(nm)
                }
            }
        }
        for (cached in localThreatCache.values) {
            if (cached.isDrone || cached.evidenceSources.any { it.facetKey.startsWith("uas:", ignoreCase = true) }) {
                for (b in cached.evidenceSources) {
                    if (b.facetKey.startsWith("uas:mac:", ignoreCase = true)) {
                        val dm = KokohoSignatures.normalizeMac(b.facetKey.substring(8))
                        if (dm.length == 17) {
                            droneNormMacs += dm
                            droneGroupKeys += KokohoSignatures.routerRadioGroupKey(dm)
                        }
                    }
                }
            }
        }
        // Pre-identify active fleet routers, attested agency emitters, bodycams, and tactical radios
        // so Patrol MDTs know whether to embark/anchor and standalone Zebra/TI BLE printers require
        // colocated corroboration (<= 80 m and <= 60 s) before promotion into citation printer observations.
        val activeRouterCoords = ArrayList<Pair<Double, Double>>()
        val printerCorroboratingAnchors = ArrayList<Triple<Double?, Double?, Long>>()
        for (snap in localDevices) {
            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            val grp = KokohoSignatures.routerRadioGroupKey(normMac)
            if (normMac in droneNormMacs || grp in droneGroupKeys) continue
            if (KokohoSignatures.isIgnoredInfrastructureOrRetail(snap.mac, snap.name, snap.vendor)) continue
            if (KokohoSignatures.isFacilityCandidate(normMac, snap.name)) continue
            if (KokohoSignatures.isTierBInvestigativeOuiOnly(normMac) && !KokohoSignatures.isExplicitAgencyOrTacticalSsid(snap.name, normMac)) continue
            val isFleetOrAgencyEmitter = KokohoSignatures.isAttestedAgencySubblock(normMac) ||
                KokohoSignatures.matchOui(normMac, snap.name) != null ||
                KokohoSignatures.matchOuiOrSsid(normMac, snap.name, snap.vendor, hasRemoteId = false) != null
            if (isFleetOrAgencyEmitter) {
                val freshLoc = userLoc?.takeIf { abs(nowMs - snap.lastSeen) <= 5_000L }
                val rLat = snap.broadcast?.lat ?: snap.lastPosition?.lat ?: snap.bestPosition?.lat ?: freshLoc?.latitude
                val rLon = snap.broadcast?.lon ?: snap.lastPosition?.lon ?: snap.bestPosition?.lon ?: freshLoc?.longitude
                if (rLat != null && rLon != null) {
                    activeRouterCoords += (rLat to rLon)
                }
                printerCorroboratingAnchors += Triple(rLat, rLon, snap.lastSeen)
            }
        }
        for (tk in preindexedTacticalKits) {
            val tkIsPrinter = tk.bleKind == KokohoSignatures.BleTacticalKind.ZEBRA_PRINTER ||
                KokohoSignatures.isZebraCitationPrinter(tk.normMac, tk.snap.name, tk.snap.vendor)
            if (tkIsPrinter) continue
            val tkIsRandomStaticBle = tk.snap.advert?.isBle == true && KokohoSignatures.isRandomStaticBleMac(tk.normMac)
            val tkLooksLikeRadio = tk.bleKind == KokohoSignatures.BleTacticalKind.MOTOROLA_RADIO ||
                MOTOROLA_APX_PORTABLE_REGEX.containsMatchIn("${tk.snap.name.orEmpty()} ${tk.snap.vendor.orEmpty()}")
            val tkIsRadio = !tkIsRandomStaticBle && tkLooksLikeRadio
            val tkIsBodycam = !(tkIsRandomStaticBle && tkLooksLikeRadio) && (
                tk.bleKind == KokohoSignatures.BleTacticalKind.AXON_BODYCAM ||
                    KokohoSignatures.isAxonOrAgencyAgnosticAccessory(tk.normMac, tk.snap.name, tk.snap.vendor, tk.snap.advert)
                )
            if (tkIsRadio || tkIsBodycam) {
                printerCorroboratingAnchors += Triple(tk.lat, tk.lon, tk.snap.lastSeen)
            }
        }

        for (snap in localDevices) {
            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            val groupKey = KokohoSignatures.routerRadioGroupKey(normMac)
            val snapAdapter = resolveDeviceAdapterSource(snap, nowMs)
            val snapGraphAdapter = calibratedGraphAdapterSource(snapAdapter)
            val snapHasMeasuredRssi = snap.rssiMeasured && snap.rawRssi > -127
            val snapNormRssi: Int? = if (snapHasMeasuredRssi) {
                normalizeWifiSignalDbForAdapter(
                    rawRssiDbm = snap.rawRssi,
                    adapterSource = snapAdapter,
                    freqMhz = snap.advert?.wifi?.frequencyMhz,
                    mac = normMac,
                    nowMs = nowMs
                )
            } else {
                null
            }
            val freshUserLoc = userLoc?.takeIf { abs(nowMs - snap.lastSeen) <= 5_000L }
            val obsLat = snap.broadcast?.lat ?: snap.lastPosition?.lat ?: snap.bestPosition?.lat ?: freshUserLoc?.latitude
            val obsLon = snap.broadcast?.lon ?: snap.lastPosition?.lon ?: snap.bestPosition?.lon ?: freshUserLoc?.longitude
            // Single-source spatial ownership: directTargetLat/Lon MUST come strictly from true protocol GPS
            // (`snap.broadcast`: Remote ID / ADS-B / LRRP), NEVER legacy heuristic `Locator.kt` (`snap.located`).
            val directTargetLat = snap.broadcast?.lat
            val directTargetLon = snap.broadcast?.lon
            // RAW_FRAME is logged directly at packet arrival in ScanForegroundService (processPhone / processUsbWifi /
            // processUsbBt) so concurrent INTERNAL_WIFI and USB_WIFI frames never race through DeviceRegistry.Snapshot.
            // Stale-GPS guard: NEVER fall back to live `userLat`/`userLon` on a stale cached snapshot
            // (`abs(nowMs - snap.lastSeen) > 5s`); doing so stamps old `-98 dBm` BLE readings onto the
            // user's current position kilometers down the road!
            val effObsLat = snap.lastPosition?.lat ?: freshUserLoc?.latitude ?: snap.bestPosition?.lat ?: obsLat
            val effObsLon = snap.lastPosition?.lon ?: freshUserLoc?.longitude ?: snap.bestPosition?.lon ?: obsLon
            if (snap.remoteId == null && normMac !in droneNormMacs && KokohoSignatures.isDjiConsumerHandheld(snap.mac, snap.name, snap.vendor)) {
                obsBatch += KokohoGraphBridge.Observation(
                    timestampMs = snap.lastSeen.coerceAtLeast(1L),
                    emitterKey = "uas:mac:$normMac",
                    emitterKind = KokohoGraphBridge.EmitterKind.WITNESS_REPORT,
                    lat = directTargetLat,
                    lon = directTargetLon,
                    observerLat = effObsLat,
                    observerLon = effObsLon,
                    observerSpeedMps = observerSpeedMps,
                    isFalsePositive = true,
                    adapterSource = snapGraphAdapter
                )
                obsBatch += KokohoGraphBridge.Observation(
                    timestampMs = snap.lastSeen.coerceAtLeast(1L),
                    emitterKey = "hw:mac:$normMac",
                    emitterKind = KokohoGraphBridge.EmitterKind.WITNESS_REPORT,
                    lat = directTargetLat,
                    lon = directTargetLon,
                    observerLat = effObsLat,
                    observerLon = effObsLon,
                    observerSpeedMps = observerSpeedMps,
                    isFalsePositive = true,
                    adapterSource = snapGraphAdapter
                )
                continue
            }
            val upSince = snap.upSince ?: snap.advert?.wifi?.upSince
            val uptimeMs = if (upSince != null && snap.lastSeen >= upSince) (snap.lastSeen - upSince) else null
            val isOpenWifi = KokohoSignatures.isOpenPublicWifiCapabilities(snap.advert?.wifi?.capabilities)
            val snapUncertM = when {
                snap.broadcast != null -> 15.0
                else -> null
            }
            val baseDeviceTypeHint = snap.deviceType ?: snap.known?.deviceType

            val rid = snap.remoteId
            val isDrone = normMac in droneNormMacs ||
                groupKey in droneGroupKeys ||
                KokohoSignatures.isTacticalOrRemoteIdDrone(snap.mac, snap.name, snap.vendor, rid != null)
            if (isDrone) {
                if (KokohoSignatures.isDroneDetectionEnabled(context)) {
                    val hasExactDroneGps = rid?.latitude != null && rid.longitude != null
                    val droneAuthFacets = listOfNotNull(
                        "uas:mac:$normMac",
                        rid?.uasId?.takeIf { it.isNotBlank() }?.let { "uas:rid:$it" }
                    )
                    val isDroneExonerated = KokohoWitnessStore.isFacetExonerated(context, droneAuthFacets, normMac, null)
                    val droneAuthority = if (isDroneExonerated) {
                        null
                    } else {
                        KokohoWitnessStore.lookupConfirmedAuthorityForFacets(context, droneAuthFacets, normMac, null)
                    }
                    obsBatch += KokohoGraphBridge.Observation(
                        timestampMs = snap.lastSeen,
                        emitterKey = "uas:mac:$normMac",
                        emitterKind = KokohoGraphBridge.EmitterKind.UAS_BEACON,
                        lat = rid?.latitude ?: directTargetLat,
                        lon = rid?.longitude ?: directTargetLon,
                        altM = rid?.heightM ?: rid?.altitudeGeoM,
                        rssiDbm = snapNormRssi,
                        uncertaintyM = if (hasExactDroneGps) 20.0 else snapUncertM,
                        headingDeg = rid?.directionDeg?.toDouble(),
                        speedMps = rid?.speedMs,
                        observerLat = effObsLat,
                        observerLon = effObsLon,
                        ssid = snap.name,
                        labelHint = snap.vendor,
                        exactAgencyCode = droneAuthority?.agencyCode,
                        makeModel = resolveDroneRidLabel(rid?.uasId),
                        identifier = rid?.uasId,
                        isValidatorConfirmed = !isDroneExonerated && droneAuthority != null,
                        deviceTypeHint = baseDeviceTypeHint ?: "Tactical Drone",
                        uptimeMs = uptimeMs,
                        isOpenWifi = isOpenWifi,
                        observerSpeedMps = observerSpeedMps,
                        adapterSource = snapGraphAdapter
                    )
                    if (rid?.operatorLatitude != null && rid.operatorLongitude != null) {
                        obsBatch += KokohoGraphBridge.Observation(
                            timestampMs = snap.lastSeen,
                            emitterKey = "uas:ctrl:$normMac",
                            emitterKind = KokohoGraphBridge.EmitterKind.UAS_CONTROLLER,
                            lat = rid.operatorLatitude,
                            lon = rid.operatorLongitude,
                            uncertaintyM = 15.0,
                            observerLat = effObsLat,
                            observerLon = effObsLon,
                            observerSpeedMps = observerSpeedMps,
                            adapterSource = snapGraphAdapter
                        )
                    }
                }
                continue
            }

            val groupSnaps = snapshotsByGroup[groupKey].orEmpty()
            val isWatched = KokohoSignatures.isEntityWatched(context, deterministicUuidV5("hw:mac:$groupKey"))
            val isStaticFamiliar = !isWatched && KokohoSignatures.isStaticBaselineRouter(context, normMac, obsLat, obsLon)
            val isDisconfirmingInfra = !isWatched && (
                KokohoSignatures.isIgnoredInfrastructureOrRetail(snap.mac, snap.name, snap.vendor) ||
                    KokohoSignatures.isStationaryOrCommercialRouterGroup(groupSnaps, context)
                )
            if (isDisconfirmingInfra) {
                val matchedAnyOui = KokohoSignatures.matchOui(normMac, null) != null
                if (matchedAnyOui && KokohoGraphBridge.hasIngestedRouterGroup(groupKey)) {
                    obsBatch += KokohoGraphBridge.Observation(
                        timestampMs = snap.lastSeen,
                        emitterKey = "hw:mac:${KokohoSignatures.canonicalHardwareOuiMac(normMac)}",
                        emitterKind = KokohoGraphBridge.EmitterKind.WIFI_AP,
                        lat = directTargetLat,
                        lon = directTargetLon,
                        rssiDbm = snapNormRssi,
                        observerLat = effObsLat,
                        observerLon = effObsLon,
                        ssid = snap.name,
                        labelHint = snap.vendor,
                        isStationaryHint = true,
                        deviceTypeHint = baseDeviceTypeHint,
                        uptimeMs = uptimeMs,
                        isOpenWifi = isOpenWifi,
                        observerSpeedMps = observerSpeedMps,
                        adapterSource = snapGraphAdapter
                    )
                }
                continue
            }

            val bleKind = KokohoSignatures.classifyBleTacticalPayload(snap.advert)
            if (bleKind != null || KokohoSignatures.isCompanionKitDevice(normMac, snap.name, snap.vendor, snap.advert)) {
                val kitUpSince = snap.upSince ?: snap.advert?.wifi?.upSince
                val kitUptimeMs = kitUpSince?.takeIf { snap.lastSeen > it }?.let { snap.lastSeen - it }
                if (KokohoSignatures.isFixedRoomOrBuildingWifiAp(snap) ||
                    KokohoSignatures.isAxonNetworksConsumerRouter(normMac, snap.name, snap.vendor) ||
                    KokohoSignatures.isHiddenWifiAxonOuiInfra(
                        normMac,
                        snap.source,
                        snap.name,
                        snap.advert,
                        snap.sources,
                        uptimeMs = kitUptimeMs
                    )
                ) {
                    continue
                }
                val isPrinter = bleKind == KokohoSignatures.BleTacticalKind.ZEBRA_PRINTER ||
                    KokohoSignatures.isZebraCitationPrinter(normMac, snap.name, snap.vendor)
                val hasColocatedRouter = obsLat != null && obsLon != null && activeRouterCoords.any { (rLat, rLon) ->
                    haversineMeters(obsLat, obsLon, rLat, rLon) <= 60.0
                }
                if (KokohoSignatures.isRetailZebraClusterMember(normMac, snap.name, localDevices, hasColocatedRouter)) {
                    continue
                }
                if (isPrinter && KokohoSignatures.isDesktopOrRetailZebraPrinter(snap.name, snap.vendor)) {
                    continue
                }
                if (isPrinter) {
                    val hasCorroboratingEmitter = hasColocatedPrinterCorroboration(
                        printerLat = obsLat,
                        printerLon = obsLon,
                        printerTsMs = snap.lastSeen,
                        anchors = printerCorroboratingAnchors
                    )
                    if (!hasCorroboratingEmitter) {
                        // Standalone retail/warehouse Zebra or TI BLE/Wi-Fi printer without colocated
                        // fleet router, tactical radio, bodycam, or attested agency emitter (<= 80 m, <= 60 s):
                        // remain cached passively in DeviceRegistry without alerting or uploading.
                        continue
                    }
                }
                if (isPrinter && !hasColocatedRouter &&
                    snap.source == org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI &&
                    (snap.name.isNullOrBlank() || (!snap.name.startsWith("DIRECT-", ignoreCase = true) && !KokohoSignatures.isCompanionKitDevice("00:00:00:00:00:00", snap.name, null)))
                ) {
                    // Unnamed Wi-Fi Zebra client terminal (e.g. retail/warehouse scanner) without a patrol router
                    continue
                }
                val isRandomStaticBle = snap.advert?.isBle == true && KokohoSignatures.isRandomStaticBleMac(normMac)
                val looksLikeMotorolaRadio = bleKind == KokohoSignatures.BleTacticalKind.MOTOROLA_RADIO ||
                    (!isPrinter && MOTOROLA_APX_PORTABLE_REGEX.containsMatchIn("${snap.name.orEmpty()} ${snap.vendor.orEmpty()}"))
                if (isRandomStaticBle && looksLikeMotorolaRadio) {
                    // Parity with Hub kokoho-graph / reconsider-v3 (is_random_ble_mac): random or locally-administered
                    // BLE MACs are purged on Hub sync, so do not ingest ghost portable radios locally.
                    continue
                }
                val isPortableRadio = !isRandomStaticBle && looksLikeMotorolaRadio
                val isPatrolMdt = !isPrinter && !isPortableRadio &&
                    KokohoSignatures.isPatrolMdtDevice(normMac, snap.name, snap.vendor)
                val isBodycam = !isPrinter && !isPortableRadio && !isPatrolMdt && (
                    bleKind == KokohoSignatures.BleTacticalKind.AXON_BODYCAM ||
                        KokohoSignatures.isAxonOrAgencyAgnosticAccessory(normMac, snap.name, snap.vendor)
                    )
                val nameUp = (snap.name ?: "").uppercase(Locale.US)
                val explicitKitAgency = when {
                    nameUp.contains("SHERIFF") || nameUp.contains("PCSO") || nameUp.contains("PCSD") -> KokohoAgency.SHERIFF.id
                    nameUp.contains("UAPD") || nameUp.contains("UA PD") || nameUp.contains("CAMPUS POLICE") -> KokohoAgency.CAMPUS_POLICE.id
                    nameUp.contains("TPD") || nameUp.contains("POLICE") -> KokohoAgency.POLICE.id
                    else -> null
                }
                val kitTypeHint = when {
                    isPrinter -> "Citation printer"
                    isPatrolMdt -> "Mobile Data Terminal"
                    isPortableRadio -> "Portable radio"
                    isBodycam -> "Bodycam"
                    else -> baseDeviceTypeHint ?: "Tactical kit"
                }
                val kitEmitterKind = when {
                    isBodycam -> KokohoGraphBridge.EmitterKind.BODYCAM
                    isPortableRadio -> KokohoGraphBridge.EmitterKind.PORTABLE_RADIO
                    isPatrolMdt && !hasColocatedRouter -> KokohoGraphBridge.EmitterKind.FLEET_ROUTER
                    else -> KokohoGraphBridge.EmitterKind.BLE_BEACON
                }
                val kitEmitterKey = when {
                    isPrinter -> "hw:kit:printer:$normMac"
                    isBodycam -> "hw:kit:bwc:$normMac"
                    else -> "hw:mac:$normMac"
                }
                val isBleBodycam = isBodycam && (snap.advert?.isBle == true || snap.source == org.tucsoncommunity.kokoho.detect.Advert.Source.BLE)
                if (snapNormRssi != null) {
                    val kitEstDistM = if (isBleBodycam) {
                        estimateBleRssiDistanceMeters(snapNormRssi)
                    } else {
                        estimateRssiDistanceMeters(snapNormRssi)
                    }
                    updatePeakCpaAnchor(kitEmitterKey, obsLat, obsLon, snapNormRssi, kitEstDistM, snap.lastSeen)
                }
                val kitUncertM = if (isBleBodycam) {
                    val bleEst = snapNormRssi?.let { estimateBleRssiDistanceMeters(it).toDouble() } ?: 45.0
                    min(snapUncertM ?: bleEst, 60.0)
                } else {
                    snapUncertM
                }
                val kitAuthFacets = listOfNotNull(
                    kitEmitterKey,
                    if (isPortableRadio) "hw:kit:radio:$normMac" else null
                )
                val isKitExonerated = KokohoWitnessStore.isFacetExonerated(context, kitAuthFacets, normMac, null)
                val kitAuthority = if (isKitExonerated) {
                    null
                } else {
                    KokohoWitnessStore.lookupConfirmedAuthorityForFacets(context, kitAuthFacets, normMac, null)
                }
                val confirmedKitAgency = kitAuthority?.agencyCode ?: if (!isKitExonerated) {
                    KokohoWitnessStore.lookupConfirmedAgencyForHardware(
                        context,
                        kitEmitterKey,
                        normMac,
                        null
                    )
                } else {
                    null
                }
                val finalKitAgency = confirmedKitAgency ?: explicitKitAgency
                val isKitConfirmed = !isKitExonerated && (
                    kitAuthority != null ||
                        confirmedKitAgency != null ||
                        KokohoSignatures.isConfirmedHardwareFacet(kitEmitterKey)
                    )
                obsBatch += KokohoGraphBridge.Observation(
                    timestampMs = snap.lastSeen,
                    emitterKey = kitEmitterKey,
                    emitterKind = kitEmitterKind,
                    lat = directTargetLat,
                    lon = directTargetLon,
                    rssiDbm = snapNormRssi,
                    uncertaintyM = kitUncertM,
                    observerLat = effObsLat,
                    observerLon = effObsLon,
                    ssid = snap.name,
                    labelHint = snap.vendor ?: bleKind?.defaultSummary ?: kitTypeHint,
                    exactAgencyCode = finalKitAgency,
                    isValidatorConfirmed = isKitConfirmed,
                    deviceTypeHint = kitTypeHint,
                    uptimeMs = uptimeMs,
                    isOpenWifi = isOpenWifi,
                    observerSpeedMps = observerSpeedMps,
                    adapterSource = snapGraphAdapter
                )
                continue
            }

            val groupExplicitSnap = groupSnaps
                .filter { !KokohoSignatures.isGenericUnmarkedFleetRouter(it.mac, it.name) && !it.name.isNullOrBlank() }
                .maxByOrNull { it.rssi }
            val effectiveRouterSsid = snap.name?.takeIf { !KokohoSignatures.isGenericUnmarkedFleetRouter(normMac, it) }
                ?: groupExplicitSnap?.name
                ?: snap.name
            val learnedMac = KokohoSignatures.lookupMacIntel(context, normMac)
            val hasCorroboratedLearned = learnedMac != null &&
                learnedMac.corroboratedHits >= 3 &&
                learnedMac.distinctDays >= 2 &&
                learnedMac.reputationScore >= 0.88
            if (KokohoSignatures.isTierBInvestigativeOuiOnly(normMac) &&
                !KokohoSignatures.isExplicitAgencyOrTacticalSsid(effectiveRouterSsid, normMac) &&
                !hasCorroboratedLearned
            ) {
                continue
            }
            val ouiSig = KokohoSignatures.matchOui(normMac, effectiveRouterSsid)
            val bySsid = KokohoSignatures.matchOuiOrSsid(normMac, effectiveRouterSsid, snap.vendor, hasRemoteId = false)
            if (ouiSig != null || bySsid != null || hasCorroboratedLearned) {
                val canonRouterMac = KokohoSignatures.canonicalHardwareOuiMac(normMac)
                if (canonRouterMac != normMac && snapshotsByNormMac.containsKey(canonRouterMac)) {
                    // Merged into canonical primary sibling BSSID observation below so sibling VAPs never double-count
                    continue
                }
                val isFacilityGroup = KokohoSignatures.isFacilityCandidate(normMac, effectiveRouterSsid) ||
                    groupSnaps.any { KokohoSignatures.isFacilityCandidate(it.mac, it.name) }
                val isGenericRouter = !isFacilityGroup && groupSnaps.all { KokohoSignatures.isGenericUnmarkedFleetRouter(it.mac, it.name) }
                val resolvedRouterAgencyEnum = when {
                    bySsid != null && !isGenericRouter -> bySsid.first
                    ouiSig != null -> ouiSig.agencyEnum
                    bySsid != null -> bySsid.first
                    hasCorroboratedLearned -> learnedMac!!.agencyEnum
                    else -> KokohoAgency.SUSPICIOUS
                }
                val attestedAgency = when {
                    !isGenericRouter -> resolvedRouterAgencyEnum.takeIf {
                        it != KokohoAgency.DHS_INTEROP && it != KokohoAgency.SUSPICIOUS && it != KokohoAgency.UNKNOWN
                    }?.id
                    hasCorroboratedLearned -> learnedMac!!.agencyEnum.takeIf {
                        it != KokohoAgency.DHS_INTEROP && it != KokohoAgency.SUSPICIOUS && it != KokohoAgency.UNKNOWN
                    }?.id
                    else -> null
                }
                val groupUuidForStationary = deterministicUuidV5("hw:mac:$groupKey")
                val routerAuthFacets = listOf("hw:mac:$canonRouterMac", "hw:mac:$groupKey")
                val isRouterExonerated = KokohoWitnessStore.isFacetExonerated(
                    context,
                    routerAuthFacets,
                    normMac,
                    groupUuidForStationary
                )
                val routerAuthority = if (isRouterExonerated) {
                    null
                } else {
                    KokohoWitnessStore.lookupConfirmedAuthorityForFacets(
                        context,
                        routerAuthFacets,
                        normMac,
                        groupUuidForStationary
                    )
                }
                val confirmedRouterAgency = routerAuthority?.agencyCode ?: if (!isRouterExonerated) {
                    KokohoWitnessStore.lookupConfirmedAgencyForHardware(
                        context,
                        "hw:mac:$canonRouterMac",
                        normMac,
                        groupUuidForStationary
                    )
                } else {
                    null
                }
                val finalRouterAgency = confirmedRouterAgency ?: attestedAgency
                if (!isFacilityGroup &&
                    finalRouterAgency == null &&
                    isStationary20MinUnattributedWifiGroup(groupSnaps, localDevices, groupUuidForStationary, uptimeMs, isWatched, hasCorroboratedLearned)
                ) {
                    if (KokohoGraphBridge.hasIngestedRouterGroup(groupKey)) {
                        obsBatch += KokohoGraphBridge.Observation(
                            timestampMs = snap.lastSeen.coerceAtLeast(1L),
                            emitterKey = "hw:mac:$canonRouterMac",
                            emitterKind = KokohoGraphBridge.EmitterKind.WITNESS_REPORT,
                            lat = obsLat,
                            lon = obsLon,
                            isFalsePositive = true,
                            adapterSource = snapGraphAdapter
                        )
                    }
                    continue
                }
                // Only combine sibling VAPs observed concurrently (`<= 8s` and `<= 25m`) with `snap`:
                // NEVER mix an older sibling BSSID's peak RSSI or timestamp from another location!
                val coincidentSiblings = groupSnaps.filter { sib ->
                    abs(sib.lastSeen - snap.lastSeen) <= 8_000L && run {
                        val sLat = sib.lastPosition?.lat ?: sib.place?.lat
                        val sLon = sib.lastPosition?.lon ?: sib.place?.lon
                        obsLat == null || obsLon == null || sLat == null || sLon == null ||
                            haversineMeters(obsLat, obsLon, sLat, sLon) <= 25.0
                    }
                }.ifEmpty { listOf(snap) }
                val groupAdapter = if (coincidentSiblings.any { resolveDeviceAdapterSource(it, nowMs) == "USB_WIFI" }) "USB_WIFI" else snapAdapter
                val groupGraphAdapter = calibratedGraphAdapterSource(groupAdapter)
                val coincidentNormRssi: Int? = coincidentSiblings
                    .filter { it.rssiMeasured && it.rawRssi > -127 }
                    .maxOfOrNull {
                        normalizeWifiSignalDbForAdapter(
                            rawRssiDbm = it.rawRssi,
                            adapterSource = resolveDeviceAdapterSource(it, nowMs),
                            freqMhz = it.advert?.wifi?.frequencyMhz,
                            mac = KokohoSignatures.normalizeMac(it.mac),
                            nowMs = nowMs
                        )
                    } ?: snapNormRssi
                val coincidentSeenAtMs = snap.lastSeen
                if (coincidentNormRssi != null) {
                    updatePeakCpaAnchor(
                        key = "hw:mac:$groupKey",
                        obsLat = obsLat,
                        obsLon = obsLon,
                        normalizedDb = coincidentNormRssi,
                        estRadiusM = estimateRssiDistanceMeters(coincidentNormRssi),
                        obsTsMs = coincidentSeenAtMs
                    )
                    updatePeakCpaAnchor(
                        key = groupUuidForStationary,
                        obsLat = obsLat,
                        obsLon = obsLon,
                        normalizedDb = coincidentNormRssi,
                        estRadiusM = estimateRssiDistanceMeters(coincidentNormRssi),
                        obsTsMs = coincidentSeenAtMs
                    )
                }
                if (isFacilityGroup) {
                    val baseSummary = ouiSig?.label ?: bySsid?.second ?: "${KokohoSignatures.tacticalAgencyShortLabel(resolvedRouterAgencyEnum)} Facility"
                    val ssidSuffix = effectiveRouterSsid?.takeIf { it.isNotBlank() && !baseSummary.contains(it, ignoreCase = true) }
                        ?.let { " · $it" }.orEmpty()
                    facilityFallbacksByGroupKey[groupKey] = LocalFacilityFallback(
                        groupKey = groupKey,
                        agency = resolvedRouterAgencyEnum,
                        summary = "$baseSummary$ssidSuffix",
                        ssid = effectiveRouterSsid,
                        confidence = max(ouiSig?.confidence ?: 88, 88),
                        rssiDbm = coincidentNormRssi ?: -85,
                        sightings = coincidentSiblings.maxOfOrNull { it.sightings } ?: snap.sightings,
                        lastSeenMs = coincidentSeenAtMs,
                        lat = obsLat,
                        lon = obsLon
                    )
                }
                val groupWitness = KokohoSignatures.getWitnessReport(
                    context,
                    groupUuidForStationary,
                    approvedOnly = false
                )
                val isConfirmed = !isRouterExonerated && (
                    routerAuthority != null ||
                        confirmedRouterAgency != null ||
                        (groupWitness != null && KokohoSignatures.hasConfirmingReport(groupWitness)) ||
                        KokohoSignatures.isConfirmedHardwareFacet("hw:mac:$groupKey") ||
                        KokohoSignatures.isConfirmedHardwareFacet("hw:mac:$normMac")
                    )
                val hasColocatedTacticalKit = preindexedTacticalKits.any { tk ->
                    tk.groupKey != groupKey &&
                        abs(tk.snap.lastSeen - coincidentSeenAtMs) <= 15_000L &&
                        (obsLat == null || obsLon == null || tk.lat == null || tk.lon == null ||
                            haversineMeters(obsLat, obsLon, tk.lat, tk.lon) <= 80.0)
                }
                // Replay any spatially distinct raw readings buffered in DeviceRegistry since the last
                // evaluation tick so kokoho-graph receives full 2D geometry without legacy Locator.kt.
                if (directTargetLat == null && directTargetLon == null && snap.rawSpatialReadings.size >= 2) {
                    for (r in snap.rawSpatialReadings) {
                        if (r.time >= coincidentSeenAtMs) continue
                        val rNorm = normalizeWifiSignalDbForAdapter(
                            rawRssiDbm = r.rssi,
                            adapterSource = groupAdapter,
                            freqMhz = snap.advert?.wifi?.frequencyMhz,
                            mac = normMac,
                            nowMs = r.time
                        )
                        obsBatch += KokohoGraphBridge.Observation(
                            timestampMs = r.time.coerceAtLeast(1L),
                            emitterKey = "hw:mac:$canonRouterMac",
                            emitterKind = if (isFacilityGroup) KokohoGraphBridge.EmitterKind.FACILITY_ANCHOR else KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                            lat = null,
                            lon = null,
                            rssiDbm = rNorm,
                            uncertaintyM = null,
                            observerLat = r.lat,
                            observerLon = r.lon,
                            ssid = effectiveRouterSsid,
                            labelHint = snap.vendor ?: ouiSig?.label ?: bySsid?.second,
                            claimedWhat = if (isFacilityGroup) "FACILITY" else null,
                            exactAgencyCode = finalRouterAgency,
                            isValidatorConfirmed = isConfirmed,
                            isStationaryHint = isStaticFamiliar && !isFacilityGroup,
                            deviceTypeHint = if (isFacilityGroup) "Facility AP" else (baseDeviceTypeHint ?: "Fleet Router"),
                            uptimeMs = if (isFacilityGroup) null else uptimeMs?.takeIf { (isGenericRouter && !hasColocatedTacticalKit) || it > 48L * 3_600_000L },
                            isOpenWifi = if (isFacilityGroup) false else isOpenWifi,
                            observerSpeedMps = observerSpeedMps,
                            adapterSource = groupGraphAdapter
                        )
                    }
                }
                obsBatch += KokohoGraphBridge.Observation(
                    timestampMs = coincidentSeenAtMs,
                    emitterKey = "hw:mac:$canonRouterMac",
                    emitterKind = if (isFacilityGroup) KokohoGraphBridge.EmitterKind.FACILITY_ANCHOR else KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                    lat = directTargetLat,
                    lon = directTargetLon,
                    rssiDbm = coincidentNormRssi,
                    uncertaintyM = snapUncertM,
                    observerLat = effObsLat,
                    observerLon = effObsLon,
                    ssid = effectiveRouterSsid,
                    labelHint = snap.vendor ?: ouiSig?.label ?: bySsid?.second,
                    claimedWhat = if (isFacilityGroup) "FACILITY" else null,
                    exactAgencyCode = finalRouterAgency,
                    isValidatorConfirmed = isConfirmed,
                    isStationaryHint = isStaticFamiliar && !isFacilityGroup,
                    deviceTypeHint = if (isFacilityGroup) "Facility AP" else (baseDeviceTypeHint ?: "Fleet Router"),
                    uptimeMs = if (isFacilityGroup) null else uptimeMs?.takeIf { (isGenericRouter && !hasColocatedTacticalKit) || it > 48L * 3_600_000L },
                    isOpenWifi = if (isFacilityGroup) false else isOpenWifi,
                    observerSpeedMps = observerSpeedMps,
                    adapterSource = groupGraphAdapter
                )
            }
        }

    }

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
    ) {
        val userLat = userLoc?.latitude
        val userLon = userLoc?.longitude
        for (tpms in org.tucsoncommunity.kokoho.sdr.TpmsLog.current(nowMs)) {
            if (nowMs - tpms.lastSeen > devWindowMs) continue
            if (KokohoSignatures.isOwnVehicleTpms(context, tpms.facetKey)) continue
            val freshLoc = userLoc?.takeIf { abs(nowMs - tpms.lastSeen) <= 5_000L }
            val tLat = tpms.lastLat ?: tpms.firstLat ?: freshLoc?.latitude
            val tLon = tpms.lastLon ?: tpms.firstLon ?: freshLoc?.longitude
            val tpmsAdapter = if (tpms.reading.protocol.equals("BLE", ignoreCase = true)) "BLE" else "SDR_SWEEP"
            obsBatch += KokohoGraphBridge.Observation(
                timestampMs = tpms.lastSeen,
                emitterKey = tpms.facetKey,
                emitterKind = KokohoGraphBridge.EmitterKind.TPMS_SENSOR,
                lat = tLat,
                lon = tLon,
                rssiDbm = tpms.peakSnrDb,
                observerLat = userLat,
                observerLon = userLon,
                labelHint = "${tpms.reading.protocol} ${tpms.reading.id}",
                deviceTypeHint = "TPMS Sensor",
                observerSpeedMps = observerSpeedMps,
                adapterSource = tpmsAdapter
            )
        }

        for (rf in localRfHits) {
            val nacHexStr = rf.p25Nac?.let { "%03X".format(Locale.US, it) }
            val isDodTrunkFreq = dodTrunkActive && rf.freqHz in 406_100_000L..411_000_000L
            val sig = KokohoSignatures.matchFrequency(
                rf.freqHz,
                nacHex = nacHexStr,
                snrDb = rf.peakSnrDb,
                lat = userLat,
                lon = userLon
            )
                ?: KokohoSignatures.matchPublicSafetyMobileUplink(rf.freqHz, rf.peakSnrDb, enabledAgencies = enabled)
                ?: (if (!isDodTrunkFreq) KokohoSignatures.matchCloseRangeFederalBand(
                    rf.freqHz,
                    rf.peakSnrDb,
                    enabledAgencies = enabled,
                    nacHex = nacHexStr,
                    lat = userLat,
                    lon = userLon
                ) else null)
                ?: continue
            if (!sig.isAlertableDirectOrMobile) continue
            if (nacHexStr != null && !sig.nac.isNullOrBlank() && !sig.nac.equals(nacHexStr, ignoreCase = true)) continue
            val isP25Verified = rf.p25 || rf.p25Nac != null
            if (abs(rf.freqHz - 171_250_000L) <= 12_500L && !isP25Verified) continue
            if (sig.role != "AIR_ASSET" && rf.travelSpanM >= 600.0 && (rf.peakSnrDb < 38 || rf.peakSnrDb - rf.minSnrDb < 10)) {
                RadioLog.recordRepeaterBurst(rf.lastSeen)
                continue
            }
            val (rLat, rLon) = resolveRfCoords(rf, userLoc, nowMs)
            val freqMhzStr = String.format(Locale.US, "%.4f MHz", rf.freqHz / 1_000_000.0)
            val resolvedNac = nacHexStr ?: if (rf.p25) (sig.nac ?: "P25") else "ANY"
            obsBatch += KokohoGraphBridge.Observation(
                timestampMs = rf.lastSeen,
                emitterKey = "rf:chan:${rf.freqHz}:$resolvedNac",
                emitterKind = KokohoGraphBridge.EmitterKind.PORTABLE_RADIO,
                lat = rLat,
                lon = rLon,
                rssiDbm = rf.peakSnrDb,
                observerLat = userLat,
                observerLon = userLon,
                labelHint = "${sig.alpha} $freqMhzStr",
                claimedWho = sig.agencyEnum.takeIf {
                    it != KokohoAgency.DHS_INTEROP && it != KokohoAgency.SUSPICIOUS && it != KokohoAgency.UNKNOWN
                }?.id,
                deviceTypeHint = if (sig.role == "AIR_ASSET") "Airband Radio" else "Tactical Radio",
                observerSpeedMps = observerSpeedMps,
                rfRole = sig.role,
                rfRepeatFlag = rf.repeat,
                rfSpanM = rf.travelSpanM,
                rfDynamicRangeDb = (rf.peakSnrDb - rf.minSnrDb).coerceAtLeast(0),
                rfP25Verified = isP25Verified,
                adapterSource = "SDR_SWEEP"
            )
        }

        for (tgRow in SdrRadio.p25Log.rows()) {
            val tgId = tgRow.tg ?: continue
            if (tgRow.inputAt <= 0L || nowMs - tgRow.inputAt > rfWindowMs) continue
            val tgSig = KokohoSignatures.matchTalkgroup(tgId)
            val srcUnit = tgRow.lastSource ?: tgId
            val p25AuthFacets = listOf("rf:rid:$srcUnit", "rf:tg:$tgId")
            val isP25Exonerated = KokohoWitnessStore.isFacetExonerated(context, p25AuthFacets, null, null)
            val p25Authority = if (isP25Exonerated) {
                null
            } else {
                KokohoWitnessStore.lookupConfirmedAuthorityForFacets(context, p25AuthFacets, null, null)
            }
            if (tgSig == null && p25Authority == null) continue
            val resolvedP25Agency = p25Authority?.agencyCode ?: tgSig?.agencyEnum?.takeIf {
                it != KokohoAgency.DHS_INTEROP && it != KokohoAgency.SUSPICIOUS && it != KokohoAgency.UNKNOWN
            }?.id
            val freshP25Loc = userLoc?.takeIf { abs(nowMs - tgRow.inputAt) <= 5_000L }
            // `rf:tg:` carries `NEVER_MERGE` continuity: stamp confirmed agency without collapsing distinct units.
            obsBatch += KokohoGraphBridge.Observation(
                timestampMs = tgRow.inputAt,
                emitterKey = "p25:unit:$srcUnit",
                emitterKind = KokohoGraphBridge.EmitterKind.PORTABLE_RADIO,
                lat = freshP25Loc?.latitude,
                lon = freshP25Loc?.longitude,
                rssiDbm = if (tgRow.inputSnr > 0) tgRow.inputSnr else 25,
                observerLat = userLat,
                observerLon = userLon,
                labelHint = "${tgSig?.label ?: "TG $tgId"} (RID $srcUnit)",
                exactAgencyCode = resolvedP25Agency,
                identifier = "RID $srcUnit",
                isValidatorConfirmed = !isP25Exonerated && p25Authority != null,
                deviceTypeHint = "P25 Portable Radio",
                observerSpeedMps = observerSpeedMps,
                rfRole = "MOBILE_INPUT",
                rfP25Verified = true,
                adapterSource = "SDR_SWEEP"
            )
        }

        for ((rid, fix) in lrrpRadioFixes) {
            if (nowMs - fix.atMs > retentionWindowMs) continue
            val tg = SdrRadio.p25Log.talkgroupOf(rid)
            if (tg != null && KokohoReferenceTables.lookupTalkgroup(tg)?.agencyCode == "IGNORE") continue
            val tgSig = tg?.let { KokohoSignatures.matchTalkgroup(it) }
            val freqSig = fix.hz?.let { KokohoSignatures.matchFrequency(it, includeRepeaters = true) }
            val lrrpAuthFacets = listOfNotNull("rf:rid:$rid", tg?.let { "rf:tg:$it" })
            val isLrrpExonerated = KokohoWitnessStore.isFacetExonerated(context, lrrpAuthFacets, null, null)
            val lrrpAuthority = if (isLrrpExonerated) {
                null
            } else {
                KokohoWitnessStore.lookupConfirmedAuthorityForFacets(context, lrrpAuthFacets, null, null)
            }
            val lrrpAgency = when {
                tgSig != null -> tgSig.agencyEnum
                freqSig != null -> freqSig.agencyEnum
                fix.hz != null && (fix.hz in 162_000_000L..174_000_000L || fix.hz in 406_100_000L..420_000_000L) -> {
                    if (KokohoAgency.FEDERAL in enabled) KokohoAgency.FEDERAL else KokohoAgency.SUSPICIOUS
                }
                fix.hz != null && fix.hz in 769_000_000L..861_000_000L -> defaultLocalLeAgency
                else -> KokohoAgency.SUSPICIOUS
            }
            val finalLrrpAgency = lrrpAuthority?.agencyCode ?: lrrpAgency.takeIf {
                it != KokohoAgency.DHS_INTEROP && it != KokohoAgency.SUSPICIOUS && it != KokohoAgency.UNKNOWN
            }?.id
            val freqHint = fix.hz?.let { String.format(Locale.US, "%.4f MHz", it / 1_000_000.0) }
            val lrrpRadiusM = (fix.pos.radiusM ?: 18.0).coerceIn(10.0, 150.0)
            obsBatch += KokohoGraphBridge.Observation(
                timestampMs = fix.atMs,
                emitterKey = "p25:unit:$rid",
                emitterKind = KokohoGraphBridge.EmitterKind.PORTABLE_RADIO,
                lat = fix.pos.lat,
                lon = fix.pos.lon,
                altM = fix.pos.altitudeM,
                rssiDbm = 45,
                uncertaintyM = lrrpRadiusM,
                observerLat = userLat,
                observerLon = userLon,
                labelHint = listOfNotNull("P25 RID $rid", tg?.let { "TG $it" }, freqHint).joinToString(" "),
                exactAgencyCode = finalLrrpAgency,
                identifier = "RID $rid",
                isValidatorConfirmed = !isLrrpExonerated && lrrpAuthority != null,
                deviceTypeHint = "LRRP GPS Radio",
                observerSpeedMps = observerSpeedMps,
                rfRole = "LRRP_GPS",
                rfP25Verified = true,
                adapterSource = "SDR_SWEEP"
            )
        }

        val allAirCandidates = (evaluated.values + remoteThreats.values)
            .filter { it.isAircraft }
            .distinctBy { it.aircraftHex?.trim()?.uppercase(Locale.US) ?: it.uuid }
        val activeSeenPlanes = PoliceAircraft.all(nowMs)
        for (air in allAirCandidates) {
            val hexKey = air.aircraftHex
                ?.trim()
                ?.uppercase(Locale.US)
                ?.takeIf { it.length == 6 && it.all { c -> c.isDigit() || c in 'A'..'F' } }
                ?: continue
            val exactAirAgency = air.agency.takeIf {
                it != KokohoAgency.SUSPICIOUS && it != KokohoAgency.UNKNOWN && it != KokohoAgency.DHS_INTEROP
            }?.id
            val seenPlane = activeSeenPlanes.firstOrNull { it.plane.hex.equals(hexKey, ignoreCase = true) }?.plane
            val refAir = KokohoReferenceTables.lookupAircraft(hexKey)
                ?: seenPlane?.registration?.let { KokohoReferenceTables.lookupAgencyAircraftByRegistration(it) }
            val resolvedIcaoType = refAir?.icaoType?.takeIf { it.isNotBlank() } ?: seenPlane?.type?.takeIf { it.isNotBlank() }
            val typeMm = KokohoReferenceTables.resolveIcaoTypeMakeModel(resolvedIcaoType)
            val resolvedAirMake = refAir?.make?.takeIf { it.isNotBlank() } ?: typeMm?.first
            val resolvedAirModel = refAir?.model?.takeIf { it.isNotBlank() } ?: typeMm?.second
            val resolvedAirTail = refAir?.registration?.takeIf { it.isNotBlank() && it != "PIA" }
                ?: seenPlane?.registration?.takeIf { it.isNotBlank() }
            val resolvedAirOwner = refAir?.owner?.takeIf { it.isNotBlank() }
                ?: seenPlane?.owner?.takeIf { it.isNotBlank() }
            val combinedMakeModel = listOfNotNull(resolvedAirMake, resolvedAirModel)
                .filter { it.isNotBlank() }
                .joinToString(" ")
                .takeIf { it.isNotBlank() }
            val airAdapter = if (PoliceAircraft.localAt > 0L && abs(air.updatedAtMs - PoliceAircraft.localAt) <= 15_000L) {
                "SDR_SWEEP"
            } else {
                "HUB_PEER"
            }
            val airAuthFacets = listOfNotNull(
                "adsb:icao:$hexKey",
                resolvedAirTail?.let { "adsb:tail:$it" }
            )
            val isAirExonerated = KokohoWitnessStore.isFacetExonerated(context, airAuthFacets, null, air.uuid)
            val airAuthority = if (isAirExonerated) {
                null
            } else {
                KokohoWitnessStore.lookupConfirmedAuthorityForFacets(context, airAuthFacets, null, air.uuid)
            }
            val finalAirAgency = airAuthority?.agencyCode ?: exactAirAgency
            obsBatch += KokohoGraphBridge.Observation(
                timestampMs = air.updatedAtMs,
                emitterKey = "adsb:icao:$hexKey",
                emitterKind = KokohoGraphBridge.EmitterKind.AIRCRAFT_TRANSPONDER,
                lat = if (air.isPinpointed) air.lat else null,
                lon = if (air.isPinpointed) air.lon else null,
                altM = air.altitudeFtAgl?.let { it * 0.3048 },
                uncertaintyM = air.uncertaintyRadiusM.toDouble().coerceAtLeast(25.0),
                headingDeg = air.aircraftTrackDeg,
                speedMps = air.closingVelocityMps,
                observerLat = userLat,
                observerLon = userLon,
                labelHint = air.recurrenceSummary,
                claimedWhat = if (air.isHelicopter) "HELICOPTER" else "FIXED_WING",
                exactAgencyCode = finalAirAgency,
                makeModel = combinedMakeModel,
                identifier = resolvedAirTail ?: "ICAO $hexKey",
                isCircling = air.isCircling,
                isValidatorConfirmed = !isAirExonerated && airAuthority != null,
                observerSpeedMps = observerSpeedMps,
                adapterSource = airAdapter,
                aircraftTail = resolvedAirTail,
                aircraftHex = hexKey,
                aircraftIcaoType = resolvedIcaoType,
                aircraftMake = resolvedAirMake,
                aircraftModel = resolvedAirModel,
                aircraftOwner = resolvedAirOwner
            )
        }

        for (wr in KokohoSignatures.getAllWitnessReports(context)) {
            if (nowMs - wr.updatedAtMs > retentionWindowMs) continue
            val normTarget = KokohoSignatures.normalizeEntityId(wr.entityUuid ?: wr.targetKey)
            if (wr.reportKind.equals("FALSE_POSITIVE", ignoreCase = true)) {
                val (facets, hwId) = peekThreatFacets(context, normTarget)
                val disconfirmKeys = buildList {
                    facets.forEach { add(it) }
                    hwId?.let { add("hw:mac:$it") }
                    if (isEmpty()) add(normTarget)
                }.distinct()
                for (dk in disconfirmKeys) {
                    obsBatch += KokohoGraphBridge.Observation(
                        timestampMs = wr.updatedAtMs.coerceAtLeast(1L),
                        emitterKey = dk,
                        emitterKind = KokohoGraphBridge.EmitterKind.WITNESS_REPORT,
                        lat = wr.lat,
                        lon = wr.lon,
                        isFalsePositive = true
                    )
                }
                continue
            }
            if (!wr.isSighting) continue
            val exactAg = KokohoAgency.fromCode(wr.agencyCode)?.takeIf {
                it != KokohoAgency.UNKNOWN && it != KokohoAgency.SUSPICIOUS
            }?.id
            val makeModel = listOf(wr.vehicleMake.trim(), wr.vehicleModel.trim())
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .takeIf { it.isNotEmpty() }
            if (wr.plateNumber.isNotBlank()) {
                val plateSpec = if (wr.plateState.isNotBlank()) {
                    "${wr.plateState.trim().uppercase(Locale.US)} ${wr.plateNumber.trim().uppercase(Locale.US)}"
                } else {
                    wr.plateNumber.trim().uppercase(Locale.US)
                }
                obsBatch += KokohoGraphBridge.Observation(
                    timestampMs = wr.updatedAtMs.coerceAtLeast(1L),
                    emitterKey = "plate:$plateSpec",
                    emitterKind = KokohoGraphBridge.EmitterKind.LICENSE_PLATE,
                    lat = wr.lat,
                    lon = wr.lon,
                    exactAgencyCode = exactAg,
                    makeModel = makeModel,
                    identifier = plateSpec,
                    isValidatorConfirmed = wr.status.equals("APPROVED", ignoreCase = true)
                )
            } else {
                val wrIsAir = KokohoEntityLedger.isAircraftWitnessRecord(wr)
                obsBatch += KokohoGraphBridge.Observation(
                    timestampMs = wr.updatedAtMs.coerceAtLeast(1L),
                    emitterKey = KokohoSignatures.canonicalWitnessFacetKey(wr.entityUuid ?: wr.targetKey),
                    emitterKind = KokohoGraphBridge.EmitterKind.WITNESS_REPORT,
                    lat = wr.lat,
                    lon = wr.lon,
                    claimedWhat = if (wrIsAir) "AIRCRAFT" else wr.subjectKind.ifBlank { "VEHICLE" },
                    exactAgencyCode = exactAg,
                    exactUnitId = wr.vehicleNumber.takeIf { it.isNotBlank() },
                    makeModel = makeModel,
                    identifier = wr.vehicleNumber.ifBlank { wr.badgeNumber }.takeIf { it.isNotBlank() },
                    isValidatorConfirmed = true
                )
            }
        }

    }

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
    ): SynthesizedGraphConstituents {
            // Synthesize rich typed EvidenceBadges, capabilities, hardwareIdentifier, and local range from constituents
            val richBadges = ArrayList<EvidenceBadge>()
            val richCaps = LinkedHashSet<String>()
            var resolvedRouterGroupMac: String? = null
            var resolvedKitMac: String? = null
            var resolvedDroneMac: String? = null
            var resolvedDroneIdOrMac: String? = null
            var resolvedLrrpRid: Int? = null
            var resolvedAirHex: String? = null
            var bestLocalSsid: String? = null
            var bestLocalRssiDbm: Int? = null
            var bestLocalRfSnrDb: Int? = null
            var bestAttestedOuiConf = 0
            var hasLocalHardwareHit = false
            var latestLocalLat: Double? = null
            var latestLocalLon: Double? = null
            var latestLocalTs = 0L
            var maxSightings = 1
            var exactHardwareGpsRadiusM: Int? = null
            var bestLocatedFit: org.tucsoncommunity.kokoho.detect.Locator.Estimate? = null
            var entityAltFtAgl: Int? = ge.altM?.let { (it * 3.28084).roundToInt() }

            for (rawKey in rawConstituentKeys) {
                val keyTrim = rawKey.trim()
                val keyUp = keyTrim.uppercase(Locale.US)
                val isBareMac = keyUp.length == 17 &&
                    keyUp.count { it == ':' } == 5 &&
                    keyUp.all { it == ':' || it in '0'..'9' || it in 'A'..'F' }
                val bareMacDroneSnap = if (isBareMac && isDroneEntity) {
                    snapshotsByNormMac[keyUp]?.takeIf {
                        KokohoSignatures.isTacticalOrRemoteIdDrone(it.mac, it.name, it.vendor, it.remoteId != null)
                    }
                } else {
                    null
                }
                when {
                    keyUp.startsWith("UAS:MAC:") || bareMacDroneSnap != null -> {
                        val mac = if (bareMacDroneSnap != null) {
                            keyUp
                        } else {
                            KokohoSignatures.normalizeMac(keyTrim.substringAfter("uas:mac:", keyTrim.substringAfter("UAS:MAC:")))
                        }
                        val dSnap = snapshotsByNormMac[mac]
                        val rid = dSnap?.remoteId
                        val dNormRssi = dSnap?.let { normalizeWifiSignalDbForAdapter(it.rssi, resolveDeviceAdapterSource(it, nowMs)) }
                        if (dSnap != null && dNormRssi != null) {
                            hasLocalHardwareHit = true
                            maxSightings = max(maxSightings, dSnap.sightings)
                            bestLocalRssiDbm = max(bestLocalRssiDbm ?: dNormRssi, dNormRssi)
                            if (rid?.latitude != null && rid.longitude != null) {
                                exactHardwareGpsRadiusM = min(exactHardwareGpsRadiusM ?: 20, 20)
                            }
                            if (entityAltFtAgl == null) {
                                entityAltFtAgl = (rid?.heightM ?: rid?.altitudeGeoM)?.let { (it * 3.28084).roundToInt().coerceAtLeast(0) }
                            }
                        }
                        resolvedDroneMac = mac
                        resolvedDroneIdOrMac = rid?.uasId?.takeIf { it.isNotBlank() } ?: mac
                        val droneName = resolveDroneRidLabel(rid?.uasId) ?: dSnap?.vendor ?: "Tactical sUAS"
                        val rssiNote = dNormRssi?.let { " ($it dBm)" }.orEmpty()
                        richBadges += EvidenceBadge(
                            kind = if (rid != null) "REMOTE_ID_UAS" else "TACTICAL_DRONE_OUI",
                            facetKey = "uas:mac:$mac",
                            detail = "$droneName$rssiNote",
                            weight = 0.92,
                            lastSeenMs = dSnap?.lastSeen ?: ge.lastSeenMs
                        )
                    }
                    keyUp.startsWith("UAS:CTRL:") -> {
                        if (ge.operatorLat != null && ge.operatorLon != null) {
                            val opLatStr = "%.5f".format(Locale.US, ge.operatorLat)
                            val opLonStr = "%.5f".format(Locale.US, ge.operatorLon)
                            richBadges += EvidenceBadge(
                                kind = "REMOTE_ID_OP",
                                facetKey = "uas:op:$opLatStr,$opLonStr",
                                detail = "Pilot GPS: $opLatStr, $opLonStr",
                                weight = 0.80,
                                lastSeenMs = ge.lastSeenMs
                            )
                        }
                    }
                    keyUp.startsWith("HW:MAC:") ||
                        (keyUp.startsWith("HW:KIT:") && !keyUp.startsWith("HW:KIT:TPMS:")) ||
                        isBareMac -> {
                        val rawMacPart = when {
                            keyUp.startsWith("HW:MAC:") -> keyTrim.substring(7)
                            keyUp.startsWith("HW:KIT:") -> keyTrim.substring(7).substringAfter(':')
                            else -> keyTrim
                        }
                        val mac = KokohoSignatures.normalizeMac(rawMacPart)
                        val groupKey = KokohoSignatures.routerRadioGroupKey(mac)
                        val snap = snapshotsByNormMac[mac] ?: snapshotsByGroup[groupKey]?.maxByOrNull { it.rssi }
                        val bleKind = snap?.let { KokohoSignatures.classifyBleTacticalPayload(it.advert) }
                        val snapUpSince = snap?.upSince ?: snap?.advert?.wifi?.upSince
                        val snapUptimeMs = if (snap != null && snapUpSince != null && snap.lastSeen > snapUpSince) {
                            snap.lastSeen - snapUpSince
                        } else {
                            null
                        }
                        if (snap != null && KokohoSignatures.isHiddenWifiAxonOuiInfra(
                                mac,
                                snap.source,
                                snap.name,
                                snap.advert,
                                snap.sources,
                                uptimeMs = snapUptimeMs
                            )
                        ) {
                            continue
                        }
                        val isKit = keyUp.startsWith("HW:KIT:") || bleKind != null || KokohoSignatures.isCompanionKitDevice(mac, snap?.name, snap?.vendor, snap?.advert)
                        val sNormRssi = snap?.takeIf { it.rssiMeasured && it.rssi > -127 }
                            ?.let { normalizeWifiSignalDbForAdapter(it.rssi, resolveDeviceAdapterSource(it, nowMs)) }
                        if (snap != null) {
                            hasLocalHardwareHit = true
                            maxSightings = max(maxSightings, snap.sightings)
                            if (sNormRssi != null) {
                                bestLocalRssiDbm = max(bestLocalRssiDbm ?: sNormRssi, sNormRssi)
                            }
                            val sLat = snap.broadcast?.lat ?: snap.lastPosition?.lat ?: snap.bestPosition?.lat
                            val sLon = snap.broadcast?.lon ?: snap.lastPosition?.lon ?: snap.bestPosition?.lon
                            if (sLat != null && sLon != null && snap.lastSeen >= latestLocalTs) {
                                latestLocalLat = sLat
                                latestLocalLon = sLon
                                latestLocalTs = snap.lastSeen
                            }
                            if (snap.broadcast != null) {
                                exactHardwareGpsRadiusM = min(exactHardwareGpsRadiusM ?: 15, 15)
                            }
                        }
                        if (isKit) {
                            resolvedKitMac = resolvedKitMac ?: mac
                            val isPrinter = bleKind == KokohoSignatures.BleTacticalKind.ZEBRA_PRINTER ||
                                KokohoSignatures.isZebraCitationPrinter(mac, snap?.name, snap?.vendor)
                            val isRandomStaticBle = (snap == null || snap.advert?.isBle == true) &&
                                KokohoSignatures.isRandomStaticBleMac(mac)
                            val isPortableRadio = !isRandomStaticBle && (
                                bleKind == KokohoSignatures.BleTacticalKind.MOTOROLA_RADIO ||
                                    (!isPrinter && MOTOROLA_APX_PORTABLE_REGEX.containsMatchIn("${snap?.name.orEmpty()} ${snap?.vendor.orEmpty()}"))
                                )
                            val isPatrolMdt = !isPrinter && !isPortableRadio &&
                                KokohoSignatures.isPatrolMdtDevice(mac, snap?.name, snap?.vendor)
                            val isBodycam = !isPrinter && !isPortableRadio && !isPatrolMdt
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
                            richCaps += capLabel
                            val rssiNote = sNormRssi?.let { " · $it dBm" }.orEmpty()
                            richBadges += EvidenceBadge(
                                kind = kindTag,
                                facetKey = "$facetPrefix:$mac",
                                detail = "${snap?.name ?: snap?.vendor ?: capLabel} ($mac$rssiNote)",
                                weight = 0.78,
                                lastSeenMs = snap?.lastSeen ?: ge.lastSeenMs
                            )
                            if (bestLocalSsid == null && !snap?.name.isNullOrBlank()) {
                                bestLocalSsid = snap?.name
                            }
                        } else {
                            resolvedRouterGroupMac = resolvedRouterGroupMac ?: groupKey
                            val groupSnaps = snapshotsByGroup[groupKey].orEmpty()
                            for (gs in groupSnaps) {
                                maxSightings = max(maxSightings, gs.sightings)
                                if (gs.rssiMeasured && gs.rssi > -127) {
                                    val gsNormRssi = normalizeWifiSignalDbForAdapter(gs.rssi, resolveDeviceAdapterSource(gs, nowMs))
                                    bestLocalRssiDbm = max(bestLocalRssiDbm ?: gsNormRssi, gsNormRssi)
                                }
                                val gsOui = KokohoSignatures.matchOui(gs.mac, gs.name)
                                if (gsOui != null && !KokohoSignatures.isGenericUnmarkedFleetRouter(gs.mac, gs.name)) {
                                    bestAttestedOuiConf = max(bestAttestedOuiConf, gsOui.confidence)
                                }
                                if (!gs.name.isNullOrBlank() && (bestLocalSsid == null || !KokohoSignatures.isGenericUnmarkedFleetRouter(gs.mac, gs.name))) {
                                    bestLocalSsid = gs.name
                                }
                            }
                            val ouiLabel = KokohoSignatures.matchOui(mac, bestLocalSsid)?.label ?: snap?.vendor ?: "Fleet Router"
                            val rssiNote = bestLocalRssiDbm?.let { " · $it dBm" }.orEmpty()
                            val ssidNote = bestLocalSsid?.takeIf { !ouiLabel.contains(it, ignoreCase = true) }?.let { " · $it" }.orEmpty()
                            richBadges += EvidenceBadge(
                                kind = "WIFI_BLE_OUI",
                                facetKey = "hw:mac:$groupKey",
                                detail = "$ouiLabel$ssidNote ($groupKey$rssiNote)",
                                weight = 0.78,
                                lastSeenMs = snap?.lastSeen ?: ge.lastSeenMs
                            )
                        }
                    }
                    keyUp.startsWith("P25:UNIT:") || keyUp.startsWith("RF:RID:") -> {
                        val ridNum = keyTrim.substringAfterLast(':').trim().toIntOrNull()
                        val lrrpFix = ridNum?.let { lrrpRadioFixes[it] }
                        if (lrrpFix != null) {
                            resolvedLrrpRid = ridNum
                            hasLocalHardwareHit = true
                            val radM = (lrrpFix.pos.radiusM?.roundToInt() ?: 18).coerceIn(10, 150)
                            exactHardwareGpsRadiusM = min(exactHardwareGpsRadiusM ?: radM, radM)
                            richCaps += "Tactical RF"
                            richCaps += "LRRP GPS"
                            richBadges += EvidenceBadge(
                                kind = "P25_LRRP_GPS",
                                facetKey = "rf:rid:$ridNum",
                                detail = "LRRP GPS RID $ridNum (${"%.5f".format(Locale.US, lrrpFix.pos.lat)}, ${"%.5f".format(Locale.US, lrrpFix.pos.lon)} ±${radM}m)",
                                weight = 0.96,
                                lastSeenMs = lrrpFix.atMs
                            )
                        } else {
                            hasLocalHardwareHit = true
                            richCaps += "Tactical RF"
                            richBadges += EvidenceBadge(
                                kind = "P25_UNIT",
                                facetKey = if (ridNum != null) "rf:rid:$ridNum" else keyTrim,
                                detail = "P25 Unit ${keyTrim.substringAfterLast(':')}",
                                weight = 0.85,
                                lastSeenMs = ge.lastSeenMs
                            )
                        }
                    }
                    keyUp.startsWith("RF:CHAN:") -> {
                        val hzPart = keyTrim.removePrefix("rf:chan:").removePrefix("RF:CHAN:").substringBefore(':').toLongOrNull()
                        val rfEntry = hzPart?.let { hz -> localRfByHz[hz] }
                        if (rfEntry != null) {
                            hasLocalHardwareHit = true
                            bestLocalRfSnrDb = max(bestLocalRfSnrDb ?: rfEntry.peakSnrDb, rfEntry.peakSnrDb)
                        }
                        val sig = hzPart?.let { KokohoSignatures.matchFrequency(it, snrDb = rfEntry?.peakSnrDb ?: 35) }
                        val freqLabel = hzPart?.let { String.format(Locale.US, "%.4f MHz", it / 1_000_000.0) } ?: keyTrim
                        richCaps += "Tactical RF"
                        richBadges += EvidenceBadge(
                            kind = "RF_${sig?.mode ?: "P25"}",
                            facetKey = keyTrim,
                            detail = "${sig?.alpha ?: "Tactical RF"} ($freqLabel${rfEntry?.let { " · ${it.peakSnrDb} dB SNR" }.orEmpty()})",
                            weight = 0.74,
                            lastSeenMs = rfEntry?.lastSeen ?: ge.lastSeenMs
                        )
                    }
                    keyUp.startsWith("HW:KIT:TPMS:") -> {
                        richCaps += "Vehicle TPMS"
                        richBadges += EvidenceBadge(
                            kind = "TPMS_CHASSIS",
                            facetKey = keyTrim,
                            detail = "Vehicle TPMS (${keyTrim.removePrefix("hw:kit:tpms:")})",
                            weight = 0.72,
                            lastSeenMs = ge.lastSeenMs
                        )
                    }
                    keyUp.startsWith("PLATE:") -> {
                        val plateText = keyTrim.substringAfter(':')
                        richBadges += EvidenceBadge(
                            kind = "LICENSE_PLATE",
                            facetKey = keyTrim,
                            detail = "Plate $plateText",
                            weight = 0.94,
                            lastSeenMs = ge.lastSeenMs
                        )
                    }
                    keyUp.startsWith("ADSB:ICAO:") -> {
                        val hex = keyTrim.substringAfterLast(':').trim().removePrefix("~").uppercase(Locale.US)
                        if (hex.length == 6 && hex.all { it.isDigit() || it in 'A'..'F' }) {
                            resolvedAirHex = hex
                            val localSeen = org.tucsoncommunity.kokoho.online.PoliceAircraft.current(hex, nowMs)
                            if (localSeen != null) {
                                hasLocalHardwareHit = true
                                val airSeenTs = max(
                                    org.tucsoncommunity.kokoho.online.PoliceAircraft.localAt,
                                    org.tucsoncommunity.kokoho.online.PoliceAircraft.latestAt
                                ).takeIf { it > 0L } ?: ge.lastSeenMs
                                latestLocalLat = localSeen.plane.lat
                                latestLocalLon = localSeen.plane.lon
                                latestLocalTs = airSeenTs
                                val airRad = if (localSeen.plane.nonIcaoTisb) 60 else 25
                                exactHardwareGpsRadiusM = min(exactHardwareGpsRadiusM ?: airRad, airRad)
                            }
                        }
                        richBadges += EvidenceBadge(
                            kind = "ADSB_AIR",
                            facetKey = "adsb:icao:$hex",
                            detail = "ICAO $hex",
                            weight = 0.95,
                            lastSeenMs = ge.lastSeenMs
                        )
                    }
                    keyUp.startsWith("WITNESS:") -> {
                        val canonW = KokohoSignatures.canonicalWitnessFacetKey(keyTrim)
                        val wRec = KokohoSignatures.getWitnessReport(context, canonW, approvedOnly = false)
                        richBadges += EvidenceBadge(
                            kind = "WITNESS_REPORT",
                            facetKey = canonW,
                            detail = wRec?.notes?.ifBlank { null } ?: "Field Witness Report",
                            weight = 0.95,
                            lastSeenMs = wRec?.updatedAtMs ?: ge.lastSeenMs
                        )
                    }
                    else -> {
                        richBadges += EvidenceBadge(
                            kind = "GRAPH_EMITTER",
                            facetKey = keyTrim,
                            detail = "${ge.derivedCard.whatResolution} ($keyTrim)",
                            weight = 0.80,
                            lastSeenMs = ge.lastSeenMs
                        )
                    }
                }
            }
            val isFacilityEntity = !isAirEntity && !isDroneEntity && (
                whatUp == "FACILITY" ||
                    ge.derivedCard.subjectKindHint.equals("FACILITY", ignoreCase = true) ||
                    (resolvedRouterGroupMac != null && KokohoSignatures.isFacilityCandidate(resolvedRouterGroupMac, bestLocalSsid ?: ge.displayTitle)) ||
                    rawConstituentKeys.any { k ->
                        val m = k.removePrefix("hw:mac:").removePrefix("HW:MAC:")
                        m.length == 17 && KokohoSignatures.isFacilityCandidate(m, bestLocalSsid ?: ge.displayTitle)
                    }
                )
            if (isFacilityEntity) {
                richCaps.removeIf { it.contains("TPMS", ignoreCase = true) }
            }
            val dedupedRichBadges = richBadges
                .distinctBy { it.facetKey }
                .let { list ->
                    if (isFacilityEntity) {
                        list.filterNot { it.kind == "TPMS_CHASSIS" || it.facetKey.startsWith("hw:kit:tpms:", ignoreCase = true) }
                    } else {
                        list
                    }
                }
            val effectiveWhatCode = if (isFacilityEntity) "FACILITY" else ge.whatCode
            return SynthesizedGraphConstituents(
                richCaps = richCaps,
                dedupedRichBadges = dedupedRichBadges,
                resolvedRouterGroupMac = resolvedRouterGroupMac,
                resolvedKitMac = resolvedKitMac,
                resolvedDroneMac = resolvedDroneMac,
                resolvedDroneIdOrMac = resolvedDroneIdOrMac,
                resolvedLrrpRid = resolvedLrrpRid,
                resolvedAirHex = resolvedAirHex,
                bestLocalSsid = bestLocalSsid,
                bestLocalRssiDbm = bestLocalRssiDbm,
                bestLocalRfSnrDb = bestLocalRfSnrDb,
                bestAttestedOuiConf = bestAttestedOuiConf,
                hasLocalHardwareHit = hasLocalHardwareHit,
                latestLocalLat = latestLocalLat,
                latestLocalLon = latestLocalLon,
                latestLocalTs = latestLocalTs,
                maxSightings = maxSightings,
                exactHardwareGpsRadiusM = exactHardwareGpsRadiusM,
                bestLocatedFit = bestLocatedFit,
                entityAltFtAgl = entityAltFtAgl,
                isFacilityEntity = isFacilityEntity,
                effectiveWhatCode = effectiveWhatCode
            )
    }

}
