package org.tucsoncommunity.kokoho.capture

import org.tucsoncommunity.kokoho.sdr.AdsbGain
import org.tucsoncommunity.kokoho.sdr.P25Hunt
import org.tucsoncommunity.kokoho.sdr.SdrDevice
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
}
