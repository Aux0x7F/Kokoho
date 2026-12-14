package org.tucsoncommunity.kokoho.ui

import android.app.Dialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import org.tucsoncommunity.kokoho.posture.CaptureCvAnalyzer
import org.tucsoncommunity.kokoho.posture.CaptureLosMatcher
import org.tucsoncommunity.kokoho.posture.KokohoGraphNative
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import kotlin.math.max

/**
 * Bridges captured multi-shot reels in [KokohoCaptureView] to single-source Rust
 * `kokoho-graph::visual_fusion::process_visual_capture_reel` and [KokohoReportWizard] prefill.
 */
internal object CaptureReelFusionBridge {

    fun correlateCapturedReelWithRust(
        activity: AppCompatActivity,
        capturedShots: List<KokohoCaptureView.CapturedShot>
    ): JSONObject? {
        if (capturedShots.isEmpty()) return null
        val threats = runCatching { KokohoPostureEngine.evaluate(activity).threats }.getOrDefault(emptyList())
        val ambient = KokohoHubClient.cachedAmbientAircraft()

        val framesArr = JSONArray()
        for (s in capturedShots) {
            val detsArr = JSONArray()
            if (s.cvResult.detectedEntities.isNotEmpty()) {
                for (e in s.cvResult.detectedEntities) detsArr.put(e.toRustJson())
            } else if (s.cvResult.plateText.isNotBlank() || s.cvResult.vehicleMake.isNotBlank() || s.cvResult.estimatedDistanceM != null) {
                detsArr.put(
                    CaptureCvAnalyzer.DetectedFrameEntity(
                        detId = "det-0",
                        kind = "VEHICLE",
                        x1Norm = 0.2f, y1Norm = 0.25f, x2Norm = 0.8f, y2Norm = 0.75f,
                        confidence = s.cvResult.mmrConfidence.coerceAtLeast(0.6f),
                        rangefinderM = s.cvResult.estimatedDistanceM,
                        rangefinderSigmaM = s.cvResult.estimatedDistanceSigmaM,
                        plateWidthPx = s.cvResult.plateWidthPx,
                        plateText = s.cvResult.plateText,
                        plateConfidence = s.cvResult.plateConfidence,
                        vehicleMake = s.cvResult.vehicleMake,
                        vehicleModel = s.cvResult.vehicleModel,
                        vehicleYearRange = s.cvResult.vehicleYear,
                        vehicleBodyType = s.cvResult.vehicleBodyType,
                        vehicleColor = s.cvResult.dominantColor,
                        mmrConfidence = s.cvResult.mmrConfidence,
                        makeConfidence = s.cvResult.makeConfidence,
                        embedding128 = s.cvResult.embedding128
                    ).toRustJson()
                )
            }
            framesArr.put(JSONObject().apply {
                put("shot_id", s.shotId)
                put("captured_at_ms", s.capturedAtMs)
                put("observer_lat", s.lat ?: 0.0)
                put("observer_lon", s.lon ?: 0.0)
                put("observer_accuracy_m", (s.accuracyM ?: 6f).toDouble())
                put("true_azimuth_deg", s.azimuthDeg.toDouble())
                put("pitch_deg", s.pitchDeg.toDouble())
                put("effective_hfov_deg", s.hfovDeg.toDouble())
                put("zoom_ratio", s.zoomRatio.toDouble())
                put("image_width_px", s.imageWidthPx)
                put("image_height_px", s.imageHeightPx)
                put("detections", detsArr)
            })
        }

        val rfArr = JSONArray()
        val adsbArr = JSONArray()
        for (t in threats.take(30)) {
            if (t.isAircraft) {
                val lat = t.lat ?: continue
                val lon = t.lon ?: continue
                adsbArr.put(JSONObject().apply {
                    put("entity_uuid", t.uuid)
                    put("icao_hex", t.aircraftHex.orEmpty())
                    put("tail", t.derivedCard?.derivedIdentifier.orEmpty())
                    put("callsign", t.derivedCard?.derivedCallsign.orEmpty())
                    put("owner", t.derivedCard?.derivedOwner.orEmpty())
                    put("lat", lat)
                    put("lon", lon)
                    put("alt_ft_agl", (t.altitudeFtAgl ?: 1200).toDouble())
                    put("heading_deg", t.aircraftTrackDeg ?: 0.0)
                    put("speed_kt", (t.aircraftSpeedMps ?: 0.0) * 1.94384)
                    put("ts_ms", t.updatedAtMs)
                })
            } else {
                val facetKeys = t.evidenceSources.map { it.facetKey }
                val mod = when {
                    facetKeys.any { it.startsWith("hw:kit:tpms:", ignoreCase = true) } -> "TPMS"
                    facetKeys.any { it.startsWith("ble:", ignoreCase = true) || it.startsWith("bt:", ignoreCase = true) } -> "BLE"
                    facetKeys.any { it.startsWith("rf:", ignoreCase = true) } -> "P25"
                    else -> "WIFI"
                }
                rfArr.put(JSONObject().apply {
                    put("emitter_key", facetKeys.firstOrNull() ?: t.hardwareIdentifier ?: t.uuid)
                    put("entity_uuid", t.uuid)
                    put("modality", mod)
                    put("is_facility_candidate", t.whatCode.equals("FACILITY", ignoreCase = true))
                    if (t.lat != null) put("rf_lat", t.lat)
                    if (t.lon != null) put("rf_lon", t.lon)
                    put("rf_sigma_m", t.uncertaintyRadiusM.toDouble().coerceAtLeast(8.0))
                })
            }
        }
        for (ac in ambient.take(20)) {
            adsbArr.put(JSONObject().apply {
                put("icao_hex", ac.hex)
                put("tail", ac.tail)
                put("callsign", ac.callsign)
                put("owner", ac.owner)
                put("lat", ac.lat)
                put("lon", ac.lon)
                put("alt_ft_agl", ac.altFt ?: 1200.0)
                put("heading_deg", ac.trackDeg ?: 0.0)
                put("speed_kt", ac.gsKt ?: 0.0)
                put("ts_ms", System.currentTimeMillis())
            })
        }

        val payload = JSONObject().apply {
            put("frames", framesArr)
            put("rf_candidates", rfArr)
            put("adsb_candidates", adsbArr)
        }.toString()

        val rawOut = KokohoGraphNative.correlateVisualReelJsonSafe(payload) ?: return null
        return runCatching { JSONObject(rawOut) }.getOrNull()
    }

