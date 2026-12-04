package org.tucsoncommunity.kokoho.sim

import org.tucsoncommunity.kokoho.capture.KinematicContext
import org.tucsoncommunity.kokoho.capture.ScanCommand
import org.tucsoncommunity.kokoho.capture.ScanScheduler
import org.tucsoncommunity.kokoho.capture.ScanStrategyTable
import org.tucsoncommunity.kokoho.capture.SensorContext
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler
import kotlin.math.abs
import kotlin.math.max

/**
 * Deterministic, physics- and OS-constrained Kokoho Field Simulation Sandbox.
 *
 * Models real field limitations (Android 4-scans/120s foreground Wi-Fi token bucket + scan
 * latency + vehicle closing speed exposure windows, RTL-SDR chunk-by-chunk tune/FFT timing,
 * intermittent 1090 MHz ADS-B overhead passes, and multi-hour witness lifecycles) and outputs
 * a Precision-Recall & Blind-Window scorecard directly against production scheduler & policy code.
 */
object FieldSimulationSandbox {

    data class AndroidWifiOsQuota(
        val windowMs: Long = 120_000L,
        val maxCallsPerWindow: Int = 4,
        val scanLatencyMs: Long = 3_500L
    ) {
        private val acceptedAt = ArrayDeque<Long>()
        var totalRequested: Int = 0
            private set
        var totalAccepted: Int = 0
            private set
        var totalRefused: Int = 0
            private set
        val scanCompletionTimes = ArrayList<Long>()

        fun startScan(nowMs: Long): Boolean {
            totalRequested++
            while (acceptedAt.isNotEmpty() && nowMs - acceptedAt.first() >= windowMs) {
                acceptedAt.removeFirst()
            }
            if (acceptedAt.size >= maxCallsPerWindow) {
                totalRefused++
                return false
            }
            acceptedAt.addLast(nowMs)
            totalAccepted++
            scanCompletionTimes += (nowMs + scanLatencyMs)
            return true
        }
    }

    data class PassingCruiserEncounter(
        val label: String,
        val peakEncounterAtMs: Long,
        val wifiExposureHalfWindowMs: Long = 5_000L,
        val emitsBleCueAtMs: Long? = null
    )

    data class WifiDriveScorecard(
        val driveDurationMs: Long,
        val totalAcceptedScans: Int,
        val totalOsRefusals: Int,
        val maxBlindGapMs: Long,
        val encountersTotal: Int,
        val encountersDetected: Int,
        val cueBurstsFired: Int,
        val maxCueLatencyMs: Long
    ) {
        val recallPct: Double
            get() = if (encountersTotal == 0) 100.0 else (encountersDetected * 100.0) / encountersTotal
    }

    /**
     * Simulates a continuous urban drive with stops, 35-45 mph cruising, and passing patrol units
     * under Android's strict 4-scans/120s OS foreground limit.
     */
    fun simulateUrbanWifiDrive(
        durationMs: Long = 10 * 60_000L,
        routinePollIntervalMs: Long = 10_000L,
        gpsIntervalMs: Long = 3_000L,
        encounters: List<PassingCruiserEncounter>,
        speedProfileMps: (Long) -> Double = { elapsedMs ->
            // Alternate 20s red-light stop + 100s cruising at 16.5 m/s (~37 mph), matching Speedway Blvd
            val phase = elapsedMs % 120_000L
            if (phase < 20_000L) 0.0 else 16.5
        }
    ): WifiDriveScorecard {
        PassByWifiScanScheduler.reset()
        val os = AndroidWifiOsQuota()
        val t0 = 1_796_328_000_000L
        var nextRoutine = t0
        var nextGps = t0
        var cueBursts = 0
        var maxCueLatency = 0L
        val firedCues = HashSet<String>()

        var now = t0
        val stepMs = 1_000L
        while (now <= t0 + durationMs) {
            val elapsed = now - t0
            val speed = speedProfileMps(elapsed)

            if (now >= nextGps) {
                PassByWifiScanScheduler.onSpeedSample(speed, now) { os.startScan(now) }
                nextGps += gpsIntervalMs
            }

            for (enc in encounters) {
                val relCue = enc.emitsBleCueAtMs ?: continue
                val cueAt = t0 + relCue
                if (cueAt in (now - stepMs + 1)..now && firedCues.add(enc.label)) {
                    val ok = PassByWifiScanScheduler.onVehicleCue("BLE_VEHICLE_CUE", now) { os.startScan(now) }
                    if (ok) {
                        cueBursts++
                        maxCueLatency = max(maxCueLatency, PassByWifiScanScheduler.lastBurstLatencyMs)
                    }
                }
            }

            if (now >= nextRoutine) {
                PassByWifiScanScheduler.tryRoutinePoll(now, speed) { os.startScan(now) }
                nextRoutine += routinePollIntervalMs
            }

            now += stepMs
        }

        val completions = os.scanCompletionTimes.sorted()
        var maxBlindGap = 0L
        if (completions.isEmpty()) {
            maxBlindGap = durationMs
        } else {
            maxBlindGap = max(maxBlindGap, completions.first() - t0)
            for (i in 1 until completions.size) {
                maxBlindGap = max(maxBlindGap, completions[i] - completions[i - 1])
            }
            maxBlindGap = max(maxBlindGap, (t0 + durationMs) - completions.last())
        }

        val detected = encounters.count { enc ->
            val targetMs = t0 + enc.peakEncounterAtMs
            completions.any { abs(it - targetMs) <= enc.wifiExposureHalfWindowMs }
        }

        return WifiDriveScorecard(
            driveDurationMs = durationMs,
            totalAcceptedScans = os.totalAccepted,
            totalOsRefusals = os.totalRefused,
            maxBlindGapMs = maxBlindGap,
            encountersTotal = encounters.size,
            encountersDetected = detected,
            cueBurstsFired = cueBursts,
            maxCueLatencyMs = maxCueLatency
        )
    }

