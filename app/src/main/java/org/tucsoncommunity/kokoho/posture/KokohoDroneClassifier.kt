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
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.ExtractedDroneTelemetry
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.RawSensorReportCandidate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.estimateRssiDistanceMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.haversineMeters
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.bearingDeg
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.normalizeWifiSignalDbForAdapter
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.resolveDeviceAdapterSource
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.snapshotUptimeMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.canonicalUnificationKeys
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.upsertAndFuseThreat

/**
 * Drone Remote ID / OUI classification, operator telemetry extraction, caution-policy gating,
 * and local drone evaluation stage.
 */
object KokohoDroneClassifier {
    fun sanitizeDroneOperatorSuffix(raw: String): String =
        raw.replace(Regex("""\s*\[Drone Operator\]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\+\s*Operators?\b""", RegexOption.IGNORE_CASE), "")
            .trim()

    /**
     * Compact FAA UAS Declaration of Compliance (uasdoc.faa.gov) CTA-2063-A Remote ID prefix table.
     * Mirrors Hub `drone_rid.rs` so Android displays specific make/model labels offline and online.
     */
    private val DRONE_RID_PREFIX_LABELS: List<Pair<String, String>> = listOf(
        // Longer prefixes first for deterministic longest-prefix matching
        "1588E040505" to "Parrot Anafi USA",
        "1588E040452" to "Parrot Anafi Ai",
        "1588E040465" to "Parrot Anafi UKR",
        "1748FEV3HMA" to "Autel EVO Max",
        "1748FEV3HMB" to "Autel EVO Max",
        "1748FEV3HMP" to "Autel MDX-1",
        "1748FEV5LTE" to "Autel EVO Lite",
        "1748FEC3NAC" to "Autel EVO Nano",
        "1748FEC4NAC" to "Autel EVO Nano+",
        "1748FEV4AL" to "Autel Alpha",
        "1748FEV2H" to "Autel EVO II V3",
        // DJI Enterprise / Matrice / Mavic 3 Enterprise
        "1581FBEX" to "DJI Mavic 3TA",
        "1581F1ZN" to "DJI Matrice 300 RTK",
        "1581F6GK" to "DJI Matrice 350 RTK",
        "1581F8DB" to "DJI Matrice 400",
        "1581F4BN" to "DJI Matrice 30",
        "1581F5BK" to "DJI Matrice 30T",
        "1581F62H" to "DJI Matrice 30T",
        "1581F5BL" to "DJI Matrice 30 Dock",
        "1581F5BM" to "DJI Matrice 30T Dock",
        "1581F6QA" to "DJI Matrice 3D",
        "1581F6Q8" to "DJI Matrice 3TD",
        "1581F7FV" to "DJI Matrice 4E",
        "1581F7K3" to "DJI Matrice 4T",
        "1581F8HH" to "DJI Matrice 4D",
        "1581F8HG" to "DJI Matrice 4TD",
        "1581F5FH" to "DJI Mavic 3E",
        "1581F5FJ" to "DJI Mavic 3T",
        "1581F5FK" to "DJI Mavic 3M",
        "1581F4GC" to "DJI Mavic 2 Enterprise Advanced",
        "1581F4Z4" to "DJI Inspire 3",
        "1581F0UY" to "DJI Phantom 4 RTK",
        "1581F7C6" to "DJI FlyCart 30",
        "1581FAN4" to "DJI FlyCart 100",
        "1581F446" to "DJI Agras T30",
        "1581F574" to "DJI Agras T40",
        "1581F6BU" to "DJI Agras T50",
        "1581F836" to "DJI Agras T25P",
        "1581F8ZX" to "DJI Agras T70P",
        "1581F8ZL" to "DJI Agras T100",
        // DJI Prosumer / Consumer
        "1581F45T" to "DJI Mavic 3",
        "1581F4QZ" to "DJI Mavic 3 Cine",
        "1581F67P" to "DJI Mavic 3 Classic",
        "1581F67Q" to "DJI Mavic 3 Pro",
        "1581F6MK" to "DJI Mavic 3 Pro Cine",
        "1581F8LQ" to "DJI Mavic 4 Pro",
        "1581F986" to "DJI Mavic 4 Pro",
        "1581F163" to "DJI Mavic 2 Pro",
        "1581F0M6" to "DJI Mavic 2 Zoom",
        "1581F4XF" to "DJI Mini 3 Pro",
        "1581F5YH" to "DJI Mini 3",
        "1581F6Z9" to "DJI Mini 4 Pro",
        "1581F9DE" to "DJI Mini 5 Pro",
        "1581F3YT" to "DJI Air 2S",
        "1581F1WN" to "DJI Mavic Air 2",
        "1581F3N3" to "DJI Mavic Air 2",
        "1581F6N8" to "DJI Air 3",
        "1581F895" to "DJI Air 3S",
        "1581F4QW" to "DJI Avata",
        "1581F6W8" to "DJI Avata 2",
        "1581FBLK" to "DJI Avata 360",
        "1581FA8J" to "DJI Avata 360",
        "1581F37Q" to "DJI FPV",
        "1581F11V" to "DJI Phantom 4 Pro V2.0",
        // Skydio
        "1668BE10" to "Skydio X2E",
        "1668BR40" to "Skydio X10",
        "1668BR70" to "Skydio R10",
        "1668BS20" to "Skydio 2+",
        "1668F000" to "Skydio 2",
        // Autel Robotics
        "1748CJD1" to "Autel Dragonfish Standard",
        "1748CJD2" to "Autel Dragonfish Lite",
        "1748CJD3" to "Autel Dragonfish Pro",
        "1748CLTC" to "Autel EVO Lite",
        "1748CLTG" to "Autel EVO Lite",
        "1748CLT0" to "Autel EVO Lite",
        "1748CHL" to "Autel EVO II",
        "1748CHN" to "Autel EVO II",
        "1748CNA" to "Autel EVO Nano",
        // BRINC
        "1914CL2D" to "BRINC Lemur 2",
        "1914CL1" to "BRINC Lemur",
        "1914CR1D" to "BRINC Responder",
        // Freefly
        "18179131" to "Freefly Astro",
        "18179132" to "Freefly Alta X Gen2",
        "181792" to "Freefly Alta X",
        "181793" to "Freefly Alta X",
        // Teal / Red Cat
        "1839FTD5" to "Teal 2",
        // Inspired Flight
        "1791580" to "Inspired Flight IF800",
        "1791581" to "Inspired Flight IF800",
        "1791554" to "Inspired Flight IF1200A",
        "1791555" to "Inspired Flight IF1200A",
        "1791556" to "Inspired Flight IF1200A",
        "1791557" to "Inspired Flight IF1200A",
        "1791558" to "Inspired Flight IF1200A",
        "1791559" to "Inspired Flight IF1200A",
        "1791560" to "Inspired Flight IF1200A"
    )

