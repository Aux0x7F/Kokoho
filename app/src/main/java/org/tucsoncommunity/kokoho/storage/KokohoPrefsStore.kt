package org.tucsoncommunity.kokoho.storage

import android.content.Context
import android.content.SharedPreferences

/**
 * Single owner of Android [SharedPreferences] custody across Kokoho.
 *
 * All persisted preference state is consolidated into exactly two canonical files:
 * 1. [TRUST_PREFS] (`kokoho_trust_prefs`): device enrollment, seat roles, revocation state,
 *    and Android Keystore-wrapped secrets.
 * 2. [SETTINGS_PREFS] (`kokoho_settings_prefs`): user preferences, caution level/radius,
 *    locale, theme, units, agency visibility, sharing toggles, panic dismissals, and
 *    lightweight operational flags.
 *
 * On first access, any keys present in legacy SharedPreferences XML files are transparently
 * copied once into the appropriate canonical file without overwriting newer values.
 * Selective cache resets (`databases/kokoho_v2.db*`) leave both canonical preference files
 * completely intact.
 */
object KokohoPrefsStore {

    const val TRUST_PREFS = "kokoho_trust_prefs"
    const val SETTINGS_PREFS = "kokoho_settings_prefs"

    const val KEY_MIGRATED_TRUST_V1 = "__kokoho_migrated_trust_v1"
    const val KEY_MIGRATED_SETTINGS_V1 = "__kokoho_migrated_settings_v1"

    const val PREFIX_SECURE_STORE = "sec_"
    const val PREFIX_ALERT_LOG = "alert_log_"
    const val PREFIX_ALERT_MUTES = "alert_mutes_"
    const val PREFIX_DEVICE_NAMES = "device_names_"
    const val PREFIX_TRACKER_MUTES = "tracker_mutes_"
    const val PREFIX_TRUSTED_NETWORKS = "trusted_networks_"
    const val PREFIX_TRUST_RULES = "trust_rules_"
    const val PREFIX_OUI_WATCHLIST = "oui_watchlist_"
    const val PREFIX_CUSTOM_THEMES = "custom_themes_"
    const val PREFIX_MAP_SAFETY = "map_safety_"
    const val PREFIX_CRASH_LOG = "crash_log_"
    const val PREFIX_FALSE_ALERTS = "false_alerts_"
    const val PREFIX_FLOATING_MAP = "floating_map_"
    const val PREFIX_THREAT_BUBBLE = "threat_bubble_"

    private data class LegacySource(
        val fileName: String,
        val keyPrefix: String = ""
    )

    private val LEGACY_TRUST_SOURCES = listOf(
        LegacySource("kokoho_device_trust"),
        LegacySource("kokoho_priority_vault"),
        LegacySource("secure_store", PREFIX_SECURE_STORE)
    )

    private val LEGACY_SETTINGS_SOURCES = listOf(
        LegacySource("rf_sentinel_prefs"),
        LegacySource("sdr_private"),
        LegacySource("kokoho_agency_prefs"),
        LegacySource("kokoho_hub_prefs"),
        LegacySource("kokoho_locale_prefs"),
        LegacySource("kokoho_panic_prefs"),
        LegacySource("kokoho_field_telemetry_prefs"),
        LegacySource("nav_places"),
        LegacySource("oui_watchlist_prefs", PREFIX_OUI_WATCHLIST),
        LegacySource("alert_log", PREFIX_ALERT_LOG),
        LegacySource("alert_mutes", PREFIX_ALERT_MUTES),
        LegacySource("device_names", PREFIX_DEVICE_NAMES),
        LegacySource("tracker_mutes", PREFIX_TRACKER_MUTES),
        LegacySource("trusted_networks", PREFIX_TRUSTED_NETWORKS),
        LegacySource("trust_rules", PREFIX_TRUST_RULES),
        LegacySource("custom_themes", PREFIX_CUSTOM_THEMES),
        LegacySource("map_safety", PREFIX_MAP_SAFETY),
        LegacySource("crash_log", PREFIX_CRASH_LOG),
        LegacySource("false_alerts", PREFIX_FALSE_ALERTS),
        LegacySource("floating_map", PREFIX_FLOATING_MAP),
        LegacySource("threat_bubble", PREFIX_THREAT_BUBBLE)
    )

