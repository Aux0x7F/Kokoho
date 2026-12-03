package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.sdr.FreqNames
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import org.tucsoncommunity.kokoho.posture.KokohoWitnessStore.confirmedEvidenceFacets
import org.tucsoncommunity.kokoho.posture.KokohoWitnessStore.witnessCache
import org.tucsoncommunity.kokoho.posture.KokohoWitnessStore.persistWitnessCache
import org.tucsoncommunity.kokoho.posture.KokohoWitnessStore.persistConfirmedEvidence
import org.tucsoncommunity.kokoho.util.Units
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs
import kotlin.math.roundToInt
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.OwnTpmsEntry
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.LearnedTpmsIntel
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.prefsIoExecutor
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isSynchronousTestEnv
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.ensureLoaded
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeEntityId
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.canonicalWitnessFacetKey
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeMac

/**
 * Own-vehicle TPMS exclusion registry, ambient TPMS disambiguation, corroborated agent chassis
 * TPMS store, and witness TPMS promotion/revocation/purge logic.
 */
object KokohoTpmsRegistry {
    private val tpmsPersistPending = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun clearInMemoryCaches() {
        ownTpmsCache.clear()
        learnedTpmsCache.clear()
        tpmsIntelLoaded = false
    }

    private const val KEY_OWN_TPMS_JSON = "own_tpms_v1"
    private const val KEY_LEARNED_TPMS_JSON = "learned_tpms_v1"
    private const val TPMS_ENCOUNTER_GAP_MS = 15 * 60_000L
    private const val OWN_TPMS_MIN_SOLO_CELLS = 4
    private const val OWN_TPMS_MAX_PAIRED_ENTITIES = 3
    private val ownTpmsCache = java.util.concurrent.ConcurrentHashMap<String, OwnTpmsEntry>()
    private val learnedTpmsCache = java.util.concurrent.ConcurrentHashMap<String, LearnedTpmsIntel>()
    @Volatile private var tpmsIntelLoaded = false

    private val NON_ALNUM_UPPER_REGEX = Regex("[^A-Z0-9]+")

    private val CANONICAL_KIT_SUBKINDS = setOf("printer", "bwc", "radio", "mdt", "acc", "tpms")

    fun canonicalTpmsFacetKey(raw: String): String? {
        var cur = raw.trim()
        if (cur.isEmpty()) return null
        var matchedTpms = false
        while (true) {
            when {
                cur.startsWith("hw:kit:tpms:", ignoreCase = true) -> {
                    cur = cur.substring(12).trim()
                    matchedTpms = true
                }
                cur.startsWith("tpms:", ignoreCase = true) -> {
                    cur = cur.substring(5).trim()
                    matchedTpms = true
                }
                matchedTpms && cur.startsWith("hw:kit:", ignoreCase = true) -> {
                    cur = cur.substring(7).trim()
                }
                else -> break
            }
        }
        if (!matchedTpms) return null
        val parts = cur.split(':').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val proto = parts[0].uppercase(java.util.Locale.US).replace(NON_ALNUM_UPPER_REGEX, "_")
        val id = parts[1].uppercase(java.util.Locale.US).filter { it.isLetterOrDigit() }
        if (proto.isEmpty() || id.length < 4) return null
        return "hw:kit:tpms:$proto:$id"
    }

