package org.tucsoncommunity.kokoho

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.ui.KokohoJourneyUi
import org.tucsoncommunity.kokoho.ui.KokohoReportWizard
import org.tucsoncommunity.kokoho.ui.RfMap
import org.tucsoncommunity.kokoho.util.Prefs
import kotlin.math.cos
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class FlightCautionAndUiConsolidationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoSignatures.ensureLoaded(context)
        PoliceAircraft.clearTrailsForTest()
        KokohoHubClient.clearCachedObjects()
    }

    @After
    fun tearDown() {
        PoliceAircraft.clearTrailsForTest()
        KokohoHubClient.clearCachedObjects()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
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

    @Test
    fun singleConfigurableObserverRadiusDefaultsToOnePointFiveMilesWithoutSeparateCirclingOverride() {
        org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(context).edit().clear().commit()
        assertEquals(1.5f, Prefs.aircraftAlertMilesFloat(context), 0.001f)
        val defaultM = Prefs.aircraftAlertDistanceMeters(context, isCircling = false)
        val circlingM = Prefs.aircraftAlertDistanceMeters(context, isCircling = true)
        assertEquals(1.5 * Prefs.METERS_PER_MILE, defaultM, 0.5)
        assertEquals("Circling must share the single observer radius variable", defaultM, circlingM, 0.001)

        Prefs.setAircraftAlertMilesFloat(context, 3.5f)
        assertEquals(3.5f, Prefs.aircraftAlertMilesFloat(context), 0.001f)
        assertEquals(3.5 * Prefs.METERS_PER_MILE, Prefs.aircraftAlertDistanceMeters(context, isCircling = true), 0.5)

        assertEquals(Prefs.FlightCautionLevel.ATTENTIVE, Prefs.flightCautionLevel(context))
        assertEquals(Prefs.FlightCautionLevel.PARANOID, Prefs.cycleFlightCautionLevel(context))
        assertEquals(Prefs.FlightCautionLevel.CASUAL, Prefs.cycleFlightCautionLevel(context))
        assertEquals(Prefs.FlightCautionLevel.ATTENTIVE, Prefs.cycleFlightCautionLevel(context))
    }

    @Test
    fun orbitKinematicsDistinguishesSustainedSurveillanceCircleFromGridSurveyAndSTurnTraining() {
        // 1. Sustained clockwise surveillance orbit (720 deg around a focal point, radius ~850m)
        val circlePts = buildCirclePoints(32.2500, -110.9500, radiusM = 850.0, totalDegrees = 720.0, steps = 24)
        val circleEval = PoliceAircraft.evaluatePolylineOrbitKinematics(circlePts, explicitLeOrGov = false, altitudeFt = 4200)
        assertEquals(PoliceAircraft.OrbitPattern.SUSTAINED_ORBIT, circleEval.pattern)
        assertTrue(circleEval.isSustainedCircling)
        assertTrue("Expected high turn consistency, got ${circleEval.turnConsistency}", circleEval.turnConsistency >= 0.85)
        assertTrue("Expected tight radial CV, got ${circleEval.radialCv}", circleEval.radialCv <= 0.30)

        // 2. Parallel lawnmower grid / aerial survey (3 straight 2.4 km N-S legs with alternating +180 / -180 U-turns)
        val gridPts = mutableListOf<Pair<Double, Double>>()
        for (k in 0..8) gridPts += (32.2100 + k * 0.0027) to -110.9600 // Leg 1 North (~2.4 km)
        gridPts += 32.2355 to -110.9575
        gridPts += 32.2343 to -110.9550 // +180 right turnaround
        for (k in 1..8) gridPts += (32.2343 - k * 0.0027) to -110.9550 // Leg 2 South (~2.4 km)
        gridPts += 32.2088 to -110.9525
        gridPts += 32.2100 to -110.9500 // -180 left turnaround
        for (k in 1..8) gridPts += (32.2100 + k * 0.0027) to -110.9500 // Leg 3 North (~2.4 km)
        val gridEval = PoliceAircraft.evaluatePolylineOrbitKinematics(gridPts, explicitLeOrGov = false, altitudeFt = 5000)
        assertEquals(PoliceAircraft.OrbitPattern.GRID_SURVEY, gridEval.pattern)
        assertFalse(gridEval.isSustainedCircling)
        assertEquals(0.0, gridEval.recentSustainedOrbitScore, 0.001)

        // 3. Sporadic flight training S-turns (alternating left/right turns)
        val sTurnPts = listOf(
            32.2100 to -110.9500,
            32.2130 to -110.9470,
            32.2160 to -110.9500,
            32.2190 to -110.9530,
            32.2220 to -110.9500,
            32.2250 to -110.9470,
            32.2280 to -110.9500,
            32.2310 to -110.9530,
            32.2340 to -110.9500,
            32.2370 to -110.9470
        )
        val trainingEval = PoliceAircraft.evaluatePolylineOrbitKinematics(sTurnPts, explicitLeOrGov = false, altitudeFt = 4500)
        assertFalse("Flight training S-turns must never classify as sustained orbit", trainingEval.isSustainedCircling)
        assertEquals(0.0, trainingEval.recentSustainedOrbitScore, 0.001)
    }

    @Test
    fun cautionLevelsGovernVisibilityAndAlertsAcrossCasualAttentiveAndParanoid() {
        val obsLat = 32.2226
        val obsLon = -110.9747
        val radius1p5Mi = 1.5 * Prefs.METERS_PER_MILE // 2,414 m

        // Aircraft Aorbited ~4.2 km North of observer (outside 1.5 mi), then rolled out South (180 deg) toward observer
        val orbitNorth = buildCirclePoints(32.2605, -110.9747, radiusM = 750.0, totalDegrees = 660.0, steps = 20)
        val rolloutPts = orbitNorth + listOf(
            32.2560 to -110.9747,
            32.2520 to -110.9747,
            32.2480 to -110.9747
        )
        val rolloutEval = PoliceAircraft.evaluatePolylineOrbitKinematics(rolloutPts, explicitLeOrGov = false, altitudeFt = 4800)
        assertTrue("Post-orbit rollout must retain recentSustainedOrbitScore >= 0.65, got ${rolloutEval.recentSustainedOrbitScore}",
            rolloutEval.recentSustainedOrbitScore >= 0.65)

        val curLat = 32.2480 // ~2.82 km North (> 2,414 m radius, but closing straight South at 180 deg!)
        val curLon = -110.9747

        val casualOutside = PoliceAircraft.evaluateFlightSuspicion(
            owner = "OBRERO LEASING LLC",
            registration = "N404XX",
            callsign = null,
            type = "PC12",
            hex = "A4B123",
            label = null,
            agency = KokohoAgency.SUSPICIOUS,
            orbit = rolloutEval,
            observerLat = obsLat,
            observerLon = obsLon,
            aircraftLat = curLat,
            aircraftLon = curLon,
            speedMps = 55.0,
            trackDeg = 180.0,
            observerRadiusM = radius1p5Mi,
            cautionLevel = Prefs.FlightCautionLevel.CASUAL
        )
        assertFalse("Casual must hide aircraft outside observer radius", casualOutside.qualifiesForVisibility)
        assertFalse(casualOutside.qualifiesForAlert)

        val attentiveInbound = PoliceAircraft.evaluateFlightSuspicion(
            owner = "OBRERO LEASING LLC",
            registration = "N404XX",
            callsign = null,
            type = "PC12",
            hex = "A4B123",
            label = null,
            agency = KokohoAgency.SUSPICIOUS,
            orbit = rolloutEval,
            observerLat = obsLat,
            observerLon = obsLon,
            aircraftLat = curLat,
            aircraftLon = curLon,
            speedMps = 55.0,
            trackDeg = 180.0,
            observerRadiusM = radius1p5Mi,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE
        )
        assertFalse("Attentive must NOT alert on distant post-orbit rollout outside observer radius (zero forward-projection alerts)", attentiveInbound.qualifiesForAlert)

        // Active sustained orbit centered INSIDE the 1.5 mi observer radius MUST alert in Attentive
        val orbitInside = buildCirclePoints(obsLat + 0.008, obsLon, radiusM = 750.0, totalDegrees = 660.0, steps = 20)
        val orbitInsideEval = PoliceAircraft.evaluatePolylineOrbitKinematics(orbitInside, explicitLeOrGov = false, altitudeFt = 4800)
        val attentiveInZoneOrbit = PoliceAircraft.evaluateFlightSuspicion(
            owner = "OBRERO LEASING LLC",
            registration = "N404XX",
            callsign = null,
            type = "PC12",
            hex = "A4B123",
            label = null,
            agency = KokohoAgency.SUSPICIOUS,
            orbit = orbitInsideEval,
            observerLat = obsLat,
            observerLon = obsLon,
            aircraftLat = obsLat + 0.008,
            aircraftLon = obsLon,
            speedMps = 55.0,
            trackDeg = 180.0,
            observerRadiusM = radius1p5Mi,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE
        )
        assertTrue("Attentive must surface active in-zone sustained-circling aircraft", attentiveInZoneOrbit.qualifiesForVisibility)
        assertTrue("Attentive must alert on active sustained-circling aircraft inside observer radius", attentiveInZoneOrbit.qualifiesForAlert)

        // Private individual Cessna 180 ("SPLAN DAVID L, SPLAN JESSE J") non-orbiting outside zone -> hidden in Attentive & Casual
        val privateC180 = PoliceAircraft.evaluateFlightSuspicion(
            owner = "SPLAN DAVID L, SPLAN JESSE J",
            registration = "N5351D",
            callsign = null,
            type = "C180",
            hex = "A6C321",
            label = "Unattributed Circling - Verify (N5351D · C180 · SPLAN DAVID L, SPLAN JESSE J)",
            agency = KokohoAgency.SUSPICIOUS,
            orbit = PoliceAircraft.OrbitEvaluation(pattern = PoliceAircraft.OrbitPattern.TENTATIVE_LOITER, orbitScore = 0.35),
            observerLat = obsLat,
            observerLon = obsLon,
            aircraftLat = 32.2550,
            aircraftLon = -110.9747,
            speedMps = 50.0,
            trackDeg = 90.0,
            observerRadiusM = radius1p5Mi,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE
        )
        assertTrue("Private Cessna 180 should receive negative identity weight, got ${privateC180.wIdentity}", privateC180.wIdentity < 0.0)
        assertFalse("Attentive must hide private non-sustained-orbit Cessna 180", privateC180.qualifiesForVisibility)

        // Paranoid surfaces distant ISR aircraft (8 km away flying tangential East) on map, without firing proximity alert until entering zone
        val paranoidDistantIsr = PoliceAircraft.evaluateFlightSuspicion(
            owner = "OBRERO LEASING LLC",
            registration = "N404XX",
            callsign = null,
            type = "PC12",
            hex = "A4B123",
            label = null,
            agency = KokohoAgency.SUSPICIOUS,
            orbit = PoliceAircraft.OrbitEvaluation(pattern = PoliceAircraft.OrbitPattern.TENTATIVE_LOITER, orbitScore = 0.35),
            observerLat = obsLat,
            observerLon = obsLon,
            aircraftLat = 32.2950,
            aircraftLon = -110.9747,
            speedMps = 60.0,
            trackDeg = 90.0,
            observerRadiusM = radius1p5Mi,
            cautionLevel = Prefs.FlightCautionLevel.PARANOID
        )
        assertTrue("Paranoid must surface distant suspicious ISR flight for visibility", paranoidDistantIsr.qualifiesForVisibility)
        assertFalse("Paranoid must still wait for observer-radius interaction to trigger loud alert", paranoidDistantIsr.qualifiesForAlert)

        // Negative user feedback (-1.0 Clearly Benign) suppresses visibility & alerts via w_feedback
        val downweighted = PoliceAircraft.evaluateFlightSuspicion(
            owner = "UNKNOWN",
            registration = "N999ZZ",
            callsign = null,
            type = "C206",
            hex = "A99999",
            label = null,
            agency = KokohoAgency.SUSPICIOUS,
            orbit = PoliceAircraft.evaluatePolylineOrbitKinematics(orbitNorth),
            observerLat = obsLat,
            observerLon = obsLon,
            aircraftLat = obsLat + 0.008,
            aircraftLon = obsLon,
            speedMps = 45.0,
            trackDeg = 180.0,
            observerRadiusM = radius1p5Mi,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
            feedbackWeight = -1.0
        )
        assertFalse("Clearly Benign (-1.0) user feedback must suppress unattributed circling alert", downweighted.qualifiesForAlert)
    }

    @Test
    fun compactFlightPuckLabelStripsVerboseVerifyOwnersAndStaleness() {
        val histC180 = RfMap.formatCompactAirbornePuckLabel(
            agency = KokohoAgency.SUSPICIOUS,
            rawLabel = "Unattributed Circling - Verify (N5351D · C180 · SPLAN DAVID L, SPLAN JESSE J) · 12h 40m ago",
            isDrone = false,
            isLive = false
        )
        assertEquals("N5351D · C180", histC180)

        val liveC180 = RfMap.formatCompactAirbornePuckLabel(
            agency = KokohoAgency.SUSPICIOUS,
            rawLabel = "Unattributed Circling - Verify (N5351D · C180 · SPLAN DAVID L, SPLAN JESSE J)",
            altitudeFt = 5500,
            isDrone = false,
            isLive = true
        )
        assertEquals("N5351D · C180 · 5,500 ft", liveC180)

        val liveCbp = RfMap.formatCompactAirbornePuckLabel(
            agency = KokohoAgency.DHS_CBP,
            rawLabel = "Confirmed CBP Helicopter (N123BP · AS350)",
            altitudeFt = 4200,
            isDrone = false,
            isLive = true
        )
        assertEquals("CBP · N123BP · 4,200 ft", liveCbp)
    }

    @Test
    fun thumbsSurveyBubbleStartsUnselectedAndPersistsFeedbackPlusAzdpsAndMilitaryGates() {
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        val bubble = KokohoJourneyUi.buildThumbsSurveyBubbleButton(activity, hasSavedFeedback = false) {}
        assertEquals("Single bubble button should hold [thumbUp, '/', thumbDown]", 3, bubble.childCount)

        KokohoSignatures.saveSuspicionFeedback(
            context,
            KokohoSignatures.SuspicionFeedbackRecord(
                targetKey = "kokoho:11111111-2222-3333-4444-555555555555",
                aircraftHex = "A6C321",
                weight = -0.5,
                reasonTags = listOf("Flight Training"),
                muteAlerts = true
            )
        )
        assertEquals(-0.5, KokohoSignatures.suspicionFeedbackWeight(context, "11111111-2222-3333-4444-555555555555"), 0.001)
        assertEquals(-0.5, KokohoSignatures.suspicionFeedbackWeight(context, null, aircraftHex = "A6C321"), 0.001)
        assertTrue(KokohoSignatures.isEntityFeedbackMuted(context, null, aircraftHex = "A6C321"))

        // AZDPS RF channels properly attributed
        val azdpsVhf = KokohoSignatures.matchFrequency(154_920_000L, includeRepeaters = true)
        val azdpsMetro = KokohoSignatures.matchFrequency(460_025_000L, nacHex = "293", includeRepeaters = true)
        assertEquals(KokohoAgency.AZDPS, azdpsVhf?.agencyEnum)
        assertEquals(KokohoAgency.AZDPS, azdpsMetro?.agencyEnum)

        // Military / PMC immediate cache eviction when Military toggle is disabled
        KokohoSignatures.setMapMilitaryEnabled(context, true)
        KokohoHubClient.ingestThreatObjectJson(
            """{"uuid":"mil-pmc-1","track_uuid":"mil-pmc-1","updated_at_ms":${System.currentTimeMillis()},"location":{"lat":32.18,"lon":-110.89,"uncertainty_radius_m":25.0,"propagation_class":"AIRBORNE"},"classification":{"master_group":"OTHER","category":"MILITARY","label":"ATAC Hawker Hunter Mk58","recurrence_summary":"PMC"}}"""
        )
        assertEquals(1, KokohoHubClient.activeObjects().count { it.uuid == "mil-pmc-1" })
        KokohoSignatures.setMapMilitaryEnabled(context, false)
        assertEquals("Disabling Military must immediately purge cached PMC/MILITARY objects", 0, KokohoHubClient.activeObjects().count { it.uuid == "mil-pmc-1" })
    }

    @Test
    fun droneSightingsMergeAcrossBleWifiLedgerAndHubTracksWithoutDuplicateMapPucks() {
        val nowMs = System.currentTimeMillis()
        val localUuidV7 = "01a21ecb-8037-7f08-bde9-8764a822b9e2"
        val hubUuidV5 = "5a135625-e569-5a35-af9d-67e53872ca66"

        val localBleDrone = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = localUuidV7,
            trackUuid = localUuidV7,
            agency = KokohoAgency.DRONE,
            label = "Tactical Drone",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.RED,
            overallConfidence = 94,
            classificationConfidence = 95,
            spatialConfidence = 96,
            estimatedDistanceM = 85,
            uncertaintyRadiusM = 20,
            bearingDeg = 235,
            closingVelocityMps = 8.0,
            recurrenceSummary = "Airborne at 359 ft AGL",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "REMOTE_ID_UAS",
                    facetKey = "uas:mac:8C:1E:D9:99:48:68",
                    detail = "DJI Matrice 4TD · ID 1581F8HGX254300A07H5",
                    weight = 0.92,
                    lastSeenMs = nowMs - 3_000L
                ),
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "REMOTE_ID_UAS",
                    facetKey = "uas:id:1581F8HGX254300A07H5",
                    detail = "FAA Remote ID · SN 1581F8HGX254300A07H5",
                    weight = 0.95,
                    lastSeenMs = nowMs - 3_000L
                ),
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "REMOTE_ID_OP",
                    facetKey = "uas:op:32.90576,-111.72314",
                    detail = "Pilot GPS",
                    weight = 0.80,
                    lastSeenMs = nowMs - 3_000L
                )
            ),
            updatedAtMs = nowMs - 3_000L,
            lat = 32.90500,
            lon = -111.72422,
            isApproximatedPosition = true,
            isPinpointed = true,
            isDrone = true,
            altitudeFtAgl = 359,
            operatorLat = 32.90576,
            operatorLon = -111.72314,
            hardwareIdentifier = "1581F8HGX254300A07H5",
            threatLevel = 4
        )

        val remoteHubDrone = localBleDrone.copy(
            uuid = hubUuidV5,
            trackUuid = "01a21ecb-8037-7182-9c34-2e273228dcba",
            label = "DJI Matrice 4TD",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "REMOTE_ID",
                    facetKey = "uas:mac:60:60:1F:99:48:68",
                    detail = "Wi-Fi Beacon Remote ID",
                    weight = 0.92,
                    lastSeenMs = nowMs - 1_000L
                ),
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "REMOTE_ID",
                    facetKey = "uas:mac:ID:1581F8HGX254300A07H5",
                    detail = "FAA Remote ID Serial",
                    weight = 0.95,
                    lastSeenMs = nowMs - 1_000L
                )
            ),
            updatedAtMs = nowMs - 1_000L
        )

        // 1. Canonical unification keys extract uas:id:1581F8HGX254300A07H5 from both uas:id:* and uas:mac:ID:*
        val keysLocal = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.canonicalUnificationKeys(localBleDrone)
        val keysRemote = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.canonicalUnificationKeys(remoteHubDrone)
        assertTrue(keysLocal.contains("uas:id:1581F8HGX254300A07H5"))
        assertTrue(keysRemote.contains("uas:id:1581F8HGX254300A07H5"))

        // 2. Reconciling local UUIDv7 + remote UUIDv5 produces 1 merged DJI Matrice 4TD drone
        val evaluated = linkedMapOf(localUuidV7 to localBleDrone)
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.reconcileRemoteAndLocalForTest(
            context = context,
            evaluated = evaluated,
            remoteThreats = mapOf(hubUuidV5 to remoteHubDrone),
            nowMs = nowMs
        )
        assertEquals("Local UUIDv7 and Hub UUIDv5 drone sightings must merge to 1 entity", 1, evaluated.size)
        val mergedDrone = evaluated.values.single()
        assertEquals("DJI Matrice 4TD", mergedDrone.label)

        // 3. KokohoEntityLedger deduplicates multi-UUID sightings of the same drone
        org.tucsoncommunity.kokoho.posture.KokohoEntityLedger.clearAll(context, synchronous = true)
        org.tucsoncommunity.kokoho.posture.KokohoEntityLedger.upsert(context, localBleDrone, nowMs)
        org.tucsoncommunity.kokoho.posture.KokohoEntityLedger.upsert(context, remoteHubDrone, nowMs)
        val ledgerDrones = org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
            .peekMemoryMirrorWithinWindow(context, nowMs, 3_600_000L)
            .filter { it.isDrone }
        assertEquals("Ledger must merge duplicate drone sightings sharing Remote ID serial", 1, ledgerDrones.size)
        assertEquals("DJI Matrice 4TD", ledgerDrones.single().label)

        // 4. RfMap never renders a second historical drone puck when Hub track uses UUIDv5 and live/ledger drone uses UUIDv7
        val act = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        val sourceData = mutableMapOf<String, String>()
        val addedSources = mutableSetOf<String>()
        val fakeEngine = object : org.tucsoncommunity.kokoho.ui.MapEngine {
            override val provider = org.tucsoncommunity.kokoho.ui.MapEngine.Provider.OPENFREEMAP
            override val view = android.view.View(act)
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
            override fun setData(source: String, geoJson: String) { sourceData[source] = geoJson }
            override fun addLayer(json: org.json.JSONObject) {}
            override fun setPaint(layer: String, name: String, value: String) {}
            override val camera = org.tucsoncommunity.kokoho.ui.MapEngine.Camera(32.9050, -111.7242, 15.0, 0.0, 0.0)
            override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
            override fun zoomTo(zoom: Double) {}
            override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
            override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
            override fun visibleBox() = org.tucsoncommunity.kokoho.ui.MapEngine.Box(32.95, -111.68, 32.85, -111.78)
            override fun toLatLon(x: Float, y: Float) = 32.9050 to -111.7242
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
        val hubDroneTrack = KokohoHubClient.RemoteFlightTrack(
            trackUuid = "01a21ecb-8037-7182-9c34-2e273228dcba",
            entityUuid = hubUuidV5,
            category = "DRONE",
            label = "DJI Matrice 4TD",
            startedAtMs = nowMs - 18_000L,
            endedAtMs = nowMs - 2_000L,
            simplifiedPolyline = listOf(
                listOf(32.90465, -111.72478, (nowMs - 18_000L).toDouble()),
                listOf(32.90500, -111.72422, (nowMs - 2_000L).toDouble())
            )
        )
        val rfMap = RfMap(act, fakeEngine)
        rfMap.loadStyle(dark = true) {}
        rfMap.seedCachedAirStateForTest(tracks = mapOf(hubUuidV5 to hubDroneTrack))
        val snap = org.tucsoncommunity.kokoho.posture.PostureSnapshot(
            color = org.tucsoncommunity.kokoho.posture.PostureColor.RED,
            headline = "Drone",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = mergedDrone,
            activeThreats = listOf(mergedDrone),
            monitorGroups = emptyList(),
            mapThreats = listOf(mergedDrone),
            enabledScopeText = "",
            evaluatedAtMs = nowMs
        )
        rfMap.drawLive(emptyList(), snap)
        val dronesGeoJson = org.json.JSONObject(sourceData["rf-drones"].orEmpty())
        assertEquals("Map must emit exactly 1 drone puck (never duplicating Hub track head)", 1, dronesGeoJson.getJSONArray("features").length())
        val opsGeoJson = org.json.JSONObject(sourceData["rf-drone-ops"].orEmpty())
        assertEquals("Map must emit exactly 1 Drone Pilot pin", 1, opsGeoJson.getJSONArray("features").length())
    }
}
