package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UnseatedSyncAndDrone30TV142Test {

    private lateinit var ctx: Context
    private var server: HttpServer? = null

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        DeviceTrustManager.resetTrustForTest(ctx)
        KokohoSignatures.setAuxnetEnabled(ctx, true)
    }

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
    }

    @Test
    fun unseatedUserCanFetchPublicTrendsAndPostRoomIngestAndBackSync() {
        assertFalse("Device must be unenrolled/unseated for this test", DeviceTrustManager.isEnrolled(ctx))

        val postCount = AtomicInteger(0)
        val lastPostBody = AtomicReference<String>("")
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/v1/trends") { ex ->
            val json = """{"entities":[],"tracks":[],"heatmap":[],"window_since_ms":0}""".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, json.size.toLong())
            ex.responseBody.use { it.write(json) }
        }
        srv.createContext("/v1/room/ingest") { ex ->
            val reqBody = ex.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            lastPostBody.set(reqBody)
            val n = postCount.incrementAndGet()
            val dup = n > 1
            val resp = """{"ok":true,"deduplicated":$dup}""".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        srv.start()
        server = srv

        val baseUrl = "http://127.0.0.1:${srv.address.port}"
        KokohoHubClient.setHubUrl(ctx, baseUrl)

        val trendsResp = KokohoHubClient.executePublicOrEnvelopedGet(ctx, "/v1/trends?since_ms=0&limit=100")
        assertNotNull("Unseated GET /v1/trends must succeed via public HTTPS", trendsResp)
        assertEquals(200, trendsResp!!.code)

        val ingestResp = KokohoHubClient.executePublicOrEnvelopedPost(
            ctx,
            "/v1/room/ingest",
            """{"room_id":"tucson-main","sensor_slot":"pub-slot-1"}"""
        )
        assertNotNull("Unseated POST /v1/room/ingest must succeed via public HTTPS", ingestResp)
        assertEquals(200, ingestResp!!.code)
        assertEquals(1, postCount.get())

        val nowMs = System.currentTimeMillis()
        KokohoHubClient.lastHubFlightSyncAtMs = nowMs
        assertTrue(
            "Unseated user with fresh public Hub sync must report fresh flight sync",
            KokohoHubClient.hasFreshHubFlightSync(ctx, nowMs = nowMs + 1_000L)
        )

        // Back-sync must also execute for unseated users (not early-return 0 candidates).
        val db = KokohoDatabaseV2.getDatabase(ctx)!!
        db.insertWithOnConflict(
            "location_sightings",
            null,
            android.content.ContentValues().apply {
                put("sighting_id", "unseated-bs-1")
                put("subject_key", "hw:mac:00:30:44:aa:bb:cc")
                put("entity_uuid", "ent-unseated-bs-1")
                put("facet_key", "hw:mac:00:30:44:aa:bb:cc")
                put("h3_res8", 0L)
                put("lat", 32.2226)
                put("lon", -110.9747)
                put("uncertainty_m", 45.0)
                put("seen_start_ms", nowMs - 65_000L)
                put("seen_end_ms", nowMs - 60_000L)
                put("peak_signal_db", -58)
                put("what_code", "EQUIPPED_VEHICLE")
                put("agency_code", "DHS_CBP")
                put("supposition_pct", 88)
                put("semantic_summary", "Cradlepoint Mobile Router")
                put("co_present_facets_json", "[]")
                put("ontology_tags_json", "[]")
            },
            android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE
        )
        val backSyncResult = KokohoHubClient.runBackSyncBlocking(
            context = ctx,
            windowMs = 3_600_000L,
            nowMs = nowMs
        ) { path, body, _ ->
            val r = KokohoHubClient.executePublicOrEnvelopedPost(ctx, path, body)
            r?.let { it.code to it.body }
        }
        assertTrue(
            "Unseated back-sync must attempt upload of local observations",
            backSyncResult.totalCandidates >= 1 && (backSyncResult.uploaded + backSyncResult.alreadyShared) >= 1
        )
        assertTrue(
            "Back-sync payload must carry back_sync=true",
            lastPostBody.get().contains("\"back_sync\":true")
        )
    }

    @Test
    fun legacyAccessoryWitnessDoesNotMangleMatrice30TDroneTitleOrDerivedCard() {
        val nowMs = 1_796_250_000_000L
        val droneThreat = EvaluatedThreat(
            uuid = "0e625ca2-382d-518e-9ee7-68f54e681647",
            trackUuid = "0e625ca2-382d-518e-9ee7-68f54e681647",
            agency = KokohoAgency.DRONE,
            label = "Enterprise Drone · DJI Matrice 30T",
            posture = PostureColor.ORANGE,
            overallConfidence = 90,
            classificationConfidence = 90,
            spatialConfidence = 90,
            estimatedDistanceM = 120,
            uncertaintyRadiusM = 15,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "1 UAS Beacon",
            evidenceSources = listOf(
                EvidenceBadge(
                    kind = "REMOTE_ID_UAS",
                    facetKey = "uas:id:1581F5BKD233D00B0027",
                    detail = "DJI Matrice 30T",
                    weight = 0.9,
                    lastSeenMs = nowMs
                )
            ),
            updatedAtMs = nowMs,
            lat = 32.28895,
            lon = -111.01105,
            isDrone = true,
            whatCode = "DRONE",
            threatLevel = CautionPolicy.THREAT_VERY_HIGH
        )
        val legacyWitness = WitnessReportRecord(
            targetKey = droneThreat.uuid,
            entityUuid = droneThreat.uuid,
            agencyCode = "UNKNOWN",
            notes = "DJI M30T",
            updatedAtMs = nowMs - 5_000L,
            status = "APPROVED",
            reportKind = "SIGHTING",
            subjectKind = "ACCESSORY",
            accessoryKind = "Other Tactical Kit"
        )

        val title = KokohoSignatures.formatHighestOrderTitle(droneThreat, legacyWitness)
        assertFalse(
            "Drone title must NEVER be mangled to Other Tactical Kit, got: $title",
            title.contains("Tactical Kit", ignoreCase = true) || title.contains("Unknown", ignoreCase = true)
        )
        assertTrue(
            "Drone title must preserve DJI Matrice 30T, got: $title",
            title.contains("Matrice 30T")
        )

        val fallbackCard = KokohoPostureEngine.buildFallbackDerivedCard(ctx, droneThreat)
        assertEquals("DRONE", fallbackCard.subjectKindHint)
        assertEquals("DJI", fallbackCard.derivedMake)
        assertEquals("Matrice 30T", fallbackCard.derivedModel)
    }
}