    private val DRONE_RID_MFR_LABELS: Map<String, String> = mapOf(
        "1581" to "DJI Drone",
        "1668" to "Skydio Drone",
        "1748" to "Autel Drone",
        "1914" to "BRINC Drone",
        "1817" to "Freefly Drone",
        "1588" to "Parrot Drone",
        "1839" to "Teal Drone",
        "1791" to "Inspired Flight Drone"
    )

    fun isGenericDroneLabel(label: String?): Boolean {
        val norm = label?.trim()?.lowercase(Locale.US).orEmpty()
        return norm.isEmpty() ||
            norm == "tactical drone" ||
            norm == "drone" ||
            norm == "tactical suas" ||
            norm == "remote id drone" ||
            norm == "unknown drone" ||
            norm == "uas" ||
            norm == "suas"
    }

    fun extractUasRidFromFacets(facets: Iterable<String>): String? {
        for (raw in facets) {
            val fk = raw.trim()
            val rest = when {
                fk.startsWith("uas:id:", ignoreCase = true) -> fk.substring(7)
                fk.startsWith("uas:rid:", ignoreCase = true) -> fk.substring(8)
                fk.startsWith("uas:sn:", ignoreCase = true) -> fk.substring(7)
                else -> null
            }?.trim()
            if (!rest.isNullOrEmpty() && rest.length >= 6) return rest
        }
        return null
    }

