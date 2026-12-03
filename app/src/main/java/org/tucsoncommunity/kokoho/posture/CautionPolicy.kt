package org.tucsoncommunity.kokoho.posture

import org.tucsoncommunity.kokoho.util.Prefs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deterministic universal CautionPolicy (CONTRACT.md Section 3).
 *
 * Pure projection over reduced ThreatLevel (1..5), confirmation status, observer distance,
 * configured Radius (default 1.5 mi / 2,414 m), and Caution Level (Casual | Attentive | Paranoid).
 * Agency/category filters apply upstream before invoking this policy.
 */
object CautionPolicy {

    const val DEFAULT_RADIUS_M: Double = 2414.0
    const val COMB_GRID_APPROACH_HORIZON_SEC: Double = 300.0
    const val THREAT_VERY_LOW: Int = 1
    const val THREAT_LOW: Int = 2
    const val THREAT_MEDIUM: Int = 3
    const val THREAT_HIGH: Int = 4
    const val THREAT_VERY_HIGH: Int = 5

    data class Decision(
        val alert: Boolean,
        val showOnMap: Boolean
    )

    fun evaluate(
        threatLevel: Int,
        isConfirmed: Boolean = false,
        distanceM: Double,
        radiusM: Double = DEFAULT_RADIUS_M,
        caution: Prefs.FlightCautionLevel = Prefs.FlightCautionLevel.ATTENTIVE
    ): Decision {
        val effectiveLevel = if (isConfirmed) maxOf(threatLevel, THREAT_VERY_HIGH) else threatLevel
        val withinRadius = distanceM.isFinite() && radiusM.isFinite() && distanceM <= radiusM
        return when (caution) {
            Prefs.FlightCautionLevel.CASUAL -> Decision(
                alert = withinRadius && effectiveLevel >= THREAT_VERY_HIGH,
                showOnMap = effectiveLevel >= THREAT_MEDIUM
            )
            Prefs.FlightCautionLevel.ATTENTIVE -> Decision(
                alert = withinRadius && effectiveLevel >= THREAT_MEDIUM,
                showOnMap = effectiveLevel >= THREAT_MEDIUM
            )
            Prefs.FlightCautionLevel.PARANOID -> Decision(
                alert = withinRadius && effectiveLevel >= THREAT_LOW,
                showOnMap = effectiveLevel >= THREAT_LOW
            )
        }
    }

    fun evaluate(
        threatLevel: Int,
        isConfirmed: Boolean = false,
        distanceM: Double,
        radiusM: Double = DEFAULT_RADIUS_M,
        cautionName: String
    ): Decision = evaluate(
        threatLevel = threatLevel,
        isConfirmed = isConfirmed,
        distanceM = distanceM,
        radiusM = radiusM,
        caution = Prefs.FlightCautionLevel.fromId(cautionName)
    )

    fun minThreatForCaution(caution: Prefs.FlightCautionLevel): Int = when (caution) {
        Prefs.FlightCautionLevel.CASUAL -> THREAT_MEDIUM
        Prefs.FlightCautionLevel.ATTENTIVE -> THREAT_MEDIUM
        Prefs.FlightCautionLevel.PARANOID -> THREAT_LOW
    }

    fun minThreatForCaution(cautionName: String): Int =
        minThreatForCaution(Prefs.FlightCautionLevel.fromId(cautionName))

