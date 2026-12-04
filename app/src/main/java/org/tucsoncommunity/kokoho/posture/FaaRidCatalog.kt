package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import org.tucsoncommunity.kokoho.KokohoApp
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import java.io.File
import java.util.Locale

/**
 * Offline + live-hydrated FAA UAS Declaration of Compliance (uasdoc.faa.gov) Remote ID catalog.
 *
 * Loads bundled `assets/faa_rid_docs.json` (294 FAA DOC entries) and merges any locally cached
 * rows synced from Hub `GET /v1/drone/rid/catalog` (with ETag support).
 *
 * Lookup order:
 *  1. Exact lexical range match (`serial_start <= serial <= serial_end`, same serial length)
 *     preferring the narrowest matching range (longest `common_prefix`, then Hub-synced over bundled).
 *  2. Longest `common_prefix` fallback (>= 5 characters).
 */
object FaaRidCatalog {

    private const val ASSET_PATH = "faa_rid_docs.json"
    private const val OVERLAY_FILENAME = "faa_rid_catalog_overlay.json"
    private const val KEY_RID_CATALOG_ETAG = "faa_rid_catalog_etag_v1"
    private const val KEY_RID_CATALOG_SYNCED_MS = "faa_rid_catalog_synced_ms_v1"

    data class Entry(
        val trackingNumber: String,
        val mfrCode: String,
        val serialStart: String,
        val serialEnd: String,
        val commonPrefix: String,
        val manufacturer: String,
        val model: String,
        val series: String = "",
        val isBroadcastModule: Boolean = false,
        val updatedAt: String = "",
        val isHubSynced: Boolean = false
    ) {
        internal val dedupeKey: String
            get() = trackingNumber.takeIf { it.isNotEmpty() }
                ?: "$serialStart|$serialEnd|$commonPrefix|$manufacturer|$model"

        fun formatDisplayLabel(): String {
            val mfr = manufacturer.trim()
            val mdl = model.trim()
            val base = when {
                mfr.isEmpty() || mfr.equals("Broadcast Module", ignoreCase = true) -> mdl
                mdl.isEmpty() -> mfr
                mdl.startsWith(mfr, ignoreCase = true) -> mdl
                else -> "$mfr $mdl"
            }.trim()
            if (base.isEmpty()) return if (isBroadcastModule) "Remote ID Module" else "Remote ID Drone"
            return if (isBroadcastModule && !base.contains("RID Module", ignoreCase = true)) {
                "$base (RID Module)"
            } else {
                base
            }
        }
    }

    private data class CatalogSnapshot(
        val allEntries: List<Entry>,
        val byMfrCode: Map<String, List<Entry>>,
        val byPrefixDesc: List<Entry>,
        val bundledEntries: List<Entry>,
        val hubOverlayEntries: List<Entry>
    )

    private val lock = Any()

    @Volatile
    private var cached: CatalogSnapshot? = null

    fun ensureLoaded(context: Context): Int {
        cached?.let { return it.allEntries.size }
        val app = context.applicationContext ?: context
        synchronized(lock) {
            cached?.let { return it.allEntries.size }
            val bundled = runCatching {
                app.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use {
                    parseEntriesJson(it.readText(), isHubSynced = false)
                }
            }.getOrDefault(emptyList())
            val overlay = loadOverlayFromDisk(app)
            val snap = buildSnapshot(bundled, overlay)
            cached = snap
            return snap.allEntries.size
        }
    }

    fun entryCount(): Int {
        val snap = currentSnapshot() ?: return 0
        return snap.allEntries.size
    }

