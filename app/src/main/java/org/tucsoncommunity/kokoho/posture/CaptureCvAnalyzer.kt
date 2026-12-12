package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Base64
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Full offline on-device Capture CV v2 engine powered by MIT ONNX Runtime (`onnxruntime-android`,
 * zero Google Play Services):
 *  1. EXIF-stripping + orientation normalization + clean <= 1600 px JPEG compression.
 *  2. Multi-entity live scene detector (`scene_detector.onnx`, Apache-2.0 YOLOX-Nano): detects
 *     multiple vehicles, persons, aircraft, and motorcycles per frame.
 *  3. LiDAR-trained focal-normalized metric rangefinder (`rangefinder_int8.onnx`): predicts
 *     zoom-invariant metric distance + sigma for every vehicle & person, fused with US plate
 *     pinhole distance (`0.3048 m`) when a plate box is visible.
 *  4. Real ALPR: `plate_detector.onnx` (MIT YOLO-v9-t 384x384) -> crop + pixel width ->
 *     `plate_ocr.onnx` (MIT `fast-plate-ocr` `cct-xs-v1-global-model`).
 *  5. Year-Complete + Domain-Fleet Vehicle MMR v2 (`vehicle_mmr_v2_int8.onnx` or v1 fallback):
 *     Make, Model, Year era + continuous year estimate, BodyType, physical dims, and 128-D Re-ID.
 *  6. Face + Masked Periocular Dual-Embedder (`face_detector_yunet.onnx` MIT +
 *     `face_periocular_int8.onnx` Apache-2.0): extracts full-face AND upper-face periocular
 *     128-D L2-normalized vectors for human-reviewed similarity candidates.
 */
object CaptureCvAnalyzer {

    private const val MODEL_DIR_NAME = "cv_models"
    private const val FILE_MANIFEST = "manifest.json"
    private const val FILE_PLATE_DET_V3 = "plate_detector_v3_int8.onnx"
    private const val FILE_PLATE_DET = "plate_detector.onnx"
    private const val FILE_PLATE_OCR = "plate_ocr.onnx"
    private const val FILE_PLATE_OCR_CFG = "plate_ocr_config.json"
    private const val FILE_VEHICLE_MMR_V3 = "vehicle_mmr_v3_int8.onnx"
    private const val FILE_VEHICLE_MMR_V2 = "vehicle_mmr_v2_int8.onnx"
    private const val FILE_VEHICLE_MMR_V1 = "vehicle_mmr_int8.onnx"
    private const val FILE_VEHICLE_CLASSES = "vehicle_classes.txt"
    private const val FILE_VEHICLE_MAKES = "vehicle_makes.txt"
    private const val FILE_VEHICLE_BODY_TYPES = "vehicle_body_types.txt"
    private const val FILE_SCENE_DET = "scene_detector.onnx"
    private const val FILE_RANGEFINDER = "rangefinder_int8.onnx"
    private const val FILE_DEPTH_METRIC = "depth_metric_int8.onnx"
    private const val FILE_FACE_DET = "face_detector_yunet.onnx"
    private const val FILE_FACE_PERI = "face_periocular_int8.onnx"

    private const val KITTI_REF_FX = 721.5377
    private const val US_PLATE_WIDTH_M = 0.3048

    data class LiveFrameResult(
        val boxes: List<org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.LiveBox>,
        val centerDistanceM: Double? = null
    )

    data class MmrPrediction(
        val make: String,
        val model: String,
        val year: String,
        val bodyType: String,
        val confidence: Float,
        val widthM: Double = 1.92
    )

    data class DetectedFrameEntity(
        val detId: String,
        val kind: String, // VEHICLE, PERSON, AIRCRAFT, PLATE, FACE_PERIOCULAR
        val x1Norm: Float,
        val y1Norm: Float,
        val x2Norm: Float,
        val y2Norm: Float,
        val confidence: Float,
        val parentDetId: String? = null,
        val rangefinderM: Double? = null,
        val rangefinderSigmaM: Double? = null,
        val plateWidthPx: Double? = null,
        val plateText: String = "",
        val plateConfidence: Float = 0f,
        val vehicleMake: String = "",
        val vehicleModel: String = "",
        val vehicleYearRange: String = "",
        val vehicleYearEst: Float? = null,
        val vehicleBodyType: String = "",
        val vehicleColor: String = "",
        val vehicleWidthM: Double? = null,
        val mmrConfidence: Float = 0f,
        val makeConfidence: Float = 0f,
        val embedding128: FloatArray? = null,
        val periocularEmbedding128: FloatArray? = null,
        val isMaskedFace: Boolean = false
    ) {
        fun toRustJson(): JSONObject = JSONObject().apply {
            put("det_id", detId)
            put("kind", kind)
            put("bbox_norm", JSONArray(listOf(x1Norm.toDouble(), y1Norm.toDouble(), x2Norm.toDouble(), y2Norm.toDouble())))
            put("confidence", confidence.toDouble())
            if (parentDetId != null) put("parent_det_id", parentDetId)
            if (rangefinderM != null) put("rangefinder_m", rangefinderM)
            if (rangefinderSigmaM != null) put("rangefinder_sigma_m", rangefinderSigmaM)
            if (plateWidthPx != null) put("plate_width_px", plateWidthPx)
            if (plateText.isNotBlank()) put("plate_text", plateText)
            put("plate_confidence", plateConfidence.toDouble())
            if (vehicleMake.isNotBlank()) put("vehicle_make", vehicleMake)
            if (vehicleModel.isNotBlank()) put("vehicle_model", vehicleModel)
            if (vehicleYearRange.isNotBlank()) put("vehicle_year_range", vehicleYearRange)
            if (vehicleYearEst != null) put("vehicle_year_est", vehicleYearEst.toDouble())
            if (vehicleBodyType.isNotBlank()) put("vehicle_body_type", vehicleBodyType)
            if (vehicleColor.isNotBlank()) put("vehicle_color", vehicleColor)
            if (vehicleWidthM != null) put("vehicle_width_m", vehicleWidthM)
            put("mmr_confidence", mmrConfidence.toDouble())
            put("make_confidence", makeConfidence.toDouble())
            if (embedding128 != null && embedding128.isNotEmpty()) {
                put("embedding", JSONArray().apply { embedding128.forEach { put(it.toDouble()) } })
            }
            if (periocularEmbedding128 != null && periocularEmbedding128.isNotEmpty()) {
                put("periocular_embedding", JSONArray().apply { periocularEmbedding128.forEach { put(it.toDouble()) } })
            }
            put("is_masked_face", isMaskedFace)
        }
    }