    data class SdrBandSweepScorecard(
        val totalChunks: Int,
        val estimatedSweepMs: Long,
        val commercialUhfChunks: Int,
        val commercialVhfChunks: Int,
        val pcwinBurstPoiPct: Double,
        val onlineAdsbSlicesPerMin: Int,
        val allAirAdsbSlicesPerMin: Int,
        val maxUplinkRevisitGapMs: Long
    )

    /**
     * Simulates RTL-SDR chunk sweep geometry (using actual [RadioWatch.BANDS]) + [ScanScheduler]
     * intermittent 1090 MHz ADS-B scheduling over a 60-second overhead helicopter pass while Hub SSE is online.
     */
    fun simulateSdrTacticalSweepAndOverheadHeli(
        sampleRate: Int = 2_048_000,
        msPerChunk: Long = 86L,
        pcwinBurstDurationMs: Long = 2_500L
    ): SdrBandSweepScorecard {
        val centers = RadioWatch.plan(RadioWatch.Config(bands = RadioWatch.BANDS))
        val totalChunks = centers.size
        val estimatedSweepMs = totalChunks * msPerChunk

        // Verify zero purely commercial VHF (150.8-154.0, 156.2-161.8) or UHF (450-457.8, 461.0-464.8, 466.0-470.0) chunks
        val commercialVhf = centers.count { hz ->
            (hz in 150_800_000L..153_900_000L) || (hz in 156_500_000L..161_500_000L)
        }
        val commercialUhf = centers.count { hz ->
            (hz in 450_000_000L..457_500_000L) || (hz in 461_200_000L..464_500_000L) || (hz in 466_200_000L..470_000_000L)
        }

        // First-order Probability of Intercept for a random PTT burst of duration D across sweep cycle T
        val poi = ((pcwinBurstDurationMs.toDouble() / estimatedSweepMs.coerceAtLeast(1L).toDouble()) * 100.0)
            .coerceIn(0.0, 100.0)

        val table = ScanStrategyTable.DEFAULT
        val kin = KinematicContext(speedMph = 35.0, hasVerifiedAgentTpmsWatchlist = false)

        fun runSchedulerMinute(allAirMode: Boolean): Pair<Int, Long> {
            var state = ScanScheduler.SchedulerState()
            var now = 100_000L
            val end = now + 60_000L
            var adsbCount = 0
            val uplinkVisits = ArrayList<Long>()
            while (now < end) {
                val sensor = SensorContext(
                    sdrCount = 1,
                    hubAdsbLastSeenMs = now - 5_000L, // Hub SSE online & fresh
                    allAircraftMapMode = allAirMode
                )
                val out = ScanScheduler.advance(table, state, sensor, kin, now)
                state = out.nextState
                val step = when (val c = out.command) {
                    is ScanCommand.SdrSweepBand -> {
                        if (c.band.name == "UPLINK_799_815") uplinkVisits += now
                        c.dwellMs
                    }
                    is ScanCommand.SdrAdsbListen -> {
                        adsbCount++
                        c.dwellMs
                    }
                    is ScanCommand.SdrTpmsListen -> c.dwellMs
                    else -> 250L
                }
                now += step
            }
            var maxGap = 0L
            for (i in 1 until uplinkVisits.size) {
                maxGap = max(maxGap, uplinkVisits[i] - uplinkVisits[i - 1])
            }
            return adsbCount to maxGap
        }

        val (onlineAdsb, onlineMaxUplinkGap) = runSchedulerMinute(allAirMode = false)
        val (allAirAdsb, allAirMaxUplinkGap) = runSchedulerMinute(allAirMode = true)

        return SdrBandSweepScorecard(
            totalChunks = totalChunks,
            estimatedSweepMs = estimatedSweepMs,
            commercialUhfChunks = commercialUhf,
            commercialVhfChunks = commercialVhf,
            pcwinBurstPoiPct = poi,
            onlineAdsbSlicesPerMin = onlineAdsb,
            allAirAdsbSlicesPerMin = allAirAdsb,
            maxUplinkRevisitGapMs = max(onlineMaxUplinkGap, allAirMaxUplinkGap)
        )
    }
}