    fun savedEtag(context: Context): String? {
        val app = context.applicationContext ?: context
        return KokohoPrefsStore.settings(app)
            .getString(KEY_RID_CATALOG_ETAG, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun lastSyncedAtMs(context: Context): Long {
        val app = context.applicationContext ?: context
        return KokohoPrefsStore.settings(app).getLong(KEY_RID_CATALOG_SYNCED_MS, 0L)
    }

    fun markSyncNotModified(context: Context, etag: String? = null, nowMs: Long = System.currentTimeMillis()) {
        val app = context.applicationContext ?: context
        KokohoPrefsStore.settings(app).edit {
            putLong(KEY_RID_CATALOG_SYNCED_MS, nowMs)
            if (!etag.isNullOrBlank()) putString(KEY_RID_CATALOG_ETAG, etag.trim())
        }
    }

    /**
     * Merges Hub-synced catalog rows (`GET /v1/drone/rid/catalog`) over bundled FAA DOC entries
     * and persists the overlay and ETag locally for offline reuse.
     */
    fun mergeCatalogJson(
        context: Context?,
        jsonText: String,
        etag: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val incoming = parseEntriesJson(jsonText, isHubSynced = true)
        if (incoming.isEmpty()) return 0
        val app = context?.applicationContext ?: context ?: KokohoApp.appContext
        synchronized(lock) {
            val existingSnap = cached ?: app?.let {
                val bundled = runCatching {
                    it.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { r ->
                        parseEntriesJson(r.readText(), isHubSynced = false)
                    }
                }.getOrDefault(emptyList())
                buildSnapshot(bundled, loadOverlayFromDisk(it))
            }
            val bundled = existingSnap?.bundledEntries.orEmpty()
            val mergedOverlayMap = LinkedHashMap<String, Entry>()
            for (e in existingSnap?.hubOverlayEntries.orEmpty()) {
                mergedOverlayMap[e.dedupeKey] = e
            }
            for (e in incoming) {
                mergedOverlayMap[e.dedupeKey] = e
            }
            val mergedOverlay = mergedOverlayMap.values.toList()
            cached = buildSnapshot(bundled, mergedOverlay)
            if (app != null) {
                saveOverlayToDisk(app, mergedOverlay)
                KokohoPrefsStore.settings(app).edit {
                    putLong(KEY_RID_CATALOG_SYNCED_MS, nowMs)
                    if (!etag.isNullOrBlank()) {
                        putString(KEY_RID_CATALOG_ETAG, etag.trim())
                    }
                }
            }
            return incoming.size
        }
    }

    fun lookup(rid: String?): Entry? {
        if (rid.isNullOrBlank()) return null
        val norm = rid.trim().filter { it.isLetterOrDigit() }.uppercase(Locale.US)
        if (norm.length < 6) return null
        val snap = currentSnapshot() ?: return null
        val mfr = norm.take(4)
        val candidates = snap.byMfrCode[mfr].orEmpty()

        // 1. Exact serial_start..serial_end lexical range match
        var bestRange: Entry? = null
        for (e in candidates) {
            if (matchesExactRange(norm, e)) {
                if (bestRange == null || isBetterRangeMatch(e, bestRange)) {
                    bestRange = e
                }
            }
        }
        if (bestRange != null) return bestRange

        // 2. Longest common_prefix fallback within manufacturer bucket
        var bestPrefix: Entry? = null
        for (e in candidates) {
            if (e.commonPrefix.length >= 5 && norm.startsWith(e.commonPrefix)) {
                if (bestPrefix == null || isBetterPrefixMatch(e, bestPrefix)) {
                    bestPrefix = e
                }
            }
        }
        if (bestPrefix != null) return bestPrefix

        // 3. Cross-bucket prefix fallback for non-standard mfr_code rows
        for (e in snap.byPrefixDesc) {
            if (e.commonPrefix.length >= 5 && norm.startsWith(e.commonPrefix)) {
                return e
            }
        }
        return null
    }

    fun resolveLabel(rid: String?): String? = lookup(rid)?.formatDisplayLabel()

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest(context: Context? = null) {
        synchronized(lock) {
            cached = null
            val app = context?.applicationContext ?: context ?: KokohoApp.appContext
            if (app != null) {
                runCatching { File(app.filesDir, OVERLAY_FILENAME).delete() }
                KokohoPrefsStore.settings(app).edit {
                    remove(KEY_RID_CATALOG_ETAG)
                    remove(KEY_RID_CATALOG_SYNCED_MS)
                }
            }
        }
    }

    private fun currentSnapshot(): CatalogSnapshot? {
        cached?.let { return it }
        val app = KokohoApp.appContext ?: return null
        ensureLoaded(app)
        return cached
    }

    private fun matchesExactRange(normSerial: String, entry: Entry): Boolean {
        val start = entry.serialStart
        val end = entry.serialEnd
        if (start.isEmpty() || end.isEmpty()) return false
        val minLen = minOf(start.length, end.length)
        val maxLen = maxOf(start.length, end.length)
        if (normSerial.length !in minLen..maxLen) return false
        return normSerial >= start && normSerial <= end
    }

    private fun isBetterRangeMatch(candidate: Entry, current: Entry): Boolean {
        if (candidate.isHubSynced != current.isHubSynced) return candidate.isHubSynced
        if (candidate.commonPrefix.length != current.commonPrefix.length) {
            return candidate.commonPrefix.length > current.commonPrefix.length
        }
        return candidate.updatedAt > current.updatedAt
    }

    private fun isBetterPrefixMatch(candidate: Entry, current: Entry): Boolean {
        if (candidate.commonPrefix.length != current.commonPrefix.length) {
            return candidate.commonPrefix.length > current.commonPrefix.length
        }
        if (candidate.isHubSynced != current.isHubSynced) return candidate.isHubSynced
        return candidate.updatedAt > current.updatedAt
    }

    private fun buildSnapshot(bundled: List<Entry>, overlay: List<Entry>): CatalogSnapshot {
        val mergedByKey = LinkedHashMap<String, Entry>(bundled.size + overlay.size)
        for (e in bundled) {
            mergedByKey[e.dedupeKey] = e
        }
        for (e in overlay) {
            mergedByKey[e.dedupeKey] = e
        }
        val all = mergedByKey.values.toList()
        val byMfr = LinkedHashMap<String, MutableList<Entry>>()
        for (e in all) {
            val code = e.mfrCode.ifEmpty { e.commonPrefix.take(4) }
            if (code.length == 4) {
                byMfr.getOrPut(code) { ArrayList() }.add(e)
            }
        }
        val byPrefixDesc = all
            .filter { it.commonPrefix.length >= 5 }
            .sortedWith(
                compareByDescending<Entry> { it.commonPrefix.length }
                    .thenByDescending { it.isHubSynced }
                    .thenByDescending { it.updatedAt }
            )
        return CatalogSnapshot(
            allEntries = all,
            byMfrCode = byMfr,
            byPrefixDesc = byPrefixDesc,
            bundledEntries = bundled,
            hubOverlayEntries = overlay
        )
    }

    internal fun parseEntriesJson(jsonText: String, isHubSynced: Boolean): List<Entry> {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty()) return emptyList()
        val arr: JSONArray = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val root = JSONObject(trimmed)
                root.optJSONArray("docs")
                    ?: root.optJSONArray("entries")
                    ?: root.optJSONArray("rows")
                    ?: root.optJSONArray("items")
                    ?: return emptyList()
            }
            else -> return emptyList()
        }
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val serialStart = normalizeSerial(
                o.optString("serial_start", o.optString("serialStart", ""))
            )
            val serialEnd = normalizeSerial(
                o.optString("serial_end", o.optString("serialEnd", ""))
            )
            val rawPrefix = normalizeSerial(
                o.optString("common_prefix", o.optString("commonPrefix", ""))
            )
            val commonPrefix = rawPrefix.ifEmpty {
                computeCommonPrefix(serialStart, serialEnd)
            }
            val rawMfrCode = normalizeSerial(
                o.optString("mfr_code", o.optString("mfrCode", ""))
            )
            val mfrCode = rawMfrCode.ifEmpty {
                commonPrefix.take(4).takeIf { it.length == 4 }
                    ?: serialStart.take(4).takeIf { it.length == 4 }
                    ?: ""
            }
            val manufacturer = o.optString("manufacturer", "").trim()
            val model = o.optString("model", "").trim()
            if (manufacturer.isEmpty() && model.isEmpty()) continue
            out += Entry(
                trackingNumber = o.optString("tracking_number", o.optString("trackingNumber", "")).trim().uppercase(Locale.US),
                mfrCode = mfrCode,
                serialStart = serialStart,
                serialEnd = serialEnd,
                commonPrefix = commonPrefix,
                manufacturer = manufacturer,
                model = model,
                series = o.optString("series", "").trim(),
                isBroadcastModule = o.optBoolean("is_broadcast_module", o.optBoolean("isBroadcastModule", false)),
                updatedAt = o.optString("updated_at", o.optString("updatedAt", "")).trim(),
                isHubSynced = isHubSynced
            )
        }
        return out
    }

    private fun normalizeSerial(raw: String): String =
        raw.trim().filter { it.isLetterOrDigit() }.uppercase(Locale.US)

    private fun computeCommonPrefix(a: String, b: String): String {
        if (a.isEmpty() || b.isEmpty()) return ""
        val n = minOf(a.length, b.length)
        var i = 0
        while (i < n && a[i] == b[i]) i++
        return a.substring(0, i)
    }

    private fun loadOverlayFromDisk(app: Context): List<Entry> = runCatching {
        val f = File(app.filesDir, OVERLAY_FILENAME)
        if (!f.exists()) return emptyList()
        parseEntriesJson(f.readText(Charsets.UTF_8), isHubSynced = true)
    }.getOrDefault(emptyList())

    private fun saveOverlayToDisk(app: Context, entries: List<Entry>) {
        runCatching {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(
                    JSONObject()
                        .put("tracking_number", e.trackingNumber)
                        .put("mfr_code", e.mfrCode)
                        .put("serial_start", e.serialStart)
                        .put("serial_end", e.serialEnd)
                        .put("common_prefix", e.commonPrefix)
                        .put("manufacturer", e.manufacturer)
                        .put("model", e.model)
                        .put("series", e.series)
                        .put("is_broadcast_module", e.isBroadcastModule)
                        .put("updated_at", e.updatedAt)
                )
            }
            val root = JSONObject().put("docs", arr)
            val f = File(app.filesDir, OVERLAY_FILENAME)
            f.writeText(root.toString(), Charsets.UTF_8)
        }
    }
}
