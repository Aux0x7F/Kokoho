package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.google.gson.Gson
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Durable all-time SQLite entity & constituent-device ledger (`Layer 3`).
 *
 * Ensures that local-only detections (when Share is OFF, the default), synced historical matches,
 * and dropped-point reports survive across `30m`, `3h`, `24h`, `1wk`, `1mo`, and `Heat` rolling
 * view windows as well as app restarts: never evaporating after 48 hours and never resetting at midnight.
 *
 * Performance invariant:
 *  - [memoryMirror] serves all reads in O(1) RAM without touching disk after initial one-time open.
 *  - Unchanged entities are skipped without SQLite writes.
 *  - All SQLite `INSERT`/`DELETE` `fdatasync` operations run asynchronously on [ioExecutor], never blocking the UI thread.
 */
object KokohoEntityLedger {

    const val MAX_LEDGER_ROWS = 50_000

    @Volatile
    private var db: SQLiteDatabase? = null
    @Volatile
    private var dbOwnerDir: String? = null
    @Volatile
    private var hydratedGen: Long = -1L
    @Volatile
    var lastDebugError: String? = null
    private val memoryMirror = ConcurrentHashMap<String, EvaluatedThreat>()
    private val persistedStampByUuid = ConcurrentHashMap<String, String>()
    private var lastPruneAtMs = 0L

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-ledger-io").apply { isDaemon = true }
    }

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
            memoryMirror.clear()
            persistedStampByUuid.clear()
            db = opened
            dbOwnerDir = ownerDir
            hydratedGen = gen
            hydrateMemoryMirror(opened)
            opened
        }.onFailure { lastDebugError = "ensureDb: $it" }.getOrNull()
    }

    private val ledgerGson = Gson()

    private fun stampOf(t: EvaluatedThreat): String =
        "${t.updatedAtMs}|${t.agency.id}|${t.label}|${t.sightingCount}|${t.uncertaintyRadiusM}|${t.isPinpointed}|${t.lat}|${t.lon}|${t.operatorLat}|${t.operatorLon}|${t.altitudeFtAgl}|${t.evidenceSources.size}|${t.capabilities.size}|${t.activePlate}|${t.priorPlates.size}|${t.whatCode}|${t.operationId}|${t.derivedCard?.whatResolution}|${t.derivedCard?.whoResolution}|${t.spatialResolution.name}|${t.threatLevel}"

    private val suppressedLedgerTextRegex = Regex(
        "(?i)(?:\\b(?:QT|DR)[_\\s]+[0-9A-F]{8}\\b|\\bIDW\\d+\\b|\\bVeh\\s+\\d{2,4}(?:[-_ ]?(?:2\\.?4|5)g?)?\\b|\\bCrystalMT\\b|\\bMcDonalds|\\bMcD[-_]|\\beBOS\\b|\\bAloha_POS|\\bToast_POS|\\bTrakkaStream\\b|\\bsc-RD\\w*-Maint\\b|\\bSOFA[0-9A-Z]{6,}\\b|\\bPairlink\\b|\\bJob\\s+Air\\s+CP\\b|\\bPPCSec\\b|\\bAMRED[-_ ]|\\bS700-[0-9A-Z]{2,}\\b|\\bG5-[0-9A-Z]{2,}\\b)"
    )

    internal val FAA_TAIL_NUMBER_REGEX = Regex("(?i)^#?N[1-9][0-9]{0,4}[A-Z]{0,2}$")

    /**
     * Single-source check for whether a witness report describes an aircraft (including helicopters
     * or reports filed with default/legacy `subjectKind = "VEHICLE"` whose `vehicleNumber` / `callsign`
     * is an FAA N-number tail such as `N822AZ` or whose target key is `adsb:icao:*`).
     */
    internal fun isAircraftWitnessRecord(wr: WitnessReportRecord?): Boolean {
        if (wr == null) return false
        val subjUp = wr.subjectKind.trim().uppercase()
        if (subjUp == "AIRCRAFT" || subjUp == "HELICOPTER" || subjUp == "FIXED_WING" || subjUp == "ROTORCRAFT") {
            return true
        }
        if (wr.icaoType.isNotBlank()) return true
        val keys = listOfNotNull(wr.targetKey, wr.entityUuid)
        if (keys.any { k ->
                val clean = k.trim()
                clean.startsWith("adsb:", ignoreCase = true) ||
                    clean.startsWith("icao:", ignoreCase = true) ||
                    clean.startsWith("air:", ignoreCase = true)
            }
        ) {
            return true
        }
        val vehClean = wr.vehicleNumber.trim()
        val callClean = wr.callsign.trim()
        return (vehClean.isNotEmpty() && FAA_TAIL_NUMBER_REGEX.matches(vehClean)) ||
            (callClean.isNotEmpty() && FAA_TAIL_NUMBER_REGEX.matches(callClean))
    }

    private val verifiedP25NacFacetRegex = Regex("(?i)(?:\\brf:chan:\\d+:(?!ANY\\b|NONE\\b)[0-9A-F]{1,4}\\b|\\bNAC[\\s:=]+0x?[0-9A-F]{1,4}\\b|\\bRF_P25\\b)")
    private val nonRfCorroboratingFacetRegex = Regex("(?i)\\b(?:hw:mac:|hw:kit:(?!tpms:)|plate:|witness:|p25:unit:|rf:rid:|bt:uuid:|adsb:icao:|uas:mac:)")
    private val witnessOrPlateBackingRegex = Regex("(?i)(?:\\bwitness:|\\bplate:|\\bWITNESS_REPORT\\b|\\bLICENSE_PLATE\\b)")
    private val nonChanDurableFacetRegex = Regex("(?i)(?:\\bhw:mac:|\\bhw:kit:|\\bplate:|\\bwitness:|\\buas:|\\brf:rid:|\\bp25:unit:|\\badsb:)")
    private val rfChanOrRadioMhzRegex = Regex("(?i)(?:\\brf:chan:\\d+|\\bfreq:\\d+|\\bradio\\s+[0-9.]+\\s*mhz\\b|\\b[0-9]{3}\\.[0-9]{3,4}\\s*mhz\\b)")
    private val tierBInvestigativeOuiPrefixes = listOf(
        "E4:3E:D7:", "00:1E:42:", "00:18:0A:", "00:0C:42:", "74:AC:B9:", "B4:FB:E4:", "DC:A6:32:"
    )
    private val oracleStaticSeedPrefixes = listOf(
        "D4:13:F8:52:4B:",
        "D4:13:F8:86:A2:",
        "00:30:44:7B:F7:",
        "00:14:3E:B9:65:F2",
        "00:14:3E:B9:65:F0",
        "00:30:44:5E:8B:80"
    )
    private val soloBlockedAnyRfRegex = Regex(
        "(?i)(?:\\brf:chan:(?:799\\d{6}|80\\d{7}|81[0-3]\\d{6}|814000000|171250000)(?::ANY\\b|(?!:))|\\bfreq:(?:799\\d{6}|80\\d{7}|81[0-3]\\d{6}|814000000|171250000)\\b|\\b171\\.2500?\\b)"
    )
    private val soloSuppressedRfRegex = Regex(
        "(?i)(?:\\b(?:806\\.9875|808\\.6250?)\\b|\\bPS-(?:700|800)-IN\\b|\\bPublic\\s+Safety\\s+(?:700|800)\\s+MHz\\s+Mobile\\s+Uplink\\b)"
    )

    internal fun isAircraftRow(
        isAircraftFlag: Boolean,
        whatCode: String?,
        subjectKindHint: String?,
        isDrone: Boolean,
        facetKeys: Iterable<String>
    ): Boolean {
        if (isDrone) return false
        if (isAircraftFlag) return true
        val whatUp = whatCode?.trim()?.uppercase().orEmpty()
        if (whatUp == "AIRCRAFT" || whatUp == "HELICOPTER" || whatUp == "FIXED_WING" || whatUp == "UAS") return true
        val subjUp = subjectKindHint?.trim()?.uppercase().orEmpty()
        if (subjUp == "AIRCRAFT" || subjUp == "HELICOPTER" || subjUp == "FIXED_WING" || subjUp == "ROTORCRAFT") return true
        return facetKeys.any { fk ->
            val clean = fk.trim()
            clean.startsWith("adsb:", ignoreCase = true) || clean.startsWith("ICAO:", ignoreCase = true)
        }
    }

    enum class FacilityDeviceRole {
        FIXTURE,
        RECURRING,
        TRANSIENT
    }

    data class FacilityAssociatedDeviceCounts(
        val fixtureCount: Int = 0,
        val recurringCount: Int = 0,
        val transientCount: Int = 0
    ) {
        val totalCount: Int get() = fixtureCount + recurringCount + transientCount
    }

    fun facilityAnchorIdOf(threat: EvaluatedThreat): String? {
        for (b in threat.evidenceSources) {
            val fk = b.facetKey.trim()
            if (fk.startsWith("fac:anchor:", ignoreCase = true)) {
                return fk.substring(11).trim().takeIf { it.isNotEmpty() }
            }
        }
        threat.derivedCard?.constituentEmitterKeys?.forEach { raw ->
            val fk = raw.trim()
            if (fk.startsWith("fac:anchor:", ignoreCase = true)) {
                return fk.substring(11).trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    fun facilityRoleOf(threat: EvaluatedThreat): FacilityDeviceRole? {
        val candidates = ArrayList<String>(threat.evidenceSources.size + 4)
        for (b in threat.evidenceSources) candidates += b.facetKey
        threat.derivedCard?.constituentEmitterKeys?.let { candidates.addAll(it) }
        for (raw in candidates) {
            val fk = raw.trim()
            if (fk.startsWith("fac:role:", ignoreCase = true)) {
                return when (fk.substring(9).trim().uppercase()) {
                    "FIXTURE" -> FacilityDeviceRole.FIXTURE
                    "RECURRING" -> FacilityDeviceRole.RECURRING
                    "TRANSIENT" -> FacilityDeviceRole.TRANSIENT
                    else -> null
                }
            }
        }
        return null
    }

    /** Permanent facility fixtures (anchored FIXTURE APs or intelligence facility anchors) never trigger mobile patrol alarms. */
    fun isPermanentFacilityFixture(threat: EvaluatedThreat): Boolean =
        facilityRoleOf(threat) == FacilityDeviceRole.FIXTURE ||
            (threat.whatCode.equals("FACILITY", ignoreCase = true) && threat.isIntelligenceOnly)

    /** Pure relational derivation of per-window associated device counts (`FIXTURE` / `RECURRING` / `TRANSIENT`) for a facility anchor. */
    fun deriveFacilityAssociatedDeviceCounts(
        threats: Collection<EvaluatedThreat>,
        facilityId: String,
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = 24L * 3_600_000L
    ): FacilityAssociatedDeviceCounts {
        val targetId = facilityId.trim()
        if (targetId.isEmpty()) return FacilityAssociatedDeviceCounts()
        val cutoff = if (windowMs > 0L) nowMs - windowMs else 0L
        var fixtures = 0
        var recurring = 0
        var transient = 0
        val seenUuids = HashSet<String>()
        for (t in threats) {
            if (!seenUuids.add(t.uuid)) continue
            val anchor = facilityAnchorIdOf(t) ?: continue
            if (!anchor.equals(targetId, ignoreCase = true)) continue
            val role = facilityRoleOf(t) ?: FacilityDeviceRole.TRANSIENT
            val inWindow = role == FacilityDeviceRole.FIXTURE || windowMs <= 0L || t.updatedAtMs >= cutoff
            if (!inWindow) continue
            when (role) {
                FacilityDeviceRole.FIXTURE -> fixtures++
                FacilityDeviceRole.RECURRING -> recurring++
                FacilityDeviceRole.TRANSIENT -> transient++
            }
        }
        return FacilityAssociatedDeviceCounts(
            fixtureCount = fixtures,
            recurringCount = recurring,
            transientCount = transient
        )
    }

    fun getFacilityAssociatedDeviceCounts(
        context: Context?,
        facilityId: String,
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = 24L * 3_600_000L
    ): FacilityAssociatedDeviceCounts {
        if (context != null) ensureDb(context)
        return deriveFacilityAssociatedDeviceCounts(memoryMirror.values, facilityId, nowMs, windowMs)
    }

    private val attestedFacilityPrefixes = listOf(
        "E4:55:A8:51:EF",
        "E4:55:A8:52:2C",
        "E6:55:B8:52:2C",
        "F6:55:A8:52:2C",
        "F6:55:B8:52:2C",
        "E4:55:A8:05:D2",
        "E4:55:A8:05:F6",
        "E2:55:A8:05:D2",
        "E2:55:A8:05:F6",
        "9C:05:D6:37:6D",
        "D8:B3:70:69:07",
        "74:90:BC:52:A4",
        "EA:CB:BC:8B:07"
    )

    internal fun isSuppressedFalsePositiveRow(
        uuid: String,
        hwRaw: String?,
        summaryRaw: String?,
        extraText: String = "",
        sightingCount: Int = 1,
        activePlate: String? = null,
        forLedgerPersistence: Boolean = true,
        whatCode: String? = null,
        isIntelligenceOnly: Boolean = false
    ): Boolean {
        // Legacy per-UUID hardcodes retired in v1.5.5: single-source kokoho-graph additive list
        // enrichment and Hub reconsider-v3 own clutter classification instead of client UUID ban lists.
        val hwClean = hwRaw.orEmpty().trim()
            .removePrefix("hw:mac:").removePrefix("HW:MAC:")
            .removePrefix("hw:kit:radio:").removePrefix("HW:KIT:RADIO:")
            .removePrefix("hw:kit:bwc:").removePrefix("HW:KIT:BWC:")
            .removePrefix("hw:kit:acc:").removePrefix("HW:KIT:ACC:")
            .removePrefix("OUI:")
            .uppercase()
        val canonHwMac = KokohoSignatures.canonicalHardwareOuiMac(hwClean)
        val combined = "${summaryRaw.orEmpty()} ${hwRaw.orEmpty()} $extraText"
        val combinedUp = combined.uppercase()
        val hasWitnessOrPlate = !activePlate.isNullOrBlank() || witnessOrPlateBackingRegex.containsMatchIn(combined)

        // Purge commercial WatchGuard 00:01:21:* (e.g. CBCAlohaMobile / Aloha_POS) and Pairlink EC:C5:7F:* (SOFA*)
        if (hwClean.startsWith("00:01:21:") ||
            canonHwMac.startsWith("00:01:21:") ||
            combinedUp.contains("00:01:21:") ||
            combinedUp.contains("CBCALOHA") ||
            hwClean.startsWith("EC:C5:7F:") ||
            canonHwMac.startsWith("EC:C5:7F:") ||
            combinedUp.contains("EC:C5:7F:")
        ) {
            return true
        }

        // Suppress unverified INFRASTRUCTURE, known-quiet attested facility sub-blocks, and generic
        // visitor/guest Wi-Fi APs. Newly emerged Intelligence suspected agency facilities
        // (`whatCode == "FACILITY"` with `isIntelligenceOnly` or `"Suspected Facility"`) and
        // uncataloged enterprise-AP `CBP_HOME` / `CBP_GUEST_M` (`!nearKnown`) plus relationally
        // anchored facility devices (`fac:anchor:` / `fac:role:`) are preserved while keeping
        // permanent fixtures non-alerting for mobile patrol alarms.
        if (!hasWitnessOrPlate) {
            val matchesFacilitySubblock = attestedFacilityPrefixes.any { pfx ->
                hwClean.startsWith(pfx) || canonHwMac.startsWith(pfx) || combinedUp.contains(pfx)
            }
            val isNearKnownFacility = matchesFacilitySubblock ||
                combinedUp.contains("FAC:NEAR_KNOWN") ||
                combinedUp.contains("NEAR_KNOWN:TRUE")
            val isEnterpriseAgencyAp = KokohoSignatures.isEnterpriseFacilityAp(hwClean, combined) ||
                KokohoSignatures.isEnterpriseFacilityAp(canonHwMac, combined) ||
                KokohoSignatures.containsEnterpriseFacilityApMac(combined)
            val isCbpEnterpriseFacilitySsid = combinedUp.contains("CBP_HOME") ||
                combinedUp.contains("CBP-HOME") ||
                combinedUp.contains("CBP_GUEST") ||
                combinedUp.contains("CBP-GUEST")
            val isVisitorOrGuestFacility = (combinedUp.contains("GUEST") ||
                combinedUp.contains("CBP_HOME") ||
                combinedUp.contains("CBP-HOME")) &&
                !(isEnterpriseAgencyAp && isCbpEnterpriseFacilitySsid && !isNearKnownFacility)
            val hasRelationalFacilityRole = combinedUp.contains("FAC:ANCHOR:") ||
                combinedUp.contains("FAC:ROLE:")
            val isAllowedIntelFacility = (!isVisitorOrGuestFacility &&
                whatCode.equals("FACILITY", ignoreCase = true) &&
                (isIntelligenceOnly ||
                    summaryRaw.orEmpty().contains("Suspected Facility", ignoreCase = true) ||
                    extraText.contains("what:FACILITY", ignoreCase = true))) ||
                hasRelationalFacilityRole
            if (!isAllowedIntelFacility) {
                val isFacilityOrInfra = matchesFacilitySubblock ||
                    whatCode.equals("FACILITY", ignoreCase = true) ||
                    whatCode.equals("INFRASTRUCTURE", ignoreCase = true) ||
                    KokohoSignatures.isFacilityCandidate(hwClean, summaryRaw) ||
                    summaryRaw.orEmpty().trim().endsWith(" Facility", ignoreCase = true)
                if (isFacilityOrInfra) {
                    return true
                }
            }
        }

        if (hwClean.startsWith("40:84:32:") ||
            hwClean.startsWith("24:79:2A:") ||
            hwClean.startsWith("AC:82:47:") ||
            hwClean.startsWith("C8:B3:73:") ||
            hwClean.startsWith("00:11:AB:") ||
            hwClean.startsWith("D8:12:65:") ||
            hwClean.startsWith("60:E3:27:") ||
            hwClean.startsWith("18:EE:86:41:88:") ||
            hwClean.startsWith("D4:13:F8:18:DB:") ||
            hwClean.startsWith("D4:13:F8:04:AB:") ||
            hwClean.startsWith("D4:13:F8:05:F8:") ||
            hwClean.startsWith("10:56:CA:92:29:") ||
            hwClean.startsWith("RF:CHAN:167862500") ||
            hwClean.startsWith("FREQ:167862500")
        ) {
            return true
        }
        if (combined.contains("167.8625", ignoreCase = true) ||
            combined.contains("167862500", ignoreCase = true) ||
            combined.contains("18:EE:86:41:88:", ignoreCase = true)
        ) {
            return true
        }

        if (!hasWitnessOrPlate) {
            // 7400 N Oracle static/seed routers
            if (oracleStaticSeedPrefixes.any { pfx ->
                    hwClean.startsWith(pfx) || canonHwMac.startsWith(pfx) || combinedUp.contains(pfx)
                }
            ) {
                return true
            }

            // Uncorroborated Tier-B investigative OUIs (E4:3E:D7, 00:1E:42, 00:18:0A, 00:0C:42, 74:AC:B9, B4:FB:E4, DC:A6:32)
            val isTierBOui = tierBInvestigativeOuiPrefixes.any { pfx ->
                hwClean.startsWith(pfx) || canonHwMac.startsWith(pfx) || combinedUp.contains("HW:MAC:$pfx")
            }
            if (isTierBOui) {
                val hasCorroboratingNonTierB = Regex("(?i)(?:\\bhw:kit:(?:bwc|printer|radio|mdt):|\\brf:rid:|\\bp25:unit:|\\buas:)").containsMatchIn(combined) ||
                    KokohoSignatures.isExplicitAgencyOrTacticalSsid(summaryRaw)
                if (!hasCorroboratingNonTierB) {
                    return true
                }
            }

            // Single-hit bare Wi-Fi/BLE 10:74:6F (sighting_count <= 2) in local ledger;
            // NEVER suppress genuine multi-hit or classified Motorola Solutions tactical radio kits (`whatCode = TACTICAL_RADIO`).
            val isClassifiedMotorolaRadioKit = whatCode.equals("TACTICAL_RADIO", ignoreCase = true) ||
                ((hwRaw.orEmpty().trim().startsWith("hw:kit:radio:", ignoreCase = true) || combinedUp.contains("HW:KIT:RADIO:")) && sightingCount >= 2)
            if (forLedgerPersistence && !isClassifiedMotorolaRadioKit && sightingCount <= 2 &&
                (hwClean.startsWith("10:74:6F:") || canonHwMac.startsWith("10:74:6F:") || combinedUp.contains("10:74:6F:"))
            ) {
                val hasNon10746fVehicleOrUnit = Regex("(?i)(?:\\bhw:mac:(?!10:74:6F)[0-9A-F]{2}:|\\brf:rid:|\\bp25:unit:|\\buas:)").containsMatchIn(combined)
                if (!hasNon10746fVehicleOrUnit) {
                    return true
                }
            }

            // Uncorroborated single-hit bare RF:CHAN:* / RADIO * MHZ noise rows;
            // keep multi-hit corroborated tactical RF clusters (sightingCount >= 2) while
            // continuing to reject solo unanchored single-hit RF poison rows locally.
            val isMacHw = hwClean.length == 17 && hwClean.count { it == ':' } == 5 &&
                hwClean.all { it == ':' || it in '0'..'9' || it in 'A'..'F' }
            val hasDurableNonChanAnchor = isMacHw ||
                hwClean.startsWith("RID ") ||
                nonChanDurableFacetRegex.containsMatchIn(combined)
            val isMultiHitCorroboratedRf = sightingCount >= 2
            if (forLedgerPersistence &&
                !hasDurableNonChanAnchor &&
                !isMultiHitCorroboratedRf &&
                rfChanOrRadioMhzRegex.containsMatchIn(combined)
            ) {
                return true
            }
        }

        val hasNonRfVehicleOrAgent = nonRfCorroboratingFacetRegex.containsMatchIn(combined)
        if (!hasNonRfVehicleOrAgent && soloBlockedAnyRfRegex.containsMatchIn(combined)) {
            return true
        }
        val hasVerifiedOrVehicleFacet = hasNonRfVehicleOrAgent ||
            verifiedP25NacFacetRegex.containsMatchIn(combined)
        if (!hasVerifiedOrVehicleFacet && (
            uuid.startsWith("96cafb1e", ignoreCase = true) ||
                uuid.startsWith("d18a9334", ignoreCase = true) ||
                uuid.startsWith("ee2b2de6", ignoreCase = true) ||
                soloSuppressedRfRegex.containsMatchIn(combined)
            )
        ) {
            return true
        }
        if (Regex("(?i)\\bPEPLINK_[0-9A-F]{4}\\b").containsMatchIn(combined) &&
            !KokohoSignatures.isAttestedAgencySubblock(hwClean)
        ) {
            return true
        }
        val cleanMacCandidate = hwClean.removePrefix("UAS:MAC:").removePrefix("DRONE:").trim()
        if (KokohoSignatures.isDjiConsumerHandheld(cleanMacCandidate, summaryRaw) ||
            KokohoSignatures.isDjiConsumerHandheld(cleanMacCandidate, extraText)
        ) {
            return true
        }
        return suppressedLedgerTextRegex.containsMatchIn(combined)
    }

    internal fun isSuppressedFalsePositiveThreat(
        t: EvaluatedThreat,
        forLedgerPersistence: Boolean = true
    ): Boolean {
        val evText = t.evidenceSources.joinToString(" ") { "${it.kind} ${it.facetKey} ${it.detail}" }
        return isSuppressedFalsePositiveRow(
            uuid = t.uuid,
            hwRaw = t.hardwareIdentifier,
            summaryRaw = "${t.label} ${t.recurrenceSummary}",
            extraText = evText,
            sightingCount = t.sightingCount,
            activePlate = t.activePlate,
            forLedgerPersistence = forLedgerPersistence,
            whatCode = t.whatCode,
            isIntelligenceOnly = t.isIntelligenceOnly
        )
    }

    private fun hydrateMemoryMirror(database: SQLiteDatabase) {
        runCatching {
            val stalePoisonUuids = ArrayList<String>()
            database.rawQuery(
                "SELECT uuid, agency_code, label, posture, class_conf, spatial_conf, est_dist_m, base_radius_m, summary, updated_at_ms, lat, lon, is_approx, is_pinpointed, is_aircraft, is_helicopter, is_circling, is_drone, alt_ft, hardware_id, sighting_count, capabilities_json, evidence_json, derived_card_json, active_plate, prior_plates_json, what_code, operation_id, spatial_resolution, threat_level " +
                    "FROM entities",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val uuid = c.getString(0) ?: continue
                    val rawLblForCheck = c.getString(2) ?: ""
                    val summaryRaw = c.getString(8) ?: ""
                    val hwRaw = if (c.isNull(19)) "" else (c.getString(19) ?: "")
                    val rowSightings = c.getInt(20).coerceAtLeast(1)
                    val evRaw = if (c.isNull(22)) "" else (c.getString(22) ?: "")
                    val rowActivePlate = if (c.columnCount > 24 && !c.isNull(24)) c.getString(24)?.takeIf { it.isNotBlank() } else null
                    val rowWhatCode = if (c.columnCount > 26 && !c.isNull(26)) c.getString(26)?.takeIf { it.isNotBlank() } else null
                    // Evict suppressed false-positive rows (solo RF:CHAN/RADIO MHZ, Tier-B investigative OUIs, 7400 N Oracle static seeds, single-hit 10:74:6F, KARR/retail/VAMC, WatchGuard 00:01:21, mis-typed facilities)
                    val hwClean = hwRaw.removePrefix("hw:mac:").uppercase()
                    if (isSuppressedFalsePositiveRow(
                            uuid = uuid,
                            hwRaw = hwRaw,
                            summaryRaw = "$rawLblForCheck $summaryRaw",
                            extraText = evRaw,
                            sightingCount = rowSightings,
                            activePlate = rowActivePlate,
                            forLedgerPersistence = true,
                            whatCode = rowWhatCode
                        )
                    ) {
                        stalePoisonUuids += uuid
                        continue
                    }
                    val storedLat = if (c.isNull(10)) null else c.getDouble(10)
                    val storedLon = if (c.isNull(11)) null else c.getDouble(11)
                    val rawAgency = KokohoAgency.fromCode(c.getString(1)) ?: KokohoAgency.UNKNOWN
                    val agency = when {
                        (hwClean.startsWith("00:30:44:74:") || hwClean.startsWith("06:30:44:74:")) &&
                            KokohoSignatures.inPimaTucsonRegion(storedLat, storedLon) -> KokohoAgency.COUNTY_SHERIFF
                        hwClean.startsWith("00:30:44:22:8") &&
                            KokohoSignatures.inPimaTucsonRegion(storedLat, storedLon) -> KokohoAgency.FIRE
                        else -> rawAgency
                    }
                    val posture = runCatching { PostureColor.valueOf(c.getString(3)) }.getOrDefault(PostureColor.YELLOW)
                    val classConf = c.getInt(4)
                    val spatConf = c.getInt(5)
                    val isDroneRow = c.getInt(17) != 0 || agency == KokohoAgency.DRONE
                    val capsRaw = parseStringList(c.getString(21))
                    val caps = if (isDroneRow) capsRaw.filterNot { it.equals("Drone Operator", ignoreCase = true) } else capsRaw
                    val badges = parseBadges(c.getString(22))
                    val droneMeta = KokohoPostureEngine.extractDroneTelemetryFromFacets(badges.map { it.facetKey })
                    val isDroneFinal = isDroneRow || droneMeta.isDroneFacet
                    val rowDerivedCard = if (c.columnCount > 23 && !c.isNull(23)) {
                        runCatching { ledgerGson.fromJson(c.getString(23), DerivedEntityCardInfo::class.java)?.normalized() }.getOrNull()
                    } else null
                    if (isAircraftRow(c.getInt(14) != 0, rowWhatCode, rowDerivedCard?.subjectKindHint, isDroneFinal, badges.map { it.facetKey })) {
                        stalePoisonUuids += uuid
                        continue
                    }
                    val isStandaloneOp = KokohoPostureEngine.isStandaloneDroneOperator(badges, hwRaw)
                    val baseRadM = c.getInt(7)
                    val storedSpatialResRaw = if (c.columnCount > 28 && !c.isNull(28)) c.getString(28) else null
                    val storedSpatialRes = if (isStandaloneOp) {
                        SpatialResolution.PINPOINT
                    } else if (!storedSpatialResRaw.isNullOrBlank()) {
                        SpatialResolution.fromWire(storedSpatialResRaw)
                    } else if (c.getInt(13) != 0) {
                        SpatialResolution.PINPOINT
                    } else if (c.getInt(12) != 0) {
                        SpatialResolution.SHIFTED_AREA
                    } else {
                        SpatialResolution.OBSERVER_RING
                    }
                    val storedThreatLevel = if (c.columnCount > 29 && !c.isNull(29)) {
                        c.getInt(29).coerceIn(1, 5)
                    } else {
                        1
                    }
                    val isPinpointedFinal = storedSpatialRes == SpatialResolution.PINPOINT
                    val isApproxFinal = storedSpatialRes != SpatialResolution.OBSERVER_RING
                    val rawLbl = c.getString(2) ?: agency.friendlyLabel
                    val cleanLbl = if (isDroneFinal) KokohoPostureEngine.sanitizeDroneOperatorSuffix(rawLbl) else rawLbl
                    val cleanSum = if (isDroneFinal) KokohoPostureEngine.sanitizeDroneOperatorSuffix(c.getString(8) ?: "") else (c.getString(8) ?: "")
                    val threat = EvaluatedThreat(
                        uuid = uuid,
                        trackUuid = uuid,
                        agency = agency,
                        label = cleanLbl,
                        posture = posture,
                        overallConfidence = ((classConf + spatConf) / 2.0).roundToInt().coerceIn(1, 99),
                        classificationConfidence = classConf,
                        spatialConfidence = spatConf,
                        estimatedDistanceM = c.getInt(6),
                        uncertaintyRadiusM = if (isStandaloneOp) 15 else baseRadM,
                        bearingDeg = null,
                        closingVelocityMps = null,
                        recurrenceSummary = cleanSum,
                        evidenceSources = badges,
                        updatedAtMs = c.getLong(9),
                        lat = storedLat,
                        lon = storedLon,
                        isApproximatedPosition = isApproxFinal,
                        isPinpointed = isPinpointedFinal,
                        isAircraft = false,
                        isHelicopter = c.getInt(15) != 0,
                        aircraftTrackDeg = droneMeta.headingDeg,
                        aircraftHex = null,
                        isCircling = c.getInt(16) != 0,
                        isDrone = isDroneFinal,
                        altitudeFtAgl = if (!c.isNull(18)) c.getInt(18) else droneMeta.altFtAgl,
                        operatorLat = if (isStandaloneOp) (droneMeta.operatorLat ?: storedLat) else droneMeta.operatorLat,
                        operatorLon = if (isStandaloneOp) (droneMeta.operatorLon ?: storedLon) else droneMeta.operatorLon,
                        hardwareIdentifier = if (c.isNull(19)) null else c.getString(19),
                        sightingCount = c.getInt(20).coerceAtLeast(1),
                        capabilities = caps,
                        derivedCard = rowDerivedCard,
                        activePlate = if (c.columnCount > 24 && !c.isNull(24)) c.getString(24)?.takeIf { it.isNotBlank() } else null,
                        priorPlates = if (c.columnCount > 25 && !c.isNull(25)) parseStringList(c.getString(25)) else emptyList(),
                        shouldPersistLedger = true,
                        whatCode = rowWhatCode,
                        operationId = if (c.columnCount > 27 && !c.isNull(27)) c.getString(27)?.takeIf { it.isNotBlank() } else null,
                        spatialResolution = storedSpatialRes,
                        threatLevel = storedThreatLevel
                    )
                    val mergedHydrated = resolveCanonicalMergedThreat(threat)
                    if (mergedHydrated.uuid != uuid) {
                        stalePoisonUuids += uuid
                    }
                    memoryMirror[mergedHydrated.uuid] = mergedHydrated
                    persistedStampByUuid[mergedHydrated.uuid] = stampOf(mergedHydrated)
                }
            }
            if (stalePoisonUuids.isNotEmpty()) {
                runCatching {
                    database.beginTransaction()
                    try {
                        for (chunk in stalePoisonUuids.chunked(200)) {
                            val placeholders = chunk.joinToString(",") { "?" }
                            database.execSQL(
                                "DELETE FROM entities WHERE uuid IN ($placeholders)",
                                chunk.toTypedArray()
                            )
                        }
                        database.setTransactionSuccessful()
                    } finally {
                        database.endTransaction()
                    }
                }
            }
        }.onFailure { lastDebugError = "hydrate: $it" }
    }

    private fun extractCanonicalWitnessKeys(t: EvaluatedThreat): Set<String> {
        val out = LinkedHashSet<String>()
        t.hardwareIdentifier?.takeIf { it.startsWith("witness:", ignoreCase = true) }?.let {
            out += KokohoSignatures.canonicalWitnessFacetKey(it)
        }
        for (b in t.evidenceSources) {
            if (b.facetKey.startsWith("witness:", ignoreCase = true)) {
                out += KokohoSignatures.canonicalWitnessFacetKey(b.facetKey)
            }
        }
        return out
    }

    internal fun extractCanonicalDroneKeys(t: EvaluatedThreat): Set<String> {
        val isDroneLike = t.isDrone ||
            t.agency == KokohoAgency.DRONE ||
            t.whatCode.equals("DRONE", ignoreCase = true) ||
            t.whatCode.equals("UAS", ignoreCase = true) ||
            t.derivedCard?.subjectKindHint.equals("DRONE", ignoreCase = true) ||
            t.evidenceSources.any {
                it.facetKey.startsWith("uas:", ignoreCase = true) ||
                    it.facetKey.startsWith("DRONE:", ignoreCase = true)
            }
        if (!isDroneLike || t.isAircraft) return emptySet()
        if (KokohoPostureEngine.isStandaloneDroneOperator(t.evidenceSources, t.hardwareIdentifier)) return emptySet()
        val out = LinkedHashSet<String>()
        fun absorbDroneToken(raw: String?) {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return
            when {
                s.startsWith("uas:id:", ignoreCase = true) ||
                    s.startsWith("uas:rid:", ignoreCase = true) ||
                    s.startsWith("uas:sn:", ignoreCase = true) ||
                    s.startsWith("uas:mac:id:", ignoreCase = true) -> {
                    val sn = s.substringAfterLast(':').trim().filter { it.isLetterOrDigit() }.uppercase(java.util.Locale.US)
                    if (sn.length >= 6) out += "uas:id:$sn"
                }
                s.startsWith("uas:mac:", ignoreCase = true) || s.startsWith("DRONE:", ignoreCase = true) -> {
                    val rest = s.substringAfter(':')
                    val subRest = if (rest.startsWith("mac:", ignoreCase = true)) rest.substring(4) else rest
                    val mac = KokohoSignatures.normalizeMac(subRest)
                    if (mac.length == 17 && mac.count { it == ':' } == 5) {
                        out += "uas:mac:$mac"
                    }
                }
                else -> {
                    val maybeMac = KokohoSignatures.normalizeMac(s)
                    if (maybeMac.length == 17 && maybeMac.count { it == ':' } == 5) {
                        out += "uas:mac:$maybeMac"
                    } else {
                        val alnum = s.filter { it.isLetterOrDigit() }.uppercase(java.util.Locale.US)
                        if (alnum.length in 10..24 && alnum.any { it.isDigit() } && alnum.any { it.isLetter() } &&
                            !s.contains(':') && !s.contains(' ')
                        ) {
                            out += "uas:id:$alnum"
                        }
                    }
                }
            }
        }
        absorbDroneToken(t.hardwareIdentifier)
        absorbDroneToken(t.derivedCard?.derivedIdentifier)
        t.derivedCard?.constituentEmitterKeys?.forEach(::absorbDroneToken)
        t.derivedCard?.evidenceDescriptors?.forEach { absorbDroneToken(it.facetKey) }
        t.evidenceSources.forEach { absorbDroneToken(it.facetKey) }
        return out
    }

    private fun extractCanonicalRouterGroups(t: EvaluatedThreat): Set<String> {
        if (t.isDrone || t.isAircraft) return emptySet()
        val out = LinkedHashSet<String>()
        fun addCandidate(raw: String?) {
            if (raw.isNullOrBlank()) return
            val stripped = raw.trim().removePrefix("hw:mac:").removePrefix("HW:MAC:")
            if (stripped.startsWith("witness:", true) || stripped.startsWith("rf:", true) ||
                stripped.startsWith("hw:kit:", true) || stripped.startsWith("uas:", true) ||
                stripped.startsWith("plate:", true)
            ) return
            val mac = KokohoSignatures.normalizeMac(stripped)
            if (mac.length == 17 && mac.count { it == ':' } == 5 &&
                mac.all { it == ':' || it in '0'..'9' || it in 'A'..'F' } &&
                !KokohoSignatures.isCompanionKitDevice(mac, null, null)
            ) {
                out += KokohoSignatures.routerRadioGroupKey(mac)
            }
        }
        addCandidate(t.hardwareIdentifier)
        for (b in t.evidenceSources) {
            if (b.facetKey.startsWith("hw:mac:", ignoreCase = true)) {
                addCandidate(b.facetKey)
            }
        }
        return out
    }

    private fun isGenericDroneLabel(lbl: String): Boolean {
        val clean = lbl.trim()
        return clean.isEmpty() ||
            clean.equals("Drone", ignoreCase = true) ||
            clean.equals("Tactical Drone", ignoreCase = true) ||
            clean.equals("Tactical sUAS", ignoreCase = true) ||
            clean.equals(KokohoAgency.DRONE.friendlyLabel, ignoreCase = true)
    }

    private fun resolveCanonicalMergedThreat(threat: EvaluatedThreat): EvaluatedThreat {
        val directPrev = memoryMirror[threat.uuid]
        if (directPrev != null) {
            if (threat.isDrone || directPrev.isDrone) {
                val mergedBadges = (directPrev.evidenceSources + threat.evidenceSources).distinctBy { b ->
                    KokohoSightingsStore.canonicalFacetOrNodeKey(b.facetKey).ifEmpty { b.facetKey }
                }
                val base = if (directPrev.updatedAtMs > threat.updatedAtMs) directPrev else threat
                val bestLbl = listOf(threat.label, directPrev.label).firstOrNull { !isGenericDroneLabel(it) } ?: base.label
                return base.copy(
                    label = bestLbl,
                    evidenceSources = mergedBadges,
                    derivedCard = threat.derivedCard ?: directPrev.derivedCard,
                    operatorLat = threat.operatorLat ?: directPrev.operatorLat,
                    operatorLon = threat.operatorLon ?: directPrev.operatorLon,
                    altitudeFtAgl = threat.altitudeFtAgl ?: directPrev.altitudeFtAgl
                )
            }
            if (threat.whatCode.equals("FACILITY", ignoreCase = true) && threat.isIntelligenceOnly) {
                return threat
            }
            if (directPrev.updatedAtMs > threat.updatedAtMs) return directPrev
            val mergedMinUncertM = KokohoEntityReconciler.reconcileMinUncertaintyRadiusM(
                prevLat = directPrev.lat,
                prevLon = directPrev.lon,
                prevUpdatedAtMs = directPrev.updatedAtMs,
                prevMinM = directPrev.minUncertaintyRadiusM,
                prevUncertaintyM = directPrev.uncertaintyRadiusM,
                newLat = threat.lat,
                newLon = threat.lon,
                newUpdatedAtMs = threat.updatedAtMs,
                incomingMinM = threat.minUncertaintyRadiusM,
                currentUncertaintyM = threat.uncertaintyRadiusM
            )
            return if (mergedMinUncertM != threat.minUncertaintyRadiusM) {
                threat.copy(minUncertaintyRadiusM = mergedMinUncertM)
            } else {
                threat
            }
        }
        val incomingWitness = extractCanonicalWitnessKeys(threat)
        val incomingDroneKeys = extractCanonicalDroneKeys(threat)
        val incomingGroups = extractCanonicalRouterGroups(threat)
        val incomingCanonHwKeys = KokohoPostureEngine.canonicalUnificationKeys(threat)
            .filter { k ->
                k.startsWith("hw:mac:") ||
                    k.startsWith("hw:kit:") ||
                    k.startsWith("kitmac:") ||
                    k.startsWith("uas:mac:") ||
                    k.startsWith("uas:id:")
            }
            .toSet()
        val hasDronePilot = (threat.isDrone || incomingDroneKeys.isNotEmpty()) &&
            threat.operatorLat != null && threat.operatorLon != null
        if (incomingWitness.isEmpty() && incomingDroneKeys.isEmpty() && incomingGroups.isEmpty() && incomingCanonHwKeys.isEmpty() && !hasDronePilot) {
            return threat
        }

        val matched = memoryMirror.values.firstOrNull { existing ->
            if (incomingWitness.isNotEmpty()) {
                val exW = extractCanonicalWitnessKeys(existing)
                if (exW.any { it in incomingWitness }) return@firstOrNull true
            }
            if (incomingDroneKeys.isNotEmpty() || hasDronePilot) {
                val exD = extractCanonicalDroneKeys(existing)
                if (incomingDroneKeys.isNotEmpty() && exD.any { it in incomingDroneKeys }) {
                    return@firstOrNull true
                }
                if (hasDronePilot && existing.operatorLat != null && existing.operatorLon != null &&
                    existing.lat != null && existing.lon != null && threat.lat != null && threat.lon != null &&
                    kotlin.math.abs(existing.updatedAtMs - threat.updatedAtMs) <= 15 * 60_000L &&
                    KokohoPostureEngine.haversineMeters(existing.operatorLat, existing.operatorLon, threat.operatorLat!!, threat.operatorLon!!) <= 25.0 &&
                    KokohoPostureEngine.haversineMeters(existing.lat, existing.lon, threat.lat, threat.lon) <= 150.0
                ) {
                    return@firstOrNull true
                }
            }
            if (incomingCanonHwKeys.isNotEmpty() &&
                kotlin.math.abs(existing.updatedAtMs - threat.updatedAtMs) <= 15 * 60_000L
            ) {
                val exHw = KokohoPostureEngine.canonicalUnificationKeys(existing)
                val spatialOk = existing.lat == null || existing.lon == null || threat.lat == null || threat.lon == null ||
                    KokohoPostureEngine.haversineMeters(existing.lat, existing.lon, threat.lat, threat.lon) <= 500.0
                if (spatialOk && exHw.any { it in incomingCanonHwKeys }) {
                    return@firstOrNull true
                }
            }
            if (incomingGroups.isNotEmpty() &&
                existing.lat != null && existing.lon != null &&
                threat.lat != null && threat.lon != null
            ) {
                val exG = extractCanonicalRouterGroups(existing)
                if (exG.any { it in incomingGroups } &&
                    KokohoPostureEngine.haversineMeters(existing.lat, existing.lon, threat.lat, threat.lon) <= 300.0
                ) {
                    return@firstOrNull true
                }
            }
            false
        } ?: return threat

        val primary = when {
            matched.derivedCard != null && threat.derivedCard == null -> matched
            threat.derivedCard != null && matched.derivedCard == null -> threat
            matched.updatedAtMs >= threat.updatedAtMs -> matched
            else -> threat
        }
        val richerLabel = if (matched.isDrone || threat.isDrone) {
            listOf(threat.label, matched.label).firstOrNull { !isGenericDroneLabel(it) } ?: primary.label
        } else {
            listOf(matched.label, threat.label).firstOrNull { lbl ->
                lbl.isNotBlank() && lbl != matched.agency.friendlyLabel && lbl != threat.agency.friendlyLabel
            } ?: primary.label
        }
        val mergedBadges = (matched.evidenceSources + threat.evidenceSources).distinctBy { b ->
            KokohoSightingsStore.canonicalFacetOrNodeKey(b.facetKey).ifEmpty { b.facetKey }
        }
        val mergedSpatialRes = if (matched.spatialResolution.ordinal >= threat.spatialResolution.ordinal) {
            matched.spatialResolution
        } else {
            threat.spatialResolution
        }
        return primary.copy(
            uuid = matched.uuid,
            trackUuid = matched.trackUuid,
            label = richerLabel,
            updatedAtMs = max(matched.updatedAtMs, threat.updatedAtMs),
            hardwareIdentifier = matched.hardwareIdentifier?.takeIf { it.isNotBlank() }
                ?: threat.hardwareIdentifier?.takeIf { it.isNotBlank() },
            evidenceSources = mergedBadges,
            derivedCard = threat.derivedCard ?: matched.derivedCard,
            operatorLat = threat.operatorLat ?: matched.operatorLat,
            operatorLon = threat.operatorLon ?: matched.operatorLon,
            altitudeFtAgl = threat.altitudeFtAgl ?: matched.altitudeFtAgl,
            sightingCount = max(matched.sightingCount, threat.sightingCount),
            shouldPersistLedger = true,
            spatialResolution = mergedSpatialRes,
            isApproximatedPosition = mergedSpatialRes != SpatialResolution.OBSERVER_RING,
            isPinpointed = mergedSpatialRes == SpatialResolution.PINPOINT,
            threatLevel = max(matched.threatLevel, threat.threatLevel).coerceIn(1, 5)
        )
    }

    fun upsert(context: Context?, threat: EvaluatedThreat, nowMs: Long = System.currentTimeMillis()) {
        if (!threat.shouldPersistLedger) return
        if (isAircraftRow(threat.isAircraft, threat.whatCode, threat.derivedCard?.subjectKindHint, threat.isDrone, threat.evidenceSources.map { it.facetKey })) return
        if (threat.lat == null || threat.lon == null) return
        if (isSuppressedFalsePositiveThreat(threat)) return
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null && db == null) {
            ensureDb(appCtx)
        }
        val merged = resolveCanonicalMergedThreat(threat)
        if (merged.uuid != threat.uuid && memoryMirror.remove(threat.uuid) != null && appCtx != null) {
            persistedStampByUuid.remove(threat.uuid)
            ioExecutor.execute {
                ensureDb(appCtx)?.let { database ->
                    runCatching { database.execSQL("DELETE FROM entities WHERE uuid = ?", arrayOf(threat.uuid)) }
                }
            }
        }
        memoryMirror[merged.uuid] = merged
        if (appCtx == null) return

        val stamp = stampOf(merged)
        if (persistedStampByUuid[merged.uuid] == stamp) {
            return
        }
        persistedStampByUuid[merged.uuid] = stamp

        ioExecutor.execute {
            val database = ensureDb(appCtx) ?: return@execute
            runCatching {
                val capsArr = JSONArray().apply { merged.capabilities.forEach { put(it) } }.toString()
                val priorPlatesArr = JSONArray().apply { merged.priorPlates.forEach { put(it) } }.toString()
                val derivedJson = merged.derivedCard?.let { runCatching { ledgerGson.toJson(it) }.getOrNull() }
                val evArr = JSONArray().apply {
                    merged.evidenceSources.forEach { b ->
                        put(
                            JSONObject()
                                .put("kind", b.kind)
                                .put("facetKey", b.facetKey)
                                .put("detail", b.detail)
                                .put("weight", b.weight)
                                .put("lastSeenMs", b.lastSeenMs)
                        )
                    }
                }.toString()
                val cv = android.content.ContentValues().apply {
                    put("uuid", merged.uuid)
                    put("agency_code", merged.agency.id)
                    put("label", merged.label)
                    put("posture", merged.posture.name)
                    put("class_conf", merged.classificationConfidence)
                    put("spatial_conf", merged.spatialConfidence)
                    put("est_dist_m", merged.estimatedDistanceM)
                    put("base_radius_m", merged.uncertaintyRadiusM)
                    put("summary", merged.recurrenceSummary)
                    put("first_seen_ms", merged.updatedAtMs)
                    put("updated_at_ms", merged.updatedAtMs)
                    if (merged.lat != null) put("lat", merged.lat) else putNull("lat")
                    if (merged.lon != null) put("lon", merged.lon) else putNull("lon")
                    put("is_approx", if (merged.isApproximatedPosition) 1 else 0)
                    put("is_pinpointed", if (merged.isPinpointed) 1 else 0)
                    put("is_aircraft", if (merged.isAircraft) 1 else 0)
                    put("is_helicopter", if (merged.isHelicopter) 1 else 0)
                    put("is_circling", if (merged.isCircling) 1 else 0)
                    put("is_drone", if (merged.isDrone) 1 else 0)
                    if (merged.altitudeFtAgl != null) put("alt_ft", merged.altitudeFtAgl) else putNull("alt_ft")
                    if (merged.hardwareIdentifier != null) put("hardware_id", merged.hardwareIdentifier) else putNull("hardware_id")
                    put("sighting_count", merged.sightingCount)
                    put("capabilities_json", capsArr)
                    put("evidence_json", evArr)
                    if (derivedJson != null) put("derived_card_json", derivedJson) else putNull("derived_card_json")
                    if (!merged.activePlate.isNullOrBlank()) put("active_plate", merged.activePlate) else putNull("active_plate")
                    put("prior_plates_json", priorPlatesArr)
                    if (!merged.whatCode.isNullOrBlank()) put("what_code", merged.whatCode) else putNull("what_code")
                    if (!merged.operationId.isNullOrBlank()) put("operation_id", merged.operationId) else putNull("operation_id")
                    put("spatial_resolution", merged.spatialResolution.name)
                    put("threat_level", merged.threatLevel.coerceIn(1, 5))
                }
                database.insertWithOnConflict("entities", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                if (nowMs - lastPruneAtMs > 15 * 60_000L) {
                    lastPruneAtMs = nowMs
                    pruneOverflowIfNeeded(database)
                }
            }.onFailure { lastDebugError = "upsert: $it" }
        }
    }

    fun upsertBatch(context: Context?, threats: Collection<EvaluatedThreat>, nowMs: Long = System.currentTimeMillis()) {
        if (threats.isEmpty()) return
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null && db == null) {
            ensureDb(appCtx)
        }
        val toPersist = ArrayList<EvaluatedThreat>()
        for (threat in threats) {
            if (!threat.shouldPersistLedger) continue
            if (threat.lat == null || threat.lon == null) continue
            if (isAircraftRow(threat.isAircraft, threat.whatCode, threat.derivedCard?.subjectKindHint, threat.isDrone, threat.evidenceSources.map { it.facetKey })) continue
            if (isSuppressedFalsePositiveThreat(threat)) continue
            val merged = resolveCanonicalMergedThreat(threat)
            memoryMirror[merged.uuid] = merged
            val stamp = stampOf(merged)
            if (persistedStampByUuid[merged.uuid] != stamp) {
                persistedStampByUuid[merged.uuid] = stamp
                toPersist += merged
            }
        }
        if (appCtx == null || toPersist.isEmpty()) return
        ioExecutor.execute {
            val database = ensureDb(appCtx) ?: return@execute
            runCatching {
                database.beginTransaction()
                try {
                    for (merged in toPersist) {
                        val capsArr = JSONArray().apply { merged.capabilities.forEach { put(it) } }.toString()
                        val priorPlatesArr = JSONArray().apply { merged.priorPlates.forEach { put(it) } }.toString()
                        val derivedJson = merged.derivedCard?.let { runCatching { ledgerGson.toJson(it) }.getOrNull() }
                        val evArr = JSONArray().apply {
                            merged.evidenceSources.forEach { b ->
                                put(
                                    JSONObject()
                                        .put("kind", b.kind)
                                        .put("facetKey", b.facetKey)
                                        .put("detail", b.detail)
                                        .put("weight", b.weight)
                                        .put("lastSeenMs", b.lastSeenMs)
                                )
                            }
                        }.toString()
                        val cv = android.content.ContentValues().apply {
                            put("uuid", merged.uuid)
                            put("agency_code", merged.agency.id)
                            put("label", merged.label)
                            put("posture", merged.posture.name)
                            put("class_conf", merged.classificationConfidence)
                            put("spatial_conf", merged.spatialConfidence)
                            put("est_dist_m", merged.estimatedDistanceM)
                            put("base_radius_m", merged.uncertaintyRadiusM)
                            put("summary", merged.recurrenceSummary)
                            put("first_seen_ms", merged.updatedAtMs)
                            put("updated_at_ms", merged.updatedAtMs)
                            if (merged.lat != null) put("lat", merged.lat) else putNull("lat")
                            if (merged.lon != null) put("lon", merged.lon) else putNull("lon")
                            put("is_approx", if (merged.isApproximatedPosition) 1 else 0)
                            put("is_pinpointed", if (merged.isPinpointed) 1 else 0)
                            put("is_aircraft", if (merged.isAircraft) 1 else 0)
                            put("is_helicopter", if (merged.isHelicopter) 1 else 0)
                            put("is_circling", if (merged.isCircling) 1 else 0)
                            put("is_drone", if (merged.isDrone) 1 else 0)
                            if (merged.altitudeFtAgl != null) put("alt_ft", merged.altitudeFtAgl) else putNull("alt_ft")
                            if (merged.hardwareIdentifier != null) put("hardware_id", merged.hardwareIdentifier) else putNull("hardware_id")
                            put("sighting_count", merged.sightingCount)
                            put("capabilities_json", capsArr)
                            put("evidence_json", evArr)
                            if (derivedJson != null) put("derived_card_json", derivedJson) else putNull("derived_card_json")
                            if (!merged.activePlate.isNullOrBlank()) put("active_plate", merged.activePlate) else putNull("active_plate")
                            put("prior_plates_json", priorPlatesArr)
                            if (!merged.whatCode.isNullOrBlank()) put("what_code", merged.whatCode) else putNull("what_code")
                            if (!merged.operationId.isNullOrBlank()) put("operation_id", merged.operationId) else putNull("operation_id")
                            put("spatial_resolution", merged.spatialResolution.name)
                            put("threat_level", merged.threatLevel.coerceIn(1, 5))
                        }
                        database.insertWithOnConflict("entities", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
                if (nowMs - lastPruneAtMs > 15 * 60_000L) {
                    lastPruneAtMs = nowMs
                    pruneOverflowIfNeeded(database)
                }
            }.onFailure { lastDebugError = "upsertBatch: $it" }
        }
    }

    /**
     * Authoritatively reconciles local ledger state against a full-window Hub `/v1/trends`
     * snapshot (triggered on catalog_revision advances, window refreshes, or cold starts):
     * 1. Overwrites reclassified entities in-place (whatCode, label, agency, coordinates, facets,
     *    derivedCard, threatLevel) even when `updatedAtMs` did not advance.
     * 2. Removes older duplicate UUIDs whose primary/constituent hardware MACs were fused into a
     *    new authoritative Hub entity (e.g., 7 Broadway APs fused into 1 FACILITY puck).
     * 3. Prunes remote Hub-sourced rows (`estimatedDistanceM == 9_999`) inside `[windowStartMs, nowMs]`
     *    that disappeared from the Hub snapshot (purged/disconfirmed server-side), while preserving
     *    local-only unsynced detections captured on-device.
     */
    fun reconcileAuthoritativeHubWindow(
        context: Context?,
        authoritativeThreats: Collection<EvaluatedThreat>,
        windowStartMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Set<String> {
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null && db == null) {
            ensureDb(appCtx)
        }
        val authByUuid = LinkedHashMap<String, EvaluatedThreat>()
        val authSubsumedKeys = HashSet<String>()
        for (threat in authoritativeThreats) {
            if (!threat.shouldPersistLedger) continue
            if (threat.lat == null || threat.lon == null) continue
            if (isAircraftRow(threat.isAircraft, threat.whatCode, threat.derivedCard?.subjectKindHint, threat.isDrone, threat.evidenceSources.map { it.facetKey })) continue
            if (isSuppressedFalsePositiveThreat(threat)) continue
            authByUuid[threat.uuid] = threat
            for (k in KokohoPostureEngine.canonicalUnificationKeys(threat)) {
                if (k.startsWith("hw:mac:") || k.startsWith("hw:kit:") || k.startsWith("uas:id:") || k.startsWith("uas:mac:")) {
                    authSubsumedKeys += k
                }
            }
        }

        val removedUuids = LinkedHashSet<String>()
        for ((existingUuid, existing) in memoryMirror.entries.toList()) {
            if (existingUuid in authByUuid) continue
            val isRemoteOrHistoricalRow = existing.estimatedDistanceM >= 9_999 ||
                (nowMs - existing.updatedAtMs) > 15 * 60_000L
            val inWindow = windowStartMs <= 0L || existing.updatedAtMs >= windowStartMs
            val subsumedByFusedHubEntity = authSubsumedKeys.isNotEmpty() &&
                KokohoPostureEngine.canonicalUnificationKeys(existing).any { it in authSubsumedKeys }
            if (subsumedByFusedHubEntity || (isRemoteOrHistoricalRow && inWindow)) {
                memoryMirror.remove(existingUuid)
                persistedStampByUuid.remove(existingUuid)
                removedUuids += existingUuid
            }
        }

        val toPersist = ArrayList<EvaluatedThreat>(authByUuid.size)
        for ((uid, threat) in authByUuid) {
            memoryMirror[uid] = threat
            val stamp = stampOf(threat)
            if (persistedStampByUuid[uid] != stamp) {
                persistedStampByUuid[uid] = stamp
                toPersist += threat
            }
        }

        if (appCtx != null && (removedUuids.isNotEmpty() || toPersist.isNotEmpty())) {
            ioExecutor.execute {
                val database = ensureDb(appCtx) ?: return@execute
                runCatching {
                    database.beginTransaction()
                    try {
                        for (chunk in removedUuids.chunked(200)) {
                            val placeholders = chunk.joinToString(",") { "?" }
                            database.execSQL(
                                "DELETE FROM entities WHERE uuid IN ($placeholders)",
                                chunk.toTypedArray()
                            )
                        }
                        for (merged in toPersist) {
                            val capsArr = JSONArray().apply { merged.capabilities.forEach { put(it) } }.toString()
                            val priorPlatesArr = JSONArray().apply { merged.priorPlates.forEach { put(it) } }.toString()
                            val derivedJson = merged.derivedCard?.let { runCatching { ledgerGson.toJson(it) }.getOrNull() }
                            val evArr = JSONArray().apply {
                                merged.evidenceSources.forEach { b ->
                                    put(
                                        JSONObject()
                                            .put("kind", b.kind)
                                            .put("facetKey", b.facetKey)
                                            .put("detail", b.detail)
                                            .put("weight", b.weight)
                                            .put("lastSeenMs", b.lastSeenMs)
                                    )
                                }
                            }.toString()
                            val cv = android.content.ContentValues().apply {
                                put("uuid", merged.uuid)
                                put("agency_code", merged.agency.id)
                                put("label", merged.label)
                                put("posture", merged.posture.name)
                                put("class_conf", merged.classificationConfidence)
                                put("spatial_conf", merged.spatialConfidence)
                                put("est_dist_m", merged.estimatedDistanceM)
                                put("base_radius_m", merged.uncertaintyRadiusM)
                                put("summary", merged.recurrenceSummary)
                                put("first_seen_ms", merged.updatedAtMs)
                                put("updated_at_ms", merged.updatedAtMs)
                                if (merged.lat != null) put("lat", merged.lat) else putNull("lat")
                                if (merged.lon != null) put("lon", merged.lon) else putNull("lon")
                                put("is_approx", if (merged.isApproximatedPosition) 1 else 0)
                                put("is_pinpointed", if (merged.isPinpointed) 1 else 0)
                                put("is_aircraft", if (merged.isAircraft) 1 else 0)
                                put("is_helicopter", if (merged.isHelicopter) 1 else 0)
                                put("is_circling", if (merged.isCircling) 1 else 0)
                                put("is_drone", if (merged.isDrone) 1 else 0)
                                if (merged.altitudeFtAgl != null) put("alt_ft", merged.altitudeFtAgl) else putNull("alt_ft")
                                if (merged.hardwareIdentifier != null) put("hardware_id", merged.hardwareIdentifier) else putNull("hardware_id")
                                put("sighting_count", merged.sightingCount)
                                put("capabilities_json", capsArr)
                                put("evidence_json", evArr)
                                if (derivedJson != null) put("derived_card_json", derivedJson) else putNull("derived_card_json")
                                if (!merged.activePlate.isNullOrBlank()) put("active_plate", merged.activePlate) else putNull("active_plate")
                                put("prior_plates_json", priorPlatesArr)
                                if (!merged.whatCode.isNullOrBlank()) put("what_code", merged.whatCode) else putNull("what_code")
                                if (!merged.operationId.isNullOrBlank()) put("operation_id", merged.operationId) else putNull("operation_id")
                                put("spatial_resolution", merged.spatialResolution.name)
                                put("threat_level", merged.threatLevel.coerceIn(1, 5))
                            }
                            database.insertWithOnConflict("entities", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        }
                        database.setTransactionSuccessful()
                    } finally {
                        database.endTransaction()
                    }
                    if (nowMs - lastPruneAtMs > 15 * 60_000L) {
                        lastPruneAtMs = nowMs
                        pruneOverflowIfNeeded(database)
                    }
                }.onFailure { lastDebugError = "reconcileAuthoritativeHubWindow: $it" }
            }
        }
        return removedUuids
    }

    private fun pruneOverflowIfNeeded(database: SQLiteDatabase) {
        if (memoryMirror.size <= MAX_LEDGER_ROWS) return
        database.execSQL(
            """
            DELETE FROM entities
            WHERE uuid NOT IN (
                SELECT uuid FROM entities ORDER BY updated_at_ms DESC LIMIT $MAX_LEDGER_ROWS
            )
            """.trimIndent()
        )
        val sorted = memoryMirror.values.sortedByDescending { it.updatedAtMs }
        for (old in sorted.drop(MAX_LEDGER_ROWS)) {
            memoryMirror.remove(old.uuid)
            persistedStampByUuid.remove(old.uuid)
        }
    }

    fun preloadAsync(context: Context) {
        val app = context.applicationContext ?: context
        if (db?.isOpen == true && dbOwnerDir == app.filesDir.absolutePath && hydratedGen == KokohoDatabaseV2.currentGeneration) return
        ioExecutor.execute { runCatching { ensureDb(app) } }
    }

    fun allPersisted(context: Context?): List<EvaluatedThreat> {
        if (context != null) ensureDb(context)
        return memoryMirror.values
            .filter { !it.isAircraft }
            .sortedByDescending { it.updatedAtMs }
    }

    /** Zero-I/O read from [memoryMirror] for `< 50ms` UI-thread MapFragment rendering. */
    fun peekMemoryMirrorWithinWindow(context: Context?, nowMs: Long, windowMs: Long): List<EvaluatedThreat> {
        if (context != null && (db == null || hydratedGen != KokohoDatabaseV2.currentGeneration)) {
            preloadAsync(context)
        }
        val cutoff = nowMs - max(0L, windowMs)
        return memoryMirror.values.filter { t ->
            !t.isAircraft &&
                (t.whatCode.equals("FACILITY", ignoreCase = true) ||
                    t.updatedAtMs in cutoff..(nowMs + 60_000L))
        }
    }

    fun getWithinRollingWindow(context: Context?, nowMs: Long, windowMs: Long): List<EvaluatedThreat> {
        if (context != null) ensureDb(context)
        val cutoff = nowMs - max(0L, windowMs)
        return memoryMirror.values.filter { t ->
            !t.isAircraft &&
                (t.whatCode.equals("FACILITY", ignoreCase = true) ||
                    t.updatedAtMs in cutoff..(nowMs + 60_000L))
        }
    }

    fun findByUuid(context: Context?, uuid: String): EvaluatedThreat? {
        if (context != null) ensureDb(context)
        val clean = KokohoSignatures.normalizeEntityId(uuid)
        return memoryMirror[clean]
    }

    /**
     * Updates in-memory ledger entries matching [entityUuid] or any hardware key in [expandedFacets]
     * to the confirmed [agency] with `classificationConfidence = 100` and `epistemicStatus = "CONFIRMED"`.
     */
    fun applyConfirmedAgencyInMemory(
        context: Context?,
        entityUuid: String?,
        expandedFacets: Set<String>,
        agency: KokohoAgency
    ) {
        if (context != null && db == null) {
            ensureDb(context)
        }
        val normUuid = entityUuid?.takeIf { it.isNotBlank() }?.let { KokohoSignatures.normalizeEntityId(it) }
        val upperFacets = expandedFacets.map { it.trim().uppercase(java.util.Locale.US) }.filter { it.isNotEmpty() }.toSet()
        if (normUuid == null && upperFacets.isEmpty()) return

        for ((uid, existing) in memoryMirror.entries.toList()) {
            val matchesUuid = normUuid != null && uid.equals(normUuid, ignoreCase = true)
            val matchesHw = !matchesUuid && upperFacets.isNotEmpty() && run {
                val hw = existing.hardwareIdentifier?.trim().orEmpty()
                val hwHit = hw.isNotEmpty() && (
                    hw.uppercase(java.util.Locale.US) in upperFacets ||
                        KokohoWitnessStore.expandConfirmedHardwareKeys(listOf(hw), null)
                            .any { it.uppercase(java.util.Locale.US) in upperFacets }
                    )
                if (hwHit) {
                    true
                } else {
                    existing.evidenceSources.any { b ->
                        val fk = b.facetKey.trim()
                        fk.isNotEmpty() && (
                            fk.uppercase(java.util.Locale.US) in upperFacets ||
                                KokohoWitnessStore.expandConfirmedHardwareKeys(listOf(fk), null)
                                    .any { it.uppercase(java.util.Locale.US) in upperFacets }
                            )
                    }
                }
            }
            if (!matchesUuid && !matchesHw) continue
            val witness = context?.let { KokohoSignatures.getWitnessReport(it, uid, approvedOnly = true) }
            val updatedBase = existing.copy(
                agency = agency,
                classificationConfidence = 100,
                overallConfidence = 100,
                epistemicStatus = "CONFIRMED"
            )
            val confirmedTitle = KokohoTitleFormatter.formatHighestOrderTitle(updatedBase, witness)
            val updated = updatedBase.copy(label = confirmedTitle)
            memoryMirror[uid] = updated
            persistedStampByUuid[uid] = stampOf(updated)
        }
    }

    /**
     * One-shot hydration + read-only view of the in-memory ledger mirror so batch projectors
     * (like [MapTrackProjector]) pay the `ensureDb` check once instead of per-track.
     */
    fun snapshotMemoryMirror(context: Context?): Map<String, EvaluatedThreat> {
        if (context != null) ensureDb(context)
        return memoryMirror
    }

    fun remove(context: Context?, uuid: String) {
        val clean = KokohoSignatures.normalizeEntityId(uuid)
        memoryMirror.remove(clean)
        persistedStampByUuid.remove(clean)
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null) {
            ioExecutor.execute {
                runCatching { ensureDb(appCtx)?.execSQL("DELETE FROM entities WHERE uuid = ?", arrayOf(clean)) }
            }
        }
    }

    /**
     * Immediately evicts disconfirmed stationary/ISP/False-Positive blips from both volatile RAM
     * ([memoryMirror]) and durable SQLite `kokoho_v2.db`.
     */
    fun evictDisconfirmed(context: Context?, uuids: Collection<String>) {
        if (uuids.isEmpty()) return
        val cleaned = uuids
            .map { KokohoSignatures.normalizeEntityId(it) }
            .filter { it.isNotBlank() }
            .distinct()
        if (cleaned.isEmpty()) return
        for (id in cleaned) {
            memoryMirror.remove(id)
            persistedStampByUuid.remove(id)
        }
        val appCtx = context?.applicationContext ?: context
        ioExecutor.execute {
            val targetDb = if (appCtx != null) ensureDb(appCtx) else db
            if (targetDb != null && targetDb.isOpen) {
                runCatching {
                    targetDb.beginTransaction()
                    try {
                        for (id in cleaned) {
                            targetDb.execSQL("DELETE FROM entities WHERE uuid = ?", arrayOf(id))
                        }
                        targetDb.setTransactionSuccessful()
                    } finally {
                        targetDb.endTransaction()
                    }
                }
            }
        }
    }

    fun clearAll(context: Context? = null, synchronous: Boolean = false) {
        memoryMirror.clear()
        persistedStampByUuid.clear()
        val appCtx = context?.applicationContext ?: context
        val clearTask = Runnable {
            val targetDb = if (appCtx != null) ensureDb(appCtx) else db
            runCatching { targetDb?.execSQL("DELETE FROM entities") }
            memoryMirror.clear()
            persistedStampByUuid.clear()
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

    /** Drains queued async disk writes, wipes RAM mirror, and re-hydrates strictly from SQLite `local_entities`. */
    fun simulateProcessRestartForTest(context: Context? = null) {
        runCatching { ioExecutor.submit {}.get(5, TimeUnit.SECONDS) }
        synchronized(this) {
            memoryMirror.clear()
            persistedStampByUuid.clear()
            val opened = if (context != null) ensureDb(context) else db
            if (opened != null && opened.isOpen) {
                hydrateMemoryMirror(opened)
            }
        }
    }

    private fun parseStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it)?.takeIf { s -> s.isNotBlank() } }
        }.getOrDefault(emptyList())
    }

    private fun parseBadges(raw: String?): List<EvidenceBadge> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                EvidenceBadge(
                    kind = o.optString("kind", "LOCAL"),
                    facetKey = o.optString("facetKey", ""),
                    detail = o.optString("detail", ""),
                    weight = o.optDouble("weight", 0.75),
                    lastSeenMs = o.optLong("lastSeenMs", 0L)
                )
            }
        }.getOrDefault(emptyList())
    }
}
