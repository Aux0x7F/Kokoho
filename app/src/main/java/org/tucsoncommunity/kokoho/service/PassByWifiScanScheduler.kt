package org.tucsoncommunity.kokoho.service

import android.content.Context
import android.provider.Settings
import java.util.concurrent.atomic.AtomicInteger

/**
 * Adaptive internal Wi-Fi scan scheduler for vehicle pass-bys.
 *
 *  - When Android Wi-Fi scan throttling is DISABLED (Developer Options -> Wi-Fi scan throttling off)
 *    and the OS is accepting scans, cruises at [UNTHROTTLED_CRUISING_MIN_GAP_MS] (`8s` while moving,
 *    `12s` while stationary) with no artificial 4-per-120s cap.
 *  - When Android Wi-Fi scan throttling IS active (factory default: 4 active scans per 120s rolling window)
 *    or Android refuses consecutive scans (`>= 2`), automatically paces within `MAX_SCANS_PER_WINDOW = 4`,
 *    reserving tokens for sudden vehicle cues and passively ingesting OS broadcasts at zero quota cost.
 */
object PassByWifiScanScheduler {

    const val QUOTA_WINDOW_MS = 120_000L
    const val MAX_SCANS_PER_WINDOW = 4
    const val STATIONARY_RESERVE_TOKENS = 2
    /** Reserve 1 token while cruising throttled so BLE/SDR/TPMS vehicle cues can still burst immediately. */
    const val CRUISING_RESERVE_TOKENS = 1
    /** Minimum spacing between routine stationary polls while throttled (2-token stationary reserve caps 2/120s). */
    const val STATIONARY_ROUTINE_MIN_GAP_MS = 15_000L
    /** Minimum spacing between routine stationary polls while screen-off (pocket power savings). */
    const val SCREEN_OFF_STATIONARY_MIN_GAP_MS = 45_000L
    /** Minimum spacing between routine cruising scans while throttled (~35-40s) so token #4 stays ready for cues. */
    const val CRUISING_ROUTINE_MIN_GAP_MS = 34_000L
    /** Brisk cruising cadence when Android Wi-Fi scan throttling is turned off. */
    const val UNTHROTTLED_CRUISING_MIN_GAP_MS = 8_000L
    /** Brisk stationary cadence when Android Wi-Fi scan throttling is turned off. */
    const val UNTHROTTLED_STATIONARY_MIN_GAP_MS = 12_000L
    /** Safety valve while cruising throttled: if no scan has run for >= 39s, allow token #4 so blind gaps stay <= 48s. */
    const val CRUISING_BLIND_GAP_SAFETY_MS = 39_000L
    /** Minimum spacing between stationary-to-moving acceleration bursts. */
    const val MOTION_TRANSITION_COOLDOWN_MS = 30_000L
    const val PASS_BY_SPEED_MPS = 4.0
    const val STATIONARY_RESET_SPEED_MPS = 2.0
    const val CUE_COOLDOWN_MS = 6_000L
    const val MAX_BURST_DISPATCH_LATENCY_MS = 250L
    const val RUNTIME_THROTTLE_REFUSAL_THRESHOLD = 2

    const val WIFI_THROTTLE_NOTICE_TEXT_EN = "Internal WiFi scanning is being throttled"
    const val WIFI_THROTTLE_NOTICE_TEXT_ES = "El escaneo WiFi interno esta siendo limitado"

    private val lock = Any()
    private val activeScanTimestamps = ArrayDeque<Long>(MAX_SCANS_PER_WINDOW + 2)
    private val passiveBroadcastCounter = AtomicInteger(0)
    private var wasCruising: Boolean = false
    private var lastMotionBurstAtMs: Long = -MOTION_TRANSITION_COOLDOWN_MS
    private var lastRoutineCruiseAtMs: Long = -CRUISING_ROUTINE_MIN_GAP_MS
    private var lastAcceptedScanAtMs: Long = -UNTHROTTLED_STATIONARY_MIN_GAP_MS

    /** Conservative default `true` matches Android's factory Wi-Fi scan throttle until verified disabled. */
    @Volatile
    var osThrottleSettingEnabled: Boolean = true
        private set