    private val trustLock = Any()
    private val settingsLock = Any()

    /**
     * Returns the canonical trust preference store (`kokoho_trust_prefs`), running one-time
     * idempotent migration from legacy trust/secret files on first access.
     */
    fun trust(context: Context): SharedPreferences {
        val app = context.applicationContext ?: context
        val prefs = app.getSharedPreferences(TRUST_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_MIGRATED_TRUST_V1, false)) {
            synchronized(trustLock) {
                if (!prefs.getBoolean(KEY_MIGRATED_TRUST_V1, false)) {
                    migrateSources(app, prefs, LEGACY_TRUST_SOURCES, KEY_MIGRATED_TRUST_V1)
                }
            }
        }
        return prefs
    }

    /**
     * Returns the canonical settings preference store (`kokoho_settings_prefs`), running one-time
     * idempotent migration from legacy preference files on first access.
     */
    fun settings(context: Context): SharedPreferences {
        val app = context.applicationContext ?: context
        val prefs = app.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_MIGRATED_SETTINGS_V1, false)) {
            synchronized(settingsLock) {
                if (!prefs.getBoolean(KEY_MIGRATED_SETTINGS_V1, false)) {
                    migrateSources(app, prefs, LEGACY_SETTINGS_SOURCES, KEY_MIGRATED_SETTINGS_V1)
                }
            }
        }
        return prefs
    }

    /**
     * Reads a string value from a legacy preference file (if it still holds one) without
     * overwriting anything in the canonical stores. Used during one-time DB v2 upgrades.
     */
    fun readLegacyString(context: Context, legacyFile: String, key: String): String? {
        val app = context.applicationContext ?: context
        return runCatching {
            app.getSharedPreferences(legacyFile, Context.MODE_PRIVATE).getString(key, null)
        }.getOrNull()
    }

    /**
     * Removes specific sensitive or already-migrated keys from a legacy preference file if present.
     */
    fun purgeLegacyKeys(context: Context, legacyFile: String, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val app = context.applicationContext ?: context
        runCatching {
            val legacy = app.getSharedPreferences(legacyFile, Context.MODE_PRIVATE)
            if (keys.any { legacy.contains(it) }) {
                val editor = legacy.edit()
                for (k in keys) editor.remove(k)
                editor.commit()
            }
        }
    }

    /** Clears a non-auth cache SharedPreferences file (for example `kokoho_landed_air`). */
    fun clearCacheFile(context: Context, fileName: String) {
        if (fileName == TRUST_PREFS || fileName == SETTINGS_PREFS) return
        val app = context.applicationContext ?: context
        runCatching {
            app.getSharedPreferences(fileName, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    fun isInternalMigrationKey(key: String): Boolean =
        key == KEY_MIGRATED_TRUST_V1 || key == KEY_MIGRATED_SETTINGS_V1

    private fun migrateSources(
        app: Context,
        target: SharedPreferences,
        sources: List<LegacySource>,
        markerKey: String
    ) {
        val existing = target.all
        val editor = target.edit()
        for (src in sources) {
            val legacyEntries = runCatching {
                app.getSharedPreferences(src.fileName, Context.MODE_PRIVATE).all
            }.getOrNull().orEmpty()
            if (legacyEntries.isEmpty()) continue
            for ((rawKey, value) in legacyEntries) {
                if (rawKey.isNullOrEmpty() || value == null) continue
                if (isInternalMigrationKey(rawKey)) continue
                val destKey = if (src.keyPrefix.isEmpty()) rawKey else src.keyPrefix + rawKey
                if (existing.containsKey(destKey)) continue
                putTyped(editor, destKey, value)
            }
        }
        editor.putBoolean(markerKey, true)
        editor.commit()
    }

    private fun putTyped(editor: SharedPreferences.Editor, key: String, value: Any) {
        when (value) {
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is String -> editor.putString(key, value)
            is Set<*> -> {
                val copy = LinkedHashSet<String>(value.size)
                for (item in value) {
                    if (item != null) copy.add(item.toString())
                }
                editor.putStringSet(key, copy)
            }
        }
    }
}