    fun openReportWizardWithCaptures(
        activity: AppCompatActivity,
        capturedShots: List<KokohoCaptureView.CapturedShot>,
        activeLosCandidate: CaptureLosMatcher.LosCandidate?,
        forceDetachNewSighting: Boolean,
        onSubmitted: () -> Unit
    ): Dialog? {
        if (capturedShots.isEmpty()) return null
        val selectedShots = capturedShots.take(6)
        val photos = selectedShots.map { it.jpegDataUrl }
        val photoThumbs = selectedShots.map { it.thumbDataUrl }
        val primary = selectedShots.first()
        val los = if (forceDetachNewSighting) null else (primary.losMatch ?: activeLosCandidate)
        val rustFusion = correlateCapturedReelWithRust(activity, capturedShots)
        val primaryTrack = rustFusion?.optJSONArray("tracks")?.optJSONObject(0)

        val bestPlate = capturedShots.maxByOrNull { it.cvResult.plateConfidence }
        val bestMmr = capturedShots.filter { it.cvResult.vehicleMake.isNotBlank() }
            .maxByOrNull { max(it.cvResult.mmrConfidence, it.cvResult.makeConfidence) }
            ?: capturedShots.maxByOrNull { it.cvResult.mmrConfidence }
        val bestColor = KokohoCaptureView.selectBestReelColor(capturedShots)
        val mergedCv = CaptureCvAnalyzer.CaptureCvResult(
            dominantColor = primaryTrack?.optString("vehicle_color").takeIf { !it.isNullOrBlank() } ?: bestColor,
            plateText = primaryTrack?.optString("plate_text").takeIf { !it.isNullOrBlank() }
                ?: bestPlate?.cvResult?.plateText.orEmpty(),
            plateConfidence = primaryTrack?.optDouble("plate_confidence", 0.0)?.toFloat()
                ?.takeIf { it > 0f } ?: (bestPlate?.cvResult?.plateConfidence ?: 0f),
            vehicleMake = primaryTrack?.optString("vehicle_make").takeIf { !it.isNullOrBlank() }
                ?: bestMmr?.cvResult?.vehicleMake.orEmpty(),
            vehicleModel = primaryTrack?.optString("vehicle_model").takeIf { !it.isNullOrBlank() }
                ?: bestMmr?.cvResult?.vehicleModel.orEmpty(),
            vehicleYear = primaryTrack?.optString("vehicle_year_range").takeIf { !it.isNullOrBlank() }
                ?: bestMmr?.cvResult?.vehicleYear.orEmpty(),
            vehicleBodyType = primaryTrack?.optString("vehicle_body_type").takeIf { !it.isNullOrBlank() }
                ?: bestMmr?.cvResult?.vehicleBodyType.orEmpty(),
            mmrConfidence = primaryTrack?.optDouble("mmr_confidence", 0.0)?.toFloat()
                ?.takeIf { it > 0f } ?: (bestMmr?.cvResult?.mmrConfidence ?: 0f),
            makeConfidence = primaryTrack?.optDouble("make_confidence", 0.0)?.toFloat()
                ?.takeIf { it > 0f } ?: (bestMmr?.cvResult?.makeConfidence ?: 0f),
            estimatedDistanceM = primaryTrack?.optDouble("min_distance_m")?.takeIf { it.isFinite() && it > 0.25 }
                ?: primary.cvResult.estimatedDistanceM,
            estimatedDistanceSigmaM = primaryTrack?.optDouble("est_sigma_m")?.takeIf { it.isFinite() && it > 0.25 }
                ?: primary.cvResult.estimatedDistanceSigmaM,
            matchedPriorShotId = capturedShots.firstNotNullOfOrNull { it.cvResult.matchedPriorShotId },
            matchedPriorSimilarity = capturedShots.maxOfOrNull { it.cvResult.matchedPriorSimilarity } ?: 0f,
            usedOnnxPack = capturedShots.any { it.cvResult.usedOnnxPack }
        )

        val visualEstLat = primaryTrack?.optDouble("est_lat")?.takeIf { it.isFinite() && it != 0.0 }
        val visualEstLon = primaryTrack?.optDouble("est_lon")?.takeIf { it.isFinite() && it != 0.0 }
        val visualEstSigma = primaryTrack?.optDouble("est_sigma_m")?.takeIf { it.isFinite() && it >= 2.0 }

        val metaJson = JSONObject().apply {
            put("schema", "kokoho_capture_v2")
            put("shot_count", capturedShots.size)
            put("used_onnx_pack", mergedCv.usedOnnxPack)
            if (visualEstLat != null && visualEstLon != null) {
                put("est_lat", visualEstLat)
                put("est_lon", visualEstLon)
            }
            if (visualEstSigma != null) put("est_sigma_m", visualEstSigma)
            if (mergedCv.plateText.isNotBlank()) {
                put("cv_plate", mergedCv.plateText)
                put("cv_plate_conf", mergedCv.plateConfidence.toDouble())
            }
            if (mergedCv.vehicleMake.isNotBlank()) {
                put("cv_make", mergedCv.vehicleMake)
                put("cv_model", mergedCv.vehicleModel)
                put("cv_year", mergedCv.vehicleYear)
                put("cv_body_type", mergedCv.vehicleBodyType)
                put("cv_mmr_conf", mergedCv.mmrConfidence.toDouble())
                put("cv_make_conf", mergedCv.makeConfidence.toDouble())
            }
            if (mergedCv.dominantColor.isNotBlank()) put("cv_color", mergedCv.dominantColor)
            if (!mergedCv.matchedPriorShotId.isNullOrBlank()) {
                put("matched_prior_shot_id", mergedCv.matchedPriorShotId)
                put("matched_prior_similarity", mergedCv.matchedPriorSimilarity.toDouble())
            }
            if (rustFusion != null) {
                put("corroborated_tracks", rustFusion.optJSONArray("tracks") ?: JSONArray())
                put("rf_associations", rustFusion.optJSONArray("rf_associations") ?: JSONArray())
                put("aircraft_matches", rustFusion.optJSONArray("aircraft_matches") ?: JSONArray())
            }
            val arr = JSONArray()
            for (s in selectedShots) {
                arr.put(JSONObject().apply {
                    put("shot_id", s.shotId)
                    put("captured_at_ms", s.capturedAtMs)
                    if (s.lat != null) put("lat", s.lat)
                    if (s.lon != null) put("lon", s.lon)
                    if (s.accuracyM != null) put("accuracy_m", s.accuracyM.toDouble())
                    put("azimuth_deg", s.azimuthDeg.toDouble())
                    put("pitch_deg", s.pitchDeg.toDouble())
                    put("hfov_deg", s.hfovDeg.toDouble())
                    put("zoom_ratio", s.zoomRatio.toDouble())
                })
            }
            put("shots", arr)
        }.toString()

        val rustLinkedUuid = if (forceDetachNewSighting) null else (
            rustFusion?.optJSONArray("rf_associations")?.optJSONObject(0)
                ?.takeIf { it.optDouble("delta_llr", 0.0) >= 0.70 }
                ?.optString("entity_uuid")?.takeIf { it.isNotBlank() }
                ?: rustFusion?.optJSONArray("aircraft_matches")?.optJSONObject(0)
                    ?.optString("entity_uuid")?.takeIf { it.isNotBlank() }
        )
        val effectiveUuid = los?.entityUuid ?: rustLinkedUuid
        val mode = if (effectiveUuid != null) {
            KokohoReportWizard.Mode.CONFIRM_ADJUST
        } else {
            KokohoReportWizard.Mode.NEW_SIGHTING
        }

        return KokohoReportWizard.open(
            activity = activity,
            mode = mode,
            existingEntityUuid = effectiveUuid,
            initialAgency = los?.agency,
            droppedLat = visualEstLat ?: los?.lat ?: primary.lat,
            droppedLon = visualEstLon ?: los?.lon ?: primary.lon,
            isAirborneHint = los?.isAirborne == true || (rustFusion?.optJSONArray("aircraft_matches")?.length() ?: 0) > 0,
            isDroneHint = los?.isDrone == true,
            initialPhotos = photos,
            initialPhotoThumbUrls = photoThumbs,
            initialCaptureCv = mergedCv,
            initialCaptureLos = los,
            initialCaptureMetadataJson = metaJson,
            initialObservedAtMs = primary.capturedAtMs.takeIf { it >= 1_577_836_800_000L },
            allowFastSkipSubmit = true,
            onSubmitted = { onSubmitted() }
        )
    }
}
