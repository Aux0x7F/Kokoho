package org.tucsoncommunity.kokoho.posture

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.graphics.Color
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Low-level ONNX Runtime tensor runners for Capture CV:
 * YOLOX-Nano scene detection, focal-normalized rangefinder, dense metric depth,
 * YOLO plate detector, fast-plate-ocr, aspect-preserving letterbox vehicle MMR, and face/periocular embedder.
 */
internal object CaptureCvOnnxRunners {

    data class OcrConfig(
        val imgHeight: Int = 64,
        val imgWidth: Int = 128,
        val maxPlateSlots: Int = 9,
        val alphabet: String = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_",
        val padChar: Char = '_'
    )

    data class ClassEntry(
        val make: String,
        val model: String,
        val year: String,
        val bodyType: String,
        val lengthM: Double = 4.85,
        val widthM: Double = 1.92,
        val heightM: Double = 1.65
    )

    data class PlateBox(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val score: Float
    )

    data class SceneBox(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val score: Float,
        val cocoClass: Int,
        val kind: String,
        val rfCat: Int // 0=car, 1=truck/van, 2=person
    )

    data class DepthMapResult(
        val data: FloatArray,
        val width: Int,
        val height: Int,
        val depthScale: Double,
        val cropX0Norm: Float = 0f,
        val cropY0Norm: Float = 0f,
        val cropWNorm: Float = 1f,
        val cropHNorm: Float = 1f
    )

    data class MmrRunOutput(
        val preds: List<CaptureCvAnalyzer.MmrPrediction>,
        val makeConfidence: Float,
        val bestMake: String,
        val bodyConfidence: Float,
        val bestBodyType: String,
        val yearEst: Float?,
        val embedding: FloatArray,
        val prototypeMatch: CapturePrototypeBank.MatchResult? = null,
        val bgProb: Float = 0f,
        val isPrototypeV4: Boolean = false
    )

    data class AircraftClassEntry(
        val airframeType: String,
        val manufacturer: String,
        val model: String,
        val role: String = ""
    )

    data class AircraftRunOutput(
        val airframeType: String,
        val manufacturer: String,
        val model: String,
        val topCosine: Float,
        val margin: Float,
        val bgProb: Float,
        val airframeTypeConfidence: Float,
        val embedding: FloatArray,
        val accepted: Boolean
    )

    internal val DEFAULT_AIRFRAME_TYPES = listOf(
        "Helicopter",
        "Military Jet",
        "Military Transport",
        "Airliner",
        "Prop / GA",
        "Business Jet",
        "UAV / Drone",
        "Tiltrotor",
        "NOT_AN_AIRCRAFT"
    )

    fun cropWithMargin(
        bitmap: Bitmap,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        mxFrac: Float,
        myFrac: Float
    ): Bitmap {
        val r = CaptureCvPolicy.cropRectWithMargin(bitmap.width, bitmap.height, x1, y1, x2, y2, mxFrac, myFrac)
        return Bitmap.createBitmap(bitmap, r.left, r.top, r.width().coerceAtLeast(1), r.height().coerceAtLeast(1))
    }