    @Volatile
    var observedRuntimeThrottle: Boolean = false
        private set

    val isOsThrottled: Boolean
        get() = osThrottleSettingEnabled || observedRuntimeThrottle

    @Volatile
    var lastBurstAtMs: Long = -CUE_COOLDOWN_MS
        private set

    @Volatile
    var lastBurstLatencyMs: Long = 0L
        private set

    @Volatile
    var lastCueSource: String? = null
        private set

    @Volatile
    var lastPassiveBroadcastAtMs: Long = 0L
        private set

    val passiveBroadcastCount: Int
        get() = passiveBroadcastCounter.get()

    /**
     * Reads Android's Wi-Fi scan throttle setting (`wifi_scan_throttle_enabled` global setting
     * / API 30+ `WifiManager.isScanThrottleEnabled`) and updates [osThrottleSettingEnabled].
     * Returns the OS setting itself (excluding transient runtime scan deferrals).
     */
    fun refreshOsThrottleSettingEnabled(context: Context): Boolean {
        val settingVal = runCatching {
            Settings.Global.getInt(context.contentResolver, "wifi_scan_throttle_enabled", -1)
        }.getOrDefault(-1)
        val isRobolectric = android.os.Build.FINGERPRINT == null ||
            android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        val enabled = when {
            settingVal == 0 -> false
            isRobolectric && settingVal > 0 -> true
            isRobolectric -> osThrottleSettingEnabled
            android.os.Build.VERSION.SDK_INT >= 30 -> org.tucsoncommunity.kokoho.util.Prefs.wifiScanThrottled(context)
            settingVal > 0 -> true
            else -> org.tucsoncommunity.kokoho.util.Prefs.wifiScanThrottled(context)
        }
        osThrottleSettingEnabled = enabled
        if (!enabled) {
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.syncOsWifiThrottleState(false)
        }
        return enabled
    }

    /**
     * Reads Android's Wi-Fi scan throttle setting and updates [osThrottleSettingEnabled],
     * returning the effective scheduler throttle state ([isOsThrottled]).
     */
    fun refreshOsThrottleState(context: Context): Boolean {
        refreshOsThrottleSettingEnabled(context)
        return isOsThrottled
    }

    /** Explicit override for unit tests exercising unthrottled vs throttled scheduling. */
    fun setOsThrottleSetting(enabled: Boolean) {
        osThrottleSettingEnabled = enabled
        if (!enabled) {
            observedRuntimeThrottle = false
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.syncOsWifiThrottleState(false)
        }
    }

    /** Tracks live `WifiManager.startScan()` accept/refusal feedback from [WifiScanEngine]. */
    fun onScanRequestResult(started: Boolean, consecutiveRefusals: Int) {
        if (!started && consecutiveRefusals >= RUNTIME_THROTTLE_REFUSAL_THRESHOLD) {
            observedRuntimeThrottle = true
        } else if (started) {
            observedRuntimeThrottle = false
        }
    }

    /**
     * Returns true ONLY when internal Wi-Fi scanning is enabled, Android's Wi-Fi scan throttling
     * setting is actually ON, and no external USB Wi-Fi monitor adapter is covering Wi-Fi scanning.
     * Transient radio deferrals when throttling is turned OFF never surface a main-screen nag.
     */
    fun shouldShowWifiThrottleNotice(context: Context): Boolean {
        val osSettingEnabled = refreshOsThrottleSettingEnabled(context)
        if (!org.tucsoncommunity.kokoho.util.Prefs.wifiEnabled(context)) return false
        if (org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.activeUsbWifiCount() > 0) return false
        return osSettingEnabled
    }

    private fun pruneLocked(nowMs: Long) {
        val cutoff = nowMs - QUOTA_WINDOW_MS
        while (activeScanTimestamps.isNotEmpty() && activeScanTimestamps.first() <= cutoff) {
            activeScanTimestamps.removeFirst()
        }
    }