    data class CaptureCvResult(
        val dominantColor: String = "",
        val plateText: String = "",
        val plateConfidence: Float = 0f,
        val plateWidthPx: Double? = null,
        val vehicleMake: String = "",
        val vehicleModel: String = "",
        val vehicleYear: String = "",
        val vehicleBodyType: String = "",
        val mmrConfidence: Float = 0f,
        val makeConfidence: Float = 0f,
        val estimatedDistanceM: Double? = null,
        val estimatedDistanceSigmaM: Double? = null,
        val topPredictions: List<MmrPrediction> = emptyList(),
        val embedding128: FloatArray? = null,
        val periocularEmbedding128: FloatArray? = null,
        val matchedPriorShotId: String? = null,
        val matchedPriorSimilarity: Float = 0f,
        val usedOnnxPack: Boolean = false,
        val detectedEntities: List<DetectedFrameEntity> = emptyList()
    ) {
        fun badgeSummary(useMetric: Boolean = !org.tucsoncommunity.kokoho.util.Units.imperial): String {
            val parts = ArrayList<String>()
            if (plateText.isNotBlank()) parts += plateText
            val mm = listOf(vehicleMake, vehicleModel).filter { it.isNotBlank() }.joinToString(" ")
            if (mm.isNotBlank()) {
                parts += if (vehicleYear.isNotBlank()) "$vehicleYear $mm" else mm
            } else if (dominantColor.isNotBlank()) {
                parts += if (vehicleBodyType.isNotBlank() && vehicleBodyType != "Vehicle") {
                    "$dominantColor $vehicleBodyType"
                } else {
                    dominantColor
                }
            }
            estimatedDistanceM?.takeIf { it.isFinite() && it > 0.25 }?.let { d ->
                parts += org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.formatHudDistance(d, useMetric)
            }
            val extras = detectedEntities.count { it.kind == "VEHICLE" || it.kind == "PERSON" }
            if (extras > 1) parts += "${extras}x"
            return parts.joinToString(" · ")
        }
    }

    private var cachedOrtEnv: OrtEnvironment? = null
    private var cachedDetSession: OrtSession? = null
    private var cachedOcrSession: OrtSession? = null
    private var cachedMmrSession: OrtSession? = null
    private var cachedSceneSession: OrtSession? = null
    private var cachedRangefinderSession: OrtSession? = null
    private var cachedDepthSession: OrtSession? = null
    private var cachedDepthRefHfovDeg: Float = 55f
    private var cachedDepthCalA: Double = 0.0323
    private var cachedDepthCalB: Double = 1.993
    private var cachedFaceDetSession: OrtSession? = null
    private var cachedFacePeriSession: OrtSession? = null
    private var cachedOcrConfig: CaptureCvOnnxRunners.OcrConfig = CaptureCvOnnxRunners.OcrConfig()
    private var cachedClasses: List<CaptureCvOnnxRunners.ClassEntry> = emptyList()
    private var cachedMakes: List<String> = emptyList()
    private var cachedBodyTypes: List<String> = emptyList()
    private var cachedMmrInputSize: Int = 224
    private var cachedPackStamp: Long = -1L
    private val livePlateGate = CaptureCvPolicy.LivePlateTemporalGate()

    fun resetLivePlateTemporalGate() {
        livePlateGate.reset()
    }

    fun modelDir(context: Context): File = File(context.applicationContext.filesDir, MODEL_DIR_NAME)

    fun isPackInstalled(context: Context): Boolean {
        val dir = modelDir(context)
        val hasPlateDet = File(dir, FILE_PLATE_DET_V3).isFile || File(dir, FILE_PLATE_DET).isFile
        val hasMmr = File(dir, FILE_VEHICLE_MMR_V3).isFile ||
            File(dir, FILE_VEHICLE_MMR_V2).isFile ||
            File(dir, FILE_VEHICLE_MMR_V1).isFile
        return File(dir, FILE_MANIFEST).isFile &&
            hasPlateDet &&
            File(dir, FILE_PLATE_OCR).isFile &&
            File(dir, FILE_PLATE_OCR_CFG).isFile &&
            hasMmr &&
            File(dir, FILE_VEHICLE_CLASSES).isFile
    }

