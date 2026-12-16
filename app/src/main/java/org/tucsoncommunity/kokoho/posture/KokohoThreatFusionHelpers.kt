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
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.PeakCpaAnchor
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.USB_WIFI_GAIN_OFFSET_DB
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.spatialHistory
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.triangulationCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.coMovingState
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastHeardByLocalHardwareAtMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.priorPeakRssiByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.firstObsCoordsByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.settledGraphCoordsByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peakCpaByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.graphToPostureUuidMap
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.disconfirmedLocalUuids
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastEvaluateNowMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.latestSnapshot
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.latestSnapshotWindow
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.LIVE_AIRCRAFT_HEAD_MAX_AGE_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.UNLOCATED_LOCAL_CACHE_TTL_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.SUSPICIOUS_TRANSIENT_EVICT_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MONITOR_GROUND_NEARBY_MAX_CENTER_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MONITOR_STALE_GROUND_NEARBY_MAX_CENTER_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MONITOR_UNCORROBORATED_LOCAL_MAX_AGE_MS
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MONITOR_AIR_RF_NEARBY_MAX_EDGE_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MONITOR_AIR_RF_NEARBY_MAX_CENTER_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isGenericDroneLabel
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.bearingDeg

/**
 * Threat unification keys, adapter signal normalization, local threat fusion/upsert, CPA peak
 * anchoring, RF-only/pass-by heuristics, stationary Wi-Fi eviction, and monitor proximity gates.
 */
object KokohoThreatFusionHelpers {
    /**
     * Maps raw adapter RSSI onto phone-equivalent calibrated dBm:
     * - For `USB_WIFI`, prefers a direct concurrent (`<= 4s`) phone-internal Wi-Fi RSSI for the same
     *   [mac] when available; otherwise subtracts the live per-adapter/per-band gain offset tracked by
     *   [org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator] (falling back to the cold-start prior).
     * - All other sources (`INTERNAL_WIFI`, `BLE`, `CALIBRATED_WIFI`, `SDR_SWEEP`) pass through unchanged.
     */
    fun normalizeWifiSignalDbForAdapter(
        rawRssiDbm: Int,
        adapterSource: String?,
        freqMhz: Int? = null,
        mac: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        if (!adapterSource.equals("USB_WIFI", ignoreCase = true)) {
            return rawRssiDbm
        }
        val directInternal = mac?.let {
            org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.recentInternalRssi(it, nowMs)
        }
        if (directInternal != null) {
            return directInternal.coerceIn(-108, -20)
        }
        return org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.normalizeUsbWifiRssi(
            rawUsbRssiDbm = rawRssiDbm,
            freqMhz = freqMhz,
            nowMs = nowMs
        )
    }

    /**
     * Returns the adapter source tag to pass into `kokoho-graph` and Hub ingest after Android has
     * ALREADY normalized `USB_WIFI` RSSI via [normalizeWifiSignalDbForAdapter], preventing the legacy
     * double-subtraction bug where `kokoho-graph` subtracted `-10 dB` a second time.
     */
    fun calibratedGraphAdapterSource(rawAdapterSource: String?): String {
        val s = rawAdapterSource?.trim().orEmpty()
        return if (s.equals("USB_WIFI", ignoreCase = true)) "CALIBRATED_WIFI" else s.ifEmpty { "INTERNAL_WIFI" }
    }

    fun resolveDeviceAdapterSource(
        snap: DeviceRegistry.Snapshot,
        nowMs: Long = snap.lastSeen
    ): String {
        val normMac = KokohoSignatures.normalizeMac(snap.mac)
        // Prefer the true latest radio that produced the most recent sample for this MAC so an
        // internal phone Wi-Fi reading is NEVER mis-tagged as USB_WIFI just because USB heard it earlier.
        val latest = org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.latestRadioSource(normMac, nowMs)
            ?: org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.latestRadioSource(snap.mac, nowMs)
        if (latest != null) {
            return when (latest) {
                org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.RadioSource.INTERNAL_WIFI -> "INTERNAL_WIFI"
                org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.RadioSource.USB_WIFI -> "USB_WIFI"
                org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.RadioSource.BLE -> "BLE"
            }
        }
        if (snap.source == org.tucsoncommunity.kokoho.detect.Advert.Source.BLE &&
            org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI !in snap.sources
        ) {
            return "BLE"
        }
        val usbHeard = org.tucsoncommunity.kokoho.usb.HeardBy.usb.recent(snap.mac, nowMs) ||
            org.tucsoncommunity.kokoho.usb.HeardBy.usb.recent(normMac, nowMs) ||
            org.tucsoncommunity.kokoho.usb.HeardBy.tag(snap.mac, snap.source, snap.name).contains("USB", ignoreCase = true) ||
            snap.facts.any { (k, v) -> k.contains("USB", ignoreCase = true) || v.contains("USB", ignoreCase = true) }
        if (usbHeard) return "USB_WIFI"
        return "INTERNAL_WIFI"
    }

