package org.tucsoncommunity.kokoho.capture

import android.bluetooth.le.ScanSettings
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Coarse kinematic mobility state derived from GNSS fixes with asymmetric hysteresis
 * (fast upgrade on sustained motion, slow 5-minute downgrade to absorb red lights,
 * alley stops, and drive-thrus).
 */
enum class TravelMode {
    STOPPED,
    PEDESTRIAN,
    BICYCLE,
    VEHICLE
}

/**
 * Stateful mobility classifier with fast-up / slow-down asymmetric hysteresis:
 * - [TravelMode.VEHICLE]: sustained >= 20 mph (8.9408 m/s) for 30 s.
 * - [TravelMode.BICYCLE]: sustained >= 10 mph (4.4704 m/s) for 2 min.
 * - [TravelMode.PEDESTRIAN]: sustained >= 2.5 mph (1.1176 m/s) for 1 min AND >= 25.0 m
 *   displacement from stationary anchor (ignores coarse fixes > 35 m when upgrading from STOPPED).
 * - [TravelMode.STOPPED]: default initial state, or < 2.5 mph and < 25.0 m displacement
 *   sustained for 5 min (300 s).
 */
class TravelModeTracker(
    private val vehicleSpeedMps: Float = VEHICLE_SPEED_MPS,
    private val vehicleSustainMs: Long = VEHICLE_SUSTAIN_MS,
    private val bicycleSpeedMps: Float = BICYCLE_SPEED_MPS,
    private val bicycleSustainMs: Long = BICYCLE_SUSTAIN_MS,
    private val pedestrianSpeedMps: Float = PEDESTRIAN_SPEED_MPS,
    private val pedestrianSustainMs: Long = PEDESTRIAN_SUSTAIN_MS,
    private val pedestrianDisplacementM: Double = PEDESTRIAN_DISPLACEMENT_M,
    private val stoppedDisplacementM: Double = STOPPED_DISPLACEMENT_M,
    private val stoppedSustainMs: Long = STOPPED_SUSTAIN_MS,
    private val maxUpgradeAccuracyM: Float = MAX_UPGRADE_ACCURACY_M
) {
    companion object {
        /** 20 mph in m/s. */
        const val VEHICLE_SPEED_MPS = 8.9408f
        const val VEHICLE_SUSTAIN_MS = 30_000L

        /** 10 mph in m/s. */
        const val BICYCLE_SPEED_MPS = 4.4704f
        const val BICYCLE_SUSTAIN_MS = 120_000L

        /** 2.5 mph in m/s. */
        const val PEDESTRIAN_SPEED_MPS = 1.1176f
        const val PEDESTRIAN_SUSTAIN_MS = 60_000L
        const val PEDESTRIAN_DISPLACEMENT_M = 25.0

        const val STOPPED_DISPLACEMENT_M = 25.0
        const val STOPPED_SUSTAIN_MS = 300_000L
        const val MAX_UPGRADE_ACCURACY_M = 35f
        /** Minimum speed, accuracy, and consecutive fix count required to cancel a STOPPED countdown without >= 25 m displacement. */
        const val STOP_BREAK_SPEED_MPS = 1.5f
        const val STOP_BREAK_MAX_ACCURACY_M = 20f
        const val STOP_BREAK_CONSECUTIVE_FIXES = 3

        private const val EARTH_RADIUS_M = 6_371_000.0

        internal fun haversineMeters(
            lat1: Double,
            lon1: Double,
            lat2: Double,
            lon2: Double
        ): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2.0) * sin(dLon / 2.0)
            val c = 2.0 * asin(sqrt(a.coerceIn(0.0, 1.0)))
            return EARTH_RADIUS_M * c
        }
    }

    private var mode: TravelMode = TravelMode.STOPPED
    private var lastUpdateMs: Long = Long.MIN_VALUE
    private var anchorLat: Double? = null
    private var anchorLon: Double? = null
    private var vehicleSinceMs: Long? = null
    private var bicycleSinceMs: Long? = null
    private var pedestrianSinceMs: Long? = null
    private var stoppedSinceMs: Long? = null
    private var stopAnchorLat: Double? = null
    private var stopAnchorLon: Double? = null
    private var stopBreakSpeedStreak: Int = 0

    @Synchronized
    fun currentMode(): TravelMode = mode

    @Synchronized
    fun reset() {
        mode = TravelMode.STOPPED
        lastUpdateMs = Long.MIN_VALUE
        anchorLat = null
        anchorLon = null
        vehicleSinceMs = null
        bicycleSinceMs = null
        pedestrianSinceMs = null
        stoppedSinceMs = null
        stopAnchorLat = null
        stopAnchorLon = null
        stopBreakSpeedStreak = 0
    }

    @Synchronized
    fun update(
        lat: Double,
        lon: Double,
        accuracyM: Float?,
        speedMps: Float?,
        nowMs: Long
    ): TravelMode {
        if (!lat.isFinite() || !lon.isFinite()) return mode
        if (lastUpdateMs != Long.MIN_VALUE && nowMs < lastUpdateMs) return mode

        val isCoarse = accuracyM != null && (!accuracyM.isFinite() || accuracyM > maxUpgradeAccuracyM)
        if (mode == TravelMode.STOPPED && isCoarse) {
            return mode
        }

        lastUpdateMs = nowMs
        val spd = speedMps?.takeIf { it.isFinite() && it >= 0f } ?: 0f

        if (anchorLat == null || anchorLon == null) {
            anchorLat = lat
            anchorLon = lon
        }

        val distFromAnchorM = haversineMeters(anchorLat!!, anchorLon!!, lat, lon)

        if (spd >= vehicleSpeedMps) {
            if (vehicleSinceMs == null) vehicleSinceMs = nowMs
        } else {
            vehicleSinceMs = null
        }

        if (spd >= bicycleSpeedMps) {
            if (bicycleSinceMs == null) bicycleSinceMs = nowMs
        } else {
            bicycleSinceMs = null
        }

        if (spd >= pedestrianSpeedMps) {
            if (pedestrianSinceMs == null) pedestrianSinceMs = nowMs
        } else {
            pedestrianSinceMs = null
        }

        if (mode != TravelMode.VEHICLE) {
            val vSince = vehicleSinceMs
            if (vSince != null && (nowMs - vSince) >= vehicleSustainMs) {
                mode = TravelMode.VEHICLE
                stoppedSinceMs = null
                stopAnchorLat = null
                stopAnchorLon = null
                stopBreakSpeedStreak = 0
                return mode
            }
        }

        if (mode.ordinal < TravelMode.BICYCLE.ordinal) {
            val bSince = bicycleSinceMs
            if (bSince != null && (nowMs - bSince) >= bicycleSustainMs) {
                mode = TravelMode.BICYCLE
                stoppedSinceMs = null
                stopAnchorLat = null
                stopAnchorLon = null
                stopBreakSpeedStreak = 0
                return mode
            }
        }

        if (mode == TravelMode.STOPPED) {
            val pSince = pedestrianSinceMs
            if (pSince != null &&
                (nowMs - pSince) >= pedestrianSustainMs &&
                distFromAnchorM >= pedestrianDisplacementM
            ) {
                mode = TravelMode.PEDESTRIAN
                stoppedSinceMs = null
                stopAnchorLat = null
                stopAnchorLon = null
                stopBreakSpeedStreak = 0
                return mode
            }
            if (spd < pedestrianSpeedMps && distFromAnchorM >= pedestrianDisplacementM) {
                anchorLat = lat
                anchorLon = lon
            }
            return mode
        }

        val isPreciseStopBreakSpeed = spd >= STOP_BREAK_SPEED_MPS &&
            (accuracyM == null || (accuracyM.isFinite() && accuracyM <= STOP_BREAK_MAX_ACCURACY_M))
        if (isPreciseStopBreakSpeed) {
            stopBreakSpeedStreak++
        } else {
            stopBreakSpeedStreak = 0
        }

        val sSince = stoppedSinceMs
        val sLat = stopAnchorLat
        val sLon = stopAnchorLon
        if (sSince == null || sLat == null || sLon == null) {
            if (spd < pedestrianSpeedMps) {
                stoppedSinceMs = nowMs
                stopAnchorLat = lat
                stopAnchorLon = lon
                stopBreakSpeedStreak = 0
            }
        } else {
            val stopDispM = haversineMeters(sLat, sLon, lat, lon)
            when {
                stopDispM >= stoppedDisplacementM -> {
                    if (spd < pedestrianSpeedMps) {
                        stoppedSinceMs = nowMs
                        stopAnchorLat = lat
                        stopAnchorLon = lon
                    } else {
                        stoppedSinceMs = null
                        stopAnchorLat = null
                        stopAnchorLon = null
                    }
                    stopBreakSpeedStreak = 0
                }
                stopBreakSpeedStreak >= STOP_BREAK_CONSECUTIVE_FIXES -> {
                    stoppedSinceMs = null
                    stopAnchorLat = null
                    stopAnchorLon = null
                    stopBreakSpeedStreak = 0
                }
                (nowMs - sSince) >= stoppedSustainMs -> {
                    mode = TravelMode.STOPPED
                    anchorLat = lat
                    anchorLon = lon
                    stoppedSinceMs = null
                    stopAnchorLat = null
                    stopAnchorLon = null
                    stopBreakSpeedStreak = 0
                    vehicleSinceMs = null
                    bicycleSinceMs = null
                    pedestrianSinceMs = null
                }
            }
        }

        return mode
    }
}

