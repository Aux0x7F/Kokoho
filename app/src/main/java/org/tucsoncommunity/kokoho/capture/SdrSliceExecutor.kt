package org.tucsoncommunity.kokoho.capture

import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.sdr.AdsbGain
import org.tucsoncommunity.kokoho.sdr.AdsbTracker
import org.tucsoncommunity.kokoho.sdr.ModeS
import org.tucsoncommunity.kokoho.sdr.P25Hunt
import org.tucsoncommunity.kokoho.sdr.SdrDevice
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.sdr.Tpms
import org.tucsoncommunity.kokoho.util.HwLogs

/**
 * Serialized slice-boundary retune + USB bulk-IN buffer flush and TPMS slice executor
 * for RTL-SDR devices. Keeps retunes strictly serialized on slice boundaries so TPMS
 * and narrowband switches never stall the USB bulk endpoint (`iss-1796175246546-a0ba58`).
 */
object SdrSliceExecutor {

    private const val TPMS_OFFSET_HZ = 512_000L
    private const val STALL_RESET_READS = 6
    internal const val ADSB_SLICE_MAX_DWELL_MS = 4_500L

    /**
     * Computes the effective ADS-B slice deadline. When the base dwell expires and [tracker]
     * holds at least one fresh single CPR half (odd or even, missing its mate) received during
     * this slice, extends the slice by [cprHoldExtendMs] capped at [maxTotalDwellMs] (4,500 ms).
     */
    internal fun computeAdsbSliceDeadlineMs(
        sliceStartMs: Long,
        baseDwellMs: Long,
        nowMs: Long,
        currentDeadlineMs: Long,
        alreadyExtended: Boolean,
        tracker: AdsbTracker,
        cprHoldExtendMs: Long = SdrRadio.ADSB_CPR_HOLD_EXTEND_MS,
        maxTotalDwellMs: Long = ADSB_SLICE_MAX_DWELL_MS,
        isPriorityHex: (String) -> Boolean = { true }
    ): Pair<Long, Boolean> {
        if (alreadyExtended) return currentDeadlineMs to true
        if (nowMs < currentDeadlineMs) return currentDeadlineMs to false
        if (!tracker.hasPendingHalfCprFrame(now = nowMs, sinceMs = sliceStartMs, isPriorityHex = isPriorityHex)) {
            return currentDeadlineMs to false
        }
        val maxDeadlineMs = sliceStartMs + maxOf(baseDwellMs, maxTotalDwellMs)
        val extendedDeadlineMs = minOf(currentDeadlineMs + cprHoldExtendMs, maxDeadlineMs)
        if (extendedDeadlineMs <= currentDeadlineMs) return currentDeadlineMs to false
        return extendedDeadlineMs to true
    }

    /**
     * Performs a serialized slice-boundary retune:
     * 1. Changes sample rate only when different.
     * 2. Applies gain when specified.
     * 3. Tunes PLL to [targetHz].
     * 4. Flushes stale USB bulk-IN FIFO via [SdrDevice.resetBuffer].
     * 5. Drains [SdrDevice.settleReads] discard chunks so post-retune samples are clean.
     */
    fun retuneCleanly(
        sdr: SdrDevice,
        targetHz: Long,
        targetSampleRate: Int,
        targetGainTenths: Int? = null,
        discardBuf: ByteArray = ByteArray(16_384)
    ): Boolean {
        if (sdr.sampleRate != targetSampleRate) {
            sdr.setSampleRate(targetSampleRate)
        }
        if (targetGainTenths != null) {
            sdr.setGain(targetGainTenths)
        }
        if (!sdr.tune(targetHz)) {
            return false
        }
        sdr.resetBuffer()
        var zeroReads = 0
        repeat(sdr.settleReads.coerceAtLeast(1)) {
            val n = sdr.read(discardBuf)
            if (n <= 0 && ++zeroReads >= 2) {
                sdr.resetBuffer()
            }
        }
        return !sdr.lost
    }

