package org.tucsoncommunity.kokoho.posture

import android.content.Context
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Strictly volatile in-RAM 10-minute circular signal buffer (`MAX_ENTRIES = 2048`, zero disk writes).
 *
 * Powers:
 *  1. Silent 90-second `TIER_B` context flushes when `/v1/room/ingest` returns `"collect_investigative_context": true`.
 *  2. Contextual report attachments in `KokohoReportWizard`:
 *     - Opt-out (default checked): `TIER_A + TIER_B` (full keys, excluding own-vehicle TPMS) + `AMBIENT` Wi-Fi, BLE,
 *       and SDR RF peaks with privacy-by-construction masking (randomized MACs trusted; non-randomized ambient MACs
 *       masked to vendor OUI + per-report ephemeral NIC hash; obvious consumer/residential SSIDs redacted) + active
 *       sensor posture metadata.
 *     - When unchecked: `TIER_A + TIER_B` watchlist signals + sensor posture (`ambient_included = false`) only.
 */
object RecentSignalRingBuffer {

    const val MAX_ENTRIES = 2048
    const val WINDOW_MS = 10 * 60_000L
    const val AMBIENT_WITNESS_WINDOW_MS = 120_000L
    const val SILENT_HOTSPOT_FLUSH_WINDOW_MS = 90_000L
    const val MAX_WITNESS_SNAPSHOT_BYTES = 15_500

    data class Entry(
        val facetKey: String,
        val tier: KokohoSignatures.WatchlistTier,
        val modality: String,
        val signalDb: Double,
        val label: String? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        val timestampMs: Long,
        val freqMhz: Int? = null,
        val isHiddenSsid: Boolean = false,
        val isRandomMac: Boolean = false,
        val bleManufacturerId: Int? = null,
        val bleServiceUuid: String? = null
    )

    data class SensorPostureSnapshot(
        @SerializedName("active_adapters") val activeAdapters: List<String> = emptyList(),
        @SerializedName("internal_wifi_active") val internalWifiActive: Boolean = false,
        @SerializedName("usb_wifi_active") val usbWifiActive: Boolean = false,
        @SerializedName("ble_active") val bleActive: Boolean = false,
        @SerializedName("rtl_sdr_active") val rtlSdrActive: Boolean = false,
        @SerializedName("wifi_throttled") val wifiThrottled: Boolean = false,
        @SerializedName("gps_accuracy_m") val gpsAccuracyM: Double? = null,
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L
    )

    data class NearbySignalDto(
        @SerializedName("facet_key") val facetKey: String = "",
        @SerializedName("tier") val tier: String = "TIER_B",
        @SerializedName("modality") val modality: String = "",
        @SerializedName("signal_db") val signalDb: Double = 0.0,
        @SerializedName("label") val label: String? = null,
        @SerializedName("lat") val lat: Double? = null,
        @SerializedName("lon") val lon: Double? = null,
        @SerializedName("timestamp_ms") val timestampMs: Long = 0L
    )

    data class WitnessContextSignalDto(
        @SerializedName("key") val key: String,
        @SerializedName("tier") val tier: String,
        @SerializedName("mod") val modality: String,
        @SerializedName("db") val signalDb: Double,
        @SerializedName("obs_n") val obsCount: Int = 1,
        @SerializedName("lbl") val label: String? = null,
        @SerializedName("freq") val freqMhz: Int? = null,
        @SerializedName("hidden") val isHidden: Boolean? = null,
        @SerializedName("rand") val isRandomized: Boolean? = null,
        @SerializedName("mfg") val bleManufacturerId: Int? = null,
        @SerializedName("svc") val bleServiceUuid: String? = null,
        @SerializedName("age_s") val ageSec: Int = 0
    )

    private data class WitnessSensorContextEnvelope(
        @SerializedName("schema") val schema: String = "witness_sensor_context_v1",
        @SerializedName("captured_at_ms") val capturedAtMs: Long,
        @SerializedName("ambient_included") val ambientIncluded: Boolean,
        @SerializedName("ambient_opted_out") val ambientOptedOut: Boolean,
        @SerializedName("sensor_posture") val sensorPosture: SensorPostureSnapshot,
        @SerializedName("counts") val counts: Map<String, Int>,
        @SerializedName("signals") val signals: List<WitnessContextSignalDto>
    )

    private val lock = Any()
    private val ring = ArrayDeque<Entry>(MAX_ENTRIES)
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val secureRandom = SecureRandom()