    fun cropUpperHeadRegion(bitmap: Bitmap, personBox: SceneBox): Bitmap {
        val bw = (personBox.x2 - personBox.x1).coerceAtLeast(8f)
        val bh = (personBox.y2 - personBox.y1).coerceAtLeast(8f)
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
    fun detectSceneObjects(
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
        rawCands.sortByDescending { it.score }
        val kept = ArrayList<SceneBox>()
        for (c in rawCands) {
            if (kept.none { it.kind == c.kind && boxIou(it, c) > 0.45f }) {
                kept += c
            }
        }
        return kept
    }

    /**
     * Decodes Apache-2.0 D-FINE Nano 6-class `scene_detector_v4_int8.onnx`
     * (`0=VEHICLE`, `1=TACTICAL_APC`, `2=AIRCRAFT`, `3=HELICOPTER`, `4=DRONE`, `5=PERSON`)
     * outputting `[1, N, 6]` (`[x1, y1, x2, y2, score, class_id]`) with automatic detection of
     * normalized `[0..1]` vs input-pixel coordinates.
     */
    fun detectSceneObjectsV4(
        env: OrtEnvironment,
        session: OrtSession,
        bitmap: Bitmap
    ): List<SceneBox> {
        val inputNames = session.inputNames.toList()
        val imgInputName = inputNames.firstOrNull { !it.contains("size", ignoreCase = true) }
            ?: inputNames.firstOrNull()
            ?: return emptyList()
        val info = session.inputInfo[imgInputName]?.info as? TensorInfo
        val shape = info?.shape
        val inH = shape?.getOrNull(2)?.toInt()?.takeIf { it in 128..1280 } ?: 640
        val inW = shape?.getOrNull(3)?.toInt()?.takeIf { it in 128..1280 } ?: 640

        val scale = min(inW.toFloat() / bitmap.width.toFloat(), inH.toFloat() / bitmap.height.toFloat())
        val nw = (bitmap.width * scale).roundToInt().coerceIn(1, inW)
        val nh = (bitmap.height * scale).roundToInt().coerceIn(1, inH)
        val padX = (inW - nw) / 2
        val padY = (inH - nh) / 2
        val resized = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
        val px = IntArray(nw * nh)
        resized.getPixels(px, 0, nw, 0, 0, nw, nh)
        if (resized !== bitmap) resized.recycle()

        val plane = inW * inH
        val buf = FloatArray(3 * plane) { 114f / 255f }
        for (y in 0 until nh) {
            val dstRow = (y + padY) * inW + padX
            val srcRow = y * nw
            for (x in 0 until nw) {
                val c = px[srcRow + x]
                val idx = dstRow + x
                buf[idx] = Color.red(c) / 255f
                buf[plane + idx] = Color.green(c) / 255f
                buf[2 * plane + idx] = Color.blue(c) / 255f
            }
        }

        val sizeInputName = inputNames.firstOrNull { it != imgInputName && it.contains("size", ignoreCase = true) }
        val imgTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), longArrayOf(1, 3, inH.toLong(), inW.toLong()))
        val sizeTensor = sizeInputName?.let {
            OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(inW.toLong(), inH.toLong())), longArrayOf(1, 2))
        }
        try {
            val feeds = LinkedHashMap<String, OnnxTensor>(2)
            feeds[imgInputName] = imgTensor
            if (sizeInputName != null && sizeTensor != null) {
                feeds[sizeInputName] = sizeTensor
            }
            session.run(feeds).use { res ->
                val rows = extract2dFloatRows(res[0].value)
                return decodeSceneV4Rows(
                    rows = rows,
                    imgW = bitmap.width,
                    imgH = bitmap.height,
                    inputW = inW,
                    inputH = inH,
                    scale = scale,
                    padX = padX,
                    padY = padY
                )
            }
        } finally {
            imgTensor.close()
            sizeTensor?.close()
        }
    }

    /** Pure D-FINE Nano 6-class row decoder supporting both normalized `[0..1]` and pixel `[0..inputW]` boxes. */
    internal fun decodeSceneV4Rows(
        rows: List<FloatArray>,
        imgW: Int,
        imgH: Int,
        inputW: Int,
        inputH: Int,
        scale: Float,
        padX: Int,
        padY: Int,
        minScore: Float = 0.35f
    ): List<SceneBox> {
        if (rows.isEmpty() || imgW <= 0 || imgH <= 0 || scale <= 0f) return emptyList()
        var maxCoord = 0f
        for (row in rows) {
            if (row.size < 6) continue
            if (row[4] < minScore) continue
            maxCoord = max(maxCoord, max(max(row[0], row[1]), max(row[2], row[3])))
        }
        val isNormalized = maxCoord in 0.001f..1.5f

        val rawCands = ArrayList<SceneBox>()
        for (row in rows) {
            if (row.size < 6) continue
            val score = row[4]
            if (!score.isFinite() || score < minScore) continue
            val clsId = row[5].roundToInt()
            val (kind, rfCat) = when (clsId) {
                0 -> "VEHICLE" to 0
                1 -> "TACTICAL_APC" to 1
                2 -> "AIRCRAFT" to 0
                3 -> "HELICOPTER" to 0
                4 -> "DRONE" to 0
                5 -> "PERSON" to 2
                else -> continue
            }
            var rx1 = row[0]
            var ry1 = row[1]
            var rx2 = row[2]
            var ry2 = row[3]
            if (isNormalized) {
                rx1 *= inputW.toFloat()
                ry1 *= inputH.toFloat()
                rx2 *= inputW.toFloat()
                ry2 *= inputH.toFloat()
            }
            val x1 = ((rx1 - padX) / scale).coerceIn(0f, imgW.toFloat())
            val y1 = ((ry1 - padY) / scale).coerceIn(0f, imgH.toFloat())
            val x2 = ((rx2 - padX) / scale).coerceIn(0f, imgW.toFloat())
            val y2 = ((ry2 - padY) / scale).coerceIn(0f, imgH.toFloat())
            val minSide = if (kind == "DRONE" || kind == "AIRCRAFT" || kind == "HELICOPTER") 10f else 16f
            if ((x2 - x1) < minSide || (y2 - y1) < minSide) continue
            rawCands += SceneBox(
                x1 = x1,
                y1 = y1,
                x2 = x2,
                y2 = y2,
                score = score,
                cocoClass = clsId,
                kind = kind,
                rfCat = rfCat
            )
        }
        rawCands.sortByDescending { it.score }
        val kept = ArrayList<SceneBox>()
        for (c in rawCands) {
            if (kept.none { it.kind == c.kind && boxIou(it, c) > 0.45f }) {
                kept += c
            }
        }
        return kept
    }

    private fun extract2dFloatRows(raw: Any?): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        if (raw is Array<*>) {
            for (item in raw) {
                when (item) {
                    is FloatArray -> out += item
                    is Array<*> -> {
                        for (sub in item) {
                            if (sub is FloatArray) out += sub
                        }
                    }
                }
            }
        }
        return out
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

    /** Optional dense metric depth (`depth_metric_int8.onnx`), center-cropped to fill (never stretched) and scaled by short-edge FOV. */
    fun runMetricDepth(
        env: OrtEnvironment,
        session: OrtSession,
        bitmap: Bitmap,
        effectiveHfovDeg: Float,
        refHfovDeg: Float
    ): DepthMapResult? {
        val inputName = session.inputNames.firstOrNull() ?: return null
        val info = session.inputInfo[inputName]?.info as? TensorInfo
        val shape = info?.shape
        val inH = shape?.getOrNull(2)?.toInt()?.takeIf { it in 64..640 } ?: 252
        val inW = shape?.getOrNull(3)?.toInt()?.takeIf { it in 64..640 } ?: 252

        val srcW = bitmap.width.coerceAtLeast(1)
        val srcH = bitmap.height.coerceAtLeast(1)
        val side = min(srcW, srcH)
        val cropX0Norm = ((srcW - side) * 0.5f) / srcW.toFloat()
        val cropY0Norm = ((srcH - side) * 0.5f) / srcH.toFloat()
        val cropWNorm = side.toFloat() / srcW.toFloat()
        val cropHNorm = side.toFloat() / srcH.toFloat()

        val resized = org.tucsoncommunity.kokoho.ui.CaptureOrientationGeometry.centerCropToFill(bitmap, inW, inH)
        val px = IntArray(inW * inH)
        resized.getPixels(px, 0, inW, 0, 0, inW, inH)
        if (resized !== bitmap) resized.recycle()

        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val plane = inW * inH
        val buf = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val c = px[i]
            buf[i] = (Color.red(c) / 255f - mean[0]) / std[0]
            buf[plane + i] = (Color.green(c) / 255f - mean[1]) / std[1]
            buf[2 * plane + i] = (Color.blue(c) / 255f - mean[2]) / std[2]
        }

        val shortEdgeFovDeg = CaptureCvPolicy.computeShortEdgeFovDeg(effectiveHfovDeg, srcW, srcH)
        val scale = CaptureCvPolicy.computeIntrinsicsDepthScale(shortEdgeFovDeg, refHfovDeg)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), longArrayOf(1, 3, inH.toLong(), inW.toLong())).use { t ->
            session.run(mapOf(inputName to t)).use { res ->
                val raw = res[0].value ?: return null
                val (flat, outW, outH) = flattenDepthOutput(raw) ?: return null
                return DepthMapResult(
                    data = flat,
                    width = outW,
                    height = outH,
                    depthScale = scale,
                    cropX0Norm = cropX0Norm,
                    cropY0Norm = cropY0Norm,
                    cropWNorm = cropWNorm,
                    cropHNorm = cropHNorm
                )
            }
        }
    }

    private fun flattenDepthOutput(raw: Any): Triple<FloatArray, Int, Int>? {
        // Supports [1, 1, H, W], [1, H, W], or [H, W] float arrays
        var cur: Any? = raw
        while (cur is Array<*> && cur.isNotEmpty() && cur[0] is Array<*> && (cur[0] as Array<*>).firstOrNull() !is FloatArray) {
            cur = cur[0]
        }
        if (cur is Array<*> && cur.isNotEmpty() && cur[0] is Array<*>) {
            val inner = cur[0]
            if (inner is Array<*> && inner.firstOrNull() is FloatArray) {
                cur = inner
            }
        }
        val rows = cur as? Array<*> ?: return null
        val h = rows.size
        val firstRow = rows.firstOrNull() as? FloatArray ?: return null
        val w = firstRow.size
        if (h <= 0 || w <= 0) return null
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val row = rows[y] as? FloatArray ?: continue
            val copyLen = min(w, row.size)
            System.arraycopy(row, 0, out, y * w, copyLen)
        }
        return Triple(out, w, h)
    }

    /** LiDAR-supervised focal-normalized metric rangefinder (`rangefinder_int8.onnx`). */
    fun predictRangefinder(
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
    fun runFacePeriocular(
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
                val full = CaptureCvAnalyzer.l2Normalize((res[0].value as Array<FloatArray>)[0])
                val peri = if (res.size() >= 2) {
                    CaptureCvAnalyzer.l2Normalize((res[1].value as Array<FloatArray>)[0])
                } else {
                    full
                }
                return full to peri
            }
        }
    }

    fun detectPlateBox(env: OrtEnvironment, session: OrtSession, bitmap: Bitmap): PlateBox? {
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

                fun consider(sc: Float, bx1: Float, by1: Float, bx2: Float, by2: Float) {
                    if (sc <= bestScore) return
                    val bw = bx2 - bx1
                    val bh = by2 - by1
                    if (bw <= 2f || bh <= 2f) return
                    val aspect = bw / bh
                    // Filter out non-rectangular square/vertical blobs so real plates are not shadowed
                    if (aspect !in 1.15f..4.00f) return
                    bestScore = sc
                    bestBox = floatArrayOf(bx1, by1, bx2, by2)
                }

                if (raw is Array<*>) {
                    for (item in raw) {
                        when (item) {
                            is FloatArray -> {
                                if (item.size >= 7) {
                                    consider(item[6], item[1], item[2], item[3], item[4])
                                } else if (item.size == 6 || item.size == 5) {
                                    consider(item[4], item[0], item[1], item[2], item[3])
                                }
                            }
                            is Array<*> -> {
                                for (sub in item) {
                                    if (sub is FloatArray && sub.size >= 5) {
                                        if (sub.size >= 7) {
                                            consider(sub[6], sub[1], sub[2], sub[3], sub[4])
                                        } else {
                                            consider(sub[4], sub[0], sub[1], sub[2], sub[3])
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val box = bestBox ?: return null
                val maxBoxCoord = max(max(box[0], box[1]), max(box[2], box[3]))
                val isNorm = maxBoxCoord in 0.001f..1.5f
                val bx1 = if (isNorm) box[0] * sz else box[0]
                val by1 = if (isNorm) box[1] * sz else box[1]
                val bx2 = if (isNorm) box[2] * sz else box[2]
                val by2 = if (isNorm) box[3] * sz else box[3]
                val x1 = ((bx1 - padX) / scale).roundToInt().coerceIn(0, bitmap.width - 2)
                val y1 = ((by1 - padY) / scale).roundToInt().coerceIn(0, bitmap.height - 2)
                val x2 = ((bx2 - padX) / scale).roundToInt().coerceIn(x1 + 2, bitmap.width)
                val y2 = ((by2 - padY) / scale).roundToInt().coerceIn(y1 + 2, bitmap.height)
                return PlateBox(x1, y1, x2, y2, bestScore)
            }
        }
    }

    fun runPlateOcr(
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
        val isUint8 = info?.type == OnnxJavaType.UINT8
        val tensor = if (isUint8) {
            val bytes = ByteArray(w * h * 3)
            var bi = 0
            for (c in px) {
                bytes[bi++] = Color.red(c).toByte()
                bytes[bi++] = Color.green(c).toByte()
                bytes[bi++] = Color.blue(c).toByte()
            }
            OnnxTensor.createTensor(env, ByteBuffer.wrap(bytes), longArrayOf(1, h.toLong(), w.toLong(), 3), OnnxJavaType.UINT8)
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

    /**
     * Aspect-preserving letterbox Vehicle MMR padded with ImageNet mean RGB (124, 116, 104)
     * so wide vans/trucks never lose grilles, headlights, taillights, or badges.
     */
    fun runVehicleMmr(
        env: OrtEnvironment,
        session: OrtSession,
        inputSize: Int,
        classes: List<ClassEntry>,
        makes: List<String>,
        bodyTypes: List<String>,
        bitmap: Bitmap
    ): MmrRunOutput {
        val sz = inputSize.coerceIn(128, 384)
        val letterboxed = CaptureCvPolicy.letterboxBitmap(bitmap, sz, padR = 124, padG = 116, padB = 104)
        val px = IntArray(sz * sz)
        letterboxed.getPixels(px, 0, sz, 0, 0, sz, sz)
        if (letterboxed !== bitmap) letterboxed.recycle()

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
                    CaptureCvAnalyzer.l2Normalize((res[4].value as Array<FloatArray>)[0])
                } else if (res.size() >= 2) {
                    CaptureCvAnalyzer.l2Normalize((res[1].value as Array<FloatArray>)[0])
                } else {
                    CaptureCvAnalyzer.computeFallbackVisualEmbedding(bitmap)
                }
                val yearEst = if (isV2) {
                    val yNorm = (res[2].value as Array<FloatArray>)[0][0]
                    (1990f + yNorm * 40f).coerceIn(1990f, 2026f)
                } else null

                val clsProbs = softmax(logits)
                val topIdx = logits.indices.sortedByDescending { logits[it] }.take(3)
                val preds = topIdx.mapNotNull { idx ->
                    val entry = classes.getOrNull(idx) ?: return@mapNotNull null
                    CaptureCvAnalyzer.MmrPrediction(
                        make = entry.make,
                        model = entry.model,
                        year = entry.year,
                        bodyType = entry.bodyType,
                        confidence = clsProbs[idx],
                        widthM = entry.widthM
                    )
                }

                // Calibrated marginal probabilities over make and body type across all classes
                val marginalMake = HashMap<String, Float>()
                val marginalBody = HashMap<String, Float>()
                for (idx in clsProbs.indices) {
                    val entry = classes.getOrNull(idx) ?: continue
                    val p = clsProbs[idx]
                    if (entry.make.isNotBlank()) {
                        marginalMake[entry.make] = (marginalMake[entry.make] ?: 0f) + p
                    }
                    if (entry.bodyType.isNotBlank()) {
                        marginalBody[entry.bodyType] = (marginalBody[entry.bodyType] ?: 0f) + p
                    }
                }
                val topMargMake = marginalMake.maxByOrNull { it.value }
                var bestMake = topMargMake?.key ?: preds.firstOrNull()?.make.orEmpty()
                var makeConf = max(preds.firstOrNull()?.confidence ?: 0f, topMargMake?.value ?: 0f)

                if (isV2 && makes.isNotEmpty()) {
                    val mLogits = (res[1].value as Array<FloatArray>)[0]
                    val mProbs = softmax(mLogits)
                    var bestMIdx = -1
                    var bestMProb = 0f
                    for (i in mProbs.indices) {
                        if (mProbs[i] > bestMProb) {
                            bestMProb = mProbs[i]
                            bestMIdx = i
                        }
                    }
                    if (bestMIdx in makes.indices && bestMProb > makeConf) {
                        makeConf = bestMProb
                        bestMake = makes[bestMIdx]
                    }
                }

                val topMargBody = marginalBody.maxByOrNull { it.value }
                var bestBodyType = topMargBody?.key ?: preds.firstOrNull()?.bodyType.orEmpty()
                var bodyConf = max(preds.firstOrNull()?.confidence ?: 0f, topMargBody?.value ?: 0f)

                if (isV2) {
                    runCatching {
                        val bLogits = (res[3].value as Array<FloatArray>)[0]
                        val bProbs = softmax(bLogits)
                        var bestBIdx = -1
                        var bestBProb = 0f
                        for (i in bProbs.indices) {
                            if (bProbs[i] > bestBProb) {
                                bestBProb = bProbs[i]
                                bestBIdx = i
                            }
                        }
                        if (bestBProb > bodyConf) {
                            bodyConf = bestBProb
                            if (bestBIdx in bodyTypes.indices) {
                                bestBodyType = bodyTypes[bestBIdx]
                            }
                        }
                    }
                }

                return MmrRunOutput(
                    preds = preds,
                    makeConfidence = makeConf,
                    bestMake = bestMake,
                    bodyConfidence = bodyConf,
                    bestBodyType = bestBodyType,
                    yearEst = yearEst,
                    embedding = embedding
                )
            }
        }
    }

    /**
     * CV4 Ground VMMR runner (`ground_vmmr_v4_int8.onnx` + `ground_prototypes_v4.fp16`):
     * outputs `embedding [1, 256]`, `make_logits`, `year_norm`, `body_logits`, `bg_logit`,
     * and performs open-set Sub-center ArcFace prototype matching + 256-d Re-ID extraction.
     */
    fun runGroundVmmrV4(
        env: OrtEnvironment,
        session: OrtSession,
        inputSize: Int,
        prototypeBank: CapturePrototypeBank,
        classes: List<ClassEntry>,
        makes: List<String>,
        bodyTypes: List<String>,
        bitmap: Bitmap
    ): MmrRunOutput {
        val sz = inputSize.coerceIn(128, 384)
        val buf = buildLetterboxedImageNetTensor(bitmap, sz)
        val inputName = session.inputNames.first()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), longArrayOf(1, 3, sz.toLong(), sz.toLong())).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { res ->
                val rawEmb = readNamedOrIndexedFloat1d(res, listOf("embedding", "emb", "embed"), 0)
                val embedding = if (rawEmb != null && rawEmb.isNotEmpty()) {
                    CaptureCvAnalyzer.l2Normalize(rawEmb)
                } else {
                    CaptureCvAnalyzer.computeFallbackVisualEmbedding(bitmap)
                }
                val match = prototypeBank.match(embedding)
                val top3 = prototypeBank.topK(embedding, 3)
                val preds = top3.mapNotNull { (idx, cos) ->
                    val entry = classes.getOrNull(idx) ?: return@mapNotNull null
                    CaptureCvAnalyzer.MmrPrediction(
                        make = entry.make,
                        model = entry.model,
                        year = entry.year,
                        bodyType = entry.bodyType,
                        confidence = cos.coerceIn(0f, 1f),
                        widthM = entry.widthM
                    )
                }

                val makeLogits = readNamedOrIndexedFloat1d(res, listOf("make_logits", "make"), 1)
                var bestMake = preds.firstOrNull()?.make.orEmpty()
                var makeConf = preds.firstOrNull()?.confidence ?: 0f
                if (makeLogits != null && makeLogits.isNotEmpty() && makes.isNotEmpty()) {
                    val mProbs = softmax(makeLogits)
                    var bestIdx = -1
                    var bestP = 0f
                    for (i in mProbs.indices) {
                        if (mProbs[i] > bestP) {
                            bestP = mProbs[i]
                            bestIdx = i
                        }
                    }
                    if (bestIdx in makes.indices && bestP > makeConf) {
                        makeConf = bestP
                        bestMake = makes[bestIdx]
                    }
                }

                val yearArr = readNamedOrIndexedFloat1d(res, listOf("year_norm", "year"), 2)
                val yearEst = yearArr?.firstOrNull()?.takeIf { it.isFinite() }?.let { yNorm ->
                    if (yNorm > 1900f) yNorm.coerceIn(1990f, 2027f) else (1990f + yNorm * 40f).coerceIn(1990f, 2027f)
                }

                val bodyLogits = readNamedOrIndexedFloat1d(res, listOf("body_logits", "body_type_logits", "body"), 3)
                var bestBodyType = preds.firstOrNull()?.bodyType.orEmpty()
                var bodyConf = preds.firstOrNull()?.confidence ?: 0f
                if (bodyLogits != null && bodyLogits.isNotEmpty()) {
                    val bProbs = softmax(bodyLogits)
                    var bestIdx = -1
                    var bestP = 0f
                    for (i in bProbs.indices) {
                        if (bProbs[i] > bestP) {
                            bestP = bProbs[i]
                            bestIdx = i
                        }
                    }
                    if (bestP > bodyConf && bestIdx in bodyTypes.indices) {
                        bodyConf = bestP
                        bestBodyType = bodyTypes[bestIdx]
                    }
                }

                val bgArr = readNamedOrIndexedFloat1d(res, listOf("bg_logit", "bg_logits", "background_logit"), 4)
                val bgProb = decodeBgProb(bgArr)

                return MmrRunOutput(
                    preds = preds,
                    makeConfidence = makeConf,
                    bestMake = bestMake,
                    bodyConfidence = bodyConf,
                    bestBodyType = bestBodyType,
                    yearEst = yearEst,
                    embedding = embedding,
                    prototypeMatch = match,
                    bgProb = bgProb,
                    isPrototypeV4 = true
                )
            }
        }
    }

    /**
     * CV4 Aircraft / Helicopter / Drone runner (`aircraft_v4_int8.onnx` + `aircraft_prototypes_v4.fp16`):
     * outputs `embedding [1, 256]`, `airframe_type_logits`, `mfr_logits`, `bg_logit`,
     * and matches fine-grained aircraft/helicopter/drone classes via [CapturePrototypeBank].
     */
    fun runAircraftV4(
        env: OrtEnvironment,
        session: OrtSession,
        inputSize: Int,
        prototypeBank: CapturePrototypeBank,
        classes: List<AircraftClassEntry>,
        airframeTypes: List<String>,
        manufacturers: List<String>,
        bitmap: Bitmap,
        minCosine: Float = CapturePrototypeBank.DEFAULT_MIN_COSINE,
        minMargin: Float = CapturePrototypeBank.DEFAULT_MIN_MARGIN,
        maxBgProb: Float = CapturePrototypeBank.DEFAULT_MAX_BG_PROB
    ): AircraftRunOutput {
        val sz = inputSize.coerceIn(128, 384)
        val buf = buildLetterboxedImageNetTensor(bitmap, sz)
        val inputName = session.inputNames.first()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), longArrayOf(1, 3, sz.toLong(), sz.toLong())).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { res ->
                val rawEmb = readNamedOrIndexedFloat1d(res, listOf("embedding", "emb", "embed"), 0)
                val embedding = if (rawEmb != null && rawEmb.isNotEmpty()) {
                    CaptureCvAnalyzer.l2Normalize(rawEmb)
                } else {
                    CaptureCvAnalyzer.computeFallbackVisualEmbedding(bitmap)
                }
                val match = prototypeBank.match(embedding)
                val matchedEntry = classes.getOrNull(match.classIdx)

                val typeLabels = airframeTypes.ifEmpty { DEFAULT_AIRFRAME_TYPES }
                val typeLogits = readNamedOrIndexedFloat1d(res, listOf("airframe_type_logits", "type_logits", "airframe_type"), 1)
                var bestType = ""
                var bestTypeConf = 0f
                if (typeLogits != null && typeLogits.isNotEmpty()) {
                    val tProbs = softmax(typeLogits)
                    var bestIdx = -1
                    for (i in tProbs.indices) {
                        if (tProbs[i] > bestTypeConf) {
                            bestTypeConf = tProbs[i]
                            bestIdx = i
                        }
                    }
                    if (bestIdx in typeLabels.indices) {
                        bestType = typeLabels[bestIdx]
                    }
                }

                val mfrLogits = readNamedOrIndexedFloat1d(res, listOf("mfr_logits", "manufacturer_logits", "mfr"), 2)
                var bestMfr = ""
                if (mfrLogits != null && mfrLogits.isNotEmpty() && manufacturers.isNotEmpty()) {
                    val mProbs = softmax(mfrLogits)
                    var bestIdx = -1
                    var bestP = 0f
                    for (i in mProbs.indices) {
                        if (mProbs[i] > bestP) {
                            bestP = mProbs[i]
                            bestIdx = i
                        }
                    }
                    if (bestIdx in manufacturers.indices && bestP >= 0.55f) {
                        bestMfr = manufacturers[bestIdx]
                    }
                }

                val bgArr = readNamedOrIndexedFloat1d(res, listOf("bg_logit", "bg_logits", "background_logit"), 3)
                val bgProb = decodeBgProb(bgArr)

                val negativeType = CaptureCvPolicy.isNegativeClassToken(bestType) && bestTypeConf >= 0.50f
                val negativeMatch = matchedEntry != null &&
                    (CaptureCvPolicy.isNegativeClassToken(matchedEntry.airframeType) ||
                        CaptureCvPolicy.isNegativeClassToken(matchedEntry.model))
                val accepted = !negativeType && !negativeMatch &&
                    matchedEntry != null &&
                    CapturePrototypeBank.acceptsOpenSet(match, minCosine, minMargin, bgProb, maxBgProb)

                val resolvedType = when {
                    accepted -> matchedEntry!!.airframeType.ifBlank { bestType }
                    !CaptureCvPolicy.isNegativeClassToken(bestType) && bestTypeConf >= 0.55f -> bestType
                    else -> ""
                }
                val resolvedMfr = if (accepted) matchedEntry!!.manufacturer.ifBlank { bestMfr } else bestMfr
                val resolvedModel = if (accepted) matchedEntry!!.model else ""

                return AircraftRunOutput(
                    airframeType = resolvedType,
                    manufacturer = resolvedMfr,
                    model = resolvedModel,
                    topCosine = match.topCosine.coerceIn(0f, 1f),
                    margin = match.margin,
                    bgProb = bgProb,
                    airframeTypeConfidence = bestTypeConf,
                    embedding = embedding,
                    accepted = accepted
                )
            }
        }
    }

    private fun buildLetterboxedImageNetTensor(bitmap: Bitmap, sz: Int): FloatArray {
        val letterboxed = CaptureCvPolicy.letterboxBitmap(bitmap, sz, padR = 124, padG = 116, padB = 104)
        val px = IntArray(sz * sz)
        letterboxed.getPixels(px, 0, sz, 0, 0, sz, sz)
        if (letterboxed !== bitmap) letterboxed.recycle()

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
        return buf
    }

    private fun readNamedOrIndexedFloat1d(
        res: OrtSession.Result,
        preferredNames: List<String>,
        fallbackIndex: Int
    ): FloatArray? {
        for (name in preferredNames) {
            val opt = res.get(name)
            if (opt.isPresent) {
                extractFloat1d(opt.get().value)?.let { return it }
            }
        }
        if (fallbackIndex in 0 until res.size()) {
            return extractFloat1d(res[fallbackIndex].value)
        }
        return null
    }

    private fun extractFloat1d(raw: Any?): FloatArray? = when (raw) {
        is FloatArray -> raw
        is Array<*> -> (raw.firstOrNull() as? FloatArray)
            ?: (raw.firstOrNull() as? Array<*>)?.firstOrNull() as? FloatArray
        is Float -> floatArrayOf(raw)
        else -> null
    }

    private fun decodeBgProb(bgArr: FloatArray?): Float {
        if (bgArr == null || bgArr.isEmpty()) return 0f
        return if (bgArr.size == 1) {
            val x = bgArr[0].coerceIn(-20f, 20f).toDouble()
            (1.0 / (1.0 + exp(-x))).toFloat()
        } else {
            val probs = softmax(bgArr)
            probs.getOrElse(1) { probs[0] }
        }
    }

    fun softmax(logits: FloatArray): FloatArray {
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
