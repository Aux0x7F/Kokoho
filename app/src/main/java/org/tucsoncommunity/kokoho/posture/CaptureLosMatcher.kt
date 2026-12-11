package org.tucsoncommunity.kokoho.posture

import android.hardware.GeomagneticField
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure Line-of-Sight (LOS) matcher correlating camera pointing geometry
 * (`observerLat`, `observerLon`, `trueAzimuthDeg`, `pitchDeg`, `hfovDeg`) against active
 * ground and airborne detections so Capture photos pre-populate the most likely entity
 * (or resolve transponding aircraft directly from ADS-B / FAA registry).
 */
object CaptureLosMatcher {

    const val MAX_GROUND_MATCH_M = 250.0
    const val MAX_AIRBORNE_MATCH_M = 3_000.0
    const val AIRBORNE_PITCH_THRESHOLD_DEG = 15.0f

    data class LosCandidate(
        val entityUuid: String?,
        val label: String,
        val agency: KokohoAgency?,
        val isAirborne: Boolean,
        val isDrone: Boolean,
        val distanceM: Double,
        val bearingDeg: Double,
        val angularErrorDeg: Double,
        val elevationErrorDeg: Double,
        val score: Double,
        val lat: Double,
        val lon: Double,
        val aircraftTail: String = "",
        val aircraftCallsign: String = "",
        val aircraftOwner: String = "",
        val aircraftMake: String = "",
        val aircraftModel: String = "",
        val aircraftIcaoType: String = "",
        val altitudeFtAgl: Double? = null
    )

    fun trueNorthAzimuth(
        magneticAzimuthDeg: Float,
        lat: Double,
        lon: Double,
        altitudeM: Float = 750f,
        timeMs: Long = System.currentTimeMillis()
    ): Float {
        val decl = runCatching {
            GeomagneticField(lat.toFloat(), lon.toFloat(), altitudeM, timeMs).declination
        }.getOrDefault(0f)
        return normalizeDeg(magneticAzimuthDeg + decl)
    }

    fun normalizeDeg(deg: Float): Float {
        var d = deg % 360f
        if (d < 0f) d += 360f
        return d
    }

