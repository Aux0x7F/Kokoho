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
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Real offline on-device Capture CV analyzer powered by MIT ONNX Runtime (`onnxruntime-android`,
 * zero Google Play Services):
 *  1. EXIF-stripping + orientation normalization + clean <= 1600 px JPEG compression.
 *  2. Dominant HSV vehicle body color estimation (always available offline).
 *  3. Real ALPR: `plate_detector.onnx` (MIT YOLO-v9-t 384x384) -> crop -> `plate_ocr.onnx`
 *     (MIT `fast-plate-ocr` `cct-xs-v1-global-model`) with confidence scoring.
 *  4. Real Vehicle Make / Model / Year / BodyType + 128-D L2-normalized deep visual feature
 *     embedding (`vehicle_mmr_int8.onnx` + `vehicle_classes.txt`), supporting cosine re-ID
 *     against prior local `capture_shots` in `kokoho_v2.db`.
 */
object CaptureCvAnalyzer {

    private const val MODEL_DIR_NAME = "cv_models"
    private const val FILE_MANIFEST = "manifest.json"
    private const val FILE_PLATE_DET = "plate_detector.onnx"
    private const val FILE_PLATE_OCR = "plate_ocr.onnx"
    private const val FILE_PLATE_OCR_CFG = "plate_ocr_config.json"
    private const val FILE_VEHICLE_MMR = "vehicle_mmr_int8.onnx"
    private const val FILE_VEHICLE_CLASSES = "vehicle_classes.txt"

    data class MmrPrediction(
        val make: String,
        val model: String,
        val year: String,
        val bodyType: String,
        val confidence: Float
    )

    data class CaptureCvResult(
        val dominantColor: String = "",
        val plateText: String = "",
        val plateConfidence: Float = 0f,
        val vehicleMake: String = "",
        val vehicleModel: String = "",
        val vehicleYear: String = "",
        val vehicleBodyType: String = "",
        val mmrConfidence: Float = 0f,
        val topPredictions: List<MmrPrediction> = emptyList(),
        val embedding128: FloatArray? = null,
        val matchedPriorShotId: String? = null,
        val matchedPriorSimilarity: Float = 0f,
        val usedOnnxPack: Boolean = false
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
        val bodyType: String
    )

    private var cachedOrtEnv: OrtEnvironment? = null
    private var cachedDetSession: OrtSession? = null
    private var cachedOcrSession: OrtSession? = null
    private var cachedMmrSession: OrtSession? = null
    private var cachedOcrConfig: OcrConfig = OcrConfig()
    private var cachedClasses: List<ClassEntry> = emptyList()
    private var cachedPackStamp: Long = -1L

    fun modelDir(context: Context): File = File(context.applicationContext.filesDir, MODEL_DIR_NAME)

    fun isPackInstalled(context: Context): Boolean {
        val dir = modelDir(context)
        return File(dir, FILE_MANIFEST).isFile &&
            File(dir, FILE_PLATE_DET).isFile &&
            File(dir, FILE_PLATE_OCR).isFile &&
            File(dir, FILE_PLATE_OCR_CFG).isFile &&
            File(dir, FILE_VEHICLE_MMR).isFile &&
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
     * Downloads the SHA-256 verified ONNX CV model pack from the configured Kokoho Hub
     * (`/v1/models/cv-pack/manifest.json`) into `files/cv_models/` atomically.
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
        val detObj = models.getJSONObject("plate_detector")
        items += detObj.getString("file") to detObj.getString("sha256")
        val ocrObj = models.getJSONObject("plate_ocr")
        items += ocrObj.getString("file") to ocrObj.getString("sha256")
        items += ocrObj.getString("config_file") to ocrObj.getString("config_sha256")
        val mmrObj = models.getJSONObject("vehicle_mmr")
        items += mmrObj.getString("file") to mmrObj.getString("sha256")
        items += mmrObj.getString("classes_file") to mmrObj.getString("classes_sha256")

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
        manifestJson.optString("pack_version", "1.6.0-cv1")
    }