    fun resolveDroneRidLabel(rid: String?): String? {
        if (rid.isNullOrBlank()) return null
        val norm = rid.trim().filter { it.isLetterOrDigit() }.uppercase(Locale.US)
        if (norm.length < 6) return null

        val catalogEntry = FaaRidCatalog.lookup(norm)
        // Hub-synced FAA DOC catalog updates and broadcast modules take immediate priority.
        if (catalogEntry != null && (catalogEntry.isHubSynced || catalogEntry.isBroadcastModule)) {
            return catalogEntry.formatDisplayLabel()
        }

        var bestPrefixLen = 0
        var bestCuratedLabel: String? = null
        for ((prefix, label) in DRONE_RID_PREFIX_LABELS) {
            if (norm.startsWith(prefix) && prefix.length > bestPrefixLen) {
                bestPrefixLen = prefix.length
                bestCuratedLabel = label
            }
        }
        if (bestCuratedLabel != null) return bestCuratedLabel
        if (catalogEntry != null) return catalogEntry.formatDisplayLabel()
        return DRONE_RID_MFR_LABELS[norm.take(4)]
    }



    fun extractDroneTelemetryFromFacets(facets: Iterable<String>): ExtractedDroneTelemetry {
        var opLat: Double? = null
        var opLon: Double? = null
        var altFt: Int? = null
        var hdgDeg: Double? = null
        var isDrn = false
        for (raw in facets) {
            val fk = raw.trim()
            if (fk.startsWith("uas:", ignoreCase = true) || fk.startsWith("drone:", ignoreCase = true)) {
                isDrn = true
            }
            if (fk.startsWith("uas:op:", ignoreCase = true)) {
                val parts = fk.substringAfter("uas:op:", fk.substringAfter("UAS:OP:")).split(',')
                if (parts.size == 2) {
                    val olat = parts[0].trim().toDoubleOrNull()
                    val olon = parts[1].trim().toDoubleOrNull()
                    if (olat != null && olon != null && olat in -90.0..90.0 && olon in -180.0..180.0 &&
                        (abs(olat) > 0.01 || abs(olon) > 0.01)
                    ) {
                        opLat = olat
                        opLon = olon
                    }
                }
            } else if (altFt == null && fk.startsWith("uas:alt_ft_agl:", ignoreCase = true)) {
                altFt = fk.substringAfterLast(':').trim().toIntOrNull()
            } else if (hdgDeg == null && fk.startsWith("uas:hdg:", ignoreCase = true)) {
                hdgDeg = fk.substringAfterLast(':').trim().toDoubleOrNull()
            }
        }
        return ExtractedDroneTelemetry(opLat, opLon, altFt, hdgDeg, isDrn)
    }

    /**
     * True when an entity represents a standalone `uas:op:*` pilot/operator coordinate rather than
     * a flying `uas:mac:*` / `DRONE:*` airframe. Operators never receive an uncertainty bubble.
     */
    fun isStandaloneDroneOperator(
        badges: List<EvidenceBadge>,
        hardwareIdentifier: String? = null
    ): Boolean {
        if (hardwareIdentifier?.trim()?.startsWith("uas:op:", ignoreCase = true) == true) return true
        val primary = badges.firstOrNull()?.facetKey?.trim()
        if (primary?.startsWith("uas:op:", ignoreCase = true) == true) return true
        return badges.isNotEmpty() && badges.all { it.facetKey.trim().startsWith("uas:op:", ignoreCase = true) }
    }


    internal fun defaultDroneLabelForThreatLevel(threatLevel: Int): String =
        if (threatLevel <= CautionPolicy.THREAT_LOW) "Consumer Drone" else "Enterprise Drone"

