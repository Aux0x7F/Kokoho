package org.tucsoncommunity.kokoho.posture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.ExifInterface
import android.view.View
import androidx.appcompat.app.AppCompatActivity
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.databinding.ActivityMainBinding
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoCaptureAndChannelSurfaceTest {

    @Before
    fun setUp() {
        KokohoDatabaseV2.closeAndResetForTest()
    }

    @After
    fun tearDown() {
        KokohoDatabaseV2.closeAndResetForTest()
    }

    @Test
    fun captureLosMatcherPrefillsGroundVehicleAndAirborneAircraftByBearingAndPitch() {
        val obsLat = 32.23626
        val obsLon = -110.90231

        val northUnit = EvaluatedThreat(
            uuid = "f9cae6a5-0000-0000-0000-000000000020",
            trackUuid = "f9cae6a5-0000-0000-0000-000000000020",
            agency = KokohoAgency.DHS_HSI,
            label = "DHS Unit 20",
            posture = PostureColor.ORANGE,
            overallConfidence = 88,
            classificationConfidence = 90,
            spatialConfidence = 85,
            estimatedDistanceM = 25,
            uncertaintyRadiusM = 15,
            bearingDeg = 0,
            closingVelocityMps = null,
            recurrenceSummary = "Seen 3x",
            evidenceSources = emptyList(),
            updatedAtMs = System.currentTimeMillis(),
            lat = 32.23648,
            lon = -110.90231,
            isApproximatedPosition = true
        )
        val southUnit = northUnit.copy(
            uuid = "00000000-0000-0000-0000-000000000099",
            label = "Behind Observer",
            lat = 32.23550,
            lon = -110.90231
        )
        val airborne = KokohoHubClient.AmbientAircraftRecord(
            hex = "A54C91",
            tail = "N441CB",
            callsign = "OMAHA12",
            icaoType = "AS50",
            make = "Airbus",
            model = "H125",
            owner = "U.S. Customs and Border Protection",
            lat = 32.24400,
            lon = -110.90231,
            altFt = 1400.0,
            isHelicopter = true
        )

        val groundCands = CaptureLosMatcher.scoreCandidates(
            observerLat = obsLat,
            observerLon = obsLon,
            azimuthDeg = 2f,
            pitchDeg = 0f,
            hfovDeg = 62f,
            threats = listOf(southUnit, northUnit),
            ambientAircraft = listOf(airborne)
        )
        assertEquals(1, groundCands.size)
        assertEquals(northUnit.uuid, groundCands.first().entityUuid)
        assertFalse(groundCands.first().isAirborne)

        val airCands = CaptureLosMatcher.scoreCandidates(
            observerLat = obsLat,
            observerLon = obsLon,
            azimuthDeg = 1f,
            pitchDeg = 26f,
            hfovDeg = 62f,
            threats = listOf(northUnit),
            ambientAircraft = listOf(airborne)
        )
        val topAir = airCands.firstOrNull { it.isAirborne }
        assertNotNull("Expected airborne LOS match when pitched up", topAir)
        assertEquals("N441CB", topAir!!.aircraftTail)
        assertEquals("OMAHA12", topAir.aircraftCallsign)
        assertEquals("U.S. Customs and Border Protection", topAir.aircraftOwner)
        assertEquals("Airbus", topAir.aircraftMake)
        assertEquals("H125", topAir.aircraftModel)
    }

    @Test
    fun captureCvAnalyzerStripsExifEstimatesBodyColorAndMatchesVisualEmbeddings() {
        val ctx = RuntimeEnvironment.getApplication()
        val whiteBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        whiteBmp.eraseColor(Color.rgb(240, 240, 244))
        assertEquals("White", CaptureCvAnalyzer.estimateDominantBodyColor(whiteBmp))

        val blueBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        blueBmp.eraseColor(Color.rgb(30, 60, 200))
        assertEquals("Blue", CaptureCvAnalyzer.estimateDominantBodyColor(blueBmp))

        val tmpRaw = File(ctx.cacheDir, "raw_with_exif.jpg")
        FileOutputStream(tmpRaw).use { whiteBmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        val exif = ExifInterface(tmpRaw.absolutePath)
        exif.setAttribute(ExifInterface.TAG_MAKE, "SecretCameraCorp")
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "32/1,14/1,11/1")
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
        exif.saveAttributes()

        val rawBytes = tmpRaw.readBytes()
        val (cleanBytes, _) = CaptureCvAnalyzer.stripExifAndCompressJpeg(rawBytes, maxDim = 1600, quality = 82)
        val cleanExif = ExifInterface(ByteArrayInputStream(cleanBytes))
        assertNull("GPS latitude EXIF must be stripped", cleanExif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        assertNull("Camera make EXIF must be stripped", cleanExif.getAttribute(ExifInterface.TAG_MAKE))

        val emb = CaptureCvAnalyzer.computeFallbackVisualEmbedding(blueBmp)
        assertEquals(128, emb.size)
        val b64 = CaptureCvAnalyzer.encodeEmbeddingBase64(emb)

        KokohoDatabaseV2.saveCaptureShot(
            ctx,
            KokohoDatabaseV2.CaptureShotRecord(
                shotId = "cap-unit20-1",
                capturedAtMs = System.currentTimeMillis(),
                lat = 32.23648,
                lon = -110.90231,
                accuracyM = 6f,
                azimuthDeg = 12f,
                pitchDeg = 0f,
                hfovDeg = 62f,
                matchedEntityUuid = "f9cae6a5",
                photoPath = tmpRaw.absolutePath,
                vehicleColor = "Blue",
                visualEmbeddingB64 = b64
            )
        )
        val matches = KokohoDatabaseV2.findSimilarCaptureShots(ctx, emb, minCosine = 0.90f, limit = 3)
        assertEquals(1, matches.size)
        assertEquals("cap-unit20-1", matches.first().first.shotId)
        assertTrue("Expected near-1.0 self similarity", matches.first().second >= 0.99f)
    }

    @Test
    fun mainActivityExposesStagingPillCaptureTabAndReportWizardHandoff() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        val binding = ActivityMainBinding.inflate(activity.layoutInflater)
        activity.setContentView(binding.root)
        val views = KokohoViews(activity, binding, onSwitchPanes = {}, onFilterChanged = {})
        try {
            // 1. Staging channel badge visible on debug/staging build
            assertEquals(View.VISIBLE, views.stagingChannelPill.visibility)
            assertEquals("STAGING", views.stagingChannelPill.text.toString())

            // 2. Capture tab present between Map and Search
            assertEquals(
                listOf(KokohoViews.Tab.MONITOR, KokohoViews.Tab.MAP, KokohoViews.Tab.CAPTURE, KokohoViews.Tab.SEARCH),
                views.visibleTabs
            )
            views.selectTab(KokohoViews.Tab.CAPTURE)
            assertEquals(KokohoViews.Tab.CAPTURE, views.currentTab)
            val captureView = views.captureView
            assertNotNull("captureView must be mounted", captureView)
            assertEquals(View.VISIBLE, captureView!!.root.visibility)

            // 3. Process a captured photo -> populates strip, enables -> button, saves to capture_shots
            val bmp = Bitmap.createBitmap(120, 90, Bitmap.Config.ARGB_8888)
            Canvas(bmp).drawColor(Color.rgb(30, 60, 180))
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, baos)
            val latch = CountDownLatch(1)
            captureView.ingestCapturedJpegBytes(baos.toByteArray()) {
                latch.countDown()
            }
            val deadline = System.currentTimeMillis() + 5_000L
            while (latch.count > 0 && System.currentTimeMillis() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(25)
            }
            shadowOf(android.os.Looper.getMainLooper()).idle()

            assertEquals(1, captureView.capturedShots.size)
            assertTrue("Submit arrow button must enable after capture", captureView.submitArrowButton.isEnabled)
            assertTrue("capture_shots table must persist shot", KokohoDatabaseV2.recentCaptureShots(activity).isNotEmpty())

            val dialog = captureView.openReportWizardWithCaptures()
            assertNotNull("Right-arrow submit must open KokohoReportWizard", dialog)
            dialog?.dismiss()
        } finally {
            views.destroy()
            controller.pause().stop().destroy()
        }
    }
}
