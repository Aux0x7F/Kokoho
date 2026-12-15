package org.tucsoncommunity.kokoho.posture

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Single-source facet authority resolution DTO matching Rust `kokoho_graph::facet_authority::ResolvedFacetAuthority`.
 */
data class ResolvedFacetAuthority(
    @SerializedName("facet_key_norm") val facetKeyNorm: String = "",
    @SerializedName("rule_id") val ruleId: String = "facet:non_identity",
    @SerializedName("identity_scope") val identityScope: String = "NONE",
    @SerializedName("entity_continuity") val entityContinuity: String = "NEVER_MERGE",
    @SerializedName("agency_inheritance") val agencyInheritance: String = "NONE",
    @SerializedName("cross_link_mode") val crossLinkMode: String = "NONE",
    @SerializedName("default_what_code") val defaultWhatCode: String = "UNKNOWN",
    @SerializedName("canonical_noun_en") val canonicalNounEn: String = "Unknown",
    @SerializedName("canonical_noun_es") val canonicalNounEs: String = "Desconocido",
    @SerializedName("is_public_sync_safe") val isPublicSyncSafe: Boolean = false,
    @SerializedName("rejected_reason") val rejectedReason: String? = null
) {
    val isAbsoluteAgency: Boolean
        get() = agencyInheritance.equals("ABSOLUTE", ignoreCase = true)

    val isSameEntity: Boolean
        get() = entityContinuity.equals("SAME_ENTITY", ignoreCase = true)

    val isPlateMountRelational: Boolean
        get() = crossLinkMode.equals("PLATE_MOUNT_RELATIONAL", ignoreCase = true)

    val isPersistentIdentity: Boolean
        get() = isAbsoluteAgency && rejectedReason.isNullOrBlank()
}

/**
 * Input DTO matching Rust `kokoho_graph::naming::EntityDisplayInput`.
 */
data class EntityDisplayInput(
    @SerializedName("agency_code") val agencyCode: String = "",
    @SerializedName("what_code") val whatCode: String? = null,
    @SerializedName("primary_facet") val primaryFacet: String? = null,
    @SerializedName("facets") val facets: List<String> = emptyList(),
    @SerializedName("capabilities") val capabilities: List<String> = emptyList(),
    @SerializedName("epistemic_status") val epistemicStatus: String = "SUSPECTED",
    @SerializedName("authority_source") val authoritySource: String? = null,
    @SerializedName("confidence_pct") val confidencePct: Int = 0,
    @SerializedName("has_explicit_agency_ssid") val hasExplicitAgencySsid: Boolean = false,
    @SerializedName("is_aircraft") val isAircraft: Boolean = false,
    @SerializedName("is_helicopter") val isHelicopter: Boolean = false,
    @SerializedName("is_drone") val isDrone: Boolean = false,
    @SerializedName("hardware_identifier") val hardwareIdentifier: String? = null,
    @SerializedName("aircraft_hex") val aircraftHex: String? = null,
    @SerializedName("active_plate") val activePlate: String? = null,
    @SerializedName("make_model") val makeModel: String? = null,
    @SerializedName("tpms_make") val tpmsMake: String? = null,
    @SerializedName("evidence_text") val evidenceText: String? = null,
    @SerializedName("witness_subject") val witnessSubject: String? = null,
    @SerializedName("lat") val lat: Double? = null,
    @SerializedName("lon") val lon: Double? = null,
    @SerializedName("locale") val locale: String = "en"
)

/**
 * Output DTO matching Rust `kokoho_graph::naming::EntityDisplayOutput`.
 */
data class EntityDisplayOutput(
    @SerializedName("hub_title") val hubTitle: String = "",
    @SerializedName("mobile_title") val mobileTitle: String = "",
    @SerializedName("epistemic_tier") val epistemicTier: String = "UNATTRIBUTED",
    @SerializedName("epistemic_badge") val epistemicBadge: String = "Unattributed",
    @SerializedName("display_agency_short") val displayAgencyShort: String = "Unattributed",
    @SerializedName("role_noun") val roleNoun: String = "Vehicle",
    @SerializedName("supposition_pct") val suppositionPct: Int = 0,
    @SerializedName("suspicion_weight") val suspicionWeight: Float = 0f
)