    fun snapshotUptimeMs(snap: DeviceRegistry.Snapshot): Long? {
        val up = snap.upSince ?: snap.advert?.wifi?.upSince
        return if (up != null && snap.lastSeen >= up) (snap.lastSeen - up) else null
    }

    /**
     * Canonical unit-identity facet keys (`hw:mac:<groupKey>`, `hw:kit:*`, `kitmac:*`, `uas:mac:*`, `adsb:icao:*`)
     * used to unify remote Hub ThreatObjects/checkpoints with local entities without merging shared RF channels.
     */
    fun canonicalUnificationKeys(
        facets: Iterable<String>,
        hardwareIdentifier: String? = null,
        aircraftHex: String? = null
    ): Set<String> {
        val out = LinkedHashSet<String>()
        fun absorb(raw: String?) {
            val t = raw?.trim().orEmpty()
            if (t.isEmpty()) return
            when {
                t.startsWith("hw:mac:", ignoreCase = true) -> {
                    val mac = KokohoSignatures.normalizeMac(t.substringAfter("hw:mac:").substringAfter("HW:MAC:"))
                    if (mac.length == 17 && mac.count { it == ':' } == 5) {
                        out += "hw:mac:${KokohoSignatures.routerRadioGroupKey(mac)}"
                        out += "kitmac:$mac"
                    }
                }
                t.startsWith("hw:kit:tpms:", ignoreCase = true) || t.startsWith("tpms:", ignoreCase = true) -> {
                    KokohoSignatures.canonicalTpmsFacetKey(t)?.let { out += it }
                }
                t.startsWith("hw:kit:", ignoreCase = true) -> {
                    val canonKit = KokohoSignatures.canonicalFacetKey(t)
                    val after = canonKit.removePrefix("hw:kit:")
                    val kind = after.substringBefore(':').lowercase(Locale.US)
                    val idPart = after.substringAfter(':', "")
                    val mac = KokohoSignatures.normalizeMac(idPart)
                    if (mac.length == 17 && mac.count { it == ':' } == 5) {
                        out += "hw:kit:$kind:$mac"
                        out += "kitmac:$mac"
                    } else if (idPart.isNotEmpty()) {
                        out += "hw:kit:$kind:${idPart.uppercase(Locale.US)}"
                    }
                }
                t.length == 17 && t.count { it == ':' } == 5 -> {
                    val mac = KokohoSignatures.normalizeMac(t)
                    if (mac.length == 17 && mac.count { it == ':' } == 5) {
                        out += "kitmac:$mac"
                    }
                }
                t.startsWith("uas:id:", ignoreCase = true) ||
                    t.startsWith("uas:rid:", ignoreCase = true) ||
                    t.startsWith("uas:sn:", ignoreCase = true) ||
                    t.startsWith("uas:mac:id:", ignoreCase = true) -> {
                    val sn = t.substringAfterLast(':').trim().filter { it.isLetterOrDigit() }.uppercase(Locale.US)
                    if (sn.length >= 6) {
                        out += "uas:id:$sn"
                    }
                }
                t.startsWith("uas:mac:", ignoreCase = true) || t.startsWith("DRONE:", ignoreCase = true) -> {
                    val rest = t.substringAfter(':')
                    val subRest = if (rest.startsWith("mac:", ignoreCase = true)) rest.substring(4) else rest
                    val mac = KokohoSignatures.normalizeMac(subRest)
                    if (mac.length == 17 && mac.count { it == ':' } == 5) {
                        out += "uas:mac:$mac"
                    }
                }
                t.startsWith("adsb:icao:", ignoreCase = true) || t.startsWith("ICAO:", ignoreCase = true) -> {
                    val hex = t.substringAfterLast(':').trim().removePrefix("~").uppercase(Locale.US)
                    if (hex.length == 6 && hex.all { it.isDigit() || it in 'A'..'F' }) {
                        out += "adsb:icao:$hex"
                    }
                }
                t.startsWith("witness:", ignoreCase = true) -> {
                    val canonW = KokohoSignatures.canonicalWitnessFacetKey(t)
                    out += canonW
                    val wid = canonW.removePrefix("witness:")
                    if (wid.isNotEmpty()) {
                        out += "witnessid:$wid"
                    }
                }
                else -> {
                    val maybeMac = KokohoSignatures.normalizeMac(t)
                    if (maybeMac.length == 17 && maybeMac.count { it == ':' } == 5) {
                        out += "hw:mac:${KokohoSignatures.routerRadioGroupKey(maybeMac)}"
                        if (KokohoSignatures.isCompanionKitDevice(maybeMac, null, null)) {
                            out += "kitmac:$maybeMac"
                        }
                    } else if (t.contains("ICAO ", ignoreCase = true)) {
                        val hex = t.substringAfter("ICAO ").trim().removePrefix("~").takeWhile { it.isLetterOrDigit() }.uppercase(Locale.US)
                        if (hex.length == 6 && hex.all { it.isDigit() || it in 'A'..'F' }) {
                            out += "adsb:icao:$hex"
                        }
                    }
                }
            }
        }
        facets.forEach(::absorb)
        absorb(hardwareIdentifier)
        aircraftHex?.trim()?.removePrefix("~")?.uppercase(Locale.US)?.takeIf { it.length == 6 && it.all { c -> c.isDigit() || c in 'A'..'F' } }?.let {
            out += "adsb:icao:$it"
        }
        return out
    }

