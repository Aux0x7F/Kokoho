package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.sdr.FreqNames
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures.KARR_DEALER_BLE_ALARM_REGEX
import org.tucsoncommunity.kokoho.util.Units
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs
import kotlin.math.roundToInt
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.LearnedMacIntel
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.LearnedMacBlock
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeMac
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.routerRadioGroupKey
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isHighValueUnitSsid
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isIgnoredInfrastructureOrRetail
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.invalidateSignatureMemoCaches

/**
 * Corroborated MAC intelligence cache and learned NIC sub-block allocation tracker.
 */
object KokohoMacIntelStore {
    private const val KEY_LEARNED_MACS_JSON = "learned_macs_v2"
    private const val KEY_LEARNED_BLOCKS_JSON = "learned_blocks_v2"
    private val learnedMacCache = java.util.concurrent.ConcurrentHashMap<String, LearnedMacIntel>()
    @Volatile private var learnedBlockCache: List<LearnedMacBlock> = emptyList()
    @Volatile private var learnedIntelLoaded = false

    fun parseMacOuiAndNic(rawMacOrFacet: String): Triple<String, Long, String>? {
        val cleaned = rawMacOrFacet.trim().removePrefix("hw:mac:").uppercase()
        val hex = cleaned.filter { it in '0'..'9' || it in 'A'..'F' }
        if (hex.length != 12) return null
        val oui = "${hex.substring(0, 2)}:${hex.substring(2, 4)}:${hex.substring(4, 6)}"
        val nic = hex.substring(6, 12).toLongOrNull(16) ?: return null
        val canonical = hex.chunked(2).joinToString(":")
        return Triple(oui, nic, canonical)
    }

    private fun ensureLearnedIntelLoaded(context: Context?) {
        if (learnedIntelLoaded || context == null) return
        synchronized(this) {
            if (learnedIntelLoaded) return
            val prefs = KokohoPrefsStore.settings(context)
            if (prefs.contains("learned_macs_v1") || prefs.contains("learned_blocks_v1")) {
                prefs.edit {
                    remove("learned_macs_v1")
                    remove("learned_blocks_v1")
                }
            }
            runCatching {
                val mRaw = prefs.getString(KEY_LEARNED_MACS_JSON, null)
                if (!mRaw.isNullOrBlank()) {
                    val mType = object : TypeToken<List<LearnedMacIntel>>() {}.type
                    val list: List<LearnedMacIntel> = Gson().fromJson(mRaw, mType) ?: emptyList()
                    for (m in list) {
                        val upMac = m.mac.uppercase()
                        if (upMac.startsWith("40:84:32:") ||
                            upMac.startsWith("24:79:2A:") ||
                            upMac.startsWith("AC:82:47:") ||
                            upMac.startsWith("C8:B3:73:") ||
                            upMac.startsWith("00:11:AB:") ||
                            upMac.startsWith("D8:12:65:") ||
                            upMac.startsWith("60:E3:27:") ||
                            upMac.startsWith("18:EE:86:41:88:") ||
                            isIgnoredInfrastructureOrRetail(upMac, m.ssidHint) ||
                            KARR_DEALER_BLE_ALARM_REGEX.containsMatchIn(m.label) ||
                            KARR_DEALER_BLE_ALARM_REGEX.matches(m.ssidHint)
                        ) {
                            continue
                        }
                        val fixed = when {
                            (upMac.startsWith("00:30:44:74:") || upMac.startsWith("06:30:44:74:")) &&
                                KokohoDatabaseV2.normalizeAgencyCodeV2(m.agencyId) != "COUNTY_SHERIFF" ->
                                m.copy(agencyId = "COUNTY_SHERIFF", label = "County Sheriff Fleet Router (IBR1700)")
                            upMac.startsWith("00:30:44:22:8") && m.agencyId != "FIRE" ->
                                m.copy(agencyId = "FIRE", label = "Fire")
                            else -> m.copy(agencyId = KokohoDatabaseV2.normalizeAgencyCodeV2(m.agencyId))
                        }
                        learnedMacCache[upMac] = fixed
                    }
                }
                val bRaw = prefs.getString(KEY_LEARNED_BLOCKS_JSON, null)
                if (!bRaw.isNullOrBlank()) {
                    val bType = object : TypeToken<List<LearnedMacBlock>>() {}.type
                    learnedBlockCache = Gson().fromJson(bRaw, bType) ?: emptyList()
                }
            }
            learnedIntelLoaded = true
        }
    }