    internal fun isEnterpriseDroneLabel(raw: String): Boolean {
        val low = raw.trim().lowercase(Locale.US)
        if (low.isEmpty()) return false
        if (KokohoHardwareSignatures.isAutelAutomotiveOrCommercialDisconfirmed(low)) return false
        return low.contains("enterprise") ||
            low.contains("tactical drone") ||
            low.contains("tactical suas") ||
            low.contains("matrice") ||
            low.contains("mavic 3t") ||
            low.contains("mavic 3e") ||
            low.contains("mavic 3m") ||
            low.contains("mavic 3ta") ||
            low.contains("mavic 2 enterprise") ||
            low.contains("skydio") ||
            low.contains("brinc") ||
            low.contains("lemur") ||
            low.contains("anafi") ||
            low.contains("evo max") ||
            low.contains("inspire") ||
            low.contains("freefly") ||
            low.contains("teal") ||
            low.contains("flir") ||
            low.contains("aerovironment") ||
            low.contains("shield ai") ||
            low.contains("black hornet") ||
            low.contains("wingtra") ||
            low.contains("microdrones") ||
            low.contains("md4-") ||
            low.contains("m30t") ||
            low.contains("m350") ||
            low.contains("m300") ||
            low.contains("if800") ||
            low.contains("if1200")
    }

    internal fun isDroneAllowedByCautionPolicy(
        context: Context,
        threat: EvaluatedThreat,
        forAlert: Boolean
    ): Boolean {
        val isConfirmed = threat.threatLevel >= CautionPolicy.THREAT_VERY_HIGH ||
            threat.evidenceSources.any { it.kind.equals("WITNESS_REPORT", ignoreCase = true) } ||
            KokohoSignatures.getWitnessReport(context, threat.uuid, approvedOnly = true)?.isSighting == true
        val isStandaloneOp = isStandaloneDroneOperator(threat.evidenceSources, threat.hardwareIdentifier)
        val effectiveThreatLevel = if (
            threat.threatLevel <= CautionPolicy.THREAT_LOW && (
                isEnterpriseDroneLabel(threat.label) ||
                    isEnterpriseDroneLabel(threat.recurrenceSummary) ||
                    (!forAlert && isStandaloneOp)
                )
        ) {
            CautionPolicy.THREAT_MEDIUM
        } else {
            threat.threatLevel
        }
        val distM = threat.estimatedDistanceM.toDouble().takeIf { it.isFinite() && it >= 0.0 }
            ?: Double.POSITIVE_INFINITY
        val decision = CautionPolicy.evaluate(
            threatLevel = effectiveThreatLevel,
            isConfirmed = isConfirmed,
            distanceM = distM,
            radiusM = org.tucsoncommunity.kokoho.util.Prefs.cautionRadiusMeters(context),
            caution = org.tucsoncommunity.kokoho.util.Prefs.cautionLevel(context)
        )
        return if (forAlert) decision.alert else decision.showOnMap
    }