    @Volatile
    private var latestSensorPosture = SensorPostureSnapshot()

    private val CONSUMER_ISP_REGEX = Regex(
        "^(my)?spectrumwifi|spectrumsetup|cox[-_ ]|xfinity|xfsetup|att[-_a-z0-9]{4,}|centurylink|quantumfiber|t-?mobile[-_ ]|verizon[-_ ]|fios[-_ ]|home-[a-f0-9]{4}|frontier[-_ ]|optimum[-_ ]|mediacom|sparklight|suddenlink|starlink|comcast",
        RegexOption.IGNORE_CASE
    )
    private val CONSUMER_ROUTER_REGEX = Regex(
        "^(netgear|linksys|tp-?link|orbi|eero|asus|googlewifi|nest[-_ ]?wifi|d-?link|belkin|arris|motorola[-_ ][a-f0-9]{4}|deco[-_ ]|veloce|amplifi|nighthawk|ubiquiti-home|mywifi)",
        RegexOption.IGNORE_CASE
    )
    private val CONSUMER_DEVICE_REGEX = Regex(
        "^(direct-[a-z0-9]{2}-|hp-print|canon[-_ ]|epson[-_ ]|brother[-_ ]|roku[-_ ]|vizio|lg_smart|samsung[-_ ]|ring[-_ ]|chromecast|firetv|sonos|ecobee|roomba|gopro|tesla)",
        RegexOption.IGNORE_CASE
    )
    private val PERSONAL_HOTSPOT_REGEX = Regex(
        "('s\\s*(iphone|ipad|galaxy|pixel|android|macbook|phone|wi-?fi|hotspot)|^(iphone|galaxy|pixel|androidap|oneplus)([\\s_-]|$))",
        RegexOption.IGNORE_CASE
    )
    private val MAC_COLON_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    fun updateSensorPosture(
        internalWifiActive: Boolean = latestSensorPosture.internalWifiActive,
        usbWifiActive: Boolean = latestSensorPosture.usbWifiActive,
        bleActive: Boolean = latestSensorPosture.bleActive,
        rtlSdrActive: Boolean = latestSensorPosture.rtlSdrActive,
        wifiThrottled: Boolean = latestSensorPosture.wifiThrottled,
        gpsAccuracyM: Double? = latestSensorPosture.gpsAccuracyM,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val active = ArrayList<String>(4)
        if (internalWifiActive) active += "INTERNAL_WIFI"
        if (usbWifiActive) active += "USB_WIFI"
        if (bleActive) active += "BLE"
        if (rtlSdrActive) active += "RTL_SDR"
        latestSensorPosture = SensorPostureSnapshot(
            activeAdapters = active,
            internalWifiActive = internalWifiActive,
            usbWifiActive = usbWifiActive,
            bleActive = bleActive,
            rtlSdrActive = rtlSdrActive,
            wifiThrottled = wifiThrottled,
            gpsAccuracyM = gpsAccuracyM?.takeIf { it.isFinite() && it >= 0.0 },
            updatedAtMs = nowMs
        )
    }

    fun currentSensorPosture(): SensorPostureSnapshot = latestSensorPosture

    private fun pruneLocked(nowMs: Long) {
        val cutoffMs = nowMs - WINDOW_MS
        while (ring.isNotEmpty() && ring.first().timestampMs < cutoffMs) {
            ring.removeFirst()
        }
        while (ring.size > MAX_ENTRIES) {
            ring.removeFirst()
        }
    }

