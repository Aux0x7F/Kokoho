package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import org.json.JSONObject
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView
import org.tucsoncommunity.kokoho.ui.KokohoCaptureView
import org.tucsoncommunity.kokoho.ui.KokohoReportWizard
import org.tucsoncommunity.kokoho.util.Prefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KokohoCapturePlateAndSmoothingTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoSignatures.invalidateSignatureMemoCaches()
        PriorityVault.destroyVaultKeyAndFiles(ctx)
        Prefs.setAlertsMuted(ctx, false)
        Prefs.setAlertsSnoozedUntil(ctx, 0L)
        KokohoLocale.setLocaleOverride(ctx, "en")
        CaptureCvAnalyzer.resetLiveTemporalTrackers()
    }

    @After
    fun tearDown() {
        PriorityVault.destroyVaultKeyAndFiles(ctx)
        Prefs.setAlertsMuted(ctx, false)
        Prefs.setAlertsSnoozedUntil(ctx, 0L)
        KokohoLocale.setLocaleOverride(ctx, "en")
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        org.tucsoncommunity.kokoho.service.DeviceRegistry.clear()
        org.tucsoncommunity.kokoho.service.DeviceRegistry.startSession(0L)
        KokohoDatabaseV2.closeAndResetForTest()
        CaptureCvAnalyzer.resetLiveTemporalTrackers()
    }

    private fun seedSyncedPlates(plates: List<KokohoHubClient.SyncedPlateRecord>) {
        val payload = PriorityVault.PlatesSyncResponseDto(
            mode = "SNAPSHOT",
            serverTimeMs = System.currentTimeMillis(),
            plates = plates
        )
        val ok = PriorityVault.sealTierForTest(ctx, PriorityVault.P1_PLATES_FILE, Gson().toJson(payload))
        assertTrue("Expected PriorityVault P1 plates test seal to succeed", ok)
        assertEquals(plates.size, KokohoHubClient.syncedPlates(ctx).size)
    }

    private fun collectViews(root: View, out: MutableList<View>) {
        out += root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectViews(root.getChildAt(i), out)
            }
        }
    }

    @Test
    fun liveBoxTemporalSmootherPreventsOneFrameFlickerEmaSmoothsAndCoastsTwoMissedFrames() {
        val smoother = CaptureCvPolicy.LiveBoxTemporalSmoother(
            alpha = 0.35f,
            minIou = 0.35f,
            minHitsToSurface = 2,
            immediateSurfaceConf = 0.72f,
            maxMissedFrames = 2,
            maxCoastMs = 900L
        )

        // 1. Single noisy low-confidence frame (0.48 < 0.72) must NOT surface, and must vanish on next empty frame.
        val noise = CaptureCvPolicy.LiveTrackInput(
            x1Norm = 0.10f, y1Norm = 0.20f, x2Norm = 0.40f, y2Norm = 0.60f,
            kind = "VEHICLE", label = "Vehicle", confidence = 0.48f, distanceM = 12.0
        )
        assertTrue("1-frame low-conf noise must not surface", smoother.update(listOf(noise), nowMs = 1_000L).isEmpty())
        assertTrue("Dropped 1-frame noise must never surface", smoother.update(emptyList(), nowMs = 1_325L).isEmpty())

        // 2. Two overlapping frames (conf 0.55 < 0.72) surface on frame 2 with EMA alpha = 0.35f on box and distance.
        val f1 = CaptureCvPolicy.LiveTrackInput(
            x1Norm = 0.20f, y1Norm = 0.20f, x2Norm = 0.60f, y2Norm = 0.70f,
            kind = "VEHICLE", label = "Vehicle", confidence = 0.55f, distanceM = 10.0
        )
        assertTrue("Frame 1 below 0.72 must wait for confirmation", smoother.update(listOf(f1), nowMs = 2_000L).isEmpty())

        val f2 = CaptureCvPolicy.LiveTrackInput(
            x1Norm = 0.24f, y1Norm = 0.22f, x2Norm = 0.64f, y2Norm = 0.72f,
            kind = "VEHICLE", label = "Vehicle · Ford Explorer", confidence = 0.58f, distanceM = 12.0
        )
        val out2 = smoother.update(listOf(f2), nowMs = 2_325L)
        assertEquals(1, out2.size)
        val t2 = out2.first()
        assertFalse(t2.isCoasting)
        // EMA: 0.35 * 0.24 + 0.65 * 0.20 = 0.214f; distance: 0.35 * 12 + 0.65 * 10 = 10.7m
        assertEquals(0.214f, t2.x1Norm, 0.001f)
        assertEquals(0.207f, t2.y1Norm, 0.001f)
        assertEquals(0.614f, t2.x2Norm, 0.001f)
        assertEquals(0.707f, t2.y2Norm, 0.001f)
        assertEquals(10.7, t2.distanceM!!, 0.01)
        assertEquals("Vehicle · Ford Explorer", t2.label)

        // 3. Coast-out hysteresis: hold for 2 missed frames (~650 ms), then drop cleanly on 3rd missed frame.
        val coast1 = smoother.update(emptyList(), nowMs = 2_650L)
        assertEquals("Should coast on 1st missed frame", 1, coast1.size)
        assertTrue(coast1.first().isCoasting)
        assertEquals(10.7, coast1.first().distanceM!!, 0.01)

        val coast2 = smoother.update(emptyList(), nowMs = 2_975L)
        assertEquals("Should coast on 2nd missed frame (~650 ms)", 1, coast2.size)
        assertTrue(coast2.first().isCoasting)

        val dropped = smoother.update(emptyList(), nowMs = 3_300L)
        assertTrue("Must drop cleanly after 2 missed frames", dropped.isEmpty())

        // 4. High-confidence (>= 0.72f) single-frame detection surfaces immediately without waiting a frame.
        val highConf = CaptureCvPolicy.LiveTrackInput(
            x1Norm = 0.30f, y1Norm = 0.30f, x2Norm = 0.70f, y2Norm = 0.80f,
            kind = "VEHICLE", label = "Vehicle", confidence = 0.82f, distanceM = 8.5
        )
        val outHigh = smoother.update(listOf(highConf), nowMs = 4_000L)
        assertEquals(1, outHigh.size)
        assertFalse(outHigh.first().isCoasting)
        assertEquals(8.5, outHigh.first().distanceM!!, 0.01)

        smoother.reset()
        assertTrue(smoother.update(emptyList(), nowMs = 4_100L).isEmpty())
    }

    @Test
    fun reconcilePlateWithDbHandlesConsistentZoomedPlateOnlyVehicleConflictAndNoMatch() {
        assertEquals("G42881K", CaptureCvPolicy.normalizePlateKey(" g42-881 k "))

        val dbExplorer = KokohoHubClient.SyncedPlateRecord(
            plateId = "pl-412",
            plateNumber = "G42-881K",
            stateCode = "US",
            agencyCode = "DHS_ICE",
            suspectedAgency = "DHS / ICE",
            color = "White",
            bodyType = "SUV",
            make = "Ford",
            model = "Explorer",
            details = "Unmarked ERO unit Veh #412 tinted rear glass"
        )
        val dbList = listOf(dbExplorer)

        // 1. MATCH_CONSISTENT: zoomed-in plate-only shot (blank make/model, low MMR conf, plate color noise)
        val zoomedRes = CaptureCvPolicy.reconcilePlateWithDb(
            observedPlate = "G42881K",
            syncedPlates = dbList,
            observedMake = "",
            observedModel = "",
            observedColor = "Black",
            observedMmrConfidence = 0.12f,
            observedMakeConfidence = 0.15f
        )
        assertEquals(CaptureCvPolicy.PlateDbReconcileStatus.MATCH_CONSISTENT, zoomedRes.status)
        assertFalse(zoomedRes.plateSwapWarning)
        assertEquals("DHS_ICE", zoomedRes.resolvedAgencyCode)
        assertEquals("DHS / ICE", zoomedRes.resolvedAgencyLabel)
        assertEquals("412", zoomedRes.resolvedVehicleNumber)
        assertEquals("US", zoomedRes.resolvedPlateState)
        assertEquals("Ford", zoomedRes.resolvedMake)
        assertEquals("Explorer", zoomedRes.resolvedModel)
        assertEquals("White", zoomedRes.resolvedColor)

        // 2. MATCH_CONSISTENT: matching observed vehicle agrees with DB
        val matchingRes = CaptureCvPolicy.reconcilePlateWithDb(
            observedPlate = "G42-881K",
            syncedPlates = dbList,
            observedMake = "Ford",
            observedModel = "Explorer",
            observedColor = "White",
            observedMmrConfidence = 0.91f,
            observedMakeConfidence = 0.94f
        )
        assertEquals(CaptureCvPolicy.PlateDbReconcileStatus.MATCH_CONSISTENT, matchingRes.status)
        assertFalse(matchingRes.plateSwapWarning)
        assertEquals("DHS_ICE", matchingRes.resolvedAgencyCode)
        assertEquals("412", matchingRes.resolvedVehicleNumber)
        assertEquals("Ford", matchingRes.resolvedMake)
        assertEquals("Explorer", matchingRes.resolvedModel)
        assertEquals("White", matchingRes.resolvedColor)

        // 3. MATCH_VEHICLE_CONFLICT: White Explorer in DB vs Black Tahoe observed -> keeps Black Tahoe + warning
        val conflictRes = CaptureCvPolicy.reconcilePlateWithDb(
            observedPlate = "G42881K",
            syncedPlates = dbList,
            observedMake = "Chevrolet",
            observedModel = "Tahoe",
            observedColor = "Black",
            observedMmrConfidence = 0.89f,
            observedMakeConfidence = 0.93f
        )
        assertEquals(CaptureCvPolicy.PlateDbReconcileStatus.MATCH_VEHICLE_CONFLICT, conflictRes.status)
        assertTrue("Plate swap warning must be raised on vehicle conflict", conflictRes.plateSwapWarning)
        assertEquals("Chevrolet", conflictRes.resolvedMake)
        assertEquals("Tahoe", conflictRes.resolvedModel)
        assertEquals("Black", conflictRes.resolvedColor)
        assertEquals("White Ford Explorer", conflictRes.dbVehicleSummary)
        assertEquals("Black Chevrolet Tahoe", conflictRes.observedVehicleSummary)
        assertTrue(conflictRes.conflictReasons.isNotEmpty())
        assertEquals("pl-412", conflictRes.matchedRecord?.plateId)

        // 4. NO_MATCH: unknown plate preserves observed CV fields cleanly
        val noMatchRes = CaptureCvPolicy.reconcilePlateWithDb(
            observedPlate = "ZZZ9999",
            syncedPlates = dbList,
            observedMake = "Toyota",
            observedModel = "Camry",
            observedColor = "Blue",
            observedMmrConfidence = 0.84f
        )
        assertEquals(CaptureCvPolicy.PlateDbReconcileStatus.NO_MATCH, noMatchRes.status)
        assertFalse(noMatchRes.plateSwapWarning)
        assertEquals("Toyota", noMatchRes.resolvedMake)
        assertEquals("Camry", noMatchRes.resolvedModel)
        assertEquals("Blue", noMatchRes.resolvedColor)
    }

    @Test
    fun liveCapturePlateMatchPillShowsAgencyColorAutoHidesAndDedupesBeepWithin60Seconds() {
        val icePlate = KokohoHubClient.SyncedPlateRecord(
            plateId = "pl-ice-1",
            plateNumber = "G42-881K",
            stateCode = "US",
            agencyCode = "DHS_ICE",
            suspectedAgency = "DHS / ICE",
            color = "White",
            make = "Ford",
            model = "Explorer",
            details = "Veh #412"
        )
        val cbpPlate = KokohoHubClient.SyncedPlateRecord(
            plateId = "pl-cbp-2",
            plateNumber = "G61-209A",
            stateCode = "US",
            agencyCode = "DHS_CBP",
            suspectedAgency = "DHS / CBP",
            color = "White",
            make = "Chevrolet",
            model = "Tahoe",
            details = "Border patrol unmarked"
        )
        seedSyncedPlates(listOf(icePlate, cbpPlate))

        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        val captureView = KokohoCaptureView(activity, onRequestCameraPermission = {})
        try {
            // Initially hidden
            assertEquals(View.GONE, captureView.plateMatchPill.visibility)

            // 1. Non-matching live plate keeps pill GONE and fires zero beeps
            captureView.onLiveBoxesUpdated(
                boxes = listOf(
                    CaptureHudOverlayView.LiveBox(0.3f, 0.5f, 0.5f, 0.6f, "PLATE", "ABC1234", 5.0)
                ),
                nowMs = 10_000L
            )
            assertEquals(View.GONE, captureView.plateMatchPill.visibility)
            assertEquals(0, captureView.plateMatchBeepCountForTest)

            // 2. Matching live plate shows agency-colored pill and fires beep once
            val matchedBox = CaptureHudOverlayView.LiveBox(0.3f, 0.5f, 0.5f, 0.6f, "PLATE", "G42881K", 4.5)
            captureView.onLiveBoxesUpdated(listOf(matchedBox), nowMs = 11_000L)
            assertEquals(View.VISIBLE, captureView.plateMatchPill.visibility)
            assertEquals("DHS / ICE · G42-881K · Veh #412", captureView.plateMatchPill.text.toString())
            assertEquals(KokohoAgency.DHS_ICE.mapColorArgb, captureView.lastPlateMatchAgencyColorForTest)
            assertEquals(1, captureView.plateMatchBeepCountForTest)
            assertEquals("G42881K", captureView.lastBeepedPlateKeyForTest)

            // 3. Repeated frames within 60s MUST NOT spam beep
            captureView.onLiveBoxesUpdated(listOf(matchedBox), nowMs = 12_500L)
            captureView.onLiveBoxesUpdated(listOf(matchedBox), nowMs = 45_000L)
            assertEquals(View.VISIBLE, captureView.plateMatchPill.visibility)
            assertEquals("Beep must be deduped for 60s per plate", 1, captureView.plateMatchBeepCountForTest)

            // 4. Missing for <= 4s stays visible; missing for > 4s auto-hides pill
            captureView.onLiveBoxesUpdated(emptyList(), nowMs = 48_000L)
            assertEquals(View.VISIBLE, captureView.plateMatchPill.visibility)
            captureView.onLiveBoxesUpdated(emptyList(), nowMs = 49_500L)
            assertEquals("Plate match pill must auto-hide after > 4s absent", View.GONE, captureView.plateMatchPill.visibility)

            // 5. Re-appearing after >= 60s fires beep again
            captureView.onLiveBoxesUpdated(listOf(matchedBox), nowMs = 72_000L)
            assertEquals(View.VISIBLE, captureView.plateMatchPill.visibility)
            assertEquals(2, captureView.plateMatchBeepCountForTest)

            // 6. When alerts are silenced, pill still shows in CBP agency color (no veh #) and beep does NOT fire
            Prefs.setAlertsMuted(activity, true)
            val cbpBox = CaptureHudOverlayView.LiveBox(0.3f, 0.5f, 0.5f, 0.6f, "PLATE", "G61209A", 6.0)
            captureView.onLiveBoxesUpdated(listOf(cbpBox), nowMs = 73_000L)
            assertEquals(View.VISIBLE, captureView.plateMatchPill.visibility)
            assertEquals("DHS / CBP · G61-209A", captureView.plateMatchPill.text.toString())
            assertEquals(KokohoAgency.DHS_CBP.mapColorArgb, captureView.lastPlateMatchAgencyColorForTest)
            assertEquals("Silenced alerts must suppress plate match beep", 2, captureView.plateMatchBeepCountForTest)
        } finally {
            captureView.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun compressDetailThumbnailJpegPreservesAspectRatioUnder640PxAndUnder60Kb() {
        fun makeTestPhoto(w: Int, h: Int): Bitmap {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint().apply {
                shader = LinearGradient(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    intArrayOf(Color.rgb(30, 60, 120), Color.rgb(220, 210, 195), Color.rgb(45, 55, 65)),
                    null,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
            return bmp
        }

        val landscape = makeTestPhoto(1600, 1200)
        val portrait = makeTestPhoto(1200, 1600)
        try {
            val landBytes = CaptureCvAnalyzer.compressDetailThumbnailJpeg(landscape, maxDim = 640, quality = 72)
            assertTrue("Landscape thumbnail must be non-empty", landBytes.isNotEmpty())
            assertTrue("Landscape thumbnail must be < 60 KB (was ${landBytes.size})", landBytes.size < 60_000)
            val landDec = BitmapFactory.decodeByteArray(landBytes, 0, landBytes.size)
            assertNotNull(landDec)
            assertEquals(640, landDec.width)
            assertEquals(480, landDec.height)
            assertEquals(1600.0 / 1200.0, landDec.width.toDouble() / landDec.height.toDouble(), 0.01)
            landDec.recycle()

            val portBytes = CaptureCvAnalyzer.compressDetailThumbnailJpeg(portrait, maxDim = 640, quality = 72)
            assertTrue("Portrait thumbnail must be non-empty", portBytes.isNotEmpty())
            assertTrue("Portrait thumbnail must be < 60 KB (was ${portBytes.size})", portBytes.size < 60_000)
            val portDec = BitmapFactory.decodeByteArray(portBytes, 0, portBytes.size)
            assertNotNull(portDec)
            assertEquals(480, portDec.width)
            assertEquals(640, portDec.height)
            assertEquals(1200.0 / 1600.0, portDec.width.toDouble() / portDec.height.toDouble(), 0.01)
            portDec.recycle()

            // Verify ingestCapturedJpegBytes stores both 1600px jpegDataUrl and 640px thumbDataUrl on CapturedShot
            val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
            val activity = controller.get()
            val captureView = KokohoCaptureView(activity, onRequestCameraPermission = {})
            try {
                val rawOut = ByteArrayOutputStream()
                landscape.compress(Bitmap.CompressFormat.JPEG, 90, rawOut)
                val latch = CountDownLatch(1)
                captureView.ingestCapturedJpegBytes(rawOut.toByteArray()) {
                    latch.countDown()
                }
                val deadline = System.currentTimeMillis() + 5_000L
                while (latch.count > 0 && System.currentTimeMillis() < deadline) {
                    shadowOf(android.os.Looper.getMainLooper()).idle()
                    Thread.sleep(25)
                }
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals(1, captureView.capturedShots.size)
                val shot = captureView.capturedShots.first()
                assertTrue(shot.jpegDataUrl.startsWith("data:image/jpeg;base64,"))
                assertTrue(shot.thumbDataUrl.startsWith("data:image/jpeg;base64,"))
                assertTrue(
                    "640px thumbDataUrl should be smaller than 1600px jpegDataUrl",
                    shot.thumbDataUrl.length < shot.jpegDataUrl.length
                )
            } finally {
                captureView.destroy()
                controller.pause().stop().destroy()
            }
        } finally {
            landscape.recycle()
            portrait.recycle()
        }
    }

    @Test
    fun reportWizardReconcilesConsistentAndConflictingPlatesSupports6PhotosAndShowsEpistemicNote() {
        val dbExplorer = KokohoHubClient.SyncedPlateRecord(
            plateId = "pl-412",
            plateNumber = "G42-881K",
            stateCode = "US",
            agencyCode = "DHS_ICE",
            suspectedAgency = "DHS / ICE",
            color = "White",
            bodyType = "SUV",
            make = "Ford",
            model = "Explorer",
            details = "Unmarked Veh #412"
        )
        seedSyncedPlates(listOf(dbExplorer))

        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        val dummyThumb = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val dummyFile = File(activity.cacheDir, "wiz_plate_test.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val sampleJpegDataUrl = run {
            val baos = ByteArrayOutputStream()
            dummyThumb.compress(Bitmap.CompressFormat.JPEG, 80, baos)
            "data:image/jpeg;base64," + android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP)
        }

        try {
            assertEquals(6, KokohoReportWizard.MAX_PHOTOS)

            // 1. MATCH_CONSISTENT with zoomed plate-only CV + 6 shots -> reverse-populates ICE, Veh #412, Ford Explorer, White, 6 photos + thumbs
            val captureView = KokohoCaptureView(activity, onRequestCameraPermission = {})
            for (i in 1..6) {
                captureView.addProcessedShotForTest(
                    KokohoCaptureView.CapturedShot(
                        shotId = "shot-$i",
                        capturedAtMs = 1_700_000_000_000L + i * 1_000L,
                        photoFile = dummyFile,
                        jpegDataUrl = "$sampleJpegDataUrl#p$i",
                        thumbnail = dummyThumb,
                        lat = 32.2226,
                        lon = -110.9747,
                        accuracyM = 5f,
                        azimuthDeg = 10f,
                        pitchDeg = 0f,
                        hfovDeg = 55f,
                        losMatch = null,
                        cvResult = if (i == 1) {
                            CaptureCvAnalyzer.CaptureCvResult(
                                plateText = "G42881K",
                                plateConfidence = 0.94f,
                                mmrConfidence = 0.12f,
                                usedOnnxPack = true
                            )
                        } else {
                            CaptureCvAnalyzer.CaptureCvResult(usedOnnxPack = true)
                        },
                        thumbDataUrl = sampleJpegDataUrl
                    )
                )
            }
            val consistentDialog = captureView.openReportWizardWithCaptures()!!
            val consistentViews = ArrayList<View>()
            collectViews(consistentDialog.window!!.decorView, consistentViews)

            val matchBanner = consistentViews.firstOrNull { it.tag == "plate_db_banner" } as? TextView
            assertNotNull("Plate DB match banner must exist", matchBanner)
            assertEquals(View.VISIBLE, matchBanner!!.visibility)
            assertTrue(
                "Expected Plate DB match banner text, got: ${matchBanner.text}",
                matchBanner.text.toString().contains("Plate DB match: DHS / ICE · Veh #412")
            )

            val helperTv = consistentViews.firstOrNull { it.tag == "submit_status_helper" } as? TextView
            assertNotNull("Epistemic transparency helper note must exist", helperTv)
            assertEquals(
                "Submitted reports start as Suspected until reviewer approval.",
                helperTv!!.text.toString()
            )

            val submitBtn = consistentViews.filterIsInstance<Button>()
                .first { it.text.toString().contains("Submit Report", ignoreCase = true) }
            submitBtn.performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()

            val reportsAfterConsistent = KokohoSignatures.getAllWitnessReports(activity)
            assertEquals(1, reportsAfterConsistent.size)
            val savedConsistent = reportsAfterConsistent.first()
            assertEquals("DHS_ICE", savedConsistent.agencyCode)
            assertEquals("412", savedConsistent.vehicleNumber)
            assertEquals("Ford", savedConsistent.vehicleMake)
            assertEquals("Explorer", savedConsistent.vehicleModel)
            assertEquals("White", savedConsistent.vehicleColor)
            assertEquals(6, savedConsistent.photoDataUrls?.size)
            val snapConsistent = JSONObject(savedConsistent.packetSnapshotJson!!)
            assertEquals(6, snapConsistent.getJSONArray("photo_thumb_urls").length())
            assertEquals(
                "MATCH_CONSISTENT",
                snapConsistent.getJSONObject("plate_db_reconciliation").getString("status")
            )
            captureView.destroy()

            // 2. MATCH_VEHICLE_CONFLICT: White Explorer in DB vs Black Tahoe observed -> warning banner, keeps Black Tahoe + audit metadata
            val conflictDialog = KokohoReportWizard.open(
                activity = activity,
                mode = KokohoReportWizard.Mode.NEW_SIGHTING,
                droppedLat = 32.2226,
                droppedLon = -110.9747,
                initialCaptureCv = CaptureCvAnalyzer.CaptureCvResult(
                    plateText = "G42881K",
                    plateConfidence = 0.95f,
                    vehicleMake = "Chevrolet",
                    vehicleModel = "Tahoe",
                    dominantColor = "Black",
                    mmrConfidence = 0.90f,
                    makeConfidence = 0.94f
                ),
                onSubmitted = {}
            )
            val conflictViews = ArrayList<View>()
            collectViews(conflictDialog.window!!.decorView, conflictViews)

            val warnBanner = conflictViews.firstOrNull { it.tag == "plate_db_banner" } as? TextView
            assertNotNull(warnBanner)
            assertEquals(View.VISIBLE, warnBanner!!.visibility)
            assertTrue(
                "Expected Plate-Swap Warning banner, got: ${warnBanner.text}",
                warnBanner.text.toString().contains("Plate matches DB (White Ford Explorer), but camera observed Black Chevrolet Tahoe. Keeping observed details.")
            )

            val conflictSubmit = conflictViews.filterIsInstance<Button>()
                .first { it.text.toString().contains("Submit Report", ignoreCase = true) }
            conflictSubmit.performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()

            val savedConflict = KokohoSignatures.getAllWitnessReports(activity)
                .maxByOrNull { it.updatedAtMs }!!
            assertEquals("Chevrolet", savedConflict.vehicleMake)
            assertEquals("Tahoe", savedConflict.vehicleModel)
            assertEquals("Black", savedConflict.vehicleColor)
            assertTrue(
                "Conflict notes must preserve prior-plate audit context",
                savedConflict.notes.contains("[Plate-DB Swap Audit]") &&
                    savedConflict.notes.contains("White Ford Explorer")
            )
            val snapConflict = JSONObject(savedConflict.packetSnapshotJson!!)
            val recObj = snapConflict.getJSONObject("plate_db_reconciliation")
            assertEquals("MATCH_VEHICLE_CONFLICT", recObj.getString("status"))
            assertTrue(recObj.getBoolean("plate_swap_warning"))
            assertEquals("White Ford Explorer", recObj.getString("db_vehicle_summary"))
            assertEquals("Black Chevrolet Tahoe", recObj.getString("observed_vehicle_summary"))

            // 3. Live typing a matching plate in an empty wizard reverse-populates Veh #412 and shows match banner
            val typedDialog = KokohoReportWizard.open(
                activity = activity,
                mode = KokohoReportWizard.Mode.NEW_SIGHTING,
                droppedLat = 32.2226,
                droppedLon = -110.9747,
                onSubmitted = {}
            )
            val typedViews = ArrayList<View>()
            collectViews(typedDialog.window!!.decorView, typedViews)
            val plateEdit = typedViews.filterIsInstance<EditText>()
                .first { it.hint?.toString()?.contains("License Plate", ignoreCase = true) == true }
            val vehNumEdit = typedViews.filterIsInstance<EditText>()
                .first { it.hint?.toString()?.contains("Fleet / Unit", ignoreCase = true) == true }
            val typedBanner = typedViews.firstOrNull { it.tag == "plate_db_banner" } as TextView
            assertEquals(View.GONE, typedBanner.visibility)

            plateEdit.setText("G42-881K")
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, typedBanner.visibility)
            assertTrue(typedBanner.text.toString().contains("Plate DB match: DHS / ICE · Veh #412"))
            assertEquals("412", vehNumEdit.text.toString())
            typedDialog.dismiss()
        } finally {
            dummyThumb.recycle()
            controller.pause().stop().destroy()
        }
    }
}
