package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class C123ModelPackManagerTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        C123ModelPackManager.resetForTest(ctx)
        // Simulate JVM test environment where native C123 JNI entry points are not loaded.
        C123ModelPackManager.nativeVersionReaderForTest = { null }
        FieldTelemetryLogger.resetForTest()
        FieldTelemetryLogger.setEnabled(ctx, true)
        FieldTelemetryLogger.getTelemetryDir(ctx).listFiles()?.forEach { it.delete() }
    }

    @After
    fun tearDown() {
        C123ModelPackManager.resetForTest(ctx)
        FieldTelemetryLogger.resetForTest()
        FieldTelemetryLogger.getTelemetryDir(ctx).listFiles()?.forEach { it.delete() }
    }

    private fun buildPackBytes(version: String, abi: Int = C123ModelPackManager.EXPECTED_C123_ABI): ByteArray {
        return JSONObject().apply {
            put("pack_version", version)
            put("c123_abi", abi)
            put("channel", "next")
            put("created_at_ms", 1_797_200_000_000L)
        }.toString().toByteArray(Charsets.UTF_8)
    }

    private fun buildManifestBytes(
        version: String,
        abi: Int,
        sha256: String,
        bytes: Long,
        url: String? = "/v1/models/c123/pack"
    ): ByteArray {
        return JSONObject().apply {
            put("pack_version", version)
            put("c123_abi", abi)
            put("sha256", sha256)
            put("bytes", bytes)
            if (url != null) put("url", url)
        }.toString().toByteArray(Charsets.UTF_8)
    }

    @Test
    fun manifestParsingAndAbiMismatchRejection() {
        val samplePack = buildPackBytes("c123-20261214-v1")
        val sampleSha = C123ModelPackManager.sha256Hex(samplePack)

        // Valid manifest with explicit URL
        val parsed = C123ModelPackManager.parseManifest(
            String(buildManifestBytes("c123-20261214-v1", 1, sampleSha, samplePack.size.toLong(), "/v1/models/c123/pack"), Charsets.UTF_8)
        )
        assertNotNull(parsed)
        assertEquals("c123-20261214-v1", parsed!!.packVersion)
        assertEquals(1, parsed.c123Abi)
        assertEquals(sampleSha, parsed.sha256)
        assertEquals(samplePack.size.toLong(), parsed.bytes)
        assertEquals("/v1/models/c123/pack", parsed.url)

        // Valid manifest omitting URL falls back to default path
        val parsedDefaultUrl = C123ModelPackManager.parseManifest(
            String(buildManifestBytes("c123-20261214-v1", 1, sampleSha, samplePack.size.toLong(), null), Charsets.UTF_8)
        )
        assertNotNull(parsedDefaultUrl)
        assertEquals(C123ModelPackManager.DEFAULT_PACK_PATH, parsedDefaultUrl!!.url)

        // Invalid / malformed manifests rejected cleanly
        assertNull(C123ModelPackManager.parseManifest(""))
        assertNull(C123ModelPackManager.parseManifest("{}"))
        assertNull(C123ModelPackManager.parseManifest("""{"pack_version":"v1","c123_abi":1,"sha256":"not-hex"}"""))

        // Higher ABI (2) must be skipped safely without downloading pack or calling loader
        var packFetchCalls = 0
        var loaderCalls = 0
        val base = "https://hub.example.test"
        val resHigher = C123ModelPackManager.syncBlocking(
            context = ctx,
            force = true,
            nowMs = 1_797_200_000_000L,
            hubBaseUrl = base,
            httpFetcher = { url ->
                if (url.endsWith("/manifest")) {
                    buildManifestBytes("c123-future-abi2", abi = 2, sha256 = sampleSha, bytes = samplePack.size.toLong())
                } else {
                    packFetchCalls++
                    samplePack
                }
            },
            packLoader = {
                loaderCalls++
                C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-future-abi2", c123Abi = 2)
            }
        )
        assertEquals(C123ModelPackManager.SyncOutcome.SKIPPED_ABI_MISMATCH, resHigher.outcome)
        assertEquals(C123ModelPackManager.DEFAULT_PACK_VERSION, resHigher.activeVersion)
        assertEquals(C123ModelPackManager.DEFAULT_PACK_VERSION, C123ModelPackManager.activePackVersion())
        assertEquals(0, packFetchCalls)
        assertEquals(0, loaderCalls)
        assertFalse("ABI mismatch must not write active.json", C123ModelPackManager.activePackFile(ctx).exists())

        // Lower ABI (0) must also be skipped safely
        val resLower = C123ModelPackManager.syncBlocking(
            context = ctx,
            force = true,
            nowMs = 1_797_200_005_000L,
            hubBaseUrl = base,
            httpFetcher = { url ->
                if (url.endsWith("/manifest")) {
                    buildManifestBytes("c123-old-abi0", abi = 0, sha256 = sampleSha, bytes = samplePack.size.toLong())
                } else {
                    packFetchCalls++
                    samplePack
                }
            },
            packLoader = {
                loaderCalls++
                C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-old-abi0", c123Abi = 0)
            }
        )
        assertEquals(C123ModelPackManager.SyncOutcome.SKIPPED_ABI_MISMATCH, resLower.outcome)
        assertEquals(0, packFetchCalls)
        assertEquals(0, loaderCalls)
    }

    @Test
    fun sha256MismatchRejectsWithoutOverwritingGoodCacheOrCallingLoader() {
        val base = "https://hub.example.test"
        val goodPack = buildPackBytes("c123-20261214-good")
        val goodSha = C123ModelPackManager.sha256Hex(goodPack)
        val goodManifest = buildManifestBytes("c123-20261214-good", 1, goodSha, goodPack.size.toLong())

        var loaderCalls = 0
        val initial = C123ModelPackManager.syncBlocking(
            context = ctx,
            force = true,
            nowMs = 1_797_200_010_000L,
            hubBaseUrl = base,
            httpFetcher = { url -> if (url.endsWith("/manifest")) goodManifest else goodPack },
            packLoader = { bytes ->
                loaderCalls++
                assertArrayEquals(goodPack, bytes)
                C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-20261214-good", c123Abi = 1)
            }
        )
        assertEquals(C123ModelPackManager.SyncOutcome.UPDATED, initial.outcome)
        assertEquals(1, loaderCalls)
        assertEquals("c123-20261214-good", C123ModelPackManager.activePackVersion())

        // Now serve a corrupt pack whose bytes do NOT match manifest.sha256
        val badPack = buildPackBytes("c123-20261214-tampered")
        val expectedDifferentSha = "a".repeat(64)
        val badManifest = buildManifestBytes("c123-20261214-tampered", 1, expectedDifferentSha, badPack.size.toLong())

        val rejected = C123ModelPackManager.syncBlocking(
            context = ctx,
            force = true,
            nowMs = 1_797_200_020_000L,
            hubBaseUrl = base,
            httpFetcher = { url -> if (url.endsWith("/manifest")) badManifest else badPack },
            packLoader = {
                loaderCalls++
                C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-20261214-tampered", c123Abi = 1)
            }
        )
        assertEquals(C123ModelPackManager.SyncOutcome.REJECTED_SHA_MISMATCH, rejected.outcome)
        assertEquals("Loader must NEVER be called on SHA-256 mismatch", 1, loaderCalls)
        assertEquals("Good active version must remain unchanged", "c123-20261214-good", C123ModelPackManager.activePackVersion())
        assertEquals("Good cached version pref must remain unchanged", "c123-20261214-good", C123ModelPackManager.cachedPackVersion(ctx))
        assertArrayEquals(
            "Existing verified active.json must NEVER be overwritten on SHA-256 mismatch",
            goodPack,
            C123ModelPackManager.activePackFile(ctx).readBytes()
        )
    }

    @Test
    fun validPackDownloadWritesCacheAtomicallyInvokesLoaderAndUpdatesActiveVersion() {
        val base = "https://hub.example.test"
        val packBytes = buildPackBytes("c123-20261214-v3")
        val packSha = C123ModelPackManager.sha256Hex(packBytes)
        val manifestBytes = buildManifestBytes("c123-20261214-v3", 1, packSha, packBytes.size.toLong())

        val requestedUrls = ArrayList<String>()
        var loadedPayload: ByteArray? = null
        var loaderInvocations = 0

        val res = C123ModelPackManager.syncBlocking(
            context = ctx,
            force = true,
            nowMs = 1_797_200_030_000L,
            hubBaseUrl = base,
            httpFetcher = { url ->
                requestedUrls += url
                if (url.endsWith("/manifest")) manifestBytes else packBytes
            },
            packLoader = { bytes ->
                loaderInvocations++
                loadedPayload = bytes
                C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-20261214-v3", c123Abi = 1)
            }
        )

        assertEquals(C123ModelPackManager.SyncOutcome.UPDATED, res.outcome)
        assertEquals("c123-20261214-v3", res.activeVersion)
        assertEquals("c123-20261214-v3", C123ModelPackManager.activePackVersion())
        assertEquals(listOf("$base/v1/models/c123/manifest", "$base/v1/models/c123/pack"), requestedUrls)
        assertEquals(1, loaderInvocations)
        assertNotNull(loadedPayload)
        assertArrayEquals(packBytes, loadedPayload)

        val activeFile = C123ModelPackManager.activePackFile(ctx)
        assertTrue("active.json must exist after valid download", activeFile.isFile)
        assertArrayEquals(packBytes, activeFile.readBytes())
        assertFalse("Staging temp file must not remain after atomic commit", File(activeFile.parentFile, "active.json.tmp").exists())

        val prefs = KokohoPrefsStore.settings(ctx)
        assertEquals("c123-20261214-v3", prefs.getString(C123ModelPackManager.KEY_PACK_VERSION, null))
        assertEquals(packSha, prefs.getString(C123ModelPackManager.KEY_PACK_SHA256, null))
        assertEquals(1, prefs.getInt(C123ModelPackManager.KEY_PACK_ABI, -1))
        assertEquals(1_797_200_030_000L, prefs.getLong(C123ModelPackManager.KEY_PACK_SYNCED_AT_MS, 0L))

        // Second sync with identical manifest must be UP_TO_DATE without downloading pack or reloading
        var packDownloadCount = 0
        val second = C123ModelPackManager.syncBlocking(
            context = ctx,
            force = true,
            nowMs = 1_797_200_040_000L,
            hubBaseUrl = base,
            httpFetcher = { url ->
                if (url.endsWith("/manifest")) manifestBytes else {
                    packDownloadCount++
                    packBytes
                }
            },
            packLoader = {
                loaderInvocations++
                C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-20261214-v3", c123Abi = 1)
            }
        )
        assertEquals(C123ModelPackManager.SyncOutcome.UP_TO_DATE, second.outcome)
        assertEquals(0, packDownloadCount)
        assertEquals(1, loaderInvocations)

        // If native loader rejects a newer pack (e.g. NaN weight), prior good cache stays intact
        val badWeightsPack = buildPackBytes("c123-20261214-v4-bad-weights")
        val badWeightsSha = C123ModelPackManager.sha256Hex(badWeightsPack)
        val badWeightsManifest = buildManifestBytes("c123-20261214-v4-bad-weights", 1, badWeightsSha, badWeightsPack.size.toLong())
        val loaderRejected = C123ModelPackManager.syncBlocking(
            context = ctx,
            force = true,
            nowMs = 1_797_200_050_000L,
            hubBaseUrl = base,
            httpFetcher = { url -> if (url.endsWith("/manifest")) badWeightsManifest else badWeightsPack },
            packLoader = {
                C123ModelPackManager.PackLoadResult(ok = false, error = "non-finite float in relational_weights")
            }
        )
        assertEquals(C123ModelPackManager.SyncOutcome.REJECTED_LOADER, loaderRejected.outcome)
        assertEquals("c123-20261214-v3", C123ModelPackManager.activePackVersion())
        assertArrayEquals(packBytes, activeFile.readBytes())
    }

    @Test
    fun startupAutoLoadVerifiesShaAndAbiAndFallsBackSilentlyWhenInvalid() {
        var loaderCalls = 0

        // 1. Absent cache -> silently falls back to compiled-default
        assertFalse(C123ModelPackManager.ensureCachedPackLoaded(ctx, force = true) {
            loaderCalls++
            C123ModelPackManager.PackLoadResult(ok = true, packVersion = "unexpected", c123Abi = 1)
        })
        assertEquals(0, loaderCalls)
        assertEquals(C123ModelPackManager.DEFAULT_PACK_VERSION, C123ModelPackManager.activePackVersion())

        // 2. Seed valid active.json + matching metadata prefs -> startup loads automatically
        val packBytes = buildPackBytes("c123-20261214-cached")
        val sha = C123ModelPackManager.sha256Hex(packBytes)
        val activeFile = C123ModelPackManager.activePackFile(ctx)
        activeFile.parentFile?.mkdirs()
        activeFile.writeBytes(packBytes)
        KokohoPrefsStore.settings(ctx).edit()
            .putString(C123ModelPackManager.KEY_PACK_VERSION, "c123-20261214-cached")
            .putString(C123ModelPackManager.KEY_PACK_SHA256, sha)
            .putInt(C123ModelPackManager.KEY_PACK_ABI, C123ModelPackManager.EXPECTED_C123_ABI)
            .commit()

        assertTrue(C123ModelPackManager.ensureCachedPackLoaded(ctx, force = true) { bytes ->
            loaderCalls++
            assertArrayEquals(packBytes, bytes)
            C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-20261214-cached", c123Abi = 1)
        })
        assertEquals(1, loaderCalls)
        assertEquals("c123-20261214-cached", C123ModelPackManager.activePackVersion())

        // 3. Tamper with active.json -> startup detects SHA-256 mismatch and skips loader silently
        C123ModelPackManager.resetForTest()
        C123ModelPackManager.nativeVersionReaderForTest = { null }
        activeFile.writeBytes(buildPackBytes("c123-20261214-corrupted"))
        assertFalse(C123ModelPackManager.ensureCachedPackLoaded(ctx, force = true) {
            loaderCalls++
            C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-20261214-corrupted", c123Abi = 1)
        })
        assertEquals("Tampered cache must not invoke native loader", 1, loaderCalls)
        assertEquals(C123ModelPackManager.DEFAULT_PACK_VERSION, C123ModelPackManager.activePackVersion())
    }

    @Test
    fun fieldTelemetryLoggerStampsC123PackVersionOnEvalPassRecords() {
        val baseNowMs = 1_797_200_100_000L
        val loc = Location("test").apply {
            latitude = 32.2226
            longitude = -110.9747
            accuracy = 5f
            time = baseNowMs
        }
        val obs1 = KokohoPostureEngine.RawSensorReportCandidate(
            facetKey = "hw:mac:00:30:44:74:AD:36",
            rawLat = 32.2226,
            rawLon = -110.9747,
            signalDb = -68.0,
            modality = "WIFI_BEACON",
            additionalFacets = emptyList(),
            agency = KokohoAgency.SUSPICIOUS,
            label = "Suspicious Vehicle",
            propClass = "WIFI_24",
            uncertaintyRadiusM = 45.0,
            isDerived = false,
            localSightings = 1,
            ssidHint = "R1900-74AD",
            obsTimestampMs = baseNowMs
        )

        // 1. Default compiled pack version stamped on EVAL_PASS
        FieldTelemetryLogger.recordEvaluationPass(
            context = ctx,
            nowMs = baseNowMs,
            userLoc = loc,
            rawObservations = listOf(obs1),
            activeThreats = emptyList()
        )
        val firstEval = waitForEvalPassRecords(minCount = 1).first()
        assertEquals("EVAL_PASS", firstEval.getString("type"))
        assertEquals(C123ModelPackManager.DEFAULT_PACK_VERSION, firstEval.getString("c123_pack_version"))

        // 2. Hot-swap to a versioned C123 pack and verify subsequent EVAL_PASS stamps the new version
        val packBytes = buildPackBytes("c123-20261214-eval")
        val packSha = C123ModelPackManager.sha256Hex(packBytes)
        val manifestBytes = buildManifestBytes("c123-20261214-eval", 1, packSha, packBytes.size.toLong())
        val syncRes = C123ModelPackManager.syncBlocking(
            context = ctx,
            force = true,
            nowMs = baseNowMs + 5_000L,
            hubBaseUrl = "https://hub.example.test",
            httpFetcher = { url -> if (url.endsWith("/manifest")) manifestBytes else packBytes },
            packLoader = {
                C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-20261214-eval", c123Abi = 1)
            }
        )
        assertEquals(C123ModelPackManager.SyncOutcome.UPDATED, syncRes.outcome)

        val secondNowMs = baseNowMs + 10_000L
        val obs2 = obs1.copy(obsTimestampMs = secondNowMs)
        FieldTelemetryLogger.recordEvaluationPass(
            context = ctx,
            nowMs = secondNowMs,
            userLoc = loc,
            rawObservations = listOf(obs2),
            activeThreats = emptyList()
        )
        val evalRecords = waitForEvalPassRecords(minCount = 2)
        assertEquals("c123-20261214-eval", evalRecords[1].getString("c123_pack_version"))
    }

    @Test
    fun parsesLiveStagingManifestJsonAndRetriesStartupLoadAfterNativeUnavailable() {
        // Exact JSON shape served by https://kokoho-next.tucsoncommunity.online/v1/models/c123/manifest
        val liveStagingManifestJson =
            """{"pack_version":"compiled-default","c123_abi":1,"channel":"compiled","created_at_ms":0,"sha256":"6b5d5a16fc8c89a2de6c05de1fb72a231b79131d989b13e9af0827c3b566a171","bytes":286015,"url":"/v1/models/c123/pack"}"""
        val parsedLive = C123ModelPackManager.parseManifest(liveStagingManifestJson)
        assertNotNull("Live staging manifest JSON must parse cleanly", parsedLive)
        assertEquals("compiled-default", parsedLive!!.packVersion)
        assertEquals(1, parsedLive.c123Abi)
        assertEquals("compiled", parsedLive.channel)
        assertEquals(0L, parsedLive.createdAtMs)
        assertEquals("6b5d5a16fc8c89a2de6c05de1fb72a231b79131d989b13e9af0827c3b566a171", parsedLive.sha256)
        assertEquals(286015L, parsedLive.bytes)
        assertEquals("/v1/models/c123/pack", parsedLive.url)

        // Seed valid cached pack, simulate native library unavailable during early KokohoApp.onCreate(),
        // then verify a subsequent non-forced ensureCachedPackLoaded() retries and succeeds once JNI loads.
        val packBytes = buildPackBytes("c123-20261215-promoted")
        val sha = C123ModelPackManager.sha256Hex(packBytes)
        val activeFile = C123ModelPackManager.activePackFile(ctx)
        activeFile.parentFile?.mkdirs()
        activeFile.writeBytes(packBytes)
        KokohoPrefsStore.settings(ctx).edit()
            .putString(C123ModelPackManager.KEY_PACK_VERSION, "c123-20261215-promoted")
            .putString(C123ModelPackManager.KEY_PACK_SHA256, sha)
            .putInt(C123ModelPackManager.KEY_PACK_ABI, C123ModelPackManager.EXPECTED_C123_ABI)
            .commit()

        assertFalse(
            C123ModelPackManager.ensureCachedPackLoaded(ctx, force = false) {
                C123ModelPackManager.PackLoadResult(ok = false, error = "native library unavailable")
            }
        )
        var retryCalls = 0
        assertTrue(
            "ensureCachedPackLoaded must retry automatically once native library becomes available",
            C123ModelPackManager.ensureCachedPackLoaded(ctx, force = false) {
                retryCalls++
                C123ModelPackManager.PackLoadResult(ok = true, packVersion = "c123-20261215-promoted", c123Abi = 1)
            }
        )
        assertEquals(1, retryCalls)
        assertEquals("c123-20261215-promoted", C123ModelPackManager.activePackVersion())
    }

    private fun waitForEvalPassRecords(minCount: Int, timeoutMs: Long = 4_000L): List<JSONObject> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val records = readEvalPassRecords()
            if (records.size >= minCount) return records
            Thread.sleep(25L)
        }
        return readEvalPassRecords()
    }

    private fun readEvalPassRecords(): List<JSONObject> {
        val dir = FieldTelemetryLogger.getTelemetryDir(ctx)
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jsonl") } ?: return emptyList()
        val out = ArrayList<JSONObject>()
        for (f in files.sortedBy { it.name }) {
            for (line in f.readLines(Charsets.UTF_8)) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
                if (obj.optString("type") == "EVAL_PASS") {
                    out += obj
                }
            }
        }
        return out
    }
}