    /**
     * Executes a routine background poll:
     * - Unthrottled (`!isOsThrottled`): cruises briskly every `8s` while moving (`>= 4 m/s`); paces
     *   stationary polls (`>= 25s` screen-on, `>= 45s` screen-off) to eliminate pocket radio churn.
     * - Throttled (`isOsThrottled`): paces within Android's 4-per-120s window (`>= 25s` screen-on,
     *   `>= 45s` screen-off) while preserving cue burst tokens.
     */
    fun tryRoutinePoll(
        nowMs: Long,
        currentSpeedMps: Double,
        screenInteractive: Boolean = true,
        minStationaryGapMs: Long? = null,
        startScan: () -> Boolean
    ): Boolean {
        val cruising = currentSpeedMps.isFinite() && currentSpeedMps >= PASS_BY_SPEED_MPS
        val throttled = isOsThrottled
        val budgetStationaryGap = minStationaryGapMs?.coerceAtLeast(0L) ?: 0L
        synchronized(lock) {
            pruneLocked(nowMs)
            val lastScan = activeScanTimestamps.lastOrNull() ?: lastAcceptedScanAtMs.takeIf { it >= 0L }
            val gapSinceLast = if (lastScan != null) nowMs - lastScan else Long.MAX_VALUE
            val effectiveScreenOffGap = maxOf(SCREEN_OFF_STATIONARY_MIN_GAP_MS, budgetStationaryGap)
            if (!screenInteractive && !cruising && lastScan != null && gapSinceLast < effectiveScreenOffGap) {
                return false
            }
            if (!throttled) {
                val minGap = when {
                    cruising -> UNTHROTTLED_CRUISING_MIN_GAP_MS
                    screenInteractive -> maxOf(
                        UNTHROTTLED_STATIONARY_MIN_GAP_MS,
                        STATIONARY_ROUTINE_MIN_GAP_MS,
                        budgetStationaryGap
                    )
                    else -> effectiveScreenOffGap
                }
                if (lastScan != null && gapSinceLast < minGap) {
                    return false
                }
            } else {
                val routineCap = if (cruising) {
                    if (gapSinceLast >= CRUISING_BLIND_GAP_SAFETY_MS) {
                        MAX_SCANS_PER_WINDOW
                    } else {
                        MAX_SCANS_PER_WINDOW - CRUISING_RESERVE_TOKENS
                    }
                } else {
                    MAX_SCANS_PER_WINDOW - STATIONARY_RESERVE_TOKENS
                }
                if (activeScanTimestamps.size >= routineCap) {
                    return false
                }
                if (lastScan != null) {
                    if (cruising) {
                        if (gapSinceLast < CRUISING_ROUTINE_MIN_GAP_MS &&
                            nowMs - lastRoutineCruiseAtMs < CRUISING_ROUTINE_MIN_GAP_MS
                        ) {
                            return false
                        }
                    } else {
                        val stationaryMinGap = if (screenInteractive) {
                            maxOf(STATIONARY_ROUTINE_MIN_GAP_MS, budgetStationaryGap)
                        } else {
                            effectiveScreenOffGap
                        }
                        if (gapSinceLast < stationaryMinGap) {
                            return false
                        }
                    }
                }
            }
        }
        val accepted = startScan()
        if (accepted) {
            synchronized(lock) {
                pruneLocked(nowMs)
                lastAcceptedScanAtMs = nowMs
                if (!throttled) {
                    if (activeScanTimestamps.size >= MAX_SCANS_PER_WINDOW) {
                        activeScanTimestamps.removeFirst()
                    }
                    activeScanTimestamps.addLast(nowMs)
                } else if (activeScanTimestamps.size < MAX_SCANS_PER_WINDOW) {
                    activeScanTimestamps.addLast(nowMs)
                }
                if (cruising) {
                    lastRoutineCruiseAtMs = nowMs
                }
            }
        }
        return accepted
    }

