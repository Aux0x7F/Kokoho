package org.tucsoncommunity.kokoho.usb

import org.tucsoncommunity.kokoho.detect.Advert
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks which active local radio heard a device recently (onboard phone radios, USB Wi-Fi monitor
 * adapter, or USB Bluetooth adapter).
 */
class RecentMacs(private val windowMs: Long = HeardBy.WINDOW_MS) {
    private val last = ConcurrentHashMap<String, Long>()

    fun mark(mac: String, now: Long = System.currentTimeMillis()) {
        last[mac.uppercase()] = now
        if (last.size > MAX_MACS) last.entries.removeAll { now - it.value >= windowMs }
    }

    fun recent(mac: String, now: Long = System.currentTimeMillis()): Boolean {
        val key = mac.uppercase()
        val t = last[key] ?: return false
        if (now - t < windowMs) return true
        last.remove(key, t)
        return false
    }

    fun within(mac: String, ms: Long, now: Long = System.currentTimeMillis()): Boolean =
        last[mac.uppercase()]?.let { now - it < ms } == true

    fun recentKeys(now: Long = System.currentTimeMillis()): Set<String> =
        last.entries.asSequence()
            .filter { now - it.value < windowMs }
            .map { it.key }
            .toSet()

    fun clear() = last.clear()

    private companion object { const val MAX_MACS = 5_000 }
}

object HeardBy {
    const val WINDOW_MS = 5 * 60_000L

    /** USB Wi-Fi adapter in monitor mode. */
    val usb = RecentMacs()
    /** USB Bluetooth adapter. */
    val usbBt = RecentMacs()
    /** Phone's own onboard BLE / Wi-Fi radios. */
    val phone = RecentMacs()

    fun ownRecent(mac: String): Boolean = phone.recent(mac) || usb.recent(mac) || usbBt.recent(mac)

    fun own(mac: String, source: Advert.Source, name: String? = null): String = when {
        usb.recent(mac) -> "USB WiFi"
        usbBt.recent(mac) -> "USB Bluetooth"
        source == Advert.Source.WIFI -> "WiFi"
        else -> "Bluetooth"
    }

    fun tag(mac: String, source: Advert.Source, name: String? = null): String = own(mac, source, name)
}