    fun record(
        context: Context?,
        facetKey: String,
        tier: KokohoSignatures.WatchlistTier,
        modality: String,
        signalDb: Double,
        label: String? = null,
        lat: Double? = null,
        lon: Double? = null,
        timestampMs: Long = System.currentTimeMillis(),
        freqMhz: Int? = null,
        isHiddenSsid: Boolean = false,
        isRandomMac: Boolean = false,
        bleManufacturerId: Int? = null,
        bleServiceUuid: String? = null
    ) {
        val cleanKey = facetKey.trim()
        if (cleanKey.isEmpty()) return
        val canonicalTpms = KokohoSignatures.canonicalTpmsFacetKey(cleanKey)
        if (canonicalTpms != null && KokohoSignatures.isOwnVehicleTpms(context, canonicalTpms)) {
            return
        }
        val storedKey = canonicalTpms ?: cleanKey
        val entry = Entry(
            facetKey = storedKey,
            tier = tier,
            modality = modality.trim().ifEmpty { "UNKNOWN" },
            signalDb = signalDb,
            label = label?.trim()?.takeIf { it.isNotEmpty() },
            lat = lat?.takeIf { it.isFinite() },
            lon = lon?.takeIf { it.isFinite() },
            timestampMs = timestampMs,
            freqMhz = freqMhz?.takeIf { it > 0 },
            isHiddenSsid = isHiddenSsid,
            isRandomMac = isRandomMac,
            bleManufacturerId = bleManufacturerId,
            bleServiceUuid = bleServiceUuid?.trim()?.takeIf { it.isNotEmpty() }
        )
        synchronized(lock) {
            pruneLocked(timestampMs)
            val tail = ring.lastOrNull()
            if (tail != null && tail.facetKey == storedKey && abs(timestampMs - tail.timestampMs) < 150L) {
                ring.removeLast()
                ring.addLast(
                    if (signalDb >= tail.signalDb) entry else entry.copy(signalDb = tail.signalDb)
                )
                return
            }
            if (ring.size >= MAX_ENTRIES) {
                ring.removeFirst()
            }
            ring.addLast(entry)
        }
    }

    /**
     * Returns signals observed within `[nowMs - 10m, nowMs]`:
     *  - `includeAmbient = false` (default): `TIER_A` and `TIER_B` only (including non-own TPMS).
     *  - `includeAmbient = true`: `TIER_A`, `TIER_B`, and `AMBIENT`.
     */
    fun snapshotForReport(
        context: Context? = null,
        nowMs: Long = System.currentTimeMillis(),
        includeAmbient: Boolean = false
    ): List<Entry> = synchronized(lock) {
        pruneLocked(nowMs)
        val cutoffMs = nowMs - WINDOW_MS
        ring.filter { e ->
            e.timestampMs in cutoffMs..nowMs &&
                !KokohoSignatures.isOwnVehicleTpms(context, e.facetKey) &&
                (includeAmbient || e.tier != KokohoSignatures.WatchlistTier.AMBIENT)
        }
    }

    fun snapshotDtosForReport(
        context: Context? = null,
        nowMs: Long = System.currentTimeMillis(),
        includeAmbient: Boolean = false
    ): List<NearbySignalDto> {
        val raw = snapshotForReport(context = context, nowMs = nowMs, includeAmbient = includeAmbient)
        val byFacet = LinkedHashMap<String, Entry>()
        for (e in raw) {
            val prev = byFacet[e.facetKey]
            if (prev == null || e.signalDb >= prev.signalDb || e.timestampMs > prev.timestampMs) {
                byFacet[e.facetKey] = e
            }
        }
        return byFacet.values.map { e ->
            NearbySignalDto(
                facetKey = e.facetKey,
                tier = e.tier.name,
                modality = e.modality,
                signalDb = e.signalDb,
                label = e.label,
                lat = e.lat,
                lon = e.lon,
                timestampMs = e.timestampMs
            )
        }
    }

    /**
     * Returns `TIER_B` signals from the last [windowMs] (default 90 seconds) for silent hotspot corroboration.
     */
    fun snapshotRecentTierB(
        context: Context? = null,
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = SILENT_HOTSPOT_FLUSH_WINDOW_MS
    ): List<Entry> = synchronized(lock) {
        pruneLocked(nowMs)
        val cutoffMs = nowMs - windowMs
        ring.filter { e ->
            e.timestampMs in cutoffMs..nowMs &&
                e.tier == KokohoSignatures.WatchlistTier.TIER_B &&
                !KokohoSignatures.isOwnVehicleTpms(context, e.facetKey)
        }
    }

    /** Computes `X` in `1..10` minutes for `"Share all nearby signals from the last X min"`. */
    fun observedSpanMinutes(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        pruneLocked(nowMs)
        val oldest = ring.firstOrNull() ?: return 10
        val spanMs = (nowMs - oldest.timestampMs).coerceAtLeast(60_000L)
        ceil(spanMs / 60_000.0).toInt().coerceIn(1, 10)
    }

    /** Returns true if a colon-separated MAC has the IEEE locally-administered bit (0x02) set. */
    fun isLocallyAdministeredMac(rawMac: String): Boolean {
        val clean = rawMac.trim().uppercase(Locale.US)
        if (!MAC_COLON_REGEX.matches(clean)) return false
        val firstOctet = clean.substring(0, 2).toIntOrNull(16) ?: return false
        return (firstOctet and 0x02) != 0
    }