/**
 * Coarse power budget tier governing BLE duty cycle, hardware batching delay,
 * GNSS update cadence, and internal Wi-Fi poll spacing.
 */
enum class ScanBudgetTier {
    FULL,
    CONSERVE,
    LOW_BATTERY
}

data class PowerAndMobilityContext(
    val isCharging: Boolean,
    val batteryPct: Int,
    val travelMode: TravelMode,
    val screenInteractive: Boolean,
    val activeThreatOrLocating: Boolean
)

data class ScanBudgetSpec(
    val tier: ScanBudgetTier,
    val bleScanMode: Int,
    val bleReportDelayMs: Long,
    val gpsMovingIntervalMs: Long,
    val gpsStationaryIntervalMs: Long,
    val wifiPollScreenOnMs: Long,
    val wifiPollScreenOffMs: Long
)

/**
 * Single-source power and mobility scan budget policy.
 */
object ScanPowerBudgetPolicy {

    private val FULL_SPEC = ScanBudgetSpec(
        tier = ScanBudgetTier.FULL,
        bleScanMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
        bleReportDelayMs = 0L,
        gpsMovingIntervalMs = 2_000L,
        gpsStationaryIntervalMs = 60_000L,
        wifiPollScreenOnMs = 25_000L,
        wifiPollScreenOffMs = 45_000L
    )

