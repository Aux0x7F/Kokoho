package org.tucsoncommunity.kokoho.posture

import android.content.Context
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.MIGRATION_V1446_EPISTEMIC_REBUILD
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.PINPOINT_POINT_RADIUS_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.spatialHistory
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.triangulationCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.coMovingState
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.seenRemoteIdDroneMacs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.lastHeardByLocalHardwareAtMs
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.priorPeakRssiByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.firstObsCoordsByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.settledGraphCoordsByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peakCpaByUuid
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.graphToPostureUuidMap
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.latestSnapshot
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.bearingDeg
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.buildFallbackDerivedCard
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.mergeOrFindExistingWitnessTarget

/**
 * Historical epistemic rebuild migration replaying local telemetry, legacy detections, and
 * witness reports through `KokohoGraphBridge`.
 */
object KokohoEpistemicMigrations {

    const val MIGRATION_V160_CACHE_RESET = "migration_v160_cache_reset_r1"

    fun ensureEpistemicRebuildMigrationIfDue(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val prefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(app)
        if (prefs.getBoolean(MIGRATION_V1446_EPISTEMIC_REBUILD, false)) return false
        runEpistemicRebuildMigration(app)
        return true
    }

    /**
     * One-time `1.6.0` local cache resync migration:
     * Clears pre-`1.6.0` cached detection rows (`entities`, `evidence_catalog`,
     * `location_sightings`, `emitter_relations`), resets Hub sync cursors & landed-air cache,
     * and lets the next `/v1/trends?since_ms=0` pull repopulate clean post-`reconsider-v3`
     * entities automatically. Strictly preserves seat enrollment/trust, whitelist, favorites,
     * mutes, aliases, false alerts, user reports, stationary clutter, capture shots, settings,
     * and locale.
     */
    @Synchronized
    fun ensureV160CacheResyncIfDue(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val prefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(app)
        if (prefs.getBoolean(MIGRATION_V160_CACHE_RESET, false)) return false
        runV160CacheResyncMigration(app)
        prefs.edit().putBoolean(MIGRATION_V160_CACHE_RESET, true).apply()
        return true
    }

    @Synchronized
    fun runV160CacheResyncMigration(context: Context) {
        val app = context.applicationContext ?: context
        KokohoEntityLedger.clearAll(app, synchronous = true)
        KokohoSightingsStore.clearAll(app, synchronous = true)
        KokohoDatabaseV2.clearSyncCursorsForCacheReset(app)
        org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.clearCacheFile(app, "kokoho_landed_air")
        localThreatCache.clear()
        seenRemoteIdDroneMacs.clear()
        spatialHistory.clear()
        triangulationCache.clear()
        coMovingState.clear()
        lastHeardByLocalHardwareAtMs.clear()
        priorPeakRssiByUuid.clear()
        firstObsCoordsByUuid.clear()
        settledGraphCoordsByUuid.clear()
        peakCpaByUuid.clear()
        KokohoGraphBridge.reset()
        graphToPostureUuidMap.clear()
        PostureAlertSubscriber.reset()
        latestSnapshot = null
    }

    /**
     * One-time epistemic rebuild migration (`v1446` / `1.4.0-next.10`):
     *  1. Purges poisoned `witnessVerified` ambient TPMS clamps while preserving auth, seat trust, locale,
     *     own-vehicle TPMS exclusions, and witness reports/photos.
     *  2. Deletes stale `files/crash_log.txt` if its content predates `1.4.0-next.9`.
     *  3. Clears stale rows in `ledger.db` & `sightings.db` and chronologically replays local
     *     `files/field_telemetry/field_telemetry_*.jsonl` + `databases/kokoho.db` (`detections` + `known_devices`)
     *     + local witness reports through a scoped `KokohoGraphBridge.Session`, populating clean entities,
     *     `evidence_catalog`, `location_sightings`, and `emitter_relations`.
     */
    @Synchronized
    fun runEpistemicRebuildMigration(context: Context) {
        val app = context.applicationContext ?: context
        KokohoSignatures.ensureLoaded(app)

        // 1. Purge poisoned witnessVerified ambient TPMS clamps
        KokohoSignatures.purgePoisonedWitnessTpmsClamps(app)

        // 2. Delete stale crash_log.txt if it predates 1.4.0-next.9 (1445)
        runCatching {
            val crashFile = org.tucsoncommunity.kokoho.util.CrashLog.file(app)
            if (crashFile.exists()) {
                val head = crashFile.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(8192)
                    val n = reader.read(buf)
                    if (n > 0) String(buf, 0, n) else ""
                }
                val isRecentNext9OrNewer = head.contains("1.4.0-next.9") ||
                    head.contains("1.4.0-next.10") ||
                    head.contains("(1445)") ||
                    head.contains("(1446)")
                if (!isRecentNext9OrNewer) {
                    org.tucsoncommunity.kokoho.util.CrashLog.clear(app)
                }
            }
        }

        // 3. Clear stale ledger.db, sightings.db, and volatile posture caches
        KokohoEntityLedger.clearAll(app, synchronous = true)
        KokohoSightingsStore.clearAll(app, synchronous = true)
        localThreatCache.clear()
        seenRemoteIdDroneMacs.clear()
        spatialHistory.clear()
        triangulationCache.clear()
        coMovingState.clear()
        lastHeardByLocalHardwareAtMs.clear()
        priorPeakRssiByUuid.clear()
        firstObsCoordsByUuid.clear()
        settledGraphCoordsByUuid.clear()
        peakCpaByUuid.clear()
        KokohoGraphBridge.reset()
        graphToPostureUuidMap.clear()
        PostureAlertSubscriber.reset()
        latestSnapshot = null

