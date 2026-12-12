package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.content.Intent
import android.view.View
import androidx.test.core.app.ApplicationProvider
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
import org.tucsoncommunity.kokoho.runtime.KokohoRuntime
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.ui.DeviceDetailActivity
import org.tucsoncommunity.kokoho.ui.MapFragment
import org.tucsoncommunity.kokoho.ui.OntologyEvidenceRenderer
import org.tucsoncommunity.kokoho.util.Prefs
import kotlin.math.cos
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class KokohoFieldNoonFixesTest {

    private lateinit var ctx: Context
    private val obsLat = 32.2226
    private val obsLon = -110.9747
    private val radiusM = CautionPolicy.DEFAULT_RADIUS_M // 2,414 m (1.5 mi)

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoHardwareSignatures.invalidateSignatureMemoCaches()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoLocale.setLocaleOverride(ctx, "en")
        PoliceAircraft.clearTrailsForTest()
        KokohoPostureEngine.clearLocalState()
    }

    @After
    fun tearDown() {
        KokohoLocale.setLocaleOverride(ctx, "en")
        KokohoHardwareSignatures.invalidateSignatureMemoCaches()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        PoliceAircraft.clearTrailsForTest()
        KokohoPostureEngine.clearLocalState()
    }

    private fun buildCirclePoints(
        centerLat: Double,
        centerLon: Double,
        radiusM: Double,
        totalDegrees: Double,
        steps: Int
    ): List<Pair<Double, Double>> {
        val mPerDegLat = 111_132.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(centerLat))
        val pts = ArrayList<Pair<Double, Double>>(steps + 1)
        for (i in 0..steps) {
            val deg = (i.toDouble() / steps.toDouble()) * totalDegrees
            val rad = Math.toRadians(deg)
            val dLat = (radiusM * cos(rad)) / mPerDegLat
            val dLon = (radiusM * sin(rad)) / mPerDegLon
            pts += (centerLat + dLat) to (centerLon + dLon)
        }
        return pts
    }

    private fun buildGridPoints(startLat: Double, startLon: Double, legStepLat: Double = 0.0027): List<Pair<Double, Double>> {
        val pts = mutableListOf<Pair<Double, Double>>()
        for (k in 0..8) pts += (startLat + k * legStepLat) to startLon
        val topLat = startLat + 8 * legStepLat
        pts += (topLat + 0.0012) to (startLon + 0.0025)
        pts += topLat to (startLon + 0.0050)
        for (k in 1..8) pts += (topLat - k * legStepLat) to (startLon + 0.0050)
        pts += (startLat - 0.0012) to (startLon + 0.0075)
        pts += startLat to (startLon + 0.0100)
        for (k in 1..8) pts += (startLat + k * legStepLat) to (startLon + 0.0100)
        return pts
    }

    // ---- 1. Aircraft Alert Policy (3012d476 & b30cddf1) ----

    @Test
    fun cautionPolicyEvaluateFlightEnforcesExactMatrixAndKillsAllForwardProjections() {
        val orbitInsideLat = obsLat + 0.008 // ~890 m N (inside 2,414 m)
        val distant6MiLat = obsLat + 0.087 // ~9.65 km N (~6 mi, outside 2,414 m)

        // Row 1: Actively circling inside radius + Confirmed LE/DHS -> Alert in Casual, Attentive, Paranoid
        for (caution in listOf(
            Prefs.FlightCautionLevel.CASUAL,
            Prefs.FlightCautionLevel.ATTENTIVE,
            Prefs.FlightCautionLevel.PARANOID
        )) {
            val dec = CautionPolicy.evaluateFlight(
                threatLevel = CautionPolicy.THREAT_VERY_HIGH,
                isConfirmed = true,
                distanceM = 900.0,
                radiusM = radiusM,
                caution = caution,
                isCircling = true,
                orbitActive = true,
                orbitCenterLat = orbitInsideLat,
                orbitCenterLon = obsLon,
                observerLat = obsLat,
                observerLon = obsLon
            )
            assertTrue("Active circling confirmed LE/DHS inside radius must alert in $caution", dec.alert)
            assertTrue("Must show on map in $caution", dec.showOnMap)
        }

        // Row 2: Actively circling inside radius + Unattributed/Suspicious (T3) -> Casual=Silent, Attentive=Alert, Paranoid=Alert
        assertFalse(
            "Casual must stay silent on unattributed/suspicious circling",
            CautionPolicy.evaluateFlight(
                threatLevel = CautionPolicy.THREAT_MEDIUM,
                isConfirmed = false,
                distanceM = 900.0,
                radiusM = radiusM,
                caution = Prefs.FlightCautionLevel.CASUAL,
                isCircling = true,
                orbitActive = true,
                orbitCenterLat = orbitInsideLat,
                orbitCenterLon = obsLon,
                observerLat = obsLat,
                observerLon = obsLon
            ).alert
        )
        for (caution in listOf(Prefs.FlightCautionLevel.ATTENTIVE, Prefs.FlightCautionLevel.PARANOID)) {
            assertTrue(
                "Active suspicious circling inside radius must alert in $caution",
                CautionPolicy.evaluateFlight(
                    threatLevel = CautionPolicy.THREAT_MEDIUM,
                    isConfirmed = false,
                    distanceM = 900.0,
                    radiusM = radiusM,
                    caution = caution,
                    isCircling = true,
                    orbitActive = true,
                    orbitCenterLat = orbitInsideLat,
                    orbitCenterLon = obsLon,
                    observerLat = obsLat,
                    observerLon = obsLon
                ).alert
            )
        }

        // Row 3: Direct travel inside radius + Confirmed LE/DHS -> Casual=Silent, Attentive=Silent, Paranoid=Alert
        for (caution in listOf(Prefs.FlightCautionLevel.CASUAL, Prefs.FlightCautionLevel.ATTENTIVE)) {
            val dec = CautionPolicy.evaluateFlight(
                threatLevel = CautionPolicy.THREAT_VERY_HIGH,
                isConfirmed = true,
                distanceM = 600.0,
                radiusM = radiusM,
                caution = caution,
                isCircling = false,
                orbitActive = false,
                observerLat = obsLat,
                observerLon = obsLon
            )
            assertFalse("Direct-travel confirmed LE/DHS must stay silent in $caution", dec.alert)
            assertTrue("Direct-travel confirmed LE/DHS must remain visible on Map in $caution", dec.showOnMap)
        }
        assertTrue(
            "Direct-travel confirmed LE/DHS inside radius must alert in Paranoid",
            CautionPolicy.evaluateFlight(
                threatLevel = CautionPolicy.THREAT_VERY_HIGH,
                isConfirmed = true,
                distanceM = 600.0,
                radiusM = radiusM,
                caution = Prefs.FlightCautionLevel.PARANOID,
                isCircling = false,
                orbitActive = false,
                observerLat = obsLat,
                observerLon = obsLon
            ).alert
        )

        // Row 4: Direct travel / orbitActive=false inside radius + Suspicious (T3) -> Casual=Silent, Attentive=Silent, Paranoid=Alert
        for (caution in listOf(Prefs.FlightCautionLevel.CASUAL, Prefs.FlightCautionLevel.ATTENTIVE)) {
            assertFalse(
                "Direct-travel suspicious flight must stay silent in $caution",
                CautionPolicy.evaluateFlight(
                    threatLevel = CautionPolicy.THREAT_MEDIUM,
                    isConfirmed = false,
                    distanceM = 600.0,
                    radiusM = radiusM,
                    caution = caution,
                    isCircling = true,
                    orbitActive = false,
                    observerLat = obsLat,
                    observerLon = obsLon
                ).alert
            )
        }
        assertTrue(
            "Direct-travel suspicious flight inside radius must alert in Paranoid",
            CautionPolicy.evaluateFlight(
                threatLevel = CautionPolicy.THREAT_MEDIUM,
                isConfirmed = false,
                distanceM = 600.0,
                radiusM = radiusM,
                caution = Prefs.FlightCautionLevel.PARANOID,
                isCircling = true,
                orbitActive = false,
                observerLat = obsLat,
                observerLon = obsLon
            ).alert
        )

        // Zero distant forward-projection alerts at 6 mi (both circling and isCombGrid heading straight South at observer)
        for (caution in Prefs.FlightCautionLevel.values()) {
            val distantComb = CautionPolicy.evaluateFlight(
                threatLevel = CautionPolicy.THREAT_VERY_HIGH,
                isConfirmed = true,
                distanceM = 9_650.0,
                radiusM = radiusM,
                caution = caution,
                isCombGrid = true,
                aircraftLat = distant6MiLat,
                aircraftLon = obsLon,
                headingDeg = 180.0,
                speedMps = 65.0,
                observerLat = obsLat,
                observerLon = obsLon
            )
            assertFalse("6 mi comb/grid aircraft closing toward observer must NEVER alert in $caution", distantComb.alert)
            assertTrue("6 mi confirmed aircraft must remain visible on Map in $caution", distantComb.showOnMap)
        }
    }

    @Test
    fun helicoptersAndTightLocalOrbitsNeverClassifyAsGridSurveyAndSuspicionKillsProjectionAlerts() {
        val gridPts = buildGridPoints(32.2100, -110.9600)
        val fixedWingGrid = PoliceAircraft.evaluatePolylineOrbitKinematics(
            points = gridPts,
            explicitLeOrGov = false,
            altitudeFt = 5000,
            isHelicopter = false
        )
        assertEquals(PoliceAircraft.OrbitPattern.GRID_SURVEY, fixedWingGrid.pattern)

        val heliSamePath = PoliceAircraft.evaluatePolylineOrbitKinematics(
            points = gridPts,
            explicitLeOrGov = true,
            altitudeFt = 3500,
            isHelicopter = true
        )
        assertFalse(
            "Helicopters must NEVER classify as GRID_SURVEY, got ${heliSamePath.pattern}",
            heliSamePath.pattern == PoliceAircraft.OrbitPattern.GRID_SURVEY
        )

        val tightGridPts = buildGridPoints(32.2100, -110.9600, legStepLat = 0.0008)
        val tightEval = PoliceAircraft.evaluatePolylineOrbitKinematics(
            points = tightGridPts,
            explicitLeOrGov = false,
            altitudeFt = 3500,
            isHelicopter = false
        )
        assertFalse(
            "Tight local paths (maxR < 1100 m) must NEVER classify as GRID_SURVEY, got ${tightEval.pattern}",
            tightEval.pattern == PoliceAircraft.OrbitPattern.GRID_SURVEY
        )

        // Distant confirmed LE helicopter (6 mi North, heading straight South toward observer) must NOT alert in any caution level
        val distantLat = obsLat + 0.087
        for (caution in Prefs.FlightCautionLevel.values()) {
            val assess = PoliceAircraft.evaluateFlightSuspicion(
                owner = "ARIZONA DEPARTMENT OF PUBLIC SAFETY",
                registration = "N822AZ",
                callsign = "RANGER1",
                type = "B407",
                hex = "AB38A1",
                label = "Confirmed State Police Helicopter",
                agency = KokohoAgency.STATE_POLICE,
                orbit = PoliceAircraft.OrbitEvaluation(pattern = PoliceAircraft.OrbitPattern.NONE),
                observerLat = obsLat,
                observerLon = obsLon,
                aircraftLat = distantLat,
                aircraftLon = obsLon,
                speedMps = 60.0,
                trackDeg = 180.0,
                observerRadiusM = radiusM,
                cautionLevel = caution
            )
            assertFalse("6 mi closing LE helicopter must NOT alert in $caution", assess.qualifiesForAlert)
        }

        // Direct-travel confirmed LE helicopter inside radius: silent in Casual & Attentive, alert in Paranoid
        val insideLat = obsLat + 0.005 // ~555 m N
        for (caution in listOf(Prefs.FlightCautionLevel.CASUAL, Prefs.FlightCautionLevel.ATTENTIVE)) {
            val assess = PoliceAircraft.evaluateFlightSuspicion(
                owner = "ARIZONA DEPARTMENT OF PUBLIC SAFETY",
                registration = "N822AZ",
                callsign = "RANGER1",
                type = "B407",
                hex = "AB38A1",
                label = "Confirmed State Police Helicopter",
                agency = KokohoAgency.STATE_POLICE,
                orbit = PoliceAircraft.OrbitEvaluation(pattern = PoliceAircraft.OrbitPattern.NONE),
                observerLat = obsLat,
                observerLon = obsLon,
                aircraftLat = insideLat,
                aircraftLon = obsLon,
                speedMps = 55.0,
                trackDeg = 180.0,
                observerRadiusM = radiusM,
                cautionLevel = caution
            )
            assertFalse("Direct-travel confirmed LE inside radius must stay silent in $caution", assess.qualifiesForAlert)
        }
        val paranoidDirect = PoliceAircraft.evaluateFlightSuspicion(
            owner = "ARIZONA DEPARTMENT OF PUBLIC SAFETY",
            registration = "N822AZ",
            callsign = "RANGER1",
            type = "B407",
            hex = "AB38A1",
            label = "Confirmed State Police Helicopter",
            agency = KokohoAgency.STATE_POLICE,
            orbit = PoliceAircraft.OrbitEvaluation(pattern = PoliceAircraft.OrbitPattern.NONE),
            observerLat = obsLat,
            observerLon = obsLon,
            aircraftLat = insideLat,
            aircraftLon = obsLon,
            speedMps = 55.0,
            trackDeg = 180.0,
            observerRadiusM = radiusM,
            cautionLevel = Prefs.FlightCautionLevel.PARANOID
        )
        assertTrue("Direct-travel confirmed LE inside radius must alert in Paranoid", paranoidDirect.qualifiesForAlert)

        // Actively circling inside radius: confirmed LE alerts in Casual + Attentive + Paranoid
        val insideCircle = buildCirclePoints(obsLat + 0.006, obsLon, radiusM = 600.0, totalDegrees = 720.0, steps = 24)
        val circleOrbit = PoliceAircraft.evaluatePolylineOrbitKinematics(insideCircle, explicitLeOrGov = true, altitudeFt = 3500, isHelicopter = true)
        assertEquals(PoliceAircraft.OrbitPattern.SUSTAINED_ORBIT, circleOrbit.pattern)
        for (caution in Prefs.FlightCautionLevel.values()) {
            val assess = PoliceAircraft.evaluateFlightSuspicion(
                owner = "ARIZONA DEPARTMENT OF PUBLIC SAFETY",
                registration = "N822AZ",
                callsign = "RANGER1",
                type = "B407",
                hex = "AB38A1",
                label = "Confirmed State Police Helicopter",
                agency = KokohoAgency.STATE_POLICE,
                orbit = circleOrbit,
                observerLat = obsLat,
                observerLon = obsLon,
                aircraftLat = obsLat + 0.006,
                aircraftLon = obsLon,
                speedMps = 40.0,
                trackDeg = 90.0,
                observerRadiusM = radiusM,
                cautionLevel = caution
            )
            assertTrue("Active circling confirmed LE inside radius must alert in $caution", assess.qualifiesForAlert)
        }
    }

    @Test
    fun aircraftWitnessTitleNeverPrependsVehPrefixWhileGroundVehicleKeepsIt() {
        val nowMs = System.currentTimeMillis()
        val airThreat = EvaluatedThreat(
            uuid = "air-n822az",
            trackUuid = "air-n822az",
            agency = KokohoAgency.STATE_POLICE,
            label = "State Police Helicopter",
            posture = PostureColor.YELLOW,
            overallConfidence = 95,
            classificationConfidence = 95,
            spatialConfidence = 95,
            estimatedDistanceM = 1200,
            uncertaintyRadiusM = 25,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "N822AZ",
            evidenceSources = listOf(EvidenceBadge("ADSB_AIR", "adsb:icao:AB38A1", "N822AZ", 0.95, nowMs)),
            updatedAtMs = nowMs,
            lat = obsLat,
            lon = obsLon,
            isAircraft = true,
            isHelicopter = true,
            aircraftHex = "AB38A1"
        )
        val airWitness = WitnessReportRecord(
            targetKey = "air-n822az",
            entityUuid = "air-n822az",
            agencyCode = "STATE_POLICE",
            subjectKind = "AIRCRAFT",
            vehicleNumber = "N822AZ",
            reportKind = "SIGHTING",
            status = "APPROVED"
        )
        assertEquals(
            "Confirmed State Police: N822AZ",
            KokohoTitleFormatter.formatHighestOrderTitle(airThreat, airWitness)
        )

        val groundThreat = airThreat.copy(uuid = "veh-44", isAircraft = false, isHelicopter = false)
        val groundWitness = airWitness.copy(targetKey = "veh-44", entityUuid = "veh-44", agencyCode = "DHS_ICE", subjectKind = "VEHICLE", vehicleNumber = "44")
        assertEquals(
            "Confirmed ICE: Veh #44",
            KokohoTitleFormatter.formatHighestOrderTitle(groundThreat, groundWitness)
        )
    }

    // ---- 2. Capture Camera Black Screen & Frozen HUD Fix (7740cf55) ----

    @Test
    fun captureCameraResumesCleanlyAfterPauseAndResumeOnAnotherTab() {
        val sensorManager = ctx.getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
        Shadows.shadowOf(sensorManager).addSensor(
            org.robolectric.shadows.ShadowSensor.newInstance(android.hardware.Sensor.TYPE_ROTATION_VECTOR)
        )
        Shadows.shadowOf(ctx as android.app.Application).grantPermissions(android.Manifest.permission.CAMERA)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act = controller.get()
        try {
            // 1. Open Capture tab, then switch to Map tab
            act.kokohoViews.selectTab(KokohoViews.Tab.CAPTURE)
            val captureView = act.kokohoViews.captureView
            assertNotNull("Capture view must be created on first Capture tab open", captureView)
            assertTrue("Initial Capture tab open must register orientation sensors", captureView!!.orientationSensorsRegisteredForTest)
            act.kokohoViews.selectTab(KokohoViews.Tab.MAP)
            assertFalse("Leaving Capture tab must stop orientation sensors", captureView.orientationSensorsRegisteredForTest)

            // 2. Background / lock screen while on Map tab, then resume while still on Map tab
            controller.pause()
            assertTrue("onHostPause must latch isHostPaused = true", captureView.isHostPausedForTest)
            val bindsBeforeResumeOnMap = captureView.cameraBindAttemptCountForTest

            controller.resume()
            assertFalse(
                "MainActivity.onResume must clear captureView.isHostPaused even when resuming on MAP tab",
                captureView.isHostPausedForTest
            )
            assertEquals(
                "Resuming on MAP tab must not bind Capture camera prematurely",
                bindsBeforeResumeOnMap,
                captureView.cameraBindAttemptCountForTest
            )
            assertFalse("Resuming on MAP tab must keep orientation sensors off", captureView.orientationSensorsRegisteredForTest)

            // 3. Switch back to Capture tab -> sensors & camera bind cleanly instead of black screen!
            val bindsBeforeReturnToCapture = captureView.cameraBindAttemptCountForTest
            act.kokohoViews.selectTab(KokohoViews.Tab.CAPTURE)
            assertTrue(
                "Returning to Capture tab after resuming on Map must re-register orientation sensors",
                captureView.orientationSensorsRegisteredForTest
            )
            assertTrue(
                "Returning to Capture tab after resuming on Map must re-attempt camera bind",
                captureView.cameraBindAttemptCountForTest > bindsBeforeReturnToCapture
            )

            // 4. Defensive lifecycle sync: even if onHostPause was called directly while Activity is RESUMED,
            //    onTabSelected syncs isHostPaused from activity lifecycle and re-registers sensors & binds camera.
            captureView.onHostPause()
            assertTrue(captureView.isHostPausedForTest)
            val bindsBeforeDefensiveSync = captureView.cameraBindAttemptCountForTest
            captureView.onTabSelected()
            assertFalse("onTabSelected must defensively sync isHostPaused from RESUMED activity", captureView.isHostPausedForTest)
            assertTrue("onTabSelected must register orientation sensors after defensive sync", captureView.orientationSensorsRegisteredForTest)
            assertTrue("onTabSelected must re-attempt camera bind after defensive sync", captureView.cameraBindAttemptCountForTest > bindsBeforeDefensiveSync)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // ---- 3. Surface Plain "Wi-Fi name" Upfront ----

    @Test
    fun plainWifiNameAppearsUpfrontInOntologyMonitorMapAndDetailWithoutSsidJargon() {
        val nowMs = System.currentTimeMillis()
        // 3a. Ontology slot label uses plain "Wi-Fi name" / "Nombre Wi-Fi" (zero "SSID")
        val wifiRef = EvidenceRefRecord(
            refId = "evid:wifi_fleet_router",
            facetKey = "hw:mac:00:30:44:74:AD:30",
            tier = "1",
            slots = mapOf("ssid" to "PCSD-Vehicle", "vendor" to "Cradlepoint")
        )
        val enVm = OntologyEvidenceRenderer.resolveViewModel(wifiRef, isSpanish = false, context = ctx)
        val esVm = OntologyEvidenceRenderer.resolveViewModel(wifiRef, isSpanish = true, context = ctx)
        assertEquals("Wi-Fi name", enVm.primarySlots.first { it.key == "ssid" }.label)
        assertEquals("Nombre Wi-Fi", esVm.primarySlots.first { it.key == "ssid" }.label)
        assertFalse(enVm.primarySlots.first { it.key == "ssid" }.label.contains("SSID", ignoreCase = true))
        assertFalse(esVm.primarySlots.first { it.key == "ssid" }.label.contains("SSID", ignoreCase = true))

        // 3b. Shared extractor for Wi-Fi named, Wi-Fi hidden, and non-Wi-Fi entities
        val wifiThreat = EvaluatedThreat(
            uuid = "wifi-pcsd-1",
            trackUuid = "wifi-pcsd-1",
            agency = KokohoAgency.COUNTY_SHERIFF,
            label = "Likely PCSD Equipped Vehicle",
            posture = PostureColor.ORANGE,
            overallConfidence = 88,
            classificationConfidence = 90,
            spatialConfidence = 85,
            estimatedDistanceM = 180,
            uncertaintyRadiusM = 45,
            bearingDeg = 0,
            closingVelocityMps = null,
            recurrenceSummary = "Cradlepoint Fleet Router",
            evidenceSources = listOf(
                EvidenceBadge("WIFI_BLE_OUI", "hw:mac:00:30:44:74:AD:30", "PCSD-Vehicle (00:30:44:74:AD:30)", 0.9, nowMs)
            ),
            updatedAtMs = nowMs - 10_000L,
            lat = obsLat + 0.0016,
            lon = obsLon,
            isApproximatedPosition = true,
            hardwareIdentifier = "00:30:44:74:AD:30",
            derivedCard = DerivedEntityCardInfo(
                whatResolution = "Equipped Vehicle",
                whoResolution = "PCSD (90%)",
                evidenceRefs = listOf(wifiRef)
            )
        )
        assertEquals("PCSD-Vehicle", KokohoTitleFormatter.extractPrimaryWifiName(wifiThreat, isSpanish = false))

        val hiddenWifiThreat = wifiThreat.copy(
            uuid = "wifi-hidden-1",
            evidenceSources = listOf(
                EvidenceBadge("WIFI_BLE_OUI", "hw:mac:00:30:44:B3:E7:10", "Cradlepoint Fleet Router (00:30:44:B3:E7:10)", 0.85, nowMs)
            ),
            hardwareIdentifier = "00:30:44:B3:E7:10",
            derivedCard = DerivedEntityCardInfo(
                whatResolution = "Equipped Vehicle",
                whoResolution = "CBP (85%)",
                evidenceRefs = listOf(
                    EvidenceRefRecord(
                        refId = "evid:wifi_fleet_router",
                        facetKey = "hw:mac:00:30:44:B3:E7:10",
                        tier = "1",
                        slots = mapOf("vendor" to "Cradlepoint")
                    )
                )
            )
        )
        assertEquals("Hidden", KokohoTitleFormatter.extractPrimaryWifiName(hiddenWifiThreat, isSpanish = false))
        assertEquals("Oculta", KokohoTitleFormatter.extractPrimaryWifiName(hiddenWifiThreat, isSpanish = true))

        val bleBodycamThreat = wifiThreat.copy(
            uuid = "ble-bwc-1",
            whatCode = "AGENT",
            evidenceSources = listOf(
                EvidenceBadge("COMPANION_BODY_CAM", "hw:kit:bwc:00:25:DF:11:22:33", "Axon Bodycam", 0.9, nowMs)
            ),
            derivedCard = null
        )
        assertNull("BLE bodycam must return null Wi-Fi name", KokohoTitleFormatter.extractPrimaryWifiName(bleBodycamThreat))
        assertNull("Aircraft must return null Wi-Fi name", KokohoTitleFormatter.extractPrimaryWifiName(wifiThreat.copy(isAircraft = true)))
        assertNull("Drone must return null Wi-Fi name", KokohoTitleFormatter.extractPrimaryWifiName(wifiThreat.copy(isDrone = true)))

        // 3c. Monitor subtext surfaces "Wi-Fi name: PCSD-Vehicle" (EN) and "Nombre Wi-Fi: PCSD-Vehicle" (ES)
        val group = AgencyMonitorGroup(
            agency = KokohoAgency.COUNTY_SHERIFF,
            posture = PostureColor.ORANGE,
            distinctUnits = listOf(wifiThreat),
            primaryCount = 1,
            primaryRadiusM = 45,
            primaryEdgeDistanceM = 135,
            widerCount = 0,
            widerRadiusM = null,
            lastSeenMs = nowMs - 10_000L
        )
        KokohoLocale.setLocaleOverride(ctx, "en")
        val enSub = group.formatMonitorSubtext(ctx, nowMs)
        assertTrue("Monitor subtext must show 'Wi-Fi name: PCSD-Vehicle', got: $enSub", enSub.contains("Wi-Fi name: PCSD-Vehicle"))
        assertFalse("Monitor subtext must never contain 'SSID' jargon", enSub.contains("SSID", ignoreCase = true))
        assertFalse("Monitor subtext must never contain em/en-dashes", '\u2014' in enSub || '\u2013' in enSub)

        KokohoLocale.setLocaleOverride(ctx, "es")
        val esSub = group.formatMonitorSubtext(ctx, nowMs)
        assertTrue("Spanish Monitor subtext must show 'Nombre Wi-Fi: PCSD-Vehicle', got: $esSub", esSub.contains("Nombre Wi-Fi: PCSD-Vehicle"))
        KokohoLocale.setLocaleOverride(ctx, "en")

        // 3d. Map selection footer subtitle surfaces "Wi-Fi name: PCSD-Vehicle"
        val mapSub = MapFragment.formatDetectionSelectionSubtitle(wifiThreat, "PCSD · 10s ago", isSpanish = false)
        assertTrue("Map footer subtitle must include 'Wi-Fi name: PCSD-Vehicle', got: $mapSub", mapSub.startsWith("Wi-Fi name: PCSD-Vehicle"))
        assertFalse("Map footer subtitle must never contain 'SSID' jargon", mapSub.contains("SSID", ignoreCase = true))

        // 3e. DeviceDetailActivity top header displays "Wi-Fi name: PCSD-Vehicle" above the fold
        val snap = PostureSnapshot(
            color = PostureColor.ORANGE,
            headline = "PCSD",
            subheadline = enSub,
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = wifiThreat,
            activeThreats = listOf(wifiThreat),
            monitorGroups = listOf(group),
            mapThreats = listOf(wifiThreat),
            enabledScopeText = "All",
            evaluatedAtMs = nowMs
        )
        KokohoRuntime.publishPosture(snap, ctx, dispatchAlerts = false)
        val intent = Intent(ctx, DeviceDetailActivity::class.java).apply {
            putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:${wifiThreat.uuid}")
        }
        val detailCtrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, intent).setup()
        try {
            val detailAct = detailCtrl.get()
            assertEquals(View.VISIBLE, detailAct.headerSubtitleText.visibility)
            assertEquals("Wi-Fi name: PCSD-Vehicle", detailAct.headerSubtitleText.text.toString())
        } finally {
            detailCtrl.pause().stop().destroy()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    // ---- 4. AMR/GMR (FIRE) & Red Cross (AMRED-*) Rules ----

    @Test
    fun amrGmrAmbulanceMapsToFireAndRedCrossBloodmobilesAreSuppressed() {
        val amrMac = "06:30:44:55:12:34"
        assertFalse(
            "GMREPCR on 06:30:44:55: must NOT be ignored as benign infrastructure",
            KokohoHardwareSignatures.isIgnoredInfrastructureOrRetail(amrMac, "GMREPCR")
        )
        assertTrue(
            "GMREPCR must be treated as an explicit agency/tactical SSID",
            KokohoHardwareSignatures.isExplicitAgencyOrTacticalSsid("GMREPCR", amrMac)
        )
        val amrMatch = KokohoHardwareSignatures.matchOuiOrSsid(amrMac, "GMREPCR", "Cradlepoint")
        assertNotNull("GMREPCR must match FIRE", amrMatch)
        assertEquals(KokohoAgency.FIRE, amrMatch!!.first)
        assertEquals("AMR / GMR Ambulance (GMREPCR)", amrMatch.second)

        // Multi-radio chassis group containing GMREPCR + sibling rmat VAP stays FIRE (never suppressed)
        val nowMs = System.currentTimeMillis()
        val gmrepcrSnap = DeviceRegistry.Snapshot(
            mac = "06:30:44:55:12:34",
            source = org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI,
            sources = setOf(org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI),
            name = "GMREPCR",
            vendor = "Cradlepoint",
            deviceType = "Router",
            facts = emptyList(),
            hits = emptyList(),
            rssi = -58,
            bestRssi = -58,
            distanceM = 12.0,
            addressType = org.tucsoncommunity.kokoho.detect.AddressType.PUBLIC,
            firstSeen = nowMs - 5_000L,
            lastSeen = nowMs,
            sightings = 2,
            remoteId = null,
            following = false,
            known = null,
            advert = null,
            history = emptyList(),
            path = emptyList(),
            bestPosition = null,
            lastPosition = null,
            upSince = null
        )
        val siblingRmatSnap = gmrepcrSnap.copy(mac = "06:30:44:55:12:35", name = "rmat")
        assertFalse(
            "Cradlepoint chassis broadcasting GMREPCR alongside sibling VAP must not be suppressed",
            KokohoHardwareSignatures.isStationaryOrCommercialRouterGroup(listOf(gmrepcrSnap, siblingRmatSnap), ctx)
        )

        // Actual City of Tucson municipal traffic cabinet on 00:30:44:55: ("rmat") remains ignored
        assertTrue(
            "Municipal traffic cabinet 00:30:44:55: with rmat must remain ignored",
            KokohoHardwareSignatures.isIgnoredInfrastructureOrRetail("00:30:44:55:AA:BB", "rmat")
        )

        // American Red Cross bloodmobiles (AMRED-*) must be suppressed across all variants
        for (redCrossSsid in listOf("AMRED-COLLECTIONS.2-2018", "AMRED-RAPIDPASS", "AMRED_GUEST", "AMRED LAN", "AMRED-2026")) {
            val rcMac = "00:30:44:91:22:33"
            assertTrue(
                "Red Cross SSID '$redCrossSsid' must be ignored",
                KokohoHardwareSignatures.isIgnoredInfrastructureOrRetail(rcMac, redCrossSsid)
            )
            assertNull(
                "Red Cross SSID '$redCrossSsid' must never match as Suspicious Unknown Vehicle",
                KokohoHardwareSignatures.matchOuiOrSsid(rcMac, redCrossSsid, "Cradlepoint")
            )
            assertNull(
                "Red Cross SSID '$redCrossSsid' must return null from matchOui",
                KokohoHardwareSignatures.matchOui(rcMac, redCrossSsid)
            )
        }
    }

    // ---- 5. Orbit-Focus 0.8*R Geometry & Continuous Periphery Single-Alert Stability ----

    @Test
    fun orbitFocusGeometryHoldsSteadySingleOrangeAlertOnPeripheryEscalatesInsideFocusAndClearsOutsideRadius() {
        val mPerDegLat = 111_132.0
        // 1. Verify polyline orbit kinematics populates orbitRadiusM (~800 m)
        val peripheryCenterLat = obsLat + (1_200.0 / mPerDegLat) // 1,200 m North
        val circle800 = buildCirclePoints(peripheryCenterLat, obsLon, radiusM = 800.0, totalDegrees = 720.0, steps = 24)
        val orbitEval = PoliceAircraft.evaluatePolylineOrbitKinematics(circle800, explicitLeOrGov = true, altitudeFt = 3500, isHelicopter = true)
        assertEquals(PoliceAircraft.OrbitPattern.SUSTAINED_ORBIT, orbitEval.pattern)
        assertNotNull("OrbitEvaluation must expose orbitRadiusM", orbitEval.orbitRadiusM)
        assertEquals(800.0, orbitEval.orbitRadiusM!!, 25.0)

        // 2. Periphery zone: center = 1,200 m, R = 800 m -> focusRadius = 640 m, distToOrbitPath = 400 m <= 2,414 m -> ORANGE
        val peripheryGeom = CautionPolicy.evaluateOrbitFocusGeometry(
            observerLat = obsLat,
            observerLon = obsLon,
            orbitCenterLat = peripheryCenterLat,
            orbitCenterLon = obsLon,
            orbitRadiusM = 800.0,
            alertRadiusM = radiusM
        )
        assertEquals(640.0, peripheryGeom.focusRadiusM, 0.5)
        assertFalse("1,200 m center must be outside 640 m focus zone", peripheryGeom.inFocusZone)
        assertTrue("400 m orbit path distance must be inside 2,414 m alert radius", peripheryGeom.orbitPathWithinAlertRadius)
        assertEquals(PostureColor.ORANGE, peripheryGeom.posture)

        // Floor check for tight/hovering orbit (R = 200 m -> focusRadiusM = 350 m) and null fallback (R = 450 m -> focus = 360 m)
        val tightGeom = CautionPolicy.evaluateOrbitFocusGeometry(obsLat, obsLon, obsLat + (300.0 / mPerDegLat), obsLon, orbitRadiusM = 200.0, alertRadiusM = radiusM)
        assertEquals(350.0, tightGeom.focusRadiusM, 0.5)
        assertEquals(PostureColor.RED, tightGeom.posture)
        val fallbackGeom = CautionPolicy.evaluateOrbitFocusGeometry(obsLat, obsLon, peripheryCenterLat, obsLon, orbitRadiusM = null, alertRadiusM = radiusM)
        assertEquals(450.0, fallbackGeom.orbitRadiusM, 0.5)
        assertEquals(360.0, fallbackGeom.focusRadiusM, 0.5)

        // 3. 20 minutes of continuous periphery circling (80 ticks x 15 s) while airframe swings from 400 m (near edge) to 2,000 m (far edge):
        //    Posture remains ORANGE (no RED flicker!) and KokohoAlertDriver fires EXACTLY 1 alert across all 20 minutes!
        val t0 = 1_796_400_000_000L
        var memory: Map<String, PostureAlertSubscriber.EntityAlertMemory> = emptyMap()
        var alertsFired = 0
        for (tick in 0..80) {
            val nowMs = t0 + tick * 15_000L
            val angleRad = Math.toRadians((tick * 30.0) % 360.0)
            // Airframe swings smoothly around (peripheryCenterLat, obsLon) with R = 800 m -> 400 m at South edge, 2,000 m at North edge
            val airLat = peripheryCenterLat + (800.0 * cos(angleRad)) / mPerDegLat
            val airLon = obsLon + (800.0 * sin(angleRad)) / (111_320.0 * cos(Math.toRadians(obsLat)))
            val distToAirframeM = CautionPolicy.haversineMeters(obsLat, obsLon, airLat, airLon).toInt()
            val geom = CautionPolicy.evaluateOrbitFocusGeometry(obsLat, obsLon, peripheryCenterLat, obsLon, 800.0, radiusM)
            assertEquals("Airframe swinging to $distToAirframeM m must stay ORANGE on periphery", PostureColor.ORANGE, geom.posture)

            val threat = EvaluatedThreat(
                uuid = "air-orbit-periphery",
                trackUuid = "air-orbit-periphery",
                agency = KokohoAgency.STATE_POLICE,
                label = "Confirmed State Police: N822AZ",
                posture = geom.posture,
                overallConfidence = 95,
                classificationConfidence = 95,
                spatialConfidence = 95,
                estimatedDistanceM = distToAirframeM,
                uncertaintyRadiusM = 25,
                bearingDeg = null,
                closingVelocityMps = 35.0,
                recurrenceSummary = "Orbiting",
                evidenceSources = listOf(EvidenceBadge("ADSB_AIR", "adsb:icao:AB38A1", "N822AZ", 0.95, nowMs)),
                updatedAtMs = nowMs,
                lat = airLat,
                lon = airLon,
                isApproximatedPosition = true,
                isPinpointed = true,
                isAircraft = true,
                isHelicopter = true,
                aircraftHex = "AB38A1",
                isCircling = true,
                threatLevel = CautionPolicy.THREAT_VERY_HIGH,
                orbitActive = true,
                orbitCenterLat = peripheryCenterLat,
                orbitCenterLon = obsLon,
                orbitRadiusM = 800.0
            )
            val snap = PostureSnapshot(
                color = geom.posture,
                headline = "State Police",
                subheadline = "",
                distanceAndBearingText = "",
                bottomConfidenceText = "",
                primaryThreat = threat,
                activeThreats = listOf(threat),
                monitorGroups = emptyList(),
                mapThreats = listOf(threat),
                enabledScopeText = "All",
                evaluatedAtMs = nowMs
            )
            val action = KokohoAlertDriver.computeMonitorAlertAction(
                snapshot = snap,
                previousMemory = memory,
                nowMs = nowMs,
                cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
                radiusM = radiusM,
                observerLat = obsLat,
                observerLon = obsLon
            )
            memory = action.updatedMemory
            if (action.shouldAlert) alertsFired++
        }
        assertEquals("20 minutes of continuous periphery circling must fire EXACTLY 1 alert", 1, alertsFired)

        // 4. Orbit focus shifts onto user (center = 500 m <= 640 m focusRadius) -> escalates immediately to RED & fires alert #2!
        val focusNowMs = t0 + 81 * 15_000L
        val focusCenterLat = obsLat + (500.0 / mPerDegLat)
        val focusGeom = CautionPolicy.evaluateOrbitFocusGeometry(obsLat, obsLon, focusCenterLat, obsLon, 800.0, radiusM)
        assertTrue("500 m center must be inside 640 m focus zone", focusGeom.inFocusZone)
        assertEquals(PostureColor.RED, focusGeom.posture)
        val focusThreat = EvaluatedThreat(
            uuid = "air-orbit-periphery",
            trackUuid = "air-orbit-periphery",
            agency = KokohoAgency.STATE_POLICE,
            label = "Confirmed State Police: N822AZ",
            posture = focusGeom.posture,
            overallConfidence = 95,
            classificationConfidence = 95,
            spatialConfidence = 95,
            estimatedDistanceM = 500,
            uncertaintyRadiusM = 25,
            bearingDeg = null,
            closingVelocityMps = 35.0,
            recurrenceSummary = "Orbiting",
            evidenceSources = listOf(EvidenceBadge("ADSB_AIR", "adsb:icao:AB38A1", "N822AZ", 0.95, focusNowMs)),
            updatedAtMs = focusNowMs,
            lat = focusCenterLat,
            lon = obsLon,
            isApproximatedPosition = true,
            isPinpointed = true,
            isAircraft = true,
            isHelicopter = true,
            aircraftHex = "AB38A1",
            isCircling = true,
            threatLevel = CautionPolicy.THREAT_VERY_HIGH,
            orbitActive = true,
            orbitCenterLat = focusCenterLat,
            orbitCenterLon = obsLon,
            orbitRadiusM = 800.0
        )
        val focusAction = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = PostureSnapshot(
                color = PostureColor.RED,
                headline = "State Police",
                subheadline = "",
                distanceAndBearingText = "",
                bottomConfidenceText = "",
                primaryThreat = focusThreat,
                activeThreats = listOf(focusThreat),
                monitorGroups = emptyList(),
                mapThreats = listOf(focusThreat),
                enabledScopeText = "All",
                evaluatedAtMs = focusNowMs
            ),
            previousMemory = memory,
            nowMs = focusNowMs,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
            radiusM = radiusM,
            observerLat = obsLat,
            observerLon = obsLon
        )
        assertTrue("Shifting orbit center inside 0.8 * R focus must immediately escalate and alert", focusAction.shouldAlert)
        assertEquals(PostureAlertSubscriber.AlertReason.IMMINENT_PROXIMITY, focusAction.reason)

        // 5. Orbit path leaves alert radius (center = 3,500 m, R = 800 m -> distToPath = 2,700 m > 2,414 m) -> YELLOW & drops off Monitor!
        val farCenterLat = obsLat + (3_500.0 / mPerDegLat)
        val farGeom = CautionPolicy.evaluateOrbitFocusGeometry(obsLat, obsLon, farCenterLat, obsLon, 800.0, radiusM)
        assertFalse("Orbit path at 2,700 m must be outside 2,414 m alert radius", farGeom.orbitPathWithinAlertRadius)
        assertEquals(PostureColor.YELLOW, farGeom.posture)
        val farDecision = CautionPolicy.evaluateFlight(
            threatLevel = CautionPolicy.THREAT_VERY_HIGH,
            isConfirmed = true,
            distanceM = 2_700.0,
            radiusM = radiusM,
            caution = Prefs.FlightCautionLevel.ATTENTIVE,
            isCircling = true,
            orbitActive = true,
            orbitCenterLat = farCenterLat,
            orbitCenterLon = obsLon,
            observerLat = obsLat,
            observerLon = obsLon,
            orbitRadiusM = 800.0
        )
        assertFalse("Orbit path outside alert radius must NOT alert on Monitor", farDecision.alert)
        assertTrue("Orbit path outside alert radius must remain visible on Map", farDecision.showOnMap)
    }

    // ---- 6. Auto-Hide Manned Aircraft Tracks at Street Zoom (z >= 15.0) ----

    @Test
    fun mannedAircraftTrackLayersAutoHideAtStreetZoomWhileDroneTracksStayVisible() {
        val act = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val addedLayers = LinkedHashMap<String, org.json.JSONObject>()
        val addedSources = HashSet<String>()
        val fakeEngine = object : org.tucsoncommunity.kokoho.ui.MapEngine {
            override val provider = org.tucsoncommunity.kokoho.ui.MapEngine.Provider.OPENFREEMAP
            override val view = View(act)
            override val credit = ""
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
            override fun hasSource(id: String) = id in addedSources
            override fun addImage(id: String, bitmap: android.graphics.Bitmap) {}
            override fun addSource(id: String) { addedSources += id }
            override fun setData(source: String, geoJson: String) {}
            override fun addLayer(json: org.json.JSONObject) { addedLayers[json.getString("id")] = json }
            override fun setPaint(layer: String, name: String, value: String) {}
            override val camera = org.tucsoncommunity.kokoho.ui.MapEngine.Camera(obsLat, obsLon, 14.0, 0.0, 0.0)
            override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
            override fun zoomTo(zoom: Double) {}
            override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
            override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
            override fun visibleBox() = org.tucsoncommunity.kokoho.ui.MapEngine.Box(32.3, -110.9, 32.1, -111.0)
            override fun toLatLon(x: Float, y: Float) = obsLat to obsLon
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

        val rfMap = org.tucsoncommunity.kokoho.ui.RfMap(act, fakeEngine)
        rfMap.loadStyle(dark = true) {}

        val airTracksLayer = addedLayers["rf-flight-tracks"]
        val droneTracksLayer = addedLayers[org.tucsoncommunity.kokoho.ui.RfMap.DRONE_TRACKS]
        val airTrendsLayer = addedLayers["rf-flight-trends"]
        val airTraceLayer = addedLayers["rf-trace"]
        val closeTraceLayer = addedLayers[org.tucsoncommunity.kokoho.ui.RfMap.TRACE_CLOSE]

        assertNotNull("rf-flight-tracks layer must exist", airTracksLayer)
        assertNotNull("rf-drone-tracks layer must exist", droneTracksLayer)
        assertNotNull("rf-flight-trends layer must exist", airTrendsLayer)
        assertNotNull("rf-trace layer must exist", airTraceLayer)
        assertNotNull("rf-trace-close layer must exist", closeTraceLayer)

        // Manned aircraft tracks, trends, and selected trace MUST cap at maxzoom = 15.0
        assertEquals(org.tucsoncommunity.kokoho.ui.RfMap.AIRCRAFT_TRACK_MAX_ZOOM, airTracksLayer!!.getDouble("maxzoom"), 0.001)
        assertEquals(org.tucsoncommunity.kokoho.ui.RfMap.AIRCRAFT_TRACK_MAX_ZOOM, airTrendsLayer!!.getDouble("maxzoom"), 0.001)
        assertEquals(org.tucsoncommunity.kokoho.ui.RfMap.AIRCRAFT_TRACK_MAX_ZOOM, airTraceLayer!!.getDouble("maxzoom"), 0.001)

        // Drone tracks and close/ground traces MUST NOT have a maxzoom cap
        assertFalse("Drone flight tracks must remain visible at all zooms (no maxzoom cap)", droneTracksLayer!!.has("maxzoom"))
        assertFalse("Drone/ground trace must remain visible at all zooms (no maxzoom cap)", closeTraceLayer!!.has("maxzoom"))

        // MapLibreEngine parses maxzoom cleanly from layer JSON
        val (airMin, airMax) = org.tucsoncommunity.kokoho.ui.MapLibreEngine.parseLayerZoomBounds(airTracksLayer)
        assertNull(airMin)
        assertEquals(15.0f, airMax!!, 0.001f)
        val (droneMin, droneMax) = org.tucsoncommunity.kokoho.ui.MapLibreEngine.parseLayerZoomBounds(droneTracksLayer)
        assertNull(droneMin)
        assertNull(droneMax)
    }
}
