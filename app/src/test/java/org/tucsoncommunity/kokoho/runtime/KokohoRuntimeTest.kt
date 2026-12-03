package org.tucsoncommunity.kokoho.runtime

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.MainActivity
import org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.posture.CautionPolicy
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.EvidenceBadge
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoAlertDriver
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.posture.PostureSnapshot
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.DeviceDetailActivity
import org.tucsoncommunity.kokoho.ui.StatusWidget
import org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoRuntimeTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoLocale.setLocaleOverride(ctx, "en")
        KokohoSignatures.ensureLoaded(ctx)
        KokohoRuntime.resetForTest()
        SensorHealthSupervisor.resetForTest()
        UsbSensorSupervisor.resetForTest()
        UsbSensorSupervisor.suppressAudioForTest = true
        StatusWidget.resetThrottleForTest()
        KokohoAlertDriver.resetForTest()
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearLocalState()
        ScanForegroundService.isRunning = false
    }

    @After
    fun tearDown() {
        ScanForegroundService.isRunning = false
        KokohoRuntime.resetForTest()
        KokohoHubClient.clearCachedObjects()
        SensorHealthSupervisor.resetForTest()
        UsbSensorSupervisor.resetForTest()
        StatusWidget.resetThrottleForTest()
        KokohoAlertDriver.resetForTest()
        KokohoLocale.setLocaleOverride(ctx, "")
    }

    private fun sampleThreat(
        uuid: String,
        agency: KokohoAgency = KokohoAgency.DHS_ICE,
        label: String = "ICE Vehicle",
        posture: PostureColor = PostureColor.ORANGE,
        distM: Int = 420,
        threatLevel: Int = CautionPolicy.THREAT_HIGH,
        updatedAtMs: Long = 1_700_000_000_000L,
        evidence: List<EvidenceBadge> = listOf(
            EvidenceBadge(
                kind = "WIFI_FLEET_ROUTER",
                facetKey = "hw:mac:00:30:44:AA:BB:CC",
                detail = "Cradlepoint router (SSID: CBP-UNIT-12)",
                weight = 0.9,
                lastSeenMs = updatedAtMs
            )
        )
    ): EvaluatedThreat = EvaluatedThreat(
        uuid = uuid,
        trackUuid = uuid,
        agency = agency,
        label = label,
        posture = posture,
        overallConfidence = 88,
        classificationConfidence = 88,
        spatialConfidence = 84,
        estimatedDistanceM = distM,
        uncertaintyRadiusM = 50,
        bearingDeg = null,
        closingVelocityMps = null,
        recurrenceSummary = label,
        evidenceSources = evidence,
        updatedAtMs = updatedAtMs,
        lat = 32.2226,
        lon = -110.9747,
        hardwareIdentifier = "00:30:44:AA:BB:CC",
        threatLevel = threatLevel
    )

    private fun snapshotOf(
        color: PostureColor,
        threats: List<EvaluatedThreat>,
        evaluatedAtMs: Long = 1_700_000_000_000L
    ): PostureSnapshot = PostureSnapshot(
        color = color,
        headline = if (threats.isEmpty()) "No threats detected" else threats.first().agency.friendlyLabel,
        subheadline = "",
        distanceAndBearingText = "",
        bottomConfidenceText = "",
        primaryThreat = threats.firstOrNull(),
        activeThreats = threats,
        monitorGroups = emptyList(),
        mapThreats = threats,
        enabledScopeText = "All",
        evaluatedAtMs = evaluatedAtMs
    )

    @Test
    fun publishingPosturePropagatesImmediatelyToPostureAndEntitiesSubscribers() = runBlocking {
        val observedPostures = ArrayList<PostureSnapshot>()
        val observedEntities = ArrayList<List<EvaluatedThreat>>()

        val pJob = launch(Dispatchers.Unconfined) {
            KokohoRuntime.postureFlow.collect { observedPostures += it }
        }
        val eJob = launch(Dispatchers.Unconfined) {
            KokohoRuntime.entitiesFlow.collect { observedEntities += it }
        }

        val threat = sampleThreat(
            uuid = "11111111-2222-3333-4444-555555555555",
            agency = KokohoAgency.DHS_CBP,
            label = "CBP Mobile Router",
            posture = PostureColor.ORANGE,
            distM = 310
        )
        val snap = snapshotOf(PostureColor.ORANGE, listOf(threat), evaluatedAtMs = 1_700_000_010_000L)

        KokohoRuntime.publishPosture(snap, ctx, dispatchAlerts = false)

        pJob.cancel()
        eJob.cancel()

        assertEquals(PostureColor.ORANGE, KokohoRuntime.postureFlow.value.color)
        assertEquals("CBP", KokohoRuntime.postureFlow.value.headline)
        assertEquals(1, KokohoRuntime.entitiesFlow.value.size)
        assertEquals(threat.uuid, KokohoRuntime.entitiesFlow.value.first().uuid)
        assertTrue(
            "Subscriber must receive published posture immediately without polling",
            observedPostures.any { it.color == PostureColor.ORANGE && it.primaryThreat?.uuid == threat.uuid }
        )
        assertTrue(
            "Subscriber must receive evaluated entity list immediately without polling",
            observedEntities.any { it.size == 1 && it.first().uuid == threat.uuid }
        )
    }

    @Test
    fun duplicateIdenticalPostureUpdatesAreDeduplicatedForStatusWidget() = runBlocking {
        ScanForegroundService.isRunning = true
        KokohoRuntime.setScanningRunning(true, ctx)
        KokohoRuntime.bindCollectorsForTest(ctx, Dispatchers.Unconfined)
        StatusWidget.resetThrottleForTest()

        val emittedWidgetStates = ArrayList<WidgetRenderState>()
        val wJob = launch(Dispatchers.Unconfined) {
            KokohoRuntime.widgetStateFlow().collect { emittedWidgetStates += it }
        }

        val threat = sampleThreat(
            uuid = "22222222-3333-4444-5555-666666666666",
            agency = KokohoAgency.DHS_ICE,
            label = "ICE Vehicle",
            posture = PostureColor.ORANGE,
            distM = 500
        )
        val snap1 = snapshotOf(PostureColor.ORANGE, listOf(threat), evaluatedAtMs = 1_700_000_100_000L)
        val snap2SameContentLaterTimestamp = snapshotOf(
            PostureColor.ORANGE,
            listOf(threat.copy(updatedAtMs = 1_700_000_105_000L)),
            evaluatedAtMs = 1_700_000_105_000L
        )
        val snap3EscalatedRed = snapshotOf(
            PostureColor.RED,
            listOf(threat.copy(posture = PostureColor.RED, estimatedDistanceM = 90, threatLevel = CautionPolicy.THREAT_VERY_HIGH)),
            evaluatedAtMs = 1_700_000_110_000L
        )

        val beforeCount = StatusWidget.renderCountForTest
        val beforeFlowEmissions = emittedWidgetStates.size

        KokohoRuntime.publishPosture(snap1, ctx, dispatchAlerts = false)
        assertEquals("First distinct posture must render widget once", beforeCount + 1, StatusWidget.renderCountForTest)
        assertEquals("First distinct posture must emit one widgetStateFlow update", beforeFlowEmissions + 1, emittedWidgetStates.size)

        // Publish duplicate identical posture with newer timestamp -> must NOT redraw widget!
        KokohoRuntime.publishPosture(snap2SameContentLaterTimestamp, ctx, dispatchAlerts = false)
        assertEquals(
            "Duplicate identical posture must cause ZERO spurious widget redraws",
            beforeCount + 1,
            StatusWidget.renderCountForTest
        )
        assertEquals(
            "widgetStateFlow distinctUntilChanged must suppress identical posture state",
            beforeFlowEmissions + 1,
            emittedWidgetStates.size
        )

        // Publish genuinely escalated RED posture -> must redraw widget immediately!
        KokohoRuntime.publishPosture(snap3EscalatedRed, ctx, dispatchAlerts = false)
        assertEquals("Changed posture must trigger widget redraw", beforeCount + 2, StatusWidget.renderCountForTest)
        assertEquals(StatusWidget.CardTone.RED, StatusWidget.lastPresentationForTest?.tone)

        wJob.cancel()
    }

    @Test
    fun liveSsePanicAlertEmitsPanicsFlowStateEventAndTriggersAlertDriverImmediately() = runBlocking {
        val receivedEvents = ArrayList<KokohoRuntimeEvent>()
        val eventJob = launch(Dispatchers.Unconfined) {
            KokohoRuntime.eventsFlow.collect { receivedEvents += it }
        }

        val now = System.currentTimeMillis()
        val sseJson = """
            {
              "panic_id": "panic-sse-reactive-1",
              "lat": 32.2226,
              "lon": -110.9747,
              "hex_id": "8948a2b1",
              "flags": ["panic", "urgent"],
              "status": "ACTIVE",
              "all_clear_count": 0,
              "all_clear_required": 3,
              "upgraded_summary": "Confirmed ICE unit at corner",
              "created_at_ms": $now,
              "updated_at_ms": $now,
              "expires_at_ms": ${now + 3_600_000L}
            }
        """.trimIndent()

        val handled = KokohoHubClient.handleSseFrame(
            context = ctx,
            eventName = "panic_alert",
            data = sseJson,
            eventId = 42L
        )
        eventJob.cancel()

        assertTrue("SSE panic_alert frame must be parsed and handled", handled)
        assertEquals(1, KokohoRuntime.panicsFlow.value.size)
        val livePanic = KokohoRuntime.panicsFlow.value.first()
        assertEquals("panic-sse-reactive-1", livePanic.panicId)
        assertEquals("ACTIVE", livePanic.status)
        assertEquals("Confirmed ICE unit at corner", livePanic.upgradedSummary)

        val panicEvents = receivedEvents.filterIsInstance<KokohoRuntimeEvent.PanicAlertReceived>()
        assertEquals("Must emit PanicAlertReceived immediately on eventsFlow", 1, panicEvents.size)
        assertEquals("panic-sse-reactive-1", panicEvents.first().panic.panicId)

        assertTrue(
            "KokohoAlertDriver must receive pushed panic alert immediately without UI poll",
            KokohoAlertDriver.recordedPanicsForTest.any { it.panicId == "panic-sse-reactive-1" }
        )
    }

    @Test
    fun sensorHealthSupervisorChangesPropagateImmediatelyToSensorHealthFlow() = runBlocking {
        KokohoRuntime.ensureInitialized(ctx)
        val observed = ArrayList<SensorHealthSupervisor.HealthSnapshot>()
        val job = launch(Dispatchers.Unconfined) {
            KokohoRuntime.sensorHealthFlow.collect { observed += it }
        }

        val events = ArrayList<KokohoRuntimeEvent>()
        val evJob = launch(Dispatchers.Unconfined) {
            KokohoRuntime.eventsFlow.collect { events += it }
        }

        SensorHealthSupervisor.onWifiScanRequestResult(started = false, consecutiveRefusals = 2, nowMs = 1_700_000_200_000L)
        assertTrue(
            "Wi-Fi throttle state must propagate immediately to sensorHealthFlow",
            KokohoRuntime.sensorHealthFlow.value.isWifiThrottled
        )
        assertTrue(
            "Subscribers must observe Wi-Fi throttle snapshot immediately",
            observed.any { it.isWifiThrottled }
        )

        SensorHealthSupervisor.onUsbWifiConnected("/dev/bus/usb/001/002", "RTL8814AU", nowMs = 1_700_000_205_000L)
        assertTrue(
            "USB Wi-Fi connected state must propagate immediately",
            KokohoRuntime.sensorHealthFlow.value.statusOf(SensorHealthSupervisor.SensorKind.USB_WIFI).active
        )

        SensorHealthSupervisor.onUsbWifiDisconnected(
            context = null,
            deviceName = "/dev/bus/usb/001/002",
            reason = "usb_unplugged",
            unexpectedDrop = true,
            nowMs = 1_700_000_210_000L,
            explicitUsbExclusiveMacs = emptySet()
        )
        assertTrue(
            "USB Wi-Fi dropped health must propagate immediately",
            KokohoRuntime.sensorHealthFlow.value.statusOf(SensorHealthSupervisor.SensorKind.USB_WIFI).health is SensorHealthSupervisor.SensorHealth.Dropped
        )
        assertTrue(
            "USB disconnect must emit UsbDisconnected event on eventsFlow",
            events.any { it is KokohoRuntimeEvent.UsbDisconnected && it.unexpectedDrop && it.reason == "usb_unplugged" }
        )

        job.cancel()
        evJob.cancel()
    }

    @Test
    fun resetForTestCancelsChildJobsAndResetsAllFlowsHermetically() = runBlocking {
        KokohoRuntime.bindCollectorsForTest(ctx, Dispatchers.Unconfined)

        // Launch a long-lived child job on KokohoRuntime.scope to prove resetForTest cancels it.
        val childJob = KokohoRuntime.scope.launch {
            awaitCancellation()
        }
        assertTrue("Child job should be active before resetForTest", childJob.isActive)

        val threat = sampleThreat("33333333-4444-5555-6666-777777777777")
        KokohoRuntime.publishPosture(snapshotOf(PostureColor.RED, listOf(threat)), ctx, dispatchAlerts = false)
        KokohoRuntime.publishHubFlights(
            listOf(
                KokohoHubClient.RemoteFlightTrack(
                    trackUuid = "trk-1",
                    entityUuid = "air-1",
                    category = "DHS_AMO",
                    label = "N123BP"
                )
            ),
            ctx
        )
        KokohoRuntime.publishPanicUpdate(
            KokohoHubClient.RemotePanicAlert(
                panicId = "panic-reset-test",
                lat = 32.22,
                lon = -110.97,
                status = "ACTIVE",
                expiresAtMs = System.currentTimeMillis() + 60_000L
            ),
            ctx
        )
        assertFalse(KokohoRuntime.entitiesFlow.value.isEmpty())
        assertFalse(KokohoRuntime.flightsFlow.value.isEmpty())
        assertFalse(KokohoRuntime.panicsFlow.value.isEmpty())

        // Reset runtime cleanly
        KokohoRuntime.resetForTest()

        assertTrue("resetForTest must cancel child jobs cleanly", childJob.isCancelled)
        assertEquals(KokohoRuntime.EMPTY_POSTURE_SNAPSHOT, KokohoRuntime.postureFlow.value)
        assertTrue(KokohoRuntime.entitiesFlow.value.isEmpty())
        assertTrue(KokohoRuntime.flightsFlow.value.isEmpty())
        assertTrue(KokohoRuntime.panicsFlow.value.isEmpty())
        assertEquals(ShareState(), KokohoRuntime.shareStateFlow.value)

        // Scope must remain usable for subsequent hermetic tests.
        val postResetJob = KokohoRuntime.scope.launch { }
        postResetJob.join()
        assertTrue(postResetJob.isCompleted)
    }

    @Test
    fun mainActivityHasNoOneSecondPosturePollingLoopAndCollectsRuntimeFlows() {
        val mainActivityFile = listOf(
            File("src/main/java/org/tucsoncommunity/kokoho/MainActivity.kt"),
            File("app/src/main/java/org/tucsoncommunity/kokoho/MainActivity.kt")
        ).firstOrNull { it.exists() }
        assertNotNull("MainActivity.kt must be locatable for architectural guard test", mainActivityFile)

        val src = mainActivityFile!!.readText()
        assertFalse(
            "MainActivity must NOT define a 1s REFRESH_MS polling constant",
            src.contains("REFRESH_MS = 1_000L")
        )
        val observeStart = src.indexOf("private fun observeDevices()")
        assertTrue("MainActivity must define observeDevices()", observeStart >= 0)
        val observeEnd = src.indexOf("private var asyncRenderJob", startIndex = observeStart)
        assertTrue("observeDevices() block bounds must be resolvable", observeEnd > observeStart)
        val observeBody = src.substring(observeStart, observeEnd)

        assertFalse(
            "observeDevices() must NOT use a Handler.postDelayed polling loop",
            observeBody.contains("Handler(") || observeBody.contains("postDelayed(")
        )
        val whileIdx = observeBody.indexOf("while (true)")
        if (whileIdx >= 0) {
            val whileTail = observeBody.substring(whileIdx)
            assertFalse(
                "Relative-age tick loop must NEVER poll KokohoPostureEngine or DB",
                whileTail.contains("requestEvaluationAsync") || whileTail.contains(".evaluate(")
            )
            assertTrue(
                "Relative-age tick loop must use lightweight >=15s cadence",
                whileTail.contains("RELATIVE_AGE_TICK_MS")
            )
        }
        assertTrue(
            "MainActivity must collect all KokohoRuntime flows inside repeatOnLifecycle(Lifecycle.State.STARTED)",
            observeBody.contains("repeatOnLifecycle(Lifecycle.State.STARTED)") &&
                observeBody.contains("KokohoRuntime.postureFlow.collect") &&
                observeBody.contains("KokohoRuntime.entitiesFlow.collect") &&
                observeBody.contains("KokohoRuntime.flightsFlow.collect") &&
                observeBody.contains("KokohoRuntime.panicsFlow.collect") &&
                observeBody.contains("KokohoRuntime.sensorHealthFlow.collect") &&
                observeBody.contains("KokohoRuntime.shareStateFlow.collect")
        )
        assertFalse(
            "MainActivity must contain zero em-dashes",
            src.contains('\u2014')
        )
        assertFalse(
            "MainActivity must contain zero en-dashes",
            src.contains('\u2013')
        )
    }

    @Test
    fun deviceDetailActivityUpdatesLiveFromEntitiesFlowWithoutReopening() {
        val uuid = "44444444-5555-6666-7777-888888888888"
        val initialThreat = sampleThreat(
            uuid = uuid,
            agency = KokohoAgency.DHS_CBP,
            label = "CBP Mobile Router",
            posture = PostureColor.ORANGE,
            updatedAtMs = 1_700_000_500_000L
        )
        KokohoRuntime.publishPosture(snapshotOf(PostureColor.ORANGE, listOf(initialThreat)), ctx, dispatchAlerts = false)

        val intent = Intent(ctx, DeviceDetailActivity::class.java).putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$uuid")
        val ctrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, intent).setup()
        val act = ctrl.get()
        try {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val titleBefore = act.classificationText.text?.toString().orEmpty()
            assertTrue("Initial detail title should show CBP (got: '$titleBefore')", titleBefore.contains("CBP", ignoreCase = true))

            // Push an updated entity (e.g. upgraded to DHS_ICE + new SSID/evidence) while detail screen stays open.
            val upgradedThreat = initialThreat.copy(
                agency = KokohoAgency.DHS_ICE,
                label = "ICE Tahoe Unit 7",
                posture = PostureColor.RED,
                updatedAtMs = 1_700_000_505_000L,
                evidenceSources = initialThreat.evidenceSources + EvidenceBadge(
                    kind = "COMPANION_BODY_CAM",
                    facetKey = "hw:kit:bwc:AA:BB:CC:DD:EE:FF",
                    detail = "Axon Body 4",
                    weight = 0.95,
                    lastSeenMs = 1_700_000_505_000L
                )
            )
            KokohoRuntime.publishPosture(snapshotOf(PostureColor.RED, listOf(upgradedThreat)), ctx, dispatchAlerts = false)
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

            val titleAfter = act.classificationText.text?.toString().orEmpty()
            assertTrue(
                "Open DeviceDetailActivity must live-update title from KokohoRuntime.entitiesFlow without reopening (got: $titleAfter)",
                titleAfter.contains("ICE", ignoreCase = true)
            )
        } finally {
            ctrl.pause().stop().destroy()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun flightsFlowCombinesHubAndLocalAdsbTracks() {
        KokohoRuntime.publishHubFlights(
            listOf(
                KokohoHubClient.RemoteFlightTrack(
                    trackUuid = "hub-1",
                    entityUuid = "entity-hub-1",
                    category = "DHS_AMO",
                    label = "N702BP"
                )
            ),
            ctx
        )
        val localPlane = PoliceAircraft.Plane(
            hex = "a12345",
            callsign = "OMAHA1",
            registration = "N100BP",
            type = "AS50",
            owner = "CBP Air",
            lat = 32.25,
            lon = -110.95,
            altitudeFt = 4200,
            speedKt = 85.0,
            trackDeg = 180.0,
            military = false
        )
        KokohoRuntime.publishLocalAircraft(listOf(PoliceAircraft.Seen(localPlane, null)), nowMs = 1_700_000_600_000L)

        val combined = KokohoRuntime.flightsFlow.value
        assertEquals("flightsFlow should contain both Hub and local ADS-B flights", 2, combined.size)
        assertTrue(combined.any { it.label == "N702BP" })
        assertTrue(combined.any { it.label == "N100BP" })
    }
}