        val replayObs = ArrayList<KokohoGraphBridge.Observation>()
        data class FallbackRouterSeed(
            val groupKey: String,
            val agency: KokohoAgency,
            val ssid: String?,
            val label: String,
            val lat: Double,
            val lon: Double,
            val rssiDbm: Int,
            val lastSeenMs: Long
        )
        val fallbackRouters = LinkedHashMap<String, FallbackRouterSeed>()

        data class ReplayGpsFix(val tsMs: Long, val lat: Double, val lon: Double, val speedMps: Double?)
        val userFixes = ArrayList<ReplayGpsFix>(4096)
        val seenEvalDedup = HashSet<String>(8192)
        val seenDetMacs = HashSet<String>(1024)

        fun nearestFix(tsMs: Long): ReplayGpsFix? {
            if (userFixes.isEmpty()) return null
            var lo = 0
            var hi = userFixes.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = userFixes[mid].tsMs.compareTo(tsMs)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return userFixes[mid]
                }
            }
            var best: ReplayGpsFix? = null
            for (cand in intArrayOf((lo - 1).coerceAtLeast(0), lo.coerceIn(0, userFixes.size - 1))) {
                val f = userFixes[cand]
                if (best == null || abs(f.tsMs - tsMs) < abs(best.tsMs - tsMs)) {
                    best = f
                }
            }
            return best?.takeIf { abs(it.tsMs - tsMs) <= 30_000L }
        }

        // 3a. Replay files/field_telemetry/field_telemetry_*.jsonl (supporting both live FieldTelemetryLogger keys and test keys)
        val telemetryDir = java.io.File(app.filesDir, "field_telemetry")
        if (telemetryDir.isDirectory) {
            val jsonlFiles = telemetryDir.listFiles { f ->
                f.isFile && f.name.startsWith("field_telemetry_") && f.name.endsWith(".jsonl")
            }?.sortedBy { it.name }.orEmpty()
            for (jf in jsonlFiles) {
                runCatching {
                    jf.useLines(Charsets.UTF_8) { lines ->
                        for (line in lines) {
                            val trimmed = line.trim()
                            if (trimmed.isEmpty() || !trimmed.startsWith("{")) continue
                            val obj = runCatching { org.json.JSONObject(trimmed) }.getOrNull() ?: continue
                            val ev = obj.optString("type", "").ifEmpty { obj.optString("event", "") }
                            val tsMs = obj.optLong("ts_ms", 0L)
                            if (tsMs <= 0L) continue
                            val fixLat = when {
                                obj.has("user_lat") && !obj.isNull("user_lat") -> obj.optDouble("user_lat")
                                obj.has("obs_lat") && !obj.isNull("obs_lat") -> obj.optDouble("obs_lat")
                                obj.has("lat") && !obj.isNull("lat") -> obj.optDouble("lat")
                                else -> null
                            }
                            val fixLon = when {
                                obj.has("user_lon") && !obj.isNull("user_lon") -> obj.optDouble("user_lon")
                                obj.has("obs_lon") && !obj.isNull("obs_lon") -> obj.optDouble("obs_lon")
                                obj.has("lon") && !obj.isNull("lon") -> obj.optDouble("lon")
                                else -> null
                            }
                            val fixSpeed = when {
                                obj.has("user_speed_mps") && !obj.isNull("user_speed_mps") -> obj.optDouble("user_speed_mps")
                                obj.has("obs_speed_mps") && !obj.isNull("obs_speed_mps") -> obj.optDouble("obs_speed_mps")
                                obj.has("speed_mps") && !obj.isNull("speed_mps") -> obj.optDouble("speed_mps")
                                else -> null
                            }
                            if (fixLat != null && fixLon != null && fixLat.isFinite() && fixLon.isFinite()) {
                                userFixes += ReplayGpsFix(tsMs, fixLat, fixLon, fixSpeed)
                            }
                            if (ev == "RAW_RF_PEAK") {
                                val freqHz = obj.optLong("freq_hz", 0L)
                                val snrDb = obj.optInt("snr_db", 0)
                                val p25Nac = if (obj.has("p25_nac") && !obj.isNull("p25_nac")) obj.optInt("p25_nac") else null
                                if (freqHz <= 0L || KokohoSignatures.isDmAfbTrunkChannel(freqHz)) continue
                                if (abs(freqHz - 171_250_000L) <= 12_500L && p25Nac == null) continue
                                val nacHex = p25Nac?.let { "%03X".format(Locale.US, it) }
                                val sig = KokohoSignatures.matchFrequency(freqHz, nacHex = nacHex, snrDb = snrDb)
                                    ?: KokohoSignatures.matchPublicSafetyMobileUplink(freqHz, snrDb, enabledAgencies = KokohoAgency.entries.toSet())
                                    ?: KokohoSignatures.matchCloseRangeFederalBand(freqHz, snrDb, enabledAgencies = KokohoAgency.entries.toSet(), nacHex = nacHex)
                                    ?: continue
                                if (!sig.isAlertableDirectOrMobile) continue
                                val resolvedNac = nacHex ?: "ANY"
                                replayObs += KokohoGraphBridge.Observation(
                                    timestampMs = tsMs,
                                    emitterKey = "rf:chan:$freqHz:$resolvedNac",
                                    emitterKind = KokohoGraphBridge.EmitterKind.PORTABLE_RADIO,
                                    lat = fixLat,
                                    lon = fixLon,
                                    rssiDbm = snrDb,
                                    observerLat = fixLat,
                                    observerLon = fixLon,
                                    observerSpeedMps = fixSpeed,
                                    labelHint = sig.alpha,
                                    claimedWho = sig.agencyEnum.takeIf {
                                        it != KokohoAgency.DHS_INTEROP && it != KokohoAgency.SUSPICIOUS && it != KokohoAgency.UNKNOWN
                                    }?.id,
                                    rfRole = sig.role,
                                    rfRepeatFlag = obj.optBoolean("repeat", false),
                                    rfP25Verified = p25Nac != null,
                                    adapterSource = "SDR_SWEEP"
                                )
                            } else if (ev == "EVAL_PASS") {
                                val rawArr = obj.optJSONArray("raw_observations") ?: continue
                                for (i in 0 until rawArr.length()) {
                                    val ro = rawArr.optJSONObject(i) ?: continue
                                    val facet = ro.optString("facet", "").trim()
                                    val mod = ro.optString("modality", "").trim()
                                    if (facet.isEmpty()) continue
                                    if (facet.startsWith("rf:", true)) {
                                        val hz = facet.substringAfter("rf:chan:", "").substringBefore(':').toLongOrNull()
                                            ?: facet.substringAfter("rf:inv:", "").substringBefore(':').toLongOrNull()
                                            ?: facet.substringAfter("rf:freq:", "").substringBefore(':').toLongOrNull()
                                        if (hz != null && (KokohoSignatures.isDmAfbTrunkChannel(hz) || abs(hz - 171_250_000L) <= 12_500L)) continue
                                    }
                                    if (KokohoSignatures.isOwnVehicleTpms(app, facet)) continue
                                    val rLat = if (ro.has("lat") && !ro.isNull("lat")) ro.optDouble("lat") else fixLat
                                    val rLon = if (ro.has("lon") && !ro.isNull("lon")) ro.optDouble("lon") else fixLon
                                    val sigDb = when {
                                        ro.has("signal_db") && !ro.isNull("signal_db") -> ro.optDouble("signal_db", -85.0).roundToInt()
                                        ro.has("sig_db") && !ro.isNull("sig_db") -> ro.optDouble("sig_db", -85.0).roundToInt()
                                        else -> -85
                                    }
                                    val sightings = ro.optInt("sightings", 1)
                                    val dedupKey = "$facet|$sightings|$sigDb|${tsMs / 10_000L}"
                                    if (!seenEvalDedup.add(dedupKey)) continue
                                    val ssid = ro.optString("ssid", "").takeIf { it.isNotBlank() }
                                    val label = ro.optString("label", "").takeIf { it.isNotBlank() }
                                    val agCode = ro.optString("agency", "").takeIf {
                                        it.isNotBlank() && !it.equals("SUSPICIOUS", true) && !it.equals("UNKNOWN", true) && !it.equals("DHS_INTEROP", true)
                                    }
                                    val adapter = ro.optString("adapter_source", "INTERNAL_WIFI")
                                    val uptime = if (ro.has("uptime_ms") && !ro.isNull("uptime_ms")) ro.optLong("uptime_ms") else null
                                    val roTs = ro.optLong("obs_ts_ms", tsMs).takeIf { it > 0L } ?: tsMs
                                    val isPassiveInfra = mod.equals("WIFI_PASSIVE_INFRA", true)
                                    val kind = when {
                                        facet.startsWith("uas:mac:", true) -> KokohoGraphBridge.EmitterKind.UAS_BEACON
                                        facet.startsWith("adsb:icao:", true) -> KokohoGraphBridge.EmitterKind.AIRCRAFT_TRANSPONDER
                                        facet.startsWith("hw:kit:bwc:", true) -> KokohoGraphBridge.EmitterKind.BODYCAM
                                        facet.startsWith("hw:kit:radio:", true) || facet.startsWith("rf:", true) -> KokohoGraphBridge.EmitterKind.PORTABLE_RADIO
                                        facet.startsWith("hw:kit:tpms:", true) || facet.startsWith("tpms:", true) || mod.contains("TPMS", true) -> KokohoGraphBridge.EmitterKind.TPMS_SENSOR
                                        facet.startsWith("hw:kit:", true) -> KokohoGraphBridge.EmitterKind.BLE_BEACON
                                        isPassiveInfra -> KokohoGraphBridge.EmitterKind.WIFI_AP
                                        else -> KokohoGraphBridge.EmitterKind.FLEET_ROUTER
                                    }
                                    val emitterKey = if (facet.startsWith("hw:kit:", true) && !facet.startsWith("hw:kit:tpms:", true)) {
                                        val strippedKit = facet.substring(7).substringAfter(':', "")
                                        val normKitMac = KokohoSignatures.normalizeMac(strippedKit)
                                        if (normKitMac.length == 17 && normKitMac.count { it == ':' } == 5) "hw:mac:$normKitMac" else facet
                                    } else {
                                        facet
                                    }
                                    if (emitterKey.startsWith("hw:mac:", true)) {
                                        val mac = emitterKey.substring(7)
                                        if (!isPassiveInfra && KokohoSignatures.isIgnoredInfrastructureOrRetail(mac, ssid)) continue
                                        if (KokohoSignatures.isRetailStoreBleOrWifiName(ssid)) continue
                                        if (!isPassiveInfra && !mod.equals("WIFI_BLE_TIER_B", true) &&
                                            !KokohoSignatures.isFacilityCandidate(mac, ssid)
                                        ) {
                                            val grp = KokohoSignatures.routerRadioGroupKey(mac)
                                            val resolvedAg = agCode?.let { KokohoAgency.fromCode(it) }
                                                ?: KokohoSignatures.matchOuiOrSsid(mac, ssid, label, false)?.first
                                            if (resolvedAg != null && resolvedAg != KokohoAgency.SUSPICIOUS && resolvedAg != KokohoAgency.UNKNOWN && rLat != null && rLon != null) {
                                                fallbackRouters[grp] = FallbackRouterSeed(
                                                    groupKey = grp,
                                                    agency = resolvedAg,
                                                    ssid = ssid,
                                                    label = label ?: resolvedAg.friendlyLabel,
                                                    lat = rLat,
                                                    lon = rLon,
                                                    rssiDbm = sigDb,
                                                    lastSeenMs = roTs
                                                )
                                            }
                                        }
                                    }
                                    replayObs += KokohoGraphBridge.Observation(
                                        timestampMs = roTs,
                                        emitterKey = emitterKey,
                                        emitterKind = kind,
                                        lat = rLat,
                                        lon = rLon,
                                        rssiDbm = sigDb,
                                        observerLat = fixLat ?: rLat,
                                        observerLon = fixLon ?: rLon,
                                        ssid = ssid,
                                        labelHint = label,
                                        exactAgencyCode = agCode,
                                        isStationaryHint = isPassiveInfra,
                                        uptimeMs = uptime,
                                        observerSpeedMps = fixSpeed,
                                        adapterSource = adapter
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        userFixes.sortBy { it.tsMs }

        // 3b. Replay databases/kokoho.db (detections + known_devices) when present
        val roomDbFile = app.getDatabasePath("kokoho.db")
        if (roomDbFile.exists()) {
            runCatching {
                android.database.sqlite.SQLiteDatabase.openDatabase(
                    roomDbFile.absolutePath,
                    null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                ).use { db ->
                    val detCols = HashSet<String>()
                    runCatching {
                        db.rawQuery("PRAGMA table_info(detections)", null).use { pc ->
                            while (pc.moveToNext()) {
                                pc.getString(1)?.let { detCols += it.lowercase(Locale.US) }
                            }
                        }
                    }
                    val ssidExpr = when {
                        "devicename" in detCols && "ssid" in detCols -> "COALESCE(d.ssid, d.deviceName)"
                        "devicename" in detCols -> "d.deviceName"
                        "ssid" in detCols -> "d.ssid"
                        else -> "NULL"
                    }
                    val heardByExpr = if ("heardby" in detCols) "d.heardBy" else "NULL"
                    val detVendorExpr = if ("vendor" in detCols) "d.vendor" else "NULL"
                    runCatching {
                        db.rawQuery(
                            """
                            SELECT d.mac, d.timestamp, d.rssi, d.source, d.latitude, d.longitude, $ssidExpr,
                                   k.name, COALESCE(k.vendor, $detVendorExpr), k.deviceType, $heardByExpr
                            FROM detections d
                            LEFT JOIN known_devices k ON d.mac = k.mac
                            ORDER BY d.timestamp ASC
                            """.trimIndent(),
                            null
                        ).use { c ->
                            while (c.moveToNext()) {
                                val rawMac = c.getString(0) ?: continue
                                val ts = c.getLong(1)
                                if (ts <= 0L) continue
                                val rssi = c.getInt(2)
                                val src = c.getString(3) ?: "WIFI"
                                val fix = nearestFix(ts)
                                val lat = (if (c.isNull(4)) null else c.getDouble(4)) ?: fix?.lat
                                val lon = (if (c.isNull(5)) null else c.getDouble(5)) ?: fix?.lon
                                val ssid = (if (c.isNull(6)) null else c.getString(6)?.takeIf { it.isNotBlank() })
                                    ?: (if (c.isNull(7)) null else c.getString(7)?.takeIf { it.isNotBlank() })
                                val vendor = if (c.isNull(8)) null else c.getString(8)?.takeIf { it.isNotBlank() }
                                val devType = if (c.isNull(9)) null else c.getString(9)?.takeIf { it.isNotBlank() }
                                val heardBy = if (c.isNull(10)) null else c.getString(10)
                                val normMac = KokohoSignatures.normalizeMac(rawMac)
                                if (normMac.length != 17) continue
                                seenDetMacs += normMac
                                if (KokohoSignatures.isRetailStoreBleOrWifiName(ssid)) continue
                                val isFacilityAp = KokohoSignatures.isFacilityCandidate(normMac, ssid)
                                if (!isFacilityAp && KokohoSignatures.isIgnoredInfrastructureOrRetail(normMac, ssid)) continue
                                val isDrone = KokohoSignatures.isTacticalOrRemoteIdDrone(normMac, ssid, vendor, false)
                                val isKit = !isDrone && KokohoSignatures.isCompanionKitDevice(normMac, ssid, vendor)
                                val ouiMatch = KokohoSignatures.matchOui(normMac, ssid)
                                val ssidMatch = KokohoSignatures.matchOuiOrSsid(normMac, ssid, vendor, false)
                                if (!isDrone && !isKit && !isFacilityAp && ouiMatch == null && ssidMatch == null) continue
                                val canonMac = KokohoSignatures.canonicalHardwareOuiMac(normMac)
                                val isGeneric = KokohoSignatures.isGenericUnmarkedFleetRouter(normMac, ssid)
                                val exactAg = when {
                                    ssidMatch != null && !isGeneric -> ssidMatch.first.takeIf { it != KokohoAgency.SUSPICIOUS && it != KokohoAgency.UNKNOWN && it != KokohoAgency.DHS_INTEROP }?.id
                                    ouiMatch != null && !isGeneric -> ouiMatch.agencyEnum.takeIf { it != KokohoAgency.SUSPICIOUS && it != KokohoAgency.UNKNOWN && it != KokohoAgency.DHS_INTEROP }?.id
                                    else -> null
                                }
                                if (!isDrone && !isKit && !isFacilityAp && exactAg != null && lat != null && lon != null) {
                                    val agEnum = KokohoAgency.fromCode(exactAg) ?: KokohoAgency.SUSPICIOUS
                                    val grp = KokohoSignatures.routerRadioGroupKey(normMac)
                                    fallbackRouters[grp] = FallbackRouterSeed(
                                        groupKey = grp,
                                        agency = agEnum,
                                        ssid = ssid,
                                        label = ouiMatch?.label ?: ssidMatch?.second ?: agEnum.friendlyLabel,
                                        lat = lat,
                                        lon = lon,
                                        rssiDbm = rssi,
                                        lastSeenMs = ts
                                    )
                                }
                                val adapterSrc = when {
                                    heardBy?.contains("USB", ignoreCase = true) == true -> "USB_WIFI"
                                    src.equals("BLE", ignoreCase = true) -> "BLE"
                                    else -> "INTERNAL_WIFI"
                                }
                                replayObs += KokohoGraphBridge.Observation(
                                    timestampMs = ts,
                                    emitterKey = if (isDrone) "uas:mac:$normMac" else if (isKit) normMac else "hw:mac:$canonMac",
                                    emitterKind = when {
                                        isDrone -> KokohoGraphBridge.EmitterKind.UAS_BEACON
                                        isKit -> KokohoGraphBridge.EmitterKind.BLE_BEACON
                                        isFacilityAp -> KokohoGraphBridge.EmitterKind.WIFI_AP
                                        else -> KokohoGraphBridge.EmitterKind.FLEET_ROUTER
                                    },
                                    lat = lat,
                                    lon = lon,
                                    rssiDbm = rssi,
                                    observerLat = fix?.lat ?: lat,
                                    observerLon = fix?.lon ?: lon,
                                    observerSpeedMps = fix?.speedMps,
                                    ssid = ssid,
                                    labelHint = vendor ?: ouiMatch?.label ?: ssidMatch?.second,
                                    exactAgencyCode = exactAg,
                                    deviceTypeHint = devType,
                                    adapterSource = adapterSrc
                                )
                            }
                        }
                    }
                    // Also replay weak BLE/Wi-Fi companion kits recorded in known_devices (whose RSSI was below legacy detection thresholds)
                    runCatching {
                        db.rawQuery(
                            "SELECT mac, firstSeen, lastSeen, name, vendor, deviceType FROM known_devices ORDER BY lastSeen ASC",
                            null
                        ).use { kc ->
                            while (kc.moveToNext()) {
                                val rawMac = kc.getString(0) ?: continue
                                val normMac = KokohoSignatures.normalizeMac(rawMac)
                                if (normMac.length != 17 || normMac in seenDetMacs) continue
                                val firstSeen = kc.getLong(1)
                                val lastSeen = kc.getLong(2)
                                val name = if (kc.isNull(3)) null else kc.getString(3)?.takeIf { it.isNotBlank() }
                                val vendor = if (kc.isNull(4)) null else kc.getString(4)?.takeIf { it.isNotBlank() }
                                val devType = if (kc.isNull(5)) null else kc.getString(5)?.takeIf { it.isNotBlank() }
                                // Include retail store indicators too so AttentionWindow sees retail Zebra clusters cleanly!
                                val isRetailIndicator = KokohoSignatures.isRetailStoreBleOrWifiName(name) || normMac.startsWith("88:BC:AC:")
                                val isKit = KokohoSignatures.isCompanionKitDevice(normMac, name, vendor)
                                if (!isKit && !isRetailIndicator) continue
                                for (ts in listOf(firstSeen, lastSeen).distinct().filter { it > 0L }) {
                                    val fix = nearestFix(ts) ?: continue
                                    replayObs += KokohoGraphBridge.Observation(
                                        timestampMs = ts,
                                        emitterKey = normMac,
                                        emitterKind = KokohoGraphBridge.EmitterKind.BLE_BEACON,
                                        lat = fix.lat,
                                        lon = fix.lon,
                                        rssiDbm = -94,
                                        observerLat = fix.lat,
                                        observerLon = fix.lon,
                                        observerSpeedMps = fix.speedMps,
                                        ssid = name,
                                        labelHint = vendor,
                                        deviceTypeHint = devType,
                                        adapterSource = "BLE"
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3c. Replay local witness reports
        val witnessReports = KokohoSignatures.getAllWitnessReports(app)
        for (wr in witnessReports) {
            val wrTs = wr.updatedAtMs.coerceAtLeast(1L)
            val canonW = KokohoSignatures.canonicalWitnessFacetKey(wr.entityUuid ?: wr.targetKey)
            if (wr.reportKind.equals("FALSE_POSITIVE", ignoreCase = true)) {
                replayObs += KokohoGraphBridge.Observation(
                    timestampMs = wrTs,
                    emitterKey = canonW,
                    emitterKind = KokohoGraphBridge.EmitterKind.WITNESS_REPORT,
                    lat = wr.lat,
                    lon = wr.lon,
                    isFalsePositive = true
                )
            } else if (wr.isSighting) {
                val exactAg = KokohoAgency.fromCode(wr.agencyCode)?.takeIf {
                    it != KokohoAgency.UNKNOWN && it != KokohoAgency.SUSPICIOUS
                }?.id
                val makeModel = listOf(wr.vehicleMake.trim(), wr.vehicleModel.trim())
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                    .takeIf { it.isNotEmpty() }
                if (wr.plateNumber.isNotBlank()) {
                    val plateSpec = if (wr.plateState.isNotBlank()) {
                        "${wr.plateState.trim().uppercase(Locale.US)} ${wr.plateNumber.trim().uppercase(Locale.US)}"
                    } else {
                        wr.plateNumber.trim().uppercase(Locale.US)
                    }
                    replayObs += KokohoGraphBridge.Observation(
                        timestampMs = wrTs,
                        emitterKey = "plate:$plateSpec",
                        emitterKind = KokohoGraphBridge.EmitterKind.LICENSE_PLATE,
                        lat = wr.lat,
                        lon = wr.lon,
                        exactAgencyCode = exactAg,
                        makeModel = makeModel,
                        identifier = plateSpec,
                        isValidatorConfirmed = wr.status.equals("APPROVED", ignoreCase = true)
                    )
                } else {
                    val wrIsAir = KokohoEntityLedger.isAircraftWitnessRecord(wr)
                    replayObs += KokohoGraphBridge.Observation(
                        timestampMs = wrTs,
                        emitterKey = canonW,
                        emitterKind = KokohoGraphBridge.EmitterKind.WITNESS_REPORT,
                        lat = wr.lat,
                        lon = wr.lon,
                        claimedWhat = if (wrIsAir) "AIRCRAFT" else wr.subjectKind.ifBlank { "VEHICLE" },
                        exactAgencyCode = exactAg,
                        exactUnitId = wr.vehicleNumber.takeIf { it.isNotBlank() },
                        makeModel = makeModel,
                        identifier = wr.vehicleNumber.ifBlank { wr.badgeNumber }.takeIf { it.isNotBlank() },
                        isValidatorConfirmed = true
                    )
                }
            }
        }

        val sortedObs = replayObs.sortedBy { it.timestampMs }
        val maxReplayTs = sortedObs.lastOrNull()?.timestampMs ?: System.currentTimeMillis()
        val bakedSightingsAcc = ArrayList<KokohoGraphBridge.LocationSightingRecord>()
        val bakedRelationsAcc = ArrayList<KokohoGraphBridge.RelationEdgeRecord>()
        val sealedEncountersAcc = ArrayList<KokohoGraphBridge.EncounterRecord>()
        val disconfirmedUuidsAcc = HashSet<String>()
        val rebuiltMap = LinkedHashMap<String, EvaluatedThreat>()

        if (sortedObs.isNotEmpty()) {
            KokohoGraphBridge.newSession().use { session ->
                var idx = 0
                while (idx < sortedObs.size) {
                    val chunkStartEpoch = sortedObs[idx].timestampMs / 10_000L
                    val chunk = ArrayList<KokohoGraphBridge.Observation>()
                    var chunkMaxTs = sortedObs[idx].timestampMs
                    while (idx < sortedObs.size && (sortedObs[idx].timestampMs / 10_000L) == chunkStartEpoch) {
                        val item = sortedObs[idx]
                        chunk += item
                        if (item.timestampMs > chunkMaxTs) chunkMaxTs = item.timestampMs
                        idx++
                    }
                    val d1 = session.ingestBatch(chunk, chunkMaxTs)
                    val d2 = session.tick(chunkMaxTs)
                    bakedSightingsAcc.addAll(d1.bakedSightings)
                    bakedSightingsAcc.addAll(d2.bakedSightings)
                    bakedRelationsAcc.addAll(d1.bakedRelations)
                    bakedRelationsAcc.addAll(d2.bakedRelations)
                    sealedEncountersAcc.addAll(d1.sealedEncounters)
                    sealedEncountersAcc.addAll(d2.sealedEncounters)
                    disconfirmedUuidsAcc.addAll(d1.disconfirmedEntityUuids)
                    disconfirmedUuidsAcc.addAll(d2.disconfirmedEntityUuids)
                }

                // Hydrate sealed historical encounters from across the entire chronological replay first
                for (se in sealedEncountersAcc) {
                    if (se.entityUuid in disconfirmedUuidsAcc) continue
                    val lastPt = se.simplifiedPolyline.lastOrNull { it.size >= 2 } ?: continue
                    val seLat = lastPt[0]
                    val seLon = lastPt[1]
                    if (!seLat.isFinite() || !seLon.isFinite()) continue
                    val rawKeys = se.derivedCard.constituentEmitterKeys
                    val isDrone = se.whatCode.equals("DRONE", true) || rawKeys.any { it.startsWith("uas:", true) }
                    val isAir = KokohoEntityLedger.isAircraftRow(false, se.whatCode, se.derivedCard.subjectKindHint, isDrone, rawKeys)
                    if (isAir) continue
                    val ag = KokohoAgency.fromCode(se.agencyCode) ?: KokohoAgency.SUSPICIOUS
                    if (ag == KokohoAgency.UNKNOWN) continue
                    val badges = rawKeys.map { rk ->
                        val normKey = KokohoSightingsStore.canonicalFacetOrNodeKey(rk)
                        val desc = se.derivedCard.evidenceDescriptors.firstOrNull {
                            KokohoSightingsStore.canonicalFacetOrNodeKey(it.facetKey).equals(normKey, true)
                        } ?: KokohoSignatures.describeEvidenceOntologically(app, normKey, null, null)
                            .toEvidenceDescriptor(weight = 0.80f, lastSeenMs = se.endedAtMs)
                        EvidenceBadge(
                            kind = desc.modality,
                            facetKey = normKey,
                            detail = "${desc.headline} (${desc.subtext})",
                            weight = desc.weight.toDouble(),
                            lastSeenMs = se.endedAtMs
                        )
                    }.distinctBy { it.facetKey }
                    val uncertM = se.uncertaintyRadiusM.roundToInt().coerceAtLeast(20)
                    val base = EvaluatedThreat(
                        uuid = se.entityUuid,
                        trackUuid = se.entityUuid,
                        agency = ag,
                        label = se.displayTitle.ifBlank { ag.friendlyLabel },
                        posture = PostureColor.YELLOW,
                        overallConfidence = 84,
                        classificationConfidence = 86,
                        spatialConfidence = 80,
                        estimatedDistanceM = uncertM,
                        uncertaintyRadiusM = uncertM,
                        bearingDeg = null,
                        closingVelocityMps = null,
                        recurrenceSummary = se.displayTitle.ifBlank { ag.friendlyLabel },
                        evidenceSources = badges,
                        updatedAtMs = se.endedAtMs,
                        lat = seLat,
                        lon = seLon,
                        isApproximatedPosition = true,
                        isPinpointed = uncertM <= PINPOINT_POINT_RADIUS_M,
                        isDrone = isDrone,
                        hardwareIdentifier = se.activePlate ?: se.derivedCard.derivedIdentifier
                            ?: rawKeys.firstOrNull { !it.startsWith("rf:", true) }
                            ?: rawKeys.firstOrNull(),
                        sightingCount = se.simplifiedPolyline.size.coerceAtLeast(1),
                        derivedCard = se.derivedCard.normalized(),
                        activePlate = se.activePlate,
                        priorPlates = se.priorPlates,
                        shouldPersistLedger = ag != KokohoAgency.SUSPICIOUS || badges.size >= 2,
                        whatCode = se.whatCode,
                        operationId = se.operationId
                    )
                    val fbCard = buildFallbackDerivedCard(app, base)
                    val enriched = base.copy(
                        derivedCard = base.derivedCard?.copy(
                            whatRef = base.derivedCard.whatRef.ifBlank { fbCard.whatRef },
                            whoRef = base.derivedCard.whoRef.ifBlank { fbCard.whoRef },
                            evidenceDescriptors = base.derivedCard.evidenceDescriptors.ifEmpty { fbCard.evidenceDescriptors },
                            evidenceRefs = base.derivedCard.evidenceRefs.ifEmpty { fbCard.evidenceRefs },
                            ontologyTags = (base.derivedCard.ontologyTags + fbCard.ontologyTags).distinct()
                        ) ?: fbCard
                    )
                    rebuiltMap[enriched.uuid] = enriched
                }

                val snap = session.snapshot(maxReplayTs, KokohoLocale.getLocaleCode(app))
                for (ge in snap.entities) {
                    if (ge.lat == null || ge.lon == null) continue
                    val rawKeys = ge.derivedCard.constituentEmitterKeys
                    val isDrone = ge.whatCode.equals("DRONE", true) || rawKeys.any { it.startsWith("uas:", true) }
                    val isAir = KokohoEntityLedger.isAircraftRow(false, ge.whatCode, ge.derivedCard.subjectKindHint, isDrone, rawKeys)
                    if (isAir) continue
                    val ag = KokohoAgency.fromCode(ge.agencyCode) ?: KokohoAgency.SUSPICIOUS
                    val badges = rawKeys.map { rk ->
                        val normKey = when {
                            rk.startsWith("witness:", true) -> KokohoSignatures.canonicalWitnessFacetKey(rk)
                            rk.startsWith("hw:mac:", true) -> {
                                val mac = KokohoSignatures.normalizeMac(rk.substring(7))
                                if (KokohoSignatures.isZebraCitationPrinter(mac, null, null)) "hw:kit:printer:$mac"
                                else "hw:mac:${KokohoSignatures.routerRadioGroupKey(mac)}"
                            }
                            else -> rk
                        }
                        val desc = KokohoSignatures.describeEvidenceOntologically(app, normKey, null, null)
                        EvidenceBadge(
                            kind = desc.modality,
                            facetKey = normKey,
                            detail = "${desc.headline} (${desc.subtext})",
                            weight = 0.80,
                            lastSeenMs = ge.lastSeenMs
                        )
                    }.distinctBy { it.facetKey }
                    val classConf = (max(ge.whatConfidence, ge.whoConfidence) * 100f).roundToInt().coerceIn(55, 98)
                    val uncertM = ge.uncertaintyRadiusM.roundToInt().coerceAtLeast(20)
                    val base = EvaluatedThreat(
                        uuid = ge.entityUuid,
                        trackUuid = ge.entityUuid,
                        agency = ag,
                        label = ge.displayTitle.ifBlank { ag.friendlyLabel },
                        posture = PostureColor.YELLOW,
                        overallConfidence = classConf,
                        classificationConfidence = classConf,
                        spatialConfidence = 80,
                        estimatedDistanceM = uncertM,
                        uncertaintyRadiusM = uncertM,
                        bearingDeg = ge.headingDeg?.roundToInt(),
                        closingVelocityMps = ge.speedMps,
                        recurrenceSummary = ge.displayTitle.ifBlank { ag.friendlyLabel },
                        evidenceSources = badges,
                        updatedAtMs = ge.lastSeenMs,
                        lat = ge.lat,
                        lon = ge.lon,
                        isApproximatedPosition = true,
                        isPinpointed = uncertM <= PINPOINT_POINT_RADIUS_M,
                        isDrone = isDrone,
                        hardwareIdentifier = ge.activePlate ?: ge.derivedCard.derivedIdentifier
                            ?: rawKeys.firstOrNull { !it.startsWith("rf:", true) }
                            ?: rawKeys.firstOrNull(),
                        sightingCount = ge.recentSlices.sumOf { it.sampleCount }.coerceAtLeast(1),
                        derivedCard = ge.derivedCard.normalized(),
                        activePlate = ge.activePlate,
                        priorPlates = ge.priorPlates,
                        shouldPersistLedger = ge.shouldPersistLedger || ag != KokohoAgency.SUSPICIOUS,
                        whatCode = ge.whatCode,
                        operationId = ge.operationId
                    )
                    val fbCard = buildFallbackDerivedCard(app, base)
                    val enriched = base.copy(
                        derivedCard = base.derivedCard?.copy(
                            whatRef = base.derivedCard.whatRef.ifBlank { fbCard.whatRef },
                            whoRef = base.derivedCard.whoRef.ifBlank { fbCard.whoRef },
                            evidenceDescriptors = base.derivedCard.evidenceDescriptors.ifEmpty { fbCard.evidenceDescriptors },
                            evidenceRefs = base.derivedCard.evidenceRefs.ifEmpty { fbCard.evidenceRefs },
                            ontologyTags = (base.derivedCard.ontologyTags + fbCard.ontologyTags).distinct()
                        ) ?: fbCard
                    )
                    rebuiltMap[enriched.uuid] = enriched
                }
            }
        }

        // Ensure attested fallback routers & local LE witness reports are always represented even if native JNI is absent
        for ((grp, seed) in fallbackRouters) {
            val facetKey = "hw:mac:$grp"
            val alreadyPresent = rebuiltMap.values.any { t ->
                t.hardwareIdentifier == grp || t.evidenceSources.any { it.facetKey.equals(facetKey, true) }
            }
            if (alreadyPresent) continue
            val uuid = deterministicUuidV5(facetKey)
            val detailStr = if (!seed.ssid.isNullOrBlank()) "${seed.label} · ${seed.ssid} ($grp · ${seed.rssiDbm} dBm)" else "${seed.label} ($grp · ${seed.rssiDbm} dBm)"
            val base = EvaluatedThreat(
                uuid = uuid,
                trackUuid = uuid,
                agency = seed.agency,
                label = seed.agency.friendlyLabel,
                posture = PostureColor.YELLOW,
                overallConfidence = 84,
                classificationConfidence = 86,
                spatialConfidence = 82,
                estimatedDistanceM = 120,
                uncertaintyRadiusM = 85,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = if (!seed.ssid.isNullOrBlank()) "${seed.label} · ${seed.ssid}" else seed.label,
                evidenceSources = listOf(
                    EvidenceBadge("WIFI_BLE_OUI", facetKey, detailStr, 0.80, seed.lastSeenMs)
                ),
                updatedAtMs = seed.lastSeenMs,
                lat = seed.lat,
                lon = seed.lon,
                isApproximatedPosition = true,
                isPinpointed = false,
                hardwareIdentifier = grp,
                sightingCount = 1,
                shouldPersistLedger = true,
                whatCode = "EQUIPPED_VEHICLE"
            )
            rebuiltMap[uuid] = base.copy(derivedCard = buildFallbackDerivedCard(app, base))
        }

        for (wr in witnessReports) {
            if (!wr.isSighting || wr.lat == null || wr.lon == null) continue
            val wrUuid = KokohoSignatures.normalizeEntityId(wr.entityUuid ?: wr.targetKey)
            val canonW = KokohoSignatures.canonicalWitnessFacetKey(wr.entityUuid ?: wr.targetKey)
            val wrAg = KokohoAgency.fromCode(wr.agencyCode) ?: KokohoAgency.UNKNOWN
            val merged = mergeOrFindExistingWitnessTarget(rebuiltMap, wr, wrUuid, canonW, wrAg)
            if (merged != null) {
                val upgradedHw = merged.hardwareIdentifier?.takeIf { !it.startsWith("rf:", true) }
                    ?: merged.evidenceSources.firstOrNull { !it.facetKey.startsWith("rf:", true) }?.facetKey
                    ?: merged.hardwareIdentifier
                val titled = merged.copy(
                    label = KokohoSignatures.formatHighestOrderTitle(merged, wr),
                    hardwareIdentifier = upgradedHw,
                    shouldPersistLedger = true
                )
                // Remove any secondary duplicate carrying the same canonical witness facet so witness unification stays 1:1
                val dupKeys = rebuiltMap.entries
                    .filter { (k, v) -> k != merged.uuid && v.evidenceSources.any { b -> KokohoSignatures.canonicalWitnessFacetKey(b.facetKey) == canonW } }
                    .map { it.key }
                for (dk in dupKeys) rebuiltMap.remove(dk)
                rebuiltMap[merged.uuid] = titled.copy(derivedCard = buildFallbackDerivedCard(app, titled))
                continue
            }
            if (wr.subjectKind.equals("AIRCRAFT", true)) continue
            val base = EvaluatedThreat(
                uuid = wrUuid,
                trackUuid = wrUuid,
                agency = wrAg,
                label = wrAg.friendlyLabel,
                posture = PostureColor.YELLOW,
                overallConfidence = 92,
                classificationConfidence = 94,
                spatialConfidence = 90,
                estimatedDistanceM = 120,
                uncertaintyRadiusM = 35,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = wr.notes.ifBlank { "${wrAg.friendlyLabel} Sighting" },
                evidenceSources = listOf(
                    EvidenceBadge("WITNESS_REPORT", canonW, wr.notes.ifBlank { "Field Witness Report" }, 0.95, wr.updatedAtMs)
                ),
                updatedAtMs = wr.updatedAtMs,
                lat = wr.lat,
                lon = wr.lon,
                isApproximatedPosition = true,
                isPinpointed = false,
                sightingCount = 1,
                shouldPersistLedger = true
            )
            val titled = base.copy(label = KokohoSignatures.formatHighestOrderTitle(base, wr))
            rebuiltMap[wrUuid] = titled.copy(derivedCard = buildFallbackDerivedCard(app, titled))
        }

        for (t in rebuiltMap.values) {
            if (t.shouldPersistLedger && !t.isAircraft && t.lat != null && t.lon != null) {
                KokohoEntityLedger.upsert(app, t, t.updatedAtMs)
            }
        }
        KokohoEntityLedger.flushForTest()
        val replayDelta = KokohoGraphBridge.GraphDelta(
            bakedSightings = bakedSightingsAcc,
            bakedRelations = bakedRelationsAcc
        )
        KokohoSightingsStore.ingestEvaluation(
            context = app,
            delta = replayDelta,
            threats = rebuiltMap.values,
            nowMs = maxReplayTs,
            synchronous = true
        )

        org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(app)
            .edit()
            .putBoolean(MIGRATION_V1446_EPISTEMIC_REBUILD, true)
            .commit()
        KokohoDatabaseV2.deleteLegacyV1Artifacts(app)
    }

}
