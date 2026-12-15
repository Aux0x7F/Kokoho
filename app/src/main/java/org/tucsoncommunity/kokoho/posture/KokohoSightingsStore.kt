package org.tucsoncommunity.kokoho.posture

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Location-centric SQLite sightings, ontological evidence catalog, and co-presence relation store (`sightings.db`).
 *
 * Serves O(1) RAM reads for `DeviceDetailActivity` (Entity & Evidence Past Sightings + Related Neighborhood)
 * and `KokohoSearchView` (ontological vehicle/vendor/equipment/SSID search), while flushing SQLite mutations
 * asynchronously on [ioExecutor] (or synchronously during `MIGRATION_V1446_EPISTEMIC_REBUILD`).
 */
object KokohoSightingsStore {

    private const val DB_FILE_NAME = "sightings.db"
    const val MAX_SIGHTING_ROWS = 50_000
    const val MAX_MEMORY_SIGHTINGS = 2_500
    const val SIGHTING_WRITE_THROTTLE_MS = 60_000L
    const val SIGHTING_WRITE_THROTTLE_M = 50.0
    private const val BUCKET_30M_MS = 30 * 60_000L

    private val EPHEMERAL_TELEMETRY_PREFIXES = listOf(
        "uas:alt_ft_agl:",
        "uas:alt_m_agl:",
        "uas:hdg:",
        "air:alt_ft_msl:",
        "air:hdg:"
    )

    fun isEphemeralTelemetryFacet(facetKey: String): Boolean {
        val trimmed = facetKey.trim()
        if (trimmed.isEmpty()) return false
        return EPHEMERAL_TELEMETRY_PREFIXES.any { trimmed.startsWith(it, ignoreCase = true) }
    }

    data class EvidenceCatalogEntry(
        val facetKey: String,
        val semanticTitle: String,
        val semanticSubtitle: String,
        val modality: String,
        val tier: Int,
        val vendor: String? = null,
        val ssidOrAlpha: String? = null,
        val makeModel: String? = null,
        val agencyHint: String? = null,
        val ontologyTags: List<String> = emptyList(),
        val firstSeenMs: Long = 0L,
        val lastSeenMs: Long = 0L,
        val sightingCount: Int = 1
    )

    data class RelatedNeighborItem(
        val targetId: String,
        val isEntity: Boolean,
        val headline: String,
        val subtext: String,
        val hopDistance: Int,
        val relationKind: String,
        val sharedSightings: Int,
        val coPresenceLlr: Float,
        val kinematicCorr: Float,
        val lastSeenMs: Long
    )

    @Volatile
    private var db: SQLiteDatabase? = null

    @Volatile
    private var dbOwnerDir: String? = null

    @Volatile
    private var hydratedGen: Long = -1L

