package org.tucsoncommunity.kokoho.ui

import android.content.Context
import org.tucsoncommunity.kokoho.data.DeviceNames
import org.tucsoncommunity.kokoho.data.Favorites
import org.tucsoncommunity.kokoho.data.WhitelistCache
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.detect.Tier
import org.tucsoncommunity.kokoho.util.ProximityUtil
import java.text.DateFormat
import java.util.Date

/** The device list's row look, shared by the main list and saved snapshots so both read the same. */
object DeviceRows {
    const val BLUETOOTH_TAG_COLOR = 0xFF1565C0.toInt()
    const val WIFI_TAG_COLOR = 0xFF00838F.toInt()
    const val WEAK_COLOR = 0xFFB26A00.toInt()
    const val WHITELIST_COLOR = 0xFF6B7B80.toInt()

    /** A match's tag, the same on every kind of row: "BODY CAM · strong 90%". */
    fun matchTag(name: String, confidence: Int) = "$name · ${Tier.of(confidence).label} $confidence%"

    /** The network name a flagged router's row shows next to its address, or null for every other row. */
    fun routerSsid(flagged: Boolean, sources: Set<Advert.Source>, name: String?, type: String?): String? =
        name?.takeIf { flagged && Advert.Source.WIFI in sources && type != null && DeviceIntel.isRouter(type) }

    /** A row's second line: the address, then [ssid] when it has one, then [vendor]. */
    fun subtitle(mac: String, ssid: String?, vendor: String?) =
        listOfNotNull(mac, ssid?.let { "\"$it\"" }, vendor).joinToString(" · ")

    /** How long ago, the same on every row. */
    fun ago(sec: Long) = when {
        sec < 2 -> "now"
        sec < 60 -> "${sec}s ago"
        else -> "${sec / 60} min ago"
    }

    /** An ordinary (not flagged) row's tag: the radios it was heard on. */
    fun radioTag(sources: Set<Advert.Source>, lora: Boolean = false): String = when {
        lora -> "LORA"
        Advert.Source.BLE in sources && Advert.Source.WIFI in sources -> "BLUETOOTH + WIFI"
        Advert.Source.WIFI in sources -> "WIFI"
        else -> "BLUETOOTH"
    }

    fun radioColor(sources: Set<Advert.Source>): Int = if (Advert.Source.BLE in sources) BLUETOOTH_TAG_COLOR else WIFI_TAG_COLOR

    /** A match's colour: weak matches amber, others their category's. */
    fun matchColor(context: Context, category: Category, tier: Tier): Int =
        ThemeManager.ink(context, if (tier == Tier.WEAK) WEAK_COLOR else category.colorArgb)
}
