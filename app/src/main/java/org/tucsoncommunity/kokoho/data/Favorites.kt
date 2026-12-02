package org.tucsoncommunity.kokoho.data

import android.content.Context
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2

/** In-memory mirror of favorited devices/entities in `kokoho_v2.db` for fast list filtering. */
object Favorites {
    @Volatile private var macs: Set<String> = emptySet()

    fun contains(mac: String) = mac in macs

    suspend fun load(context: Context) {
        macs = KokohoDatabaseV2.getFavorites(context)
    }

    /** Stars / un-stars a device in `kokoho_v2.db`. */
    suspend fun set(context: Context, mac: String, favorite: Boolean, name: String?, vendor: String?, type: String?) {
        KokohoDatabaseV2.setFavorite(context, mac, favorite)
        macs = if (favorite) macs + mac else macs - mac
    }
}
