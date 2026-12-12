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
    const val DEFAULT_ORBIT_RADIUS_M: Double = 450.0
    const val MIN_ORBIT_FOCUS_RADIUS_M: Double = 350.0
    const val ORBIT_FOCUS_RATIO: Double = 0.8
    const val THREAT_VERY_LOW: Int = 1
    const val THREAT_LOW: Int = 2
    const val THREAT_MEDIUM: Int = 3
    const val THREAT_HIGH: Int = 4
    const val THREAT_VERY_HIGH: Int = 5

    data class Decision(
        val alert: Boolean,
        val showOnMap: Boolean
    )

    data class OrbitFocusGeometry(
        val distToCenterM: Double,
        val orbitRadiusM: Double,
        val focusRadiusM: Double,
        val distToOrbitPathM: Double,
        val inFocusZone: Boolean,
        val orbitPathWithinAlertRadius: Boolean,
        val posture: PostureColor
    )

    /**
     * Evaluates the 3-zone orbit-focus geometry around an actively circling aircraft's orbit center `C`
     * with orbit radius `R` (falling back to [DEFAULT_ORBIT_RADIUS_M] when unknown):
     * - Zone 1 (Inside Focus): `distToCenter <= max(0.8 * R, 350 m)` -> [PostureColor.RED] (Imminent Proximity)
     * - Zone 2 (Periphery Orbit): `distToCenter > focusRadiusM && max(0, distToCenter - R) <= alertRadiusM`
     *   -> [PostureColor.ORANGE] (stable single alert without RED flicker as airframe swings around loop)
     * - Zone 3 (Orbit Path Outside Alert Radius): `max(0, distToCenter - R) > alertRadiusM`
     *   -> [PostureColor.YELLOW] (Map only, clears off Monitor)
     */
    fun evaluateOrbitFocusGeometry(
        observerLat: Double,
        observerLon: Double,
        orbitCenterLat: Double,
        orbitCenterLon: Double,
        orbitRadiusM: Double?,
        alertRadiusM: Double = DEFAULT_RADIUS_M
    ): OrbitFocusGeometry {
        val distToCenter = haversineMeters(observerLat, observerLon, orbitCenterLat, orbitCenterLon)
        val effectiveR = orbitRadiusM?.takeIf { it.isFinite() && it > 0.0 } ?: DEFAULT_ORBIT_RADIUS_M
        val focusR = maxOf(ORBIT_FOCUS_RATIO * effectiveR, MIN_ORBIT_FOCUS_RADIUS_M)
        val distToPath = maxOf(0.0, distToCenter - effectiveR)
        val inFocus = distToCenter.isFinite() && distToCenter <= focusR
        val pathWithinRadius = distToPath.isFinite() && alertRadiusM.isFinite() && distToPath <= alertRadiusM
        val posture = when {
            inFocus -> PostureColor.RED
            pathWithinRadius -> PostureColor.ORANGE
            else -> PostureColor.YELLOW
        }
        return OrbitFocusGeometry(
            distToCenterM = distToCenter,
            orbitRadiusM = effectiveR,
            focusRadiusM = focusR,
            distToOrbitPathM = distToPath,
            inFocusZone = inFocus,
            orbitPathWithinAlertRadius = pathWithinRadius,
            posture = posture
        )
    }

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
     * Flight-aware CautionPolicy evaluation (inside user alert radius ONLY; zero forward-projection alerts):
     * - Casual: alert ONLY when actively circling (`orbitActive == true`, or legacy `orbitActive == null && isCircling`)
     *   AND orbit center is within `radiusM` AND confirmed LE/DHS (`effectiveLevel >= THREAT_VERY_HIGH`).
     *   Silent on all direct-travel flights and unattributed/suspicious circling.
     * - Attentive: alert ONLY when actively circling (`orbitActive == true`, or legacy `orbitActive == null && isCircling`)
     *   AND orbit center is within `radiusM` AND `effectiveLevel >= THREAT_MEDIUM`.
     *   Silent on ALL direct-travel, non-circling, or `orbitActive == false` flights.
     * - Paranoid: alert whenever aircraft (`distanceM <= radiusM`) or active orbit center (`orbitDistM <= radiusM`)
     *   is inside `radiusM` AND `effectiveLevel >= THREAT_LOW` (includes direct travel inside radius; zero distant projection).
     * Map visibility (`showOnMap`) remains unchanged and distance-independent.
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
        @Suppress("UNUSED_PARAMETER") isCombGrid: Boolean = false,
        @Suppress("UNUSED_PARAMETER") aircraftLat: Double? = null,
        @Suppress("UNUSED_PARAMETER") aircraftLon: Double? = null,
        @Suppress("UNUSED_PARAMETER") headingDeg: Double? = null,
        @Suppress("UNUSED_PARAMETER") speedMps: Double? = null,
        observerLat: Double? = null,
        observerLon: Double? = null,
        orbitRadiusM: Double? = null
    ): Decision {
        val effectiveLevel = if (isConfirmed) maxOf(threatLevel, THREAT_VERY_HIGH) else threatLevel
        val showOnMap = when (caution) {
            Prefs.FlightCautionLevel.CASUAL -> effectiveLevel >= THREAT_MEDIUM
            Prefs.FlightCautionLevel.ATTENTIVE -> effectiveLevel >= THREAT_MEDIUM
            Prefs.FlightCautionLevel.PARANOID -> effectiveLevel >= THREAT_LOW
        }
        val activeOrbit = orbitActive == true || (orbitActive == null && isCircling)
        val orbitCenterDistM = if (observerLat != null && observerLon != null &&
            orbitCenterLat != null && orbitCenterLon != null &&
            orbitCenterLat.isFinite() && orbitCenterLon.isFinite()
        ) {
            haversineMeters(observerLat, observerLon, orbitCenterLat, orbitCenterLon)
        } else {
            distanceM
        }
        val effectiveOrbitDistM = if (activeOrbit && orbitRadiusM != null && orbitRadiusM.isFinite() && orbitRadiusM > 0.0) {
            maxOf(0.0, orbitCenterDistM - orbitRadiusM)
        } else {
            orbitCenterDistM
        }
        val withinCurrentRadius = distanceM.isFinite() && radiusM.isFinite() && distanceM <= radiusM
        val withinOrbitRadius = effectiveOrbitDistM.isFinite() && radiusM.isFinite() && effectiveOrbitDistM <= radiusM

        val alert = when (caution) {
            Prefs.FlightCautionLevel.CASUAL ->
                activeOrbit && withinOrbitRadius && effectiveLevel >= THREAT_VERY_HIGH
            Prefs.FlightCautionLevel.ATTENTIVE ->
                activeOrbit && withinOrbitRadius && effectiveLevel >= THREAT_MEDIUM
            Prefs.FlightCautionLevel.PARANOID ->
                (withinCurrentRadius || (activeOrbit && withinOrbitRadius)) && effectiveLevel >= THREAT_LOW
        }
        return Decision(alert = alert, showOnMap = showOnMap)
    }

    /** Minimum threat level to request from ScopedSyncMatrix for a given caution level. */
    fun minSyncThreatLevel(caution: Prefs.FlightCautionLevel): Int = when (caution) {
        Prefs.FlightCautionLevel.PARANOID -> THREAT_LOW
        Prefs.FlightCautionLevel.ATTENTIVE, Prefs.FlightCautionLevel.CASUAL -> THREAT_MEDIUM
    }
}
