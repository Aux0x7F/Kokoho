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

    // ---- 4. v1.5.2: BSRO-Autel Automotive Disconfirmation + Military RF Channel Rules ----

    @Test
    fun bsroAutelAndAutomotiveScanToolsNeverClassifyAsDroneWhileGenuineAutelRoboticsDoes() {
        KokohoSignatures.ensureLoaded(ctx)

        // Automotive diagnostic scan tools (Bridgestone/Firestone BSRO-Autel, MaxiSys, MaxiTPMS, MaxiCheck, Autel-OBD)
        for ((mac, ssid, vendor) in listOf(
            Triple("94:FF:3C:12:34:56", "BSRO-Autel", "Autel Intelligent Technology"),
            Triple("94:FF:3C:AA:BB:CC", "BSRO-Autel-5G", null),
            Triple("94:FF:3C:11:22:33", "MaxiSys-MS909", "Autel"),
            Triple("94:FF:3C:44:55:66", "MaxiTPMS-TS508", null),
            Triple("94:FF:3C:77:88:99", "MaxiCheck-MX808", null),
            Triple("94:FF:3C:01:02:03", "Autel-OBD-2", null),
            Triple("94:FF:3C:04:05:06", "Firestone-Diag", "Autel")
        )) {
            assertFalse(
                "$ssid ($mac) must NEVER classify as a drone",
                KokohoSignatures.isTacticalOrRemoteIdDrone(mac, ssid, vendor, hasRemoteId = false)
            )
            assertNull(
                "$ssid ($mac) must return null from matchOuiOrSsid",
                KokohoSignatures.matchOuiOrSsid(mac, ssid, vendor, hasRemoteId = false)
            )
            assertFalse(
                "$ssid must NEVER classify as enterprise drone label",
                KokohoDroneClassifier.isEnterpriseDroneLabel(ssid)
            )
        }

        // Genuine Autel Robotics drones (real OUI EC:5B:73 / 18:D7:93 and real Autel Robotics SSIDs) MUST still match
        assertTrue(
            "Autel Robotics OUI EC:5B:73 must still classify as drone",
            KokohoSignatures.isTacticalOrRemoteIdDrone("EC:5B:73:11:22:33", "EVO_A1B2", "Autel Robotics", hasRemoteId = false)
        )
        assertTrue(
            "Autel Robotics EVO II SSID must classify as drone",
            KokohoSignatures.isTacticalOrRemoteIdDrone("AA:BB:CC:11:22:33", "Autel EVO II", null, hasRemoteId = false)
        )
        assertTrue(
            "Autel_ prefix SSID must classify as drone",
            KokohoSignatures.isTacticalOrRemoteIdDrone("AA:BB:CC:11:22:44", "Autel_9F12", null, hasRemoteId = false)
        )
        assertTrue(
            "Dragonfish SSID must classify as drone",
            KokohoSignatures.isTacticalOrRemoteIdDrone("AA:BB:CC:11:22:55", "Dragonfish Pro", null, hasRemoteId = false)
        )
        assertEquals(
            KokohoAgency.DRONE,
            KokohoSignatures.matchOuiOrSsid("EC:5B:73:11:22:33", "EVO_A1B2", "Autel Robotics", hasRemoteId = false)?.first
        )

        // Military base/range repeaters in kokoho_ontology.json rf_channel_rules MUST be suppressed (no bogus DHS_INTEROP alerts)
        val allAgencies = KokohoAgency.entries.toSet()
        // Davis-Monthan AFB base UHF repeater inside Tucson bbox
        assertTrue(KokohoSignatures.isMilitaryBaseRepeaterHz(406_500_000L, 32.16, -110.88))
        assertNull(KokohoSignatures.matchFrequency(406_500_000L, snrDb = 42, lat = 32.16, lon = -110.88))
        assertNull(KokohoSignatures.matchCloseRangeFederalBand(406_500_000L, snrDb = 42, enabledAgencies = allAgencies, nacHex = "68F", lat = 32.16, lon = -110.88))
        // Valley-wide DoD / National Guard & Corps of Engineers & Airfield VHF repeaters
        for (repHz in listOf(163_500_000L, 165_100_000L, 173_587_500L)) {
            assertTrue("Expected military base repeater suppression for $repHz", KokohoSignatures.isMilitaryBaseRepeaterHz(repHz, 32.22, -110.97))
            assertNull(KokohoSignatures.matchFrequency(repHz, snrDb = 44, lat = 32.22, lon = -110.97))
            assertNull(KokohoSignatures.matchCloseRangeFederalBand(repHz, snrDb = 44, enabledAgencies = allAgencies, nacHex = "68F", lat = 32.22, lon = -110.97))
        }
        // Fort Huachuca VHF repeater inside Huachuca bbox
        assertTrue(KokohoSignatures.isMilitaryBaseRepeaterHz(163_430_000L, 31.55, -110.35))
        assertNull(KokohoSignatures.matchCloseRangeFederalBand(163_430_000L, snrDb = 44, enabledAgencies = allAgencies, nacHex = "68F", lat = 31.55, lon = -110.35))
        // Mobile military RF hit (Davis-Monthan DoD Trunk Input, is_repeater = false) preserves MILITARY + DOD_USAF branch
        val mobMil = KokohoSignatures.matchFrequency(415_500_000L, snrDb = 40, lat = 32.20, lon = -110.90)
        assertNotNull("Expected mobile military RF hit for DM trunk input in Tucson bbox", mobMil)
        assertEquals(KokohoAgency.MILITARY, mobMil!!.agencyEnum)
        assertEquals("DOD_USAF", mobMil.branch)
        assertNull(
            "Mobile military RF hit must not fall through to bogus DHS_INTEROP",
            KokohoSignatures.matchCloseRangeFederalBand(415_500_000L, snrDb = 42, enabledAgencies = allAgencies, nacHex = "68F", lat = 32.20, lon = -110.90)
        )
    }

    // ---- 5. v1.5.2: Independent Per-Branch Military Eye / Air / Alarm Toggles (Intelligence-Gated) ----

    @Test
    fun independentMilitaryBranchTogglesAreIntelligenceGatedAndFilterPerBranch() {
        // Verify FED_MIL and ALL 5 children require Intelligence access
        val fedNode = KokohoSignatures.ORG_UNIT_TREE.first { it.id == "FEDERAL" }
        val milNode = fedNode.children.first { it.id == "FED_MIL" }
        assertTrue("FED_MIL parent must require Intelligence access", milNode.requiresIntelligence)
        assertEquals(setOf("DOD_NG", "DOD_ARMY", "DOD_USAF", "DOD_USN", "DOD_PMC"), milNode.children.map { it.id }.toSet())
        for (child in milNode.children) {
            assertTrue("Military child ${child.id} must require Intelligence access", child.requiresIntelligence)
        }

        // Verify canonical branch resolution
        assertEquals("DOD_PMC", KokohoSignatures.resolveMilitaryBranchId("Private Military Contractor", owner = "TOP ACES"))
        assertEquals("DOD_NG", KokohoSignatures.resolveMilitaryBranchId("AZ ARNG Black Hawk", owner = "NATIONAL GUARD"))
        assertEquals("DOD_USN", KokohoSignatures.resolveMilitaryBranchId("MCAS Yuma F-35B", owner = "USMC"))
        assertEquals("DOD_ARMY", KokohoSignatures.resolveMilitaryBranchId("U.S. Army C-12", owner = "ARMY"))
        assertEquals("DOD_USAF", KokohoSignatures.resolveMilitaryBranchId("Davis-Monthan A-10C", owner = "USAF"))
        assertEquals("DOD_USAF", KokohoSignatures.resolveMilitaryBranchId("Generic Military Aircraft"))

        // Grant Intelligence access
        DeviceTrustManager.setEnrolledForTest(
            ctx,
            seatId = "seat-mil-branches",
            slug = "intel-mil-branches",
            roles = listOf("INTELLIGENCE")
        )
        KokohoSignatures.setMapMilitaryEnabled(ctx, false)
        assertFalse(KokohoSignatures.isMapMilitaryEnabled(ctx))

        // Turn ONLY DOD_PMC air ON while DOD_USAF / DOD_ARMY / DOD_NG / DOD_USN remain OFF
        KokohoSignatures.setMilitaryBranchAir(ctx, "DOD_PMC", true)
        assertTrue("isMapMilitaryEnabled must be true when any military branch air is ON", KokohoSignatures.isMapMilitaryEnabled(ctx))
        assertEquals(setOf("DOD_PMC"), KokohoSignatures.getMilitaryAirBranches(ctx))
        assertTrue("Eye branches must stay independently empty", KokohoSignatures.getMilitaryEyeBranches(ctx).isEmpty())

        val nowMs = System.currentTimeMillis()
        fun makeMilAircraft(uuid: String, hex: String, label: String, summary: String) = EvaluatedThreat(
            uuid = uuid,
            trackUuid = uuid,
            agency = KokohoAgency.MILITARY,
            label = label,
            posture = PostureColor.YELLOW,
            overallConfidence = 90,
            classificationConfidence = 90,
            spatialConfidence = 95,
            estimatedDistanceM = 500,
            uncertaintyRadiusM = 25,
            bearingDeg = 90,
            closingVelocityMps = 120.0,
            recurrenceSummary = summary,
            evidenceSources = listOf(EvidenceBadge("ADSB_AIR", "adsb:icao:$hex", summary, 0.9, nowMs)),
            updatedAtMs = nowMs,
            lat = 32.22,
            lon = -110.97,
            isApproximatedPosition = true,
            isPinpointed = true,
            isAircraft = true,
            aircraftHex = hex,
            threatLevel = CautionPolicy.THREAT_HIGH
        )
        val pmcPlane = makeMilAircraft("00000000-0000-0000-0000-000000001001", "A88888", "Private Military Contractor", "TOP ACES F-16")
        val usafPlane = makeMilAircraft("00000000-0000-0000-0000-000000001002", "AE1001", "USAF A-10C", "Davis-Monthan Air Force")
        val armyPlane = makeMilAircraft("00000000-0000-0000-0000-000000001003", "AE1002", "U.S. Army C-12", "Fort Huachuca Army")
        val ngPlane = makeMilAircraft("00000000-0000-0000-0000-000000001004", "AE1003", "AZ ARNG UH-60", "National Guard")
        val usnPlane = makeMilAircraft("00000000-0000-0000-0000-000000001005", "AE1004", "USMC MV-22", "Navy / Marines")

        assertTrue("DOD_PMC plane must be visible when DOD_PMC air is ON", KokohoAircraftEvaluator.isAircraftAllowedOnMapByCautionPolicy(ctx, pmcPlane))
        assertFalse("DOD_USAF plane must be hidden when only DOD_PMC air is ON", KokohoAircraftEvaluator.isAircraftAllowedOnMapByCautionPolicy(ctx, usafPlane))
        assertFalse("DOD_ARMY plane must be hidden when only DOD_PMC air is ON", KokohoAircraftEvaluator.isAircraftAllowedOnMapByCautionPolicy(ctx, armyPlane))
        assertFalse("DOD_NG plane must be hidden when only DOD_PMC air is ON", KokohoAircraftEvaluator.isAircraftAllowedOnMapByCautionPolicy(ctx, ngPlane))
        assertFalse("DOD_USN plane must be hidden when only DOD_PMC air is ON", KokohoAircraftEvaluator.isAircraftAllowedOnMapByCautionPolicy(ctx, usnPlane))

        // DOD_PMC is NEVER allowed in alarm branches
        KokohoSignatures.setMilitaryBranchAlarm(ctx, "DOD_PMC", true)
        assertFalse("DOD_PMC must never be added to alarm branches", "DOD_PMC" in KokohoSignatures.getMilitaryAlarmBranches(ctx))

        // Toggling parent FED_MIL sets all 5 eye/air children and all 4 non-PMC alarm children
        KokohoSignatures.setAllMilitaryAir(ctx, true)
        assertEquals(KokohoOntologyCatalog.ALL_MILITARY_BRANCH_IDS, KokohoSignatures.getMilitaryAirBranches(ctx))
        assertTrue("USAF plane must be visible after setAllMilitaryAir(true)", KokohoAircraftEvaluator.isAircraftAllowedOnMapByCautionPolicy(ctx, usafPlane))
        KokohoSignatures.setAllMilitaryEye(ctx, true)
        assertEquals(KokohoOntologyCatalog.ALL_MILITARY_BRANCH_IDS, KokohoSignatures.getMilitaryEyeBranches(ctx))
        KokohoSignatures.setAllMilitaryAlarm(ctx, true)
        assertEquals(KokohoOntologyCatalog.ALERTABLE_MILITARY_BRANCH_IDS, KokohoSignatures.getMilitaryAlarmBranches(ctx))
        assertFalse("DOD_PMC must stay excluded even after setAllMilitaryAlarm(true)", "DOD_PMC" in KokohoSignatures.getMilitaryAlarmBranches(ctx))

        // Turning all branches OFF purges cached military & disables isMapMilitaryEnabled
        KokohoSignatures.setAllMilitaryEye(ctx, false)
        KokohoSignatures.setAllMilitaryAir(ctx, false)
        assertFalse(KokohoSignatures.isMapMilitaryEnabled(ctx))
        assertTrue(KokohoSignatures.getMilitaryAlarmBranches(ctx).isEmpty())
    }

    // ---- 6. v1.5.2: All-Aircraft Mode Live Render + Ambient 15-min Trail Endpoint ----

    @Test
    fun rfMapDrawLiveRendersAmbientAircraftAndHubClientParsesAmbientTrailEndpoint() {
        val nowMs = System.currentTimeMillis()
        KokohoSignatures.setMapAircraftMode(ctx, KokohoOntologyCatalog.MapAircraftMode.ALL)
        KokohoSignatures.setMapHeatOverlayEnabled(ctx, false)
        KokohoSignatures.setMapMilitaryEnabled(ctx, false)
        KokohoHubClient.setCachedAmbientAircraftForTest(
            records = listOf(
                KokohoHubClient.AmbientAircraftRecord(
                    hex = "A1B2C3",
                    tail = "N123AB",
                    callsign = "SWA1234",
                    icaoType = "B738",
                    owner = "SOUTHWEST AIRLINES",
                    lat = 32.2226,
                    lon = -110.9747,
                    altFt = 12500.0,
                    gsKt = 310.0,
                    trackDeg = 115.0,
                    military = false,
                    updatedAtMs = nowMs
                ),
                KokohoHubClient.AmbientAircraftRecord(
                    hex = "AE9999",
                    tail = "80-0149",
                    callsign = "HAWG01",
                    icaoType = "A10",
                    owner = "USAF",
                    lat = 32.1665,
                    lon = -110.8831,
                    altFt = 6200.0,
                    gsKt = 240.0,
                    trackDeg = 270.0,
                    military = true,
                    updatedAtMs = nowMs
                )
            ),
            updatedAtMs = nowMs
        )

        val addedSources = HashSet<String>()
        val sourceData = LinkedHashMap<String, String>()
        val actCtrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        try {
            val act = actCtrl.get()
            val fakeMap = object : org.tucsoncommunity.kokoho.ui.MapEngine {
                override val provider = org.tucsoncommunity.kokoho.ui.MapEngine.Provider.OPENFREEMAP
                override val view: View = View(act)
                override val credit = "test"
                override val labelFont = listOf("Noto Sans Regular")
                override fun onCreate(state: android.os.Bundle?) {}
                override fun onStart() {}
                override fun onResume() {}
                override fun onPause() {}
                override fun onStop() {}
                override fun onLowMemory() {}
                override fun onSaveInstanceState(out: android.os.Bundle) {}
                override fun onDestroy() {}
                override fun whenReady(ready: () -> Unit) { ready() }
                override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) { loaded(true) }
                override val styleLoaded = true
                override fun setBuildings3d(enabled: Boolean) {}
                override fun hasSource(id: String) = id in addedSources
                override fun addImage(id: String, bitmap: android.graphics.Bitmap) {}
                override fun addSource(id: String) {
                    addedSources += id
                    sourceData[id] = """{"type":"FeatureCollection","features":[]}"""
                }
                override fun setData(source: String, geoJson: String) { sourceData[source] = geoJson }
                override fun addLayer(json: org.json.JSONObject) {}
                override fun setPaint(layer: String, name: String, value: String) {}
                override val camera = org.tucsoncommunity.kokoho.ui.MapEngine.Camera(32.2226, -110.9747, 11.0, 0.0, 0.0)
                override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
                override fun zoomTo(zoom: Double) {}
                override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
                override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
                override fun visibleBox() = org.tucsoncommunity.kokoho.ui.MapEngine.Box(32.5, -110.7, 32.0, -111.3)
                override fun toLatLon(x: Float, y: Float) = 32.2226 to -110.9747
                override fun setMinZoom(zoom: Double) {}
                override var onCameraMove: (() -> Unit)? = null
                override var onIdle: (() -> Unit)? = null
                override var onClick: ((Float, Float) -> Unit)? = null
                override var onLongClick: ((Double, Double) -> Unit)? = null
                override var onUserGesture: (() -> Unit)? = null
                override fun query(box: android.graphics.RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
                    result(layers.map { emptyList() })
                }
                override fun setMarker(bitmap: android.graphics.Bitmap?) {}
                override val draws3dMarker = false
                override fun setMarker3d(model: java.io.File?, size: Float) {}
                override fun startPuck() = true
                override val puckOn = true
                override fun pushFix(fix: android.location.Location) {}
                override fun follow(mode: org.tucsoncommunity.kokoho.ui.MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
                override var onFollowDismissed: (() -> Unit)? = null
                override fun placeBranding(topPx: Int, atEnd: Boolean) {}
            }

            val rf = org.tucsoncommunity.kokoho.ui.RfMap(act, fakeMap)
            rf.loadStyle(dark = true) {}
            val emptySnap = PostureSnapshot(
                color = PostureColor.GREEN,
                headline = "No threats detected",
                subheadline = "",
                distanceAndBearingText = "",
                bottomConfidenceText = "",
                primaryThreat = null,
                activeThreats = emptyList(),
                monitorGroups = emptyList(),
                mapThreats = emptyList(),
                enabledScopeText = "All",
                evaluatedAtMs = nowMs
            )
            rf.drawLive(emptyList(), precomputedSnap = emptySnap)

            val airJson = sourceData["rf-aircraft"]
            assertNotNull("rf-aircraft source must be populated during drawLive", airJson)
            val feats = org.json.JSONObject(airJson!!).getJSONArray("features")
            assertEquals("Only non-military ambient aircraft must render when Military is OFF", 1, feats.length())
            assertEquals("ambient:A1B2C3", feats.getJSONObject(0).getJSONObject("properties").getString("hex"))
            rf.destroy()
        } finally {
            actCtrl.pause().stop().destroy()
        }

        // Verify /v1/flights/ambient/{hex}/trail HTTP request and JSON parsing
        val trailPayload = """
            {
              "ok": true,
              "hex": "A1B2C3",
              "trail": [
                [32.2000, -110.9900, 1796400000000, 3500.0],
                [32.2110, -110.9820, 1796400060000, 3650.0],
                [32.2226, -110.9747, 1796400120000, 3810.0]
              ]
            }
        """.trimIndent()
        val parsedPts = KokohoHubClient.parseAmbientAircraftTrailJson(trailPayload)
        assertEquals(3, parsedPts.size)
        assertEquals(32.2000, parsedPts[0].first, 1e-5)
        assertEquals(-110.9900, parsedPts[0].second, 1e-5)
        assertEquals(32.2226, parsedPts[2].first, 1e-5)

        val seenPath = AtomicReference<String?>()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/v1/flights/ambient/A1B2C3/trail") { ex ->
            seenPath.set(ex.requestURI.toString())
            val bytes = trailPayload.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        http.start()
        server = http
        val prevUrl = KokohoHubClient.hubUrl(ctx)
        try {
            KokohoHubClient.setHubUrl(ctx, "http://127.0.0.1:${http.address.port}")
            val livePts = KokohoHubClient.fetchAmbientAircraftTrailBlocking(ctx, "a1b2c3")
            assertEquals(3, livePts.size)
            assertEquals("/v1/flights/ambient/A1B2C3/trail", seenPath.get())

            // With Intelligence + Military branch enabled, trail query includes ?include_military=1
            DeviceTrustManager.setEnrolledForTest(ctx, seatId = "seat-trail", slug = "trail-intel", roles = listOf("INTELLIGENCE"))
            KokohoSignatures.setMilitaryBranchAir(ctx, "DOD_USAF", true)
            assertEquals("/v1/flights/ambient/A1B2C3/trail?include_military=1", KokohoHubClient.buildAmbientAircraftTrailPath(ctx, "A1B2C3"))
        } finally {
            KokohoHubClient.setHubUrl(ctx, prevUrl)
        }
    }

    // ---- 7. v1.5.3: Full App Stop, USB Guard, No Standalone TPMS, Fleet Make Plausibility, Consumer ICE FP, CrashLog & Map Back ----

    @Test
    fun fullAppStopCancelsCheckinWithNullCacheBlocksPostStopAlertsAndGuardsUsbAttach() {
        val am = ctx.getSystemService(android.app.AlarmManager::class.java)
        val shadowAm = Shadows.shadowOf(am)
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val shadowApp = Shadows.shadowOf(app)

        KokohoHubClient.cancelPeriodicCheckin(ctx)
        KokohoHubClient.schedulePeriodicCheckin(ctx)
        assertTrue(
            "Periodic check-in alarm must be scheduled before Stop",
            shadowAm.scheduledAlarms.isNotEmpty()
        )

        // Simulate a process restart where cachedCheckinPi is null while the OS still holds the PendingIntent
        KokohoHubClient.clearCachedCheckinPiForTest()

        ScanForegroundService.isRunning = true
        ScanForegroundService.clearExplicitUserStop()
        ScanForegroundService.requestFullAppStop(ctx)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse("ScanForegroundService.isRunning must be false after Stop", ScanForegroundService.isRunning)
        assertTrue("explicitUserStop must be true after Stop", ScanForegroundService.isExplicitlyStopped())
        assertTrue(
            "AuxnetCheckinReceiver alarm must be cancelled even when cachedCheckinPi was null",
            shadowAm.scheduledAlarms.isEmpty()
        )
        val remainingPi = android.app.PendingIntent.getBroadcast(
            ctx,
            48222,
            Intent(ctx, AuxnetCheckinReceiver::class.java),
            android.app.PendingIntent.FLAG_NO_CREATE or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        assertNull("Check-in PendingIntent must be cancelled on Stop", remainingPi)

        // KokohoAlertDriver.onPostureEvaluated must return shouldAlert = false after Stop
        val nowMs = System.currentTimeMillis()
        val redThreat = EvaluatedThreat(
            uuid = "00000000-0000-0000-0000-000000001530",
            trackUuid = "00000000-0000-0000-0000-000000001530",
            agency = KokohoAgency.DHS_ICE,
            label = "ICE Vehicle",
            posture = PostureColor.RED,
            overallConfidence = 95,
            classificationConfidence = 95,
            spatialConfidence = 95,
            estimatedDistanceM = 20,
            uncertaintyRadiusM = 15,
            bearingDeg = 0,
            closingVelocityMps = 5.0,
            recurrenceSummary = "ICE-ERO-1",
            evidenceSources = listOf(EvidenceBadge("WIFI", "hw:mac:00:30:44:74:AA:01", "ICE-ERO-1", 0.95, nowMs)),
            updatedAtMs = nowMs,
            lat = 32.2226,
            lon = -110.9747,
            isApproximatedPosition = true,
            isPinpointed = true,
            threatLevel = CautionPolicy.THREAT_HIGH
        )
        val snap = PostureSnapshot(
            color = PostureColor.RED,
            headline = "ICE imminent",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = redThreat,
            activeThreats = listOf(redThreat),
            monitorGroups = emptyList(),
            mapThreats = listOf(redThreat),
            enabledScopeText = "All",
            evaluatedAtMs = nowMs
        )
        KokohoAlertDriver.resetForTest()
        val postStopAction = KokohoAlertDriver.onPostureEvaluated(ctx, snap, nowMs)
        assertFalse("Post-stop alert must be suppressed", postStopAction.shouldAlert)

        // UsbAttachActivity must NOT broadcast ACTION_READY while stopped
        shadowApp.broadcastIntents.clear()
        val usbCtrl = Robolectric.buildActivity(org.tucsoncommunity.kokoho.usb.UsbAttachActivity::class.java).create()
        try {
            val usbAct = usbCtrl.get()
            assertTrue("UsbAttachActivity must finish cleanly", usbAct.isFinishing)
            assertFalse(
                "UsbAttachActivity must not emit ACTION_READY while ScanForegroundService is stopped",
                shadowApp.broadcastIntents.any { it.action == org.tucsoncommunity.kokoho.usb.UsbAttachActivity.ACTION_READY }
            )
        } finally {
            usbCtrl.destroy()
        }
    }

    @Test
    fun standaloneTpmsNeverMintsOrAlertsAndFleetMakePlausibilityBlocksHyundaiOnPatrol() {
        KokohoSignatures.ensureLoaded(ctx)
        KokohoSignatures.clearTpmsStateForTest(ctx)
        org.tucsoncommunity.kokoho.sdr.TpmsLog.clear()
        org.tucsoncommunity.kokoho.service.DeviceRegistry.clear()
        org.tucsoncommunity.kokoho.sdr.RadioLog.clear()
        KokohoPostureEngine.clearLocalState()

        try {
            // Fleet make plausibility checks from canonical kokoho_ontology.json
            assertTrue(
                "Hyundai must be rejected (< 0.25) for marked POLICE patrol cruisers",
                KokohoSignatures.tpmsMakeAgencyCompatibility(ctx, "Hyundai", KokohoAgency.CITY_POLICE) < 0.25
            )
            assertTrue(
                "Hyundai must be rejected (< 0.25) for marked SHERIFF patrol cruisers",
                KokohoSignatures.tpmsMakeAgencyCompatibility(ctx, "Hyundai", KokohoAgency.COUNTY_SHERIFF) < 0.25
            )
            assertTrue(
                "Kia/Honda/Toyota/Citroen must be rejected (< 0.25) for marked STATE_POLICE cruisers",
                KokohoSignatures.tpmsMakeAgencyCompatibility(ctx, "Kia", KokohoAgency.STATE_POLICE) < 0.25 &&
                    KokohoSignatures.tpmsMakeAgencyCompatibility(ctx, "Honda", KokohoAgency.STATE_POLICE) < 0.25 &&
                    KokohoSignatures.tpmsMakeAgencyCompatibility(ctx, "Toyota", KokohoAgency.STATE_POLICE) < 0.25 &&
                    KokohoSignatures.tpmsMakeAgencyCompatibility(ctx, "Citroen", KokohoAgency.STATE_POLICE) < 0.25
            )
            assertTrue(
                "Ford must be accepted (>= 0.25) for marked POLICE/SHERIFF/STATE_POLICE cruisers",
                KokohoSignatures.tpmsMakeAgencyCompatibility(ctx, "Ford", KokohoAgency.CITY_POLICE) >= 0.25 &&
                    KokohoSignatures.tpmsMakeAgencyCompatibility(ctx, "Ford", KokohoAgency.COUNTY_SHERIFF) >= 0.25 &&
                    KokohoSignatures.tpmsMakeAgencyCompatibility(ctx, "Ford", KokohoAgency.STATE_POLICE) >= 0.25
            )

            val now = 1_796_500_000_000L
            val fordWheel = org.tucsoncommunity.kokoho.sdr.Tpms.Reading("Ford", "AA11BB22", 240.0, 26.0)
            val hyundaiWheel = org.tucsoncommunity.kokoho.sdr.Tpms.Reading("Hyundai", "CC33DD44", 230.0, 25.0)
            val idWifi = org.tucsoncommunity.kokoho.detect.DeviceIntel.Identity("WiFi access point", emptyList())
            KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
            KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())

            // Co-locate both Ford and Hyundai TPMS with a marked POLICE cruiser across two distinct grid cells
            val loc1 = android.location.Location("gps").apply { latitude = 32.2226; longitude = -110.9747; time = now }
            ScanForegroundService.setLastFixForTest(loc1)
            val geo1 = org.tucsoncommunity.kokoho.service.DeviceRegistry.GeoSample(now, 32.2226, -110.9747)
            org.tucsoncommunity.kokoho.service.DeviceRegistry.report(
                org.tucsoncommunity.kokoho.detect.Advert("00:30:44:6B:5F:10", org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI, -56, "TPD_PATROL_10", timestamp = now),
                emptyList(), idWifi, "Cradlepoint", null, geo1, now, here = geo1
            )
            org.tucsoncommunity.kokoho.sdr.TpmsLog.observe(fordWheel, 26.0, now, 32.2226, -110.9747)
            org.tucsoncommunity.kokoho.sdr.TpmsLog.observe(hyundaiWheel, 26.0, now, 32.2226, -110.9747)
            KokohoPostureEngine.evaluate(ctx, now)

            val t2 = now + 20 * 60_000L
            val loc2 = android.location.Location("gps").apply { latitude = 32.2380; longitude = -110.9600; time = t2 }
            ScanForegroundService.setLastFixForTest(loc2)
            val geo2 = org.tucsoncommunity.kokoho.service.DeviceRegistry.GeoSample(t2, 32.2380, -110.9600)
            org.tucsoncommunity.kokoho.service.DeviceRegistry.clear()
            org.tucsoncommunity.kokoho.sdr.TpmsLog.clear()
            org.tucsoncommunity.kokoho.service.DeviceRegistry.report(
                org.tucsoncommunity.kokoho.detect.Advert("00:30:44:6B:5F:10", org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI, -55, "TPD_PATROL_10", timestamp = t2),
                emptyList(), idWifi, "Cradlepoint", null, geo2, t2, here = geo2
            )
            org.tucsoncommunity.kokoho.sdr.TpmsLog.observe(fordWheel, 27.0, t2, 32.2380, -110.9600)
            org.tucsoncommunity.kokoho.sdr.TpmsLog.observe(hyundaiWheel, 27.0, t2, 32.2380, -110.9600)
            val enc2Snap = KokohoPostureEngine.evaluate(ctx, t2)

            assertNotNull("Ford TPMS should corroborate with POLICE cruiser", KokohoSignatures.lookupVerifiedAgentTpms(ctx, fordWheel.canonicalFacetKey))
            assertNull("Hyundai TPMS must NEVER bind onto POLICE cruiser", KokohoSignatures.lookupVerifiedAgentTpms(ctx, hyundaiWheel.canonicalFacetKey))
            val policeThreat = enc2Snap.activeThreats.firstOrNull { it.agency == KokohoAgency.CITY_POLICE }
            assertNotNull(policeThreat)
            assertTrue("Ford TPMS badge should enrich active POLICE cruiser", policeThreat!!.evidenceSources.any { it.facetKey == fordWheel.canonicalFacetKey })
            assertFalse("Hyundai TPMS badge must never attach to POLICE cruiser", policeThreat.evidenceSources.any { it.facetKey == hyundaiWheel.canonicalFacetKey })

            // Now clear all primary emitters and observe ONLY the previously verified Ford TPMS sensor:
            // TPMS strictly obeys "Supports vehicle make; never alerts alone".
            org.tucsoncommunity.kokoho.service.DeviceRegistry.clear()
            org.tucsoncommunity.kokoho.sdr.RadioLog.clear()
            org.tucsoncommunity.kokoho.sdr.TpmsLog.clear()
            KokohoPostureEngine.clearLocalState()

            val t3 = t2 + 2 * 3_600_000L
            val loc3 = android.location.Location("gps").apply { latitude = 32.1950; longitude = -110.8600; time = t3 }
            ScanForegroundService.setLastFixForTest(loc3)
            org.tucsoncommunity.kokoho.sdr.TpmsLog.observe(fordWheel, 28.0, t3, 32.1950, -110.8600)
            val soloSnap = KokohoPostureEngine.evaluate(ctx, t3)
            assertTrue(
                "Standalone TPMS must NEVER mint an active threat even when verified in learned_tpms_v1",
                soloSnap.activeThreats.isEmpty()
            )
            assertTrue(
                "Standalone TPMS must NEVER mint a map threat",
                soloSnap.mapThreats.isEmpty()
            )

            // Verify solo Tier-B investigative RF (rf:inv:*) is NOT appended to localRawObservations for Hub upload
            val fedBand = org.tucsoncommunity.kokoho.sdr.RadioWatch.Band("FED-VHF", 162_000_000L, 174_000_000L, org.tucsoncommunity.kokoho.sdr.RadioWatch.Kind.SHARED)
            org.tucsoncommunity.kokoho.sdr.RadioLog.observe(
                org.tucsoncommunity.kokoho.sdr.RadioWatch.Event(166_500_000L, 22, fedBand, 70),
                null, 2, t3, 32.1950, -110.8600
            )
            KokohoPostureEngine.evaluate(ctx, t3)
            val rawObs = KokohoPostureEngine.latestRawObservationsForTest()
            assertFalse(
                "Solo investigative rf:inv:* must not be queued in localRawObservations for Hub upload",
                rawObs.any { it.facetKey.startsWith("rf:inv:") || it.modality == "RF_TIER_B" }
            )
        } finally {
            ScanForegroundService.setLastFixForTest(null)
            org.tucsoncommunity.kokoho.sdr.TpmsLog.clear()
            org.tucsoncommunity.kokoho.service.DeviceRegistry.clear()
            org.tucsoncommunity.kokoho.sdr.RadioLog.clear()
            KokohoSignatures.clearTpmsStateForTest(ctx)
            KokohoPostureEngine.clearLocalState()
        }
    }

    @Test
    fun consumerOuiBareIceFalsePositiveBlockedWhileStructuredFederalSsidMatches() {
        KokohoSignatures.ensureLoaded(ctx)
        val arcadyanMac = "18:A5:FF:FD:B3:20"
        val cradlepointMac = "00:30:44:74:AA:BB"

        // Commercial disconfirmed "Thrifty ice cream" on Arcadyan consumer OUI
        assertTrue(KokohoSignatures.matchesCommercialDisconfirmKeyword("Thrifty ice cream", ctx))
        assertFalse(
            "Thrifty ice cream must NEVER match isExplicitAgencyOrTacticalSsid",
            KokohoSignatures.isExplicitAgencyOrTacticalSsid("Thrifty ice cream", arcadyanMac)
        )
        assertNull(
            "Thrifty ice cream on Arcadyan must NEVER classify as DHS_ICE",
            KokohoSignatures.matchOuiOrSsid(arcadyanMac, "Thrifty ice cream", "Arcadyan")
        )
        assertTrue(
            "Thrifty ice cream must be suppressed as commercial/retail",
            KokohoSignatures.isIgnoredInfrastructureOrRetail(arcadyanMac, "Thrifty ice cream")
        )

        // Bare \bICE\b on non-fleet consumer OUI must never match
        assertFalse(
            "Bare ICE on non-fleet consumer OUI must not match explicit agency SSID",
            KokohoSignatures.isExplicitAgencyOrTacticalSsid("Shop ICE WiFi", arcadyanMac)
        )
        assertNull(
            "Bare ICE on non-fleet consumer OUI must not classify as DHS_ICE",
            KokohoSignatures.matchOuiOrSsid(arcadyanMac, "Shop ICE WiFi", "Arcadyan")
        )

        // Structured federal SSID on Cradlepoint fleet router OUI still matches DHS_ICE
        assertTrue(
            "ICE-ERO-1 on 00:30:44 must match isExplicitAgencyOrTacticalSsid",
            KokohoSignatures.isExplicitAgencyOrTacticalSsid("ICE-ERO-1", cradlepointMac)
        )
        assertEquals(
            KokohoAgency.DHS_ICE,
            KokohoSignatures.matchOuiOrSsid(cradlepointMac, "ICE-ERO-1", "Cradlepoint")?.first
        )

        // OntologyEvidenceRenderer must not label consumer OUI Wi-Fi as Fleet Router
        val consumerVm = org.tucsoncommunity.kokoho.ui.OntologyEvidenceRenderer.resolveViewModel(
            evRef = EvidenceRefRecord(
                refId = "evid:wifi_fleet_router",
                facetKey = "hw:mac:$arcadyanMac",
                tier = "1",
                slots = mapOf("ssid" to "Thrifty ice cream", "vendor" to "Arcadyan", "mac" to arcadyanMac)
            ),
            isSpanish = false,
            context = ctx
        )
        assertFalse(
            "Non-fleet consumer Wi-Fi OUI must not be labeled Fleet Router",
            consumerVm.label.contains("Fleet Router", ignoreCase = true)
        )
        assertTrue(
            "Non-fleet consumer Wi-Fi OUI should render as Wireless Access Point",
            consumerVm.label.contains("Wireless Access Point", ignoreCase = true)
        )
    }

    @Test
    fun crashLogInstallRotatesStaleCrashFileOnVersionCodeChange() {
        val prefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(ctx)
        val unseenKey = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.PREFIX_CRASH_LOG + "unseen"
        val crashFile = org.tucsoncommunity.kokoho.util.CrashLog.file(ctx)

        // Seed stale crash file from previous versionCode
        crashFile.writeText("==== 2026-12-01 10:00:00 +0000 ====\nKokoho 1.5.2 (1465)\nRuntimeException\n")
        prefs.edit()
            .putBoolean(unseenKey, true)
            .putInt(org.tucsoncommunity.kokoho.util.CrashLog.KEY_CRASH_LOG_VERSION_CODE, 1465)
            .commit()
        assertTrue(crashFile.exists())

        // Rotating for new versionCode deletes stale file, clears unseen flag, and saves new versionCode
        org.tucsoncommunity.kokoho.util.CrashLog.rotateIfVersionChanged(ctx, 1466)
        assertFalse("Stale crash_log.txt must be deleted on versionCode change", crashFile.exists())
        assertFalse("Unseen crash flag must be cleared on versionCode change", prefs.getBoolean(unseenKey, true))
        assertEquals(1466, prefs.getInt(org.tucsoncommunity.kokoho.util.CrashLog.KEY_CRASH_LOG_VERSION_CODE, -1))

        // Writing a new crash on the same versionCode must NOT be deleted on subsequent start
        crashFile.writeText("==== 2026-12-05 01:00:00 +0000 ====\nKokoho 1.5.3 (1466)\nIllegalStateException\n")
        prefs.edit().putBoolean(unseenKey, true).commit()
        org.tucsoncommunity.kokoho.util.CrashLog.rotateIfVersionChanged(ctx, 1466)
        assertTrue("Fresh crash log from current versionCode must be retained", crashFile.exists())
        assertTrue("Unseen flag for current versionCode must remain true", prefs.getBoolean(unseenKey, false))
        crashFile.delete()
    }

    @Test
    fun mapSelectionBackPressClosesSubmenuFirstThenClearsSelection() {
        val frag = org.tucsoncommunity.kokoho.ui.MapFragment()
        val sel = org.tucsoncommunity.kokoho.ui.RfMap.MapSelection.Detection(
            entityUuid = "00000000-0000-0000-0000-000000001531",
            title = "Sheriff Vehicle",
            subtitle = "PCSD",
            agencyCode = "COUNTY_SHERIFF",
            lat = 32.2226,
            lon = -110.9747,
            radiusM = 40
        )

        // Start with active selection and open Submit Report submenu
        frag.selectOnMap(sel, openSubmenu = true)
        assertNotNull(frag.currentSelection)
        assertTrue(frag.selectionSubmenuOpen)

        // First Back press closes submenu while keeping selection open
        assertTrue("First back press must close selection submenu", frag.handleBackPressForSelection())
        assertFalse("Submenu must be closed after first back press", frag.selectionSubmenuOpen)
        assertNotNull("Selection must remain active after closing submenu", frag.currentSelection)

        // Second Back press dismisses the selection completely
        assertTrue("Second back press must clear active selection", frag.handleBackPressForSelection())
        assertNull("Selection must be null after second back press", frag.currentSelection)
        assertFalse(frag.selectionSubmenuOpen)

        // Third Back press is not consumed
        assertFalse("Third back press must fall through when nothing is selected", frag.handleBackPressForSelection())
    }
}