    fun canonicalUnificationKeys(threat: EvaluatedThreat): Set<String> {
        val extraWitness = if (threat.evidenceSources.any { it.facetKey.startsWith("witness:", ignoreCase = true) }) {
            listOf(KokohoSignatures.canonicalWitnessFacetKey(threat.uuid))
        } else {
            emptyList()
        }
        val extraDroneId = if (threat.isDrone || threat.agency == KokohoAgency.DRONE || threat.whatCode.equals("DRONE", ignoreCase = true)) {
            listOfNotNull(
                threat.hardwareIdentifier?.trim()?.takeIf { !it.contains(':') && it.length in 8..24 }?.let { "uas:id:$it" },
                threat.derivedCard?.derivedIdentifier?.trim()?.takeIf { !it.contains(':') && it.length in 8..24 }?.let { "uas:id:$it" }
            )
        } else {
            emptyList()
        }
        return canonicalUnificationKeys(
            facets = threat.evidenceSources.map { it.facetKey } +
                threat.derivedCard?.constituentEmitterKeys.orEmpty() +
                threat.derivedCard?.evidenceDescriptors?.map { it.facetKey }.orEmpty() +
                extraDroneId +
                extraWitness,
            hardwareIdentifier = threat.hardwareIdentifier,
            aircraftHex = threat.aircraftHex
        )
    }

    /**
     * Returns true when any active local entity in [localThreatCache] or [latestSnapshot] shares a
     * canonical hardware/identity facet key with [canonKeys] within [windowMs] (`<= 15 min` default).
     */
    internal fun hasOverlappingActiveLocalEntity(
        canonKeys: Set<String>,
        eventTsMs: Long,
        windowMs: Long = 15 * 60_000L
    ): Boolean {
        if (canonKeys.isEmpty()) return false
        for (local in localThreatCache.values) {
            if (local.isAircraft) continue
            if (eventTsMs > 0L && local.updatedAtMs > 0L && abs(local.updatedAtMs - eventTsMs) > windowMs) continue
            val lKeys = canonicalUnificationKeys(local)
            if (lKeys.any { it in canonKeys }) return true
        }
        val snapThreats = latestSnapshot?.activeThreats.orEmpty()
        for (local in snapThreats) {
            if (local.isAircraft) continue
            if (eventTsMs > 0L && local.updatedAtMs > 0L && abs(local.updatedAtMs - eventTsMs) > windowMs) continue
            val lKeys = canonicalUnificationKeys(local)
            if (lKeys.any { it in canonKeys }) return true
        }
        return false
    }