    /** Great-circle haversine distance in meters between two WGS84 points. */
    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat * 0.5) * sin(dLat * 0.5) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon * 0.5) * sin(dLon * 0.5)
        return 2.0 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /**
     * Returns true when an aircraft at `(aircraftLat, aircraftLon)` moving along `(headingDeg, speedMps)`
     * is already within `radiusM` of `(observerLat, observerLon)`, OR its forward closest point of
     * approach (CPA) over the next `horizonSec` (default 5 min) enters `radiusM` while closing range.
     */
    fun forwardApproachEntersRadius(
        observerLat: Double,
        observerLon: Double,
        aircraftLat: Double,
        aircraftLon: Double,
        headingDeg: Double,
        speedMps: Double,
        radiusM: Double = DEFAULT_RADIUS_M,
        horizonSec: Double = COMB_GRID_APPROACH_HORIZON_SEC
    ): Boolean {
        if (!observerLat.isFinite() || !observerLon.isFinite() ||
            !aircraftLat.isFinite() || !aircraftLon.isFinite() ||
            !headingDeg.isFinite() || !speedMps.isFinite() || !radiusM.isFinite() ||
            radiusM <= 0.0
        ) {
            return false
        }
        val avgLatRad = Math.toRadians((observerLat + aircraftLat) * 0.5)
        val relX = (aircraftLon - observerLon) * 111_320.0 * cos(avgLatRad)
        val relY = (aircraftLat - observerLat) * 111_320.0
        val currentDist = hypot(relX, relY)
        if (currentDist <= radiusM) return true
        if (speedMps <= 0.5 || horizonSec <= 0.0) return false

        val hdgRad = Math.toRadians(headingDeg)
        val vx = speedMps * sin(hdgRad)
        val vy = speedMps * cos(hdgRad)
        val dot = relX * vx + relY * vy
        // Must be closing range (negative range rate).
        if (dot >= 0.0) return false

        val speedSq = vx * vx + vy * vy
        if (speedSq <= 1e-6) return false
        val tCpa = (-dot / speedSq).coerceIn(0.0, horizonSec)
        val cpaX = relX + vx * tCpa
        val cpaY = relY + vy * tCpa
        return hypot(cpaX, cpaY) <= radiusM
    }

    /**
     * Flight-aware CautionPolicy evaluation:
     * - Circling aircraft (`isCircling || orbitActive != null`, not comb/grid):
     *   alert ONLY when `orbitActive == true` AND `distance(observer, orbit_center) <= radiusM`.
     *   Never alert on an aircraft that circled elsewhere earlier (`orbitActive == false`) and is
     *   now flying straight over the observer.
     * - Comb/Grid survey aircraft (`isCombGrid == true`):
     *   alert on approach to Caution Radius if `distance(observer, aircraft) <= radiusM` OR
     *   forward CPA along `(headingDeg, speedMps)` over the next 5 min enters `radiusM` while closing.
     * - Other aircraft: standard `evaluate(...)` radius gate.
     */
    fun evaluateFlight(
        threatLevel: Int,
        isConfirmed: Boolean = false,
        distanceM: Double,
        radiusM: Double = DEFAULT_RADIUS_M,
        caution: Prefs.FlightCautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
        isCircling: Boolean = false,
        orbitActive: Boolean? = null,
        orbitCenterLat: Double? = null,
        orbitCenterLon: Double? = null,
        isCombGrid: Boolean = false,
        aircraftLat: Double? = null,
        aircraftLon: Double? = null,
        headingDeg: Double? = null,
        speedMps: Double? = null,
        observerLat: Double? = null,
        observerLon: Double? = null
    ): Decision {
        if (isCombGrid) {
            val base = evaluate(
                threatLevel = threatLevel,
                isConfirmed = isConfirmed,
                distanceM = distanceM,
                radiusM = radiusM,
                caution = caution
            )
            if (base.alert) return base
            val approachingRadius = observerLat != null && observerLon != null &&
                aircraftLat != null && aircraftLon != null &&
                headingDeg != null && speedMps != null &&
                forwardApproachEntersRadius(
                    observerLat = observerLat,
                    observerLon = observerLon,
                    aircraftLat = aircraftLat,
                    aircraftLon = aircraftLon,
                    headingDeg = headingDeg,
                    speedMps = speedMps,
                    radiusM = radiusM
                )
            if (!approachingRadius) return base
            return evaluate(
                threatLevel = threatLevel,
                isConfirmed = isConfirmed,
                distanceM = min(distanceM, radiusM),
                radiusM = radiusM,
                caution = caution
            )
        }

        if (orbitActive != null || isCircling) {
            val base = evaluate(
                threatLevel = threatLevel,
                isConfirmed = isConfirmed,
                distanceM = distanceM,
                radiusM = radiusM,
                caution = caution
            )
            // Explicitly inactive orbit (e.g., circled elsewhere earlier, now flying straight): never alert.
            if (orbitActive == false) {
                return base.copy(alert = false)
            }
            val orbitDistM = if (observerLat != null && observerLon != null &&
                orbitCenterLat != null && orbitCenterLon != null &&
                orbitCenterLat.isFinite() && orbitCenterLon.isFinite()
            ) {
                haversineMeters(observerLat, observerLon, orbitCenterLat, orbitCenterLon)
            } else {
                distanceM
            }
            return evaluate(
                threatLevel = threatLevel,
                isConfirmed = isConfirmed,
                distanceM = orbitDistM,
                radiusM = radiusM,
                caution = caution
            )
        }

        return evaluate(
            threatLevel = threatLevel,
            isConfirmed = isConfirmed,
            distanceM = distanceM,
            radiusM = radiusM,
            caution = caution
        )
    }

    /** Minimum threat level to request from ScopedSyncMatrix for a given caution level. */
    fun minSyncThreatLevel(caution: Prefs.FlightCautionLevel): Int = when (caution) {
        Prefs.FlightCautionLevel.PARANOID -> THREAT_LOW
        Prefs.FlightCautionLevel.ATTENTIVE, Prefs.FlightCautionLevel.CASUAL -> THREAT_MEDIUM
    }
}
