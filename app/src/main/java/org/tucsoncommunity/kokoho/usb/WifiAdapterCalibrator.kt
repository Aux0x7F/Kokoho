package org.tucsoncommunity.kokoho.usb

import android.content.Context
import androidx.core.content.edit
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Live C1 External-vs-Internal Wi-Fi Sensitivity Self-Calibrator.
 *
 * Continuously pairs co-observed ambient BSSIDs heard by BOTH the phone's onboard internal Wi-Fi
 * radio and an attached USB Wi-Fi monitor adapter within [PAIR_WINDOW_MS] (`4s`) on the same band
 * (`2.4 GHz` or `5 GHz`), filtering out noise-floor/saturation edges (`-85..-35 dBm`), and maintains
 * a recency-weighted median gain offset (`delta = rssi_usb - rssi_internal`) per USB adapter
 * (`VID:PID`) and frequency band.
 *
 * Also tracks the exact radio that produced the most recent sample for each MAC so internal Wi-Fi
 * observations are never mis-tagged as `USB_WIFI`.
 */
object WifiAdapterCalibrator {
    const val DEFAULT_FALLBACK_GAIN_DB = 10.0
    const val PAIR_WINDOW_MS = 4_000L
    const val CALIBRATION_TTL_MS = 10 * 60_000L
    const val MIN_LINEAR_RSSI_DBM = -85
    const val MAX_LINEAR_RSSI_DBM = -35
    const val MIN_OFFSET_DB = -15.0
    const val MAX_OFFSET_DB = 25.0
    private const val MAX_PAIRS_PER_BAND = 100
    private const val MAX_RECENT_MACS = 4_096
    private const val PREF_PREFIX = "usb_wifi_cal_v1_"

    enum class Band(val key: String, val label: String) {
        GHZ_24("24", "2.4G"),
        GHZ_5("5", "5G");

        companion object {
            fun fromFreqMhz(freqMhz: Int?): Band =
                if (freqMhz != null && freqMhz >= 4900) GHZ_5 else GHZ_24
        }
    }

    enum class RadioSource {
        INTERNAL_WIFI,
        USB_WIFI,
        BLE
    }

    data class RecentObs(
        val rssiDbm: Int,
        val band: Band,
        val tsMs: Long
    )

    data class CalibrationPair(
        val deltaDb: Double,
        val tsMs: Long
    )

