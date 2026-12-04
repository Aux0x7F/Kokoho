package org.tucsoncommunity.kokoho.posture

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.MainActivity
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.receiver.StopAppReceiver
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.KokohoJourneyUi
import org.tucsoncommunity.kokoho.util.NotificationHelper
import org.tucsoncommunity.kokoho.util.Prefs
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class NotificationStopAndAviationRulesTest {

    private lateinit var ctx: Context
    private var server: HttpServer? = null

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ScanForegroundService.clearExplicitUserStop()
        ScanForegroundService.isRunning = false
        NotificationHelper.resetForTest()
        KokohoAviationRules.resetForTest()
        KokohoAviationRules.ensureLoaded(ctx)
        FaaRidCatalog.resetForTest(ctx)
        FaaRidCatalog.ensureLoaded(ctx)
        DeviceTrustManager.resetTrustForTest(ctx)
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoSignatures.setMapMilitaryEnabled(ctx, false)
        KokohoHubClient.clearCachedObjects()
        PoliceAircraft.clearTrailsForTest()
    }

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
        ScanForegroundService.clearExplicitUserStop()
        ScanForegroundService.isRunning = false
        NotificationHelper.resetForTest()
        FaaRidCatalog.resetForTest(ctx)
        DeviceTrustManager.resetTrustForTest(ctx)
        KokohoSignatures.setMapMilitaryEnabled(ctx, false)
        KokohoHubClient.clearCachedObjects()
        PoliceAircraft.clearTrailsForTest()
    }

    private fun collectAllTexts(root: View): List<String> {
        val out = mutableListOf<String>()
        if (root is TextView) {
            val t = root.text?.toString()?.trim()
            if (!t.isNullOrEmpty()) out += t
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                out += collectAllTexts(root.getChildAt(i))
            }
        }
        return out
    }

    // ---- 1. Notification Stop -> Full App & Task Shutdown ----

    @Test
    fun stopAppReceiverCancelsNotificationBlocksZombieRepostFinishesTaskAndPreventsResumeRestart() {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val shadowNm = Shadows.shadowOf(nm)

        // Start MainActivity with launcher intent
        val launchIntent = Intent(ctx, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val actCtrl = Robolectric.buildActivity(MainActivity::class.java, launchIntent).create().start().resume()
        val activity = actCtrl.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        try {
            // Simulate active foreground scan and verify Stop action targets StopAppReceiver via Broadcast
            ScanForegroundService.isRunning = true
            val notif = NotificationHelper.buildServiceNotification(ctx)
            val stopAction = notif.actions.firstOrNull { it.title?.toString() == "Stop" }
            assertNotNull("Service notification must expose a Stop action", stopAction)
            val shadowPi = Shadows.shadowOf(stopAction!!.actionIntent)
            assertTrue("Stop action PendingIntent must use getBroadcast", shadowPi.isBroadcastIntent)
            assertEquals(StopAppReceiver::class.java.name, shadowPi.savedIntent.component?.className)
            assertEquals(ScanForegroundService.ACTION_STOP, shadowPi.savedIntent.action)

            NotificationHelper.updateServiceNotification(ctx, force = true)
            assertNotNull(
                "Ongoing service notification should be posted while scanning",
                shadowNm.getNotification(NotificationHelper.SERVICE_NOTIFICATION_ID)
            )

            // Trigger StopAppReceiver just as Android does when the user taps Stop in the shade
            StopAppReceiver().onReceive(ctx, Intent(ScanForegroundService.ACTION_STOP))
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse("ScanForegroundService.isRunning must be false after Stop", ScanForegroundService.isRunning)
            assertTrue("explicitUserStop must be true after Stop", ScanForegroundService.isExplicitlyStopped())
            assertNull(
                "SERVICE_NOTIFICATION_ID must be cancelled immediately after Stop",
                shadowNm.getNotification(NotificationHelper.SERVICE_NOTIFICATION_ID)
            )
            assertTrue("MainActivity must finish (finishAndRemoveTask) after Stop", activity.isFinishing)

            // Background posture/runtime ticks must NOT resurrect a zombie notification
            NotificationHelper.updateServiceNotification(ctx, force = true)
            assertNull(
                "updateServiceNotification must NOT re-post after explicit user stop",
                shadowNm.getNotification(NotificationHelper.SERVICE_NOTIFICATION_ID)
            )

            // Calling onResume on the stopping activity must NOT restart scanning
            Shadows.shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).clearStartedServices()
            actCtrl.resume()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val restarted = Shadows.shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).nextStartedService
            assertNull("onResume must not restart ScanForegroundService after explicit stop", restarted)
        } finally {
            actCtrl.pause().stop().destroy()
        }

        // A fresh user launcher open clears explicitUserStop cleanly
        val reopenCtrl = Robolectric.buildActivity(MainActivity::class.java, launchIntent).create()
        try {
            assertFalse(
                "Fresh ACTION_MAIN launch must clear explicitUserStop",
                ScanForegroundService.isExplicitlyStopped()
            )
        } finally {
            reopenCtrl.destroy()
        }
    }

    // ---- 2. Declarative Aviation Rules + DOD_PMC Pill + PMC Circling/Sus Suppression ----

    @Test
    fun aviationRulesClassifyIceAirDedicatedDualUseBenignAndPmcDeclaratively() {
        // Dedicated federal airliners -> T4
        val iceDedicated = KokohoAviationRules.evaluate(hex = "A5D937", registration = "N476US")
        assertNotNull(iceDedicated)
        assertEquals(KokohoAviationRules.VerdictKind.DEDICATED_FEDERAL_AIRLINER, iceDedicated!!.kind)
        assertEquals(KokohoAgency.DHS_ICE, iceDedicated.agency)
        assertEquals(CautionPolicy.THREAT_HIGH, iceDedicated.threatLevel)
        assertEquals(
            KokohoAgency.DHS_ICE,
            KokohoSignatures.classifyAircraftAgency(
                owner = null, registration = "N476US", callsign = null, hitLabel = null,
                type = "B737", hex = "A5D937", speedKt = 340.0
            )
        )

        val usmsDedicated = KokohoAviationRules.evaluate(hex = "A9E8C3", registration = "N738A")
        assertEquals(KokohoAgency.USMS, usmsDedicated?.agency)
        assertEquals(CautionPolicy.THREAT_HIGH, usmsDedicated?.threatLevel)

        val fbiDedicated = KokohoAviationRules.evaluate(hex = "A04ECF", registration = "N119NA")
        assertEquals(KokohoAgency.FBI, fbiDedicated?.agency)
        assertEquals(CautionPolicy.THREAT_HIGH, fbiDedicated?.threatLevel)

        // Dual-use ICE Air charter: confirmed by mission callsign -> T4
        val globalXCallsign = KokohoAviationRules.evaluate(
            hex = "A83F98", registration = "N630VA", callsign = "GXA6201",
            owner = "GLOBAL CROSSING AIRLINES", lat = 35.0, lon = -100.0
        )
        assertEquals(KokohoAviationRules.VerdictKind.ICE_AIR_CONFIRMED, globalXCallsign?.kind)
        assertEquals(KokohoAgency.DHS_ICE, globalXCallsign?.agency)
        assertEquals(CautionPolicy.THREAT_HIGH, globalXCallsign?.threatLevel)
        assertEquals("ICE Air Charter - Confirmed Mission (GlobalX)", globalXCallsign?.formattedLabel())

        // Dual-use ICE Air charter: confirmed by proximity to KIWA hub -> T4
        val globalXHub = KokohoAviationRules.evaluate(
            hex = "A83F98", registration = "N630VA", callsign = "GXA999",
            owner = "GLOBAL CROSSING AIRLINES", lat = 33.3100, lon = -111.6500
        )
        assertEquals(KokohoAviationRules.VerdictKind.ICE_AIR_CONFIRMED, globalXHub?.kind)
        assertEquals(CautionPolicy.THREAT_HIGH, globalXHub?.threatLevel)

        // Dual-use ICE Air charter: non-mission callsign away from hubs -> T3 verify
        val globalXVerify = KokohoAviationRules.evaluate(
            hex = "A83F98", registration = "N630VA", callsign = "GXA101",
            owner = "GLOBAL CROSSING AIRLINES", lat = 39.7392, lon = -104.9903
        )
        assertEquals(KokohoAviationRules.VerdictKind.ICE_AIR_VERIFY, globalXVerify?.kind)
        assertEquals(KokohoAgency.DHS_ICE, globalXVerify?.agency)
        assertEquals(CautionPolicy.THREAT_MEDIUM, globalXVerify?.threatLevel)
        assertEquals("ICE Air Contract Fleet - Verify Charter (GlobalX)", globalXVerify?.formattedLabel())

        // Benign flight schools and UPRT/aerobatics -> suppressed even when circling
        for ((owner, type) in listOf(
            "CAE PHOENIX AVIATION TRAINING" to "PA44",
            "AVIATION PERFORMANCE SOLUTIONS LLC" to "E300",
            "FIGHTER COMBAT INTERNATIONAL" to "EXNG",
            "PRIVATE SPORT PILOT" to "E300"
        )) {
            val dec = KokohoAviationRules.evaluate(owner = owner, type = type)
            assertEquals("Expected BENIGN_FLIGHT_SCHOOL for $owner/$type", KokohoAviationRules.VerdictKind.BENIGN_FLIGHT_SCHOOL, dec?.kind)
            assertNull(
                "Flight school/aerobatic $owner/$type must return null even while circling",
                KokohoSignatures.classifyAircraftAgency(
                    owner = owner, registration = "N123AB", callsign = "N123AB",
                    hitLabel = PoliceAircraft.CIRCLING, type = type, hex = "A11111",
                    speedKt = 115.0, isCircling = true
                )
            )
        }

        // Benign commercial, fractional, freight, medevac, utilities, and blocked false-ISR tails
        for ((owner, callsign, hex) in listOf(
            Triple("NETJETS SALES INC", "EJA267", "A29A6D"),
            Triple("447 LLC", "BHE447", "A5657B"),
            Triple("AMERIFLIGHT LLC", "AMF102", "A11223"),
            Triple("MESA AIRLINES INC", "ASH5401", "A22334"),
            Triple("PHI AIR MEDICAL", "MED1", "A33445"),
            Triple("TUCSON ELECTRIC POWER", "N999TE", "A44556")
        )) {
            val dec = KokohoAviationRules.evaluate(owner = owner, callsign = callsign, hex = hex)
            assertEquals("Expected BENIGN_COMMERCIAL_UTILITY for $owner", KokohoAviationRules.VerdictKind.BENIGN_COMMERCIAL_UTILITY, dec?.kind)
            assertNull(
                "Commercial/utility $owner must never be promoted as CONTRACTOR_ISR/MILITARY/SUSPICIOUS",
                KokohoSignatures.classifyAircraftAgency(
                    owner = owner, registration = "N999XX", callsign = callsign,
                    hitLabel = PoliceAircraft.CIRCLING, type = "B350", hex = hex,
                    speedKt = 160.0, isCircling = true
                )
            )
        }

        // PMC policy -> MILITARY / DOD_PMC with Intelligence gate and circling/sus suppression
        val pmcDec = KokohoAviationRules.evaluate(
            owner = "DRAKEN INTERNATIONAL LLC", callsign = "DRKN12", type = "MRF1", hex = "A77777"
        )
        assertNotNull(pmcDec)
        assertEquals(KokohoAviationRules.VerdictKind.PMC, pmcDec!!.kind)
        assertEquals(KokohoAgency.MILITARY, pmcDec.agency)
        assertEquals("DOD_PMC", pmcDec.agencyPill)
        assertTrue(pmcDec.requiresIntelligence)
        assertTrue(pmcDec.suppressCirclingAndSuspicious)

        // Circling PMC must never alert via FlightSuspicionAssessment
        val orbit = PoliceAircraft.OrbitEvaluation(
            pattern = PoliceAircraft.OrbitPattern.SUSTAINED_ORBIT,
            orbitScore = 0.92,
            recentSustainedOrbitScore = 0.92,
            orbitCenterLat = 32.2226,
            orbitCenterLon = -110.9747,
            terminalHeadingDeg = 90.0
        )
        val pmcAssessment = PoliceAircraft.evaluateFlightSuspicion(
            owner = "TOP ACES CORP",
            registration = "N851TA",
            callsign = "TOPA1",
            type = "F16",
            hex = "A88888",
            label = "Private Military Contractor",
            agency = KokohoAgency.MILITARY,
            orbit = orbit,
            observerLat = 32.2226,
            observerLon = -110.9747,
            aircraftLat = 32.2240,
            aircraftLon = -110.9740,
            speedMps = 140.0,
            trackDeg = 90.0,
            observerRadiusM = 2_414.0,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE
        )
        assertFalse("PMC circling alert must be suppressed", pmcAssessment.qualifiesForAlert)
    }

    @Test
    fun dodPmcPillUnderFedMilAndMapVisibilityAreGatedByIntelligenceAccessAndNeverAlert() {
        val fedNode = KokohoSignatures.ORG_UNIT_TREE.first { it.id == "FEDERAL" }
        val milNode = fedNode.children.first { it.id == "FED_MIL" }
        val pmcNode = milNode.children.firstOrNull { it.id == "DOD_PMC" }
        assertNotNull("DOD_PMC child pill must exist under FED_MIL", pmcNode)
        assertEquals("Private Military Contractors", pmcNode!!.genericLabel)
        assertTrue("DOD_PMC must require Intelligence access", pmcNode.requiresIntelligence)

        val nowMs = System.currentTimeMillis()
        val pmcThreat = EvaluatedThreat(
            uuid = "00000000-0000-0000-0000-000000000999",
            trackUuid = "00000000-0000-0000-0000-000000000999",
            agency = KokohoAgency.MILITARY,
            label = "Private Military Contractor",
            posture = PostureColor.YELLOW,
            overallConfidence = 90,
            classificationConfidence = 90,
            spatialConfidence = 95,
            estimatedDistanceM = 400,
            uncertaintyRadiusM = 25,
            bearingDeg = 90,
            closingVelocityMps = 120.0,
            recurrenceSummary = "TOP ACES F-16",
            evidenceSources = listOf(
                EvidenceBadge("ADSB_AIR", "adsb:icao:A88888", "TOP ACES", 0.9, nowMs)
            ),
            updatedAtMs = nowMs,
            lat = 32.2226,
            lon = -110.9747,
            isApproximatedPosition = true,
            isPinpointed = true,
            isAircraft = true,
            aircraftHex = "A88888",
            threatLevel = CautionPolicy.THREAT_HIGH
        )

        // Enable Military toggle without Intelligence access -> PMC stays hidden
        KokohoSignatures.setMapMilitaryEnabled(ctx, true)
        assertFalse(
            "PMC must be hidden when user lacks Intelligence access",
            KokohoAircraftEvaluator.isAircraftAllowedOnMapByCautionPolicy(ctx, pmcThreat)
        )

        // Check Filters menu without Intelligence access -> DOD_PMC child is hidden
        val ctrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val act = ctrl.get()
        try {
            val dlgPublic = KokohoJourneyUi.showRootSandwichMenu(act, onFiltersChanged = {})
            val publicTexts = collectAllTexts(dlgPublic.window!!.decorView)
            assertFalse(
                "Public Filters menu must hide Private Military Contractors",
                publicTexts.any { it.contains("Private Military Contractors", ignoreCase = true) }
            )
            dlgPublic.dismiss()

            // Grant Intelligence access -> PMC shows on Map and in Filters under FED_MIL
            DeviceTrustManager.setEnrolledForTest(
                ctx,
                seatId = "seat-pmc-01",
                slug = "intel-pmc-test",
                roles = listOf("INTELLIGENCE")
            )
            assertTrue(
                "PMC must be visible on Map when Military and Intelligence access are enabled",
                KokohoAircraftEvaluator.isAircraftAllowedOnMapByCautionPolicy(ctx, pmcThreat)
            )
            val dlgIntel = KokohoJourneyUi.showRootSandwichMenu(act, onFiltersChanged = {})
            val intelTexts = collectAllTexts(dlgIntel.window!!.decorView)
            assertTrue(
                "Intelligence Filters menu must expose Private Military Contractors under FED_MIL",
                intelTexts.any { it.contains("Private Military Contractors", ignoreCase = true) }
            )
            dlgIntel.dismiss()
        } finally {
            ctrl.pause().stop().destroy()
        }

        // Alert driver must NEVER fire a monitor alert for PMC
        val snap = PostureSnapshot(
            color = PostureColor.ORANGE,
            headline = "Military nearby",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = pmcThreat,
            activeThreats = listOf(pmcThreat),
            monitorGroups = emptyList(),
            mapThreats = listOf(pmcThreat),
            enabledScopeText = "All",
            evaluatedAtMs = nowMs
        )
        val alertAction = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = snap,
            previousMemory = emptyMap(),
            nowMs = nowMs,
            cautionLevel = Prefs.FlightCautionLevel.PARANOID
        )
        assertFalse("KokohoAlertDriver must suppress alerts for PMC", alertAction.shouldAlert)
    }

    // ---- 3. Offline + Live-Hydrated FAA Remote ID Lookup ----

    @Test
    fun faaRidCatalogLoadsBundledDocsResolvesRangesAndModulesAndSyncsWithEtag() {
        assertTrue("Bundled faa_rid_docs.json must contain >= 290 entries", FaaRidCatalog.entryCount() >= 290)

        // Exact serial range lookup for consumer & enterprise drones
        assertEquals("DJI Mini 3 Pro", FaaRidCatalog.resolveLabel("1581F4XF000123456789"))
        assertEquals("DJI Mini 3 Pro", KokohoDroneClassifier.resolveDroneRidLabel("1581F4XF000123456789"))

        assertEquals("DJI M30T", FaaRidCatalog.resolveLabel("1581F5BKD233D00B0027"))
        assertEquals("DJI Matrice 30T", KokohoDroneClassifier.resolveDroneRidLabel("1581F5BKD233D00B0027"))

        assertEquals("Microdrones md4-1000", FaaRidCatalog.resolveLabel("1644FMD4100000007200"))
        assertEquals("Microdrones md4-1000", KokohoDroneClassifier.resolveDroneRidLabel("1644FMD4100000007200"))

        assertEquals("WingtraOne Gen II", FaaRidCatalog.resolveLabel("174445123"))
        assertEquals("WingtraOne Gen II", KokohoDroneClassifier.resolveDroneRidLabel("174445123"))

        // Broadcast modules carry "(RID Module)" suffix
        assertEquals("BlueMark db100 (RID Module)", FaaRidCatalog.resolveLabel("1787F01BM30000000001"))
        assertEquals("BlueMark db100 (RID Module)", KokohoDroneClassifier.resolveDroneRidLabel("1787F01BM30000000001"))
        assertEquals("Dronetag Mini (RID Module)", KokohoDroneClassifier.resolveDroneRidLabel("1596F35123456789ABCD"))
        assertEquals("Dronetag Beacon (RID Module)", KokohoDroneClassifier.resolveDroneRidLabel("1596A3400001234"))

        // Live-hydrated Hub sync over GET /v1/drone/rid/catalog with ETag + If-None-Match 304
        val seenIfNoneMatch = AtomicReference<String?>()
        val etagValue = "\"rid-catalog-v2\""
        val catalogPayload = """
            {
              "schema_version": "1.0.0",
              "docs": [
                {
                  "tracking_number": "RID999999001",
                  "mfr_code": "1999",
                  "serial_start": "1999FZ99000000000000",
                  "serial_end": "1999FZ99FFFFFFFFFFFF",
                  "common_prefix": "1999FZ99",
                  "manufacturer": "Sonoran Aero",
                  "model": "Kestrel X2",
                  "series": "",
                  "is_broadcast_module": false,
                  "updated_at": "2026-12-04T00:00:00Z"
                },
                {
                  "tracking_number": "RID999999002",
                  "mfr_code": "1998",
                  "serial_start": "1998BM01000000000000",
                  "serial_end": "1998BM01FFFFFFFFFFFF",
                  "common_prefix": "1998BM01",
                  "manufacturer": "AeroTag",
                  "model": "MicroRID",
                  "series": "",
                  "is_broadcast_module": true,
                  "updated_at": "2026-12-04T00:00:00Z"
                }
              ]
            }
        """.trimIndent()

        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/v1/drone/rid/catalog") { ex ->
            val inm = ex.requestHeaders.getFirst("If-None-Match")
            seenIfNoneMatch.set(inm)
            ex.responseHeaders.add("ETag", etagValue)
            if (inm == etagValue) {
                ex.sendResponseHeaders(304, -1)
            } else {
                val bytes = catalogPayload.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        http.start()
        server = http
        val prevUrl = KokohoHubClient.hubUrl(ctx)
        try {
            KokohoHubClient.setHubUrl(ctx, "http://127.0.0.1:${http.address.port}")
            val synced = KokohoHubClient.syncDroneRidCatalogBlocking(ctx, force = true)
            assertEquals(2, synced)
            assertEquals(etagValue, FaaRidCatalog.savedEtag(ctx))
            assertEquals("Sonoran Aero Kestrel X2", KokohoDroneClassifier.resolveDroneRidLabel("1999FZ99000000004242"))
            assertEquals("AeroTag MicroRID (RID Module)", KokohoDroneClassifier.resolveDroneRidLabel("1998BM01000000009999"))

            // Second sync sends If-None-Match and receives 304 without losing merged rows
            val secondSync = KokohoHubClient.syncDroneRidCatalogBlocking(ctx, force = true)
            assertEquals(0, secondSync)
            assertEquals(etagValue, seenIfNoneMatch.get())
            assertEquals("Sonoran Aero Kestrel X2", FaaRidCatalog.resolveLabel("1999FZ99000000004242"))
        } finally {
            KokohoHubClient.setHubUrl(ctx, prevUrl)
        }
    }
}
