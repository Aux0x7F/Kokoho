package org.tucsoncommunity.kokoho.data

import android.content.Context
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.service.DeviceRegistry

/**
 * Alerts you marked as false (`kokoho_v2.db`), kept to look at later and export.
 * Marking one also mutes the device ([AlertMutes], until you take it off the list).
 */
object FalseAlerts {

    /** The match as it was when marked, in the match log's shape so its list and exports are reused, plus your note. */
    data class Entry(val match: DetectionEntity, val note: String = "")

    @Synchronized
    fun all(context: Context): List<Entry> = KokohoDatabaseV2.getFalseAlerts(context)

    fun contains(context: Context, mac: String) = all(context).any { it.match.mac == mac }

    @Synchronized
    private fun save(context: Context, list: List<Entry>) {
        KokohoDatabaseV2.replaceFalseAlerts(context, list)
    }

    /** Logs [mac]'s alert from what is known now: the live device, else its last persisted entity. Mutes it. */
    suspend fun mark(context: Context, mac: String, note: String): Entry? {
        val s = DeviceRegistry.get(mac)
        val persisted = KokohoEntityLedger.findByUuid(context, mac)
        val hit = s?.best
        val match = when {
            s != null && hit != null -> DetectionEntity(
                mac = mac, label = hit.label, source = s.source.name, rssi = s.rssi, timestamp = System.currentTimeMillis(),
                latitude = (s.bestPosition ?: s.path.lastOrNull())?.lat ?: persisted?.lat,
                longitude = (s.bestPosition ?: s.path.lastOrNull())?.lon ?: persisted?.lon,
                category = hit.category.name, confidence = hit.confidence, evidence = hit.evidence,
                vendor = s.vendor, deviceName = s.name, radio = s.advert?.let { DeviceIntel.radioSummary(it) }
            )
            persisted != null -> DetectionEntity(
                mac = persisted.uuid,
                label = persisted.friendlyLabel,
                source = "KOKOHO",
                rssi = -65,
                timestamp = System.currentTimeMillis(),
                latitude = persisted.lat,
                longitude = persisted.lon,
                category = persisted.agency.id,
                confidence = persisted.combinedConfidence,
                evidence = persisted.recurrenceSummary,
                vendor = persisted.agency.friendlyLabel,
                deviceName = persisted.whatCode
            )
            else -> return null
        }
        val entry = Entry(match, note.trim())
        add(context, entry)
        return entry
    }

    /** Puts [entry] (back) on the list and mutes its device. */
    fun add(context: Context, entry: Entry) {
        save(context, listOf(entry) + all(context).filter { it.match.mac != entry.match.mac })
        AlertMutes.mute(context, entry.match.mac, AlertMutes.FOREVER)
    }

    /** Takes [mac] off the list and unmutes it. */
    fun remove(context: Context, mac: String) {
        save(context, all(context).filter { it.match.mac != mac })
        AlertMutes.unmute(context, mac)
    }

    /** The rows for the list and the exports: your note first in the evidence. */
    fun rows(context: Context): List<DetectionEntity> = all(context).map { e ->
        if (e.note.isEmpty()) e.match else e.match.copy(evidence = "False alert: ${e.note} · ${e.match.evidence}")
    }
}
