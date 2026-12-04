package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.location.Location
import org.tucsoncommunity.kokoho.BuildConfig

/**
 * Pedestrian+ kinematic privacy gate (`iss-1795334753017-f45d5c`).
 *
 *  - Starts in [State.STATIONARY] so home/work/parked dwell locations never write unflagged ambient
 *    local history or upload non-TPMS `Tier B` candidate sweeps on release builds.
 *  - Enters [State.MOVING] once the observer displaces `>= 85.0 m` (~1 city block) from the stationary
 *    anchor at `>= 0.95 m/s` (brisk pedestrian walk, bike, or vehicle).
 *  - Cools back to [State.STATIONARY] after remaining inside a `35.0 m` radius continuously for `>= 3 min`.
 *  - Non-own TPMS readings are ALWAYS collected whenever ANY possible ground/vehicle detection is active,
 *    even while [State.STATIONARY].
 *  - Silent hotspot acknowledgement (`collect_investigative_context = true` from `/v1/room/ingest`)
 *    unlocks a silent `Tier B` flush with zero UI indicator.
 */
object KinematicPrivacyGate {

    enum class State {
        STATIONARY,
        MOVING
    }

    const val ENTER_MOVING_DISPLACEMENT_M = 85.0
    const val ENTER_MOVING_MIN_SPEED_MPS = 0.95
    const val COOL_STATIONARY_RADIUS_M = 35.0
    const val COOL_STATIONARY_DURATION_MS = 3 * 60_000L
    const val SILENT_HOTSPOT_HOLD_MS = 90_000L
    /** Max age before smoothed speed decays back to 0.0 m/s when GPS fixes stop arriving. */
    const val SPEED_FRESHNESS_MAX_AGE_MS = 45_000L
    /** Ground-vehicle plausibility ceiling (~123 mph) to reject cell/Wi-Fi teleport jumps. */
    const val MAX_PLAUSIBLE_GROUND_SPEED_MPS = 55.0
    /** Coarse accuracy ceiling above which delta-position jumps are ignored for speed estimation. */
    const val MAX_DELTA_POS_ACCURACY_M = 80.0f
    /** Max GNSS speed uncertainty (m/s) to trust raw Doppler speed directly. */
    const val MAX_TRUSTED_DOPPLER_ACCURACY_MPS = 3.5f
    private const val SPEED_EMA_ALPHA = 0.45

    private val lock = Any()

    @Volatile
    var state: State = State.STATIONARY
        private set

    @Volatile
    var lastSpeedMps: Double = 0.0
        private set

    @Volatile
    var smoothedSpeedMps: Double = 0.0
        private set

    private var hasSmoothedSpeedSample: Boolean = false
    private var stationaryAnchorLat: Double? = null
    private var stationaryAnchorLon: Double? = null
    private var dwellAnchorLat: Double? = null
    private var dwellAnchorLon: Double? = null
    private var dwellStartMs: Long = 0L
    private var prevFixLat: Double? = null
    private var prevFixLon: Double? = null
    private var prevFixMs: Long = 0L

    @Volatile
    private var silentHotspotUntilMs: Long = 0L

    fun onLocation(location: Location, nowMs: Long? = null): State {
        val ts = nowMs ?: location.time.takeIf { it > 0L } ?: System.currentTimeMillis()
        val dopplerTrusted = location.hasSpeed() && (
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
                !location.hasSpeedAccuracy() ||
                location.speedAccuracyMetersPerSecond <= MAX_TRUSTED_DOPPLER_ACCURACY_MPS
            )
        val explicitSpeed = if (dopplerTrusted) location.speed.toDouble() else null
        val accuracyM = if (location.hasAccuracy()) location.accuracy else null
        return onLocation(
            lat = location.latitude,
            lon = location.longitude,
            speedMps = explicitSpeed,
            timestampMs = ts,
            accuracyM = accuracyM
        )
    }