    private fun persistLearnedIntel(context: Context) {
        val macs = learnedMacCache.values.sortedByDescending { it.updatedAtMs }.take(250)
        val blocks = learnedBlockCache.take(60)
        KokohoPrefsStore.settings(context).edit {
            putString(KEY_LEARNED_MACS_JSON, Gson().toJson(macs))
            putString(KEY_LEARNED_BLOCKS_JSON, Gson().toJson(blocks))
        }
    }

    private val NON_BLOCK_LEARNING_OUIs = setOf(
        "9C:05:D6", "D8:B3:70", "00:58:28", "04:F0:21", "00:40:29", "00:80:48", "24:B2:B9", "40:84:32"
    )

    fun mergeRemoteMacIntel(
        context: Context,
        macs: List<LearnedMacIntel>,
        blocks: List<LearnedMacBlock>
    ) {
        ensureLearnedIntelLoaded(context)
        var changed = false
        for (m in macs) {
            val k = normalizeMac(m.mac)
            if (k.take(8) in NON_BLOCK_LEARNING_OUIs ||
                k.startsWith("18:EE:86:41:88:") ||
                isIgnoredInfrastructureOrRetail(k, m.ssidHint)
            ) continue
            val prev = learnedMacCache[k]
            if (prev == null || m.updatedAtMs >= prev.updatedAtMs || m.corroboratedHits >= prev.corroboratedHits) {
                learnedMacCache[k] = m.copy(mac = k)
                changed = true
            }
        }
        val validBlocks = blocks.filter { it.ouiPrefix.uppercase() !in NON_BLOCK_LEARNING_OUIs && it.confirmedCount >= 2 }
        if (validBlocks.isNotEmpty() || blocks.isEmpty()) {
            learnedBlockCache = validBlocks
            changed = true
        }
        if (changed) {
            invalidateSignatureMemoCaches()
            persistLearnedIntel(context)
        }
    }