    private fun httpGetBytes(urlStr: String): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 90_000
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
        cachedDetSession = null
        cachedOcrSession = null
        cachedMmrSession = null
        cachedClasses = emptyList()
        cachedPackStamp = -1L
    }

    /**
     * Strips ALL EXIF metadata (GPS, camera serial, timestamps), applies upright orientation,
     * downscales to <= [maxDim], and re-encodes as clean JPEG bytes + upright [Bitmap].
     */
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

    /**
     * Fast HSV body-color estimator over the central 50% vehicle ROI (works 100% offline).
     */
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

    /** Compact 128-D L2-normalized color/gradient fallback embedding when ONNX pack is not yet downloaded. */
    fun computeFallbackVisualEmbedding(bitmap: Bitmap): FloatArray {
        val small = Bitmap.createScaledBitmap(bitmap, 16, 16, true)
        val out = FloatArray(128)
        var idx = 0
        for (by in 0 until 4) {
            for (bx in 0 until 4) {
                var rSum = 0f
                var gSum = 0f
                var bSum = 0f
                var lumSq = 0f
                var lumSum = 0f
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
                val meanR = rSum / n
                val meanG = gSum / n
                val meanB = bSum / n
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
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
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
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
            }
            cachedDetSession = env.createSession(File(dir, FILE_PLATE_DET).absolutePath, opts)
            cachedOcrSession = env.createSession(File(dir, FILE_PLATE_OCR).absolutePath, opts)
            cachedMmrSession = env.createSession(File(dir, FILE_VEHICLE_MMR).absolutePath, opts)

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
                        ClassEntry(parts[0].trim(), parts[1].trim(), parts[2].trim(), parts[3].trim())
                    } else null
                }
            cachedPackStamp = stamp
            true
        }.getOrDefault(false)
    }

    /**
     * Runs the full offline Capture CV pipeline on [bitmap] (body color + ONNX ALPR +
     * ONNX Make/Model/Year + 128-D visual re-ID embedding + local SQLite similarity match).
     */
    fun analyzeBitmap(context: Context, bitmap: Bitmap): CaptureCvResult {
        val color = estimateDominantBodyColor(bitmap)
        var plateText = ""
        var plateConf = 0f
        var make = ""
        var model = ""
        var year = ""
        var bodyType = ""
        var mmrConf = 0f
        var topPreds: List<MmrPrediction> = emptyList()
        var emb: FloatArray? = null
        var usedOnnx = false

        if (ensureOnnxSessions(context)) {
            val env = cachedOrtEnv
            val det = cachedDetSession
            val ocr = cachedOcrSession
            val mmr = cachedMmrSession
            if (env != null && det != null && ocr != null && mmr != null) {
                usedOnnx = true
                // 1. ALPR (Plate Detect -> Crop -> Plate OCR)
                runCatching {
                    val crop = detectPlateCrop(env, det, bitmap)
                    if (crop != null) {
                        val (txt, conf) = runPlateOcr(env, ocr, cachedOcrConfig, crop)
                        if (crop !== bitmap) crop.recycle()
                        if (txt.length in 3..9 && conf >= 0.45f) {
                            plateText = txt
                            plateConf = conf
                        }
                    }
                }
                // 2. Vehicle Make/Model/Year + 128-D Visual Re-ID Embedding
                runCatching {
                    val (preds, deepEmb) = runVehicleMmr(env, mmr, cachedClasses, bitmap)
                    topPreds = preds
                    emb = deepEmb
                    val best = preds.firstOrNull()
                    if (best != null && best.confidence >= 0.18f) {
                        make = best.make
                        model = best.model
                        year = best.year
                        bodyType = best.bodyType
                        mmrConf = best.confidence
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
            vehicleMake = make,
            vehicleModel = model,
            vehicleYear = year,
            vehicleBodyType = bodyType,
            mmrConfidence = mmrConf,
            topPredictions = topPreds,
            embedding128 = finalEmb,
            matchedPriorShotId = priorMatch?.first?.shotId,
            matchedPriorSimilarity = priorMatch?.second ?: 0f,
            usedOnnxPack = usedOnnx
        )
    }

    private fun detectPlateCrop(env: OrtEnvironment, session: OrtSession, bitmap: Bitmap): Bitmap? {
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
                when (raw) {
                    is Array<*> -> {
                        // Shape [N, 7] -> [batch, x1, y1, x2, y2, cls, score] or [1, N, 6]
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
                }
                val box = bestBox ?: return null
                val x1 = ((box[0] - padX) / scale).roundToInt()
                val y1 = ((box[1] - padY) / scale).roundToInt()
                val x2 = ((box[2] - padX) / scale).roundToInt()
                val y2 = ((box[3] - padY) / scale).roundToInt()
                val bw = (x2 - x1).coerceAtLeast(1)
                val bh = (y2 - y1).coerceAtLeast(1)
                val mx = (bw * 0.08f).roundToInt()
                val my = (bh * 0.10f).roundToInt()
                val cx1 = (x1 - mx).coerceIn(0, bitmap.width - 2)
                val cy1 = (y1 - my).coerceIn(0, bitmap.height - 2)
                val cx2 = (x2 + mx).coerceIn(cx1 + 2, bitmap.width)
                val cy2 = (y2 + my).coerceIn(cy1 + 2, bitmap.height)
                return Bitmap.createBitmap(bitmap, cx1, cy1, cx2 - cx1, cy2 - cy1)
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
                        if (v > bestVal) {
                            bestVal = v
                            bestIdx = a
                        }
                    }
                    // Convert logits to softmax probability if output wasn't already probabilities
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

    private fun runVehicleMmr(
        env: OrtEnvironment,
        session: OrtSession,
        classes: List<ClassEntry>,
        bitmap: Bitmap
    ): Pair<List<MmrPrediction>, FloatArray> {
        val sz = 224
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
                val embedding = if (res.size() >= 2) {
                    l2Normalize((res[1].value as Array<FloatArray>)[0])
                } else {
                    computeFallbackVisualEmbedding(bitmap)
                }
                var maxL = Float.NEGATIVE_INFINITY
                for (v in logits) if (v > maxL) maxL = v
                val exps = DoubleArray(logits.size)
                var sumE = 0.0
                for (i in logits.indices) {
                    val e = exp((logits[i] - maxL).toDouble())
                    exps[i] = e
                    sumE += e
                }
                val topIdx = logits.indices.sortedByDescending { logits[it] }.take(3)
                val preds = topIdx.mapNotNull { idx ->
                    val entry = classes.getOrNull(idx) ?: return@mapNotNull null
                    MmrPrediction(
                        make = entry.make,
                        model = entry.model,
                        year = entry.year,
                        bodyType = entry.bodyType,
                        confidence = (exps[idx] / sumE.coerceAtLeast(1e-9)).toFloat()
                    )
                }
                return preds to embedding
            }
        }
    }
}