    fun onLocation(
        lat: Double,
        lon: Double,
        speedMps: Double?,
        timestampMs: Long,
        accuracyM: Float? = null
    ): State = synchronized(lock) {
        if (!lat.isFinite() || !lon.isFinite()) return state

        val coarseAccuracy = accuracyM != null && accuracyM.isFinite() && accuracyM > MAX_DELTA_POS_ACCURACY_M
        val impliedSpeedMps = run {
            val pLat = prevFixLat
            val pLon = prevFixLon
            val pMs = prevFixMs
            if (!coarseAccuracy && pLat != null && pLon != null && timestampMs > pMs) {
                val dtSec = (timestampMs - pMs) / 1000.0
                if (dtSec >= 0.25) {
                    val raw = KokohoPostureEngine.haversineMeters(pLat, pLon, lat, lon) / dtSec
                    if (raw <= MAX_PLAUSIBLE_GROUND_SPEED_MPS) raw else null
                } else null
            } else null
        }
        val explicitValid = speedMps != null &&
            speedMps.isFinite() &&
            speedMps >= 0.0 &&
            speedMps <= MAX_PLAUSIBLE_GROUND_SPEED_MPS
        val sampleSpeed: Double? = when {
            explicitValid -> speedMps
            impliedSpeedMps != null -> impliedSpeedMps
            else -> null
        }
        val effectiveSpeed = sampleSpeed ?: smoothedSpeedMps
        lastSpeedMps = effectiveSpeed
        if (sampleSpeed != null) {
            smoothedSpeedMps = if (hasSmoothedSpeedSample) {
                SPEED_EMA_ALPHA * sampleSpeed + (1.0 - SPEED_EMA_ALPHA) * smoothedSpeedMps
            } else {
                hasSmoothedSpeedSample = true
                sampleSpeed
            }
        }
        if (!coarseAccuracy || prevFixLat == null) {
            prevFixLat = lat
            prevFixLon = lon
            prevFixMs = timestampMs
        }

        when (state) {
            State.STATIONARY -> {
                val aLat = stationaryAnchorLat
                val aLon = stationaryAnchorLon
                if (aLat == null || aLon == null) {
                    stationaryAnchorLat = lat
                    stationaryAnchorLon = lon
                } else {
                    val displacedM = KokohoPostureEngine.haversineMeters(aLat, aLon, lat, lon)
                    if (displacedM >= ENTER_MOVING_DISPLACEMENT_M && effectiveSpeed >= ENTER_MOVING_MIN_SPEED_MPS) {
                        state = State.MOVING
                        dwellAnchorLat = lat
                        dwellAnchorLon = lon
                        dwellStartMs = timestampMs
                    }
                }
            }
            State.MOVING -> {
                val dLat = dwellAnchorLat
                val dLon = dwellAnchorLon
                if (dLat == null || dLon == null) {
                    dwellAnchorLat = lat
                    dwellAnchorLon = lon
                    dwellStartMs = timestampMs
                } else {
                    val distFromDwellM = KokohoPostureEngine.haversineMeters(dLat, dLon, lat, lon)
                    if (distFromDwellM > COOL_STATIONARY_RADIUS_M) {
                        dwellAnchorLat = lat
                        dwellAnchorLon = lon
                        dwellStartMs = timestampMs
                    } else if (timestampMs - dwellStartMs >= COOL_STATIONARY_DURATION_MS) {
                        state = State.STATIONARY
                        stationaryAnchorLat = lat
                        stationaryAnchorLon = lon
                        dwellAnchorLat = null
                        dwellAnchorLon = null
                        dwellStartMs = 0L
                    }
                }
            }
        }
        state
    }

    /** Records silent Hub hotspot acknowledgement without altering any UI state or notifications. */
    fun recordSilentHotspotAck(nowMs: Long = System.currentTimeMillis(), holdMs: Long = SILENT_HOTSPOT_HOLD_MS) {
        val until = nowMs + holdMs.coerceAtLeast(1_000L)
        if (until > silentHotspotUntilMs) {
            silentHotspotUntilMs = until
        }
    }

    fun isSilentHotspotActive(nowMs: Long = System.currentTimeMillis()): Boolean =
        silentHotspotUntilMs > 0L && nowMs <= silentHotspotUntilMs

    /**
     * On `!BuildConfig.DEBUG`, unflagged ambient `KnownDeviceEntity` / `DeviceDetailsEntity` rows
     * are suppressed while [State.STATIONARY].
     */
    fun shouldWriteUnflaggedHistory(isDebug: Boolean = BuildConfig.DEBUG): Boolean =
        isDebug || state == State.MOVING

    /**
     * Non-TPMS `Tier B` (wide candidate MAC prefixes and investigative RF sweep peaks) is shared ONLY when:
     *  - `isDebug && isSharingActive` (continuous sharing to `kokoho-next.tucsoncommunity.online`), OR
     *  - `state == MOVING`, OR
     *  - `/v1/room/ingest` returned silent `"collect_investigative_context": true`.
     */
    fun shouldShareNonTpmsTierB(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        isDebug: Boolean = BuildConfig.DEBUG
    ): Boolean {
        if (!KokohoSignatures.isSharingActive(context)) return false
        return isDebug || state == State.MOVING || isSilentHotspotActive(nowMs)
    }

    /**
     * On `BuildConfig.DEBUG`, when `KokohoSignatures.isSharingActive(context)` is enabled, all signals
     * are collected and shared continuously to `kokoho-next.tucsoncommunity.online`.
     */
    fun shouldShareAllSignalsContinuously(
        context: Context,
        isDebug: Boolean = BuildConfig.DEBUG
    ): Boolean = isDebug && KokohoSignatures.isSharingActive(context)

    /**
     * Non-own TPMS readings (`!KokohoSignatures.isOwnVehicleTpms`) are ALWAYS collected whenever ANY
     * possible vehicle/ground detection is active (even while [State.STATIONARY]), as well as when
     * [State.MOVING], during a silent hotspot ack, or on `BuildConfig.DEBUG`.
     */
    fun shouldCollectNonOwnTpms(
        hasActiveGroundOrVehicleDetection: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        isDebug: Boolean = BuildConfig.DEBUG
    ): Boolean = hasActiveGroundOrVehicleDetection || isDebug || state == State.MOVING || isSilentHotspotActive(nowMs)

    /**
     * Single-source smoothed ground speed (m/s) combining trusted GNSS Doppler speed and
     * windowed delta-position fallback, decaying to 0.0 if no fresh fix arrived within 45 s.
     */
    fun effectiveSpeedMps(nowMs: Long = System.currentTimeMillis()): Double = synchronized(lock) {
        if (!hasSmoothedSpeedSample || prevFixMs <= 0L) return 0.0
        val ageMs = nowMs - prevFixMs
        if (ageMs > SPEED_FRESHNESS_MAX_AGE_MS) 0.0 else smoothedSpeedMps
    }

    fun reset() = synchronized(lock) {
        state = State.STATIONARY
        lastSpeedMps = 0.0
        smoothedSpeedMps = 0.0
        hasSmoothedSpeedSample = false
        stationaryAnchorLat = null
        stationaryAnchorLon = null
        dwellAnchorLat = null
        dwellAnchorLon = null
        dwellStartMs = 0L
        prevFixLat = null
        prevFixLon = null
        prevFixMs = 0L
        silentHotspotUntilMs = 0L
    }
}