/**
 * Thin Android bridge over Rust `kokoho-graph::facet_authority` and `kokoho-graph::naming` JNI exports,
 * with a bounded in-memory resolution cache and a pure-Kotlin mirror fallback used only when JNI is
 * unavailable in minimal unit tests.
 */
object KokohoFacetAuthority {
    private const val CACHE_MAX_ENTRIES = 2048
    private val gson = Gson()
    private val resolveCache = ConcurrentHashMap<String, ResolvedFacetAuthority>()

    fun clearCacheForTest() {
        resolveCache.clear()
    }

    /**
     * Resolves a raw facet key through the single-source Rust `kokoho-graph::facet_authority` rule engine.
     */
    fun resolve(rawFacet: String): ResolvedFacetAuthority {
        val trimmed = rawFacet.trim()
        if (trimmed.isEmpty()) {
            return nonIdentity("", "empty_facet")
        }
        resolveCache[trimmed]?.let { return it }

        val jniJson = KokohoGraphNative.resolveFacetAuthorityJsonSafe(trimmed)
        val resolved = if (jniJson != null) {
            runCatching {
                gson.fromJson(jniJson, ResolvedFacetAuthority::class.java)
            }.getOrNull() ?: resolveFallbackKotlin(trimmed)
        } else {
            resolveFallbackKotlin(trimmed)
        }

        if (resolveCache.size >= CACHE_MAX_ENTRIES) {
            resolveCache.clear()
        }
        resolveCache[trimmed] = resolved
        return resolved
    }

    /**
     * Resolves canonical Hub/mobile entity titles, epistemic badges, and role nouns through
     * the single-source Rust `kokoho-graph::naming::resolve_entity_display` engine.
     * Returns null only when native JNI is unavailable.
     */
    fun resolveDisplay(input: EntityDisplayInput): EntityDisplayOutput? {
        val inputJson = runCatching { gson.toJson(input) }.getOrNull() ?: return null
        val outJson = KokohoGraphNative.resolveEntityDisplayJsonSafe(inputJson) ?: return null
        return runCatching {
            gson.fromJson(outJson, EntityDisplayOutput::class.java)
        }.getOrNull()
    }

    /**
     * Extracts all `AgencyInheritance::Absolute` facets from [facets] (plus optional [hardwareIdentifier]),
     * deduplicated by `facetKeyNorm`.
     */
    fun extractAbsoluteAuthorityFacets(
        facets: Collection<String>,
        hardwareIdentifier: String? = null
    ): List<ResolvedFacetAuthority> {
        val out = LinkedHashMap<String, ResolvedFacetAuthority>()
        val coveredMacs = HashSet<String>()

        fun absorbResolved(resolved: ResolvedFacetAuthority) {
            if (!resolved.isAbsoluteAgency || resolved.facetKeyNorm.isBlank()) return
            out.putIfAbsent(resolved.facetKeyNorm, resolved)
            extractColonMacLower(resolved.facetKeyNorm)?.let { coveredMacs += it }
        }

        for (raw in facets) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val direct = resolve(trimmed)
            if (direct.isAbsoluteAgency) {
                absorbResolved(direct)
                continue
            }
            // Support legacy prefixed tokens like `kitmac:<mac>`, `RID <num>`, `ICAO <hex>`
            val normalizedToken = coerceLegacyAuthorityToken(trimmed)
            if (normalizedToken != null) {
                absorbResolved(resolve(normalizedToken))
            }
        }

