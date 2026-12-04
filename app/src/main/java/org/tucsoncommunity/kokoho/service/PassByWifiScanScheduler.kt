package org.tucsoncommunity.kokoho.service

import java.util.concurrent.atomic.AtomicInteger

/**
 * Mitigates Android's foreground `WifiManager.startScan()` throttling (4 active scans per 120-second rolling window)
 * during vehicle pass-bys (`iss-1795334755310-d8b2e4`).
 *
 *  - Tracks active `startScan()` invocations in a 120s RAM rolling window (`MAX_SCANS_PER_WINDOW = 4`).
 *  - Reserves [STATIONARY_RESERVE_TOKENS] (`2` tokens) while stationary (`< 4.0 m/s`) so sudden vehicle cues
 *    always have immediate scan quota ready.
 *  - Fires an immediate (`0ms` dispatch, `< 250ms`) Wi-Fi scan burst when observer speed reaches `>= 4.0 m/s`
 *    or when a low-latency BLE / SDR / TPMS cue indicates a passing vehicle, enforcing a `>= 6s` burst cooldown.
 *  - Passively ingests all OS-triggered `SCAN_RESULTS_AVAILABLE_ACTION` broadcasts at zero quota cost.
 */
object PassByWifiScanScheduler {

    const val QUOTA_WINDOW_MS = 120_000L
    const val MAX_SCANS_PER_WINDOW = 4
    const val STATIONARY_RESERVE_TOKENS = 2
    /** Reserve 1 token while cruising so BLE/SDR/TPMS vehicle cues can still burst immediately. */
    const val CRUISING_RESERVE_TOKENS = 1
    /** Minimum spacing between routine stationary polls so we don't burn both stationary tokens in 10s. */
    const val STATIONARY_ROUTINE_MIN_GAP_MS = 15_000L
    /** Minimum spacing between routine cruising scans so 3 routine tokens pace evenly (~35-40s) and preserve token #4 for cues. */
    const val CRUISING_ROUTINE_MIN_GAP_MS = 34_000L
    /** Safety valve while cruising: if no scan has run for >= 39s, allow token #4 so blind gaps stay <= 48s. */
    const val CRUISING_BLIND_GAP_SAFETY_MS = 39_000L
    /** Minimum spacing between stationary-to-moving acceleration bursts. */
    const val MOTION_TRANSITION_COOLDOWN_MS = 30_000L
    const val PASS_BY_SPEED_MPS = 4.0
    const val STATIONARY_RESET_SPEED_MPS = 2.0
    const val CUE_COOLDOWN_MS = 6_000L
    const val MAX_BURST_DISPATCH_LATENCY_MS = 250L

    private val lock = Any()
    private val activeScanTimestamps = ArrayDeque<Long>(MAX_SCANS_PER_WINDOW + 2)
    private val passiveBroadcastCounter = AtomicInteger(0)
    private var wasCruising: Boolean = false
    private var lastMotionBurstAtMs: Long = -MOTION_TRANSITION_COOLDOWN_MS
    private var lastRoutineCruiseAtMs: Long = -CRUISING_ROUTINE_MIN_GAP_MS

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

    private fun pruneLocked(nowMs: Long) {
        val cutoff = nowMs - QUOTA_WINDOW_MS
        while (activeScanTimestamps.isNotEmpty() && activeScanTimestamps.first() <= cutoff) {
            activeScanTimestamps.removeFirst()
        }
    }

    /**
     * Executes a routine background poll only if it will not exhaust reserved pass-by burst tokens
     * and respects even cruising pacing (~1 scan / 30s) so driving never creates 60-95s blind windows.
     */
    fun tryRoutinePoll(
        nowMs: Long,
        currentSpeedMps: Double,
        startScan: () -> Boolean
    ): Boolean {
        val cruising = currentSpeedMps.isFinite() && currentSpeedMps >= PASS_BY_SPEED_MPS
        synchronized(lock) {
            pruneLocked(nowMs)
            val lastScan = activeScanTimestamps.lastOrNull()
            val gapSinceLast = if (lastScan != null) nowMs - lastScan else Long.MAX_VALUE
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
                } else if (gapSinceLast < STATIONARY_ROUTINE_MIN_GAP_MS) {
                    return false
                }
            }
        }
        val accepted = startScan()
        if (accepted) {
            synchronized(lock) {
                pruneLocked(nowMs)
                if (activeScanTimestamps.size < MAX_SCANS_PER_WINDOW) {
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
                val lastScan = activeScanTimestamps.lastOrNull()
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
        synchronized(lock) {
            pruneLocked(nowMs)
            if (nowMs - lastBurstAtMs < CUE_COOLDOWN_MS) return false
            if (activeScanTimestamps.size >= MAX_SCANS_PER_WINDOW) return false
        }
        val accepted = startScan()
        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        if (accepted) {
            synchronized(lock) {
                pruneLocked(nowMs)
                if (nowMs - lastBurstAtMs < CUE_COOLDOWN_MS || activeScanTimestamps.size >= MAX_SCANS_PER_WINDOW) {
                    return false
                }
                activeScanTimestamps.addLast(nowMs)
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
        lastBurstAtMs = -CUE_COOLDOWN_MS
        lastBurstLatencyMs = 0L
        lastCueSource = null
        lastPassiveBroadcastAtMs = 0L
    }
}