    data class CalibrationSnapshot(
        val adapterKey: String,
        val offset24Db: Double,
        val offset5Db: Double,
        val pairs24: Int,
        val pairs5: Int,
        val isCalibrated24: Boolean,
        val isCalibrated5: Boolean
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeAdapterKey: String = "default"

    private val recentInternal = ConcurrentHashMap<String, RecentObs>()
    private val recentUsb = ConcurrentHashMap<String, RecentObs>()
    private val latestSourceByMac = ConcurrentHashMap<String, Pair<RadioSource, Long>>()
    private val pairsByBucket = ConcurrentHashMap<String, MutableList<CalibrationPair>>()
    private val persistedOffsetByBucket = ConcurrentHashMap<String, Double>()
    private val lastPersistAtMs = ConcurrentHashMap<String, Long>()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun setActiveUsbAdapter(vidPidKey: String?) {
        val clean = vidPidKey?.trim()?.takeIf { it.isNotEmpty() } ?: "default"
        activeAdapterKey = clean
    }

    fun recordInternalWifi(
        mac: String,
        freqMhz: Int?,
        rssiDbm: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (rssiDbm !in -120..-1) return
        val key = mac.trim().uppercase(Locale.US)
        if (key.isEmpty()) return
        val band = Band.fromFreqMhz(freqMhz)
        recentInternal[key] = RecentObs(rssiDbm, band, nowMs)
        latestSourceByMac[key] = RadioSource.INTERNAL_WIFI to nowMs
        if (recentInternal.size > MAX_RECENT_MACS) pruneMap(recentInternal, nowMs)
        recentUsb[key]?.let { usb ->
            if (usb.band == band && abs(nowMs - usb.tsMs) <= PAIR_WINDOW_MS) {
                tryRecordPair(band, usb.rssiDbm, rssiDbm, nowMs)
            }
        }
    }

    fun recordUsbWifi(
        mac: String,
        freqMhz: Int?,
        rssiDbm: Int,
        nowMs: Long = System.currentTimeMillis(),
        adapterKey: String = activeAdapterKey
    ) {
        if (rssiDbm !in -120..-1) return
        val key = mac.trim().uppercase(Locale.US)
        if (key.isEmpty()) return
        if (adapterKey.isNotBlank() && adapterKey != activeAdapterKey) {
            activeAdapterKey = adapterKey
        }
        val band = Band.fromFreqMhz(freqMhz)
        recentUsb[key] = RecentObs(rssiDbm, band, nowMs)
        latestSourceByMac[key] = RadioSource.USB_WIFI to nowMs
        if (recentUsb.size > MAX_RECENT_MACS) pruneMap(recentUsb, nowMs)
        recentInternal[key]?.let { internal ->
            if (internal.band == band && abs(nowMs - internal.tsMs) <= PAIR_WINDOW_MS) {
                tryRecordPair(band, rssiDbm, internal.rssiDbm, nowMs, adapterKey)
            }
        }
    }

    fun recordBle(mac: String, nowMs: Long = System.currentTimeMillis()) {
        val key = mac.trim().uppercase(Locale.US)
        if (key.isNotEmpty()) {
            latestSourceByMac[key] = RadioSource.BLE to nowMs
        }
    }

    /**
     * Returns the radio that produced the most recent observation for [mac] within [maxAgeMs],
     * or null if no recent sample has been recorded.
     */
    fun latestRadioSource(
        mac: String,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = HeardBy.WINDOW_MS
    ): RadioSource? {
        val entry = latestSourceByMac[mac.trim().uppercase(Locale.US)] ?: return null
        return if (abs(nowMs - entry.second) <= maxAgeMs) entry.first else null
    }

    /**
     * Returns the most recent direct `INTERNAL_WIFI` RSSI for [mac] if heard within [PAIR_WINDOW_MS],
     * allowing callers to prefer direct phone-internal RSSI whenever both radios hear a target concurrently.
     */
    fun recentInternalRssi(
        mac: String,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = PAIR_WINDOW_MS
    ): Int? {
        val obs = recentInternal[mac.trim().uppercase(Locale.US)] ?: return null
        return if (abs(nowMs - obs.tsMs) <= maxAgeMs) obs.rssiDbm else null
    }

    private fun tryRecordPair(
        band: Band,
        usbRssi: Int,
        internalRssi: Int,
        nowMs: Long,
        adapterKey: String = activeAdapterKey
    ) {
        if (internalRssi !in MIN_LINEAR_RSSI_DBM..MAX_LINEAR_RSSI_DBM) return
        if (usbRssi !in MIN_LINEAR_RSSI_DBM..MAX_LINEAR_RSSI_DBM) return
        val delta = (usbRssi - internalRssi).toDouble().coerceIn(MIN_OFFSET_DB, MAX_OFFSET_DB)
        val bucket = bucketKey(adapterKey, band)
        val list = pairsByBucket.getOrPut(bucket) { mutableListOf() }
        val count: Int
        synchronized(list) {
            list.removeAll { nowMs - it.tsMs > CALIBRATION_TTL_MS }
            list += CalibrationPair(delta, nowMs)
            while (list.size > MAX_PAIRS_PER_BAND) {
                list.removeAt(0)
            }
            count = list.size
        }
        if (count >= 10) {
            val prevPersist = lastPersistAtMs[bucket] ?: 0L
            if (nowMs - prevPersist >= 30_000L) {
                lastPersistAtMs[bucket] = nowMs
                val est = computeOffsetForBucket(bucket, nowMs).first
                persistedOffsetByBucket[bucket] = est
                appContext?.let { ctx ->
                    runCatching {
                        KokohoPrefsStore.settings(ctx).edit {
                            putFloat("$PREF_PREFIX$bucket", est.toFloat())
                        }
                    }
                }
            }
        }
    }

    /**
     * Returns the calibrated USB-minus-internal gain offset in dB for [freqMhz] (positive means USB
     * reports stronger/higher dBm than internal Wi-Fi, so we subtract this value to map USB readings
     * onto phone-equivalent internal Wi-Fi dBm).
     */
    fun currentUsbGainOffsetDb(
        freqMhz: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
        adapterKey: String = activeAdapterKey
    ): Double {
        val band = Band.fromFreqMhz(freqMhz)
        val bucket = bucketKey(adapterKey, band)
        val (est, n) = computeOffsetForBucket(bucket, nowMs)
        if (n >= 5) return est
        // Blend live pairs smoothly with persisted prior (or cold-start default) when 1..4 pairs exist.
        val prior = loadPriorOffset(bucket)
        return if (n > 0) {
            val w = n / 5.0
            (w * est + (1.0 - w) * prior).coerceIn(MIN_OFFSET_DB, MAX_OFFSET_DB)
        } else {
            prior
        }
    }

    /** Maps a raw USB Wi-Fi RSSI onto phone-equivalent calibrated internal Wi-Fi dBm. */
    fun normalizeUsbWifiRssi(
        rawUsbRssiDbm: Int,
        freqMhz: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
        adapterKey: String = activeAdapterKey
    ): Int {
        val offsetDb = currentUsbGainOffsetDb(freqMhz, nowMs, adapterKey)
        return (rawUsbRssiDbm - offsetDb).roundToInt().coerceIn(-108, -20)
    }

    fun snapshot(
        nowMs: Long = System.currentTimeMillis(),
        adapterKey: String = activeAdapterKey
    ): CalibrationSnapshot {
        val (o24, n24) = computeOffsetForBucket(bucketKey(adapterKey, Band.GHZ_24), nowMs)
        val (o5, n5) = computeOffsetForBucket(bucketKey(adapterKey, Band.GHZ_5), nowMs)
        return CalibrationSnapshot(
            adapterKey = adapterKey,
            offset24Db = if (n24 >= 5) o24 else currentUsbGainOffsetDb(2437, nowMs, adapterKey),
            offset5Db = if (n5 >= 5) o5 else currentUsbGainOffsetDb(5180, nowMs, adapterKey),
            pairs24 = n24,
            pairs5 = n5,
            isCalibrated24 = n24 >= 5,
            isCalibrated5 = n5 >= 5
        )
    }

    fun formatCalibrationSummary(nowMs: Long = System.currentTimeMillis()): String {
        val s = snapshot(nowMs)
        val p24 = if (s.isCalibrated24) {
            String.format(Locale.US, "%+.1f dB (2.4G, %d pairs)", s.offset24Db, s.pairs24)
        } else {
            String.format(Locale.US, "%+.1f dB prior (2.4G, %d pairs)", s.offset24Db, s.pairs24)
        }
        val p5 = if (s.isCalibrated5) {
            String.format(Locale.US, "%+.1f dB (5G, %d pairs)", s.offset5Db, s.pairs5)
        } else {
            String.format(Locale.US, "%+.1f dB prior (5G, %d pairs)", s.offset5Db, s.pairs5)
        }
        return "USB cal: $p24 · $p5"
    }

    fun resetForTest() {
        recentInternal.clear()
        recentUsb.clear()
        latestSourceByMac.clear()
        pairsByBucket.clear()
        persistedOffsetByBucket.clear()
        lastPersistAtMs.clear()
        activeAdapterKey = "default"
    }

    private fun bucketKey(adapterKey: String, band: Band): String =
        "${adapterKey.trim().ifEmpty { "default" }}_${band.key}"

    private fun loadPriorOffset(bucket: String): Double {
        persistedOffsetByBucket[bucket]?.let { return it }
        val loaded = appContext?.let { ctx ->
            runCatching {
                val prefs = KokohoPrefsStore.settings(ctx)
                val k = "$PREF_PREFIX$bucket"
                if (prefs.contains(k)) prefs.getFloat(k, DEFAULT_FALLBACK_GAIN_DB.toFloat()).toDouble() else null
            }.getOrNull()
        }
        val valDb = (loaded ?: DEFAULT_FALLBACK_GAIN_DB).coerceIn(MIN_OFFSET_DB, MAX_OFFSET_DB)
        persistedOffsetByBucket[bucket] = valDb
        return valDb
    }

    private fun computeOffsetForBucket(bucket: String, nowMs: Long): Pair<Double, Int> {
        val list = pairsByBucket[bucket] ?: return (DEFAULT_FALLBACK_GAIN_DB to 0)
        val weighted = ArrayList<Pair<Double, Int>>()
        val count: Int
        synchronized(list) {
            list.removeAll { nowMs - it.tsMs > CALIBRATION_TTL_MS }
            count = list.size
            for (p in list) {
                val w = if (nowMs - p.tsMs <= 60_000L) 2 else 1
                weighted += p.deltaDb to w
            }
        }
        if (weighted.isEmpty()) return (DEFAULT_FALLBACK_GAIN_DB to 0)
        weighted.sortBy { it.first }
        val totalW = weighted.sumOf { it.second }
        val halfW = (totalW + 1) / 2
        var acc = 0
        for ((v, w) in weighted) {
            acc += w
            if (acc >= halfW) {
                return (v.coerceIn(MIN_OFFSET_DB, MAX_OFFSET_DB) to count)
            }
        }
        return (weighted.last().first.coerceIn(MIN_OFFSET_DB, MAX_OFFSET_DB) to count)
    }

    private fun pruneMap(map: ConcurrentHashMap<String, RecentObs>, nowMs: Long) {
        map.entries.removeIf { abs(nowMs - it.value.tsMs) > 60_000L }
    }
}
