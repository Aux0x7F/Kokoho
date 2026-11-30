package org.tucsoncommunity.kokoho.posture

import org.tucsoncommunity.kokoho.util.Prefs

/**
 * Deterministic universal CautionPolicy (CONTRACT.md Section 3).
 *
 * Pure projection over reduced ThreatLevel (1..5), confirmation status, observer distance,
 * configured Radius (default 1.5 mi / 2,414 m), and Caution Level (Casual | Attentive | Paranoid).
 * Agency/category filters apply upstream before invoking this policy.
 */
object CautionPolicy {

    const val DEFAULT_RADIUS_M: Double = 2414.0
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

    /** Minimum threat level to request from ScopedSyncMatrix for a given caution level. */
    fun minSyncThreatLevel(caution: Prefs.FlightCautionLevel): Int = when (caution) {
        Prefs.FlightCautionLevel.PARANOID -> THREAT_LOW
        Prefs.FlightCautionLevel.ATTENTIVE, Prefs.FlightCautionLevel.CASUAL -> THREAT_MEDIUM
    }
}