    fun recordLocalMacCorroboration(
        context: Context?,
        mac: String,
        agency: KokohoAgency,
        label: String,
        isCorroborated: Boolean,
        capabilities: List<String> = emptyList(),
        ssidHint: String = "",
        nowMs: Long = System.currentTimeMillis()
    ) {
        ensureLearnedIntelLoaded(context)
        val (oui, nic, canonical) = parseMacOuiAndNic(mac) ?: return
        if (oui in NON_BLOCK_LEARNING_OUIs ||
            canonical.startsWith("18:EE:86:41:88:") ||
            isIgnoredInfrastructureOrRetail(canonical, ssidHint)
        ) return
        val prev = learnedMacCache[canonical]
        val mergedCaps = ((prev?.capabilities.orEmpty()) + capabilities).distinct()
        val delta = when {
            isCorroborated -> 0.14
            isHighValueUnitSsid(ssidHint) -> 0.08
            else -> 0.02
        }
        val nextScore = if (prev == null) {
            if (isCorroborated) 0.80 else 0.45
        } else {
            (prev.reputationScore + delta).coerceIn(0.15, 0.99)
        }
        val preferNew = prev == null || isCorroborated && (agency.priorityRank < prev.agencyEnum.priorityRank || prev.corroboratedHits == 0)
        val nextDays = if (prev == null) {
            1
        } else if ((nowMs / 86_400_000L) != (prev.updatedAtMs / 86_400_000L)) {
            prev.distinctDays + 1
        } else {
            prev.distinctDays
        }
        learnedMacCache[canonical] = LearnedMacIntel(
            mac = canonical,
            ouiPrefix = oui,
            nicU24 = nic,
            agencyId = if (preferNew) agency.id else prev!!.agencyId,
            label = if (preferNew && label.isNotBlank()) label else prev?.label.orEmpty().ifBlank { agency.friendlyLabel },
            reputationScore = nextScore,
            corroboratedHits = (prev?.corroboratedHits ?: 0) + if (isCorroborated) 1 else 0,
            totalHits = (prev?.totalHits ?: 0) + 1,
            distinctDays = nextDays,
            distinctH3Res10 = prev?.distinctH3Res10 ?: 1,
            associationPattern = prev?.associationPattern ?: "TRANSIENT",
            capabilities = mergedCaps,
            ssidHint = ssidHint.ifBlank { prev?.ssidHint.orEmpty() },
            updatedAtMs = nowMs
        )
        // Recompute local contiguous OUI blocks only when we have >= 2 distinct physical routers (`routerRadioGroupKey`)
        // with multi-day corroborated hits in the same OUI+agency (so dual-band `:08`/`:0C` on 1 router never self-forms a block!)
        val grouped = learnedMacCache.values
            .filter {
                it.ouiPrefix !in NON_BLOCK_LEARNING_OUIs &&
                    it.corroboratedHits >= 3 &&
                    it.distinctDays >= 2 &&
                    it.reputationScore >= 0.88
            }
            .groupBy { it.ouiPrefix to it.agencyId }
        val newBlocks = ArrayList<LearnedMacBlock>()
        for ((key, members) in grouped) {
            val sorted = members.sortedBy { it.nicU24 }
            val cluster = mutableListOf<LearnedMacIntel>()
            fun maybeAddCluster() {
                val distinctRouters = cluster.map { routerRadioGroupKey(it.mac) }.distinct().size
                if (distinctRouters >= 2) {
                    newBlocks.add(buildLocalBlock(key.first, key.second, cluster, distinctRouters))
                }
            }
            for (m in sorted) {
                val last = cluster.lastOrNull()
                if (last != null && m.nicU24 - last.nicU24 > 0x001000L) {
                    maybeAddCluster()
                    cluster.clear()
                }
                cluster.add(m)
            }
            maybeAddCluster()
        }
        if (newBlocks.isNotEmpty()) {
            val merged = (newBlocks + learnedBlockCache).distinctBy { "${it.ouiPrefix}|${it.startMac}|${it.endMac}" }
            learnedBlockCache = merged.sortedByDescending { it.confirmedCount }
        }
        if (context != null) persistLearnedIntel(context)
    }

    private fun buildLocalBlock(oui: String, agencyId: String, cluster: List<LearnedMacIntel>, distinctRouters: Int): LearnedMacBlock {
        val minNic = cluster.first().nicU24
        val maxNic = cluster.last().nicU24
        val mean = cluster.sumOf { it.reputationScore } / cluster.size.toDouble()
        val bonus = (distinctRouters.toDouble() / 6.0).coerceAtMost(0.18)
        return LearnedMacBlock(
            ouiPrefix = oui,
            startMac = cluster.first().mac,
            endMac = cluster.last().mac,
            minNicU24 = minNic,
            maxNicU24 = maxNic,
            agencyId = agencyId,
            label = cluster.first().label,
            confirmedCount = distinctRouters,
            confidenceBoost = (mean + bonus).coerceIn(0.40, 0.99)
        )
    }

    fun lookupMacIntel(context: Context?, mac: String): LearnedMacIntel? {
        ensureLearnedIntelLoaded(context)
        return learnedMacCache[normalizeMac(mac)]
    }


    fun lookupAssignedMacBlock(context: Context?, mac: String): LearnedMacBlock? {
        ensureLearnedIntelLoaded(context)
        val (oui, nic, _) = parseMacOuiAndNic(mac) ?: return null
        return learnedBlockCache.firstOrNull {
            it.ouiPrefix == oui && nic >= (it.minNicU24 - 0x40L).coerceAtLeast(0L) && nic <= it.maxNicU24 + 0x40L
        }
    }

}