    /**
     * Privacy-by-construction key transform for `AMBIENT` signals:
     *  - Randomized (locally-administered or OS-reported random BLE) MACs are trusted as-is (`rand:<MAC>`).
     *  - Non-randomized globally-administered MACs are masked strictly to vendor/OUI resolution plus a
     *    per-report ephemeral random-salt 4-hex suffix (`oui:AA:BB:CC#<4-hex>`) that is unlinkable across reports.
     *  - Non-MAC ambient keys (such as SDR RF channels `rf:inv:<freq>`) are preserved as-is.
     */
    internal fun maskAmbientFacetKey(
        facetKey: String,
        isRandomMacHint: Boolean,
        perReportSalt: ByteArray
    ): Pair<String, Boolean> {
        val clean = facetKey.trim()
        val mac = when {
            clean.startsWith("hw:mac:", ignoreCase = true) -> clean.substring(7).trim().uppercase(Locale.US)
            clean.startsWith("ble:mac:", ignoreCase = true) -> clean.substring(8).trim().uppercase(Locale.US)
            clean.startsWith("mac:", ignoreCase = true) -> clean.substring(4).trim().uppercase(Locale.US)
            MAC_COLON_REGEX.matches(clean) -> clean.uppercase(Locale.US)
            else -> return clean to false
        }
        if (!MAC_COLON_REGEX.matches(mac)) return clean to false
        if (isRandomMacHint || isLocallyAdministeredMac(mac)) {
            return "rand:$mac" to true
        }
        val oui = mac.substring(0, 8) // "AA:BB:CC"
        val nic = mac.substring(9)    // "DD:EE:FF"
        val md = MessageDigest.getInstance("SHA-256")
        md.update(perReportSalt)
        md.update(oui.toByteArray(Charsets.UTF_8))
        md.update(nic.toByteArray(Charsets.UTF_8))
        val digest = md.digest()
        val sfx = String.format(Locale.US, "%02x%02x", digest[0].toInt() and 0xFF, digest[1].toInt() and 0xFF)
        return "oui:$oui#$sfx" to false
    }

    /**
     * Redacts obvious consumer/residential/personal SSIDs on `AMBIENT` wireless observations into safe
     * category tags while preserving hidden flags and non-consumer/vehicle/fleet SSIDs.
     */
    fun redactAmbientLabel(rawLabel: String?, isHiddenSsid: Boolean): String? {
        if (isHiddenSsid) return "<hidden>"
        val s = rawLabel?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (PERSONAL_HOTSPOT_REGEX.containsMatchIn(s)) return "<personal_hotspot>"
        if (CONSUMER_ISP_REGEX.containsMatchIn(s)) return "<consumer_isp>"
        if (CONSUMER_ROUTER_REGEX.containsMatchIn(s)) return "<consumer_router>"
        if (CONSUMER_DEVICE_REGEX.containsMatchIn(s)) return "<consumer_device>"
        return s.take(48)
    }

