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
    private const val FILE_PLATE_DET = "plate_detector.onnx"
    private const val FILE_PLATE_OCR = "plate_ocr.onnx"
    private const val FILE_PLATE_OCR_CFG = "plate_ocr_config.json"
    private const val FILE_VEHICLE_MMR_V2 = "vehicle_mmr_v2_int8.onnx"
    private const val FILE_VEHICLE_MMR_V1 = "vehicle_mmr_int8.onnx"
    private const val FILE_VEHICLE_CLASSES = "vehicle_classes.txt"
    private const val FILE_VEHICLE_MAKES = "vehicle_makes.txt"
    private const val FILE_SCENE_DET = "scene_detector.onnx"
    private const val FILE_RANGEFINDER = "rangefinder_int8.onnx"
    private const val FILE_FACE_DET = "face_detector_yunet.onnx"
    private const val FILE_FACE_PERI = "face_periocular_int8.onnx"

    private const val KITTI_REF_FX = 721.5377
    private const val US_PLATE_WIDTH_M = 0.3048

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
        fun badgeSummary(): String {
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
            estimatedDistanceM?.takeIf { it.isFinite() && it > 0.5 }?.let { d ->
                parts += String.format(Locale.US, "~%.0fm", d)
            }
            val extras = detectedEntities.count { it.kind == "VEHICLE" || it.kind == "PERSON" }
            if (extras > 1) parts += "${extras}x"
            return parts.joinToString(" · ")
        }
    }

    private data class OcrConfig(
        val imgHeight: Int = 64,
        val imgWidth: Int = 128,
        val maxPlateSlots: Int = 9,
        val alphabet: String = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_",
        val padChar: Char = '_'
    )

    private data class ClassEntry(
        val make: String,
        val model: String,
        val year: String,
        val bodyType: String,
        val lengthM: Double = 4.85,
        val widthM: Double = 1.92,
        val heightM: Double = 1.65
    )

    private data class PlateBox(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val score: Float
    )

    private data class SceneBox(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val score: Float,
        val cocoClass: Int,
        val kind: String,
        val rfCat: Int // 0=car, 1=truck/van, 2=person
    )

    private var cachedOrtEnv: OrtEnvironment? = null
    private var cachedDetSession: OrtSession? = null
    private var cachedOcrSession: OrtSession? = null
    private var cachedMmrSession: OrtSession? = null
    private var cachedSceneSession: OrtSession? = null
    private var cachedRangefinderSession: OrtSession? = null
    private var cachedFaceDetSession: OrtSession? = null
    private var cachedFacePeriSession: OrtSession? = null
    private var cachedOcrConfig: OcrConfig = OcrConfig()
    private var cachedClasses: List<ClassEntry> = emptyList()
    private var cachedMakes: List<String> = emptyList()
    private var cachedMmrInputSize: Int = 224
    private var cachedPackStamp: Long = -1L

    fun modelDir(context: Context): File = File(context.applicationContext.filesDir, MODEL_DIR_NAME)

    fun isPackInstalled(context: Context): Boolean {
        val dir = modelDir(context)
        val hasMmr = File(dir, FILE_VEHICLE_MMR_V2).isFile || File(dir, FILE_VEHICLE_MMR_V1).isFile
        return File(dir, FILE_MANIFEST).isFile &&
            File(dir, FILE_PLATE_DET).isFile &&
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

    private fun httpGetBytes(urlStr: String): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 120_000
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
        runCatching { cachedFaceDetSession?.close() }
        runCatching { cachedFacePeriSession?.close() }
        cachedDetSession = null
        cachedOcrSession = null
        cachedMmrSession = null
        cachedSceneSession = null
        cachedRangefinderSession = null
        cachedFaceDetSession = null
        cachedFacePeriSession = null
        cachedClasses = emptyList()
        cachedMakes = emptyList()
        cachedPackStamp = -1L
    }

    fun focalLengthPx(imageWidthPx: Int, effectiveHfovDeg: Float): Double {
        val w = imageWidthPx.coerceAtLeast(64).toDouble()
        val halfRad = Math.toRadians(effectiveHfovDeg.toDouble().coerceIn(4.0, 125.0) * 0.5)
        return w / (2.0 * tan(halfRad).coerceAtLeast(1e-4))
    }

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

    fun estimateDominantBodyColor(bitmap: Bitmap): String {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 4 || h <= 4) return ""
        val x0 = (w * 0.25f).toInt()
        val x1 = (w * 0.75f).toInt().coerceAtLeast(x0 + 1)
        val y0 = (h * 0.25f).toInt()
        val y1 = (h * 0.75f).toInt().coerceAtLeast(y0 + 1)
        val stepX = max(1, (x1 - x0) / 28)
        val stepY = max(1, (y1 - y0) / 28)
        val hsv = FloatArray(3)
        val counts = HashMap<String, Int>()
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val px = bitmap.getPixel(x, y)
                Color.colorToHSV(px, hsv)
                val hue = hsv[0]
                val sat = hsv[1]
                val v = hsv[2]
                val bucket = when {
                    v < 0.19f -> "Black"
                    sat < 0.16f && v > 0.76f -> "White"
                    sat < 0.17f && v > 0.48f -> "Silver"
                    sat < 0.19f -> "Gray"
                    hue < 15f || hue >= 342f -> "Red"
                    hue in 15f..36f -> if (v < 0.45f) "Brown" else "Tan"
                    hue in 36f..65f -> "Gold"
                    hue in 65f..162f -> "Green"
                    hue in 162f..258f -> "Blue"
                    else -> "Maroon"
                }
                counts[bucket] = (counts[bucket] ?: 0) + 1
                x += stepX
            }
            y += stepY
        }
        return counts.maxByOrNull { it.value }?.key.orEmpty()
    }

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

            cachedDetSession = env.createSession(File(dir, FILE_PLATE_DET).absolutePath, opts)
            cachedOcrSession = env.createSession(File(dir, FILE_PLATE_OCR).absolutePath, opts)
            val mmrFile = File(dir, FILE_VEHICLE_MMR_V2).takeIf { it.isFile } ?: File(dir, FILE_VEHICLE_MMR_V1)
            cachedMmrSession = env.createSession(mmrFile.absolutePath, opts)
            val mmrInfo = cachedMmrSession?.inputInfo?.values?.firstOrNull()?.info as? TensorInfo
            cachedMmrInputSize = mmrInfo?.shape?.getOrNull(2)?.toInt()?.takeIf { it in 128..384 } ?: 224

            File(dir, FILE_SCENE_DET).takeIf { it.isFile }?.let {
                cachedSceneSession = runCatching { env.createSession(it.absolutePath, opts) }.getOrNull()
            }
            File(dir, FILE_RANGEFINDER).takeIf { it.isFile }?.let {
                cachedRangefinderSession = runCatching { env.createSession(it.absolutePath, opts) }.getOrNull()
            }
            File(dir, FILE_FACE_DET).takeIf { it.isFile }?.let {
                cachedFaceDetSession = runCatching { env.createSession(it.absolutePath, opts) }.getOrNull()
            }
            File(dir, FILE_FACE_PERI).takeIf { it.isFile }?.let {
                cachedFacePeriSession = runCatching { env.createSession(it.absolutePath, opts) }.getOrNull()
            }

            val cfgJson = JSONObject(File(dir, FILE_PLATE_OCR_CFG).readText(Charsets.UTF_8))
            cachedOcrConfig = OcrConfig(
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
                        ClassEntry(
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
    ): List<org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.LiveBox> {
        if (!ensureOnnxSessions(context)) return emptyList()
        val env = cachedOrtEnv ?: return emptyList()
        val w = bitmap.width.coerceAtLeast(1).toFloat()
        val h = bitmap.height.coerceAtLeast(1).toFloat()
        val fPx = focalLengthPx(bitmap.width, effectiveHfovDeg)
        val out = ArrayList<org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.LiveBox>()

        cachedSceneSession?.let { sceneSess ->
            val objs = runCatching { detectSceneObjects(env, sceneSess, bitmap) }.getOrDefault(emptyList())
            for (o in objs.take(6)) {
                val rf = cachedRangefinderSession?.let { rfSess ->
                    runCatching { predictRangefinder(env, rfSess, bitmap, o, fPx) }.getOrNull()
                }
                val lbl = when (o.kind) {
                    "PERSON" -> "Person"
                    "AIRCRAFT" -> "Aircraft"
                    else -> if (o.rfCat == 1) "Truck/SUV" else "Vehicle"
                }
                out += org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.LiveBox(
                    x1Norm = (o.x1 / w).coerceIn(0f, 1f),
                    y1Norm = (o.y1 / h).coerceIn(0f, 1f),
                    x2Norm = (o.x2 / w).coerceIn(0f, 1f),
                    y2Norm = (o.y2 / h).coerceIn(0f, 1f),
                    kind = o.kind,
                    label = lbl,
                    distanceM = rf?.first
                )
            }
        }
        cachedDetSession?.let { plateDet ->
            val pb = runCatching { detectPlateBox(env, plateDet, bitmap) }.getOrNull()
            if (pb != null) {
                val pw = (pb.x2 - pb.x1).coerceAtLeast(1).toDouble()
                val dPlate = ((US_PLATE_WIDTH_M * fPx) / pw).coerceIn(1.5, 90.0)
                out += org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView.LiveBox(
                    x1Norm = (pb.x1 / w).coerceIn(0f, 1f),
                    y1Norm = (pb.y1 / h).coerceIn(0f, 1f),
                    x2Norm = (pb.x2 / w).coerceIn(0f, 1f),
                    y2Norm = (pb.y2 / h).coerceIn(0f, 1f),
                    kind = "PLATE",
                    label = "Plate",
                    distanceM = dPlate
                )
            }
        }
        return out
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

                // 1. ALPR (Plate Detect -> exact pixel width + OCR)
                var plateBox: PlateBox? = null
                runCatching {
                    plateBox = detectPlateBox(env, det, bitmap)
                    val pb = plateBox
                    if (pb != null) {
                        plateWidthPx = (pb.x2 - pb.x1).coerceAtLeast(1).toDouble()
                        val crop = cropWithMargin(bitmap, pb.x1, pb.y1, pb.x2, pb.y2, 0.08f, 0.10f)
                        val (txt, conf) = runPlateOcr(env, ocr, cachedOcrConfig, crop)
                        if (crop !== bitmap) crop.recycle()
                        if (txt.length in 3..9 && conf >= 0.42f) {
                            plateText = txt
                            plateConf = conf
                        }
                        val dPlate = ((US_PLATE_WIDTH_M * fPx) / plateWidthPx!!.coerceAtLeast(8.0)).coerceIn(1.5, 90.0)
                        estDistM = dPlate
                        estDistSigM = max(1.8, dPlate * 0.18)
                        detectedEntities += DetectedFrameEntity(
                            detId = "pl-0",
                            kind = "PLATE",
                            x1Norm = (pb.x1 / w).coerceIn(0f, 1f),
                            y1Norm = (pb.y1 / h).coerceIn(0f, 1f),
                            x2Norm = (pb.x2 / w).coerceIn(0f, 1f),
                            y2Norm = (pb.y2 / h).coerceIn(0f, 1f),
                            confidence = pb.score,
                            plateWidthPx = plateWidthPx,
                            plateText = plateText,
                            plateConfidence = plateConf
                        )
                    }
                }

                // 2. Multi-entity Scene Detector + LiDAR Metric Rangefinder + per-vehicle MMR
                val sceneObjs = cachedSceneSession?.let { s ->
                    runCatching { detectSceneObjects(env, s, bitmap) }.getOrDefault(emptyList())
                }.orEmpty()

                if (sceneObjs.isNotEmpty()) {
                    var vehIdx = 0
                    var personIdx = 0
                    var airIdx = 0
                    for (o in sceneObjs.take(8)) {
                        val rfPred = cachedRangefinderSession?.let { rfSess ->
                            runCatching { predictRangefinder(env, rfSess, bitmap, o, fPx) }.getOrNull()
                        }
                        when (o.kind) {
                            "VEHICLE" -> {
                                val crop = cropWithMargin(bitmap, o.x1.toInt(), o.y1.toInt(), o.x2.toInt(), o.y2.toInt(), 0.06f, 0.06f)
                                val vehColor = estimateDominantBodyColor(crop)
                                val mmrRes = runCatching { runVehicleMmr(env, mmr, cachedClasses, cachedMakes, crop) }.getOrNull()
                                if (crop !== bitmap) crop.recycle()
                                val best = mmrRes?.preds?.firstOrNull()
                                val detId = "veh-${vehIdx++}"
                                val ent = DetectedFrameEntity(
                                    detId = detId,
                                    kind = "VEHICLE",
                                    x1Norm = (o.x1 / w).coerceIn(0f, 1f),
                                    y1Norm = (o.y1 / h).coerceIn(0f, 1f),
                                    x2Norm = (o.x2 / w).coerceIn(0f, 1f),
                                    y2Norm = (o.y2 / h).coerceIn(0f, 1f),
                                    confidence = o.score,
                                    rangefinderM = rfPred?.first,
                                    rangefinderSigmaM = rfPred?.second,
                                    vehicleMake = best?.make.orEmpty(),
                                    vehicleModel = best?.model.orEmpty(),
                                    vehicleYearRange = best?.year.orEmpty(),
                                    vehicleYearEst = mmrRes?.yearEst,
                                    vehicleBodyType = best?.bodyType.orEmpty(),
                                    vehicleColor = vehColor,
                                    vehicleWidthM = best?.widthM,
                                    mmrConfidence = best?.confidence ?: 0f,
                                    makeConfidence = mmrRes?.makeConfidence ?: (best?.confidence ?: 0f),
                                    embedding128 = mmrRes?.embedding
                                )
                                detectedEntities += ent
                                // Promote strongest/most-central vehicle to primary summary fields
                                if (best != null && (best.confidence > mmrConf || make.isBlank())) {
                                    make = best.make
                                    model = best.model
                                    year = best.year
                                    bodyType = best.bodyType
                                    mmrConf = best.confidence
                                    makeConf = ent.makeConfidence
                                    topPreds = mmrRes.preds
                                    emb = mmrRes.embedding
                                    if (rfPred != null) {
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
                                        val headCrop = cropUpperHeadRegion(bitmap, o)
                                        val pair = runFacePeriocular(env, fpSess, headCrop)
                                        if (headCrop !== bitmap) headCrop.recycle()
                                        pFull = pair.first
                                        pPeri = pair.second
                                        if (periEmb == null) periEmb = pPeri
                                    }
                                }
                                detectedEntities += DetectedFrameEntity(
                                    detId = detId,
                                    kind = "PERSON",
                                    x1Norm = (o.x1 / w).coerceIn(0f, 1f),
                                    y1Norm = (o.y1 / h).coerceIn(0f, 1f),
                                    x2Norm = (o.x2 / w).coerceIn(0f, 1f),
                                    y2Norm = (o.y2 / h).coerceIn(0f, 1f),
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
                                    x1Norm = (o.x1 / w).coerceIn(0f, 1f),
                                    y1Norm = (o.y1 / h).coerceIn(0f, 1f),
                                    x2Norm = (o.x2 / w).coerceIn(0f, 1f),
                                    y2Norm = (o.y2 / h).coerceIn(0f, 1f),
                                    confidence = o.score
                                )
                            }
                        }
                    }
                }

                // Fallback full-frame MMR only when scene detector is absent (cv1), a plate was detected
                // on a tight crop, or a tight full-frame vehicle closeup clears a strict confidence gate.
                val hasSceneModel = cachedSceneSession != null
                val allowFullFrameMmr = make.isBlank() && (
                    !hasSceneModel ||
                        plateText.isNotBlank() ||
                        sceneObjs.isEmpty()
                    )
                if (allowFullFrameMmr) {
                    runCatching {
                        val mmrRes = runVehicleMmr(env, mmr, cachedClasses, cachedMakes, bitmap)
                        topPreds = mmrRes.preds
                        emb = mmrRes.embedding
                        val best = mmrRes.preds.firstOrNull()
                        val minConf = when {
                            plateText.isNotBlank() -> 0.25f
                            hasSceneModel -> 0.55f
                            else -> 0.30f
                        }
                        if (best != null && best.confidence >= minConf) {
                            make = best.make
                            model = best.model
                            year = best.year
                            bodyType = best.bodyType
                            mmrConf = best.confidence
                            makeConf = mmrRes.makeConfidence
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
                                vehicleYearEst = mmrRes.yearEst,
                                vehicleBodyType = bodyType,
                                vehicleColor = color,
                                vehicleWidthM = best?.widthM,
                                mmrConfidence = mmrConf,
                                makeConfidence = makeConf,
                                embedding128 = mmrRes.embedding
                            )
                        }
                    }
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

    private fun cropWithMargin(
        bitmap: Bitmap,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        mxFrac: Float,
        myFrac: Float
    ): Bitmap {
        val bw = (x2 - x1).coerceAtLeast(1)
        val bh = (y2 - y1).coerceAtLeast(1)
        val mx = (bw * mxFrac).roundToInt()
        val my = (bh * myFrac).roundToInt()
        val cx1 = (x1 - mx).coerceIn(0, (bitmap.width - 2).coerceAtLeast(0))
        val cy1 = (y1 - my).coerceIn(0, (bitmap.height - 2).coerceAtLeast(0))
        val cx2 = (x2 + mx).coerceIn(cx1 + 2, bitmap.width.coerceAtLeast(2))
        val cy2 = (y2 + my).coerceIn(cy1 + 2, bitmap.height.coerceAtLeast(2))
        return Bitmap.createBitmap(bitmap, cx1, cy1, (cx2 - cx1).coerceAtLeast(1), (cy2 - cy1).coerceAtLeast(1))
    }

    private fun cropUpperHeadRegion(bitmap: Bitmap, personBox: SceneBox): Bitmap {
        val bw = (personBox.x2 - personBox.x1).coerceAtLeast(8f)
        val bh = (personBox.y2 - personBox.y1).coerceAtLeast(8f)
        // Upper 30% of detected person box centers on head/face
        val headH = (bh * 0.30f).coerceAtLeast(bw * 0.45f)
        val cx = 0.5f * (personBox.x1 + personBox.x2)
        val halfS = (headH * 0.58f).coerceAtLeast(16f)
        val x1 = (cx - halfS).roundToInt()
        val y1 = personBox.y1.roundToInt()
        val x2 = (cx + halfS).roundToInt()
        val y2 = (personBox.y1 + headH).roundToInt()
        return cropWithMargin(bitmap, x1, y1, x2, y2, 0.08f, 0.08f)
    }

    /** Decodes Apache-2.0 Megvii YOLOX-Nano (`[1, 3, 416, 416]` BGR `0..255` -> `[1, 3549, 85]`). */
    private fun detectSceneObjects(
        env: OrtEnvironment,
        session: OrtSession,
        bitmap: Bitmap
    ): List<SceneBox> {
        val sz = 416
        val scale = min(sz.toFloat() / bitmap.width.toFloat(), sz.toFloat() / bitmap.height.toFloat())
        val nw = (bitmap.width * scale).roundToInt().coerceIn(1, sz)
        val nh = (bitmap.height * scale).roundToInt().coerceIn(1, sz)
        val resized = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
        val px = IntArray(nw * nh)
        resized.getPixels(px, 0, nw, 0, 0, nw, nh)
        if (resized !== bitmap) resized.recycle()

        val plane = sz * sz
        val buf = FloatArray(3 * plane) { 114f }
        for (y in 0 until nh) {
            val dstRow = y * sz
            val srcRow = y * nw
            for (x in 0 until nw) {
                val c = px[srcRow + x]
                val idx = dstRow + x
                // Megvii YOLOX expects BGR [0..255]
                buf[idx] = Color.blue(c).toFloat()
                buf[plane + idx] = Color.green(c).toFloat()
                buf[2 * plane + idx] = Color.red(c).toFloat()
            }
        }

        val inputName = session.inputNames.first()
        val rawCands = ArrayList<SceneBox>()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), longArrayOf(1, 3, sz.toLong(), sz.toLong())).use { t ->
            session.run(mapOf(inputName to t)).use { res ->
                val outer = res[0].value as? Array<*> ?: return emptyList()
                val rows = outer.firstOrNull() as? Array<*> ?: return emptyList()
                val strides = intArrayOf(8, 16, 32)
                var anchorIdx = 0
                for (st in strides) {
                    val g = sz / st
                    for (gy in 0 until g) {
                        for (gx in 0 until g) {
                            val row = rows.getOrNull(anchorIdx++) as? FloatArray ?: continue
                            if (row.size < 85) continue
                            val obj = row[4]
                            if (obj < 0.25f) continue
                            // Relevant COCO classes: 0=person, 2=car, 3=motorcycle, 4=airplane, 5=bus, 7=truck
                            var bestCls = -1
                            var bestScore = 0.34f
                            for (cid in intArrayOf(0, 2, 3, 4, 5, 7)) {
                                val sc = obj * row[5 + cid]
                                if (sc > bestScore) {
                                    bestScore = sc
                                    bestCls = cid
                                }
                            }
                            if (bestCls < 0) continue
                            val cx = (row[0] + gx) * st / scale
                            val cy = (row[1] + gy) * st / scale
                            val bw = exp(row[2].coerceIn(-8f, 8f).toDouble()).toFloat() * st / scale
                            val bh = exp(row[3].coerceIn(-8f, 8f).toDouble()).toFloat() * st / scale
                            val x1 = (cx - bw * 0.5f).coerceIn(0f, bitmap.width.toFloat())
                            val y1 = (cy - bh * 0.5f).coerceIn(0f, bitmap.height.toFloat())
                            val x2 = (cx + bw * 0.5f).coerceIn(0f, bitmap.width.toFloat())
                            val y2 = (cy + bh * 0.5f).coerceIn(0f, bitmap.height.toFloat())
                            if ((x2 - x1) < 18f || (y2 - y1) < 18f) continue
                            val (kind, rfCat) = when (bestCls) {
                                0 -> "PERSON" to 2
                                4 -> "AIRCRAFT" to 0
                                5, 7 -> "VEHICLE" to 1
                                else -> "VEHICLE" to 0
                            }
                            rawCands += SceneBox(x1, y1, x2, y2, bestScore, bestCls, kind, rfCat)
                        }
                    }
                }
            }
        }
        // Per-kind NMS (IoU > 0.45)
        rawCands.sortByDescending { it.score }
        val kept = ArrayList<SceneBox>()
        for (c in rawCands) {
            if (kept.none { it.kind == c.kind && boxIou(it, c) > 0.45f }) {
                kept += c
            }
        }
        return kept
    }

    private fun boxIou(a: SceneBox, b: SceneBox): Float {
        val ix1 = max(a.x1, b.x1); val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2); val iy2 = min(a.y2, b.y2)
        val inter = max(0f, ix2 - ix1) * max(0f, iy2 - iy1)
        if (inter <= 0f) return 0f
        val areaA = (a.x2 - a.x1) * (a.y2 - a.y1)
        val areaB = (b.x2 - b.x1) * (b.y2 - b.y1)
        return inter / (areaA + areaB - inter).coerceAtLeast(1e-6f)
    }

    /** LiDAR-supervised focal-normalized metric rangefinder (`rangefinder_int8.onnx`). */
    private fun predictRangefinder(
        env: OrtEnvironment,
        session: OrtSession,
        bitmap: Bitmap,
        box: SceneBox,
        fPxEff: Double
    ): Pair<Double, Double> {
        val crop = cropWithMargin(bitmap, box.x1.toInt(), box.y1.toInt(), box.x2.toInt(), box.y2.toInt(), 0.15f, 0.15f)
        val sz = 128
        val resized = Bitmap.createScaledBitmap(crop, sz, sz, true)
        if (crop !== bitmap) crop.recycle()
        val px = IntArray(sz * sz)
        resized.getPixels(px, 0, sz, 0, 0, sz, sz)
        if (resized !== bitmap) resized.recycle()

        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val plane = sz * sz
        val buf = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val c = px[i]
            buf[i] = (Color.red(c) / 255f - mean[0]) / std[0]
            buf[plane + i] = (Color.green(c) / 255f - mean[1]) / std[1]
            buf[2 * plane + i] = (Color.blue(c) / 255f - mean[2]) / std[2]
        }

        // Camera-normalized angular box geometry (invariant to phone resolution & optical zoom!)
        val imgW = bitmap.width.toDouble()
        val imgH = bitmap.height.toDouble()
        val bw = (box.x2 - box.x1).toDouble().coerceAtLeast(2.0)
        val bh = (box.y2 - box.y1).toDouble().coerceAtLeast(2.0)
        val xcAng = (0.5 * (box.x1 + box.x2) - 0.5 * imgW) / fPxEff
        val ycAng = (0.5 * (box.y1 + box.y2) - 0.5 * imgH) / fPxEff
        val bwAng = bw / fPxEff
        val bhAng = bh / fPxEff
        val bottomAng = (box.y2 - 0.5 * imgH) / fPxEff
        val geom = floatArrayOf(
            xcAng.toFloat(),
            ycAng.toFloat(),
            ln(bwAng.coerceAtLeast(1e-4)).toFloat(),
            ln(bhAng.coerceAtLeast(1e-4)).toFloat(),
            bottomAng.toFloat(),
            ln((bw / bh).coerceAtLeast(1e-3)).toFloat(),
            ln((bwAng * bhAng).coerceAtLeast(1e-6)).toFloat(),
            if (box.rfCat == 0) 1f else 0f,
            if (box.rfCat == 1) 1f else 0f,
            if (box.rfCat == 2) 1f else 0f
        )

        OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), longArrayOf(1, 3, sz.toLong(), sz.toLong())).use { tImg ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(geom), longArrayOf(1, 10)).use { tGeom ->
                session.run(mapOf("crop_rgb" to tImg, "geom_feats" to tGeom)).use { res ->
                    val out = (res[0].value as Array<FloatArray>)[0]
                    val distM = exp(out[0].toDouble().coerceIn(0.4, 4.7)).coerceIn(1.5, 110.0)
                    val relSig = exp(out.getOrElse(1) { -1.8f }.toDouble().coerceIn(-3.0, 0.5)).coerceIn(0.08, 0.45)
                    return distM to (distM * relSig).coerceAtLeast(1.8)
                }
            }
        }
    }

    /** Dual-branch Full-Face + Upper-Face Periocular 128-D embedder (`face_periocular_int8.onnx`). */
    private fun runFacePeriocular(
        env: OrtEnvironment,
        session: OrtSession,
        faceCrop: Bitmap
    ): Pair<FloatArray, FloatArray> {
        val sz = 112
        val resized = Bitmap.createScaledBitmap(faceCrop, sz, sz, true)
        val px = IntArray(sz * sz)
        resized.getPixels(px, 0, sz, 0, 0, sz, sz)
        if (resized !== faceCrop) resized.recycle()

        val plane = sz * sz
        val buf = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val c = px[i]
            buf[i] = (Color.red(c) / 255f - 0.5f) / 0.5f
            buf[plane + i] = (Color.green(c) / 255f - 0.5f) / 0.5f
            buf[2 * plane + i] = (Color.blue(c) / 255f - 0.5f) / 0.5f
        }
        val inputName = session.inputNames.first()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), longArrayOf(1, 3, sz.toLong(), sz.toLong())).use { t ->
            session.run(mapOf(inputName to t)).use { res ->
                val full = l2Normalize((res[0].value as Array<FloatArray>)[0])
                val peri = if (res.size() >= 2) {
                    l2Normalize((res[1].value as Array<FloatArray>)[0])
                } else {
                    full
                }
                return full to peri
            }
        }
    }

    private fun detectPlateBox(env: OrtEnvironment, session: OrtSession, bitmap: Bitmap): PlateBox? {
        val sz = 384
        val scale = min(sz.toFloat() / bitmap.width.toFloat(), sz.toFloat() / bitmap.height.toFloat())
        val newW = (bitmap.width * scale).roundToInt().coerceIn(1, sz)
        val newH = (bitmap.height * scale).roundToInt().coerceIn(1, sz)
        val padX = (sz - newW) / 2
        val padY = (sz - newH) / 2
        val resized = Bitmap.createScaledBitmap(bitmap, newW, newH, true)

        val buf = FloatArray(3 * sz * sz) { 114f / 255f }
        val px = IntArray(newW * newH)
        resized.getPixels(px, 0, newW, 0, 0, newW, newH)
        if (resized !== bitmap) resized.recycle()

        val plane = sz * sz
        for (y in 0 until newH) {
            val rowOff = (y + padY) * sz + padX
            val srcOff = y * newW
            for (x in 0 until newW) {
                val c = px[srcOff + x]
                val idx = rowOff + x
                buf[idx] = Color.red(c) / 255f
                buf[plane + idx] = Color.green(c) / 255f
                buf[2 * plane + idx] = Color.blue(c) / 255f
            }
        }

        val inputName = session.inputNames.first()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), longArrayOf(1, 3, sz.toLong(), sz.toLong())).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { results ->
                val raw = results[0].value
                var bestScore = 0.35f
                var bestBox: FloatArray? = null
                if (raw is Array<*>) {
                    for (item in raw) {
                        when (item) {
                            is FloatArray -> {
                                if (item.size >= 7 && item[6] > bestScore) {
                                    bestScore = item[6]
                                    bestBox = floatArrayOf(item[1], item[2], item[3], item[4])
                                } else if (item.size == 6 && item[4] > bestScore) {
                                    bestScore = item[4]
                                    bestBox = floatArrayOf(item[0], item[1], item[2], item[3])
                                }
                            }
                            is Array<*> -> {
                                for (sub in item) {
                                    if (sub is FloatArray && sub.size >= 6) {
                                        val sc = if (sub.size >= 7) sub[6] else sub[4]
                                        if (sc > bestScore) {
                                            bestScore = sc
                                            bestBox = if (sub.size >= 7) {
                                                floatArrayOf(sub[1], sub[2], sub[3], sub[4])
                                            } else {
                                                floatArrayOf(sub[0], sub[1], sub[2], sub[3])
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val box = bestBox ?: return null
                val x1 = ((box[0] - padX) / scale).roundToInt().coerceIn(0, bitmap.width - 2)
                val y1 = ((box[1] - padY) / scale).roundToInt().coerceIn(0, bitmap.height - 2)
                val x2 = ((box[2] - padX) / scale).roundToInt().coerceIn(x1 + 2, bitmap.width)
                val y2 = ((box[3] - padY) / scale).roundToInt().coerceIn(y1 + 2, bitmap.height)
                return PlateBox(x1, y1, x2, y2, bestScore)
            }
        }
    }

    private fun runPlateOcr(
        env: OrtEnvironment,
        session: OrtSession,
        cfg: OcrConfig,
        crop: Bitmap
    ): Pair<String, Float> {
        val w = cfg.imgWidth
        val h = cfg.imgHeight
        val resized = Bitmap.createScaledBitmap(crop, w, h, true)
        val px = IntArray(w * h)
        resized.getPixels(px, 0, w, 0, 0, w, h)
        if (resized !== crop) resized.recycle()

        val inputName = session.inputNames.first()
        val info = session.inputInfo[inputName]?.info as? TensorInfo
        val isUint8 = info?.type == ai.onnxruntime.OnnxJavaType.UINT8
        val tensor = if (isUint8) {
            val bytes = ByteArray(w * h * 3)
            var bi = 0
            for (c in px) {
                bytes[bi++] = Color.red(c).toByte()
                bytes[bi++] = Color.green(c).toByte()
                bytes[bi++] = Color.blue(c).toByte()
            }
            OnnxTensor.createTensor(env, ByteBuffer.wrap(bytes), longArrayOf(1, h.toLong(), w.toLong(), 3), ai.onnxruntime.OnnxJavaType.UINT8)
        } else {
            val shape = info?.shape ?: longArrayOf(1, h.toLong(), w.toLong(), 3)
            val isNchw = shape.size == 4 && shape[1] == 3L
            val floats = FloatArray(w * h * 3)
            if (isNchw) {
                val plane = w * h
                for (i in px.indices) {
                    val c = px[i]
                    floats[i] = Color.red(c) / 255f
                    floats[plane + i] = Color.green(c) / 255f
                    floats[2 * plane + i] = Color.blue(c) / 255f
                }
                OnnxTensor.createTensor(env, FloatBuffer.wrap(floats), longArrayOf(1, 3, h.toLong(), w.toLong()))
            } else {
                var fi = 0
                for (c in px) {
                    floats[fi++] = Color.red(c) / 255f
                    floats[fi++] = Color.green(c) / 255f
                    floats[fi++] = Color.blue(c) / 255f
                }
                OnnxTensor.createTensor(env, FloatBuffer.wrap(floats), longArrayOf(1, h.toLong(), w.toLong(), 3))
            }
        }

        tensor.use { t ->
            session.run(mapOf(inputName to t)).use { res ->
                val raw = res[0].value
                val flat: FloatArray = when (raw) {
                    is Array<*> -> {
                        val first = raw.firstOrNull()
                        when (first) {
                            is FloatArray -> first
                            is Array<*> -> {
                                val list = ArrayList<Float>()
                                for (row in first) {
                                    if (row is FloatArray) for (v in row) list.add(v)
                                }
                                list.toFloatArray()
                            }
                            else -> FloatArray(0)
                        }
                    }
                    is FloatArray -> raw
                    else -> FloatArray(0)
                }
                val alphaLen = cfg.alphabet.length
                val slots = cfg.maxPlateSlots
                if (flat.size < slots * alphaLen) return "" to 0f
                val sb = StringBuilder()
                var confSum = 0f
                var charCount = 0
                for (s in 0 until slots) {
                    val off = s * alphaLen
                    var bestIdx = 0
                    var bestVal = Float.NEGATIVE_INFINITY
                    for (a in 0 until alphaLen) {
                        val v = flat[off + a]
                        if (v > bestVal) { bestVal = v; bestIdx = a }
                    }
                    val prob = if (bestVal in 0f..1.001f) {
                        bestVal
                    } else {
                        var sumExp = 0.0
                        for (a in 0 until alphaLen) sumExp += exp((flat[off + a] - bestVal).toDouble())
                        (1.0 / sumExp.coerceAtLeast(1e-9)).toFloat()
                    }
                    val ch = cfg.alphabet[bestIdx]
                    if (ch != cfg.padChar) {
                        sb.append(ch)
                        confSum += prob
                        charCount++
                    }
                }
                val avgConf = if (charCount > 0) confSum / charCount else 0f
                return sb.toString() to avgConf
            }
        }
    }

    private data class MmrRunOutput(
        val preds: List<MmrPrediction>,
        val makeConfidence: Float,
        val yearEst: Float?,
        val embedding: FloatArray
    )

    private fun runVehicleMmr(
        env: OrtEnvironment,
        session: OrtSession,
        classes: List<ClassEntry>,
        makes: List<String>,
        bitmap: Bitmap
    ): MmrRunOutput {
        val sz = cachedMmrInputSize
        val minSide = min(bitmap.width, bitmap.height)
        val x0 = (bitmap.width - minSide) / 2
        val y0 = (bitmap.height - minSide) / 2
        val square = Bitmap.createBitmap(bitmap, x0, y0, minSide, minSide)
        val resized = Bitmap.createScaledBitmap(square, sz, sz, true)
        if (square !== bitmap) square.recycle()

        val px = IntArray(sz * sz)
        resized.getPixels(px, 0, sz, 0, 0, sz, sz)
        if (resized !== bitmap) resized.recycle()

        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val plane = sz * sz
        val buf = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val c = px[i]
            buf[i] = (Color.red(c) / 255f - mean[0]) / std[0]
            buf[plane + i] = (Color.green(c) / 255f - mean[1]) / std[1]
            buf[2 * plane + i] = (Color.blue(c) / 255f - mean[2]) / std[2]
        }

        val inputName = session.inputNames.first()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), longArrayOf(1, 3, sz.toLong(), sz.toLong())).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { res ->
                val logits = (res[0].value as Array<FloatArray>)[0]
                val isV2 = res.size() >= 5
                val embedding = if (isV2) {
                    l2Normalize((res[4].value as Array<FloatArray>)[0])
                } else if (res.size() >= 2) {
                    l2Normalize((res[1].value as Array<FloatArray>)[0])
                } else {
                    computeFallbackVisualEmbedding(bitmap)
                }
                val yearEst = if (isV2) {
                    val yNorm = (res[2].value as Array<FloatArray>)[0][0]
                    (1990f + yNorm * 40f).coerceIn(1990f, 2026f)
                } else null

                val clsProbs = softmax(logits)
                val topIdx = logits.indices.sortedByDescending { logits[it] }.take(3)
                val preds = topIdx.mapNotNull { idx ->
                    val entry = classes.getOrNull(idx) ?: return@mapNotNull null
                    MmrPrediction(
                        make = entry.make,
                        model = entry.model,
                        year = entry.year,
                        bodyType = entry.bodyType,
                        confidence = clsProbs[idx],
                        widthM = entry.widthM
                    )
                }

                var makeConf = preds.firstOrNull()?.confidence ?: 0f
                if (isV2 && makes.isNotEmpty()) {
                    val mLogits = (res[1].value as Array<FloatArray>)[0]
                    val mProbs = softmax(mLogits)
                    val bestMakeProb = mProbs.maxOrNull() ?: makeConf
                    makeConf = max(makeConf, bestMakeProb)
                }
                return MmrRunOutput(preds, makeConf, yearEst, embedding)
            }
        }
    }

    private fun softmax(logits: FloatArray): FloatArray {
        var maxL = Float.NEGATIVE_INFINITY
        for (v in logits) if (v > maxL) maxL = v
        val exps = DoubleArray(logits.size)
        var sumE = 0.0
        for (i in logits.indices) {
            val e = exp((logits[i] - maxL).toDouble())
            exps[i] = e
            sumE += e
        }
        val denom = sumE.coerceAtLeast(1e-9)
        return FloatArray(logits.size) { i -> (exps[i] / denom).toFloat() }
    }
}
