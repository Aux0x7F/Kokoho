package org.tucsoncommunity.kokoho.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowDialog
import org.tucsoncommunity.kokoho.posture.DeviceTrustManager
import org.tucsoncommunity.kokoho.posture.EpistemicBadgeFormatter
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.EvidenceBadge
import org.tucsoncommunity.kokoho.posture.GalleryPhotoRecord
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.KokohoViews
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.posture.SpatialResolution
import org.tucsoncommunity.kokoho.posture.WitnessReportRecord
import java.io.ByteArrayOutputStream

/**
 * Verifies the Android Entity Details Hero Carousel, Dual-Resolution 100 MB LRU Media Disk Cache,
 * Ontological-Specificity Icon Gravatars, Epistemic Status Badge, and Retroactive Entity Linking.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class KokohoDetailCarouselAndGravatarTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        KokohoHubClient.clearCachedObjects()
        KokohoHubClient.clearMediaCacheForTest(ctx)
        KokohoJourneyUi.lastRequestedFullResUrlForTest = null
        KokohoJourneyUi.lastOpenedGalleryPhotosForTest = emptyList()
        ShadowDialog.reset()
    }

    @After
    fun tearDown() {
        ShadowDialog.reset()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.clearLocalState()
        org.tucsoncommunity.kokoho.service.DeviceRegistry.clear()
        org.tucsoncommunity.kokoho.service.DeviceRegistry.startSession(0L)
        KokohoHubClient.clearCachedObjects()
        KokohoHubClient.clearMediaCacheForTest(ctx)
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
    }

    private fun makePngBytes(width: Int, height: Int, colorArgb: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(colorArgb)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun makePngDataUrl(width: Int, height: Int, colorArgb: Int): String {
        val bytes = makePngBytes(width, height, colorArgb)
        return "data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun collectViews(root: View): List<View> {
        val out = ArrayList<View>()
        fun walk(v: View) {
            out += v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))
                }
            }
        }
        walk(root)
        return out
    }

    private fun seedThreat(
        uuid: String,
        agency: KokohoAgency = KokohoAgency.DHS_CBP,
        label: String = "CBP Cruiser",
        whatCode: String = "EQUIPPED_VEHICLE",
        epistemicStatus: String? = "CORROBORATED",
        suspicionWeight: Double? = 0.84,
        lat: Double = 32.2226,
        lon: Double = -110.9747,
        nowMs: Long = System.currentTimeMillis()
    ): EvaluatedThreat {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(uuid.toByteArray())
        val uniqueMac = String.format(
            java.util.Locale.US,
            "00:30:44:%02X:%02X:%02X",
            digest[0].toInt() and 0xFF,
            digest[1].toInt() and 0xFF,
            digest[2].toInt() and 0xFF
        )
        val threat = EvaluatedThreat(
            uuid = uuid,
            trackUuid = uuid,
            agency = agency,
            label = label,
            posture = PostureColor.YELLOW,
            overallConfidence = 84,
            classificationConfidence = 86,
            spatialConfidence = 82,
            estimatedDistanceM = 120,
            uncertaintyRadiusM = 45,
            bearingDeg = 45,
            closingVelocityMps = null,
            recurrenceSummary = label,
            evidenceSources = listOf(
                EvidenceBadge(
                    kind = "WIFI_ROUTER",
                    facetKey = "hw:mac:$uniqueMac",
                    detail = "Sierra Wireless Cruiser Router ($uniqueMac)",
                    weight = 0.9,
                    lastSeenMs = nowMs
                )
            ),
            updatedAtMs = nowMs,
            lat = lat,
            lon = lon,
            isApproximatedPosition = true,
            isPinpointed = false,
            hardwareIdentifier = uniqueMac,
            sightingCount = 3,
            whatCode = whatCode,
            spatialResolution = SpatialResolution.SHIFTED_AREA,
            epistemicStatus = epistemicStatus,
            suspicionWeight = suspicionWeight
        )
        KokohoEntityLedger.upsertBatch(ctx, listOf(threat), nowMs)
        assertNotNull("seedThreat must populate KokohoEntityLedger", KokohoEntityLedger.findByUuid(ctx, threat.uuid))
        return threat
    }

    @Test
    fun heroCarouselLandsOnPhoto1WhenPhotosExistAndMapWhenNoPhotos() {
        val nowMs = System.currentTimeMillis()
        val withPhotosUuid = "11111111-aaaa-4bbb-8ccc-000000000001"
        val noPhotosUuid = "11111111-aaaa-4bbb-8ccc-000000000002"
        seedThreat(withPhotosUuid, nowMs = nowMs)
        seedThreat(noPhotosUuid, agency = KokohoAgency.COUNTY_SHERIFF, label = "PCSD Cruiser", nowMs = nowMs)

        // 1. Entity WITHOUT photos -> lands on Slide 0 (Map), photo pills/dots hidden
        val noPhotoIntent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$noPhotosUuid")
        val noPhotoCtrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, noPhotoIntent).setup()
        try {
            val act = noPhotoCtrl.get()
            assertEquals("No-photo entity must land on Slide 0 (Map)", 0, act.currentHeroSlideIndex)
            assertEquals(0, act.currentHeroGalleryPhotos.size)
            assertEquals(View.VISIBLE, act.heroCarouselContainer.visibility)
            assertEquals(View.GONE, act.heroQuickJumpPill.visibility)
            assertEquals(View.GONE, act.heroCounterPill.visibility)
            assertEquals(View.GONE, act.heroDotsRow.visibility)
            assertNotNull("No-photo entity must render ontological gravatar in avatarImageView", act.avatarImageView.drawable)
        } finally {
            noPhotoCtrl.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }

        // 2. Entity WITH 3 photos -> lands on Slide 1 (Photo 1), CENTER_CROP enforced, 4 dots (Map + 3 photos)
        val photo1 = makePngDataUrl(64, 48, Color.RED)
        val photo2 = makePngDataUrl(64, 48, Color.GREEN)
        val photo3 = makePngDataUrl(64, 48, Color.BLUE)
        val witness = WitnessReportRecord(
            targetKey = withPhotosUuid,
            entityUuid = withPhotosUuid,
            agencyCode = "DHS_CBP",
            notes = "Marked patrol SUV",
            photoDataUrl = photo1,
            photoDataUrls = listOf(photo1, photo2, photo3),
            updatedAtMs = nowMs
        )
        KokohoSignatures.mergeRemoteWitnessReports(ctx, listOf(witness))

        val withPhotoIntent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$withPhotosUuid")
        val withPhotoCtrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, withPhotoIntent).setup()
        try {
            val act = withPhotoCtrl.get()
            assertEquals("Entity with photos must land on Slide 1 (Photo 1)", 1, act.currentHeroSlideIndex)
            assertEquals(3, act.currentHeroGalleryPhotos.size)
            assertEquals(View.VISIBLE, act.heroQuickJumpPill.visibility)
            assertEquals(View.VISIBLE, act.heroCounterPill.visibility)
            assertEquals(View.VISIBLE, act.heroDotsRow.visibility)
            assertEquals(4, act.heroDotsRow.childCount)
            assertTrue("Quick-jump pill on photo slide must offer Map", act.heroQuickJumpPill.text.toString().contains("Map"))
            assertEquals("Photo 1 / 3", act.heroCounterPill.text.toString())

            val heroPhotoIv = act.heroSlidesStrip.findViewWithTag<ImageView>("hero_photo_image_1")
            assertNotNull("Hero Photo 1 ImageView must exist", heroPhotoIv)
            assertEquals("Hero photos must use CENTER_CROP (never stretch)", ImageView.ScaleType.CENTER_CROP, heroPhotoIv.scaleType)
            assertEquals("Avatar must use CENTER_CROP", ImageView.ScaleType.CENTER_CROP, act.avatarImageView.scaleType)
        } finally {
            withPhotoCtrl.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun quickJumpCornerPillJumpsFromPhoto3ToMapAndBackToPhoto1() {
        val nowMs = System.currentTimeMillis()
        val uuid = "22222222-bbbb-4ccc-8ddd-000000000001"
        seedThreat(uuid, nowMs = nowMs)

        val p1 = makePngDataUrl(48, 36, Color.RED)
        val p2 = makePngDataUrl(48, 36, Color.YELLOW)
        val p3 = makePngDataUrl(48, 36, Color.CYAN)
        KokohoSignatures.mergeRemoteWitnessReports(
            ctx,
            listOf(
                WitnessReportRecord(
                    targetKey = uuid,
                    entityUuid = uuid,
                    agencyCode = "DHS_ICE",
                    photoDataUrl = p1,
                    photoDataUrls = listOf(p1, p2, p3),
                    updatedAtMs = nowMs
                )
            )
        )

        val intent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$uuid")
        val ctrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, intent).setup()
        try {
            val act = ctrl.get()
            assertEquals(1, act.currentHeroSlideIndex)

            // Navigate to Photo 3 (slide index 3)
            act.selectHeroSlide(3, smooth = false)
            assertEquals(3, act.currentHeroSlideIndex)
            assertEquals("Photo 3 / 3", act.heroCounterPill.text.toString())
            assertTrue("On Photo 3, quick-jump pill must say Map", act.heroQuickJumpPill.text.toString().contains("Map"))

            // 1 tap on quick-jump pill -> jumps straight to Slide 0 (Map)
            act.heroQuickJumpPill.performClick()
            assertEquals("Quick-jump from Photo 3 must jump straight to Slide 0 (Map)", 0, act.currentHeroSlideIndex)
            assertTrue("On Map slide, quick-jump pill must say Photos", act.heroQuickJumpPill.text.toString().contains("Photos"))
            assertEquals("Map", act.heroCounterPill.text.toString())

            // 1 tap on quick-jump pill from Map -> jumps straight back to Slide 1 (Photo 1)
            act.heroQuickJumpPill.performClick()
            assertEquals("Quick-jump from Map must jump straight to Photo 1", 1, act.currentHeroSlideIndex)
            assertEquals("Photo 1 / 3", act.heroCounterPill.text.toString())
            assertTrue(act.heroQuickJumpPill.text.toString().contains("Map"))
        } finally {
            ctrl.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun tappingHeroPhotoOpensFullViewModalWithFullUrlResolution() {
        val nowMs = System.currentTimeMillis()
        val uuid = "33333333-cccc-4ddd-8eee-000000000001"
        seedThreat(uuid, nowMs = nowMs)

        val detailsJson = """
            {
              "target_key": "$uuid",
              "epistemic_status": "CORROBORATED",
              "suspicion_weight": 0.84,
              "gallery_photos": [
                {
                  "media_id": "med-hero-1",
                  "thumb_url": "/v1/media/med-hero-1?size=thumb",
                  "full_url": "/v1/media/med-hero-1?size=full",
                  "captured_at_ms": ${nowMs - 60_000L},
                  "label": "White Tahoe Rear Plate",
                  "target_key": "$uuid"
                },
                {
                  "media_id": "med-hero-2",
                  "thumb_url": "/v1/media/med-hero-2?size=thumb",
                  "full_url": "/v1/media/med-hero-2?size=full",
                  "captured_at_ms": ${nowMs - 120_000L},
                  "label": "Side Profile",
                  "target_key": "$uuid"
                }
              ],
              "capabilities": ["Mobile Router"]
            }
        """.trimIndent()
        val parsed = KokohoHubClient.parseEntityDetailsJson(ctx, uuid, detailsJson)
        assertNotNull("parseEntityDetailsJson must parse gallery_photos & epistemic fields", parsed)
        assertEquals("CORROBORATED", parsed!!.epistemicStatus)
        assertEquals(0.84, parsed.suspicionWeight!!, 1e-6)
        assertEquals(2, parsed.galleryPhotos.size)

        val intent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$uuid")
        val ctrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, intent).setup()
        try {
            val act = ctrl.get()
            act.injectFetchedEntityDetailsForTest(uuid, parsed)
            assertEquals("Hub gallery photos must land carousel on Photo 1", 1, act.currentHeroSlideIndex)
            assertEquals("CORROBORATED · 84%", act.epistemicBadgeText.text.toString())

            val photoSlide1 = act.heroSlidesStrip.findViewWithTag<View>("hero_photo_slide_1")
            assertNotNull("Hero photo slide 1 must exist", photoSlide1)
            photoSlide1.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val modal = ShadowDialog.getLatestDialog()
            assertNotNull("Tapping hero photo must open fullscreen photo carousel modal", modal)
            assertTrue("Photo modal must be showing", modal!!.isShowing)
            assertEquals(
                "Opening modal on Photo 1 must resolve 1600 px fullUrl",
                "/v1/media/med-hero-1?size=full",
                KokohoJourneyUi.lastRequestedFullResUrlForTest
            )
            val modalTexts = collectViews(modal.window!!.decorView)
                .filterIsInstance<TextView>()
                .map { it.text?.toString().orEmpty() }
            assertTrue("Modal must show 1 / 2 counter: $modalTexts", modalTexts.any { it == "1 / 2" })
            assertTrue("Modal must show EXIF-stripped caption: $modalTexts", modalTexts.any { it.contains("EXIF stripped") && it.contains("White Tahoe Rear Plate") })
        } finally {
            ctrl.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun ontologicalGravatarRendersDistinctNonIdenticalBitmapsAcrossEntityTypes() {
        val size = 96
        val kinds = listOf(
            "HELICOPTER" to KokohoViews.renderOntologicalGravatarBitmap(ctx, KokohoAgency.DHS_AMO, "HELICOPTER", "AS350", size),
            "FIXED_WING" to KokohoViews.renderOntologicalGravatarBitmap(ctx, KokohoAgency.CITY_POLICE, "FIXED_WING", "Cessna T182", size),
            "DRONE" to KokohoViews.renderOntologicalGravatarBitmap(ctx, KokohoAgency.DRONE, "DRONE", "DJI Matrice", size),
            "AGENT" to KokohoViews.renderOntologicalGravatarBitmap(ctx, KokohoAgency.DHS_ICE, "AGENT", "Bodycam", size),
            "FACILITY" to KokohoViews.renderOntologicalGravatarBitmap(ctx, KokohoAgency.DHS_CBP, "FACILITY", "Station", size),
            "EQUIPPED_VEHICLE" to KokohoViews.renderOntologicalGravatarBitmap(ctx, KokohoAgency.COUNTY_SHERIFF, "EQUIPPED_VEHICLE", "Cruiser", size),
            "SUV" to KokohoViews.renderOntologicalGravatarBitmap(ctx, KokohoAgency.COUNTY_SHERIFF, "EQUIPPED_VEHICLE", "SUV Tahoe", size),
            "TRUCK" to KokohoViews.renderOntologicalGravatarBitmap(ctx, KokohoAgency.COUNTY_SHERIFF, "EQUIPPED_VEHICLE", "Pickup Truck", size),
            "FALLBACK" to KokohoViews.renderOntologicalGravatarBitmap(ctx, KokohoAgency.DHS_ICE, null, null, size)
        )

        fun bitmapPixels(bmp: Bitmap): IntArray {
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            return px
        }

        val pixelArrays = kinds.map { (name, bmp) ->
            assertEquals(size, bmp.width)
            assertEquals(size, bmp.height)
            name to bitmapPixels(bmp)
        }

        for (i in pixelArrays.indices) {
            for (j in i + 1 until pixelArrays.size) {
                val (nameA, pxA) = pixelArrays[i]
                val (nameB, pxB) = pixelArrays[j]
                var diffCount = 0
                for (k in pxA.indices) {
                    if (pxA[k] != pxB[k]) diffCount++
                }
                assertTrue(
                    "Gravatars for $nameA and $nameB must be visually distinct (differed in only $diffCount pixels)",
                    diffCount >= 120
                )
            }
        }
    }

    @Test
    fun epistemicStatusBadgeFormatsAllFourStatusesAndLinkEntityActionWorks() {
        val suspected = EpistemicBadgeFormatter.format("SUSPECTED", 0.58)
        assertNotNull(suspected)
        assertEquals("SUSPECTED · 58%", suspected!!.label)

        val corroborated = EpistemicBadgeFormatter.format("CORROBORATED", 0.84)
        assertNotNull(corroborated)
        assertEquals("CORROBORATED · 84%", corroborated!!.label)

        val confirmed = EpistemicBadgeFormatter.format("CONFIRMED", 1.0)
        assertNotNull(confirmed)
        assertEquals("CONFIRMED", confirmed!!.label)

        val exonerated = EpistemicBadgeFormatter.format("EXONERATED", 0.0)
        assertNotNull(exonerated)
        assertEquals("EXONERATED", exonerated!!.label)

        // Verify SUSPECTED entity in DeviceDetailActivity renders Epistemic badge + Link to Entity button & picker
        val nowMs = System.currentTimeMillis()
        val suspectedUuid = "44444444-dddd-4eee-8fff-000000000001"
        val emissionUuid = "44444444-dddd-4eee-8fff-000000000002"
        seedThreat(
            uuid = suspectedUuid,
            agency = KokohoAgency.SUSPICIOUS,
            label = "Unmarked SUV Visual",
            whatCode = "EQUIPPED_VEHICLE",
            epistemicStatus = "SUSPECTED",
            suspicionWeight = 0.58,
            nowMs = nowMs
        )
        seedThreat(
            uuid = emissionUuid,
            agency = KokohoAgency.DHS_ICE,
            label = "ICE Cruiser Router",
            whatCode = "EQUIPPED_VEHICLE",
            epistemicStatus = "CORROBORATED",
            suspicionWeight = 0.84,
            nowMs = nowMs - 5_000L
        )

        val intent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$suspectedUuid")
        val ctrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, intent).setup()
        try {
            val act = ctrl.get()
            assertEquals(View.VISIBLE, act.epistemicBadgeText.visibility)
            assertEquals("SUSPECTED · 58%", act.epistemicBadgeText.text.toString())

            val linkBtn = act.window.decorView.findViewWithTag<View>("btn_link_to_entity")
            assertNotNull("SUSPECTED entity must display Link to Entity quick action", linkBtn)
            linkBtn.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val linkModal = ShadowDialog.getLatestDialog()
            assertNotNull("Clicking Link to Entity must open candidate picker modal", linkModal)
            val candRow = linkModal!!.window!!.decorView.findViewWithTag<View>("link_candidate_$emissionUuid")
            assertNotNull("Picker modal must list recent nearby emission entity candidate", candRow)
        } finally {
            ctrl.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }

        // Verify POST /v1/entities/link wire payload via linkEntityBlocking
        var capturedPath: String? = null
        var capturedBody: String? = null
        val (ok, msg) = KokohoHubClient.linkEntityBlocking(
            context = ctx,
            sourceUuid = suspectedUuid,
            targetUuid = emissionUuid,
            reason = "Same Tahoe observed at intersection",
            postFn = { path, body ->
                capturedPath = path
                capturedBody = body
                DeviceTrustManager.EnvelopedHttpResponse(200, """{"ok":true,"message":"Linked cleanly"}""")
            }
        )
        assertTrue("linkEntityBlocking must succeed on HTTP 200", ok)
        assertEquals("Linked cleanly", msg)
        assertEquals("/v1/entities/link", capturedPath)
        assertTrue(capturedBody!!.contains("\"source_uuid\":\"$suspectedUuid\""))
        assertTrue(capturedBody!!.contains("\"target_uuid\":\"$emissionUuid\""))
        assertTrue(capturedBody!!.contains("\"reason\":\"Same Tahoe observed at intersection\""))

        // Verify photo_thumb_urls serialization on submitWitnessReport / serializeWitnessReportJson
        val witnessJson = KokohoHubClient.serializeWitnessReportJson(
            report = WitnessReportRecord(targetKey = suspectedUuid, agencyCode = "DHS_ICE"),
            context = ctx,
            photoThumbUrls = listOf("/v1/media/med-1?size=thumb", "/v1/media/med-2?size=thumb")
        )
        assertTrue("Witness JSON must carry photo_thumb_urls when provided", witnessJson.contains("\"photo_thumb_urls\":[\"/v1/media/med-1?size=thumb\",\"/v1/media/med-2?size=thumb\"]"))
        val witnessJsonNoThumbs = KokohoHubClient.serializeWitnessReportJson(
            report = WitnessReportRecord(targetKey = suspectedUuid, agencyCode = "DHS_ICE"),
            context = ctx
        )
        assertFalse("Witness JSON must omit photo_thumb_urls when empty", witnessJsonNoThumbs.contains("photo_thumb_urls"))
    }

    @Test
    fun dualResMediaLruDiskCacheSeparatesThumbAndFullAndEnforcesByteCap() {
        val thumbKey = KokohoHubClient.mediaCacheKey("med-cache-1", fullRes = false)
        val fullKey = KokohoHubClient.mediaCacheKey("med-cache-1", fullRes = true)
        assertNotEquals("thumb and full cache keys must be strictly separate", thumbKey, fullKey)
        assertTrue(thumbKey.startsWith("thumb_"))
        assertTrue(fullKey.startsWith("full_"))

        val thumbBytes = makePngBytes(64, 48, Color.MAGENTA)
        val fullBytes = makePngBytes(160, 120, Color.CYAN)
        var networkFetches = 0
        val requestedPaths = ArrayList<String>()

        val fetchedThumb = KokohoHubClient.fetchMediaBitmapBlocking(
            context = ctx,
            mediaUrlOrId = "med-cache-1",
            fullRes = false,
            fetcher = { path ->
                networkFetches++
                requestedPaths += path
                thumbBytes
            }
        )
        assertNotNull(fetchedThumb)
        assertEquals(64, fetchedThumb!!.width)
        assertEquals(48, fetchedThumb.height)
        assertEquals("/v1/media/med-cache-1?size=thumb", requestedPaths.last())

        // Second thumb read must hit disk cache with zero network calls
        val cachedThumb = KokohoHubClient.fetchMediaBitmapBlocking(
            context = ctx,
            mediaUrlOrId = "med-cache-1",
            fullRes = false,
            fetcher = {
                networkFetches++
                thumbBytes
            }
        )
        assertNotNull(cachedThumb)
        assertEquals(1, networkFetches)

        // Full-res read for same media ID must NOT collide with thumb cache
        val fetchedFull = KokohoHubClient.fetchMediaBitmapBlocking(
            context = ctx,
            mediaUrlOrId = "med-cache-1",
            fullRes = true,
            fetcher = { path ->
                networkFetches++
                requestedPaths += path
                fullBytes
            }
        )
        assertNotNull(fetchedFull)
        assertEquals(160, fetchedFull!!.width)
        assertEquals(120, fetchedFull.height)
        assertEquals(2, networkFetches)
        assertEquals("/v1/media/med-cache-1?size=full", requestedPaths.last())

        // Verify LRU eviction under tight byte cap
        KokohoHubClient.clearMediaCacheForTest(ctx)
        val imgA = makePngBytes(96, 96, Color.RED)
        val imgB = makePngBytes(96, 96, Color.GREEN)
        val imgC = makePngBytes(96, 96, Color.BLUE)
        val capBytes = imgA.size.toLong() + imgB.size.toLong() + 16L // fits at most 2 images

        assertNotNull(KokohoHubClient.fetchMediaBitmapBlocking(ctx, "lru-a", false, maxCacheBytes = capBytes) { imgA })
        assertNotNull(KokohoHubClient.fetchMediaBitmapBlocking(ctx, "lru-b", false, maxCacheBytes = capBytes) { imgB })
        // Touch lru-a so lru-b becomes the least-recently-used entry
        assertNotNull(KokohoHubClient.fetchMediaBitmapBlocking(ctx, "lru-a", false, maxCacheBytes = capBytes) { error("lru-a should hit cache") })
        // Insert lru-c -> must evict lru-b while keeping lru-a and lru-c
        assertNotNull(KokohoHubClient.fetchMediaBitmapBlocking(ctx, "lru-c", false, maxCacheBytes = capBytes) { imgC })

        val cacheDir = KokohoHubClient.mediaCacheDir(ctx)
        val fileA = java.io.File(cacheDir, KokohoHubClient.mediaCacheKey("lru-a", false))
        val fileB = java.io.File(cacheDir, KokohoHubClient.mediaCacheKey("lru-b", false))
        val fileC = java.io.File(cacheDir, KokohoHubClient.mediaCacheKey("lru-c", false))
        assertTrue("Recently accessed lru-a must remain cached", fileA.exists())
        assertFalse("Least-recently-used lru-b must be evicted", fileB.exists())
        assertTrue("Newly inserted lru-c must remain cached", fileC.exists())
        assertTrue(
            "Total cache size must stay within configured cap",
            KokohoHubClient.mediaCacheSizeBytes(ctx) <= capBytes
        )
    }
}