    private val catalogByFacet = ConcurrentHashMap<String, EvidenceCatalogEntry>()
    private val sightingsById = ConcurrentHashMap<String, KokohoGraphBridge.LocationSightingRecord>()
    private val relationsByPair = ConcurrentHashMap<String, KokohoGraphBridge.RelationEdgeRecord>()
    private val persistedCatalogStamps = ConcurrentHashMap<String, String>()
    private val persistedSightingStamps = ConcurrentHashMap<String, String>()
    private val persistedRelationStamps = ConcurrentHashMap<String, String>()
    private data class SightingThrottleMark(val lastWriteMs: Long, val lat: Double, val lon: Double)
    private val lastSightingWriteBySubjectCell = ConcurrentHashMap<String, SightingThrottleMark>()

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-sightings-io").apply { isDaemon = true }
    }

    private fun needsDbRefresh(): Boolean =
        db == null || db?.isOpen != true || hydratedGen != KokohoDatabaseV2.currentGeneration

    @Synchronized
    private fun ensureDb(context: Context): SQLiteDatabase? {
        val app = context.applicationContext ?: context
        val ownerDir = app.filesDir.absolutePath
        return runCatching {
            val opened = KokohoDatabaseV2.getDatabase(app) ?: return null
            val gen = KokohoDatabaseV2.currentGeneration
            if (db === opened && opened.isOpen && ownerDir == dbOwnerDir && hydratedGen == gen) {
                return opened
            }
            clearMapsInMemory()
            db = opened
            dbOwnerDir = ownerDir
            hydratedGen = gen
            hydrateFromDatabase(opened)
            opened
        }.getOrNull()
    }

    private fun clearMapsInMemory() {
        catalogByFacet.clear()
        sightingsById.clear()
        relationsByPair.clear()
        persistedCatalogStamps.clear()
        persistedSightingStamps.clear()
        persistedRelationStamps.clear()
        lastSightingWriteBySubjectCell.clear()
    }

    private fun enforceMemorySightingsCap() {
        if (sightingsById.size <= MAX_MEMORY_SIGHTINGS) return
        val excess = sightingsById.size - MAX_MEMORY_SIGHTINGS
        val oldest = sightingsById.values
            .sortedBy { it.seenEndMs }
            .take(excess)
        for (old in oldest) {
            sightingsById.remove(old.sightingId)
            persistedSightingStamps.remove(old.sightingId)
        }
    }

    internal fun memorySightingsCountForTest(): Int = sightingsById.size

    private fun hydrateFromDatabase(database: SQLiteDatabase) {
        runCatching {
            database.rawQuery(
                "SELECT facet_key, semantic_title, semantic_subtitle, modality, tier, vendor, ssid_or_alpha, make_model, agency_hint, ontology_tags_json, first_seen_ms, last_seen_ms, sighting_count FROM evidence_catalog",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val fk = c.getString(0) ?: continue
                    if (isEphemeralTelemetryFacet(fk)) continue
                    val entry = EvidenceCatalogEntry(
                        facetKey = fk,
                        semanticTitle = c.getString(1) ?: fk,
                        semanticSubtitle = c.getString(2) ?: "",
                        modality = c.getString(3) ?: "UNKNOWN",
                        tier = c.getInt(4),
                        vendor = if (c.isNull(5)) null else c.getString(5),
                        ssidOrAlpha = if (c.isNull(6)) null else c.getString(6),
                        makeModel = if (c.isNull(7)) null else c.getString(7),
                        agencyHint = if (c.isNull(8)) null else c.getString(8),
                        ontologyTags = parseStringList(c.getString(9)),
                        firstSeenMs = c.getLong(10),
                        lastSeenMs = c.getLong(11),
                        sightingCount = c.getInt(12).coerceAtLeast(1)
                    )
                    catalogByFacet[fk] = entry
                    persistedCatalogStamps[fk] = stampOfCatalog(entry)
                }
            }
            database.rawQuery(
                "SELECT sighting_id, subject_key, entity_uuid, facet_key, h3_res8, lat, lon, uncertainty_m, seen_start_ms, seen_end_ms, peak_signal_db, what_code, agency_code, supposition_pct, semantic_summary, co_present_facets_json, ontology_tags_json " +
                    "FROM location_sightings ORDER BY seen_end_ms DESC LIMIT $MAX_MEMORY_SIGHTINGS",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val sid = c.getString(0) ?: continue
                    val rec = KokohoGraphBridge.LocationSightingRecord(
                        sightingId = sid,
                        subjectKey = c.getString(1) ?: "",
                        entityUuid = if (c.isNull(2)) null else c.getString(2),
                        facetKey = if (c.isNull(3)) null else c.getString(3),
                        h3Res8 = c.getLong(4),
                        lat = c.getDouble(5),
                        lon = c.getDouble(6),
                        uncertaintyM = c.getDouble(7),
                        seenStartMs = c.getLong(8),
                        seenEndMs = c.getLong(9),
                        peakSignalDb = if (c.isNull(10)) null else c.getInt(10),
                        whatCode = c.getString(11) ?: "UNKNOWN",
                        agencyCode = c.getString(12) ?: "UNKNOWN",
                        suppositionPct = c.getInt(13),
                        semanticSummary = c.getString(14) ?: "",
                        coPresentFacets = parseStringList(c.getString(15)),
                        ontologyTags = parseStringList(c.getString(16))
                    )
                    sightingsById[sid] = rec
                    persistedSightingStamps[sid] = stampOfSighting(rec)
                }
            }
            database.rawQuery(
                "SELECT id_a, id_b, co_presence_llr, kinematic_corr, shared_sightings, last_seen_ms, last_h3_res8, relation_kind FROM emitter_relations",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val a = c.getString(0) ?: continue
                    val b = c.getString(1) ?: continue
                    val rel = KokohoGraphBridge.RelationEdgeRecord(
                        idA = a,
                        idB = b,
                        coPresenceLlr = c.getFloat(2),
                        kinematicCorr = c.getFloat(3),
                        sharedSightings = c.getInt(4).coerceAtLeast(1),
                        lastSeenMs = c.getLong(5),
                        lastH3Res8 = c.getLong(6),
                        relationKind = c.getString(7) ?: "CO_PRESENT"
                    )
                    val pk = "${rel.idA}|${rel.idB}"
                    relationsByPair[pk] = rel
                    persistedRelationStamps[pk] = stampOfRelation(rel)
                }
            }
        }
    }

    fun approxH3Res8(lat: Double, lon: Double): Long {
        val qLat = (lat * 240.0).roundToLong() and 0xFFFFFFFL
        val qLon = (lon * 240.0).roundToLong() and 0xFFFFFFFL
        return (0x08L shl 56) or (qLat shl 28) or qLon
    }

    fun canonicalFacetOrNodeKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("epistemic:", ignoreCase = true)) return ""
        if (trimmed.startsWith("entity:", ignoreCase = true)) {
            return "entity:${KokohoSignatures.normalizeEntityId(trimmed.substring(7))}"
        }
        if (trimmed.startsWith("kokoho:", ignoreCase = true)) {
            return "entity:${KokohoSignatures.normalizeEntityId(trimmed)}"
        }
        if (trimmed.startsWith("witness:", ignoreCase = true)) {
            return KokohoSignatures.canonicalWitnessFacetKey(trimmed)
        }
        KokohoSignatures.canonicalTpmsFacetKey(trimmed)?.let { return it }
        if (trimmed.startsWith("hw:mac:", ignoreCase = true)) {
            val mac = KokohoSignatures.normalizeMac(trimmed.substring(7))
            return if (mac.length == 17 && mac.count { it == ':' } == 5) {
                if (KokohoSignatures.isZebraCitationPrinter(mac, null, null)) "hw:kit:printer:$mac"
                else "hw:mac:${KokohoSignatures.routerRadioGroupKey(mac)}"
            } else {
                ""
            }
        }
        if (trimmed.startsWith("hw:kit:", ignoreCase = true)) {
            val canon = KokohoSignatures.canonicalFacetKey(trimmed)
            return if (canon.isNotEmpty()) canon else trimmed.lowercase(Locale.US)
        }
        if (trimmed.startsWith("uas:mac:", ignoreCase = true)) {
            return "uas:mac:${KokohoSignatures.normalizeMac(trimmed.substring(8))}"
        }
        if (trimmed.startsWith("rf:freq:", ignoreCase = true)) {
            val hz = trimmed.substring(8).substringBefore(':').trim()
            return "rf:freq:$hz"
        }
        if (trimmed.startsWith("rf:chan:", ignoreCase = true)) {
            val rest = trimmed.substring(8)
            val hz = rest.substringBefore(':')
            val nac = rest.substringAfter(':', "ANY").uppercase(Locale.US)
            return if (nac == "ANY" || nac.isEmpty()) "rf:freq:$hz" else "rf:chan:$hz:$nac"
        }
        if (trimmed.startsWith("p25:nac:", ignoreCase = true)) {
            return "p25:nac:${trimmed.substring(8).trim().uppercase(Locale.US)}"
        }
        if (trimmed.startsWith("p25:rid:", ignoreCase = true)) {
            return "p25:rid:${trimmed.substring(8).trim()}"
        }
        if (trimmed.startsWith("plate:", ignoreCase = true)) {
            return "plate:${trimmed.substring(6).trim().uppercase(Locale.US)}"
        }
        val maybeMac = KokohoSignatures.normalizeMac(trimmed)
        if (maybeMac.length == 17 && maybeMac.count { it == ':' } == 5 &&
            maybeMac.all { it == ':' || it in '0'..'9' || it in 'A'..'F' }
        ) {
            catalogByFacet.keys.firstOrNull { k ->
                k.startsWith("hw:kit:", ignoreCase = true) && k.endsWith(":$maybeMac", ignoreCase = true)
            }?.let { return it }
            val grp = "hw:mac:${KokohoSignatures.routerRadioGroupKey(maybeMac)}"
            if (catalogByFacet.containsKey(grp)) return grp
            return "hw:mac:$maybeMac"
        }
        return trimmed
    }

    private fun orderedRelationEndpoints(rawA: String, rawB: String): Pair<String, String>? {
        val a = canonicalFacetOrNodeKey(rawA)
        val b = canonicalFacetOrNodeKey(rawB)
        if (a.isEmpty() || b.isEmpty() || a == b) return null
        return if (a <= b) a to b else b to a
    }

    fun ingestEvaluation(
        context: Context?,
        delta: KokohoGraphBridge.GraphDelta?,
        threats: Collection<EvaluatedThreat>,
        nowMs: Long = System.currentTimeMillis(),
        synchronous: Boolean = false
    ) {
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null && needsDbRefresh()) {
            ensureDb(appCtx)
        }

        val dirtyCatalog = LinkedHashMap<String, EvidenceCatalogEntry>()
        val dirtySightings = LinkedHashMap<String, KokohoGraphBridge.LocationSightingRecord>()
        val dirtyRelations = LinkedHashMap<String, KokohoGraphBridge.RelationEdgeRecord>()

        fun putCatalogEntry(
            desc: KokohoGraphBridge.EvidenceDescriptor,
            seenAtMs: Long,
            incrementSighting: Boolean
        ) {
            if (isEphemeralTelemetryFacet(desc.facetKey)) return
            val canonKey = canonicalFacetOrNodeKey(desc.facetKey)
            if (canonKey.isEmpty() || canonKey.startsWith("entity:") || isEphemeralTelemetryFacet(canonKey)) return
            val ts = if (desc.lastSeenMs > 0L) desc.lastSeenMs else seenAtMs
            val prev = catalogByFacet[canonKey]
            val mergedTags = ((prev?.ontologyTags.orEmpty()) + desc.ontologyTags)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val confirmedCatalogAgency = KokohoWitnessStore.peekConfirmedAgencyInMemory(canonKey, null, null)
            val incomingHint = desc.agencyHint?.takeIf { it.isNotBlank() }
            val resolvedHint = confirmedCatalogAgency
                ?: incomingHint?.takeUnless {
                    (it.equals("UNKNOWN", ignoreCase = true) || it.equals("SUSPICIOUS", ignoreCase = true)) &&
                        KokohoWitnessStore.canonicalConfirmedAgencyCode(prev?.agencyHint) != null
                }
                ?: prev?.agencyHint
            val updated = EvidenceCatalogEntry(
                facetKey = canonKey,
                semanticTitle = desc.headline.ifBlank { prev?.semanticTitle ?: canonKey },
                semanticSubtitle = desc.subtext.ifBlank { prev?.semanticSubtitle ?: "" },
                modality = desc.modality.ifBlank { prev?.modality ?: "UNKNOWN" },
                tier = if (desc.tier > 0) desc.tier else (prev?.tier ?: 1),
                vendor = desc.vendor?.takeIf { it.isNotBlank() } ?: prev?.vendor,
                ssidOrAlpha = desc.ssidOrAlpha?.takeIf { it.isNotBlank() } ?: prev?.ssidOrAlpha,
                makeModel = desc.makeModel?.takeIf { it.isNotBlank() } ?: prev?.makeModel,
                agencyHint = resolvedHint,
                ontologyTags = mergedTags,
                firstSeenMs = if (prev != null && prev.firstSeenMs > 0L) min(prev.firstSeenMs, ts) else ts,
                lastSeenMs = max(prev?.lastSeenMs ?: 0L, ts),
                sightingCount = when {
                    prev == null -> 1
                    incrementSighting -> prev.sightingCount + 1
                    else -> prev.sightingCount
                }
            )
            catalogByFacet[canonKey] = updated
            val stamp = stampOfCatalog(updated)
            if (persistedCatalogStamps[canonKey] != stamp) {
                persistedCatalogStamps[canonKey] = stamp
                dirtyCatalog[canonKey] = updated
            }
        }

        fun putSighting(rec: KokohoGraphBridge.LocationSightingRecord): Boolean {
            if (!rec.lat.isFinite() || !rec.lon.isFinite() || (rec.lat == 0.0 && rec.lon == 0.0)) return false
            val effH3 = if (rec.h3Res8 != 0L) rec.h3Res8 else approxH3Res8(rec.lat, rec.lon)
            val normEntity = rec.entityUuid?.takeIf { it.isNotBlank() }?.let { KokohoSignatures.normalizeEntityId(it) }
            val normFacet = rec.facetKey?.takeIf { it.isNotBlank() }?.let { canonicalFacetOrNodeKey(it) }
            val normSubj = canonicalFacetOrNodeKey(rec.subjectKey).ifBlank {
                normEntity?.let { "entity:$it" } ?: normFacet ?: return false
            }
            val startMs = if (rec.seenStartMs > 0L) rec.seenStartMs else nowMs
            val endMs = max(startMs, if (rec.seenEndMs > 0L) rec.seenEndMs else startMs)
            val bucket = startMs / BUCKET_30M_MS
            val sid = rec.sightingId.ifBlank {
                KokohoPostureEngine.deterministicUuidV5("sighting:$normSubj:$effH3:$bucket")
            }
            val prev = sightingsById[sid]
            val isNewSighting = prev == null
            val mergedCoPresent = ((prev?.coPresentFacets.orEmpty()) + rec.coPresentFacets)
                .map { canonicalFacetOrNodeKey(it) }
                .filter { it.isNotEmpty() }
                .distinct()
            val mergedTags = ((prev?.ontologyTags.orEmpty()) + rec.ontologyTags)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val mergedPeak = when {
                prev?.peakSignalDb != null && rec.peakSignalDb != null -> max(prev.peakSignalDb, rec.peakSignalDb)
                rec.peakSignalDb != null -> rec.peakSignalDb
                else -> prev?.peakSignalDb
            }
            val confirmedSightingAgency = KokohoWitnessStore.peekConfirmedAgencyInMemory(
                emitterKey = normFacet ?: normSubj.takeUnless { it.startsWith("entity:") },
                mac = null,
                entityUuid = normEntity
            )
            val resolvedSightingAgency = confirmedSightingAgency
                ?: rec.agencyCode.takeIf { it.isNotBlank() && it != "UNKNOWN" }
                ?: prev?.agencyCode
                ?: "UNKNOWN"
            val resolvedSuppositionPct = if (confirmedSightingAgency != null) {
                100
            } else {
                max(prev?.suppositionPct ?: 0, rec.suppositionPct).coerceIn(1, 100)
            }
            val updated = KokohoGraphBridge.LocationSightingRecord(
                sightingId = sid,
                subjectKey = normSubj,
                entityUuid = normEntity ?: prev?.entityUuid,
                facetKey = normFacet ?: prev?.facetKey,
                h3Res8 = effH3,
                lat = if (prev != null && rec.uncertaintyM > prev.uncertaintyM) prev.lat else rec.lat,
                lon = if (prev != null && rec.uncertaintyM > prev.uncertaintyM) prev.lon else rec.lon,
                uncertaintyM = if (prev != null) min(prev.uncertaintyM, rec.uncertaintyM) else rec.uncertaintyM,
                seenStartMs = if (prev != null) min(prev.seenStartMs, startMs) else startMs,
                seenEndMs = if (prev != null) max(prev.seenEndMs, endMs) else endMs,
                peakSignalDb = mergedPeak,
                whatCode = rec.whatCode.takeIf { it.isNotBlank() && it != "UNKNOWN" } ?: prev?.whatCode ?: "UNKNOWN",
                agencyCode = resolvedSightingAgency,
                suppositionPct = resolvedSuppositionPct,
                semanticSummary = rec.semanticSummary.ifBlank { prev?.semanticSummary ?: "" },
                coPresentFacets = mergedCoPresent,
                ontologyTags = mergedTags
            )
            sightingsById[sid] = updated
            val throttleKey = "$normSubj:$effH3"
            val lastMark = lastSightingWriteBySubjectCell[throttleKey]
            val throttleAllowsWrite = lastMark == null ||
                (endMs - lastMark.lastWriteMs) >= SIGHTING_WRITE_THROTTLE_MS ||
                KokohoPostureEngine.haversineMeters(lastMark.lat, lastMark.lon, updated.lat, updated.lon) >= SIGHTING_WRITE_THROTTLE_M
            val stamp = stampOfSighting(updated)
            if (persistedSightingStamps[sid] != stamp && throttleAllowsWrite) {
                persistedSightingStamps[sid] = stamp
                dirtySightings[sid] = updated
                lastSightingWriteBySubjectCell[throttleKey] = SightingThrottleMark(endMs, updated.lat, updated.lon)
            }
            if (sightingsById.size > MAX_MEMORY_SIGHTINGS) {
                enforceMemorySightingsCap()
            }
            return isNewSighting
        }

        fun putRelation(
            rawA: String,
            rawB: String,
            llr: Float,
            kinCorr: Float,
            seenAtMs: Long,
            h3Res8: Long,
            kind: String,
            incrementShared: Boolean
        ) {
            val (a, b) = orderedRelationEndpoints(rawA, rawB) ?: return
            val pk = "$a|$b"
            val prev = relationsByPair[pk]
            val updated = KokohoGraphBridge.RelationEdgeRecord(
                idA = a,
                idB = b,
                coPresenceLlr = max(prev?.coPresenceLlr ?: 0f, llr),
                kinematicCorr = max(prev?.kinematicCorr ?: 0f, kinCorr),
                sharedSightings = when {
                    prev == null -> 1
                    incrementShared -> prev.sharedSightings + 1
                    else -> prev.sharedSightings
                },
                lastSeenMs = max(prev?.lastSeenMs ?: 0L, seenAtMs),
                lastH3Res8 = if (h3Res8 != 0L) h3Res8 else (prev?.lastH3Res8 ?: 0L),
                relationKind = kind.ifBlank { prev?.relationKind ?: "CO_PRESENT" }
            )
            relationsByPair[pk] = updated
            val stamp = stampOfRelation(updated)
            if (persistedRelationStamps[pk] != stamp) {
                persistedRelationStamps[pk] = stamp
                dirtyRelations[pk] = updated
            }
        }

        // 1. Ingest native Rust GraphDelta baked sightings & relations when present
        val bakedSightings = delta?.bakedSightings.orEmpty()
        for (bs in bakedSightings) {
            putSighting(bs)
        }
        for (br in delta?.bakedRelations.orEmpty()) {
            putRelation(
                rawA = br.idA,
                rawB = br.idB,
                llr = br.coPresenceLlr,
                kinCorr = br.kinematicCorr,
                seenAtMs = if (br.lastSeenMs > 0L) br.lastSeenMs else nowMs,
                h3Res8 = br.lastH3Res8,
                kind = br.relationKind,
                incrementShared = false
            )
        }

        // 2. Synthesize deterministic sightings, catalog descriptors, and co-presence relations for surfaced threats
        for (threat in threats) {
            val tLat = threat.lat ?: continue
            val tLon = threat.lon ?: continue
            if (!tLat.isFinite() || !tLon.isFinite()) continue
            if (KokohoEntityLedger.isAircraftRow(
                    threat.isAircraft,
                    threat.whatCode,
                    threat.derivedCard?.subjectKindHint,
                    threat.isDrone,
                    threat.evidenceSources.map { it.facetKey }
                )
            ) continue
            if (KokohoEntityLedger.isSuppressedFalsePositiveThreat(threat, forLedgerPersistence = false)) continue

            val entUuid = KokohoSignatures.normalizeEntityId(threat.uuid)
            val h3 = approxH3Res8(tLat, tLon)
            val seenTs = if (threat.updatedAtMs > 0L) threat.updatedAtMs else nowMs

            val descriptors: List<KokohoGraphBridge.EvidenceDescriptor> =
                if (!threat.derivedCard?.evidenceDescriptors.isNullOrEmpty()) {
                    threat.derivedCard!!.evidenceDescriptors
                } else {
                    threat.evidenceSources.map { badge ->
                        KokohoSignatures.describeEvidenceOntologically(appCtx, badge.facetKey, badge, null)
                            .toEvidenceDescriptor(
                                weight = badge.weight.toFloat(),
                                lastSeenMs = if (badge.lastSeenMs > 0L) badge.lastSeenMs else seenTs
                            )
                    }
                }

            val canonFacets = descriptors
                .filterNot { isEphemeralTelemetryFacet(it.facetKey) }
                .map { canonicalFacetOrNodeKey(it.facetKey) }
                .filter { it.isNotEmpty() && !it.startsWith("entity:") && !isEphemeralTelemetryFacet(it) }
                .distinct()

            val mergedOntologyTags = buildList {
                threat.derivedCard?.ontologyTags?.let { addAll(it) }
                threat.derivedCard?.derivedMake?.takeIf { it.isNotBlank() }?.let { mk ->
                    add(mk)
                    add("Equipped $mk")
                }
                threat.derivedCard?.derivedModel?.takeIf { it.isNotBlank() }?.let { add(it) }
                threat.derivedCard?.whatResolution?.takeIf { it.isNotBlank() }?.let { add(it) }
                threat.activePlate?.takeIf { it.isNotBlank() }?.let { add(it) }
                add(threat.agency.friendlyLabel)
                addAll(threat.capabilities)
                descriptors.forEach { addAll(it.ontologyTags) }
            }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

            val coPresentSummary = descriptors.map { it.headline }
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(" + ")
                .ifBlank { threat.label.ifBlank { threat.agency.friendlyLabel } }

            val isNewEntitySighting = putSighting(
                KokohoGraphBridge.LocationSightingRecord(
                    sightingId = "",
                    subjectKey = "entity:$entUuid",
                    entityUuid = entUuid,
                    facetKey = canonFacets.firstOrNull(),
                    h3Res8 = h3,
                    lat = tLat,
                    lon = tLon,
                    uncertaintyM = threat.uncertaintyRadiusM.toDouble().coerceAtLeast(10.0),
                    seenStartMs = seenTs,
                    seenEndMs = seenTs,
                    peakSignalDb = descriptors.mapNotNull { it.peakSignalDb }.maxOrNull(),
                    whatCode = threat.whatCode?.ifBlank { "EQUIPPED_VEHICLE" } ?: "EQUIPPED_VEHICLE",
                    agencyCode = threat.agency.id,
                    suppositionPct = threat.combinedConfidence,
                    semanticSummary = coPresentSummary,
                    coPresentFacets = canonFacets,
                    ontologyTags = mergedOntologyTags
                )
            )

            for (desc in descriptors) {
                if (isEphemeralTelemetryFacet(desc.facetKey)) continue
                val canonFk = canonicalFacetOrNodeKey(desc.facetKey)
                if (canonFk.isEmpty() || canonFk.startsWith("entity:") || isEphemeralTelemetryFacet(canonFk)) continue
                val isNewFacetSighting = putSighting(
                    KokohoGraphBridge.LocationSightingRecord(
                        sightingId = "",
                        subjectKey = canonFk,
                        entityUuid = entUuid,
                        facetKey = canonFk,
                        h3Res8 = h3,
                        lat = tLat,
                        lon = tLon,
                        uncertaintyM = threat.uncertaintyRadiusM.toDouble().coerceAtLeast(10.0),
                        seenStartMs = if (desc.lastSeenMs > 0L) min(desc.lastSeenMs, seenTs) else seenTs,
                        seenEndMs = max(desc.lastSeenMs, seenTs),
                        peakSignalDb = desc.peakSignalDb,
                        whatCode = threat.whatCode?.ifBlank { "EQUIPPED_VEHICLE" } ?: "EQUIPPED_VEHICLE",
                        agencyCode = threat.agency.id,
                        suppositionPct = threat.combinedConfidence,
                        semanticSummary = coPresentSummary,
                        coPresentFacets = canonFacets.filter { it != canonFk },
                        ontologyTags = (desc.ontologyTags + mergedOntologyTags).distinct()
                    )
                )
                putCatalogEntry(desc, seenTs, incrementSighting = isNewFacetSighting)
                putRelation(
                    rawA = "entity:$entUuid",
                    rawB = canonFk,
                    llr = (desc.weight * 4.0f).coerceAtLeast(1.0f),
                    kinCorr = if (desc.modality == "TPMS") 0.80f else 0.50f,
                    seenAtMs = seenTs,
                    h3Res8 = h3,
                    kind = "CONSTITUENT_OF",
                    incrementShared = isNewEntitySighting || isNewFacetSighting
                )
            }

            if (canonFacets.size >= 2) {
                for (i in canonFacets.indices) {
                    for (j in i + 1 until canonFacets.size) {
                        putRelation(
                            rawA = canonFacets[i],
                            rawB = canonFacets[j],
                            llr = 3.2f,
                            kinCorr = 0.75f,
                            seenAtMs = seenTs,
                            h3Res8 = h3,
                            kind = "CO_PRESENT",
                            incrementShared = isNewEntitySighting
                        )
                    }
                }
            }
        }

        if (appCtx == null || (dirtyCatalog.isEmpty() && dirtySightings.isEmpty() && dirtyRelations.isEmpty())) {
            return
        }

        val writeTask = Runnable {
            val database = ensureDb(appCtx) ?: return@Runnable
            runCatching {
                database.beginTransaction()
                try {
                    for (cat in dirtyCatalog.values) {
                        val cv = ContentValues().apply {
                            put("facet_key", cat.facetKey)
                            put("semantic_title", cat.semanticTitle)
                            put("semantic_subtitle", cat.semanticSubtitle)
                            put("modality", cat.modality)
                            put("tier", cat.tier)
                            if (cat.vendor != null) put("vendor", cat.vendor) else putNull("vendor")
                            if (cat.ssidOrAlpha != null) put("ssid_or_alpha", cat.ssidOrAlpha) else putNull("ssid_or_alpha")
                            if (cat.makeModel != null) put("make_model", cat.makeModel) else putNull("make_model")
                            if (cat.agencyHint != null) put("agency_hint", cat.agencyHint) else putNull("agency_hint")
                            put("ontology_tags_json", encodeStringList(cat.ontologyTags))
                            put("first_seen_ms", cat.firstSeenMs)
                            put("last_seen_ms", cat.lastSeenMs)
                            put("sighting_count", cat.sightingCount)
                        }
                        database.insertWithOnConflict("evidence_catalog", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    for (s in dirtySightings.values) {
                        val cv = ContentValues().apply {
                            put("sighting_id", s.sightingId)
                            put("subject_key", s.subjectKey)
                            if (s.entityUuid != null) put("entity_uuid", s.entityUuid) else putNull("entity_uuid")
                            if (s.facetKey != null) put("facet_key", s.facetKey) else putNull("facet_key")
                            put("h3_res8", s.h3Res8)
                            put("lat", s.lat)
                            put("lon", s.lon)
                            put("uncertainty_m", s.uncertaintyM)
                            put("seen_start_ms", s.seenStartMs)
                            put("seen_end_ms", s.seenEndMs)
                            if (s.peakSignalDb != null) put("peak_signal_db", s.peakSignalDb) else putNull("peak_signal_db")
                            put("what_code", s.whatCode)
                            put("agency_code", s.agencyCode)
                            put("supposition_pct", s.suppositionPct)
                            put("semantic_summary", s.semanticSummary)
                            put("co_present_facets_json", encodeStringList(s.coPresentFacets))
                            put("ontology_tags_json", encodeStringList(s.ontologyTags))
                        }
                        database.insertWithOnConflict("location_sightings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    for (r in dirtyRelations.values) {
                        val cv = ContentValues().apply {
                            put("id_a", r.idA)
                            put("id_b", r.idB)
                            put("co_presence_llr", r.coPresenceLlr)
                            put("kinematic_corr", r.kinematicCorr)
                            put("shared_sightings", r.sharedSightings)
                            put("last_seen_ms", r.lastSeenMs)
                            put("last_h3_res8", r.lastH3Res8)
                            put("relation_kind", r.relationKind)
                        }
                        database.insertWithOnConflict("emitter_relations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
            }
        }

        if (synchronous) {
            writeTask.run()
        } else {
            ioExecutor.execute(writeTask)
        }
    }

    fun sightingsForEntity(context: Context?, entityUuid: String): List<KokohoGraphBridge.LocationSightingRecord> {
        if (context != null && needsDbRefresh()) ensureDb(context)
        val normUuid = KokohoSignatures.normalizeEntityId(entityUuid)
        if (normUuid.isEmpty()) return emptyList()
        val subjEntity = "entity:$normUuid"
        val matching = sightingsById.values.filter { s ->
            s.subjectKey.equals(subjEntity, ignoreCase = true) ||
                s.entityUuid?.equals(normUuid, ignoreCase = true) == true
        }
        // Prefer entity-subject rows per (h3Res8, 30m bucket) so constituent facet rows don't duplicate the same sighting
        return matching
            .sortedWith(
                compareByDescending<KokohoGraphBridge.LocationSightingRecord> {
                    if (it.subjectKey.equals(subjEntity, ignoreCase = true)) 1 else 0
                }.thenByDescending { it.seenEndMs }
            )
            .distinctBy { "${it.h3Res8}:${it.seenStartMs / BUCKET_30M_MS}" }
            .sortedByDescending { it.seenEndMs }
    }

    fun sightingsForFacet(context: Context?, facetKey: String): List<KokohoGraphBridge.LocationSightingRecord> {
        if (context != null && needsDbRefresh()) ensureDb(context)
        val canon = canonicalFacetOrNodeKey(facetKey)
        if (canon.isEmpty()) return emptyList()
        val rawMac = facetKey.trim().removePrefix("hw:mac:").removePrefix("device:").let { KokohoSignatures.normalizeMac(it) }
        val groupKey = if (rawMac.length == 17 && rawMac.count { it == ':' } == 5) {
            "hw:mac:${KokohoSignatures.routerRadioGroupKey(rawMac)}"
        } else null
        return sightingsById.values
            .filter { s ->
                s.subjectKey.equals(canon, ignoreCase = true) ||
                    s.facetKey?.equals(canon, ignoreCase = true) == true ||
                    (groupKey != null && (s.subjectKey.equals(groupKey, ignoreCase = true) || s.facetKey?.equals(groupKey, ignoreCase = true) == true)) ||
                    s.coPresentFacets.any {
                        it.equals(canon, ignoreCase = true) || (groupKey != null && it.equals(groupKey, ignoreCase = true))
                    }
            }
            .sortedWith(
                compareByDescending<KokohoGraphBridge.LocationSightingRecord> {
                    if (it.subjectKey.equals(canon, ignoreCase = true)) 1 else 0
                }.thenByDescending { it.seenEndMs }
            )
            .distinctBy { "${it.h3Res8}:${it.seenStartMs / BUCKET_30M_MS}" }
            .sortedByDescending { it.seenEndMs }
    }

    fun evidenceEntry(context: Context?, facetKey: String): EvidenceCatalogEntry? {
        if (context != null && needsDbRefresh()) ensureDb(context)
        val canon = canonicalFacetOrNodeKey(facetKey)
        catalogByFacet[canon]?.let { return it }
        val rawClean = facetKey.trim()
        return catalogByFacet.values.firstOrNull { entry ->
            entry.facetKey.equals(rawClean, ignoreCase = true) ||
                entry.facetKey.endsWith(":${KokohoSignatures.normalizeMac(rawClean)}", ignoreCase = true)
        }
    }

    fun allCatalogEntries(context: Context?): List<EvidenceCatalogEntry> {
        if (context != null && needsDbRefresh()) ensureDb(context)
        return catalogByFacet.values.sortedByDescending { it.lastSeenMs }
    }

    fun relatedNeighborhood(
        context: Context?,
        idOrFacet: String,
        maxHops: Int = 2
    ): List<RelatedNeighborItem> {
        if (context != null && needsDbRefresh()) ensureDb(context)
        val rootKey = if (idOrFacet.startsWith("entity:", ignoreCase = true) || idOrFacet.startsWith("kokoho:", ignoreCase = true)) {
            "entity:${KokohoSignatures.normalizeEntityId(idOrFacet.removePrefix("entity:"))}"
        } else {
            val maybeEnt = if (context != null) KokohoPostureEngine.findThreatByUuid(context, idOrFacet) else null
            if (maybeEnt != null && !idOrFacet.contains(':')) {
                "entity:${maybeEnt.uuid}"
            } else {
                canonicalFacetOrNodeKey(idOrFacet)
            }
        }
        if (rootKey.isEmpty()) return emptyList()

        val adjacency = HashMap<String, MutableList<Pair<String, KokohoGraphBridge.RelationEdgeRecord>>>()
        for (rel in relationsByPair.values) {
            adjacency.getOrPut(rel.idA) { mutableListOf() }.add(rel.idB to rel)
            adjacency.getOrPut(rel.idB) { mutableListOf() }.add(rel.idA to rel)
        }

        val visitedHops = HashMap<String, Int>()
        val bestEdgeByNode = HashMap<String, KokohoGraphBridge.RelationEdgeRecord>()
        val queue = ArrayDeque<Pair<String, Int>>()
        visitedHops[rootKey] = 0
        queue.addLast(rootKey to 0)

        while (queue.isNotEmpty()) {
            val (curr, depth) = queue.removeFirst()
            if (depth >= maxHops) continue
            for ((neighbor, edge) in adjacency[curr].orEmpty()) {
                val nextDepth = depth + 1
                val prevDepth = visitedHops[neighbor]
                if (prevDepth == null || nextDepth < prevDepth) {
                    visitedHops[neighbor] = nextDepth
                    bestEdgeByNode[neighbor] = edge
                    queue.addLast(neighbor to nextDepth)
                } else if (prevDepth == nextDepth) {
                    val existing = bestEdgeByNode[neighbor]
                    if (existing == null || edge.sharedSightings > existing.sharedSightings || edge.coPresenceLlr > existing.coPresenceLlr) {
                        bestEdgeByNode[neighbor] = edge
                    }
                }
            }
        }

        val results = ArrayList<RelatedNeighborItem>()
        for ((nodeKey, hop) in visitedHops) {
            if (hop <= 0 || nodeKey == rootKey) continue
            val edge = bestEdgeByNode[nodeKey] ?: continue
            val isEnt = nodeKey.startsWith("entity:", ignoreCase = true)
            if (isEnt) {
                val entUuid = nodeKey.substringAfter("entity:")
                val threat = if (context != null) KokohoPostureEngine.findThreatByUuid(context, entUuid) else null
                val headline = threat?.label?.takeIf { it.isNotBlank() }
                    ?: sightingsForEntity(context, entUuid).firstOrNull()?.semanticSummary?.takeIf { it.isNotBlank() }
                    ?: "Entity ${entUuid.take(8)}"
                val subtext = listOfNotNull(
                    threat?.agency?.friendlyLabel,
                    "${edge.sharedSightings}x shared",
                    if (hop > 1) "$hop-hop linked" else "Direct link"
                ).joinToString(" · ")
                results += RelatedNeighborItem(
                    targetId = entUuid,
                    isEntity = true,
                    headline = headline,
                    subtext = subtext,
                    hopDistance = hop,
                    relationKind = edge.relationKind,
                    sharedSightings = edge.sharedSightings,
                    coPresenceLlr = edge.coPresenceLlr,
                    kinematicCorr = edge.kinematicCorr,
                    lastSeenMs = edge.lastSeenMs
                )
            } else {
                val cat = catalogByFacet[nodeKey]
                val onto = if (cat == null) {
                    KokohoSignatures.describeEvidenceOntologically(context, nodeKey, null, null)
                } else null
                val headline = cat?.semanticTitle ?: onto?.headline ?: nodeKey
                val baseSub = cat?.semanticSubtitle ?: onto?.subtext ?: nodeKey
                val subtext = listOfNotNull(
                    baseSub.takeIf { it.isNotBlank() },
                    "${edge.sharedSightings}x co-present",
                    if (hop > 1) "$hop-hop" else null
                ).joinToString(" · ")
                results += RelatedNeighborItem(
                    targetId = nodeKey,
                    isEntity = false,
                    headline = headline,
                    subtext = subtext,
                    hopDistance = hop,
                    relationKind = edge.relationKind,
                    sharedSightings = edge.sharedSightings,
                    coPresenceLlr = edge.coPresenceLlr,
                    kinematicCorr = edge.kinematicCorr,
                    lastSeenMs = edge.lastSeenMs
                )
            }
        }

        return results.sortedWith(
            compareBy<RelatedNeighborItem> { it.hopDistance }
                .thenByDescending { if (it.isEntity) 1 else 0 }
                .thenByDescending { it.sharedSightings }
                .thenByDescending { it.coPresenceLlr }
                .thenByDescending { it.lastSeenMs }
        )
    }

    fun searchCatalogAndSightings(context: Context?, tokens: List<String>): List<EvidenceCatalogEntry> {
        if (context != null && needsDbRefresh()) ensureDb(context)
        val cleanTokens = tokens.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }
        if (cleanTokens.isEmpty()) {
            return catalogByFacet.values.sortedByDescending { it.lastSeenMs }
        }
        return catalogByFacet.values
            .filter { entry ->
                val sightingsForEntry = sightingsById.values.filter {
                    it.facetKey == entry.facetKey || it.subjectKey == entry.facetKey
                }
                cleanTokens.all { tok ->
                    "device".contains(tok) ||
                        entry.semanticTitle.lowercase(Locale.US).contains(tok) ||
                        entry.semanticSubtitle.lowercase(Locale.US).contains(tok) ||
                        entry.facetKey.lowercase(Locale.US).contains(tok) ||
                        entry.modality.lowercase(Locale.US).contains(tok) ||
                        entry.vendor?.lowercase(Locale.US)?.contains(tok) == true ||
                        entry.ssidOrAlpha?.lowercase(Locale.US)?.contains(tok) == true ||
                        entry.makeModel?.lowercase(Locale.US)?.contains(tok) == true ||
                        entry.agencyHint?.lowercase(Locale.US)?.contains(tok) == true ||
                        entry.ontologyTags.any { it.lowercase(Locale.US).contains(tok) } ||
                        sightingsForEntry.any { s ->
                            s.semanticSummary.lowercase(Locale.US).contains(tok) ||
                                s.agencyCode.lowercase(Locale.US).contains(tok) ||
                                s.whatCode.lowercase(Locale.US).contains(tok) ||
                                s.ontologyTags.any { it.lowercase(Locale.US).contains(tok) }
                        }
                }
            }
            .sortedWith(
                compareByDescending<EvidenceCatalogEntry> { it.sightingCount }
                    .thenByDescending { it.lastSeenMs }
            )
    }

    fun applyConfirmedAgencyInMemory(
        context: Context?,
        entityUuid: String?,
        expandedFacets: Set<String>,
        agencyCode: String
    ) {
        if (context != null && needsDbRefresh()) ensureDb(context)
        val normUuid = entityUuid?.takeIf { it.isNotBlank() }?.let { KokohoSignatures.normalizeEntityId(it) }
        val entitySubj = normUuid?.let { "entity:$it" }
        val upperFacets = expandedFacets.map { it.trim().uppercase(Locale.US) }.filter { it.isNotEmpty() }.toSet()
        if (normUuid == null && upperFacets.isEmpty()) return

        for ((sid, s) in sightingsById.entries.toList()) {
            val matchEntity = normUuid != null && (
                s.entityUuid?.equals(normUuid, ignoreCase = true) == true ||
                    s.subjectKey.equals(entitySubj, ignoreCase = true)
                )
            val matchFacet = !matchEntity && upperFacets.isNotEmpty() && (
                s.facetKey?.trim()?.uppercase(Locale.US) in upperFacets ||
                    s.subjectKey.trim().uppercase(Locale.US) in upperFacets ||
                    s.facetKey?.let { canonicalFacetOrNodeKey(it).uppercase(Locale.US) in upperFacets } == true ||
                    canonicalFacetOrNodeKey(s.subjectKey).uppercase(Locale.US) in upperFacets
                )
            if (matchEntity || matchFacet) {
                val updated = s.copy(
                    agencyCode = agencyCode,
                    suppositionPct = 100
                )
                sightingsById[sid] = updated
                persistedSightingStamps[sid] = stampOfSighting(updated)
            }
        }

        if (upperFacets.isNotEmpty()) {
            for ((fk, entry) in catalogByFacet.entries.toList()) {
                val fkUp = fk.trim().uppercase(Locale.US)
                val canonUp = canonicalFacetOrNodeKey(fk).uppercase(Locale.US)
                val matchCat = fkUp in upperFacets ||
                    canonUp in upperFacets ||
                    KokohoWitnessStore.expandConfirmedHardwareKeys(listOf(fk), null)
                        .any { it.uppercase(Locale.US) in upperFacets }
                if (matchCat) {
                    val updated = entry.copy(agencyHint = agencyCode)
                    catalogByFacet[fk] = updated
                    persistedCatalogStamps[fk] = stampOfCatalog(updated)
                }
            }
        }
    }

    fun evictDisconfirmed(context: Context?, uuids: Collection<String>) {
        if (uuids.isEmpty()) return
        val normSet = uuids.map { KokohoSignatures.normalizeEntityId(it) }.filter { it.isNotEmpty() }.toSet()
        if (normSet.isEmpty()) return
        val removedSightingIds = sightingsById.values
            .filter { it.entityUuid in normSet || it.subjectKey.removePrefix("entity:") in normSet }
            .map { it.sightingId }
        for (sid in removedSightingIds) {
            sightingsById.remove(sid)
            persistedSightingStamps.remove(sid)
        }
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null && removedSightingIds.isNotEmpty()) {
            ioExecutor.execute {
                val database = ensureDb(appCtx) ?: return@execute
                runCatching {
                    database.beginTransaction()
                    try {
                        for (sid in removedSightingIds) {
                            database.execSQL("DELETE FROM location_sightings WHERE sighting_id = ?", arrayOf(sid))
                        }
                        database.setTransactionSuccessful()
                    } finally {
                        database.endTransaction()
                    }
                }
            }
        }
    }

    fun clearAll(context: Context? = null, synchronous: Boolean = false) {
        clearMapsInMemory()
        val appCtx = context?.applicationContext ?: context
        val clearTask = Runnable {
            val targetDb = if (appCtx != null) ensureDb(appCtx) else db
            runCatching {
                targetDb?.execSQL("DELETE FROM evidence_catalog")
                targetDb?.execSQL("DELETE FROM location_sightings")
                targetDb?.execSQL("DELETE FROM emitter_relations")
            }
            clearMapsInMemory()
        }
        if (synchronous) {
            runCatching { ioExecutor.submit(clearTask).get(5, TimeUnit.SECONDS) }
                .onFailure { clearTask.run() }
        } else {
            ioExecutor.execute(clearTask)
        }
    }

    fun flushForTest() {
        runCatching { ioExecutor.submit {}.get(5, TimeUnit.SECONDS) }
    }

    fun simulateProcessRestartForTest(context: Context? = null) {
        flushForTest()
        synchronized(this) {
            clearMapsInMemory()
            val opened = if (context != null) ensureDb(context) else db
            if (opened != null && opened.isOpen) {
                hydrateFromDatabase(opened)
            }
        }
    }

    private fun stampOfCatalog(c: EvidenceCatalogEntry): String =
        "${c.semanticTitle}|${c.semanticSubtitle}|${c.modality}|${c.tier}|${c.vendor}|${c.ssidOrAlpha}|${c.makeModel}|${c.agencyHint}|${c.lastSeenMs}|${c.sightingCount}|${c.ontologyTags.size}"

    private fun stampOfSighting(s: KokohoGraphBridge.LocationSightingRecord): String =
        "${s.subjectKey}|${s.entityUuid}|${s.facetKey}|${s.h3Res8}|${s.lat}|${s.lon}|${s.uncertaintyM}|${s.seenStartMs}|${s.seenEndMs}|${s.peakSignalDb}|${s.whatCode}|${s.agencyCode}|${s.suppositionPct}|${s.semanticSummary}|${s.coPresentFacets.size}|${s.ontologyTags.size}"

    private fun stampOfRelation(r: KokohoGraphBridge.RelationEdgeRecord): String =
        "${r.coPresenceLlr}|${r.kinematicCorr}|${r.sharedSightings}|${r.lastSeenMs}|${r.lastH3Res8}|${r.relationKind}"

    private fun encodeStringList(items: List<String>): String =
        JSONArray().apply { items.forEach { put(it) } }.toString()

    private fun parseStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it)?.takeIf { s -> s.isNotBlank() } }
        }.getOrDefault(emptyList())
    }
}