    /**
     * Executes a single bounded TPMS receive slice on [freqHz] (433.92 MHz or 315 MHz)
     * with serialized entry/exit buffer flushes so the caller's sweep loop never experiences
     * a post-retune bulk-IN stall.
     */
    fun runTpmsSlice(
        sdr: SdrDevice,
        deviceName: String,
        deviceLabel: String,
        freqHz: Long,
        dwellMs: Long,
        sweepSampleRate: Int,
        sweepGainTenths: Int,
        streamXferBytes: Int,
        shouldContinue: () -> Boolean,
        isDeviceGone: () -> Boolean,
        onReading: (Tpms.Reading, Double) -> Unit,
        restoreSweepAfter: Boolean = true,
        logAll: Boolean = false
    ): Pair<Int, Int> {
        val streamBuf = ByteArray(streamXferBytes)
        var gain = AdsbGain.STEPS.last()
        var gainAt = 0L
        var bursts = 0
        var frames = 0
        var consecutiveStalls = 0
        try {
            val locked = retuneCleanly(
                sdr = sdr,
                targetHz = freqHz - TPMS_OFFSET_HZ,
                targetSampleRate = sweepSampleRate,
                targetGainTenths = gain,
                discardBuf = ByteArray(16_384)
            )
            if (!locked) return 0 to 0

            val demod = Tpms.Demod(sdr.sampleRate, TPMS_OFFSET_HZ.toDouble()) { reading, snrDb ->
                onReading(reading, snrDb)
            }
            val until = System.currentTimeMillis() + dwellMs
            var fails = 0
            while (shouldContinue() && !sdr.lost && System.currentTimeMillis() < until) {
                val n = sdr.read(streamBuf)
                if (n <= 0) {
                    if (++fails >= STALL_RESET_READS) {
                        if (isDeviceGone()) break
                        consecutiveStalls++
                        SensorHealthSupervisor.onUsbSdrStallRecovery(deviceName, consecutiveStalls)
                        sdr.resetBuffer()
                        fails = 0
                    }
                    continue
                }
                fails = 0
                SensorHealthSupervisor.onUsbSdrActivity(deviceName)
                val stepNow = System.currentTimeMillis()
                if (P25Hunt.clips(streamBuf, n) * 200 > n && gain > AdsbGain.STEPS.first() && stepNow - gainAt >= 300L) {
                    gain = P25Hunt.lowerGain(gain)
                    sdr.setGain(gain)
                    gainAt = stepNow
                }
                demod.feed(streamBuf, n / 2)
            }
            bursts = demod.bursts
            frames = demod.frames
        } finally {
            if (restoreSweepAfter && !sdr.lost) {
                runCatching {
                    if (sdr.sampleRate != sweepSampleRate) {
                        sdr.setSampleRate(sweepSampleRate)
                    }
                    sdr.setGain(sweepGainTenths)
                    sdr.resetBuffer()
                }
            }
        }
        ScanSchedulerTelemetry.recordTpmsSlice(bursts, frames)
        if (frames > 0 || logAll) {
            HwLogs.sdr.log(
                "$deviceLabel: TPMS slice %.2f MHz (%d ms): %d bursts, %d frames decoded, gain %.1f dB"
                    .format(java.util.Locale.US, freqHz / 1e6, dwellMs, bursts, frames, gain / 10.0)
            )
        }
        return bursts to frames
    }