    internal fun updatePeakCpaAnchor(
        key: String,
        obsLat: Double?,
        obsLon: Double?,
        normalizedDb: Int,
        estRadiusM: Int,
        obsTsMs: Long,
        isCoMoving: Boolean = false
    ): PeakCpaAnchor? {
        if (obsLat == null || obsLon == null) return peakCpaByUuid[key]
        val prev = peakCpaByUuid[key]
        if (prev == null) {
            val fresh = PeakCpaAnchor(obsLat, obsLon, normalizedDb, estRadiusM, obsTsMs)
            peakCpaByUuid[key] = fresh
            return fresh
        }
        val distM = haversineMeters(prev.lat, prev.lon, obsLat, obsLon)
        val shouldReplace = when {
            isCoMoving -> true
            normalizedDb > prev.peakNormalizedDb -> true
            normalizedDb >= prev.peakNormalizedDb - 2 && abs(obsTsMs - prev.timestampMs) <= 6_000L && distM <= 35.0 -> true
            distM > 450.0 && (obsTsMs - prev.timestampMs) >= 30_000L && normalizedDb >= prev.peakNormalizedDb - 3 -> true
            else -> false
        }
        if (shouldReplace) {
            val updated = PeakCpaAnchor(
                lat = obsLat,
                lon = obsLon,
                peakNormalizedDb = max(prev.peakNormalizedDb, normalizedDb),
                radiusM = if (distM <= 80.0) min(prev.radiusM, estRadiusM) else estRadiusM,
                timestampMs = obsTsMs
            )
            peakCpaByUuid[key] = updated
            return updated
        }
        return prev
    }