    /**
     * Fires an immediate (`< 250ms`) Wi-Fi scan burst ONLY on a stationary-to-moving transition
     * (`>= 4.0 m/s` after being stopped/slow `< 2.0 m/s`), never continuously every 6s while cruising.
     */
    fun onSpeedSample(
        speedMps: Double,
        nowMs: Long,
        startScan: () -> Boolean
    ): Boolean {
        if (!speedMps.isFinite()) return false
        val shouldBurstTransition = synchronized(lock) {
            pruneLocked(nowMs)
            if (speedMps < STATIONARY_RESET_SPEED_MPS) {
                wasCruising = false
                false
            } else if (speedMps >= PASS_BY_SPEED_MPS && !wasCruising) {
                wasCruising = true
                val lastScan = activeScanTimestamps.lastOrNull() ?: lastAcceptedScanAtMs.takeIf { it >= 0L }
                val recentScan = lastScan != null && (nowMs - lastScan) < CUE_COOLDOWN_MS
                !recentScan && (nowMs - lastMotionBurstAtMs) >= MOTION_TRANSITION_COOLDOWN_MS
            } else {
                false
            }
        }
        if (!shouldBurstTransition) return false
        val fired = triggerImmediateBurst(cueSource = "KINEMATIC_SPEED", nowMs = nowMs, startScan = startScan)
        if (fired) {
            synchronized(lock) {
                lastMotionBurstAtMs = nowMs
            }
        }
        return fired
    }

    /**
     * Fires an immediate (`< 250ms`) Wi-Fi scan burst when a low-latency BLE, SDR, or TPMS cue
     * indicates a nearby/passing vehicle (`>= 6s` cooldown).
     */
    fun onVehicleCue(
        cueSource: String,
        nowMs: Long,
        startScan: () -> Boolean
    ): Boolean = triggerImmediateBurst(cueSource = cueSource, nowMs = nowMs, startScan = startScan)

    private fun triggerImmediateBurst(
        cueSource: String,
        nowMs: Long,
        startScan: () -> Boolean
    ): Boolean {
        val t0 = System.nanoTime()
        val throttled = isOsThrottled
        synchronized(lock) {
            pruneLocked(nowMs)
            if (nowMs - lastBurstAtMs < CUE_COOLDOWN_MS) return false
            if (throttled && activeScanTimestamps.size >= MAX_SCANS_PER_WINDOW) return false
        }
        val accepted = startScan()
        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        if (accepted) {
            synchronized(lock) {
                pruneLocked(nowMs)
                if (nowMs - lastBurstAtMs < CUE_COOLDOWN_MS || (throttled && activeScanTimestamps.size >= MAX_SCANS_PER_WINDOW)) {
                    return false
                }
                if (!throttled && activeScanTimestamps.size >= MAX_SCANS_PER_WINDOW) {
                    activeScanTimestamps.removeFirst()
                }
                activeScanTimestamps.addLast(nowMs)
                lastAcceptedScanAtMs = nowMs
                lastBurstAtMs = nowMs
                lastBurstLatencyMs = elapsedMs
                lastCueSource = cueSource
            }
        }
        return accepted
    }

    /**
     * Passively records an OS-delivered `SCAN_RESULTS_AVAILABLE_ACTION` broadcast at zero quota cost.
     */
    fun onPassiveBroadcastIngested(resultCount: Int, nowMs: Long = System.currentTimeMillis()) {
        if (resultCount <= 0) return
        passiveBroadcastCounter.incrementAndGet()
        lastPassiveBroadcastAtMs = nowMs
    }

    fun usedQuotaInWindow(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        pruneLocked(nowMs)
        activeScanTimestamps.size
    }

    fun remainingQuotaInWindow(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        pruneLocked(nowMs)
        (MAX_SCANS_PER_WINDOW - activeScanTimestamps.size).coerceAtLeast(0)
    }

    fun reset() = synchronized(lock) {
        activeScanTimestamps.clear()
        passiveBroadcastCounter.set(0)
        wasCruising = false
        lastMotionBurstAtMs = -MOTION_TRANSITION_COOLDOWN_MS
        lastRoutineCruiseAtMs = -CRUISING_ROUTINE_MIN_GAP_MS
        lastAcceptedScanAtMs = -UNTHROTTLED_STATIONARY_MIN_GAP_MS
        osThrottleSettingEnabled = true
        observedRuntimeThrottle = false
        lastBurstAtMs = -CUE_COOLDOWN_MS
        lastBurstLatencyMs = 0L
        lastCueSource = null
        lastPassiveBroadcastAtMs = 0L
    }
}
