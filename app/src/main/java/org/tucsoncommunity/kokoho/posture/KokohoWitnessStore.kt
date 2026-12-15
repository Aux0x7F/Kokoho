package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.sdr.FreqNames
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import org.tucsoncommunity.kokoho.util.Units
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs
import kotlin.math.roundToInt
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapConfirmationFilter
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.SuspicionFeedbackRecord
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.prefsIoExecutor
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isSynchronousTestEnv
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.talkgroups
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.suspicionFeedbackRevision
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.ensureLoaded
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapConfirmedEnabled
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapUnconfirmedEnabled
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapDetectionsEnabled
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeMac
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.routerRadioGroupKey
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.hasConfirmingReport

/**
 * Witness Report for a specific agent/unit (`targetKey` or `entityUuid`).
 * Submissions start as `PENDING` manual review and become `APPROVED` after server moderation.
 */
data class WitnessReportRecord(
    val targetKey: String,
    val entityUuid: String? = null,
    val agencyCode: String = "DHS_ICE",
    val department: String = "",
    val badgeNumber: String = "",
    val agentName: String = "",
    val vehicleNumber: String = "",
    val notes: String = "",
    val photoDataUrl: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val status: String = "APPROVED",
    /** Canonical v2: `"SIGHTING"`, `"FALSE_POSITIVE"`, or `"FEEDBACK"` (accepts legacy `"LE"` / `"BUG"`). */
    val reportKind: String = "SIGHTING",
    /** `"AGENT"`, `"VEHICLE"`, `"ACCESSORY"`, `"DEVICE"`, or `"FEEDBACK"` */
    val subjectKind: String = "AGENT",
    val personId: String? = null,
    val titleOrRole: String = "",
    val email: String = "",
    val phone: String = "",
    val suiteOrAddress: String = "",
    val managedBy: String = "",
    val plateNumber: String = "",
    val plateState: String = "AZ",
    val partialPlate: Boolean = false,
    val vehicleColor: String = "",
    val vehicleBodyType: String = "",
    val vehicleMake: String = "",
    val vehicleModel: String = "",
    val vehicleVersion: String = "",
    val vehicleYear: String = "",
    val icaoType: String = "",
    val ownerName: String = "",
    val callsign: String = "",
    val customTags: List<String>? = null,
    val agencyPills: List<String>? = null,
    val suspicionRating: Double? = null,
    val confidencePct: Int = 85,
    val vehicleDescription: String = "",
    val accessoryKind: String = "",
    val photoDataUrls: List<String>? = null,
    val locationMode: String = "",
    val location: String = "",
    val lat: Double? = null,
    val lon: Double? = null,
    val nearbySignals: List<RecentSignalRingBuffer.NearbySignalDto>? = null,
    val verificationBasis: String? = null,
    val packetSnapshotJson: String? = null
) {
    val isApproved: Boolean
        get() = status.isBlank() || status.equals("APPROVED", ignoreCase = true)

    val isSighting: Boolean
        get() = reportKind.equals("SIGHTING", ignoreCase = true) || reportKind.equals("LE", ignoreCase = true)

    val isFeedback: Boolean
        get() = reportKind.equals("FEEDBACK", ignoreCase = true) || reportKind.equals("BUG", ignoreCase = true)

    fun allPhotos(): List<String> {
        val list = ArrayList<String>()
        photoDataUrls?.filter { it.isNotBlank() }?.let { list.addAll(it) }
        if (!photoDataUrl.isNullOrBlank() && photoDataUrl !in list) {
            list.add(0, photoDataUrl)
        }
        return list
    }
}


/**
 * Canonical single-source facet authority record stored in `KokohoWitnessStore.confirmedFacetAuthority`
 * and persisted in `confirmed_facet_authority_v2`.
 */
data class ConfirmedFacetAuthorityRecord(
    val facetKey: String,
    val agencyCode: String,
    val verdict: String = "CONFIRMED",
    val ruleId: String = "",
    val identityScope: String = "",
    val entityContinuity: String = "SAME_ENTITY",
    val crossLinkMode: String = "NONE",
    val entityUuid: String = "",
    val updatedAtMs: Long = 0L
) {
    val isConfirmed: Boolean
        get() = verdict.equals("CONFIRMED", ignoreCase = true)

    val isExonerated: Boolean
        get() = verdict.equals("EXONERATED", ignoreCase = true) ||
            verdict.equals("FALSE_POSITIVE", ignoreCase = true)

    val isSameEntity: Boolean
        get() = entityContinuity.equals("SAME_ENTITY", ignoreCase = true)

    val isPlateMountRelational: Boolean
        get() = crossLinkMode.equals("PLATE_MOUNT_RELATIONAL", ignoreCase = true) ||
            identityScope.equals("PLATE", ignoreCase = true)

    internal fun priorityRank(): Int = when {
        identityScope.equals("PLATE", ignoreCase = true) -> 1
        isSameEntity -> 0
        else -> 2
    }
}

/**
 * Local custody for witness reports, photo file spilling/resolution, confirmed hardware facets,
 * custom entity overrides (whitelist/watch/labels), and graded suspicion feedback.
 */
object KokohoWitnessStore {
    private const val KEY_WHITELISTED_ENTITIES = "whitelisted_entities"
    private const val KEY_WATCHED_ENTITIES = "watched_entities"
    private const val KEY_CUSTOM_ENTITY_PREFIX = "custom_entity_label_"
    private const val KEY_WITNESS_REPORTS_JSON = "witness_reports_json"
    private const val WITNESS_PHOTOS_DIR = "witness_photos"
    private const val WITNESS_PHOTO_FILE_PREFIX = "file:witness_photos/"
    private const val KEY_CONFIRMED_FACET_AUTHORITY_V2 = "confirmed_facet_authority_v2"
    private const val KEY_LEGACY_CONFIRMED_EVIDENCE_FACETS = "confirmed_evidence_facets_v1"
    private const val KEY_LEGACY_CONFIRMED_EVIDENCE_V1 = "confirmed_evidence_v1"
    private const val KEY_LEGACY_CONFIRMED_FACET_AGENCY = "confirmed_facet_agency_v1"

    @Volatile
    internal var witnessCache: MutableMap<String, WitnessReportRecord> = mutableMapOf()

    @Volatile
    internal var witnessCacheLoaded = false

    /** Single canonical in-memory facet authority map keyed by normalized lowercase `facet_key_norm`. */
    internal val confirmedFacetAuthority: java.util.concurrent.ConcurrentHashMap<String, ConfirmedFacetAuthorityRecord> =
        java.util.concurrent.ConcurrentHashMap()

    /** Thin backward-compatible read-only facade backed by [confirmedFacetAuthority]. */
    internal val confirmedEvidenceFacets: Set<String>
        get() {
            val out = LinkedHashSet<String>()
            for (rec in confirmedFacetAuthority.values) {
                if (!rec.isConfirmed) continue
                out += rec.facetKey
                if (rec.entityUuid.isNotBlank() && rec.isSameEntity) {
                    out += "entity:${rec.entityUuid}"
                }
            }
            return out
        }

    /** Thin backward-compatible read-only facade backed by [confirmedFacetAuthority]. */
    internal val confirmedFacetAgency: Map<String, String>
        get() {
            val out = LinkedHashMap<String, String>()
            for (rec in confirmedFacetAuthority.values) {
                if (!rec.isConfirmed || rec.agencyCode.isBlank()) continue
                out[rec.facetKey] = rec.agencyCode
                if (rec.entityUuid.isNotBlank() && rec.isSameEntity) {
                    out["entity:${rec.entityUuid}"] = rec.agencyCode
                }
            }
            return out
        }

    private val whitelistedEntitiesCache: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val watchedEntitiesCache: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var whitelistedLoaded = false
    @Volatile private var watchedLoaded = false