    /**
     * Fuses a newly evaluated local or fused threat into [evaluated] and [localThreatCache].
     * When a Hub ThreatObject already exists for the same UUID, server-derived coordinates, tighter
     * uncertainty radii, and additional witness/peer evidence are preserved non-recurrently rather
     * than skipped or overwritten blindly. Never conflates local LE (`POLICE`/`SHERIFF`) with `DHS_*`.
     */
    internal fun upsertAndFuseThreat(
        evaluated: MutableMap<String, EvaluatedThreat>,
        incoming: EvaluatedThreat
    ) {
        val prevLocalMs = lastHeardByLocalHardwareAtMs[incoming.uuid] ?: 0L
        if (incoming.updatedAtMs > prevLocalMs) {
            lastHeardByLocalHardwareAtMs[incoming.uuid] = incoming.updatedAtMs
        }
        val existing = evaluated[incoming.uuid]
        if (existing == null) {
            evaluated[incoming.uuid] = incoming
            localThreatCache[incoming.uuid] = incoming
            return
        }
        val mergedBadges = (existing.evidenceSources + incoming.evidenceSources).distinctBy { it.facetKey }
        val preferIncomingPos = incoming.isPinpointed ||
            (!existing.isPinpointed && incoming.uncertaintyRadiusM <= existing.uncertaintyRadiusM) ||
            incoming.updatedAtMs - existing.updatedAtMs > 120_000L
        val existingUnattributed = existing.agency == KokohoAgency.SUSPICIOUS || existing.agency == KokohoAgency.UNKNOWN
        val incomingUnattributed = incoming.agency == KokohoAgency.SUSPICIOUS || incoming.agency == KokohoAgency.UNKNOWN
        val chosenAgency = when {
            !existingUnattributed && incomingUnattributed -> existing.agency
            existingUnattributed && !incomingUnattributed -> incoming.agency
            existing.agency != KokohoAgency.DHS_INTEROP && incoming.agency == KokohoAgency.DHS_INTEROP -> existing.agency
            existing.agency == KokohoAgency.DHS_INTEROP && incoming.agency != KokohoAgency.DHS_INTEROP -> incoming.agency
            !existing.agency.isDhs && incoming.agency.isDhs -> existing.agency
            existing.agency.isDhs && !incoming.agency.isDhs -> incoming.agency
            incoming.agency.priorityRank <= existing.agency.priorityRank -> incoming.agency
            else -> existing.agency
        }
        val classConf = max(existing.classificationConfidence, incoming.classificationConfidence)
        val spatConf = max(existing.spatialConfidence, incoming.spatialConfidence)
        val combinedConf = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99)
        val mergedPriorPlates = (existing.priorPlates + incoming.priorPlates)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val chosenActivePlate = incoming.activePlate?.takeIf { it.isNotBlank() } ?: existing.activePlate?.takeIf { it.isNotBlank() }
        val fusedLat = if (preferIncomingPos) (incoming.lat ?: existing.lat) else (existing.lat ?: incoming.lat)
        val fusedLon = if (preferIncomingPos) (incoming.lon ?: existing.lon) else (existing.lon ?: incoming.lon)
        val fusedUncertM = min(existing.uncertaintyRadiusM, incoming.uncertaintyRadiusM)
        val fusedUpdatedMs = max(existing.updatedAtMs, incoming.updatedAtMs)
        val fusedMinUncertM = KokohoEntityReconciler.reconcileMinUncertaintyRadiusM(
            prevLat = existing.lat,
            prevLon = existing.lon,
            prevUpdatedAtMs = existing.updatedAtMs,
            prevMinM = existing.minUncertaintyRadiusM,
            prevUncertaintyM = existing.uncertaintyRadiusM,
            newLat = fusedLat,
            newLon = fusedLon,
            newUpdatedAtMs = fusedUpdatedMs,
            incomingMinM = incoming.minUncertaintyRadiusM,
            currentUncertaintyM = fusedUncertM
        )
        val suppressFusedDrift = existing.isWitnessOrConfirmedPin || incoming.isWitnessOrConfirmedPin ||
            existing.isFacilityEntity || incoming.isFacilityEntity ||
            existing.isAircraft || incoming.isAircraft ||
            existing.isDrone || incoming.isDrone ||
            existing.isPinpointed || incoming.isPinpointed
        val fusedLiveDriftM = if (suppressFusedDrift) {
            null
        } else {
            incoming.liveDriftRadiusM ?: existing.liveDriftRadiusM
        }
        val fused = incoming.copy(
            agency = chosenAgency,
            label = when {
                existing.isDrone || incoming.isDrone -> when {
                    !isGenericDroneLabel(existing.label) -> existing.label
                    !isGenericDroneLabel(incoming.label) -> incoming.label
                    else -> existing.label.ifBlank { incoming.label }
                }
                existingUnattributed && !incomingUnattributed -> incoming.label.ifBlank { chosenAgency.friendlyLabel }
                !existingUnattributed && incomingUnattributed -> existing.label.ifBlank { chosenAgency.friendlyLabel }
                else -> existing.label.ifBlank { incoming.label }
            },
            posture = if (incoming.posture.ordinal >= existing.posture.ordinal) incoming.posture else existing.posture,
            overallConfidence = combinedConf,
            classificationConfidence = classConf,
            spatialConfidence = spatConf,
            estimatedDistanceM = if (preferIncomingPos) incoming.estimatedDistanceM else existing.estimatedDistanceM,
            uncertaintyRadiusM = fusedUncertM,
            bearingDeg = incoming.bearingDeg ?: existing.bearingDeg,
            closingVelocityMps = incoming.closingVelocityMps ?: existing.closingVelocityMps,
            recurrenceSummary = if (existing.recurrenceSummary.length >= incoming.recurrenceSummary.length) existing.recurrenceSummary else incoming.recurrenceSummary,
            evidenceSources = mergedBadges,
            updatedAtMs = fusedUpdatedMs,
            lat = fusedLat,
            lon = fusedLon,
            isApproximatedPosition = existing.isApproximatedPosition || incoming.isApproximatedPosition,
            isPinpointed = existing.isPinpointed || incoming.isPinpointed,
            isAircraft = existing.isAircraft || incoming.isAircraft,
            isHelicopter = existing.isHelicopter || incoming.isHelicopter,
            aircraftTrackDeg = incoming.aircraftTrackDeg ?: existing.aircraftTrackDeg,
            aircraftHex = incoming.aircraftHex ?: existing.aircraftHex,
            isCircling = existing.isCircling || incoming.isCircling,
            isDrone = existing.isDrone || incoming.isDrone,
            altitudeFtAgl = incoming.altitudeFtAgl ?: existing.altitudeFtAgl,
            operatorLat = incoming.operatorLat ?: existing.operatorLat,
            operatorLon = incoming.operatorLon ?: existing.operatorLon,
            hardwareIdentifier = incoming.hardwareIdentifier ?: existing.hardwareIdentifier,
            sightingCount = max(existing.sightingCount, incoming.sightingCount),
            capabilities = (existing.capabilities + incoming.capabilities).distinct(),
            derivedCard = incoming.derivedCard ?: existing.derivedCard,
            activePlate = chosenActivePlate,
            priorPlates = mergedPriorPlates.filterNot { it.equals(chosenActivePlate, ignoreCase = true) },
            shouldPersistLedger = if (existing.isAircraft || incoming.isAircraft || isSoloRfChanOnlyBadges(mergedBadges, chosenActivePlate)) {
                false
            } else {
                existing.shouldPersistLedger || incoming.shouldPersistLedger
            },
            whatCode = incoming.whatCode ?: existing.whatCode,
            operationId = incoming.operationId ?: existing.operationId,
            minUncertaintyRadiusM = fusedMinUncertM,
            liveDriftRadiusM = fusedLiveDriftM
        )
        evaluated[incoming.uuid] = fused
        localThreatCache[incoming.uuid] = fused
    }


    private val REPEATER_CAPABLE_VHF_UHF_HZ = longArrayOf(
        170_725_000L,
        165_925_000L,
        171_187_500L,
        172_237_500L,
        172_762_500L,
        173_737_500L
    )

    fun isRepeaterCapableVhfUhfHz(hz: Long, toleranceHz: Long = 6_250L): Boolean =
        REPEATER_CAPABLE_VHF_UHF_HZ.any { abs(it - hz) <= toleranceHz }

    internal fun isSoloRfChanOnlyBadges(badges: List<EvidenceBadge>, activePlate: String?): Boolean {
        if (!activePlate.isNullOrBlank() || badges.isEmpty()) return false
        val hasCorroboratingNonChan = badges.any { b ->
            val fk = b.facetKey.trim()
            b.kind == "WITNESS_REPORT" ||
                b.kind == "LICENSE_PLATE" ||
                b.kind == "P25_LRRP_GPS" ||
                fk.startsWith("hw:mac:", ignoreCase = true) ||
                fk.startsWith("hw:kit:", ignoreCase = true) ||
                fk.startsWith("plate:", ignoreCase = true) ||
                fk.startsWith("witness:", ignoreCase = true) ||
                fk.startsWith("rf:rid:", ignoreCase = true) ||
                fk.startsWith("p25:unit:", ignoreCase = true) ||
                fk.startsWith("uas:", ignoreCase = true) ||
                fk.startsWith("adsb:", ignoreCase = true)
        }
        if (hasCorroboratingNonChan) return false
        return badges.all { it.facetKey.trim().startsWith("rf:chan:", ignoreCase = true) }
    }

    fun isSoloRfChanOnlyThreat(t: EvaluatedThreat): Boolean =
        isSoloRfChanOnlyBadges(t.evidenceSources, t.activePlate)

    fun isTransientGroundPassBy(
        t: EvaluatedThreat,
        context: Context? = null,
        requireLocalOrigin: Boolean = true
    ): Boolean {
        if (t.isAircraft || t.isDrone || t.agency == KokohoAgency.DRONE) return false
        if (!t.activePlate.isNullOrBlank()) return false
        if (t.sightingCount > 2) return false
        if (t.evidenceSources.any { it.kind == "WITNESS_REPORT" }) return false
        if (requireLocalOrigin &&
            !lastHeardByLocalHardwareAtMs.containsKey(t.uuid) &&
            !localThreatCache.containsKey(t.uuid)
        ) {
            return false
        }
        if (context != null) {
            val wr = KokohoSignatures.getWitnessReport(context, t.uuid, approvedOnly = false)
            if (KokohoSignatures.hasConfirmingReport(wr)) return false
        }
        return true
    }

    internal fun isStationary20MinUnattributedWifiGroup(
        groupSnaps: List<DeviceRegistry.Snapshot>,
        allLocalDevices: List<DeviceRegistry.Snapshot>,
        groupUuid: String,
        uptimeMs: Long?,
        isWatchedGroup: Boolean,
        hasCorroboratedLearned: Boolean
    ): Boolean {
        if (isWatchedGroup || hasCorroboratedLearned || groupSnaps.isEmpty()) return false
        val hasWifiAp = groupSnaps.any {
            it.source == org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI &&
                it.advert?.wifi?.client != true
        }
        if (!hasWifiAp) return false
        if (groupSnaps.any { KokohoSignatures.isExplicitAgencyOrTacticalSsid(it.name, it.mac) || KokohoSignatures.isAttestedAgencySubblock(it.mac) }) {
            return false
        }
        val minFirstSeen = groupSnaps.minOf { it.firstSeen }
        val maxLastSeen = groupSnaps.maxOf { it.lastSeen }
        val observedSpan20m = maxLastSeen - minFirstSeen >= 20 * 60_000L
        val hasMobileModelSsid = groupSnaps.any { KokohoSignatures.isMobileVehicleRouterModelSsid(it.name) }
        val uptimeSpan20m = uptimeMs != null && uptimeMs >= 20 * 60_000L && !hasMobileModelSsid
        if (!observedSpan20m && !uptimeSpan20m) return false

        val refPos = groupSnaps.firstNotNullOfOrNull { it.lastPosition ?: it.place ?: it.bestPosition }
        val hasColocatedKit = allLocalDevices.any { other ->
            val otherNorm = KokohoSignatures.normalizeMac(other.mac)
            KokohoSignatures.routerRadioGroupKey(otherNorm) != KokohoSignatures.routerRadioGroupKey(groupSnaps.first().mac) &&
                !KokohoSignatures.isHiddenWifiAxonOuiInfra(otherNorm, other.source, other.name, other.advert, other.sources) &&
                (KokohoSignatures.classifyBleTacticalPayload(other.advert) != null ||
                    KokohoSignatures.isCompanionKitDevice(otherNorm, other.name, other.vendor, other.advert)) &&
                abs(other.lastSeen - maxLastSeen) <= 15_000L &&
                (refPos == null || (other.lastPosition ?: other.place)?.let { op ->
                    haversineMeters(refPos.lat, refPos.lon, op.lat, op.lon) <= 80.0
                } != false)
        }
        if (hasColocatedKit) return false

        val coords = ArrayList<Pair<Double, Double>>()
        for (gs in groupSnaps) {
            gs.bestPosition?.let { coords += (it.lat to it.lon) }
            gs.lastPosition?.let { coords += (it.lat to it.lon) }
            gs.place?.let { coords += (it.lat to it.lon) }
            for (pt in gs.path) {
                coords += (pt.lat to pt.lon)
            }
        }
        spatialHistory[groupUuid]?.let { samples ->
            synchronized(samples) {
                for (s in samples) {
                    coords += (s.lat to s.lon)
                }
            }
        }
        var maxSpreadM = 0.0
        for (i in coords.indices) {
            for (j in i + 1 until coords.size) {
                val d = haversineMeters(coords[i].first, coords[i].second, coords[j].first, coords[j].second)
                if (d > maxSpreadM) maxSpreadM = d
                if (maxSpreadM > 35.0) return false
            }
        }
        return true
    }

    internal fun shouldEvictLocalCache(
        t: EvaluatedThreat,
        nowMs: Long,
        retentionWindowMs: Long,
        groundedHexes: Set<String> = emptySet()
    ): Boolean {
        val ageMs = nowMs - t.updatedAtMs
        if (ageMs > retentionWindowMs) return true
        if (t.isAircraft) {
            if (t.aircraftHex?.uppercase() in groundedHexes) return true
            return ageMs > min(retentionWindowMs, LIVE_AIRCRAFT_HEAD_MAX_AGE_MS)
        }
        if (t.agency == KokohoAgency.SUSPICIOUS && isTransientGroundPassBy(t) && ageMs > min(retentionWindowMs, SUSPICIOUS_TRANSIENT_EVICT_MS)) {
            return true
        }
        // Located ground/drone detections remain available for both the active rolling Map window
        // and the 3-hour Monitor window.
        if (t.lat != null && t.lon != null) {
            return false
        }
        // Unlocated local detections (no GPS fix when heard) expire after 3 minutes so they never trail a moving user.
        return ageMs > min(retentionWindowMs, UNLOCATED_LOCAL_CACHE_TTL_MS)
    }

    /**
     * Records a local observation at `(gpsLat, gpsLon)` with estimated range `estDistanceM`
     * and solves for either:
     *  - A user-centered radius circle (`radius = estDistanceM`) when GPS spread < 60m or 1D collinear road drive (`crossTrackM < 25m`), OR
     *  - An approximated source position circle (`(approxLat, approxLon)`, `radius = uncertaintyRadiusM`)
     *    when multiple GPS fixes span >= 60m with >= 25m 2D cross-track diversity.
     */

    fun isGroundOrDroneNearbyForMonitor(
        threat: EvaluatedThreat,
        hasUserLoc: Boolean,
        nowMs: Long,
        heardLocallyLive: Boolean,
        maxRadiusM: Double = MONITOR_GROUND_NEARBY_MAX_CENTER_M.toDouble()
    ): Boolean {
        val ageMs = (nowMs - threat.updatedAtMs).coerceAtLeast(0L)
        val effRadiusM = maxRadiusM.coerceAtLeast(250.0)
        if (threat.lat == null || threat.lon == null || !threat.lat.isFinite() || !threat.lon.isFinite()) {
            if (hasUserLoc) return false
            return heardLocallyLive &&
                ageMs <= MONITOR_UNCORROBORATED_LOCAL_MAX_AGE_MS &&
                threat.estimatedDistanceM <= effRadiusM
        }
        if (!hasUserLoc) {
            return heardLocallyLive &&
                ageMs <= MONITOR_UNCORROBORATED_LOCAL_MAX_AGE_MS &&
                threat.estimatedDistanceM <= effRadiusM
        }
        val isAirRf = threat.agency == KokohoAgency.DHS_AMO
        val maxEdge = if (isAirRf) maxOf(effRadiusM, MONITOR_AIR_RF_NEARBY_MAX_EDGE_M) else effRadiusM
        val maxCenter = when {
            isAirRf -> maxOf(effRadiusM, MONITOR_AIR_RF_NEARBY_MAX_CENTER_M.toDouble())
            !heardLocallyLive && ageMs > 5 * 60_000L -> minOf(effRadiusM, MONITOR_STALE_GROUND_NEARBY_MAX_CENTER_M.toDouble())
            else -> effRadiusM
        }
        return threat.nearestEdgeDistanceM <= maxEdge && threat.estimatedDistanceM <= maxCenter
    }


    fun evictDisconfirmedUuids(context: Context?, uuids: Collection<String>) {
        if (uuids.isEmpty()) return
        val expanded = LinkedHashSet<String>()
        for (raw in uuids) {
            val norm = KokohoSignatures.normalizeEntityId(raw)
            if (norm.isNotEmpty()) {
                expanded += norm
                graphToPostureUuidMap.remove(norm)?.let { expanded += it }
            }
        }
        for ((graphId, postureId) in graphToPostureUuidMap.entries.toList()) {
            if (postureId in expanded) {
                expanded += graphId
                graphToPostureUuidMap.remove(graphId)
            }
        }
        val now = System.currentTimeMillis()
        for (id in expanded) {
            disconfirmedLocalUuids += id
            localThreatCache.remove(id)
            spatialHistory.remove(id)
            triangulationCache.remove(id)
            coMovingState.remove(id)
            lastHeardByLocalHardwareAtMs.remove(id)
            priorPeakRssiByUuid.remove(id)
            firstObsCoordsByUuid.remove(id)
            settledGraphCoordsByUuid.remove(id)
            peakCpaByUuid.remove(id)
        }
        KokohoEntityLedger.evictDisconfirmed(context, expanded)
        lastEvaluateNowMs = 0L
    }

    fun purgeCachedMilitary(context: Context?) {
        val milIds = localThreatCache.entries
            .filter { (_, t) ->
                t.agency == KokohoAgency.MILITARY ||
                    KokohoSignatures.isMilitaryOrPmcLabelOrCategory(t.agency.id, "${t.label} ${t.recurrenceSummary}")
            }
            .map { it.key }
        for (id in milIds) {
            localThreatCache.remove(id)
            if (context != null) KokohoEntityLedger.remove(context, id)
        }
        latestSnapshot = null
        latestSnapshotWindow = null
        lastEvaluateNowMs = 0L
    }

}
