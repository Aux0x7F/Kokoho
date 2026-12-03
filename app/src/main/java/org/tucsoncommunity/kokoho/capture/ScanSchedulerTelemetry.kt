package org.tucsoncommunity.kokoho.capture

import android.util.Log
import org.tucsoncommunity.kokoho.BuildConfig
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight debug-only structured telemetry for [ScanScheduler] and [SensorHealthSupervisor].
 * Zero runtime work in release builds unless explicitly enabled in unit tests via [forceEnableForTest].
 */
object ScanSchedulerTelemetry {

    private const val TAG = "KokohoScanTelemetry"
    private const val MAX_REVISIT_SAMPLES = 512
    private const val MAX_HEALTH_TRANSITIONS = 64
    private const val LOG_INTERVAL_MS = 60_000L

    data class RevisitStats(
        val sampleCount: Int,
        val p50Ms: Long,
        val p95Ms: Long,
        val maxMs: Long
    )

    data class HealthTransition(
        val timestampMs: Long,
        val sensor: String,
        val fromState: String,
        val toState: String,
        val reason: String
    )

    data class Snapshot(
        val uplinkRevisit: RevisitStats,
        val leaseTriggers: Map<String, Int>,
        val leaseEarlyExits: Map<String, Int>,
        val wifiSsidAttempts: Int,
        val wifiSsidCaptures: Int,
        val tpmsSlices: Int,
        val tpmsBursts: Long,
        val tpmsDecodes: Long,
        val healthTransitions: List<HealthTransition>
    ) {
        val wifiSsidCaptureRatePct: Double
            get() = if (wifiSsidAttempts <= 0) 0.0 else (wifiSsidCaptures.toDouble() * 100.0) / wifiSsidAttempts.toDouble()
    }

    @Volatile
    internal var forceEnableForTest: Boolean = false

    private val isEnabled: Boolean
        get() = BuildConfig.DEBUG || forceEnableForTest

    private val lock = Any()
    private val uplinkRevisitRing = LongArray(MAX_REVISIT_SAMPLES)
    private var uplinkRevisitCount = 0
    private var uplinkRevisitWriteIdx = 0
    private var lastUplinkVisitMs = 0L

    private val leaseTriggers = ConcurrentHashMap<String, AtomicInteger>()
    private val leaseEarlyExits = ConcurrentHashMap<String, AtomicInteger>()
    private val wifiSsidAttempts = AtomicInteger(0)
    private val wifiSsidCaptures = AtomicInteger(0)
    private val tpmsSlices = AtomicInteger(0)
    private val tpmsBursts = AtomicLong(0L)
    private val tpmsDecodes = AtomicLong(0L)
    private val healthTransitions = ArrayDeque<HealthTransition>()

    @Volatile
    private var lastLogAtMs = 0L

    fun recordUplinkBandVisit(nowMs: Long) {
        if (!isEnabled) return
        synchronized(lock) {
            val prev = lastUplinkVisitMs
            lastUplinkVisitMs = nowMs
            if (prev > 0L && nowMs > prev) {
                val delta = nowMs - prev
                uplinkRevisitRing[uplinkRevisitWriteIdx] = delta
                uplinkRevisitWriteIdx = (uplinkRevisitWriteIdx + 1) % MAX_REVISIT_SAMPLES
                if (uplinkRevisitCount < MAX_REVISIT_SAMPLES) uplinkRevisitCount++
            }
        }
        maybeLogSummary(nowMs)
    }

    fun recordUplinkRevisitDeltaMs(deltaMs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (!isEnabled || deltaMs < 0L) return
        synchronized(lock) {
            uplinkRevisitRing[uplinkRevisitWriteIdx] = deltaMs
            uplinkRevisitWriteIdx = (uplinkRevisitWriteIdx + 1) % MAX_REVISIT_SAMPLES
            if (uplinkRevisitCount < MAX_REVISIT_SAMPLES) uplinkRevisitCount++
        }
        maybeLogSummary(nowMs)
    }

    fun recordLeaseTriggered(cueType: String, nowMs: Long = System.currentTimeMillis()) {
        if (!isEnabled) return
        leaseTriggers.computeIfAbsent(cueType) { AtomicInteger(0) }.incrementAndGet()
        maybeLogSummary(nowMs)
    }

    fun recordLeaseEarlyExit(cueType: String, nowMs: Long = System.currentTimeMillis()) {
        if (!isEnabled) return
        leaseEarlyExits.computeIfAbsent(cueType) { AtomicInteger(0) }.incrementAndGet()
        maybeLogSummary(nowMs)
    }

    fun recordWifiSsidAttempt() {
        if (!isEnabled) return
        wifiSsidAttempts.incrementAndGet()
    }

    fun recordWifiSsidCaptured() {
        if (!isEnabled) return
        wifiSsidCaptures.incrementAndGet()
    }

    fun recordTpmsSlice(bursts: Int, decodes: Int, nowMs: Long = System.currentTimeMillis()) {
        if (!isEnabled) return
        tpmsSlices.incrementAndGet()
        if (bursts > 0) tpmsBursts.addAndGet(bursts.toLong())
        if (decodes > 0) tpmsDecodes.addAndGet(decodes.toLong())
        maybeLogSummary(nowMs)
    }