    /**
     * Executes a single bounded 1090 MHz ADS-B / Mode-S receive slice interleaved inside the SDR sweep
     * loop, with serialized entry/exit sample-rate and buffer flushes so low-altitude and unmarked
     * overhead aircraft are captured locally even when the Hub SSE stream is online.
     */
    fun runAdsbSlice(
        sdr: SdrDevice,
        deviceName: String,
        deviceLabel: String,
        dwellMs: Long,
        tracker: AdsbTracker,
        gain: AdsbGain,
        sweepSampleRate: Int,
        sweepGainTenths: Int,
        streamXferBytes: Int,
        shouldContinue: () -> Boolean,
        isDeviceGone: () -> Boolean,
        location: (() -> Pair<Double, Double>?)?,
        onAircraft: ((List<PoliceAircraft.Plane>, List<String>) -> Unit)?,
        logAll: Boolean = false,
        cprHoldExtendMs: Long = SdrRadio.ADSB_CPR_HOLD_EXTEND_MS,
        maxTotalDwellMs: Long = ADSB_SLICE_MAX_DWELL_MS,
        isPriorityHex: (String) -> Boolean = { true },
        clock: () -> Long = { System.currentTimeMillis() }
    ): Int {
        val streamBuf = ByteArray(streamXferBytes)
        val mag = IntArray(streamXferBytes / 2 + 2 * ModeS.OVERLAP)
        var have = 0
        val demod = ModeS.Demod()
        val frames = ArrayList<ModeS.Frame>()
        var decodedFrames = 0
        var consecutiveStalls = 0
        try {
            val locked = retuneCleanly(
                sdr = sdr,
                targetHz = ModeS.FREQ_HZ,
                targetSampleRate = ModeS.SAMPLE_RATE,
                targetGainTenths = gain.tenths,
                discardBuf = ByteArray(16_384)
            )
            if (!locked) return 0

            val sliceStartMs = clock()
            val baseUntil = sliceStartMs + dwellMs
            var until = baseUntil
            var cprHoldExtended = false
            var fails = 0
            while (shouldContinue() && !sdr.lost) {
                val loopNow = clock()
                if (loopNow >= until) {
                    val (nextDeadline, extendedNow) = computeAdsbSliceDeadlineMs(
                        sliceStartMs = sliceStartMs,
                        baseDwellMs = dwellMs,
                        nowMs = loopNow,
                        currentDeadlineMs = until,
                        alreadyExtended = cprHoldExtended,
                        tracker = tracker,
                        cprHoldExtendMs = cprHoldExtendMs,
                        maxTotalDwellMs = maxTotalDwellMs,
                        isPriorityHex = isPriorityHex
                    )
                    if (extendedNow && !cprHoldExtended && nextDeadline > until) {
                        cprHoldExtended = true
                        until = nextDeadline
                        HwLogs.sdr.log(
                            "$deviceLabel: extending 1090 MHz slice by ${until - baseUntil} ms (up to ${until - sliceStartMs} ms total) to complete ADS-B CPR lock"
                        )
                    } else {
                        break
                    }
                }
                val n = sdr.read(streamBuf)
                if (n <= 0) {
                    if (++fails >= STALL_RESET_READS) {
                        if (isDeviceGone()) break
                        consecutiveStalls++
                        SensorHealthSupervisor.onUsbSdrStallRecovery(deviceName, consecutiveStalls)
                        sdr.resetBuffer()
                        fails = 0
                    }
                    continue
                }
                fails = 0
                SensorHealthSupervisor.onUsbSdrActivity(deviceName)
                ModeS.magnitudes(streamBuf, n / 2, mag, have)
                val total = have + n / 2
                if (total < 2 * ModeS.OVERLAP) {
                    have = total
                    continue
                }
                frames.clear()
                demod.scan(mag, total, frames, gain.quiet)
                val now = clock()
                val near = location?.invoke()
                for (f in frames) {
                    tracker.add(f, now, near?.first, near?.second)
                    decodedFrames++
                }
                System.arraycopy(mag, total - ModeS.OVERLAP, mag, 0, ModeS.OVERLAP)
                have = ModeS.OVERLAP
                if (cprHoldExtended && now >= baseUntil && !tracker.hasPendingHalfCprFrame(now = now, sinceMs = sliceStartMs, isPriorityHex = isPriorityHex)) {
                    break
                }
            }
            val pushNow = clock()
            tracker.prune(pushNow)
            val located = tracker.located(pushNow)
            val unlocated = tracker.unlocated(pushNow)
            PoliceAircraft.localUnlocatedFrames = tracker.unlocatedPlanes(pushNow)
                .associateBy { it.hex.lowercase(java.util.Locale.US) }
            if (located.isNotEmpty() || unlocated.isNotEmpty()) {
                onAircraft?.invoke(located, unlocated)
            }
            if (decodedFrames > 0 || logAll) {
                val actualMs = (pushNow - sliceStartMs).coerceAtLeast(0L)
                val holdTag = if (cprHoldExtended) " [cpr-hold]" else ""
                HwLogs.sdr.log(
                    "$deviceLabel: ADS-B slice 1090 MHz (%d ms%s): %d frames, %d located, %d unlocated"
                        .format(java.util.Locale.US, actualMs, holdTag, decodedFrames, located.size, unlocated.size)
                )
            }
        } finally {
            if (!sdr.lost) {
                runCatching {
                    if (sdr.sampleRate != sweepSampleRate) {
                        sdr.setSampleRate(sweepSampleRate)
                    }
                    sdr.setGain(sweepGainTenths)
                    sdr.resetBuffer()
                }
            }
        }
        return decodedFrames
    }
}