    fun isConfirmedHardwareFacet(facetKey: String): Boolean {
        val trimmed = facetKey.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("entity:", ignoreCase = true)) {
            val normEnt = normalizeEntityId(trimmed.substring(7))
            if (normEnt.isEmpty()) return false
            return lookupConfirmedAuthorityForFacets(null, emptyList(), null, normEnt) != null
        }
        return lookupConfirmedAuthorityForFacets(null, listOf(trimmed), null, null) != null
    }

    internal fun clearInMemoryCaches() {
        witnessCache.clear()
        witnessCacheLoaded = false
        suspicionFeedbackCache.clear()
        suspicionFeedbackLoaded = false
        confirmedFacetAuthority.clear()
        whitelistedEntitiesCache.clear()
        watchedEntitiesCache.clear()
        whitelistedLoaded = false
        watchedLoaded = false
    }

    fun clearForTest(context: Context? = null) {
        clearInMemoryCaches()
        if (context != null) {
            KokohoPrefsStore.settings(context).edit {
                remove(KEY_CONFIRMED_FACET_AUTHORITY_V2)
                remove(KEY_LEGACY_CONFIRMED_EVIDENCE_FACETS)
                remove(KEY_LEGACY_CONFIRMED_EVIDENCE_V1)
                remove(KEY_LEGACY_CONFIRMED_FACET_AGENCY)
            }
        }
    }

    // ---- Local-Only Entity Overrides & Witness Reports ----

    fun normalizeEntityId(rawId: String): String {
        var cur = rawId.trim()
        var strippedWitness = false
        while (true) {
            when {
                cur.startsWith("kokoho:", ignoreCase = true) -> cur = cur.substring(7).trim()
                cur.startsWith("witness:point:", ignoreCase = true) -> {
                    cur = cur.substring(14).trim()
                    strippedWitness = true
                }
                cur.startsWith("witness:", ignoreCase = true) -> {
                    cur = cur.substring(8).trim()
                    strippedWitness = true
                }
                else -> break
            }
        }
        val isUuidHex = cur.length == 36 && cur.count { it == '-' } == 4 &&
            cur.all { it == '-' || it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        return if (strippedWitness || isUuidHex) cur.lowercase(java.util.Locale.US) else cur
    }

    fun canonicalWitnessFacetKey(rawId: String): String {
        val core = normalizeEntityId(rawId).lowercase(java.util.Locale.US)
        return if (core.isEmpty()) "witness:" else "witness:$core"
    }

    fun spillWitnessPhotoIfInline(context: Context, rawPhoto: String?): String? {
        if (rawPhoto.isNullOrBlank()) return rawPhoto
        val trimmed = rawPhoto.trim()
        if (trimmed.startsWith("file:", ignoreCase = true)) return trimmed
        if (!trimmed.startsWith("data:", ignoreCase = true) && trimmed.length <= 512) {
            return trimmed
        }
        return runCatching {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val bytes = trimmed.toByteArray(Charsets.UTF_8)
            val digest = md.digest(bytes)
            val shaHex = buildString(64) {
                for (b in digest) {
                    append("%02x".format(b))
                }
            }
            val dir = java.io.File(context.filesDir, WITNESS_PHOTOS_DIR)
            if (!dir.exists()) dir.mkdirs()
            val outFile = java.io.File(dir, "$shaHex.dat")
            if (!outFile.exists() || outFile.length() == 0L) {
                java.io.FileOutputStream(outFile).use { fos ->
                    fos.write(bytes)
                }
            }
            "$WITNESS_PHOTO_FILE_PREFIX$shaHex.dat"
        }.getOrDefault(trimmed)
    }

    fun resolveWitnessPhotoDataUrl(context: Context, rawRef: String?): String? {
        if (rawRef.isNullOrBlank()) return null
        val trimmed = rawRef.trim()
        if (!trimmed.startsWith("file:", ignoreCase = true)) return trimmed
        return runCatching {
            val relPath = trimmed.substringAfter(':').trim().removePrefix("/").removePrefix("\\")
            val baseDir = java.io.File(context.filesDir, WITNESS_PHOTOS_DIR).canonicalFile
            val target = java.io.File(context.filesDir, relPath).canonicalFile
            if (!target.path.startsWith(baseDir.path) || !target.isFile) return@runCatching null
            target.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    internal fun spillWitnessReportPhotosForV2(context: Context, report: WitnessReportRecord): WitnessReportRecord =
        spillWitnessReportPhotos(context, report)

    internal fun parseWitnessReportsForV2Migration(context: Context, raw: String): List<WitnessReportRecord> =
        runCatching { parseWitnessReportsRaw(context, raw).first }.getOrDefault(emptyList())

    private fun spillWitnessReportPhotos(context: Context, report: WitnessReportRecord): WitnessReportRecord {
        val spilledPrimary = spillWitnessPhotoIfInline(context, report.photoDataUrl)
        val spilledUrls = report.photoDataUrls
            ?.mapNotNull { u -> spillWitnessPhotoIfInline(context, u)?.takeIf { it.isNotBlank() } }
            ?.distinct()
            ?.takeIf { it.isNotEmpty() }
        return if (spilledPrimary == report.photoDataUrl && spilledUrls == report.photoDataUrls) {
            report
        } else {
            report.copy(
                photoDataUrl = spilledPrimary,
                photoDataUrls = spilledUrls
            )
        }
    }

    private fun streamParseWitnessReportsJson(context: Context, rawJson: String): List<WitnessReportRecord> {
        val out = ArrayList<WitnessReportRecord>()
        val smallGson = Gson()
        com.google.gson.stream.JsonReader(java.io.StringReader(rawJson)).use { reader ->
            reader.strictness = com.google.gson.Strictness.LENIENT
            if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_ARRAY) return emptyList()
            reader.beginArray()
            while (reader.hasNext()) {
                if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    continue
                }
                reader.beginObject()
                var targetKey = ""
                var entityUuid: String? = null
                var agencyCode = "DHS_ICE"
                var department = ""
                var badgeNumber = ""
                var agentName = ""
                var vehicleNumber = ""
                var notes = ""
                var photoDataUrl: String? = null
                var updatedAtMs = 0L
                var status = "APPROVED"
                var reportKind = "SIGHTING"
                var subjectKind = "AGENT"
                var personId: String? = null
                var titleOrRole = ""
                var email = ""
                var phone = ""
                var suiteOrAddress = ""
                var managedBy = ""
                var plateNumber = ""
                var plateState = "AZ"
                var partialPlate = false
                var vehicleColor = ""
                var vehicleBodyType = ""
                var vehicleMake = ""
                var vehicleModel = ""
                var vehicleVersion = ""
                var vehicleYear = ""
                var icaoType = ""
                var ownerName = ""
                var callsign = ""
                var confidencePct = 85
                var vehicleDescription = ""
                var accessoryKind = ""
                var photoDataUrls: List<String>? = null
                var lat: Double? = null
                var lon: Double? = null
                var nearbySignals: List<RecentSignalRingBuffer.NearbySignalDto>? = null
                var verificationBasis: String? = null
                var packetSnapshotJson: String? = null

                fun nextNullableString(): String? =
                    if (reader.peek() == com.google.gson.stream.JsonToken.NULL) {
                        reader.nextNull()
                        null
                    } else {
                        reader.nextString()
                    }

                fun nextNullableDouble(): Double? =
                    if (reader.peek() == com.google.gson.stream.JsonToken.NULL) {
                        reader.nextNull()
                        null
                    } else {
                        runCatching { reader.nextDouble() }.getOrNull()
                    }

                while (reader.hasNext()) {
                    val name = reader.nextName()
                    if (reader.peek() == com.google.gson.stream.JsonToken.NULL) {
                        reader.nextNull()
                        continue
                    }
                    when (name) {
                        "targetKey", "target_key" -> targetKey = nextNullableString().orEmpty()
                        "entityUuid", "entity_uuid" -> entityUuid = nextNullableString()
                        "agencyCode", "agency_code" -> agencyCode = nextNullableString().orEmpty().ifBlank { "DHS_ICE" }
                        "department" -> department = nextNullableString().orEmpty()
                        "badgeNumber", "badge_number" -> badgeNumber = nextNullableString().orEmpty()
                        "agentName", "agent_name" -> agentName = nextNullableString().orEmpty()
                        "vehicleNumber", "vehicle_number" -> vehicleNumber = nextNullableString().orEmpty()
                        "notes" -> notes = nextNullableString().orEmpty()
                        "photoDataUrl", "photo_data_url" -> {
                            photoDataUrl = spillWitnessPhotoIfInline(context, nextNullableString())
                        }
                        "photoDataUrls", "photo_data_urls" -> {
                            if (reader.peek() == com.google.gson.stream.JsonToken.BEGIN_ARRAY) {
                                val urls = ArrayList<String>()
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    if (reader.peek() == com.google.gson.stream.JsonToken.NULL) {
                                        reader.nextNull()
                                    } else {
                                        val spilled = spillWitnessPhotoIfInline(context, reader.nextString())
                                        if (!spilled.isNullOrBlank()) urls += spilled
                                    }
                                }
                                reader.endArray()
                                photoDataUrls = urls.distinct().takeIf { it.isNotEmpty() }
                            } else {
                                reader.skipValue()
                            }
                        }
                        "updatedAtMs", "updated_at_ms" -> updatedAtMs = runCatching { reader.nextLong() }.getOrDefault(0L)
                        "status" -> status = nextNullableString().orEmpty().ifBlank { "APPROVED" }
                        "reportKind", "report_kind" -> reportKind = KokohoDatabaseV2.normalizeReportKindV2(nextNullableString())
                        "subjectKind", "subject_kind" -> subjectKind = nextNullableString().orEmpty().ifBlank { "AGENT" }
                        "personId", "person_id" -> personId = nextNullableString()
                        "titleOrRole", "title_or_role" -> titleOrRole = nextNullableString().orEmpty()
                        "email" -> email = nextNullableString().orEmpty()
                        "phone" -> phone = nextNullableString().orEmpty()
                        "suiteOrAddress", "suite_or_address" -> suiteOrAddress = nextNullableString().orEmpty()
                        "managedBy", "managed_by" -> managedBy = nextNullableString().orEmpty()
                        "plateNumber", "plate_number" -> plateNumber = nextNullableString().orEmpty()
                        "plateState", "plate_state" -> plateState = nextNullableString().orEmpty().ifBlank { "AZ" }
                        "partialPlate", "partial_plate" -> partialPlate = runCatching { reader.nextBoolean() }.getOrDefault(false)
                        "vehicleColor", "vehicle_color" -> vehicleColor = nextNullableString().orEmpty()
                        "vehicleBodyType", "vehicle_body_type" -> vehicleBodyType = nextNullableString().orEmpty()
                        "vehicleMake", "vehicle_make" -> vehicleMake = nextNullableString().orEmpty()
                        "vehicleModel", "vehicle_model" -> vehicleModel = nextNullableString().orEmpty()
                        "vehicleVersion", "vehicle_version" -> vehicleVersion = nextNullableString().orEmpty()
                        "vehicleYear", "vehicle_year", "year" -> vehicleYear = nextNullableString().orEmpty()
                        "icaoType", "icao_type" -> icaoType = nextNullableString().orEmpty()
                        "ownerName", "owner_name", "registered_owner", "operator_name" -> ownerName = nextNullableString().orEmpty()
                        "callsign", "aircraftCallsign", "aircraft_callsign" -> callsign = nextNullableString().orEmpty()
                        "confidencePct", "confidence_pct" -> confidencePct = runCatching { reader.nextInt() }.getOrDefault(85)
                        "vehicleDescription", "vehicle_description" -> vehicleDescription = nextNullableString().orEmpty()
                        "accessoryKind", "accessory_kind" -> accessoryKind = nextNullableString().orEmpty()
                        "lat" -> lat = nextNullableDouble()
                        "lon" -> lon = nextNullableDouble()
                        "nearbySignals", "nearby_signals" -> {
                            if (reader.peek() == com.google.gson.stream.JsonToken.BEGIN_ARRAY) {
                                val sigs = ArrayList<RecentSignalRingBuffer.NearbySignalDto>()
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    runCatching {
                                        smallGson.fromJson<RecentSignalRingBuffer.NearbySignalDto>(
                                            reader,
                                            RecentSignalRingBuffer.NearbySignalDto::class.java
                                        )
                                    }.getOrNull()?.let { sigs += it }
                                }
                                reader.endArray()
                                nearbySignals = sigs.takeIf { it.isNotEmpty() }
                            } else {
                                reader.skipValue()
                            }
                        }
                        "verificationBasis", "verification_basis" -> verificationBasis = nextNullableString()
                        "packetSnapshotJson", "packet_snapshot_json" -> packetSnapshotJson = nextNullableString()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (targetKey.isNotBlank()) {
                    out += WitnessReportRecord(
                        targetKey = targetKey,
                        entityUuid = entityUuid,
                        agencyCode = agencyCode,
                        department = department,
                        badgeNumber = badgeNumber,
                        agentName = agentName,
                        vehicleNumber = vehicleNumber,
                        notes = notes,
                        photoDataUrl = photoDataUrl ?: photoDataUrls?.firstOrNull(),
                        updatedAtMs = updatedAtMs,
                        status = status,
                        reportKind = reportKind,
                        subjectKind = subjectKind,
                        personId = personId,
                        titleOrRole = titleOrRole,
                        email = email,
                        phone = phone,
                        suiteOrAddress = suiteOrAddress,
                        managedBy = managedBy,
                        plateNumber = plateNumber,
                        plateState = plateState,
                        partialPlate = partialPlate,
                        vehicleColor = vehicleColor,
                        vehicleBodyType = vehicleBodyType,
                        vehicleMake = vehicleMake,
                        vehicleModel = vehicleModel,
                        vehicleVersion = vehicleVersion,
                        vehicleYear = vehicleYear,
                        icaoType = icaoType,
                        ownerName = ownerName,
                        callsign = callsign,
                        confidencePct = confidencePct,
                        vehicleDescription = vehicleDescription,
                        accessoryKind = accessoryKind,
                        photoDataUrls = photoDataUrls,
                        lat = lat,
                        lon = lon,
                        nearbySignals = nearbySignals,
                        verificationBasis = verificationBasis,
                        packetSnapshotJson = packetSnapshotJson
                    )
                }
            }
            reader.endArray()
        }
        return out
    }

    private fun parseWitnessReportsRaw(context: Context, raw: String): Pair<List<WitnessReportRecord>, Boolean> {
        val hadInlinePhoto = raw.contains("data:image", ignoreCase = true) ||
            raw.contains("\"data:", ignoreCase = true) ||
            raw.length > 100_000
        val list = streamParseWitnessReportsJson(context, raw)
        return list to hadInlinePhoto
    }

    private fun normalizeWitnessDepartmentAgency(r: WitnessReportRecord): WitnessReportRecord {
        val normKind = KokohoDatabaseV2.normalizeReportKindV2(r.reportKind)
        val normAg = KokohoDatabaseV2.normalizeAgencyCodeV2(r.agencyCode)
        val base = if (normKind != r.reportKind || normAg != r.agencyCode) {
            r.copy(reportKind = normKind, agencyCode = normAg)
        } else {
            r
        }
        if (!base.isSighting) {
            return base
        }
        if (!base.agencyCode.equals("FEDERAL", ignoreCase = true)) return base
        val dept = base.department.trim()
        return when {
            dept.equals("State", ignoreCase = true) || dept.equals("AZDPS", ignoreCase = true) ->
                base.copy(agencyCode = KokohoAgency.STATE_POLICE.id)
            dept.equals("Local", ignoreCase = true) || dept.equals("TPD", ignoreCase = true) ->
                base.copy(agencyCode = KokohoAgency.CITY_POLICE.id)
            dept.equals("County", ignoreCase = true) || dept.equals("PCSD", ignoreCase = true) ->
                base.copy(agencyCode = KokohoAgency.COUNTY_SHERIFF.id)
            else -> base
        }
    }

    private fun upsertAuthorityRecord(incoming: ConfirmedFacetAuthorityRecord): Boolean {
        val key = incoming.facetKey.trim().lowercase(java.util.Locale.US)
        if (key.isEmpty()) return false
        var changed = false
        confirmedFacetAuthority.compute(key) { _, existing ->
            if (existing == null || incoming.updatedAtMs >= existing.updatedAtMs) {
                val mergedEntityUuid = incoming.entityUuid.ifBlank { existing?.entityUuid.orEmpty() }
                val next = incoming.copy(
                    facetKey = key,
                    entityUuid = mergedEntityUuid
                )
                if (next != existing) changed = true
                next
            } else {
                existing
            }
        }
        return changed
    }

    private fun resolveAuthorityRecordsForPersistence(
        facetKeys: Collection<String>,
        hardwareIdentifier: String? = null
    ): List<ResolvedFacetAuthority> {
        val out = LinkedHashMap<String, ResolvedFacetAuthority>()
        val extracted = KokohoFacetAuthority.extractAbsoluteAuthorityFacets(facetKeys, hardwareIdentifier)
        for (res in extracted) {
            out.putIfAbsent(res.facetKeyNorm, res)
            if (res.ruleId.equals("facet:fleet_router_mac", ignoreCase = true)) {
                val rawMac = res.facetKeyNorm.removePrefix("hw:mac:")
                val grp = routerRadioGroupKey(rawMac).lowercase(java.util.Locale.US)
                if (grp != rawMac) {
                    val grpRes = KokohoFacetAuthority.resolve("hw:mac:$grp")
                    if (grpRes.isAbsoluteAgency) {
                        out.putIfAbsent(grpRes.facetKeyNorm, grpRes)
                    }
                }
            }
        }
        return out.values.toList()
    }

    internal fun loadWitnessCache(context: Context) {
        val prefs = KokohoPrefsStore.settings(context)
        var migratedLegacy = false

        // 1. Load canonical `confirmed_facet_authority_v2`, re-validating every key through KokohoFacetAuthority
        prefs.getString(KEY_CONFIRMED_FACET_AUTHORITY_V2, null)?.takeIf { it.isNotBlank() }?.let { rawV2 ->
            runCatching {
                val type = object : TypeToken<List<ConfirmedFacetAuthorityRecord>>() {}.type
                val parsed: List<ConfirmedFacetAuthorityRecord> = Gson().fromJson(rawV2, type) ?: emptyList()
                for (entry in parsed) {
                    val resolved = KokohoFacetAuthority.resolve(entry.facetKey)
                    if (!resolved.isAbsoluteAgency) continue
                    val verdict = if (entry.isExonerated) "EXONERATED" else "CONFIRMED"
                    val agency = if (verdict == "EXONERATED") {
                        "UNKNOWN"
                    } else {
                        canonicalConfirmedAgencyCode(entry.agencyCode) ?: continue
                    }
                    upsertAuthorityRecord(
                        ConfirmedFacetAuthorityRecord(
                            facetKey = resolved.facetKeyNorm,
                            agencyCode = agency,
                            verdict = verdict,
                            ruleId = resolved.ruleId,
                            identityScope = resolved.identityScope,
                            entityContinuity = resolved.entityContinuity,
                            crossLinkMode = resolved.crossLinkMode,
                            entityUuid = entry.entityUuid.takeIf { it.isNotBlank() }?.let { normalizeEntityId(it) }.orEmpty(),
                            updatedAtMs = entry.updatedAtMs.coerceAtLeast(1L)
                        )
                    )
                }
            }
        }

        // 2. Migrate any legacy `confirmed_facet_agency_v1` / `confirmed_evidence_facets_v1` / `confirmed_evidence_v1`
        //    through KokohoFacetAuthority, automatically purging invalid keys (hw:oui:*, hw:kit:tpms:*, LAA MACs, ~MLAT, trunked rf:freq:*).
        prefs.getString(KEY_LEGACY_CONFIRMED_FACET_AGENCY, null)?.takeIf { it.isNotBlank() }?.let { rawMap ->
            migratedLegacy = true
            runCatching {
                val type = object : TypeToken<Map<String, String>>() {}.type
                val parsed: Map<String, String> = Gson().fromJson(rawMap, type) ?: emptyMap()
                for ((k, v) in parsed) {
                    val canonAgency = canonicalConfirmedAgencyCode(v) ?: continue
                    for (res in resolveAuthorityRecordsForPersistence(listOf(k))) {
                        upsertAuthorityRecord(
                            ConfirmedFacetAuthorityRecord(
                                facetKey = res.facetKeyNorm,
                                agencyCode = canonAgency,
                                verdict = "CONFIRMED",
                                ruleId = res.ruleId,
                                identityScope = res.identityScope,
                                entityContinuity = res.entityContinuity,
                                crossLinkMode = res.crossLinkMode,
                                entityUuid = "",
                                updatedAtMs = 1L
                            )
                        )
                    }
                }
            }
        }
        val legacyFacetSets = listOfNotNull(
            prefs.getStringSet(KEY_LEGACY_CONFIRMED_EVIDENCE_FACETS, null),
            prefs.getStringSet(KEY_LEGACY_CONFIRMED_EVIDENCE_V1, null)
        )
        if (legacyFacetSets.isNotEmpty()) {
            migratedLegacy = true
        }
        if (migratedLegacy) {
            persistConfirmedEvidence(context)
            prefs.edit {
                remove(KEY_LEGACY_CONFIRMED_FACET_AGENCY)
                remove(KEY_LEGACY_CONFIRMED_EVIDENCE_FACETS)
                remove(KEY_LEGACY_CONFIRMED_EVIDENCE_V1)
            }
        }

        // 3. Load persisted user witness reports and harvest monotonic authority records
        runCatching {
            val rows = KokohoDatabaseV2.loadAllUserReports(context)
            val next = java.util.concurrent.ConcurrentHashMap<String, WitnessReportRecord>()
            for (rawRec in rows) {
                val r = normalizeWitnessDepartmentAgency(rawRec)
                val normTarget = normalizeEntityId(r.targetKey)
                next[normTarget] = r
                r.entityUuid?.let { next[normalizeEntityId(it)] = r }
                val rawKeys = listOfNotNull(r.targetKey, r.entityUuid)
                val ts = r.updatedAtMs.coerceAtLeast(1L)
                val entityId = r.entityUuid?.let { normalizeEntityId(it) } ?: normTarget
                if (r.reportKind.equals("FALSE_POSITIVE", ignoreCase = true)) {
                    for (res in resolveAuthorityRecordsForPersistence(rawKeys)) {
                        upsertAuthorityRecord(
                            ConfirmedFacetAuthorityRecord(
                                facetKey = res.facetKeyNorm,
                                agencyCode = "UNKNOWN",
                                verdict = "EXONERATED",
                                ruleId = res.ruleId,
                                identityScope = res.identityScope,
                                entityContinuity = res.entityContinuity,
                                crossLinkMode = res.crossLinkMode,
                                entityUuid = if (res.isSameEntity) entityId else "",
                                updatedAtMs = ts
                            )
                        )
                    }
                } else if (hasConfirmingReport(r)) {
                    val canonAgency = canonicalConfirmedAgencyCode(r.agencyCode)
                    if (canonAgency != null) {
                        for (res in resolveAuthorityRecordsForPersistence(rawKeys)) {
                            upsertAuthorityRecord(
                                ConfirmedFacetAuthorityRecord(
                                    facetKey = res.facetKeyNorm,
                                    agencyCode = canonAgency,
                                    verdict = "CONFIRMED",
                                    ruleId = res.ruleId,
                                    identityScope = res.identityScope,
                                    entityContinuity = res.entityContinuity,
                                    crossLinkMode = res.crossLinkMode,
                                    entityUuid = if (res.isSameEntity) entityId else "",
                                    updatedAtMs = ts
                                )
                            )
                        }
                    }
                }
            }
            witnessCache = next
        }
    }

    internal fun persistConfirmedEvidence(context: Context) {
        val list = confirmedFacetAuthority.values.sortedBy { it.facetKey }
        val listJson = runCatching { Gson().toJson(list) }.getOrNull()
        KokohoPrefsStore.settings(context).edit {
            if (listJson != null) {
                putString(KEY_CONFIRMED_FACET_AUTHORITY_V2, listJson)
            }
            remove(KEY_LEGACY_CONFIRMED_EVIDENCE_FACETS)
            remove(KEY_LEGACY_CONFIRMED_EVIDENCE_V1)
            remove(KEY_LEGACY_CONFIRMED_FACET_AGENCY)
        }
    }

    internal fun isAmbientTpmsKey(raw: String): Boolean {
        val t = raw.trim()
        return t.startsWith("hw:kit:tpms:", ignoreCase = true) ||
            t.startsWith("tpms:", ignoreCase = true)
    }

    fun canonicalConfirmedAgencyCode(rawAgency: String?): String? {
        if (rawAgency.isNullOrBlank()) return null
        val norm = KokohoDatabaseV2.normalizeAgencyCodeV2(rawAgency).trim().uppercase(java.util.Locale.US)
        if (norm.isEmpty() || norm == "UNKNOWN" || norm == "SUSPICIOUS" || norm == "UNATTRIBUTED") {
            return null
        }
        val ag = KokohoAgency.fromCode(norm)
        if (ag == KokohoAgency.UNKNOWN || ag == KokohoAgency.SUSPICIOUS) return null
        return ag?.id ?: norm
    }

    private fun extractNormalizedMacFromToken(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty() || isAmbientTpmsKey(t)) return null
        val lower = KokohoFacetAuthority.extractColonMacLower(t) ?: return null
        return lower.uppercase(java.util.Locale.US)
    }

    /**
     * Expands absolute-authority facets into case/prefix variants for retroactive matching against
     * historical SQLite rows (`entities`, `location_sightings`, `evidence_catalog`).
     * Strictly gated through [KokohoFacetAuthority] so non-identity facets (TPMS, OUI, LAA MAC,
     * dynamic MLAT ICAO, trunked RF frequencies) are never included.
     */
    internal fun expandConfirmedHardwareKeys(
        facetKeys: Collection<String>,
        entityUuid: String? = null
    ): Set<String> {
        val out = LinkedHashSet<String>()
        val resolvedList = KokohoFacetAuthority.extractAbsoluteAuthorityFacets(facetKeys, null)
        for (res in resolvedList) {
            val norm = res.facetKeyNorm
            out += norm
            val macLower = KokohoFacetAuthority.extractColonMacLower(norm)
            if (macLower != null) {
                val macUpper = macLower.uppercase(java.util.Locale.US)
                val prefix = norm.substringBeforeLast(macLower)
                out += "$prefix$macUpper"
                out += macUpper
                out += macLower
                if (res.ruleId.equals("facet:fleet_router_mac", ignoreCase = true)) {
                    val grpUpper = routerRadioGroupKey(macUpper)
                    val grpLower = grpUpper.lowercase(java.util.Locale.US)
                    out += "hw:mac:$grpUpper"
                    out += "hw:mac:$grpLower"
                    out += "kitmac:$macUpper"
                } else if (norm.startsWith("hw:kit:")) {
                    out += "kitmac:$macUpper"
                }
            } else if (norm.startsWith("adsb:icao:")) {
                val hexUpper = norm.substring(10).uppercase(java.util.Locale.US)
                out += "adsb:icao:$hexUpper"
            } else if (norm.startsWith("plate:")) {
                out += "plate:${norm.substring(6).uppercase(java.util.Locale.US)}"
            }
        }
        // Preserve bare MAC lookups when caller passes an unprefixed hardware_id (only if non-LAA)
        for (raw in facetKeys) {
            val t = raw.trim()
            if (t.startsWith("entity:", ignoreCase = true)) {
                val normEnt = normalizeEntityId(t.substring(7))
                if (normEnt.isNotEmpty()) out += "entity:$normEnt"
            } else if (!t.contains(':') || t.length == 17) {
                val macLower = KokohoFacetAuthority.formatColonMacLower(t)
                if (macLower != null) {
                    val r = KokohoFacetAuthority.resolve("hw:mac:$macLower")
                    if (r.isAbsoluteAgency) {
                        val macUpper = macLower.uppercase(java.util.Locale.US)
                        out += "hw:mac:$macLower"
                        out += "hw:mac:$macUpper"
                        out += macUpper
                        out += macLower
                        val grpUpper = routerRadioGroupKey(macUpper)
                        out += "hw:mac:$grpUpper"
                        out += "hw:mac:${grpUpper.lowercase(java.util.Locale.US)}"
                    }
                }
            }
        }
        if (!entityUuid.isNullOrBlank()) {
            val normEnt = normalizeEntityId(entityUuid)
            if (normEnt.isNotEmpty()) out += "entity:$normEnt"
        }
        return out
    }

    /**
     * Persists a permanent absolute-authority facet -> canonical agency attribution for confirmed
     * entities (from approved witness reports, Hub CONFIRMED entities, or `/v1/authority/facets`).
     * Filters every facet through [KokohoFacetAuthority.resolve] so only `AgencyInheritance::Absolute`
     * facets are persisted, and enforces `updatedAtMs` monotonicity.
     */
    fun recordConfirmedHardwareAgency(
        context: Context?,
        facetKeys: Collection<String>,
        agencyCode: String,
        entityUuid: String? = null,
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        val canonAgency = canonicalConfirmedAgencyCode(agencyCode) ?: return
        if (context != null) ensureLoaded(context)
        val resolvedList = resolveAuthorityRecordsForPersistence(facetKeys)
        if (resolvedList.isEmpty()) return
        val normEntity = entityUuid?.takeIf { it.isNotBlank() }?.let { normalizeEntityId(it) }.orEmpty()
        val ts = updatedAtMs.coerceAtLeast(1L)
        var changed = false
        for (res in resolvedList) {
            val rec = ConfirmedFacetAuthorityRecord(
                facetKey = res.facetKeyNorm,
                agencyCode = canonAgency,
                verdict = "CONFIRMED",
                ruleId = res.ruleId,
                identityScope = res.identityScope,
                entityContinuity = res.entityContinuity,
                crossLinkMode = res.crossLinkMode,
                entityUuid = if (res.isSameEntity) normEntity else "",
                updatedAtMs = ts
            )
            if (upsertAuthorityRecord(rec)) changed = true
        }
        if (changed && context != null) {
            persistConfirmedEvidence(context)
        }
    }

    /**
     * Persists an `EXONERATED` verdict on all `AgencyInheritance::Absolute` facets for an entity,
     * monotonically superseding any older `CONFIRMED` verdict when `updatedAtMs >= existing.updatedAtMs`.
     */
    fun recordExoneratedHardware(
        context: Context?,
        facetKeys: Collection<String>,
        entityUuid: String? = null,
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        if (context != null) ensureLoaded(context)
        val resolvedList = resolveAuthorityRecordsForPersistence(facetKeys)
        val normEntity = entityUuid?.takeIf { it.isNotBlank() }?.let { normalizeEntityId(it) }.orEmpty()
        val ts = updatedAtMs.coerceAtLeast(1L)
        var changed = false
        for (res in resolvedList) {
            val rec = ConfirmedFacetAuthorityRecord(
                facetKey = res.facetKeyNorm,
                agencyCode = "UNKNOWN",
                verdict = "EXONERATED",
                ruleId = res.ruleId,
                identityScope = res.identityScope,
                entityContinuity = res.entityContinuity,
                crossLinkMode = res.crossLinkMode,
                entityUuid = if (res.isSameEntity) normEntity else "",
                updatedAtMs = ts
            )
            if (upsertAuthorityRecord(rec)) changed = true
        }
        if (normEntity.isNotEmpty()) {
            for (existing in confirmedFacetAuthority.values.toList()) {
                if (existing.isSameEntity && existing.entityUuid.equals(normEntity, ignoreCase = true) && ts >= existing.updatedAtMs) {
                    if (upsertAuthorityRecord(
                            existing.copy(
                                agencyCode = "UNKNOWN",
                                verdict = "EXONERATED",
                                updatedAtMs = ts
                            )
                        )
                    ) {
                        changed = true
                    }
                }
            }
        }
        if (changed && context != null) {
            persistConfirmedEvidence(context)
        }
    }

    private fun candidateAuthorityNormKeys(
        facets: Collection<String>,
        hardwareIdentifier: String?
    ): List<String> {
        val out = LinkedHashSet<String>()

        fun absorbBareMac(rawMac: String) {
            val macLower = KokohoFacetAuthority.formatColonMacLower(rawMac) ?: return
            val prefixes = listOf(
                "hw:kit:bwc:",
                "hw:kit:radio:",
                "hw:kit:mdt:",
                "hw:kit:printer:",
                "hw:mac:",
                "uas:mac:"
            )
            for (p in prefixes) {
                val res = KokohoFacetAuthority.resolve("$p$macLower")
                if (res.isAbsoluteAgency) {
                    out += res.facetKeyNorm
                }
            }
            val grpLower = routerRadioGroupKey(macLower).lowercase(java.util.Locale.US)
            if (grpLower != macLower) {
                val grpRes = KokohoFacetAuthority.resolve("hw:mac:$grpLower")
                if (grpRes.isAbsoluteAgency) {
                    out += grpRes.facetKeyNorm
                }
            }
        }

        for (raw in facets) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val res = KokohoFacetAuthority.resolve(trimmed)
            if (res.isAbsoluteAgency) {
                out += res.facetKeyNorm
                if (res.ruleId.equals("facet:fleet_router_mac", ignoreCase = true)) {
                    val macLower = res.facetKeyNorm.removePrefix("hw:mac:")
                    val grpLower = routerRadioGroupKey(macLower).lowercase(java.util.Locale.US)
                    if (grpLower != macLower) {
                        val grpRes = KokohoFacetAuthority.resolve("hw:mac:$grpLower")
                        if (grpRes.isAbsoluteAgency) out += grpRes.facetKeyNorm
                    }
                }
            } else {
                val legacy = KokohoFacetAuthority.coerceLegacyAuthorityToken(trimmed)
                if (legacy != null) {
                    val legRes = KokohoFacetAuthority.resolve(legacy)
                    if (legRes.isAbsoluteAgency) out += legRes.facetKeyNorm
                } else if (trimmed.length == 17 && trimmed.count { it == ':' } == 5) {
                    absorbBareMac(trimmed)
                }
            }
        }

        val cleanHw = hardwareIdentifier?.trim().orEmpty()
        if (cleanHw.isNotEmpty()) {
            val hwRes = KokohoFacetAuthority.resolve(cleanHw)
            if (hwRes.isAbsoluteAgency) {
                out += hwRes.facetKeyNorm
            } else {
                val legacy = KokohoFacetAuthority.coerceLegacyAuthorityToken(cleanHw)
                if (legacy != null) {
                    val legRes = KokohoFacetAuthority.resolve(legacy)
                    if (legRes.isAbsoluteAgency) out += legRes.facetKeyNorm
                } else {
                    absorbBareMac(cleanHw)
                }
            }
        }

        return out.toList()
    }

    private fun lookupBestAuthorityRecord(
        context: Context?,
        facets: Collection<String>,
        hardwareIdentifier: String? = null,
        entityUuid: String? = null
    ): ConfirmedFacetAuthorityRecord? {
        if (context != null) ensureLoaded(context)
        val normKeys = candidateAuthorityNormKeys(facets, hardwareIdentifier)
        var best: ConfirmedFacetAuthorityRecord? = null

        fun consider(rec: ConfirmedFacetAuthorityRecord) {
            val cur = best
            if (cur == null) {
                best = rec
                return
            }
            val rNew = rec.priorityRank()
            val rCur = cur.priorityRank()
            if (rNew < rCur || (rNew == rCur && rec.updatedAtMs > cur.updatedAtMs)) {
                best = rec
            }
        }

        for (k in normKeys) {
            confirmedFacetAuthority[k]?.let(::consider)
        }

        val normEntity = entityUuid?.takeIf { it.isNotBlank() }?.let { normalizeEntityId(it) }.orEmpty()
        if (normEntity.isNotEmpty()) {
            for (rec in confirmedFacetAuthority.values) {
                if (rec.isSameEntity && rec.entityUuid.equals(normEntity, ignoreCase = true)) {
                    consider(rec)
                }
            }
        }
        return best
    }

    /**
     * Single-source O(1) facet authority lookup prioritizing:
     *  1. `SAME_ENTITY` hardware / airframe / person facets
     *  2. `PLATE` facets (`PLATE_MOUNT_RELATIONAL`)
     *  3. `NEVER_MERGE` org-channel facets (`rf:tg:`)
     * Returns `null` if no entry exists OR if the winning verdict is `EXONERATED`.
     */
    fun lookupConfirmedAuthorityForFacets(
        context: Context?,
        facets: Collection<String>,
        hardwareIdentifier: String? = null,
        entityUuid: String? = null
    ): ConfirmedFacetAuthorityRecord? {
        val hit = lookupBestAuthorityRecord(context, facets, hardwareIdentifier, entityUuid) ?: return null
        if (!hit.isConfirmed || hit.isExonerated) return null
        val canonAg = canonicalConfirmedAgencyCode(hit.agencyCode) ?: return null
        return if (canonAg == hit.agencyCode) hit else hit.copy(agencyCode = canonAg)
    }

    /** True when the winning authority verdict for these facets/entity is `EXONERATED`. */
    fun isFacetExonerated(
        context: Context?,
        facets: Collection<String>,
        hardwareIdentifier: String? = null,
        entityUuid: String? = null
    ): Boolean {
        val hit = lookupBestAuthorityRecord(context, facets, hardwareIdentifier, entityUuid) ?: return false
        return hit.isExonerated
    }

    /**
     * Merges Hub's `GET /v1/authority/facets` payload monotonically by `updatedAtMs`, persists
     * `confirmed_facet_authority_v2`, and retroactively propagates confirmed entries through
     * `KokohoDatabaseV2.propagateConfirmedAgency`.
     */
    fun mergeRemoteFacetAuthority(
        context: Context,
        entries: List<ConfirmedFacetAuthorityRecord>,
        synchronous: Boolean = isSynchronousTestEnv()
    ): Int {
        if (entries.isEmpty()) return 0
        ensureLoaded(context)
        var changedCount = 0
        val confirmedToPropagate = ArrayList<ConfirmedFacetAuthorityRecord>()

        for (raw in entries) {
            val resolved = KokohoFacetAuthority.resolve(raw.facetKey)
            if (!resolved.isAbsoluteAgency) continue
            val verdict = if (raw.isExonerated) "EXONERATED" else "CONFIRMED"
            val agency = if (verdict == "EXONERATED") {
                "UNKNOWN"
            } else {
                canonicalConfirmedAgencyCode(raw.agencyCode) ?: continue
            }
            val normEntity = if (resolved.isSameEntity && raw.entityUuid.isNotBlank()) {
                normalizeEntityId(raw.entityUuid)
            } else {
                ""
            }
            val rec = ConfirmedFacetAuthorityRecord(
                facetKey = resolved.facetKeyNorm,
                agencyCode = agency,
                verdict = verdict,
                ruleId = resolved.ruleId,
                identityScope = resolved.identityScope,
                entityContinuity = resolved.entityContinuity,
                crossLinkMode = resolved.crossLinkMode,
                entityUuid = normEntity,
                updatedAtMs = raw.updatedAtMs.coerceAtLeast(1L)
            )
            if (upsertAuthorityRecord(rec)) {
                changedCount++
                if (rec.isConfirmed) {
                    confirmedToPropagate += rec
                }
            }
            // Mirror fleet router radio group key so sibling VAPs inherit confirmation offline
            if (resolved.ruleId.equals("facet:fleet_router_mac", ignoreCase = true)) {
                val rawMac = resolved.facetKeyNorm.removePrefix("hw:mac:")
                val grp = routerRadioGroupKey(rawMac).lowercase(java.util.Locale.US)
                if (grp != rawMac) {
                    val grpRes = KokohoFacetAuthority.resolve("hw:mac:$grp")
                    if (grpRes.isAbsoluteAgency) {
                        val grpRec = rec.copy(facetKey = grpRes.facetKeyNorm)
                        if (upsertAuthorityRecord(grpRec)) {
                            changedCount++
                        }
                    }
                }
            }
        }

        if (changedCount > 0) {
            persistConfirmedEvidence(context)
            val grouped = confirmedToPropagate.groupBy { rec ->
                val targetUuid = if (rec.isSameEntity) rec.entityUuid.ifBlank { null } else null
                targetUuid to rec.agencyCode
            }
            for ((keyPair, recs) in grouped) {
                val (targetUuid, agencyCode) = keyPair
                val facets = recs.map { it.facetKey }.distinct()
                KokohoDatabaseV2.propagateConfirmedAgency(
                    context = context,
                    entityUuid = targetUuid,
                    facetKeys = facets,
                    agencyCode = agencyCode,
                    synchronous = synchronous
                )
            }
        }
        return changedCount
    }

    /** Zero-I/O lock-free in-memory lookup of confirmed hardware agency for hot paths. */
    fun peekConfirmedAgencyInMemory(
        emitterKey: String?,
        mac: String? = null,
        entityUuid: String? = null
    ): String? {
        val facets = listOfNotNull(emitterKey?.takeIf { it.isNotBlank() })
        return lookupConfirmedAuthorityForFacets(null, facets, mac, entityUuid)?.agencyCode
    }

    fun peekConfirmedAgencyForThreatInMemory(threat: EvaluatedThreat): KokohoAgency? {
        val facets = threat.evidenceSources.map { it.facetKey }
        val hit = lookupConfirmedAuthorityForFacets(null, facets, threat.hardwareIdentifier, threat.uuid) ?: return null
        return KokohoAgency.fromCode(hit.agencyCode)
            ?.takeIf { it != KokohoAgency.UNKNOWN && it != KokohoAgency.SUSPICIOUS }
    }

    /**
     * Resolves a permanently confirmed canonical agency code for a hardware emitter / MAC / entity
     * across:
     *  1. Single-source durable [confirmedFacetAuthority] map (respecting `EXONERATED` overrides),
     *  2. Approved sighting witness reports in `witnessCache` / `user_reports`,
     *  3. Confirmed `evidence_catalog` `agency_hint` and `kokoho_v2.db` confirmed entity rows.
     */
    fun lookupConfirmedAgencyForHardware(
        context: Context,
        emitterKey: String?,
        mac: String?,
        entityUuid: String? = null
    ): String? {
        if (!emitterKey.isNullOrBlank() && isAmbientTpmsKey(emitterKey)) return null
        ensureLoaded(context)
        val facets = listOfNotNull(emitterKey?.takeIf { it.isNotBlank() })
        val bestAuth = lookupBestAuthorityRecord(context, facets, mac, entityUuid)
        if (bestAuth != null) {
            if (bestAuth.isExonerated) return null
            if (bestAuth.isConfirmed) {
                canonicalConfirmedAgencyCode(bestAuth.agencyCode)?.let { return it }
            }
        }

        val candidates = candidateAuthorityNormKeys(facets, mac)
        val normEntity = entityUuid?.takeIf { it.isNotBlank() }?.let { normalizeEntityId(it) }
        if (candidates.isEmpty() && normEntity.isNullOrBlank()) return null

        // 2. Approved witness reports (by entityUuid, normalized authority keys, and deterministic UUIDv5)
        val witnessKeys = LinkedHashSet<String>()
        if (!normEntity.isNullOrBlank()) witnessKeys += normEntity
        for (k in candidates) {
            witnessKeys += k
            witnessKeys += k.uppercase(java.util.Locale.US)
            witnessKeys += KokohoPostureEngine.deterministicUuidV5(k)
        }
        for (wk in witnessKeys) {
            val wr = getWitnessReport(context, wk, approvedOnly = true)
            if (wr != null && wr.reportKind.equals("FALSE_POSITIVE", ignoreCase = true)) {
                return null
            }
            if (wr != null && wr.isSighting && wr.isApproved) {
                canonicalConfirmedAgencyCode(wr.agencyCode)?.let { return it }
            }
        }

        // 3. SightingsStore evidence_catalog agency_hint when backed by a CONFIRMED entity
        val entityConfirmedInHub = normEntity != null &&
            KokohoHubClient.epistemicStatusForEntity(normEntity).first.equals("CONFIRMED", ignoreCase = true)
        if (entityConfirmedInHub) {
            for (k in candidates) {
                val cat = KokohoSightingsStore.evidenceEntry(context, k)
                if (cat != null) {
                    canonicalConfirmedAgencyCode(cat.agencyHint)?.let { return it }
                }
            }
        }

        // 4. SQLite cold fallback for confirmed evidence_catalog / entities rows
        val dbKeys = expandConfirmedHardwareKeys(facets + listOfNotNull(mac), null)
            .filterNot { it.startsWith("entity:", ignoreCase = true) }
        return KokohoDatabaseV2.lookupConfirmedAgencyFromDb(
            context = context,
            facetKeys = dbKeys,
            entityUuid = normEntity,
            facetConfirmedInStore = entityConfirmedInHub
        )
    }

    fun lookupConfirmedAgencyForThreat(context: Context, threat: EvaluatedThreat): KokohoAgency? {
        val facets = threat.evidenceSources.map { it.facetKey }
        if (isFacetExonerated(context, facets, threat.hardwareIdentifier, threat.uuid)) {
            return null
        }
        lookupConfirmedAuthorityForFacets(context, facets, threat.hardwareIdentifier, threat.uuid)
            ?.let { KokohoAgency.fromCode(it.agencyCode) }
            ?.takeIf { it != KokohoAgency.UNKNOWN && it != KokohoAgency.SUSPICIOUS }
            ?.let { return it }
        lookupConfirmedAgencyForHardware(context, null, threat.hardwareIdentifier, threat.uuid)
            ?.let { KokohoAgency.fromCode(it) }
            ?.takeIf { it != KokohoAgency.UNKNOWN && it != KokohoAgency.SUSPICIOUS }
            ?.let { return it }
        for (ev in threat.evidenceSources) {
            if (isAmbientTpmsKey(ev.facetKey)) continue
            lookupConfirmedAgencyForHardware(context, ev.facetKey, null, threat.uuid)
                ?.let { KokohoAgency.fromCode(it) }
                ?.takeIf { it != KokohoAgency.UNKNOWN && it != KokohoAgency.SUSPICIOUS }
                ?.let { return it }
        }
        return null
    }

    /**
     * Extracts canonical unit-specific absolute-authority evidence keys (`hw:mac:*`, `hw:kit:bwc:*`,
     * `hw:kit:radio:*`, `hw:kit:mdt:*`, `hw:kit:printer:*`, `uas:mac:*`, `uas:sn:*`, `adsb:icao:*`,
     * `adsb:tail:*`, `rf:rid:*`, `plate:*`) via [KokohoFacetAuthority].
     * Structurally excludes non-identity keys (`hw:oui:*`, `hw:kit:tpms:*`, LAA BLE MACs, `~` MLAT,
     * trunked `rf:freq:*`) and `NEVER_MERGE` org channels (`rf:tg:*`).
     */
    fun canonicalConfirmableFacetKeys(facets: Collection<String>, hardwareIdentifier: String? = null): Set<String> {
        val out = LinkedHashSet<String>()
        val extracted = KokohoFacetAuthority.extractAbsoluteAuthorityFacets(facets, hardwareIdentifier)
        for (res in extracted) {
            if (!res.isSameEntity) continue
            val norm = res.facetKeyNorm
            val macLower = KokohoFacetAuthority.extractColonMacLower(norm)
            when {
                norm.startsWith("adsb:icao:") -> {
                    val hexUpper = norm.substring(10).uppercase(java.util.Locale.US)
                    out += "adsb:icao:$hexUpper"
                }
                macLower != null -> {
                    val macUpper = macLower.uppercase(java.util.Locale.US)
                    val prefix = norm.substringBeforeLast(macLower)
                    out += "$prefix$macUpper"
                    if (res.ruleId.equals("facet:fleet_router_mac", ignoreCase = true)) {
                        out += "hw:mac:${routerRadioGroupKey(macUpper)}"
                    } else if (norm.startsWith("hw:kit:")) {
                        out += "kitmac:$macUpper"
                    }
                }
                else -> out += norm
            }
        }
        return out
    }

    /** Marks one or more exact unit facets/MACs/RIDs as having been confirmed before (legacy compat helper). */
    fun recordConfirmedEvidence(context: Context?, vararg rawFacetsOrMacs: String) {
        val resolved = resolveAuthorityRecordsForPersistence(rawFacetsOrMacs.toList())
        if (resolved.isEmpty()) return
        var changed = false
        for (res in resolved) {
            if (confirmedFacetAuthority.containsKey(res.facetKeyNorm)) continue
            val rec = ConfirmedFacetAuthorityRecord(
                facetKey = res.facetKeyNorm,
                agencyCode = "",
                verdict = "CONFIRMED",
                ruleId = res.ruleId,
                identityScope = res.identityScope,
                entityContinuity = res.entityContinuity,
                crossLinkMode = res.crossLinkMode,
                entityUuid = "",
                updatedAtMs = 1L
            )
            if (upsertAuthorityRecord(rec)) changed = true
        }
        if (changed && context != null) persistConfirmedEvidence(context)
    }

    private fun harvestConfirmedEvidenceFromReport(context: Context, report: WitnessReportRecord) {
        val normKey = normalizeEntityId(report.targetKey)
        val normUuid = report.entityUuid?.let { normalizeEntityId(it) }
        val (facets, hwId) = KokohoPostureEngine.peekThreatFacets(context, normKey)
        val (uuidFacets, uuidHwId) = if (normUuid != null && normUuid != normKey) {
            KokohoPostureEngine.peekThreatFacets(context, normUuid)
        } else {
            emptyList<String>() to null
        }
        val dbFacets = KokohoDatabaseV2.findEntityFacetsInDb(context, listOfNotNull(normKey, normUuid))
        val allRawFacets = (facets + uuidFacets + dbFacets + listOfNotNull(hwId, uuidHwId, report.targetKey, report.entityUuid))
            .filter { it.isNotBlank() && !isAmbientTpmsKey(it) }
            .distinct()
        val entityId = normUuid ?: normKey
        val reportTs = report.updatedAtMs.coerceAtLeast(1L)

        if (report.reportKind.equals("FALSE_POSITIVE", ignoreCase = true)) {
            recordExoneratedHardware(context, allRawFacets, entityId, reportTs)
            KokohoTpmsRegistry.revokeTpmsForEntity(context, normKey, normUuid)
            return
        }
        if (!hasConfirmingReport(report)) return

        val canonAgency = canonicalConfirmedAgencyCode(report.agencyCode)
        if (canonAgency != null) {
            recordConfirmedHardwareAgency(context, allRawFacets, canonAgency, entityId, reportTs)
            KokohoDatabaseV2.propagateConfirmedAgency(context, entityId, allRawFacets, canonAgency)
        }
        val wrAgency = KokohoAgency.fromCode(report.agencyCode) ?: KokohoAgency.UNKNOWN
        KokohoTpmsRegistry.promoteWitnessTpmsForReport(context, entityId, wrAgency, report)
    }

    internal fun persistWitnessCache(context: Context) {
        val distinct = witnessCache.values.distinctBy { it.targetKey }
        val appCtx = context.applicationContext ?: context
        KokohoDatabaseV2.replaceAllUserReports(appCtx, distinct, synchronous = isSynchronousTestEnv())
    }

    fun getWitnessReport(context: Context, keyOrUuid: String, approvedOnly: Boolean = false): WitnessReportRecord? {
        ensureLoaded(context)
        val norm = normalizeEntityId(keyOrUuid)
        val rec = witnessCache[norm] ?: witnessCache[norm.lowercase(java.util.Locale.US)] ?: return null
        if (approvedOnly && !rec.isApproved) return null
        return rec
    }

    fun getAllWitnessReports(context: Context): List<WitnessReportRecord> {
        ensureLoaded(context)
        return witnessCache.values.distinctBy { it.targetKey }.sortedByDescending { it.updatedAtMs }
    }

    fun saveWitnessReport(context: Context, report: WitnessReportRecord, syncRemote: Boolean = true) {
        ensureLoaded(context)
        val normKey = normalizeEntityId(report.targetKey)
        val newStatus = report.status.trim().uppercase(java.util.Locale.US).takeIf {
            it == "APPROVED" || it == "PENDING" || it == "REJECTED" || it == "EXONERATED"
        } ?: if (syncRemote) "PENDING" else "APPROVED"
        val effectiveUpdatedAtMs = if (report.updatedAtMs > 0L) {
            report.updatedAtMs
        } else {
            System.currentTimeMillis()
        }
        val cleaned = normalizeWitnessDepartmentAgency(
            spillWitnessReportPhotos(
                context,
                report.copy(
                    targetKey = normKey,
                    reportKind = KokohoDatabaseV2.normalizeReportKindV2(report.reportKind),
                    agencyCode = KokohoDatabaseV2.normalizeAgencyCodeV2(report.agencyCode),
                    updatedAtMs = effectiveUpdatedAtMs,
                    status = newStatus
                )
            )
        )
        witnessCache[normKey] = cleaned
        cleaned.entityUuid?.let { witnessCache[normalizeEntityId(it)] = cleaned }
        if (cleaned.isSighting) {
            org.tucsoncommunity.kokoho.sdr.SdrRadio.requestTpmsHarvest(cleaned.updatedAtMs)
        }
        harvestConfirmedEvidenceFromReport(context, cleaned)
        if (cleaned.isApproved && (cleaned.agentName.isNotBlank() || cleaned.badgeNumber.isNotBlank())) {
            val summary = listOfNotNull(
                cleaned.agentName.takeIf { it.isNotBlank() },
                cleaned.badgeNumber.takeIf { it.isNotBlank() }?.let { "Badge #$it" },
                cleaned.vehicleNumber.takeIf { it.isNotBlank() }?.let { "Veh $it" }
            ).joinToString(" · ")
            if (summary.isNotBlank()) {
                setCustomEntityLabel(context, normKey, summary)
            }
        }
        KokohoDatabaseV2.upsertUserReport(context, cleaned, synchronous = isSynchronousTestEnv())
        if (syncRemote) {
            KokohoHubClient.submitWitnessReport(cleaned, context)
        }
    }

    fun mergeRemoteWitnessReports(context: Context, reports: List<WitnessReportRecord>) {
        if (reports.isEmpty()) return
        ensureLoaded(context)
        var changed = false
        for (r in reports) {
            val norm = normalizeEntityId(r.targetKey)
            val existing = witnessCache[norm]
            val approvedIncoming = normalizeWitnessDepartmentAgency(
                spillWitnessReportPhotos(
                    context,
                    r.copy(
                        targetKey = norm,
                        reportKind = KokohoDatabaseV2.normalizeReportKindV2(r.reportKind),
                        agencyCode = KokohoDatabaseV2.normalizeAgencyCodeV2(r.agencyCode),
                        status = r.status.ifBlank { "APPROVED" }
                    )
                )
            )
            if (existing == null || approvedIncoming.isApproved || approvedIncoming.updatedAtMs >= existing.updatedAtMs) {
                witnessCache[norm] = approvedIncoming
                approvedIncoming.entityUuid?.let { witnessCache[normalizeEntityId(it)] = approvedIncoming }
                harvestConfirmedEvidenceFromReport(context, approvedIncoming)
                changed = true
            }
        }
        if (changed) persistWitnessCache(context)
    }

    fun getCustomEntityLabel(context: Context, entityUuid: String): String? {
        val id = normalizeEntityId(entityUuid)
        return KokohoPrefsStore.settings(context)
            .getString("$KEY_CUSTOM_ENTITY_PREFIX$id", null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun setCustomEntityLabel(context: Context, entityUuid: String, label: String?) {
        val id = normalizeEntityId(entityUuid)
        val cleaned = label?.trim().orEmpty()
        KokohoPrefsStore.settings(context).edit {
            if (cleaned.isEmpty()) {
                remove("$KEY_CUSTOM_ENTITY_PREFIX$id")
            } else {
                putString("$KEY_CUSTOM_ENTITY_PREFIX$id", cleaned)
            }
        }
    }

    fun resolveEntityLabel(context: Context, entityUuid: String, defaultLabel: String): String =
        getCustomEntityLabel(context, entityUuid) ?: defaultLabel

    private fun ensureWhitelistedLoaded(context: Context) {
        if (whitelistedLoaded) return
        synchronized(whitelistedEntitiesCache) {
            if (whitelistedLoaded) return
            val saved = KokohoPrefsStore.settings(context)
                .getStringSet(KEY_WHITELISTED_ENTITIES, emptySet())
                .orEmpty()
            whitelistedEntitiesCache.addAll(saved.map { normalizeEntityId(it) })
            whitelistedLoaded = true
        }
    }

    private fun ensureWatchedLoaded(context: Context) {
        if (watchedLoaded) return
        synchronized(watchedEntitiesCache) {
            if (watchedLoaded) return
            val saved = KokohoPrefsStore.settings(context)
                .getStringSet(KEY_WATCHED_ENTITIES, emptySet())
                .orEmpty()
            watchedEntitiesCache.addAll(saved.map { normalizeEntityId(it) })
            watchedLoaded = true
        }
    }

    fun isEntityWhitelisted(context: Context, entityUuid: String): Boolean {
        ensureWhitelistedLoaded(context)
        return normalizeEntityId(entityUuid) in whitelistedEntitiesCache
    }

    fun setEntityWhitelisted(context: Context, entityUuid: String, whitelisted: Boolean) {
        ensureWhitelistedLoaded(context)
        val id = normalizeEntityId(entityUuid)
        if (whitelisted) whitelistedEntitiesCache.add(id) else whitelistedEntitiesCache.remove(id)
        val snap = whitelistedEntitiesCache.toSet()
        KokohoPrefsStore.settings(context).edit {
            putStringSet(KEY_WHITELISTED_ENTITIES, snap)
        }
    }

    fun isEntityWatched(context: Context, entityUuid: String): Boolean {
        ensureWatchedLoaded(context)
        return normalizeEntityId(entityUuid) in watchedEntitiesCache
    }

    fun setEntityWatched(context: Context, entityUuid: String, watched: Boolean) {
        ensureWatchedLoaded(context)
        val id = normalizeEntityId(entityUuid)
        if (watched) watchedEntitiesCache.add(id) else watchedEntitiesCache.remove(id)
        val snap = watchedEntitiesCache.toSet()
        KokohoPrefsStore.settings(context).edit {
            putStringSet(KEY_WATCHED_ENTITIES, snap)
        }
    }


    private val AGENCY_SSID_CONFIRM_REGEX = Regex(
        "(?:\\b(DHS|ICE|CBP|USBP|HSI|AMO|FPS|TPD|PCSD|PCSO|MCSO|AZDPS|DPS|UAPD|SHERIFF|POLICE|BORDER|TROOPER|PATROL|FIRSTNET|FEDGOV)\\b|(?:^|[^A-Z0-9])(CBP_|DHS_|ICE_|HSI_|FPS_|TPD_|PCSD_|PCSD-))",
        RegexOption.IGNORE_CASE
    )

    fun hasApprovedWitnessReportForUuid(context: Context, keyOrUuid: String): Boolean {
        if (keyOrUuid.isBlank()) return false
        val rec = getWitnessReport(context, keyOrUuid, approvedOnly = true) ?: return false
        val rk = rec.reportKind.trim()
        return !rk.equals("FALSE_POSITIVE", ignoreCase = true) && !rk.equals("BUG", ignoreCase = true)
    }

    fun hasApprovedWitnessReport(context: Context, threat: EvaluatedThreat): Boolean {
        if (hasApprovedWitnessReportForUuid(context, threat.uuid)) return true
        if (threat.trackUuid.isNotBlank() && threat.trackUuid != threat.uuid &&
            hasApprovedWitnessReportForUuid(context, threat.trackUuid)
        ) {
            return true
        }
        val hw = threat.hardwareIdentifier?.takeIf { it.isNotBlank() }
        if (hw != null && hasApprovedWitnessReportForUuid(context, hw)) return true
        for (ev in threat.evidenceSources) {
            if (hasApprovedWitnessReportForUuid(context, ev.facetKey)) return true
        }
        return false
    }

    private val CONFIRMED_AIR_TAIL_REGEX = Regex("\\b(?:N[1-9][0-9A-Z]{1,4}|\\d{2}-\\d{4,5})\\b")

    fun hasConfirmedAgencyTailLabelOrFacets(label: String?, facets: Iterable<String>): Boolean {
        val lbl = label.orEmpty()
        if (lbl.contains("Unattributed", ignoreCase = true) || lbl.contains("Verify", ignoreCase = true)) {
            return false
        }
        if (facets.any { it.trim().startsWith("adsb:tail:", ignoreCase = true) && it.substringAfterLast(':').trim().length >= 3 }) {
            return true
        }
        return CONFIRMED_AIR_TAIL_REGEX.containsMatchIn(lbl)
    }

    fun isThreatConfirmedForMap(context: Context, threat: EvaluatedThreat): Boolean {
        if (hasApprovedWitnessReport(context, threat)) return true
        if (threat.isAircraft &&
            threat.agency != KokohoAgency.SUSPICIOUS &&
            threat.agency != KokohoAgency.UNKNOWN &&
            hasConfirmedAgencyTailLabelOrFacets(threat.label, threat.evidenceSources.map { it.facetKey })
        ) {
            return true
        }
        return threat.evidenceSources.any { ev ->
            val fk = ev.facetKey.trim()
            if (fk.startsWith("wifi:ssid:", ignoreCase = true) || fk.startsWith("ssid:", ignoreCase = true)) {
                val ssid = fk.substringAfterLast(':')
                AGENCY_SSID_CONFIRM_REGEX.containsMatchIn(ssid)
            } else {
                false
            }
        }
    }

    fun matchesMapConfirmationFilter(
        context: Context,
        threat: EvaluatedThreat,
        filter: MapConfirmationFilter? = null
    ): Boolean {
        val confirmed = isThreatConfirmedForMap(context, threat)
        val standaloneWitnessPoint = threat.evidenceSources.isNotEmpty() &&
            threat.evidenceSources.all { it.kind.equals("WITNESS_REPORT", ignoreCase = true) }
        if (filter != null) {
            return when (filter) {
                MapConfirmationFilter.ALL -> true
                MapConfirmationFilter.CONFIRMED -> confirmed
                MapConfirmationFilter.UNCONFIRMED -> !confirmed && !standaloneWitnessPoint
            }
        }
        if (!standaloneWitnessPoint && !isMapDetectionsEnabled(context)) return false
        if (isMapConfirmedEnabled(context) && isMapUnconfirmedEnabled(context)) return true
        return if (confirmed) isMapConfirmedEnabled(context) else (!standaloneWitnessPoint && isMapUnconfirmedEnabled(context))
    }


    private const val SUSPICION_FEEDBACK_FILE = "suspicion_feedback_v1.json"
    private val suspicionFeedbackCache = java.util.concurrent.ConcurrentHashMap<String, SuspicionFeedbackRecord>()
    @Volatile private var suspicionFeedbackLoaded = false
    @Volatile private var suspicionFeedbackLoadingAsync = false
    @Volatile var suspicionFeedbackRevision: Int = 0
        private set

    private fun ensureSuspicionFeedbackLoaded(context: Context) {
        if (suspicionFeedbackLoaded) return
        val onMainUi = !isSynchronousTestEnv() && runCatching {
            val main = android.os.Looper.getMainLooper()
            main != null && android.os.Looper.myLooper() == main
        }.getOrDefault(false)
        if (onMainUi) {
            if (!suspicionFeedbackLoadingAsync) {
                suspicionFeedbackLoadingAsync = true
                val appCtx = context.applicationContext ?: context
                prefsIoExecutor.execute {
                    loadSuspicionFeedbackBlocking(appCtx)
                    suspicionFeedbackLoadingAsync = false
                }
            }
            return
        }
        loadSuspicionFeedbackBlocking(context)
    }

    private fun loadSuspicionFeedbackBlocking(context: Context) {
        if (suspicionFeedbackLoaded) return
        synchronized(suspicionFeedbackCache) {
            if (suspicionFeedbackLoaded) return
            val appCtx = context.applicationContext ?: context
            val file = java.io.File(appCtx.filesDir, SUSPICION_FEEDBACK_FILE)
            runCatching {
                if (file.isFile && file.length() > 0L) {
                    val raw = file.readText(Charsets.UTF_8)
                    val type = object : TypeToken<List<SuspicionFeedbackRecord>>() {}.type
                    val parsed: List<SuspicionFeedbackRecord> = Gson().fromJson(raw, type) ?: emptyList()
                    for (rec in parsed) {
                        indexSuspicionFeedbackInMemory(rec)
                    }
                }
            }
            suspicionFeedbackLoaded = true
            suspicionFeedbackRevision++
        }
    }

    private fun indexSuspicionFeedbackInMemory(rec: SuspicionFeedbackRecord) {
        val normTarget = normalizeEntityId(rec.targetKey)
        if (normTarget.isNotEmpty()) suspicionFeedbackCache["id:$normTarget"] = rec
        rec.entityUuid?.takeIf { it.isNotBlank() }?.let {
            suspicionFeedbackCache["id:${normalizeEntityId(it)}"] = rec
        }
        rec.aircraftHex?.trim()?.removePrefix("~")?.uppercase(java.util.Locale.US)
            ?.takeIf { it.length == 6 }
            ?.let { hex ->
                suspicionFeedbackCache["hex:$hex"] = rec
                suspicionFeedbackCache["facet:adsb:icao:$hex"] = rec
            }
        for (fk in canonicalConfirmableFacetKeys(rec.facetKeys, null)) {
            suspicionFeedbackCache["facet:${fk.lowercase(java.util.Locale.US)}"] = rec
        }
    }

    private fun persistSuspicionFeedback(context: Context) {
        val distinct = suspicionFeedbackCache.values
            .distinctBy { normalizeEntityId(it.targetKey) }
            .sortedByDescending { it.updatedAtMs }
        val appCtx = context.applicationContext ?: context
        val writeOp = Runnable {
            runCatching {
                val target = java.io.File(appCtx.filesDir, SUSPICION_FEEDBACK_FILE)
                val tmp = java.io.File(appCtx.filesDir, "$SUSPICION_FEEDBACK_FILE.tmp")
                val json = Gson().toJson(distinct)
                tmp.writeText(json, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(json, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
        if (isSynchronousTestEnv()) writeOp.run() else prefsIoExecutor.execute(writeOp)
    }

    fun saveSuspicionFeedback(context: Context, record: SuspicionFeedbackRecord) {
        loadSuspicionFeedbackBlocking(context)
        val clamped = record.copy(
            targetKey = normalizeEntityId(record.targetKey),
            entityUuid = record.entityUuid?.let { normalizeEntityId(it) },
            aircraftHex = record.aircraftHex?.trim()?.removePrefix("~")?.uppercase(java.util.Locale.US)?.takeIf { it.isNotEmpty() },
            weight = record.weight.coerceIn(-1.0, 1.0),
            updatedAtMs = System.currentTimeMillis()
        )
        indexSuspicionFeedbackInMemory(clamped)
        suspicionFeedbackRevision++
        persistSuspicionFeedback(context)
    }

    fun getSuspicionFeedback(
        context: Context,
        keyOrUuid: String?,
        aircraftHex: String? = null,
        facets: Collection<String> = emptyList()
    ): SuspicionFeedbackRecord? {
        ensureSuspicionFeedbackLoaded(context)
        if (!keyOrUuid.isNullOrBlank()) {
            val norm = normalizeEntityId(keyOrUuid)
            suspicionFeedbackCache["id:$norm"]?.let { return it }
        }
        val cleanHex = aircraftHex?.trim()?.removePrefix("~")?.uppercase(java.util.Locale.US)
        if (!cleanHex.isNullOrBlank()) {
            suspicionFeedbackCache["hex:$cleanHex"]?.let { return it }
        }
        for (fk in canonicalConfirmableFacetKeys(facets, null)) {
            suspicionFeedbackCache["facet:${fk.lowercase(java.util.Locale.US)}"]?.let { return it }
        }
        return null
    }

    fun suspicionFeedbackWeight(
        context: Context,
        keyOrUuid: String?,
        aircraftHex: String? = null,
        facets: Collection<String> = emptyList()
    ): Double = getSuspicionFeedback(context, keyOrUuid, aircraftHex, facets)?.weight?.coerceIn(-1.0, 1.0) ?: 0.0

    fun isEntityFeedbackMuted(
        context: Context,
        keyOrUuid: String?,
        aircraftHex: String? = null,
        facets: Collection<String> = emptyList()
    ): Boolean = getSuspicionFeedback(context, keyOrUuid, aircraftHex, facets)?.muteAlerts == true
}