    fun angularDeltaDeg(a: Double, b: Double): Double {
        var diff = (a - b) % 360.0
        if (diff > 180.0) diff -= 360.0
        if (diff < -180.0) diff += 360.0
        return kotlin.math.abs(diff)
    }

    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        val brng = Math.toDegrees(atan2(y, x))
        return (brng + 360.0) % 360.0
    }

    fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2.0) * sin(dLon / 2.0)
        val c = 2.0 * atan2(kotlin.math.sqrt(a), kotlin.math.sqrt((1.0 - a).coerceAtLeast(0.0)))
        return r * c
    }

    fun cardinalLabel(azimuthDeg: Float): String {
        val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        val idx = (((normalizeDeg(azimuthDeg) + 22.5f) % 360f) / 45f).toInt().coerceIn(0, 7)
        return dirs[idx]
    }

    /**
     * Scores proximate [threats] and [ambientAircraft] along the camera pointing cone.
     * Returns candidates sorted best-first (lowest [LosCandidate.score]).
     */
    fun scoreCandidates(
        observerLat: Double,
        observerLon: Double,
        azimuthDeg: Float,
        pitchDeg: Float,
        hfovDeg: Float = 62f,
        threats: List<EvaluatedThreat>,
        ambientAircraft: List<KokohoHubClient.AmbientAircraftRecord> = emptyList()
    ): List<LosCandidate> {
        if (!observerLat.isFinite() || !observerLon.isFinite()) return emptyList()
        val halfConeDeg = (hfovDeg * 0.65).coerceIn(24.0, 55.0)
        val lookingUp = pitchDeg >= AIRBORNE_PITCH_THRESHOLD_DEG
        val out = ArrayList<LosCandidate>()
        val seenHex = HashSet<String>()

        for (t in threats) {
            val lat = t.lat ?: continue
            val lon = t.lon ?: continue
            if (!lat.isFinite() || !lon.isFinite()) continue
            val isAir = t.isAircraft || t.isDrone
            val distM = haversineM(observerLat, observerLon, lat, lon)
            val maxDist = if (isAir) MAX_AIRBORNE_MATCH_M else MAX_GROUND_MATCH_M
            if (distM > maxDist) continue
            if (isAir && !lookingUp && distM > 600.0) continue
            if (!isAir && lookingUp && pitchDeg > 35f) continue

            val brng = bearingDeg(observerLat, observerLon, lat, lon)
            val azErr = if (distM < 12.0) 0.0 else angularDeltaDeg(azimuthDeg.toDouble(), brng)
            if (azErr > halfConeDeg) continue

            val elevErr = if (isAir) {
                val altM = ((t.altitudeFtAgl ?: 800).coerceAtLeast(50)) * 0.3048
                val expectedElev = Math.toDegrees(atan2(altM, distM.coerceAtLeast(10.0)))
                kotlin.math.abs(expectedElev - pitchDeg.toDouble())
            } else {
                0.0
            }
            if (isAir && elevErr > 42.0) continue

            val score = if (isAir) {
                azErr + elevErr * 0.75 + distM * 0.008
            } else {
                azErr + distM * 0.08 + (t.uncertaintyRadiusM.coerceAtMost(150) * 0.05)
            }
            t.aircraftHex?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.let { seenHex.add(it) }
            out.add(
                LosCandidate(
                    entityUuid = t.uuid,
                    label = t.label.ifBlank { t.agency.shortName },
                    agency = t.agency,
                    isAirborne = t.isAircraft,
                    isDrone = t.isDrone,
                    distanceM = distM,
                    bearingDeg = brng,
                    angularErrorDeg = azErr,
                    elevationErrorDeg = elevErr,
                    score = score,
                    lat = lat,
                    lon = lon,
                    aircraftTail = t.derivedCard?.derivedIdentifier.orEmpty(),
                    aircraftCallsign = t.derivedCard?.derivedCallsign.orEmpty(),
                    aircraftOwner = t.derivedCard?.derivedOwner.orEmpty(),
                    aircraftMake = t.derivedCard?.derivedMake.orEmpty(),
                    aircraftModel = t.derivedCard?.derivedModel.orEmpty(),
                    aircraftIcaoType = t.derivedCard?.derivedIcaoType.orEmpty(),
                    altitudeFtAgl = t.altitudeFtAgl?.toDouble()
                )
            )
        }

        if (lookingUp) {
            for (ac in ambientAircraft) {
                if (!ac.lat.isFinite() || !ac.lon.isFinite()) continue
                val hexUp = ac.hex.trim().uppercase()
                if (hexUp.isNotEmpty() && hexUp in seenHex) continue
                val distM = haversineM(observerLat, observerLon, ac.lat, ac.lon)
                if (distM > MAX_AIRBORNE_MATCH_M) continue
                val brng = bearingDeg(observerLat, observerLon, ac.lat, ac.lon)
                val azErr = angularDeltaDeg(azimuthDeg.toDouble(), brng)
                if (azErr > halfConeDeg) continue
                val altM = ((ac.altFt ?: 1200.0).coerceAtLeast(100.0)) * 0.3048
                val expectedElev = Math.toDegrees(atan2(altM, distM.coerceAtLeast(10.0)))
                val elevErr = kotlin.math.abs(expectedElev - pitchDeg.toDouble())
                if (elevErr > 42.0) continue
                val title = listOf(ac.tail, ac.callsign, "${ac.make} ${ac.model}".trim(), ac.icaoType, ac.hex)
                    .firstOrNull { it.isNotBlank() } ?: "Aircraft"
                out.add(
                    LosCandidate(
                        entityUuid = null,
                        label = title,
                        agency = null,
                        isAirborne = true,
                        isDrone = false,
                        distanceM = distM,
                        bearingDeg = brng,
                        angularErrorDeg = azErr,
                        elevationErrorDeg = elevErr,
                        score = azErr + elevErr * 0.75 + distM * 0.008,
                        lat = ac.lat,
                        lon = ac.lon,
                        aircraftTail = ac.tail.trim(),
                        aircraftCallsign = ac.callsign.trim(),
                        aircraftOwner = ac.owner.trim(),
                        aircraftMake = ac.make.trim(),
                        aircraftModel = ac.model.trim(),
                        aircraftIcaoType = ac.icaoType.trim(),
                        altitudeFtAgl = ac.altFt
                    )
                )
            }
        }

        out.sortBy { it.score }
        return out
    }
}