    /**
     * Builds a bounded `witness_sensor_context_v1` JSON snapshot for SRK-sealed `packet_snapshot_json`.
     * Always includes `sensor_posture`, `TIER_A` + `TIER_B` watchlist hits (excluding own-vehicle TPMS),
     * and when [includeAmbient] is true (default opt-out checked), adds privacy-masked `AMBIENT` Wi-Fi,
     * BLE, and SDR RF observations from the last 120 seconds.
     */
    fun buildWitnessContextSnapshotJson(
        context: Context? = null,
        includeAmbient: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        maxBytes: Int = MAX_WITNESS_SNAPSHOT_BYTES,
        saltOverride: ByteArray? = null
    ): String {
        val salt = saltOverride ?: ByteArray(16).also { secureRandom.nextBytes(it) }
        val allInWindow = snapshotForReport(context = context, nowMs = nowMs, includeAmbient = true)
        val ambientCutoff = nowMs - AMBIENT_WITNESS_WINDOW_MS

        var wifiAmbientRaw = 0
        var bleAmbientRaw = 0
        var rfAmbientRaw = 0
        var watchlistRaw = 0
        for (e in allInWindow) {
            if (e.tier == KokohoSignatures.WatchlistTier.AMBIENT) {
                if (e.timestampMs >= ambientCutoff) {
                    val mUp = e.modality.uppercase(Locale.US)
                    when {
                        mUp.contains("WIFI") -> wifiAmbientRaw++
                        mUp.contains("BLE") -> bleAmbientRaw++
                        mUp.contains("RF") || mUp.contains("SDR") -> rfAmbientRaw++
                    }
                }
            } else {
                watchlistRaw++
            }
        }

        val aggregated = LinkedHashMap<String, Pair<Entry, Int>>()
        for (e in allInWindow) {
            val isAmb = e.tier == KokohoSignatures.WatchlistTier.AMBIENT
            if (isAmb && (!includeAmbient || e.timestampMs < ambientCutoff)) continue
            val prev = aggregated[e.facetKey]
            if (prev == null) {
                aggregated[e.facetKey] = e to 1
            } else {
                val best = if (e.signalDb >= prev.first.signalDb) {
                    e.copy(
                        label = e.label ?: prev.first.label,
                        freqMhz = e.freqMhz ?: prev.first.freqMhz,
                        isRandomMac = e.isRandomMac || prev.first.isRandomMac,
                        bleManufacturerId = e.bleManufacturerId ?: prev.first.bleManufacturerId,
                        bleServiceUuid = e.bleServiceUuid ?: prev.first.bleServiceUuid
                    )
                } else {
                    prev.first.copy(
                        timestampMs = maxOf(prev.first.timestampMs, e.timestampMs),
                        label = prev.first.label ?: e.label,
                        isRandomMac = prev.first.isRandomMac || e.isRandomMac
                    )
                }
                aggregated[e.facetKey] = best to (prev.second + 1)
            }
        }

        val sortedEntries = aggregated.values.sortedWith(
            compareBy<Pair<Entry, Int>>(
                {
                    when (it.first.tier) {
                        KokohoSignatures.WatchlistTier.TIER_A -> 0
                        KokohoSignatures.WatchlistTier.TIER_B -> 1
                        KokohoSignatures.WatchlistTier.AMBIENT -> 2
                    }
                },
                { -it.first.signalDb },
                { -it.first.timestampMs }
            )
        )

        val maskedSignals = ArrayList<WitnessContextSignalDto>(sortedEntries.size.coerceAtMost(96))
        for ((e, cnt) in sortedEntries) {
            val isAmb = e.tier == KokohoSignatures.WatchlistTier.AMBIENT
            val (outKey, isRand) = if (isAmb) {
                maskAmbientFacetKey(e.facetKey, e.isRandomMac, salt)
            } else {
                e.facetKey to false
            }
            val outLabel = if (isAmb) {
                redactAmbientLabel(e.label, e.isHiddenSsid)
            } else {
                e.label?.take(64)
            }
            val ageSec = ((nowMs - e.timestampMs).coerceAtLeast(0L) / 1000L).toInt()
            maskedSignals += WitnessContextSignalDto(
                key = outKey,
                tier = e.tier.name,
                modality = e.modality,
                signalDb = e.signalDb,
                obsCount = cnt,
                label = outLabel,
                freqMhz = e.freqMhz,
                isHidden = if (e.isHiddenSsid) true else null,
                isRandomized = if (isAmb && isRand) true else null,
                bleManufacturerId = e.bleManufacturerId,
                bleServiceUuid = e.bleServiceUuid?.take(36),
                ageSec = ageSec
            )
            if (maskedSignals.size >= 96) break
        }

        val counts = linkedMapOf(
            "watchlist_obs" to watchlistRaw,
            "wifi_ambient_obs" to wifiAmbientRaw,
            "ble_ambient_obs" to bleAmbientRaw,
            "rf_ambient_obs" to rfAmbientRaw,
            "emitted_signals" to maskedSignals.size
        )

        val posture = latestSensorPosture
        var takeN = maskedSignals.size
        while (true) {
            val slice = if (takeN == maskedSignals.size) maskedSignals else maskedSignals.subList(0, takeN)
            val adjCounts = counts.toMutableMap().apply { put("emitted_signals", slice.size) }
            val env = WitnessSensorContextEnvelope(
                capturedAtMs = nowMs,
                ambientIncluded = includeAmbient,
                ambientOptedOut = !includeAmbient,
                sensorPosture = posture,
                counts = adjCounts,
                signals = slice
            )
            val json = gson.toJson(env)
            if (json.toByteArray(Charsets.UTF_8).size <= maxBytes || takeN == 0) {
                return json
            }
            takeN = if (takeN > 12) (takeN * 3) / 4 else takeN - 1
        }
    }

    fun size(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        pruneLocked(nowMs)
        ring.size
    }

    fun clear() = synchronized(lock) {
        ring.clear()
        latestSensorPosture = SensorPostureSnapshot()
    }
}
