package org.tucsoncommunity.kokoho.online

import android.content.Context
import org.tucsoncommunity.kokoho.detect.Category

/**
 * Ambient threats not originating from local BLE/Wi-Fi devices (police/agency aircraft overhead).
 */
object AmbientThreats {

    data class Threat(val score: Int, val label: String, val category: Category)

    /** Latest aircraft alert with timestamp. */
    @Volatile var aircraft: Pair<Long, Threat>? = null

    private const val ONLINE_TTL_MS = 3 * 60_000L

    fun clear() {
        aircraft = null
    }

    /** The strongest current ambient threat scoring 40 or more, if any. */
    fun top(@Suppress("UNUSED_PARAMETER") context: Context, now: Long = System.currentTimeMillis()): Threat? =
        aircraft?.takeIf { now - it.first < ONLINE_TTL_MS }?.second?.takeIf { it.score >= 40 }
}