    /**
     * Idempotent canonical facet key normalization (`CONTRACT.md` Section 1):
     * - Kit facets: `hw:kit:<subkind>:<ID>` with `<subkind>` lowercase in `{printer, bwc, radio, mdt, acc, tpms}` and `<ID>` uppercase.
     * - Strips doubled prefixes like `hw:kit:printer:PRINTER:78:B8:...` -> `hw:kit:printer:78:B8:...`
     *   and `tpms:HW:KIT:TPMS:TOYOTA:DA039DF8` -> `hw:kit:tpms:TOYOTA:DA039DF8`.
     */
    fun canonicalFacetKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        canonicalTpmsFacetKey(trimmed)?.let { return it }
        if (trimmed.startsWith("hw:kit:", ignoreCase = true)) {
            var rest = trimmed.substring(7).trim()
            val subRaw = rest.substringBefore(':').trim()
            val subLower = subRaw.lowercase(java.util.Locale.US)
            if (subLower == "tpms") {
                canonicalTpmsFacetKey("hw:kit:$rest")?.let { return it }
            }
            if (subLower in CANONICAL_KIT_SUBKINDS && rest.contains(':')) {
                var idPart = rest.substringAfter(':').trim()
                while (true) {
                    val lowerId = idPart.lowercase(java.util.Locale.US)
                    when {
                        lowerId.startsWith("hw:kit:$subLower:") -> idPart = idPart.substring(7 + subLower.length + 1).trim()
                        lowerId.startsWith("hw:kit:") -> idPart = idPart.substring(7).trim()
                        lowerId.startsWith("$subLower:") -> idPart = idPart.substring(subLower.length + 1).trim()
                        else -> break
                    }
                }
                if (idPart.isEmpty()) return "hw:kit:$subLower"
                val maybeMac = normalizeMac(idPart)
                val cleanId = if (maybeMac.length == 17 && maybeMac.count { it == ':' } == 5 &&
                    maybeMac.all { it == ':' || it in '0'..'9' || it in 'A'..'F' }
                ) {
                    maybeMac
                } else {
                    idPart.uppercase(java.util.Locale.US)
                }
                return "hw:kit:$subLower:$cleanId"
            }
            return trimmed
        }
        if (trimmed.startsWith("hw:mac:", ignoreCase = true)) {
            var rest = trimmed.substring(7).trim()
            while (rest.startsWith("hw:mac:", ignoreCase = true)) {
                rest = rest.substring(7).trim()
            }
            val mac = normalizeMac(rest)
            return if (mac.isNotEmpty()) "hw:mac:$mac" else trimmed
        }
        if (trimmed.startsWith("uas:mac:", ignoreCase = true)) {
            val mac = normalizeMac(trimmed.substring(8).trim())
            return if (mac.isNotEmpty()) "uas:mac:$mac" else trimmed
        }
        if (trimmed.startsWith("witness:", ignoreCase = true)) {
            return canonicalWitnessFacetKey(trimmed)
        }
        if (trimmed.startsWith("adsb:icao:", ignoreCase = true)) {
            val hex = trimmed.substring(10).trim().removePrefix("~").uppercase(java.util.Locale.US)
            return if (hex.isNotEmpty()) "adsb:icao:$hex" else trimmed
        }
        if (trimmed.startsWith("plate:", ignoreCase = true)) {
            return "plate:${trimmed.substring(6).trim().uppercase(java.util.Locale.US)}"
        }
        return trimmed
    }

    private fun ensureTpmsIntelLoaded(context: Context?) {
        if (tpmsIntelLoaded || context == null) return
        synchronized(this) {
            if (tpmsIntelLoaded) return
            val prefs = KokohoPrefsStore.settings(context)
            runCatching {
                prefs.getString(KEY_OWN_TPMS_JSON, null)?.takeIf { it.isNotBlank() }?.let { raw ->
                    val t = object : TypeToken<List<OwnTpmsEntry>>() {}.type
                    val list: List<OwnTpmsEntry> = Gson().fromJson(raw, t) ?: emptyList()
                    for (e in list) {
                        canonicalTpmsFacetKey(e.facetKey)?.let { k -> ownTpmsCache[k] = e.copy(facetKey = k) }
                    }
                }
                prefs.getString(KEY_LEARNED_TPMS_JSON, null)?.takeIf { it.isNotBlank() }?.let { raw ->
                    val t = object : TypeToken<List<LearnedTpmsIntel>>() {}.type
                    val list: List<LearnedTpmsIntel> = Gson().fromJson(raw, t) ?: emptyList()
                    for (m in list) {
                        val k = canonicalTpmsFacetKey(m.facetKey) ?: continue
                        if (ownTpmsCache[k]?.isOwnVehicle == true) continue
                        learnedTpmsCache[k] = m.copy(facetKey = k)
                    }
                }
            }
            tpmsIntelLoaded = true
        }
    }

    private fun persistTpmsIntel(context: Context?) {
        if (context == null) return
        val appCtx = context.applicationContext ?: context
        if (isSynchronousTestEnv()) {
            val ownList = ownTpmsCache.values.sortedByDescending { it.updatedAtMs }.take(120)
            val learnedList = learnedTpmsCache.values.sortedByDescending { it.updatedAtMs }.take(250)
            KokohoPrefsStore.settings(appCtx).edit {
                putString(KEY_OWN_TPMS_JSON, Gson().toJson(ownList))
                putString(KEY_LEARNED_TPMS_JSON, Gson().toJson(learnedList))
            }
            return
        }
        if (tpmsPersistPending.compareAndSet(false, true)) {
            prefsIoExecutor.execute {
                try {
                    val ownList = ownTpmsCache.values.sortedByDescending { it.updatedAtMs }.take(120)
                    val learnedList = learnedTpmsCache.values.sortedByDescending { it.updatedAtMs }.take(250)
                    KokohoPrefsStore.settings(appCtx).edit {
                        putString(KEY_OWN_TPMS_JSON, Gson().toJson(ownList))
                        putString(KEY_LEARNED_TPMS_JSON, Gson().toJson(learnedList))
                    }
                } finally {
                    tpmsPersistPending.set(false)
                }
            }
        }
    }

    fun clearTpmsStateForTest(context: Context?) {
        ownTpmsCache.clear()
        learnedTpmsCache.clear()
        tpmsIntelLoaded = false
        context?.let { KokohoPrefsStore.settings(it) }?.edit {
            remove(KEY_OWN_TPMS_JSON)
            remove(KEY_LEARNED_TPMS_JSON)
        }
    }

    private fun tpmsGridCell500m(lat: Double, lon: Double): String =
        "${(lat * 200.0).roundToInt()},${(lon * 200.0).roundToInt()}"

    private fun tpmsGridCell400m(lat: Double, lon: Double): String =
        "${(lat * 250.0).roundToInt()},${(lon * 250.0).roundToInt()}"

    fun isOwnOrAmbientTpms(context: Context?, rawFacetKey: String): Boolean {
        ensureTpmsIntelLoaded(context)
        val k = canonicalTpmsFacetKey(rawFacetKey) ?: return false
        val own = ownTpmsCache[k] ?: return false
        return own.isOwnVehicle ||
            own.soloGridCells.size >= OWN_TPMS_MIN_SOLO_CELLS ||
            own.pairedEntityIds.size > OWN_TPMS_MAX_PAIRED_ENTITIES
    }

    /** Alias for own-vehicle TPMS exclusion (`own_tpms_v1`). */
    fun isOwnVehicleTpms(context: Context?, rawFacetKey: String): Boolean =
        isOwnOrAmbientTpms(context, rawFacetKey)

    fun markOwnVehicleTpms(
        context: Context?,
        rawFacetKey: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        ensureTpmsIntelLoaded(context)
        val k = canonicalTpmsFacetKey(rawFacetKey) ?: return
        val prev = ownTpmsCache[k]
        ownTpmsCache[k] = OwnTpmsEntry(
            facetKey = k,
            soloGridCells = prev?.soloGridCells.orEmpty(),
            pairedEntityIds = prev?.pairedEntityIds.orEmpty(),
            isOwnVehicle = true,
            updatedAtMs = nowMs
        )
        learnedTpmsCache.remove(k)
        confirmedEvidenceFacets.remove(k)
        persistTpmsIntel(context)
    }

    /**
     * Tracks background TPMS observations so the observer's own vehicle wheels (heard across >= 4 distinct ~500m grid
     * cells when no nearby agent is present) are permanently excluded from agent attribution and Hub sharing.
     */
    fun observeTpmsAmbient(
        context: Context?,
        rawFacetKey: String,
        lat: Double?,
        lon: Double?,
        hasNearbyAgent: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        ensureTpmsIntelLoaded(context)
        val k = canonicalTpmsFacetKey(rawFacetKey) ?: return
        if (hasNearbyAgent || lat == null || lon == null) return
        val cell = tpmsGridCell500m(lat, lon)
        val prev = ownTpmsCache[k]
        val nextCells = ((prev?.soloGridCells.orEmpty()) + cell)
        if (prev != null && nextCells.size == prev.soloGridCells.size && prev.isOwnVehicle) return
        val becameOwn = prev?.isOwnVehicle == true ||
            nextCells.size >= OWN_TPMS_MIN_SOLO_CELLS ||
            (prev?.pairedEntityIds?.size ?: 0) > OWN_TPMS_MAX_PAIRED_ENTITIES
        ownTpmsCache[k] = OwnTpmsEntry(
            facetKey = k,
            soloGridCells = nextCells,
            pairedEntityIds = prev?.pairedEntityIds.orEmpty(),
            isOwnVehicle = becameOwn,
            updatedAtMs = nowMs
        )
        if (becameOwn) {
            learnedTpmsCache.remove(k)
            confirmedEvidenceFacets.remove(k)
        }
        persistTpmsIntel(context)
    }

    fun recordTpmsAgentCorroboration(
        context: Context?,
        reading: org.tucsoncommunity.kokoho.sdr.Tpms.Reading,
        entityUuid: String,
        agency: KokohoAgency,
        label: String,
        lat: Double?,
        lon: Double?,
        witnessVerified: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): LearnedTpmsIntel? {
        ensureTpmsIntelLoaded(context)
        val k = reading.canonicalFacetKey
        if (isOwnOrAmbientTpms(context, k)) return null
        val normEntity = normalizeEntityId(entityUuid)

        val prevOwn = ownTpmsCache[k]
        val nextPaired = (prevOwn?.pairedEntityIds.orEmpty()) + normEntity
        if (nextPaired.size > OWN_TPMS_MAX_PAIRED_ENTITIES) {
            ownTpmsCache[k] = OwnTpmsEntry(
                facetKey = k,
                soloGridCells = prevOwn?.soloGridCells.orEmpty(),
                pairedEntityIds = nextPaired,
                isOwnVehicle = true,
                updatedAtMs = nowMs
            )
            learnedTpmsCache.remove(k)
            confirmedEvidenceFacets.remove(k)
            persistTpmsIntel(context)
            return null
        }
        ownTpmsCache[k] = OwnTpmsEntry(
            facetKey = k,
            soloGridCells = prevOwn?.soloGridCells.orEmpty(),
            pairedEntityIds = nextPaired,
            isOwnVehicle = false,
            updatedAtMs = nowMs
        )

        val prev = learnedTpmsCache[k]
        val cell400 = if (lat != null && lon != null) setOf(tpmsGridCell400m(lat, lon)) else emptySet()
        val sameEntity = prev == null || prev.boundEntityUuid == normEntity || witnessVerified
        val nextCells = if (sameEntity) (prev?.distinctGridCells.orEmpty()) + cell400 else cell400
        val nextEncounters = when {
            prev == null -> 1
            !sameEntity -> 1
            nowMs - prev.updatedAtMs >= TPMS_ENCOUNTER_GAP_MS -> prev.encounterCount + 1
            else -> prev.encounterCount
        }
        val psiInt = reading.psi?.roundToInt() ?: prev?.lastPsi
        val updated = LearnedTpmsIntel(
            facetKey = k,
            protocol = reading.protocol,
            sensorId = reading.id.uppercase(java.util.Locale.US),
            boundEntityUuid = if (sameEntity) (prev?.boundEntityUuid ?: normEntity) else normEntity,
            agencyId = if (witnessVerified || prev == null) agency.id else prev.agencyId,
            label = label.ifBlank { prev?.label.orEmpty().ifBlank { agency.friendlyLabel } },
            lastPsi = psiInt,
            distinctGridCells = nextCells,
            encounterCount = nextEncounters,
            colocatedHits = (prev?.colocatedHits ?: 0) + 1,
            witnessVerified = witnessVerified || prev?.witnessVerified == true || (k in confirmedEvidenceFacets),
            updatedAtMs = nowMs
        )
        learnedTpmsCache[k] = updated
        if (witnessVerified) {
            confirmedEvidenceFacets.add(k)
        }
        persistTpmsIntel(context)
        return updated
    }

    fun isTpmsVerifiedAgentChassis(context: Context?, intel: LearnedTpmsIntel): Boolean {
        if (isOwnOrAmbientTpms(context, intel.facetKey)) return false
        return intel.witnessVerified ||
            intel.encounterCount >= 2 ||
            intel.distinctGridCells.size >= 2 ||
            (intel.facetKey in confirmedEvidenceFacets)
    }

    fun lookupVerifiedAgentTpms(context: Context?, rawFacetKey: String): LearnedTpmsIntel? {
        ensureTpmsIntelLoaded(context)
        val k = canonicalTpmsFacetKey(rawFacetKey) ?: return null
        if (isOwnOrAmbientTpms(context, k)) return null
        val intel = learnedTpmsCache[k] ?: return null
        return intel.takeIf { isTpmsVerifiedAgentChassis(context, it) }
    }

    fun hasVerifiedAgentTpms(context: Context?): Boolean {
        ensureTpmsIntelLoaded(context)
        return learnedTpmsCache.values.any { isTpmsVerifiedAgentChassis(context, it) }
    }

    private val NOV18_POISONED_WITNESS_TPMS_KEYS = setOf(
        "hw:kit:tpms:HYUNDAI:5140D671",
        "hw:kit:tpms:CITROEN:986082C7",
        "hw:kit:tpms:CITROEN:9857C26B",
        "hw:kit:tpms:FORD:3558DFB9",
        "hw:kit:tpms:FORD:122E210D"
    )

    /**
     * Purges poisoned `witnessVerified = true` clamps from `learned_tpms_v1` (such as Nov 18 report `961018ee`'s
     * ambient intersection TPMS captures) and strips any TPMS keys from `confirmedEvidenceFacets`, while preserving
     * all own-vehicle TPMS exclusions (`own_tpms_v1`), auth/trust state, locale, and witness reports/photos.
     */
    fun purgePoisonedWitnessTpmsClamps(context: Context): Int {
        ensureLoaded(context)
        ensureTpmsIntelLoaded(context)
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) != true) {
            val leakedGranadaTestWitnessPrefixes = setOf(
                "473bc4d8-", "a9c7c4da-", "5a4cf911-", "11fa4b43-",
                "b9c1044c-", "8733522c-", "740b9310-", "74134c11-", "0734754d-",
                "9d35f790-", "0e1f92c8-", "eb4356b1-", "967622eb-",
                "d2bd587e-", "7ac9c194-", "0b6ce580-", "7eb3fe99-", "d9f208c9-"
            )
            fun isLeakedTestWitnessId(raw: String?): Boolean {
                if (raw.isNullOrBlank()) return false
                val low = normalizeEntityId(raw).lowercase(java.util.Locale.US)
                return low.startsWith("pend-point-") ||
                    low.startsWith("fresh-report-uuid-") ||
                    low.endsWith("1111-4222-8333-444455556666") ||
                    low.endsWith("aaaa-4bbb-8ccc-111122223333") ||
                    leakedGranadaTestWitnessPrefixes.any { low.startsWith(it) }
            }
            val badWitnessKeys = witnessCache.entries
                .filter { (k, v) ->
                    isLeakedTestWitnessId(k) || isLeakedTestWitnessId(v.targetKey) || isLeakedTestWitnessId(v.entityUuid)
                }
                .map { it.key }
            if (badWitnessKeys.isNotEmpty()) {
                for (bk in badWitnessKeys) witnessCache.remove(bk)
                persistWitnessCache(context)
            }
        }
        var purged = 0
        val tpmsConfirmedToRemove = confirmedEvidenceFacets.filter {
            it.startsWith("hw:kit:tpms:", ignoreCase = true) || it.startsWith("tpms:", ignoreCase = true)
        }
        if (tpmsConfirmedToRemove.isNotEmpty()) {
            confirmedEvidenceFacets.removeAll(tpmsConfirmedToRemove.toSet())
            persistConfirmedEvidence(context)
        }
        val toPurge = learnedTpmsCache.entries
            .filter { (k, intel) ->
                intel.witnessVerified ||
                    k in NOV18_POISONED_WITNESS_TPMS_KEYS ||
                    intel.boundEntityUuid.startsWith("961018ee", ignoreCase = true)
            }
            .map { it.key }
        for (k in toPurge) {
            if (learnedTpmsCache.remove(k) != null) {
                purged++
            }
        }
        if (purged > 0 || tpmsConfirmedToRemove.isNotEmpty()) {
            persistTpmsIntel(context)
        }
        return purged
    }

    internal fun promoteWitnessTpmsForReport(
        context: Context,
        entityId: String,
        agency: KokohoAgency,
        report: WitnessReportRecord
    ) {
        ensureTpmsIntelLoaded(context)
        // De-clamped: NEVER stamp witnessVerified = true or confirmedEvidenceFacets on ambient nearby TPMS sensors!
        // Record soft co-observation weight only; require genuine multi-encounter / co-moving correlation to graduate.
        var changed = false
        for ((k, existing) in learnedTpmsCache) {
            if (existing.boundEntityUuid == entityId && !isOwnOrAmbientTpms(context, k)) {
                learnedTpmsCache[k] = existing.copy(
                    agencyId = agency.id,
                    witnessVerified = false,
                    updatedAtMs = report.updatedAtMs
                )
                changed = true
            }
        }
        val rLat = report.lat
        val rLon = report.lon
        for (entry in org.tucsoncommunity.kokoho.sdr.TpmsLog.current(report.updatedAtMs)) {
            if (report.updatedAtMs - entry.lastSeen > 45_000L) continue
            if (isOwnOrAmbientTpms(context, entry.facetKey)) continue
            val obsLat = entry.lastLat ?: entry.firstLat
            val obsLon = entry.lastLon ?: entry.firstLon
            val closeEnough = if (rLat != null && rLon != null && obsLat != null && obsLon != null) {
                KokohoPostureEngine.haversineMeters(rLat, rLon, obsLat, obsLon) <= 100.0
            } else {
                true
            }
            if (!closeEnough) continue
            recordTpmsAgentCorroboration(
                context = context,
                reading = entry.reading,
                entityUuid = entityId,
                agency = agency,
                label = agency.friendlyLabel,
                lat = rLat ?: obsLat,
                lon = rLon ?: obsLon,
                witnessVerified = false,
                nowMs = report.updatedAtMs
            )
            changed = true
        }
        if (changed) persistTpmsIntel(context)
    }

    internal fun revokeTpmsForEntity(context: Context, normKey: String, normUuid: String?) {
        ensureTpmsIntelLoaded(context)
        val targets = setOfNotNull(normKey, normUuid)
        val toRemove = learnedTpmsCache.values
            .filter { it.boundEntityUuid in targets }
            .map { it.facetKey }
        for (k in toRemove) {
            learnedTpmsCache.remove(k)
            confirmedEvidenceFacets.remove(k)
        }
        if (toRemove.isNotEmpty()) persistTpmsIntel(context)
    }

}
