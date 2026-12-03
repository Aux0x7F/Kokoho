package org.tucsoncommunity.kokoho.storage

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KokohoPrefsStoreTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        val allFiles = listOf(
            KokohoPrefsStore.TRUST_PREFS,
            KokohoPrefsStore.SETTINGS_PREFS,
            "rf_sentinel_prefs",
            "kokoho_agency_prefs",
            "kokoho_panic_prefs",
            "kokoho_locale_prefs",
            "kokoho_device_trust",
            "kokoho_priority_vault",
            "secure_store",
            "map_safety",
            "crash_log"
        )
        for (name in allFiles) {
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun legacySettingsAndTrustMigrateWithoutOverwritingNewerValues() {
        // Seed legacy XML files before first access to KokohoPrefsStore.
        ctx.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE).edit()
            .putInt("aircraft_alert_miles", 5)
            .putBoolean("upside_down", true)
            .putString("shared_key_newer_wins", "legacy_value")
            .commit()

        ctx.getSharedPreferences("kokoho_agency_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("imperial_units", false)
            .putBoolean("map_military_enabled_v1", true)
            .commit()

        ctx.getSharedPreferences("kokoho_panic_prefs", Context.MODE_PRIVATE).edit()
            .putStringSet("dismissed_false_alarm_ids", setOf("panic-fa-1"))
            .commit()

        ctx.getSharedPreferences("kokoho_locale_prefs", Context.MODE_PRIVATE).edit()
            .putString("locale_override", "es")
            .commit()

        ctx.getSharedPreferences("map_safety", Context.MODE_PRIVATE).edit()
            .putLong("armed_at", 123456L)
            .putBoolean("opengl", true)
            .commit()

        ctx.getSharedPreferences("kokoho_device_trust", Context.MODE_PRIVATE).edit()
            .putString("trust_status", "ENROLLED")
            .putString("trust_role", "VALIDATOR")
            .putString("trust_newer_wins", "legacy_trust")
            .commit()

        ctx.getSharedPreferences("secure_store", Context.MODE_PRIVATE).edit()
            .putString("api_token", "sealed_blob_v1")
            .commit()

        // Pre-seed newer values directly in the canonical files prior to migration.
        ctx.getSharedPreferences(KokohoPrefsStore.SETTINGS_PREFS, Context.MODE_PRIVATE).edit()
            .putString("shared_key_newer_wins", "newer_canonical_value")
            .commit()

        ctx.getSharedPreferences(KokohoPrefsStore.TRUST_PREFS, Context.MODE_PRIVATE).edit()
            .putString("trust_newer_wins", "newer_canonical_trust")
            .commit()

        val settings = KokohoPrefsStore.settings(ctx)
        assertTrue(settings.getBoolean(KokohoPrefsStore.KEY_MIGRATED_SETTINGS_V1, false))
        assertEquals(5, settings.getInt("aircraft_alert_miles", -1))
        assertTrue(settings.getBoolean("upside_down", false))
        assertFalse(settings.getBoolean("imperial_units", true))
        assertTrue(settings.getBoolean("map_military_enabled_v1", false))
        assertEquals(setOf("panic-fa-1"), settings.getStringSet("dismissed_false_alarm_ids", emptySet()))
        assertEquals("es", settings.getString("locale_override", ""))
        assertEquals(123456L, settings.getLong(KokohoPrefsStore.PREFIX_MAP_SAFETY + "armed_at", 0L))
        assertTrue(settings.getBoolean(KokohoPrefsStore.PREFIX_MAP_SAFETY + "opengl", false))
        assertEquals("newer_canonical_value", settings.getString("shared_key_newer_wins", null))

        val trust = KokohoPrefsStore.trust(ctx)
        assertTrue(trust.getBoolean(KokohoPrefsStore.KEY_MIGRATED_TRUST_V1, false))
        assertEquals("ENROLLED", trust.getString("trust_status", null))
        assertEquals("VALIDATOR", trust.getString("trust_role", null))
        assertEquals("sealed_blob_v1", trust.getString(KokohoPrefsStore.PREFIX_SECURE_STORE + "api_token", null))
        assertEquals("newer_canonical_trust", trust.getString("trust_newer_wins", null))

        // Verify idempotency: updating canonical value is not overwritten on subsequent accesses.
        settings.edit().putInt("aircraft_alert_miles", 2).commit()
        assertEquals(2, KokohoPrefsStore.settings(ctx).getInt("aircraft_alert_miles", -1))
    }

    @Test
    fun noDirectGetSharedPreferencesOutsideKokohoPrefsStore() {
        assertEquals("kokoho_trust_prefs", KokohoPrefsStore.TRUST_PREFS)
        assertEquals("kokoho_settings_prefs", KokohoPrefsStore.SETTINGS_PREFS)

        val cwd = File(System.getProperty("user.dir") ?: ".")
        val mainJavaDir = when {
            File(cwd, "src/main/java").isDirectory -> File(cwd, "src/main/java")
            File(cwd, "app/src/main/java").isDirectory -> File(cwd, "app/src/main/java")
            else -> throw AssertionError("Cannot locate app/src/main/java from ${cwd.absolutePath}")
        }

        val offenders = ArrayList<String>()
        var scannedCount = 0
        mainJavaDir.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .forEach { file ->
                scannedCount++
                if (file.name == "KokohoPrefsStore.kt") return@forEach
                val text = file.readText(Charsets.UTF_8)
                if (text.contains("getSharedPreferences(")) {
                    val rel = file.relativeTo(mainJavaDir).path.replace('\\', '/')
                    offenders += rel
                }
            }

        assertTrue("Expected to scan Kotlin/Java sources in app/src/main/java", scannedCount > 20)
        assertTrue(
            "Direct getSharedPreferences( calls are forbidden outside KokohoPrefsStore.kt; offenders: $offenders",
            offenders.isEmpty()
        )
    }

    @Test
    fun selectiveCachePurgePreservesCanonicalTrustAndSettings() {
        KokohoPrefsStore.trust(ctx).edit().putString("trust_status", "ENROLLED").commit()
        KokohoPrefsStore.settings(ctx).edit().putString("locale_override", "es").commit()

        val dbFile = ctx.getDatabasePath("kokoho_v2.db")
        dbFile.parentFile?.mkdirs()
        dbFile.writeText("cache")
        assertTrue(dbFile.delete())

        assertEquals("ENROLLED", KokohoPrefsStore.trust(ctx).getString("trust_status", null))
        assertEquals("es", KokohoPrefsStore.settings(ctx).getString("locale_override", null))
    }
}
