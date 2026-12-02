package org.tucsoncommunity.kokoho.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2

/**
 * In-memory mirror of the whitelist table (`kokoho_v2.db`), so the scanner (many results per
 * second) and the live list can check it without a DB query each time.
 */
object WhitelistCache {

    @Volatile
    private var macs: Set<String> = emptySet()

    /**
     * Trusted devices, trackers the user chose to ignore (see [TrackerMutes]), WiFi networks trusted by name
     * ([TrustedNetworks]) and devices a whitelist rule matches ([TrustRules]).
     */
    fun contains(mac: String): Boolean =
        mac in macs || KokohoDatabaseV2.isWhitelistedInTable(mac) ||
            TrackerMutes.isMuted(mac) || TrustedNetworks.contains(mac) || TrustRules.contains(mac)

    /** Only the user's whitelist table (not ignored trackers). */
    fun inTable(mac: String): Boolean = mac in macs || KokohoDatabaseV2.isWhitelistedInTable(mac)

    /** Starts mirroring the table for the lifetime of [scope]. */
    fun start(context: Context, scope: CoroutineScope) {
        scope.launch {
            KokohoDatabaseV2.whitelistFlow(context).collect { list ->
                macs = list.mapTo(HashSet()) { it.mac }
            }
        }
    }
}