    fun packVersionLabel(context: Context): String? {
        val f = File(modelDir(context), FILE_MANIFEST)
        if (!f.isFile) return null
        return runCatching {
            JSONObject(f.readText(Charsets.UTF_8)).optString("pack_version").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /** Silently fetches the latest remote `pack_version` from Hub manifest (fast fail offline). */
    fun fetchRemotePackVersion(context: Context): String? = runCatching {
        val base = KokohoHubClient.hubUrl(context).trimEnd('/')
        val bytes = httpGetBytes("$base/v1/models/cv-pack/manifest.json", connectTimeoutMs = 5_000, readTimeoutMs = 8_000)
        JSONObject(String(bytes, Charsets.UTF_8)).optString("pack_version").trim().takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * Dynamically downloads and SHA-256 verifies ALL model & auxiliary files listed in Hub
     * `/v1/models/cv-pack/manifest.json` (supports both `1.6.0-cv1` and full `1.6.0-cv2` packs).
     */
    fun downloadPack(
        context: Context,
        onProgress: (label: String, progressPct: Int) -> Unit = { _, _ -> }
    ): Result<String> = runCatching {
        val base = KokohoHubClient.hubUrl(context).trimEnd('/')
        val manifestUrl = "$base/v1/models/cv-pack/manifest.json"
        onProgress("Fetching CV pack manifest...", 5)
        val manifestBytes = httpGetBytes(manifestUrl)
        val manifestJson = JSONObject(String(manifestBytes, Charsets.UTF_8))
        val models = manifestJson.getJSONObject("models")

        val items = ArrayList<Pair<String, String>>() // (filename, expectedSha256)
        val keys = models.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val obj = models.optJSONObject(k) ?: continue
            val mainFile = obj.optString("file").trim()
            val mainSha = obj.optString("sha256").trim()
            if (mainFile.isNotEmpty() && mainSha.isNotEmpty()) {
                items += mainFile to mainSha
            }
            for ((fKey, sKey) in listOf(
                "config_file" to "config_sha256",
                "classes_file" to "classes_sha256",
                "makes_file" to "makes_sha256",
                "body_types_file" to "body_types_sha256"
            )) {
                val auxFile = obj.optString(fKey).trim()
                val auxSha = obj.optString(sKey).trim()
                if (auxFile.isNotEmpty() && auxSha.isNotEmpty()) {
                    items += auxFile to auxSha
                }
            }
        }
        if (items.isEmpty()) throw IllegalStateException("CV pack manifest listed zero models")

        val dir = modelDir(context)
        val stage = File(dir.parentFile, "${MODEL_DIR_NAME}_staging")
        stage.deleteRecursively()
        stage.mkdirs()

        items.forEachIndexed { idx, (fileName, expectedSha) ->
            val pct = 10 + ((idx * 85) / items.size.coerceAtLeast(1))
            onProgress("Downloading $fileName...", pct)
            val bytes = httpGetBytes("$base/v1/models/cv-pack/$fileName")
            val actualSha = sha256Hex(bytes)
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                throw IllegalStateException("SHA-256 mismatch for $fileName")
            }
            FileOutputStream(File(stage, fileName)).use { it.write(bytes) }
        }
        FileOutputStream(File(stage, FILE_MANIFEST)).use { it.write(manifestBytes) }

        dir.mkdirs()
        stage.listFiles()?.forEach { f ->
            val target = File(dir, f.name)
            if (target.exists()) target.delete()
            if (!f.renameTo(target)) {
                f.copyTo(target, overwrite = true)
                f.delete()
            }
        }
        stage.deleteRecursively()
        resetCachedSessions()
        onProgress("Offline CV pack ready", 100)
        manifestJson.optString("pack_version", "1.6.0-cv2")
    }

    private fun httpGetBytes(
        urlStr: String,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 120_000
    ): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", "Kokoho-Android")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading $urlStr")
            }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString()
    }

    @Synchronized
    fun resetCachedSessions() {
        runCatching { cachedDetSession?.close() }
        runCatching { cachedOcrSession?.close() }
        runCatching { cachedMmrSession?.close() }
        runCatching { cachedSceneSession?.close() }
        runCatching { cachedRangefinderSession?.close() }
        runCatching { cachedDepthSession?.close() }
        runCatching { cachedFaceDetSession?.close() }
        runCatching { cachedFacePeriSession?.close() }
        cachedDetSession = null
        cachedOcrSession = null
        cachedMmrSession = null
        cachedSceneSession = null
        cachedRangefinderSession = null
        cachedDepthSession = null
        cachedDepthRefHfovDeg = 55f
        cachedFaceDetSession = null
        cachedFacePeriSession = null
        cachedClasses = emptyList()
        cachedMakes = emptyList()
        cachedBodyTypes = emptyList()
        cachedPackStamp = -1L
        livePlateGate.reset()
    }

    fun focalLengthPx(imageWidthPx: Int, effectiveHfovDeg: Float): Double {
        val w = imageWidthPx.coerceAtLeast(64).toDouble()
        val halfRad = Math.toRadians(effectiveHfovDeg.toDouble().coerceIn(4.0, 125.0) * 0.5)
        return w / (2.0 * tan(halfRad).coerceAtLeast(1e-4))
    }

    /** Pinhole metric distance from US plate pixel width (0.3048 m), supporting point-blank 1-4 ft shots. */
    fun estimatePlateDistanceM(plateWidthPx: Double, focalLengthPx: Double): Double =
        ((US_PLATE_WIDTH_M * focalLengthPx) / plateWidthPx.coerceAtLeast(8.0)).coerceIn(0.35, 90.0)

    fun stripExifAndCompressJpeg(
        rawJpegBytes: ByteArray,
        maxDim: Int = 1600,
        quality: Int = 82
    ): Pair<ByteArray, Bitmap> {
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(rawJpegBytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawJpegBytes, 0, rawJpegBytes.size, bounds)
        var sample = 1
        while ((bounds.outWidth / sample) > maxDim * 2 || (bounds.outHeight / sample) > maxDim * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(rawJpegBytes, 0, rawJpegBytes.size, opts)
            ?: throw IllegalArgumentException("Unable to decode captured JPEG")

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        }
        val longest = max(decoded.width, decoded.height)
        if (longest > maxDim) {
            val scale = maxDim.toFloat() / longest.toFloat()
            matrix.postScale(scale, scale)
        }
        val cleanBmp = if (!matrix.isIdentity) {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
        val baos = ByteArrayOutputStream()
        cleanBmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(55, 95), baos)
        return baos.toByteArray() to cleanBmp
    }

    fun estimateDominantBodyColor(bitmap: Bitmap): String =
        CaptureCvPolicy.estimateDominantBodyColorShadeAware(bitmap)

    fun computeFallbackVisualEmbedding(bitmap: Bitmap): FloatArray {
        val small = Bitmap.createScaledBitmap(bitmap, 16, 16, true)
        val out = FloatArray(128)
        var idx = 0
        for (by in 0 until 4) {
            for (bx in 0 until 4) {
                var rSum = 0f; var gSum = 0f; var bSum = 0f
                var lumSq = 0f; var lumSum = 0f
                for (dy in 0 until 4) {
                    for (dx in 0 until 4) {
                        val px = small.getPixel(bx * 4 + dx, by * 4 + dy)
                        val r = Color.red(px) / 255f
                        val g = Color.green(px) / 255f
                        val b = Color.blue(px) / 255f
                        val l = 0.299f * r + 0.587f * g + 0.114f * b
                        rSum += r; gSum += g; bSum += b
                        lumSum += l; lumSq += l * l
                    }
                }
                val n = 16f
                val meanR = rSum / n; val meanG = gSum / n; val meanB = bSum / n
                val meanL = lumSum / n
                val varL = (lumSq / n - meanL * meanL).coerceAtLeast(0f)
                out[idx++] = meanR - 0.5f
                out[idx++] = meanG - 0.5f
                out[idx++] = meanB - 0.5f
                out[idx++] = meanR - meanB
                out[idx++] = meanG - meanL
                out[idx++] = sqrt(varL)
                out[idx++] = meanL - 0.5f
                out[idx++] = (meanR - meanG) * 0.5f
            }
        }
        if (small !== bitmap) small.recycle()
        return l2Normalize(out)
    }

    fun l2Normalize(vec: FloatArray): FloatArray {
        var sq = 0.0
        for (v in vec) sq += v * v
        val norm = sqrt(sq).toFloat().coerceAtLeast(1e-6f)
        return FloatArray(vec.size) { i -> vec[i] / norm }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na * nb)
        return if (denom > 1e-9) (dot / denom).toFloat() else 0f
    }

    fun encodeEmbeddingBase64(vec: FloatArray): String {
        val bb = ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in vec) bb.putFloat(v)
        return Base64.encodeToString(bb.array(), Base64.NO_WRAP)
    }

    fun decodeEmbeddingBase64(b64: String?): FloatArray? {
        if (b64.isNullOrBlank()) return null
        return runCatching {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            if (bytes.size % 4 != 0 || bytes.isEmpty()) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            FloatArray(bytes.size / 4) { bb.float }
        }.getOrNull()
    }

    @Synchronized
    private fun ensureOnnxSessions(context: Context): Boolean {
        if (!isPackInstalled(context)) return false
        val dir = modelDir(context)
        val stamp = File(dir, FILE_MANIFEST).lastModified()
        if (cachedDetSession != null && cachedOcrSession != null && cachedMmrSession != null && stamp == cachedPackStamp) {
            return true
        }
        return runCatching {
            resetCachedSessions()
            val env = cachedOrtEnv ?: OrtEnvironment.getEnvironment().also { cachedOrtEnv = it }
            val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }

            val plateDetFile = File(dir, FILE_PLATE_DET_V3).takeIf { it.isFile } ?: File(dir, FILE_PLATE_DET)
            cachedDetSession = env.createSession(plateDetFile.absolutePath, opts)
            cachedOcrSession = env.createSession(File(dir, FILE_PLATE_OCR).absolutePath, opts)
            val mmrFile = File(dir, FILE_VEHICLE_MMR_V3).takeIf { it.isFile }
                ?: File(dir, FILE_VEHICLE_MMR_V2).takeIf { it.isFile }
                ?: File(dir, FILE_VEHICLE_MMR_V1)
            cachedMmrSession = env.createSession(mmrFile.absolutePath, opts)
            val mmrInfo = cachedMmrSession?.inputInfo?.values?.firstOrNull()?.info as? TensorInfo
            cachedMmrInputSize = mmrInfo?.shape?.getOrNull(2)?.toInt()?.takeIf { it in 128..384 } ?: 224

            File(dir, FILE_SCENE_DET).takeIf { it.isFile }?.let {
                cachedSceneSession = runCatching { env.createSession(it.absolutePath, opts) }.getOrNull()
            }
            File(dir, FILE_RANGEFINDER).takeIf { it.isFile }?.let {
                cachedRangefinderSession = runCatching { env.createSession(it.absolutePath, opts) }.getOrNull()
            }
            File(dir, FILE_DEPTH_METRIC).takeIf { it.isFile }?.let {
                cachedDepthSession = runCatching { env.createSession(it.absolutePath, opts) }.getOrNull()
            }
            File(dir, FILE_FACE_DET).takeIf { it.isFile }?.let {
                cachedFaceDetSession = runCatching { env.createSession(it.absolutePath, opts) }.getOrNull()
            }
            File(dir, FILE_FACE_PERI).takeIf { it.isFile }?.let {
                cachedFacePeriSession = runCatching { env.createSession(it.absolutePath, opts) }.getOrNull()
            }
            val manifestJson = runCatching {
                JSONObject(File(dir, FILE_MANIFEST).readText(Charsets.UTF_8))
            }.getOrNull()
            val depthMeta = manifestJson?.optJSONObject("models")?.optJSONObject("depth_metric")
            cachedDepthRefHfovDeg = depthMeta
                ?.optDouble("ref_hfov_deg", 55.0)
                ?.takeIf { it.isFinite() && it >= 0.0 }
                ?.toFloat()
                ?: 55f
            cachedDepthCalA = depthMeta
                ?.optDouble("cal_a", 0.0323)
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?: 0.0323
            cachedDepthCalB = depthMeta
                ?.optDouble("cal_b", 1.993)
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?: 1.993

            val cfgJson = JSONObject(File(dir, FILE_PLATE_OCR_CFG).readText(Charsets.UTF_8))
            cachedOcrConfig = CaptureCvOnnxRunners.OcrConfig(
                imgHeight = cfgJson.optInt("img_height", 64),
                imgWidth = cfgJson.optInt("img_width", 128),
                maxPlateSlots = cfgJson.optInt("max_plate_slots", 9),
                alphabet = cfgJson.optString("alphabet", "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_"),
                padChar = cfgJson.optString("pad_char", "_").firstOrNull() ?: '_'
            )
            cachedClasses = File(dir, FILE_VEHICLE_CLASSES).readLines(Charsets.UTF_8)
                .mapNotNull { line ->
                    val parts = line.split('|')
                    if (parts.size >= 4) {
                        CaptureCvOnnxRunners.ClassEntry(
                            make = parts[0].trim(),
                            model = parts[1].trim(),
                            year = parts[2].trim(),
                            bodyType = parts[3].trim(),
                            lengthM = parts.getOrNull(4)?.toDoubleOrNull() ?: 4.85,
                            widthM = parts.getOrNull(5)?.toDoubleOrNull() ?: 1.92,
                            heightM = parts.getOrNull(6)?.toDoubleOrNull() ?: 1.65
                        )
                    } else null
                }
            cachedMakes = File(dir, FILE_VEHICLE_MAKES).takeIf { it.isFile }
                ?.readLines(Charsets.UTF_8)
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()
            val bodyTypesFileName = manifestJson?.optJSONObject("models")
                ?.optJSONObject("vehicle_mmr")
                ?.optString("body_types_file")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: FILE_VEHICLE_BODY_TYPES
            cachedBodyTypes = File(dir, bodyTypesFileName).takeIf { it.isFile }
                ?.readLines(Charsets.UTF_8)
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()
            cachedPackStamp = stamp
            true
        }.getOrDefault(false)
    }

    /**
     * Lightweight live viewfinder analyzer for `CameraX ImageAnalysis` HUD boxes + metric rangefinder.
     */
    fun analyzeLivePreviewFrame(
        context: Context,
        bitmap: Bitmap,
        effectiveHfovDeg: Float
    ): List<org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.LiveBox> =
        analyzeLivePreviewFrameDetailed(context, bitmap, effectiveHfovDeg).boxes

    /**
     * Full live viewfinder pass:
     * 1. Runs `scene_detector` (YOLOX-Nano) upright first.
     * 2. Runs optional `depth_metric_int8.onnx` for center 8% crosshair median + lower-30% box depth.
     * 3. Runs two-stage Vehicle-ROI ALPR cascade (+ strict close-up tailgate fallback) + 2-frame
     *    temporal persistence filter with live OCR plate text.
     */
    fun analyzeLivePreviewFrameDetailed(
        context: Context,
        bitmap: Bitmap,
        effectiveHfovDeg: Float
    ): LiveFrameResult {
        if (!ensureOnnxSessions(context)) return LiveFrameResult(emptyList(), null)
        val env = cachedOrtEnv ?: return LiveFrameResult(emptyList(), null)
        val w = bitmap.width.coerceAtLeast(1).toFloat()
        val h = bitmap.height.coerceAtLeast(1).toFloat()
        val fPx = focalLengthPx(bitmap.width, effectiveHfovDeg)
        val out = ArrayList<org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.LiveBox>()

        val depthMap = cachedDepthSession?.let { depthSess ->
            runCatching {
                CaptureCvOnnxRunners.runMetricDepth(env, depthSess, bitmap, effectiveHfovDeg, cachedDepthRefHfovDeg)
            }.getOrNull()
        }
        var centerDistanceM: Double? = depthMap?.let { dm ->
            CaptureCvPolicy.sampleCenterPatchMedianM(
                dm.data,
                dm.width,
                dm.height,
                dm.depthScale,
                cachedDepthCalA,
                cachedDepthCalB
            )
        }

        // Stage 1: Upright scene detector first
        val sceneObjs = cachedSceneSession?.let { sceneSess ->
            runCatching { CaptureCvOnnxRunners.detectSceneObjects(env, sceneSess, bitmap) }.getOrDefault(emptyList())
        }.orEmpty()

        for (o in sceneObjs.take(6)) {
            val x1n = (o.x1 / w).coerceIn(0f, 1f)
            val y1n = (o.y1 / h).coerceIn(0f, 1f)
            val x2n = (o.x2 / w).coerceIn(0f, 1f)
            val y2n = (o.y2 / h).coerceIn(0f, 1f)
            val depthDist = depthMap?.let { dm ->
                CaptureCvPolicy.sampleBoxInteriorMedianM(
                    dm.data,
                    dm.width,
                    dm.height,
                    x1n,
                    y1n,
                    x2n,
                    y2n,
                    dm.depthScale,
                    cachedDepthCalA,
                    cachedDepthCalB,
                    dm.cropX0Norm,
                    dm.cropY0Norm,
                    dm.cropWNorm,
                    dm.cropHNorm
                )
            }
            val distM = depthDist ?: cachedRangefinderSession?.let { rfSess ->
                runCatching { CaptureCvOnnxRunners.predictRangefinder(env, rfSess, bitmap, o, fPx).first }.getOrNull()
            }
            val lbl = when (o.kind) {
                "PERSON" -> "Person"
                "AIRCRAFT" -> "Aircraft"
                else -> if (o.cocoClass == 5 || o.cocoClass == 7) "Truck/Van" else "Vehicle"
            }
            out += org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.LiveBox(
                x1Norm = x1n,
                y1Norm = y1n,
                x2Norm = x2n,
                y2Norm = y2n,
                kind = o.kind,
                label = lbl,
                distanceM = distM
            )
        }

        // Stage 2: Two-stage Vehicle-ROI ALPR cascade (+ strict close-up tailgate exception)
        cachedDetSession?.let { plateDet ->
            val ocrSess = cachedOcrSession
            val vehicleBoxes = sceneObjs.filter { it.kind == "VEHICLE" }
            val hasAnyPerson = sceneObjs.any { it.kind == "PERSON" }
            val rawPlateCands = ArrayList<CaptureCvPolicy.LivePlateCandidate>()

            if (vehicleBoxes.isNotEmpty()) {
                for (veh in vehicleBoxes.take(4)) {
                    val cropRect = CaptureCvPolicy.cropRectWithMargin(
                        bitmap.width,
                        bitmap.height,
                        veh.x1.toInt(),
                        veh.y1.toInt(),
                        veh.x2.toInt(),
                        veh.y2.toInt(),
                        0.06f,
                        0.06f
                    )
                    val crop = Bitmap.createBitmap(bitmap, cropRect.left, cropRect.top, cropRect.width(), cropRect.height())
                    val localPb = runCatching { CaptureCvOnnxRunners.detectPlateBox(env, plateDet, crop) }.getOrNull()
                    if (crop !== bitmap) crop.recycle()
                    if (localPb != null) {
                        val gx1 = (cropRect.left + localPb.x1).coerceIn(0, bitmap.width - 2)
                        val gy1 = (cropRect.top + localPb.y1).coerceIn(0, bitmap.height - 2)
                        val gx2 = (cropRect.left + localPb.x2).coerceIn(gx1 + 2, bitmap.width)
                        val gy2 = (cropRect.top + localPb.y2).coerceIn(gy1 + 2, bitmap.height)
                        if (CaptureCvPolicy.isValidVehicleRoiPlate(gx1, gy1, gx2, gy2, localPb.score)) {
                            var txt = ""
                            var conf = 0f
                            if (ocrSess != null) {
                                val pCrop = CaptureCvOnnxRunners.cropWithMargin(bitmap, gx1, gy1, gx2, gy2, 0.08f, 0.10f)
                                val pair = runCatching { CaptureCvOnnxRunners.runPlateOcr(env, ocrSess, cachedOcrConfig, pCrop) }.getOrNull()
                                if (pCrop !== bitmap) pCrop.recycle()
                                if (pair != null && pair.first.length in 4..8 && pair.second >= 0.50f) {
                                    txt = pair.first
                                    conf = pair.second
                                }
                            }
                            val pw = (gx2 - gx1).coerceAtLeast(1).toDouble()
                            val dPlate = estimatePlateDistanceM(pw, fPx)
                            rawPlateCands += CaptureCvPolicy.LivePlateCandidate(
                                x1Norm = (gx1 / w).coerceIn(0f, 1f),
                                y1Norm = (gy1 / h).coerceIn(0f, 1f),
                                x2Norm = (gx2 / w).coerceIn(0f, 1f),
                                y2Norm = (gy2 / h).coerceIn(0f, 1f),
                                score = localPb.score,
                                plateText = txt,
                                ocrConfidence = conf,
                                distanceM = dPlate
                            )
                        }
                    }
                }
            } else if (cachedSceneSession != null) {
                // Close-up tailgate exception (2-4 ft behind bumper, zero PERSON boxes)
                if (!hasAnyPerson && ocrSess != null) {
                    val pb = runCatching { CaptureCvOnnxRunners.detectPlateBox(env, plateDet, bitmap) }.getOrNull()
                    if (pb != null) {
                        val pCrop = CaptureCvOnnxRunners.cropWithMargin(bitmap, pb.x1, pb.y1, pb.x2, pb.y2, 0.08f, 0.10f)
                        val pair = runCatching { CaptureCvOnnxRunners.runPlateOcr(env, ocrSess, cachedOcrConfig, pCrop) }.getOrNull()
                        if (pCrop !== bitmap) pCrop.recycle()
                        val txt = pair?.first.orEmpty()
                        val conf = pair?.second ?: 0f
                        if (CaptureCvPolicy.isValidCloseUpTailgatePlate(
                                pb.x1, pb.y1, pb.x2, pb.y2, pb.score,
                                bitmap.width, hasAnyVehicle = false, hasAnyPerson = false,
                                ocrText = txt, ocrConf = conf
                            )
                        ) {
                            val pw = (pb.x2 - pb.x1).coerceAtLeast(1).toDouble()
                            rawPlateCands += CaptureCvPolicy.LivePlateCandidate(
                                x1Norm = (pb.x1 / w).coerceIn(0f, 1f),
                                y1Norm = (pb.y1 / h).coerceIn(0f, 1f),
                                x2Norm = (pb.x2 / w).coerceIn(0f, 1f),
                                y2Norm = (pb.y2 / h).coerceIn(0f, 1f),
                                score = pb.score,
                                plateText = txt,
                                ocrConfidence = conf,
                                distanceM = estimatePlateDistanceM(pw, fPx)
                            )
                        }
                    }
                }
            } else {
                // Legacy cv1 fallback when scene_detector is absent
                val pb = runCatching { CaptureCvOnnxRunners.detectPlateBox(env, plateDet, bitmap) }.getOrNull()
                if (pb != null && CaptureCvPolicy.isValidVehicleRoiPlate(pb.x1, pb.y1, pb.x2, pb.y2, pb.score)) {
                    var txt = ""
                    var conf = 0f
                    if (ocrSess != null) {
                        val pCrop = CaptureCvOnnxRunners.cropWithMargin(bitmap, pb.x1, pb.y1, pb.x2, pb.y2, 0.08f, 0.10f)
                        val pair = runCatching { CaptureCvOnnxRunners.runPlateOcr(env, ocrSess, cachedOcrConfig, pCrop) }.getOrNull()
                        if (pCrop !== bitmap) pCrop.recycle()
                        if (pair != null && pair.first.length in 4..8 && pair.second >= 0.55f) {
                            txt = pair.first
                            conf = pair.second
                        }
                    }
                    val pw = (pb.x2 - pb.x1).coerceAtLeast(1).toDouble()
                    rawPlateCands += CaptureCvPolicy.LivePlateCandidate(
                        x1Norm = (pb.x1 / w).coerceIn(0f, 1f),
                        y1Norm = (pb.y1 / h).coerceIn(0f, 1f),
                        x2Norm = (pb.x2 / w).coerceIn(0f, 1f),
                        y2Norm = (pb.y2 / h).coerceIn(0f, 1f),
                        score = pb.score,
                        plateText = txt,
                        ocrConfidence = conf,
                        distanceM = estimatePlateDistanceM(pw, fPx)
                    )
                }
            }

            val persistedPlates = livePlateGate.filter(rawPlateCands)
            for (pl in persistedPlates) {
                val pillLabel = if (pl.plateText.length in 4..8 && pl.ocrConfidence >= 0.55f) {
                    pl.plateText
                } else {
                    "Plate"
                }
                out += org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.LiveBox(
                    x1Norm = pl.x1Norm,
                    y1Norm = pl.y1Norm,
                    x2Norm = pl.x2Norm,
                    y2Norm = pl.y2Norm,
                    kind = "PLATE",
                    label = pillLabel,
                    distanceM = pl.distanceM
                )
            }
        }

        // Fallback center distance when depth_metric_int8.onnx is not yet installed:
        // populate whenever a detected vehicle/person/plate box overlaps center reticle (0.5, 0.5)
        if (centerDistanceM == null) {
            centerDistanceM = org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.resolveCenterDistanceM(
                explicitCenterDistanceM = null,
                boxes = out,
                frameW = bitmap.width,
                frameH = bitmap.height,
                viewW = bitmap.width.toFloat(),
                viewH = bitmap.height.toFloat()
            )
        }
        return LiveFrameResult(out, centerDistanceM)
    }

    /**
     * Returns false for pitch-black / lens-covered / flat blank frames so downstream CV models
     * never hallucinate a vehicle make/model/color from softmax bias terms.
     */
    fun hasUsableVisualSignal(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8) return false
        val x0 = (w * 0.1f).toInt()
        val y0 = (h * 0.1f).toInt()
        val x1 = (w * 0.9f).toInt().coerceAtLeast(x0 + 1)
        val y1 = (h * 0.9f).toInt().coerceAtLeast(y0 + 1)
        val steps = 16
        var n = 0
        var sum = 0.0
        var sumSq = 0.0
        var maxLuma = 0.0
        for (gy in 0 until steps) {
            val y = y0 + ((y1 - y0) * gy) / steps
            for (gx in 0 until steps) {
                val x = x0 + ((x1 - x0) * gx) / steps
                val c = bitmap.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1))
                val luma = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                sum += luma
                sumSq += luma * luma
                if (luma > maxLuma) maxLuma = luma
                n++
            }
        }
        if (n == 0) return false
        val mean = sum / n
        val variance = (sumSq / n - mean * mean).coerceAtLeast(0.0)
        val std = kotlin.math.sqrt(variance)
        // Reject near-black / covered-lens frames with negligible contrast.
        return !(maxLuma < 24.0 && std < 6.0) && !(mean < 6.0 && std < 5.0)
    }

    /**
     * Full multi-entity offline Capture CV pipeline on a captured shutter [bitmap].
     */
    fun analyzeBitmap(
        context: Context,
        bitmap: Bitmap,
        effectiveHfovDeg: Float = 62f
    ): CaptureCvResult {
        val usableSignal = hasUsableVisualSignal(bitmap)
        val color = if (usableSignal) estimateDominantBodyColor(bitmap) else ""
        var plateText = ""
        var plateConf = 0f
        var plateWidthPx: Double? = null
        var make = ""
        var model = ""
        var year = ""
        var bodyType = ""
        var mmrConf = 0f
        var makeConf = 0f
        var estDistM: Double? = null
        var estDistSigM: Double? = null
        var topPreds: List<MmrPrediction> = emptyList()
        var emb: FloatArray? = null
        var periEmb: FloatArray? = null
        var usedOnnx = false
        val detectedEntities = ArrayList<DetectedFrameEntity>()

        val w = bitmap.width.coerceAtLeast(1).toFloat()
        val h = bitmap.height.coerceAtLeast(1).toFloat()
        val fPx = focalLengthPx(bitmap.width, effectiveHfovDeg)

        if (usableSignal && ensureOnnxSessions(context)) {
            val env = cachedOrtEnv
            val det = cachedDetSession
            val ocr = cachedOcrSession
            val mmr = cachedMmrSession
            if (env != null && det != null && ocr != null && mmr != null) {
                usedOnnx = true

                // Stage 1: Upright multi-entity Scene Detector + optional dense metric depth
                val sceneObjs = cachedSceneSession?.let { s ->
                    runCatching { CaptureCvOnnxRunners.detectSceneObjects(env, s, bitmap) }.getOrDefault(emptyList())
                }.orEmpty()
                val depthMap = cachedDepthSession?.let { depthSess ->
                    runCatching {
                        CaptureCvOnnxRunners.runMetricDepth(env, depthSess, bitmap, effectiveHfovDeg, cachedDepthRefHfovDeg)
                    }.getOrNull()
                }
                val hasSceneModel = cachedSceneSession != null
                val hasAnyPerson = sceneObjs.any { it.kind == "PERSON" }

                var plateIdx = 0
                fun recordPlateCandidate(
                    gx1: Int,
                    gy1: Int,
                    gx2: Int,
                    gy2: Int,
                    detScore: Float,
                    parentDetId: String?,
                    txt: String,
                    conf: Float
                ) {
                    val pw = (gx2 - gx1).coerceAtLeast(1).toDouble()
                    val dPlate = estimatePlateDistanceM(pw, fPx)
                    val cleanTxt = if (txt.length in 4..8 && conf >= 0.42f) txt else ""
                    val cleanConf = if (cleanTxt.isNotEmpty()) conf else 0f
                    detectedEntities += DetectedFrameEntity(
                        detId = "pl-${plateIdx++}",
                        kind = "PLATE",
                        x1Norm = (gx1 / w).coerceIn(0f, 1f),
                        y1Norm = (gy1 / h).coerceIn(0f, 1f),
                        x2Norm = (gx2 / w).coerceIn(0f, 1f),
                        y2Norm = (gy2 / h).coerceIn(0f, 1f),
                        confidence = detScore,
                        parentDetId = parentDetId,
                        rangefinderM = dPlate,
                        rangefinderSigmaM = max(0.35, dPlate * 0.18),
                        plateWidthPx = pw,
                        plateText = cleanTxt,
                        plateConfidence = cleanConf
                    )
                    if (cleanConf > plateConf || (plateText.isBlank() && plateWidthPx == null)) {
                        if (cleanTxt.isNotBlank()) {
                            plateText = cleanTxt
                            plateConf = cleanConf
                        }
                        plateWidthPx = pw
                        estDistM = dPlate
                        estDistSigM = max(0.35, dPlate * 0.18)
                    }
                }

                // Stage 2: Per-entity MMR + Vehicle-ROI ALPR cascade
                var vehIdx = 0
                var personIdx = 0
                var airIdx = 0
                var bestVehicleArea = 0f
                var primaryVehicleColor = ""
                if (sceneObjs.isNotEmpty()) {
                    for (o in sceneObjs.take(8)) {
                        val x1n = (o.x1 / w).coerceIn(0f, 1f)
                        val y1n = (o.y1 / h).coerceIn(0f, 1f)
                        val x2n = (o.x2 / w).coerceIn(0f, 1f)
                        val y2n = (o.y2 / h).coerceIn(0f, 1f)
                        val depthDist = depthMap?.let { dm ->
                            CaptureCvPolicy.sampleBoxInteriorMedianM(
                                dm.data,
                                dm.width,
                                dm.height,
                                x1n,
                                y1n,
                                x2n,
                                y2n,
                                dm.depthScale,
                                cachedDepthCalA,
                                cachedDepthCalB,
                                dm.cropX0Norm,
                                dm.cropY0Norm,
                                dm.cropWNorm,
                                dm.cropHNorm
                            )
                        }
                        val rfPred = if (depthDist != null) {
                            depthDist to max(0.4, depthDist * 0.15)
                        } else {
                            cachedRangefinderSession?.let { rfSess ->
                                runCatching { CaptureCvOnnxRunners.predictRangefinder(env, rfSess, bitmap, o, fPx) }.getOrNull()
                            }
                        }
                        when (o.kind) {
                            "VEHICLE" -> {
                                val cropRect = CaptureCvPolicy.cropRectWithMargin(
                                    bitmap.width,
                                    bitmap.height,
                                    o.x1.toInt(),
                                    o.y1.toInt(),
                                    o.x2.toInt(),
                                    o.y2.toInt(),
                                    0.06f,
                                    0.06f
                                )
                                val crop = Bitmap.createBitmap(bitmap, cropRect.left, cropRect.top, cropRect.width(), cropRect.height())
                                val vehColor = estimateDominantBodyColor(crop)
                                val mmrRes = runCatching {
                                    CaptureCvOnnxRunners.runVehicleMmr(
                                        env, mmr, cachedMmrInputSize, cachedClasses, cachedMakes, cachedBodyTypes, crop
                                    )
                                }.getOrNull()
                                val localPb = runCatching { CaptureCvOnnxRunners.detectPlateBox(env, det, crop) }.getOrNull()
                                if (crop !== bitmap) crop.recycle()

                                val decision = CaptureCvPolicy.resolveHierarchicalMmrDecision(
                                    preds = mmrRes?.preds.orEmpty(),
                                    makeConf = mmrRes?.makeConfidence ?: 0f,
                                    bestMake = mmrRes?.bestMake.orEmpty(),
                                    bodyConf = mmrRes?.bodyConfidence ?: 0f,
                                    bestBodyType = mmrRes?.bestBodyType.orEmpty(),
                                    yoloxCocoClass = o.cocoClass
                                )
                                if (decision.rejectedAsBackground) continue

                                val detId = "veh-${vehIdx++}"
                                var vehPlateText = ""
                                var vehPlateConf = 0f
                                var vehPlateWidthPx: Double? = null
                                if (localPb != null) {
                                    val gx1 = (cropRect.left + localPb.x1).coerceIn(0, bitmap.width - 2)
                                    val gy1 = (cropRect.top + localPb.y1).coerceIn(0, bitmap.height - 2)
                                    val gx2 = (cropRect.left + localPb.x2).coerceIn(gx1 + 2, bitmap.width)
                                    val gy2 = (cropRect.top + localPb.y2).coerceIn(gy1 + 2, bitmap.height)
                                    if (CaptureCvPolicy.isValidVehicleRoiPlate(gx1, gy1, gx2, gy2, localPb.score)) {
                                        val pCrop = CaptureCvOnnxRunners.cropWithMargin(bitmap, gx1, gy1, gx2, gy2, 0.08f, 0.10f)
                                        val (txt, conf) = runCatching {
                                            CaptureCvOnnxRunners.runPlateOcr(env, ocr, cachedOcrConfig, pCrop)
                                        }.getOrDefault("" to 0f)
                                        if (pCrop !== bitmap) pCrop.recycle()
                                        recordPlateCandidate(gx1, gy1, gx2, gy2, localPb.score, detId, txt, conf)
                                        if (txt.length in 4..8 && conf >= 0.42f) {
                                            vehPlateText = txt
                                            vehPlateConf = conf
                                        }
                                        vehPlateWidthPx = (gx2 - gx1).coerceAtLeast(1).toDouble()
                                    }
                                }

                                val ent = DetectedFrameEntity(
                                    detId = detId,
                                    kind = "VEHICLE",
                                    x1Norm = x1n,
                                    y1Norm = y1n,
                                    x2Norm = x2n,
                                    y2Norm = y2n,
                                    confidence = o.score,
                                    rangefinderM = rfPred?.first,
                                    rangefinderSigmaM = rfPred?.second,
                                    plateWidthPx = vehPlateWidthPx,
                                    plateText = vehPlateText,
                                    plateConfidence = vehPlateConf,
                                    vehicleMake = decision.make,
                                    vehicleModel = decision.model,
                                    vehicleYearRange = decision.year,
                                    vehicleYearEst = if (decision.year.isNotBlank()) mmrRes?.yearEst else null,
                                    vehicleBodyType = decision.bodyType,
                                    vehicleColor = vehColor,
                                    vehicleWidthM = decision.widthM,
                                    mmrConfidence = decision.mmrConfidence,
                                    makeConfidence = decision.makeConfidence,
                                    embedding128 = mmrRes?.embedding
                                )
                                detectedEntities += ent
                                val area = (x2n - x1n) * (y2n - y1n)
                                if (area > bestVehicleArea && vehColor.isNotBlank()) {
                                    bestVehicleArea = area
                                    primaryVehicleColor = vehColor
                                }
                                val shouldPromote = (decision.make.isNotBlank() && (make.isBlank() || decision.mmrConfidence > mmrConf)) ||
                                    (make.isBlank() && bodyType.isBlank() && decision.bodyType.isNotBlank())
                                if (shouldPromote) {
                                    make = decision.make
                                    model = decision.model
                                    year = decision.year
                                    bodyType = decision.bodyType
                                    mmrConf = decision.mmrConfidence
                                    makeConf = decision.makeConfidence
                                    topPreds = mmrRes?.preds.orEmpty()
                                    emb = mmrRes?.embedding
                                    if (rfPred != null && estDistM == null) {
                                        estDistM = rfPred.first
                                        estDistSigM = rfPred.second
                                    }
                                }
                            }
                            "PERSON" -> {
                                val detId = "per-${personIdx++}"
                                var pFull: FloatArray? = null
                                var pPeri: FloatArray? = null
                                cachedFacePeriSession?.let { fpSess ->
                                    runCatching {
                                        val headCrop = CaptureCvOnnxRunners.cropUpperHeadRegion(bitmap, o)
                                        val pair = CaptureCvOnnxRunners.runFacePeriocular(env, fpSess, headCrop)
                                        if (headCrop !== bitmap) headCrop.recycle()
                                        pFull = pair.first
                                        pPeri = pair.second
                                        if (periEmb == null) periEmb = pPeri
                                    }
                                }
                                detectedEntities += DetectedFrameEntity(
                                    detId = detId,
                                    kind = "PERSON",
                                    x1Norm = x1n,
                                    y1Norm = y1n,
                                    x2Norm = x2n,
                                    y2Norm = y2n,
                                    confidence = o.score,
                                    rangefinderM = rfPred?.first,
                                    rangefinderSigmaM = rfPred?.second,
                                    embedding128 = pFull,
                                    periocularEmbedding128 = pPeri
                                )
                            }
                            "AIRCRAFT" -> {
                                detectedEntities += DetectedFrameEntity(
                                    detId = "air-${airIdx++}",
                                    kind = "AIRCRAFT",
                                    x1Norm = x1n,
                                    y1Norm = y1n,
                                    x2Norm = x2n,
                                    y2Norm = y2n,
                                    confidence = o.score
                                )
                            }
                        }
                    }
                }

                // Close-up tailgate exception (when YOLOX finds no VEHICLE and no PERSON) or legacy cv1 ALPR
                val hasAnyVehicle = sceneObjs.any { it.kind == "VEHICLE" }
                if (!hasAnyVehicle) {
                    runCatching {
                        if (hasSceneModel) {
                            if (!hasAnyPerson) {
                                val pb = CaptureCvOnnxRunners.detectPlateBox(env, det, bitmap)
                                if (pb != null) {
                                    val pCrop = CaptureCvOnnxRunners.cropWithMargin(bitmap, pb.x1, pb.y1, pb.x2, pb.y2, 0.08f, 0.10f)
                                    val (txt, conf) = CaptureCvOnnxRunners.runPlateOcr(env, ocr, cachedOcrConfig, pCrop)
                                    if (pCrop !== bitmap) pCrop.recycle()
                                    if (CaptureCvPolicy.isValidCloseUpTailgatePlate(
                                            pb.x1, pb.y1, pb.x2, pb.y2, pb.score,
                                            bitmap.width, hasAnyVehicle = false, hasAnyPerson = false,
                                            ocrText = txt, ocrConf = conf
                                        )
                                    ) {
                                        recordPlateCandidate(pb.x1, pb.y1, pb.x2, pb.y2, pb.score, null, txt, conf)
                                    }
                                }
                            }
                        } else {
                            val pb = CaptureCvOnnxRunners.detectPlateBox(env, det, bitmap)
                            if (pb != null && CaptureCvPolicy.isValidVehicleRoiPlate(pb.x1, pb.y1, pb.x2, pb.y2, pb.score)) {
                                val pCrop = CaptureCvOnnxRunners.cropWithMargin(bitmap, pb.x1, pb.y1, pb.x2, pb.y2, 0.08f, 0.10f)
                                val (txt, conf) = CaptureCvOnnxRunners.runPlateOcr(env, ocr, cachedOcrConfig, pCrop)
                                if (pCrop !== bitmap) pCrop.recycle()
                                recordPlateCandidate(pb.x1, pb.y1, pb.x2, pb.y2, pb.score, null, txt, conf)
                            }
                        }
                    }
                }

                // Fallback full-frame MMR only when scene detector is absent (cv1), a verified plate was
                // detected on a close-up tailgate, or scene is empty of persons, gated by hierarchical abstention.
                val allowFullFrameMmr = make.isBlank() && (
                    !hasSceneModel ||
                        plateText.isNotBlank() ||
                        (sceneObjs.isEmpty() && !hasAnyPerson)
                    )
                if (allowFullFrameMmr) {
                    runCatching {
                        val mmrRes = CaptureCvOnnxRunners.runVehicleMmr(
                            env, mmr, cachedMmrInputSize, cachedClasses, cachedMakes, cachedBodyTypes, bitmap
                        )
                        topPreds = mmrRes.preds
                        emb = mmrRes.embedding
                        val decision = CaptureCvPolicy.resolveHierarchicalMmrDecision(
                            preds = mmrRes.preds,
                            makeConf = mmrRes.makeConfidence,
                            bestMake = mmrRes.bestMake,
                            bodyConf = mmrRes.bodyConfidence,
                            bestBodyType = mmrRes.bestBodyType,
                            yoloxCocoClass = null
                        )
                        if (!decision.rejectedAsBackground) {
                            make = decision.make
                            model = decision.model
                            year = decision.year
                            bodyType = decision.bodyType
                            mmrConf = decision.mmrConfidence
                            makeConf = decision.makeConfidence
                        }
                        if ((make.isNotBlank() || plateText.isNotBlank()) &&
                            detectedEntities.none { it.kind == "VEHICLE" }
                        ) {
                            detectedEntities += DetectedFrameEntity(
                                detId = "veh-full",
                                kind = "VEHICLE",
                                x1Norm = 0.08f,
                                y1Norm = 0.12f,
                                x2Norm = 0.92f,
                                y2Norm = 0.88f,
                                confidence = mmrConf.coerceAtLeast(plateConf).coerceAtLeast(0.5f),
                                plateWidthPx = plateWidthPx,
                                plateText = plateText,
                                plateConfidence = plateConf,
                                vehicleMake = make,
                                vehicleModel = model,
                                vehicleYearRange = year,
                                vehicleYearEst = if (year.isNotBlank()) mmrRes.yearEst else null,
                                vehicleBodyType = bodyType,
                                vehicleColor = primaryVehicleColor.ifBlank { color },
                                vehicleWidthM = decision.widthM,
                                mmrConfidence = mmrConf,
                                makeConfidence = makeConf,
                                embedding128 = mmrRes.embedding
                            )
                        }
                    }
                }
                if (primaryVehicleColor.isNotBlank()) {
                    // Prefer color estimated directly from the largest detected vehicle crop
                    // rather than full-frame background pixels.
                    val finalEmb = emb ?: computeFallbackVisualEmbedding(bitmap)
                    val priorMatch = runCatching {
                        KokohoDatabaseV2.findSimilarCaptureShots(context, finalEmb, minCosine = 0.80f, limit = 1).firstOrNull()
                    }.getOrNull()
                    return CaptureCvResult(
                        dominantColor = primaryVehicleColor,
                        plateText = plateText,
                        plateConfidence = plateConf,
                        plateWidthPx = plateWidthPx,
                        vehicleMake = make,
                        vehicleModel = model,
                        vehicleYear = year,
                        vehicleBodyType = bodyType,
                        mmrConfidence = mmrConf,
                        makeConfidence = makeConf,
                        estimatedDistanceM = estDistM,
                        estimatedDistanceSigmaM = estDistSigM,
                        topPredictions = topPreds,
                        embedding128 = finalEmb,
                        periocularEmbedding128 = periEmb,
                        matchedPriorShotId = priorMatch?.first?.shotId,
                        matchedPriorSimilarity = priorMatch?.second ?: 0f,
                        usedOnnxPack = usedOnnx,
                        detectedEntities = detectedEntities
                    )
                }
            }
        }

        val finalEmb = emb ?: computeFallbackVisualEmbedding(bitmap)
        val priorMatch = runCatching {
            KokohoDatabaseV2.findSimilarCaptureShots(context, finalEmb, minCosine = 0.80f, limit = 1).firstOrNull()
        }.getOrNull()

        return CaptureCvResult(
            dominantColor = color,
            plateText = plateText,
            plateConfidence = plateConf,
            plateWidthPx = plateWidthPx,
            vehicleMake = make,
            vehicleModel = model,
            vehicleYear = year,
            vehicleBodyType = bodyType,
            mmrConfidence = mmrConf,
            makeConfidence = makeConf,
            estimatedDistanceM = estDistM,
            estimatedDistanceSigmaM = estDistSigM,
            topPredictions = topPreds,
            embedding128 = finalEmb,
            periocularEmbedding128 = periEmb,
            matchedPriorShotId = priorMatch?.first?.shotId,
            matchedPriorSimilarity = priorMatch?.second ?: 0f,
            usedOnnxPack = usedOnnx,
            detectedEntities = detectedEntities
        )
    }
}
