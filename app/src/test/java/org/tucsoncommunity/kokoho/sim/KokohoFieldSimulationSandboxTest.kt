package org.tucsoncommunity.kokoho.sim

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoGraphBridge
import org.tucsoncommunity.kokoho.posture.KokohoGraphIngestAdapter
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoOntologyCatalog
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.KokohoWitnessStore
import org.tucsoncommunity.kokoho.posture.WitnessReportRecord
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.sdr.TpmsLog
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.KokohoReportCatalog
import org.tucsoncommunity.kokoho.util.Prefs

/**
 * End-to-end Kokoho Field Simulation Sandbox & 2026-12-03 Regression Proof Suite.
 *
 * Enforces Precision-Recall, Blind-Window, SDR Probability-of-Intercept, BLE Random-Static,
 * Multi-Hour Witness Alert Expiry, Affiliation Autofill, and 3-State Aircraft Mode invariants
 * under realistic Android/RF hardware constraints.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoFieldSimulationSandboxTest {

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        PassByWifiScanScheduler.reset()
        KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        DeviceRegistry.clear()
        DeviceRegistry.startSession(0L)
        RadioLog.clear()
        TpmsLog.clear()
        ScanForegroundService.setLastFixForTest(null)
        KokohoSignatures.ensureLoaded(ctx)
    }

    @After
    fun tearDown() {
        PassByWifiScanScheduler.reset()
        org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.reset()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        DeviceRegistry.clear()
        DeviceRegistry.startSession(0L)
        RadioLog.clear()
        TpmsLog.clear()
        ScanForegroundService.setLastFixForTest(null)
    }

    @Test
    fun urbanDriveWifiThrottleSimulationEliminates60To95sBlindWindowsAndPreservesCueBursts() {
        // Mirrors the 2026-12-03 Speedway Blvd drive: 3 cruisers encountered with BLE/SDR cues + steady cruising.
        val encounters = listOf(
            FieldSimulationSandbox.PassingCruiserEncounter("PCSD_Speedway_CountryClub", peakEncounterAtMs = 169_000L, emitsBleCueAtMs = 165_000L),
            FieldSimulationSandbox.PassingCruiserEncounter("TPD_Speedway_TucsonBlvd", peakEncounterAtMs = 251_000L, emitsBleCueAtMs = 247_000L),
            FieldSimulationSandbox.PassingCruiserEncounter("SCSC_Speedway_Campbell", peakEncounterAtMs = 389_000L, emitsBleCueAtMs = 385_000L),
            FieldSimulationSandbox.PassingCruiserEncounter("Patrol_4", peakEncounterAtMs = 510_000L, emitsBleCueAtMs = 506_000L)
        )
        val scorecard = FieldSimulationSandbox.simulateUrbanWifiDrive(
            durationMs = 10 * 60_000L,
            encounters = encounters
        )

        println("SANDBOX WIFI SCORECARD: $scorecard")
        assertEquals("Scheduler must NEVER trigger Android OS scan refusals", 0, scorecard.totalOsRefusals)
        assertTrue(
            "Max Wi-Fi blind gap during continuous urban driving must stay <= 48s (was 63-95s before fix), got ${scorecard.maxBlindGapMs}ms",
            scorecard.maxBlindGapMs <= 48_000L
        )
        assertTrue(
            "Reserved cue burst token must fire on vehicle cues, got ${scorecard.cueBurstsFired}",
            scorecard.cueBurstsFired >= 3
        )
        assertTrue(
            "Vehicle pass-by recall with BLE/SDR cue bursts must be >= 75%, got ${scorecard.recallPct}%",
            scorecard.recallPct >= 75.0
        )
    }

    @Test
    fun sdrTacticalOnlyBandsEliminateCommercialSpamBoostPoiAndRunIntermittent1090MHzOnline() {
        val scorecard = FieldSimulationSandbox.simulateSdrTacticalSweepAndOverheadHeli()
        println("SANDBOX SDR SCORECARD: $scorecard")

        assertEquals("Zero pure-commercial UHF chunks may be swept", 0, scorecard.commercialUhfChunks)
        assertEquals("Zero pure-commercial VHF chunks may be swept", 0, scorecard.commercialVhfChunks)
        assertTrue(
            "Tactical-only sweep chunk count must be <= 32 (down from 46), got ${scorecard.totalChunks}",
            scorecard.totalChunks <= 32
        )
        assertTrue(
            "2.5s PCWIN burst Probability-of-Intercept must be >= 90%, got ${scorecard.pcwinBurstPoiPct}%",
            scorecard.pcwinBurstPoiPct >= 90.0
        )
        assertTrue(
            "Intermittent 1090 MHz ADS-B must run >= 2 slices/min even when Hub SSE is online, got ${scorecard.onlineAdsbSlicesPerMin}",
            scorecard.onlineAdsbSlicesPerMin >= 2
        )
        assertTrue(
            "All-Aircraft map mode must schedule >= 4 slices/min on 1090 MHz, got ${scorecard.allAirAdsbSlicesPerMin}",
            scorecard.allAirAdsbSlicesPerMin >= 4
        )
        assertTrue(
            "799-815 MHz uplink revisit SLA (<= 2500 ms) must still hold with intermittent 1090 MHz, got ${scorecard.maxUplinkRevisitGapMs}ms",
            scorecard.maxUplinkRevisitGapMs <= 2_500L
        )
    }

    @Test
    fun motorolaRandomStaticBleRadioIsPreservedAsPortableRadioInGraphIngest() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val nowMs = 1_796_328_800_000L
        // Genuine Motorola public-OUI BLE radio (B8:E2:8C, bit 1 = 0, not random-static) MUST enter graph ingest as PORTABLE_RADIO,
        // while random-static / locally-administered BLE MACs (D4:11:22:33:44:55, 02:E2:8C:11:22:33) MUST be skipped for Hub parity.
        val publicMotoAdvert = Advert(
            mac = "B8:E2:8C:45:8F:2A",
            source = Advert.Source.BLE,
            rssi = -72,
            name = "APX8000",
            serviceUuids = listOf(Advert.uuid16(0xFD8E)),
            manufacturerData = mapOf(0x04EC to byteArrayOf(0x01, 0x02, 0x03, 0x04)),
            timestamp = nowMs
        )
        val randomMotoAdvert = Advert(
            mac = "D4:11:22:33:44:55",
            source = Advert.Source.BLE,
            rssi = -72,
            name = "APX8000",
            serviceUuids = listOf(Advert.uuid16(0xFD8E)),
            manufacturerData = mapOf(0x04EC to byteArrayOf(0x01, 0x02, 0x03, 0x04)),
            timestamp = nowMs
        )
        val geo = DeviceRegistry.GeoSample(nowMs, 32.23615, -110.93550)
        DeviceRegistry.report(
            publicMotoAdvert,
            emptyList(),
            DeviceIntel.Identity("Motorola Solutions radio", emptyList()),
            "Motorola Solutions",
            null,
            geo,
            nowMs,
            here = geo
        )
        DeviceRegistry.report(
            randomMotoAdvert,
            emptyList(),
            DeviceIntel.Identity("Motorola Solutions radio", emptyList()),
            "Motorola Solutions",
            null,
            geo,
            nowMs,
            here = geo
        )
        val snaps = DeviceRegistry.snapshot(nowMs)
        val byGroup = snaps.groupBy { KokohoSignatures.routerRadioGroupKey(KokohoSignatures.normalizeMac(it.mac)) }
        val byNormMac = snaps.associateBy { KokohoSignatures.normalizeMac(it.mac) }
        val obsBatch = ArrayList<KokohoGraphBridge.Observation>()
        KokohoGraphIngestAdapter.collectWifiBleGraphObservations(
            context = ctx,
            nowMs = nowMs,
            userLoc = Location("gps").apply { latitude = 32.23615; longitude = -110.93550; time = nowMs },
            observerSpeedMps = 15.0,
            localDevices = snaps,
            snapshotsByGroup = byGroup,
            snapshotsByNormMac = byNormMac,
            preindexedTacticalKits = emptyList(),
            explicitDhsRfScene = false,
            defaultLocalLeAgency = KokohoAgency.CITY_POLICE,
            facilityFallbacksByGroupKey = HashMap(),
            obsBatch = obsBatch
        )
        val publicRadioObs = obsBatch.firstOrNull { it.emitterKey.contains("B8:E2:8C:45:8F:2A", ignoreCase = true) }
        assertTrue("Expected genuine Motorola public-OUI BLE advert to enter graph ingest", publicRadioObs != null)
        assertEquals(
            "Genuine Motorola public-OUI BLE radio must retain PORTABLE_RADIO emitterKind",
            KokohoGraphBridge.EmitterKind.PORTABLE_RADIO,
            publicRadioObs!!.emitterKind
        )
        val randomRadioObs = obsBatch.firstOrNull { it.emitterKey.contains("D4:11:22:33:44:55", ignoreCase = true) }
        assertEquals(
            "Random-static BLE MAC D4:11:22:33:44:55 must NOT ingest locally as a ghost radio",
            null,
            randomRadioObs
        )
    }

    @Test
    fun manualWitnessSightingExpiresOffMonitorAt60MinutesWhileRemainingOn3HourMap() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapTimeWindow(ctx, KokohoSignatures.MapTimeWindow.HOURS_3)
        Prefs.setAircraftAlertMilesFloat(ctx, 1.5f)

        val sightingTs = 1_796_328_769_000L // 13:12:49 MST
        val sightingId = "a5710513-51a6-5efa-8b2c-0df27efdccf6"
        KokohoWitnessStore.saveWitnessReport(
            context = ctx,
            report = WitnessReportRecord(
                targetKey = sightingId,
                entityUuid = sightingId,
                agencyCode = "COUNTY_SHERIFF",
                department = "PCSD",
                reportKind = "SIGHTING",
                subjectKind = "VEHICLE",
                notes = "Marked PCSD cruiser",
                lat = 32.23610,
                lon = -110.92614,
                updatedAtMs = sightingTs
            ),
            syncRemote = false
        )

        // Observer returns home 287 m away at +45m -> STILL active on Monitor AND Map
        val homeLoc45 = Location("gps").apply {
            latitude = 32.23350
            longitude = -110.92600
            time = sightingTs + 45 * 60_000L
        }
        ScanForegroundService.setLastFixForTest(homeLoc45)
        val snap45 = KokohoPostureEngine.evaluate(ctx, sightingTs + 45 * 60_000L)
        assertTrue(
            "Manual sighting at +45m (within 60m TTL & 287m away) must be on Monitor",
            snap45.activeThreats.any { it.uuid == sightingId }
        )

        // Observer at home 287 m away at +1h 45m -> MUST BE GONE from Monitor/Notification, STILL on 3H Map!
        val t105 = sightingTs + 105 * 60_000L
        val homeLoc105 = Location("gps").apply {
            latitude = 32.23350
            longitude = -110.92600
            time = t105
        }
        ScanForegroundService.setLastFixForTest(homeLoc105)
        val snap105 = KokohoPostureEngine.evaluate(ctx, t105)
        assertFalse(
            "Manual sighting at +1h45m must expire off Monitor & Notification (60m TTL)",
            snap105.activeThreats.any { it.uuid == sightingId }
        )
        assertTrue(
            "Manual sighting at +1h45m must remain visible on the 3H Map",
            snap105.mapThreats.any { it.uuid == sightingId }
        )
    }

    @Test
    fun affiliationAutofillMatchesSpelledOutAgenciesSurroundingCountiesAnd3StateAircraftModeCycles() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cat = KokohoReportCatalog.load(ctx)
        val localKids = cat.affiliationHierarchy["Local LE"].orEmpty()

        // Surrounding AZ counties & municipal PDs exist in Local LE
        assertTrue("Santa Cruz Sheriff" in localKids)
        assertTrue("Cochise Sheriff" in localKids)
        assertTrue("Pinal Sheriff" in localKids)
        assertTrue("Oro Valley PD" in localKids)
        assertTrue("Marana PD" in localKids)

        // Spelled-out queries match canonical pills
        assertTrue(KokohoReportCatalog.matchesAffiliationQuery("TPD", "Tucson Police Department"))
        assertTrue(KokohoReportCatalog.matchesAffiliationQuery("PCSD", "Pima County Sheriff"))
        assertTrue(KokohoReportCatalog.matchesAffiliationQuery("Santa Cruz Sheriff", "Santa cruz county sherrif"))
        assertTrue(KokohoReportCatalog.matchesAffiliationQuery("CBP", "Border Patrol"))
        assertTrue(KokohoReportCatalog.matchesAffiliationQuery("ICE", "Immigration and Customs Enforcement"))
        assertTrue(KokohoReportCatalog.matchesAffiliationQuery("AZDPS", "Arizona Department of Public Safety"))

        // Agency resolution maps Santa Cruz Sheriff cleanly to COUNTY_SHERIFF (never UNKNOWN)
        assertEquals("COUNTY_SHERIFF", KokohoReportCatalog.resolveAgencyCode(listOf("Local LE", "Santa Cruz Sheriff")))
        assertEquals("COUNTY_SHERIFF", KokohoReportCatalog.resolveAgencyCode(listOf("Local LE", "Cochise Sheriff")))
        assertEquals("CITY_POLICE", KokohoReportCatalog.resolveAgencyCode(listOf("Local LE", "Oro Valley PD")))

        // 3-state map aircraft mode cycles OFF -> MATCHES -> ALL -> OFF cleanly
        KokohoSignatures.setMapAircraftMode(ctx, KokohoOntologyCatalog.MapAircraftMode.OFF)
        assertFalse(KokohoSignatures.isMapAircraftVisible(ctx))
        assertFalse(KokohoSignatures.isMapAllAircraftEnabled(ctx))

        assertEquals(KokohoOntologyCatalog.MapAircraftMode.MATCHES, KokohoSignatures.cycleMapAircraftMode(ctx))
        assertTrue(KokohoSignatures.isMapAircraftVisible(ctx))
        assertFalse(KokohoSignatures.isMapAllAircraftEnabled(ctx))

        assertEquals(KokohoOntologyCatalog.MapAircraftMode.ALL, KokohoSignatures.cycleMapAircraftMode(ctx))
        assertTrue(KokohoSignatures.isMapAircraftVisible(ctx))
        assertTrue(KokohoSignatures.isMapAllAircraftEnabled(ctx))

        assertEquals(KokohoOntologyCatalog.MapAircraftMode.OFF, KokohoSignatures.cycleMapAircraftMode(ctx))
        assertFalse(KokohoSignatures.isMapAircraftVisible(ctx))
    }

    @Test
    fun noisyFusedGpsWithMissingSpeedAndDropoutsKeepsSmoothedDrivingSpeedAndStablePacing() {
        org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.reset()
        PassByWifiScanScheduler.reset()
        val os = FieldSimulationSandbox.AndroidWifiOsQuota()
        val t0 = 1_796_329_000_000L

        // Drive east along Speedway Blvd at ~15 m/s (~34 mph) with 60% of FUSED_PROVIDER fixes missing hasSpeed(),
        // a brief single-fix 0.0 m/s dropout, and a coarse 180m cell-tower teleport glitch.
        val metersPerDegLon = 94_000.0
        var lon = -110.9500
        var minDrivingEffectiveSpeed = Double.MAX_VALUE
        var glitchSpeedBurst = false

        for (sec in 0..180 step 3) {
            val now = t0 + sec * 1_000L
            lon += (15.0 * 3.0) / metersPerDegLon
            val loc = Location("fused").apply {
                latitude = 32.2361
                longitude = lon
                accuracy = 8.0f
                time = now
                // 60% of fixes omit speed (hasSpeed() == false), 1 fix glitches to 0.0
                if (sec == 60) {
                    speed = 0.0f
                } else if (sec % 15 == 0) {
                    speed = 15.0f
                }
            }
            // Inject a coarse 180m cell-tower teleport at sec == 90
            val feedLoc = if (sec == 90) {
                Location("network").apply {
                    latitude = 32.2410
                    longitude = lon + 0.008
                    accuracy = 180.0f
                    time = now
                }
            } else {
                loc
            }

            org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.onLocation(feedLoc, now)
            val eff = org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.effectiveSpeedMps(now)
            if (sec >= 9) {
                minDrivingEffectiveSpeed = minOf(minDrivingEffectiveSpeed, eff)
            }
            if (sec == 90 && eff > 35.0) {
                glitchSpeedBurst = true
            }
            PassByWifiScanScheduler.onSpeedSample(eff, now) { os.startScan(now) }
            if (sec % 10 == 0) {
                PassByWifiScanScheduler.tryRoutinePoll(now, eff) { os.startScan(now) }
            }
        }

        assertFalse("Coarse 180m cell-tower teleport must NOT spike effectiveSpeedMps", glitchSpeedBurst)
        assertTrue(
            "Smoothed effectiveSpeedMps must stay >= 6.0 m/s despite 60% missing hasSpeed() and single 0.0 glitch, got $minDrivingEffectiveSpeed",
            minDrivingEffectiveSpeed >= 6.0
        )
        assertEquals("Zero Android OS Wi-Fi scan refusals under noisy FUSED_PROVIDER GPS", 0, os.totalRefused)
        assertTrue("Continuous driving under noisy GPS must still execute >= 4 scans in 3 minutes, got ${os.totalAccepted}", os.totalAccepted >= 4)
    }

    @Test
    fun phoenixOneMonth500TracksMainThreadBudgetAndMemoryGate() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        org.tucsoncommunity.kokoho.posture.MapTrackProjector.clearCache()
        KokohoSignatures.setMapTimeWindow(ctx, KokohoSignatures.MapTimeWindow.MONTH_1)
        KokohoSignatures.setMapDetectionsEnabled(ctx, true)
        KokohoSignatures.setMapConfirmedEnabled(ctx, true)
        KokohoSignatures.setMapUnconfirmedEnabled(ctx, true)
        KokohoSignatures.setMapAircraftMode(ctx, KokohoOntologyCatalog.MapAircraftMode.MATCHES)
        KokohoSignatures.setMapMilitaryEnabled(ctx, true)
        KokohoSignatures.setEnabledAircraftAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())

        val nowMs = 1_796_345_000_000L
        val trackCount = 500
        val ptsPerTrack = 200 // 100,000 raw vertices simulating 1 month of Phoenix LE/DHS flights
        val tracks = ArrayList<KokohoHubClient.RemoteFlightTrack>(trackCount)
        for (i in 0 until trackCount) {
            val endMs = nowMs - (i.toLong() * 45 * 60_000L) // spread across ~15.6 days inside 1MO
            val startMs = endMs - (ptsPerTrack * 5_000L)
            val baseLat = 33.4484 + ((i % 25) - 12) * 0.015
            val baseLon = -112.0740 + ((i / 25) - 10) * 0.015
            val poly = ArrayList<List<Double>>(ptsPerTrack)
            for (p in 0 until ptsPerTrack) {
                val angle = p * 0.12
                val lat = baseLat + kotlin.math.sin(angle) * 0.01
                val lon = baseLon + kotlin.math.cos(angle) * 0.01 + p * 0.0002
                poly += listOf(lat, lon, (startMs + p * 5_000L).toDouble())
            }
            tracks += KokohoHubClient.RemoteFlightTrack(
                trackUuid = "phx-trk-$i",
                entityUuid = "phx-ent-$i",
                category = if (i % 2 == 0) "CITY_POLICE" else "COUNTY_SHERIFF",
                label = "Phoenix Air Unit N${100 + i}PD",
                startedAtMs = startMs,
                endedAtMs = endMs,
                avgVelocityMps = 45.0,
                simplifiedPolyline = poly,
                threatLevel = 4
            )
        }

        val emptySnap = KokohoPostureEngine.evaluate(ctx, nowMs)

        // 1. Cold background projection (100,000 raw vertices -> decimated + global vertex ceiling)
        val tCold0 = System.nanoTime()
        val coldProj = org.tucsoncommunity.kokoho.posture.MapTrackProjector.projectTracks(
            context = ctx,
            snap = emptySnap,
            cachedTracks = tracks,
            nowMs = nowMs
        )
        val coldMs = (System.nanoTime() - tCold0) / 1_000_000L

        // 2. Warm LRU projection (proves >512 tracks no longer thrash/clear the cache every frame)
        val tWarm0 = System.nanoTime()
        val warmProj = org.tucsoncommunity.kokoho.posture.MapTrackProjector.projectTracks(
            context = ctx,
            snap = emptySnap,
            cachedTracks = tracks,
            nowMs = nowMs
        )
        val warmMs = (System.nanoTime() - tWarm0) / 1_000_000L

        // 3. Simulated main-thread GeoJSON feature emission budget
        val tMain0 = System.nanoTime()
        val features = ArrayList<org.json.JSONObject>(warmProj.tracks.size)
        for (pt in warmProj.tracks) {
            features += org.tucsoncommunity.kokoho.ui.GeoJson.feature(
                org.tucsoncommunity.kokoho.ui.GeoJson.line(pt.renderedPoints),
                "hex" to pt.effectiveEntityUuid,
                "color" to pt.agency.mapColorHex,
                "opacity" to 0.58
            )
        }
        val payload = org.tucsoncommunity.kokoho.ui.GeoJson.collection(features)
        val mainMs = (System.nanoTime() - tMain0) / 1_000_000L

        println(
            "SANDBOX PHOENIX 1MO SCORECARD: rawTracks=$trackCount rawVerts=${trackCount * ptsPerTrack} " +
                "renderedTracks=${warmProj.tracks.size} renderedVerts=${warmProj.totalOutputVertices} " +
                "coldMs=$coldMs warmMs=$warmMs mainApplyMs=$mainMs geoJsonBytes=${payload.length}"
        )

        assertTrue("1MO Phoenix projection must render >= 450 of 500 tracks, got ${warmProj.tracks.size}", warmProj.tracks.size >= 450)
        assertTrue(
            "Global rendered vertex budget must stay <= ${org.tucsoncommunity.kokoho.posture.MapTrackProjector.MAX_TOTAL_VERTICES_PER_FRAME}, got ${warmProj.totalOutputVertices}",
            warmProj.totalOutputVertices <= org.tucsoncommunity.kokoho.posture.MapTrackProjector.MAX_TOTAL_VERTICES_PER_FRAME
        )
        assertTrue(
            "Serialized 1MO Phoenix GeoJSON must stay < 3 MB (preventing 1.2 GB RSS ANR), got ${payload.length} bytes",
            payload.length < 3 * 1024 * 1024
        )
        assertTrue(
            "Warm LRU projection must stay fast (< 500 ms on Robolectric), got ${warmMs}ms (cold=${coldMs}ms)",
            warmMs < 500L
        )
        assertTrue(
            "Main-thread GeoJSON emit for 500 decimated tracks must stay well below ANR (< 350 ms on JVM), got ${mainMs}ms",
            mainMs < 350L
        )

        // 4. Orbit Roundness Guardrail: an 8-loop circular helicopter orbit must NEVER collapse into squares/triangles!
        val orbitCenterLat = 32.1950
        val orbitCenterLon = -110.9450
        val orbitRadiusDeg = 0.012
        val rawOrbit = (0 until 240).map { idx ->
            val theta = (idx.toDouble() / 30.0) * 2.0 * kotlin.math.PI // 8 full loops, 30 pts/loop
            (orbitCenterLat + kotlin.math.sin(theta) * orbitRadiusDeg) to
                (orbitCenterLon + kotlin.math.cos(theta) * orbitRadiusDeg)
        }
        val shortOrbit = org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(rawOrbit, denseMode = false)
        val denseOrbit = org.tucsoncommunity.kokoho.posture.MapTrackProjector.prepareDisplayPolyline(rawOrbit, denseMode = true)
        assertTrue(
            "24h 8-loop orbit must keep >= 120 vertices (round circles, never 3-4pt triangles/squares), got ${shortOrbit.size}",
            shortOrbit.size >= 120
        )
        assertTrue(
            "1MO 8-loop orbit must keep >= 80 vertices (>=10 pts/loop), got ${denseOrbit.size}",
            denseOrbit.size >= 80
        )
        // Check midpoint sagitta between consecutive vertices stays circular (min midpoint radius >= 0.90 * R; a square is 0.707)
        var minMidRatio = 1.0
        for (k in 0 until shortOrbit.size - 1) {
            val midLat = (shortOrbit[k].first + shortOrbit[k + 1].first) * 0.5
            val midLon = (shortOrbit[k].second + shortOrbit[k + 1].second) * 0.5
            val r = kotlin.math.hypot(midLat - orbitCenterLat, midLon - orbitCenterLon) / orbitRadiusDeg
            minMidRatio = minOf(minMidRatio, r)
        }
        assertTrue(
            "24h orbit segments must stay circular (midpoint radius ratio >= 0.90, square would be 0.707), got $minMidRatio",
            minMidRatio >= 0.90
        )
    }
}