    internal fun evaluateLocalDrones(
        userLoc: android.location.Location?,
        localDevices: List<DeviceRegistry.Snapshot>,
        evaluated: MutableMap<String, EvaluatedThreat>,
        localRawObservations: MutableList<RawSensorReportCandidate>,
        mintEntities: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ) {
        for (snap in localDevices) {
            val rid = snap.remoteId
            if (KokohoHardwareSignatures.isAutelAutomotiveOrCommercialDisconfirmed(snap.name, snap.vendor)) {
                continue
            }
            val isDrone = KokohoSignatures.isTacticalOrRemoteIdDrone(
                mac = snap.mac,
                ssidOrName = snap.name,
                vendor = snap.vendor,
                hasRemoteId = rid != null
            )
            if (!isDrone) continue

            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            val snapAdapter = resolveDeviceAdapterSource(snap, nowMs)
            val snapNormRssi = normalizeWifiSignalDbForAdapter(
                rawRssiDbm = snap.rssi,
                adapterSource = snapAdapter,
                freqMhz = snap.advert?.wifi?.frequencyMhz,
                mac = normMac,
                nowMs = nowMs
            )
            val cleanUasId = rid?.uasId?.trim()?.filter { it.isLetterOrDigit() }?.uppercase(Locale.US)?.takeIf { it.length >= 6 }
            val facetKey = "uas:mac:$normMac"
            val droneLat = rid?.latitude ?: snap.place?.lat ?: userLoc?.latitude
            val droneLon = rid?.longitude ?: snap.place?.lon ?: userLoc?.longitude
            val existingSameDrone = evaluated.values.firstOrNull { ex ->
                ex.isDrone && !isStandaloneDroneOperator(ex.evidenceSources, ex.hardwareIdentifier) && (
                    (cleanUasId != null && "uas:id:$cleanUasId" in canonicalUnificationKeys(ex)) ||
                        "uas:mac:$normMac" in canonicalUnificationKeys(ex) ||
                        (rid?.operatorLatitude != null && rid.operatorLongitude != null &&
                            ex.operatorLat != null && ex.operatorLon != null &&
                            droneLat != null && droneLon != null && ex.lat != null && ex.lon != null &&
                            abs(ex.updatedAtMs - snap.lastSeen) <= 120_000L &&
                            haversineMeters(ex.operatorLat, ex.operatorLon, rid.operatorLatitude, rid.operatorLongitude) <= 25.0 &&
                            haversineMeters(ex.lat, ex.lon, droneLat, droneLon) <= 80.0)
                    )
            }
            val uuid = existingSameDrone?.uuid
                ?: (if (cleanUasId != null) deterministicUuidV5("uas:id:$cleanUasId") else deterministicUuidV5(facetKey))
            val hasExactDroneGps = rid?.latitude != null && rid.longitude != null
            val altMeters = rid?.heightM ?: rid?.altitudeGeoM
            val altFtAgl = rid?.heightM?.let { (it * 3.28084).roundToInt().coerceAtLeast(0) }
                ?: rid?.altitudeGeoM?.let { (it * 3.28084).roundToInt().coerceAtLeast(0) }
            val altFtMsl = rid?.altitudeGeoM?.let { (it * 3.28084).roundToInt() }
            if (hasExactDroneGps) {
                PoliceAircraft.recordDroneFlightFix(
                    droneKey = cleanUasId ?: normMac,
                    lat = droneLat!!,
                    lon = droneLon!!,
                    altM = altMeters,
                    nowMs = snap.lastSeen,
                    entityUuid = uuid
                )
            }

            val distM = if (hasExactDroneGps && userLoc != null) {
                haversineMeters(userLoc.latitude, userLoc.longitude, droneLat!!, droneLon!!).roundToInt()
            } else {
                estimateRssiDistanceMeters(snapNormRssi)
            }
            val uncertM = if (hasExactDroneGps) 20 else distM

            val posture = when {
                distM <= 350 || snapNormRssi >= -68 -> PostureColor.RED
                distM <= 900 || snapNormRssi >= -78 -> PostureColor.ORANGE
                else -> PostureColor.YELLOW
            }

            val resolvedDroneLabel = resolveDroneRidLabel(rid?.uasId)
            val uasDetail = buildString {
                append(resolvedDroneLabel ?: snap.vendor ?: "Tactical sUAS")
                if (!rid?.uasId.isNullOrBlank()) append(" · ID ${rid?.uasId}")
                if (altFtAgl != null) append(" · $altFtAgl ft AGL")
                append(" ($snapNormRssi dBm)")
            }

            val badges = mutableListOf(
                EvidenceBadge(
                    kind = if (rid != null) "REMOTE_ID_UAS" else "TACTICAL_DRONE_OUI",
                    facetKey = facetKey,
                    detail = uasDetail,
                    weight = 0.92,
                    lastSeenMs = snap.lastSeen
                )
            )
            if (cleanUasId != null) {
                badges += EvidenceBadge(
                    kind = "REMOTE_ID_UAS",
                    facetKey = "uas:id:$cleanUasId",
                    detail = "${resolvedDroneLabel ?: "FAA Remote ID"} · SN $cleanUasId",
                    weight = 0.95,
                    lastSeenMs = snap.lastSeen
                )
            }
            if (rid?.operatorLatitude != null && rid.operatorLongitude != null) {
                val opLatStr = "%.5f".format(Locale.US, rid.operatorLatitude)
                val opLonStr = "%.5f".format(Locale.US, rid.operatorLongitude)
                badges += EvidenceBadge(
                    kind = "REMOTE_ID_OP",
                    facetKey = "uas:op:$opLatStr,$opLonStr",
                    detail = "Pilot GPS: $opLatStr, $opLonStr",
                    weight = 0.80,
                    lastSeenMs = snap.lastSeen
                )
            }

            val isKnownConsumerDrone = resolvedDroneLabel != null && !isEnterpriseDroneLabel(resolvedDroneLabel)
            val isEnterpriseDrone = !isKnownConsumerDrone && (
                isEnterpriseDroneLabel(resolvedDroneLabel.orEmpty()) ||
                    isEnterpriseDroneLabel(snap.vendor.orEmpty()) ||
                    isEnterpriseDroneLabel(snap.name.orEmpty()) ||
                    KokohoSignatures.isTacticalOrRemoteIdDrone(
                        mac = snap.mac,
                        ssidOrName = snap.name,
                        vendor = snap.vendor,
                        hasRemoteId = false
                    )
                )
            val localDroneThreatLevel = if (isEnterpriseDrone) CautionPolicy.THREAT_MEDIUM else CautionPolicy.THREAT_LOW
            val threat = EvaluatedThreat(
                uuid = uuid,
                trackUuid = uuid,
                agency = KokohoAgency.DRONE,
                label = resolvedDroneLabel ?: defaultDroneLabelForThreatLevel(localDroneThreatLevel),
                posture = posture,
                overallConfidence = 94,
                classificationConfidence = 95,
                spatialConfidence = if (hasExactDroneGps) 96 else 72,
                estimatedDistanceM = distM,
                uncertaintyRadiusM = uncertM,
                bearingDeg = rid?.directionDeg,
                closingVelocityMps = rid?.speedMs,
                recurrenceSummary = if (altFtAgl != null) "Airborne at $altFtAgl ft AGL" else if (isEnterpriseDrone) "Enterprise Drone Beacon" else "Consumer Drone Beacon",
                evidenceSources = badges,
                updatedAtMs = snap.lastSeen,
                lat = droneLat,
                lon = droneLon,
                isApproximatedPosition = hasExactDroneGps,
                isPinpointed = hasExactDroneGps,
                isDrone = true,
                altitudeFtAgl = altFtAgl,
                operatorLat = rid?.operatorLatitude,
                operatorLon = rid?.operatorLongitude,
                hardwareIdentifier = rid?.uasId?.takeIf { it.isNotBlank() } ?: normMac,
                threatLevel = localDroneThreatLevel
            )
            if (mintEntities) {
                upsertAndFuseThreat(evaluated, threat)
            }
            if (hasExactDroneGps && droneLat != null && droneLon != null) {
                org.tucsoncommunity.kokoho.online.PoliceAircraft.recordPinpointDroneFix(
                    entityUuid = uuid,
                    agencyId = KokohoAgency.DRONE.id,
                    label = threat.friendlyLabel,
                    lat = droneLat,
                    lon = droneLon,
                    nowMs = snap.lastSeen
                )
            }
            if (droneLat != null && droneLon != null) {
                val droneAltFacets = buildList {
                    rid?.uasId?.trim()?.takeIf { it.isNotBlank() }?.let { add("uas:id:$it") }
                    altFtAgl?.let { add("uas:alt_ft_agl:$it") }
                    altFtMsl?.let { add("air:alt_ft_msl:$it") }
                    rid?.directionDeg?.let { add("uas:hdg:$it") }
                }
                localRawObservations += RawSensorReportCandidate(
                    facetKey = facetKey,
                    rawLat = droneLat,
                    rawLon = droneLon,
                    signalDb = snapNormRssi.toDouble(),
                    modality = if (rid != null) "REMOTE_ID" else "TACTICAL_DRONE_OUI",
                    additionalFacets = (badges.drop(1).map { it.facetKey } + droneAltFacets).distinct(),
                    agency = KokohoAgency.DRONE,
                    label = threat.friendlyLabel,
                    propClass = "GROUND_DIRECT",
                    uncertaintyRadiusM = if (hasExactDroneGps) 20.0 else uncertM.toDouble(),
                    isDerived = hasExactDroneGps,
                    localSightings = snap.sightings.coerceAtLeast(1),
                    ssidHint = snap.name,
                    obsTimestampMs = snap.lastSeen,
                    adapterSource = KokohoPostureEngine.calibratedGraphAdapterSource(snapAdapter),
                    uptimeMs = snapshotUptimeMs(snap)
                )
            }
        }
    }

}