    private val CONSERVE_SPEC = ScanBudgetSpec(
        tier = ScanBudgetTier.CONSERVE,
        bleScanMode = ScanSettings.SCAN_MODE_BALANCED,
        bleReportDelayMs = 1_500L,
        gpsMovingIntervalMs = 5_000L,
        gpsStationaryIntervalMs = 60_000L,
        wifiPollScreenOnMs = 30_000L,
        wifiPollScreenOffMs = 45_000L
    )

    private val LOW_BATTERY_BALANCED_SPEC = ScanBudgetSpec(
        tier = ScanBudgetTier.LOW_BATTERY,
        bleScanMode = ScanSettings.SCAN_MODE_BALANCED,
        bleReportDelayMs = 2_500L,
        gpsMovingIntervalMs = 10_000L,
        gpsStationaryIntervalMs = 90_000L,
        wifiPollScreenOnMs = 45_000L,
        wifiPollScreenOffMs = 60_000L
    )

    private val LOW_BATTERY_STOPPED_SCREEN_OFF_SPEC = ScanBudgetSpec(
        tier = ScanBudgetTier.LOW_BATTERY,
        bleScanMode = ScanSettings.SCAN_MODE_LOW_POWER,
        bleReportDelayMs = 2_500L,
        gpsMovingIntervalMs = 10_000L,
        gpsStationaryIntervalMs = 90_000L,
        wifiPollScreenOnMs = 45_000L,
        wifiPollScreenOffMs = 60_000L
    )

    fun resolve(
        ctx: PowerAndMobilityContext,
        preferredBleMode: Int = ScanSettings.SCAN_MODE_LOW_LATENCY,
        easedForAudio: Boolean = false
    ): ScanBudgetSpec {
        val base = when {
            ctx.isCharging -> FULL_SPEC
            ctx.batteryPct < 25 -> {
                if (ctx.travelMode == TravelMode.STOPPED && !ctx.screenInteractive && !ctx.activeThreatOrLocating) {
                    LOW_BATTERY_STOPPED_SCREEN_OFF_SPEC
                } else {
                    LOW_BATTERY_BALANCED_SPEC
                }
            }
            ctx.activeThreatOrLocating -> FULL_SPEC
            ctx.batteryPct < 50 -> {
                if (ctx.travelMode == TravelMode.STOPPED) {
                    CONSERVE_SPEC
                } else if (ctx.travelMode == TravelMode.VEHICLE || ctx.screenInteractive) {
                    FULL_SPEC
                } else {
                    CONSERVE_SPEC
                }
            }
            else -> {
                if (ctx.travelMode == TravelMode.STOPPED && !ctx.screenInteractive) {
                    CONSERVE_SPEC
                } else {
                    FULL_SPEC
                }
            }
        }

        var effectiveBleMode = base.bleScanMode
        if (preferredBleMode != ScanSettings.SCAN_MODE_LOW_LATENCY) {
            effectiveBleMode = minOf(effectiveBleMode, preferredBleMode)
        }
        if (easedForAudio && effectiveBleMode > ScanSettings.SCAN_MODE_BALANCED) {
            effectiveBleMode = ScanSettings.SCAN_MODE_BALANCED
        }

        return if (effectiveBleMode == base.bleScanMode) {
            base
        } else {
            base.copy(bleScanMode = effectiveBleMode)
        }
    }
}