        val cleanHw = hardwareIdentifier?.trim().orEmpty()
        if (cleanHw.isNotEmpty()) {
            val directHw = resolve(cleanHw)
            if (directHw.isAbsoluteAgency) {
                absorbResolved(directHw)
            } else {
                val bareMac = formatColonMacLower(cleanHw)
                if (bareMac != null) {
                    if (bareMac !in coveredMacs) {
                        absorbResolved(resolve("hw:mac:$bareMac"))
                    }
                } else {
                    val legacyHw = coerceLegacyAuthorityToken(cleanHw)
                    if (legacyHw != null) {
                        absorbResolved(resolve(legacyHw))
                    }
                }
            }
        }

        return out.values.toList()
    }

    internal fun coerceLegacyAuthorityToken(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("kitmac:", ignoreCase = true) -> {
                formatColonMacLower(trimmed.substring(7))?.let { "hw:mac:$it" }
            }
            trimmed.startsWith("p25:rid:", ignoreCase = true) -> {
                val rid = trimmed.substring(8).trim()
                if (rid.isNotEmpty()) "rf:rid:$rid" else null
            }
            trimmed.startsWith("RID ", ignoreCase = true) -> {
                val rid = trimmed.substring(4).trim().takeWhile { it.isDigit() }
                if (rid.isNotEmpty()) "rf:rid:$rid" else null
            }
            trimmed.contains("ICAO ", ignoreCase = true) -> {
                val hex = trimmed.substringAfter("ICAO ").trim().takeWhile { it.isLetterOrDigit() || it == '~' }
                if (hex.isNotEmpty()) "adsb:icao:$hex" else null
            }
            else -> null
        }
    }

    internal fun formatColonMacLower(rawMac: String): String? {
        val hex = buildString(12) {
            for (ch in rawMac.trim()) {
                if (ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F') {
                    append(ch.lowercaseChar())
                }
            }
        }
        if (hex.length != 12) return null
        return "${hex.substring(0, 2)}:${hex.substring(2, 4)}:${hex.substring(4, 6)}:" +
            "${hex.substring(6, 8)}:${hex.substring(8, 10)}:${hex.substring(10, 12)}"
    }

    internal fun extractColonMacLower(normFacet: String): String? {
        val low = normFacet.trim().lowercase(Locale.US)
        val prefixes = listOf(
            "hw:kit:bwc:",
            "hw:kit:radio:",
            "hw:kit:mdt:",
            "hw:kit:printer:",
            "hw:mac:",
            "uas:mac:",
            "ble:",
            "bt:mac:",
            "mac:"
        )
        for (p in prefixes) {
            if (low.startsWith(p)) {
                return formatColonMacLower(low.substring(p.length))
            }
        }
        return formatColonMacLower(low)
    }

    // ---- Pure-Kotlin mirror fallback ONLY when JNI library cannot be loaded ----

    private fun nonIdentity(norm: String, reason: String?): ResolvedFacetAuthority =
        ResolvedFacetAuthority(
            facetKeyNorm = norm,
            ruleId = "facet:non_identity",
            identityScope = "NONE",
            entityContinuity = "NEVER_MERGE",
            agencyInheritance = "NONE",
            crossLinkMode = "NONE",
            defaultWhatCode = "UNKNOWN",
            canonicalNounEn = "Unknown",
            canonicalNounEs = "Desconocido",
            isPublicSyncSafe = false,
            rejectedReason = reason
        )

    private fun stripHitCountSuffix(raw: String): String {
        val trimmed = raw.trim()
        val idx = trimmed.lastIndexOf(" (")
        if (idx > 0 && trimmed.endsWith("x)")) {
            val num = trimmed.substring(idx + 2, trimmed.length - 2)
            if (num.isNotEmpty() && num.all { it.isDigit() }) {
                return trimmed.substring(0, idx).trim()
            }
        }
        return trimmed
    }

    private fun isLocallyAdministeredMac(macLower: String, allowSierraVirtualBssid: Boolean, isHwMac: Boolean): Boolean {
        if (allowSierraVirtualBssid && isHwMac && macLower.startsWith("06:30:44:")) {
            return false
        }
        val b0 = macLower.substring(0, 2).toIntOrNull(16) ?: return false
        return (b0 and 0x02) != 0
    }

    private fun parseRfFreqHz(norm: String): Long? {
        val rest = when {
            norm.startsWith("rf:freq:") -> norm.substring(8)
            norm.startsWith("rf:chan:") -> norm.substring(8)
            norm.startsWith("freq:") -> norm.substring(5)
            else -> return null
        }
        val first = rest.substringBefore(':').trim()
        first.toLongOrNull()?.let { return it }
        val mhz = first.toDoubleOrNull()
        if (mhz != null && mhz.isFinite() && mhz > 1.0 && mhz < 10_000.0) {
            return kotlin.math.round(mhz * 1_000_000.0).toLong()
        }
        return null
    }

    private fun resolveFallbackKotlin(rawFacet: String): ResolvedFacetAuthority {
        val stripped = stripHitCountSuffix(rawFacet).trim()
        if (stripped.isEmpty()) return nonIdentity("", "empty_facet")
        val low = stripped.lowercase(Locale.US)

        val norm = when {
            low.startsWith("mac:") -> {
                val rest = low.substring(4).trim()
                "hw:mac:${formatColonMacLower(rest) ?: rest}"
            }
            low.startsWith("icao:") -> "adsb:icao:${low.substring(5).trim()}"
            low.startsWith("adsb:icao:") -> "adsb:icao:${low.substring(10).trim()}"
            low.startsWith("hw:plate:") -> "plate:${low.substring(9).trim()}"
            low.startsWith("p25:unit:") -> "rf:rid:${low.substring(9).trim()}"
            low.startsWith("freq:") -> "rf:freq:${low.substring(5).trim()}"
            low.startsWith("wifi:ssid:") -> "ssid:${low.substring(10).trim()}"
            else -> {
                val macPrefixes = listOf(
                    "hw:kit:bwc:", "hw:kit:radio:", "hw:kit:mdt:", "hw:kit:printer:",
                    "hw:mac:", "uas:mac:", "ble:", "bt:mac:"
                )
                val matched = macPrefixes.firstOrNull { low.startsWith(it) }
                if (matched != null) {
                    val rest = low.substring(matched.length).trim()
                    "$matched${formatColonMacLower(rest) ?: rest}"
                } else {
                    low
                }
            }
        }

        if (norm.startsWith("adsb:icao:") && norm.substring(10).trim().startsWith("~")) {
            return nonIdentity(norm, "dynamic_mlat_icao")
        }

        if (norm.startsWith("rf:freq:") || norm.startsWith("rf:chan:")) {
            val hz = parseRfFreqHz(norm)
            val isTrunked = hz == null || (hz in 769_000_000L..775_999_999L) || (hz in 851_000_000L..861_999_999L)
            return if (isTrunked) {
                ResolvedFacetAuthority(
                    facetKeyNorm = norm,
                    ruleId = "facet:rf_freq_trunked",
                    identityScope = "NONE",
                    entityContinuity = "NEVER_MERGE",
                    agencyInheritance = "NONE",
                    crossLinkMode = "NONE",
                    defaultWhatCode = "TACTICAL_RADIO",
                    canonicalNounEn = "Tactical RF",
                    canonicalNounEs = "RF Tactico",
                    isPublicSyncSafe = false,
                    rejectedReason = "trunked_voice_pool_freq"
                )
            } else {
                ResolvedFacetAuthority(
                    facetKeyNorm = norm,
                    ruleId = "facet:rf_freq_conv",
                    identityScope = "ORG_CHANNEL",
                    entityContinuity = "NEVER_MERGE",
                    agencyInheritance = "PRIOR_ONLY",
                    crossLinkMode = "NONE",
                    defaultWhatCode = "TACTICAL_RADIO",
                    canonicalNounEn = "Tactical RF",
                    canonicalNounEs = "RF Tactico",
                    isPublicSyncSafe = false,
                    rejectedReason = null
                )
            }
        }

        val nonIdPrefixes = listOf(
            "hw:oui:", "hw:kit:tpms:", "tpms:", "ble:", "bt:mac:",
            "adsb:alt_m:", "fac:", "witness:", "epistemic:"
        )
        if (nonIdPrefixes.any { norm.startsWith(it) }) {
            return nonIdentity(norm, "non_identity_prefix")
        }

        fun checkMacRule(
            prefix: String,
            ruleId: String,
            scope: String,
            crossLink: String,
            whatCode: String,
            nounEn: String,
            nounEs: String,
            allowSierra: Boolean
        ): ResolvedFacetAuthority {
            val payload = norm.substring(prefix.length).trim()
            val mac = formatColonMacLower(payload) ?: return nonIdentity(norm, "invalid_mac_format")
            if (isLocallyAdministeredMac(mac, allowSierra, prefix == "hw:mac:")) {
                return nonIdentity(norm, "locally_administered_mac")
            }
            return ResolvedFacetAuthority(
                facetKeyNorm = "$prefix$mac",
                ruleId = ruleId,
                identityScope = scope,
                entityContinuity = "SAME_ENTITY",
                agencyInheritance = "ABSOLUTE",
                crossLinkMode = crossLink,
                defaultWhatCode = whatCode,
                canonicalNounEn = nounEn,
                canonicalNounEs = nounEs,
                isPublicSyncSafe = true,
                rejectedReason = null
            )
        }

        return when {
            norm.startsWith("face:") -> {
                val p = norm.substring(5).trim()
                if (p.isEmpty()) nonIdentity(norm, "empty_payload") else ResolvedFacetAuthority(
                    facetKeyNorm = "face:$p",
                    ruleId = "facet:face",
                    identityScope = "PERSON",
                    entityContinuity = "SAME_ENTITY",
                    agencyInheritance = "ABSOLUTE",
                    crossLinkMode = "CO_PRESENCE_PRIOR_ONLY",
                    defaultWhatCode = "AGENT",
                    canonicalNounEn = "Agent",
                    canonicalNounEs = "Agente",
                    isPublicSyncSafe = false,
                    rejectedReason = null
                )
            }
            norm.startsWith("hw:mac:") -> checkMacRule(
                "hw:mac:", "facet:fleet_router_mac", "VEHICLE", "CO_PRESENCE_PRIOR_ONLY",
                "EQUIPPED_VEHICLE", "Equipped Vehicle", "Vehiculo Equipado", allowSierra = true
            )
            norm.startsWith("hw:kit:mdt:") -> checkMacRule(
                "hw:kit:mdt:", "facet:mdt_mac", "VEHICLE", "CO_PRESENCE_PRIOR_ONLY",
                "EQUIPPED_VEHICLE", "Equipped Vehicle", "Vehiculo Equipado", allowSierra = false
            )
            norm.startsWith("hw:kit:printer:") -> checkMacRule(
                "hw:kit:printer:", "facet:printer_mac", "VEHICLE", "CO_PRESENCE_PRIOR_ONLY",
                "EQUIPPED_VEHICLE", "Equipped Vehicle", "Vehiculo Equipado", allowSierra = false
            )
            norm.startsWith("hw:kit:bwc:") -> checkMacRule(
                "hw:kit:bwc:", "facet:bwc_mac", "ISSUED_GEAR", "SOFT_AGENT_OR_VEHICLE",
                "BODYCAM", "Bodycam", "Camara Corporal", allowSierra = false
            )
            norm.startsWith("hw:kit:radio:") -> checkMacRule(
                "hw:kit:radio:", "facet:tactical_radio_mac", "ISSUED_GEAR", "SOFT_AGENT_OR_VEHICLE",
                "TACTICAL_RADIO", "Tactical Radio (Bluetooth)", "Radio Tactica (Bluetooth)", allowSierra = false
            )
            norm.startsWith("uas:mac:") -> checkMacRule(
                "uas:mac:", "facet:uas_mac", "AIRFRAME", "CO_PRESENCE_PRIOR_ONLY",
                "DRONE", "Drone", "Dron", allowSierra = false
            )
            norm.startsWith("rf:rid:") -> {
                val p = norm.substring(7).trim()
                if (p.isEmpty()) nonIdentity(norm, "empty_payload") else ResolvedFacetAuthority(
                    facetKeyNorm = "rf:rid:$p",
                    ruleId = "facet:p25_radio_id",
                    identityScope = "ISSUED_GEAR",
                    entityContinuity = "SAME_ENTITY",
                    agencyInheritance = "ABSOLUTE",
                    crossLinkMode = "SOFT_AGENT_OR_VEHICLE",
                    defaultWhatCode = "TACTICAL_RADIO",
                    canonicalNounEn = "Tactical Radio",
                    canonicalNounEs = "Radio Tactica",
                    isPublicSyncSafe = true,
                    rejectedReason = null
                )
            }
            norm.startsWith("adsb:icao:") -> {
                val p = norm.substring(10).trim()
                if (p.length != 6 || !p.all { it in '0'..'9' || it in 'a'..'f' }) {
                    nonIdentity(norm, "invalid_icao_hex")
                } else {
                    ResolvedFacetAuthority(
                        facetKeyNorm = "adsb:icao:$p",
                        ruleId = "facet:adsb_icao",
                        identityScope = "AIRFRAME",
                        entityContinuity = "SAME_ENTITY",
                        agencyInheritance = "ABSOLUTE",
                        crossLinkMode = "NONE",
                        defaultWhatCode = "AIRCRAFT",
                        canonicalNounEn = "Aircraft",
                        canonicalNounEs = "Aeronave",
                        isPublicSyncSafe = true,
                        rejectedReason = null
                    )
                }
            }
            norm.startsWith("adsb:tail:") -> {
                val p = norm.substring(10).trim()
                if (p.length < 2 || !p.all { it.isLetterOrDigit() || it == '-' }) {
                    nonIdentity(norm, "invalid_tail_token")
                } else {
                    ResolvedFacetAuthority(
                        facetKeyNorm = "adsb:tail:$p",
                        ruleId = "facet:adsb_tail",
                        identityScope = "AIRFRAME",
                        entityContinuity = "SAME_ENTITY",
                        agencyInheritance = "ABSOLUTE",
                        crossLinkMode = "NONE",
                        defaultWhatCode = "AIRCRAFT",
                        canonicalNounEn = "Aircraft",
                        canonicalNounEs = "Aeronave",
                        isPublicSyncSafe = true,
                        rejectedReason = null
                    )
                }
            }
            norm.startsWith("uas:sn:") || norm.startsWith("uas:rid:") || norm.startsWith("uas:id:") -> {
                val p = norm.substringAfter(':').substringAfter(':').trim()
                if (p.isEmpty()) nonIdentity(norm, "empty_payload") else ResolvedFacetAuthority(
                    facetKeyNorm = norm,
                    ruleId = "facet:uas_serial",
                    identityScope = "AIRFRAME",
                    entityContinuity = "SAME_ENTITY",
                    agencyInheritance = "ABSOLUTE",
                    crossLinkMode = "CO_PRESENCE_PRIOR_ONLY",
                    defaultWhatCode = "DRONE",
                    canonicalNounEn = "Drone",
                    canonicalNounEs = "Dron",
                    isPublicSyncSafe = true,
                    rejectedReason = null
                )
            }
            norm.startsWith("plate:") -> {
                val p = norm.substring(6).trim()
                if (p.isEmpty()) nonIdentity(norm, "empty_payload") else ResolvedFacetAuthority(
                    facetKeyNorm = "plate:$p",
                    ruleId = "facet:plate",
                    identityScope = "PLATE",
                    entityContinuity = "SAME_ENTITY",
                    agencyInheritance = "ABSOLUTE",
                    crossLinkMode = "PLATE_MOUNT_RELATIONAL",
                    defaultWhatCode = "VEHICLE",
                    canonicalNounEn = "License Plate",
                    canonicalNounEs = "Placa",
                    isPublicSyncSafe = true,
                    rejectedReason = null
                )
            }
            norm.startsWith("rf:tg:") -> {
                val p = norm.substring(6).trim()
                if (p.isEmpty()) {
                    nonIdentity(norm, "empty_payload")
                } else {
                    val isInterop = listOf("interop", "mutual", "tac_shared", "shared", "vtac", "utac", "7tac", "8tac")
                        .any { p.contains(it) }
                    ResolvedFacetAuthority(
                        facetKeyNorm = "rf:tg:$p",
                        ruleId = "facet:rf_talkgroup",
                        identityScope = "ORG_CHANNEL",
                        entityContinuity = "NEVER_MERGE",
                        agencyInheritance = if (isInterop) "PRIOR_ONLY" else "ABSOLUTE",
                        crossLinkMode = "NONE",
                        defaultWhatCode = "TACTICAL_RADIO",
                        canonicalNounEn = "Tactical RF",
                        canonicalNounEs = "RF Tactico",
                        isPublicSyncSafe = !isInterop,
                        rejectedReason = if (isInterop) "interop_talkgroup" else null
                    )
                }
            }
            norm.startsWith("rf:rep:") -> {
                val p = norm.substring(7).trim()
                if (p.isEmpty()) nonIdentity(norm, "empty_payload") else ResolvedFacetAuthority(
                    facetKeyNorm = "rf:rep:$p",
                    ruleId = "facet:rf_repeater",
                    identityScope = "INFRASTRUCTURE",
                    entityContinuity = "SAME_ENTITY",
                    agencyInheritance = "PRIOR_ONLY",
                    crossLinkMode = "NONE",
                    defaultWhatCode = "INFRASTRUCTURE",
                    canonicalNounEn = "Repeater",
                    canonicalNounEs = "Repetidor",
                    isPublicSyncSafe = false,
                    rejectedReason = null
                )
            }
            norm.startsWith("ssid:") -> {
                val p = norm.substring(5).trim()
                if (p.isEmpty()) nonIdentity(norm, "empty_payload") else ResolvedFacetAuthority(
                    facetKeyNorm = "ssid:$p",
                    ruleId = "facet:agency_ssid",
                    identityScope = "ORG_CHANNEL",
                    entityContinuity = "NEVER_MERGE",
                    agencyInheritance = "PRIOR_ONLY",
                    crossLinkMode = "NONE",
                    defaultWhatCode = "EQUIPPED_VEHICLE",
                    canonicalNounEn = "Equipped Vehicle",
                    canonicalNounEs = "Vehiculo Equipado",
                    isPublicSyncSafe = false,
                    rejectedReason = null
                )
            }
            norm.startsWith("adsb:callsign:") -> {
                val p = norm.substring(14).trim()
                if (p.isEmpty()) nonIdentity(norm, "empty_payload") else ResolvedFacetAuthority(
                    facetKeyNorm = "adsb:callsign:$p",
                    ruleId = "facet:adsb_callsign",
                    identityScope = "NONE",
                    entityContinuity = "NEVER_MERGE",
                    agencyInheritance = "PRIOR_ONLY",
                    crossLinkMode = "NONE",
                    defaultWhatCode = "AIRCRAFT",
                    canonicalNounEn = "Aircraft",
                    canonicalNounEs = "Aeronave",
                    isPublicSyncSafe = false,
                    rejectedReason = null
                )
            }
            else -> nonIdentity(norm, "unrecognized_facet")
        }
    }
}