    fun recordHealthTransition(
        sensor: String,
        fromState: String,
        toState: String,
        reason: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (!isEnabled) return
        synchronized(lock) {
            if (healthTransitions.size >= MAX_HEALTH_TRANSITIONS) {
                healthTransitions.removeFirst()
            }
            healthTransitions.addLast(
                HealthTransition(
                    timestampMs = nowMs,
                    sensor = sensor,
                    fromState = fromState,
                    toState = toState,
                    reason = reason
                )
            )
        }
        runCatching {
            Log.d(TAG, "health_transition sensor=$sensor from=$fromState to=$toState reason=$reason")
        }
    }

    fun snapshot(): Snapshot {
        val revisit = synchronized(lock) {
            if (uplinkRevisitCount == 0) {
                RevisitStats(0, 0L, 0L, 0L)
            } else {
                val sorted = LongArray(uplinkRevisitCount) { uplinkRevisitRing[it] }
                sorted.sort()
                val p50 = sorted[((sorted.size - 1) * 0.50).toInt().coerceIn(0, sorted.lastIndex)]
                val p95 = sorted[((sorted.size - 1) * 0.95).toInt().coerceIn(0, sorted.lastIndex)]
                RevisitStats(sorted.size, p50, p95, sorted.last())
            }
        }
        val transitionsCopy = synchronized(lock) { healthTransitions.toList() }
        return Snapshot(
            uplinkRevisit = revisit,
            leaseTriggers = leaseTriggers.mapValues { it.value.get() },
            leaseEarlyExits = leaseEarlyExits.mapValues { it.value.get() },
            wifiSsidAttempts = wifiSsidAttempts.get(),
            wifiSsidCaptures = wifiSsidCaptures.get(),
            tpmsSlices = tpmsSlices.get(),
            tpmsBursts = tpmsBursts.get(),
            tpmsDecodes = tpmsDecodes.get(),
            healthTransitions = transitionsCopy
        )
    }

    fun formatReport(): String {
        if (!isEnabled) return "(ScanSchedulerTelemetry disabled in release build)"
        val snap = snapshot()
        val sb = StringBuilder()
        sb.appendLine(
            "799-815 MHz Revisit: n=${snap.uplinkRevisit.sampleCount}, " +
                "p50=${snap.uplinkRevisit.p50Ms}ms, p95=${snap.uplinkRevisit.p95Ms}ms, max=${snap.uplinkRevisit.maxMs}ms"
        )
        sb.appendLine(
            String.format(
                Locale.US,
                "Wi-Fi SSID Micro-Park: %d/%d captured (%.1f%%)",
                snap.wifiSsidCaptures,
                snap.wifiSsidAttempts,
                snap.wifiSsidCaptureRatePct
            )
        )
        sb.appendLine(
            "TPMS Slices: slices=${snap.tpmsSlices}, bursts=${snap.tpmsBursts}, decodes=${snap.tpmsDecodes}"
        )
        if (snap.leaseTriggers.isNotEmpty()) {
            val leases = snap.leaseTriggers.entries.sortedBy { it.key }.joinToString(", ") { (k, v) ->
                val early = snap.leaseEarlyExits[k] ?: 0
                "$k=$v(early=$early)"
            }
            sb.appendLine("Investigative Leases: $leases")
        } else {
            sb.appendLine("Investigative Leases: none")
        }
        if (snap.healthTransitions.isNotEmpty()) {
            sb.appendLine("Recent Sensor Health Transitions (${snap.healthTransitions.size}):")
            for (tr in snap.healthTransitions.takeLast(12)) {
                sb.appendLine("  ts=${tr.timestampMs} ${tr.sensor}: ${tr.fromState} -> ${tr.toState} (${tr.reason})")
            }
        }
        return sb.toString().trimEnd()
    }

    private fun maybeLogSummary(nowMs: Long) {
        if (!BuildConfig.DEBUG) return
        val prev = lastLogAtMs
        if (prev != 0L && nowMs - prev < LOG_INTERVAL_MS) return
        lastLogAtMs = nowMs
        val snap = snapshot()
        runCatching {
            Log.d(
                TAG,
                String.format(
                    Locale.US,
                    "uplink_revisit_p50=%dms p95=%dms max=%dms n=%d wifi_ssid=%d/%d tpms_slices=%d decodes=%d leases=%s",
                    snap.uplinkRevisit.p50Ms,
                    snap.uplinkRevisit.p95Ms,
                    snap.uplinkRevisit.maxMs,
                    snap.uplinkRevisit.sampleCount,
                    snap.wifiSsidCaptures,
                    snap.wifiSsidAttempts,
                    snap.tpmsSlices,
                    snap.tpmsDecodes,
                    snap.leaseTriggers
                )
            )
        }
    }

    fun reset() {
        synchronized(lock) {
            uplinkRevisitRing.fill(0L)
            uplinkRevisitCount = 0
            uplinkRevisitWriteIdx = 0
            lastUplinkVisitMs = 0L
            healthTransitions.clear()
        }
        leaseTriggers.clear()
        leaseEarlyExits.clear()
        wifiSsidAttempts.set(0)
        wifiSsidCaptures.set(0)
        tpmsSlices.set(0)
        tpmsBursts.set(0L)
        tpmsDecodes.set(0L)
        lastLogAtMs = 0L
    }
}
