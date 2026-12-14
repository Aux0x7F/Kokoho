package org.tucsoncommunity.kokoho.posture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Pure, single-source Capture CV post-processing, gating, letterbox preprocessing,
 * hierarchical MMR abstention, dense metric depth sampling, and shade-aware color logic.
 */
object CaptureCvPolicy {

    private val NEGATIVE_TOKENS = setOf(
        "NOT_A_VEHICLE",
        "NOT_AN_AIRCRAFT",
        "BACKGROUND",
        "NON_VEHICLE",
        "NON_AIRCRAFT",
        "NONE",
        "UNKNOWN"
    )

    private val TACTICAL_APC_BODY_TOKENS = setOf(
        "APC", "MRAP", "ARMORED", "ARMORED_VEHICLE"
    )

    private val MILITARY_GROUND_BODY_TOKENS = setOf(
        "MILITARY", "TACTICAL", "TANK", "IFV", "HMMWV", "JLTV"
    )

    data class NormBox(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float
    )

    data class LivePlateCandidate(
        val x1Norm: Float,
        val y1Norm: Float,
        val x2Norm: Float,
        val y2Norm: Float,
        val score: Float,
        val plateText: String = "",
        val ocrConfidence: Float = 0f,
        val distanceM: Double? = null
    )

    data class HierarchicalMmrDecision(
        val rejectedAsBackground: Boolean,
        val make: String,
        val model: String,
        val year: String,
        val bodyType: String,
        val mmrConfidence: Float,
        val makeConfidence: Float,
        val widthM: Double?
    )

    /**
     * Computes exact integer crop bounds with fractional margins clamped inside the image.
     */
    fun cropRectWithMargin(
        imgW: Int,
        imgH: Int,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        mxFrac: Float,
        myFrac: Float
    ): Rect {
        val safeW = imgW.coerceAtLeast(2)
        val safeH = imgH.coerceAtLeast(2)
        val bw = (x2 - x1).coerceAtLeast(1)
        val bh = (y2 - y1).coerceAtLeast(1)
        val mx = (bw * mxFrac).roundToInt()
        val my = (bh * myFrac).roundToInt()
        val cx1 = (x1 - mx).coerceIn(0, (safeW - 2).coerceAtLeast(0))
        val cy1 = (y1 - my).coerceIn(0, (safeH - 2).coerceAtLeast(0))
        val cx2 = (x2 + mx).coerceIn(cx1 + 2, safeW)
        val cy2 = (y2 + my).coerceIn(cy1 + 2, safeH)
        return Rect(cx1, cy1, cx2, cy2)
    }

    /**
     * Validates a candidate US license plate detected inside a Stage-1 VEHICLE ROI.
     */
    fun isValidVehicleRoiPlate(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        score: Float
    ): Boolean {
        val pw = (x2 - x1).toFloat()
        val ph = (y2 - y1).toFloat()
        if (pw <= 1f || ph <= 1f) return false
        val aspect = pw / ph
        return score >= 0.40f && aspect in 1.20f..3.80f
    }

    /**
     * Strict close-up tailgate fallback when the user is 2-4 ft behind a bumper and YOLOX
     * finds no full vehicle box. Vetoed whenever any PERSON box is present in the frame.
     */
    fun isValidCloseUpTailgatePlate(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        score: Float,
        imgW: Int,
        hasAnyVehicle: Boolean,
        hasAnyPerson: Boolean,
        ocrText: String,
        ocrConf: Float
    ): Boolean {
        if (hasAnyVehicle || hasAnyPerson || imgW <= 0) return false
        val pw = (x2 - x1).toFloat()
        val ph = (y2 - y1).toFloat()
        if (pw <= 1f || ph <= 1f) return false
        val aspect = pw / ph
        val widthFrac = pw / imgW.toFloat()
        val cleanText = ocrText.trim()
        return score >= 0.55f &&
            aspect in 1.30f..3.50f &&
            widthFrac >= 0.12f &&
            cleanText.length in 4..8 &&
            ocrConf >= 0.55f
    }

    /**
     * Lightweight 2-frame temporal persistence filter for live HUD PLATE boxes:
     * keeps a candidate if it overlaps a previous-frame plate box (IoU >= 0.35 within 1.5 s)
     * OR is immediately OCR-confirmed (length 4..8 and ocrConf >= 0.65).
     */
    class LivePlateTemporalGate(private val maxGapMs: Long = 1500L) {
        private var prevBoxes: List<NormBox> = emptyList()
        private var prevTimeMs: Long = 0L

        @Synchronized
        fun reset() {
            prevBoxes = emptyList()
            prevTimeMs = 0L
        }

        @Synchronized
        fun filter(
            candidates: List<LivePlateCandidate>,
            nowMs: Long = System.currentTimeMillis()
        ): List<LivePlateCandidate> {
            val validPrev = if (nowMs - prevTimeMs <= maxGapMs) prevBoxes else emptyList()
            val kept = candidates.filter { cand ->
                val ocrConfirmed = cand.plateText.trim().length in 4..8 && cand.ocrConfidence >= 0.65f
                if (ocrConfirmed) {
                    true
                } else {
                    val curBox = NormBox(cand.x1Norm, cand.y1Norm, cand.x2Norm, cand.y2Norm)
                    validPrev.any { prev -> normBoxIou(prev, curBox) >= 0.35f }
                }
            }
            prevBoxes = candidates.map { NormBox(it.x1Norm, it.y1Norm, it.x2Norm, it.y2Norm) }
            prevTimeMs = nowMs
            return kept
        }
    }

    fun normBoxIou(a: NormBox, b: NormBox): Float {
        val ix1 = max(a.x1, b.x1)
        val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2)
        val iy2 = min(a.y2, b.y2)
        val inter = max(0f, ix2 - ix1) * max(0f, iy2 - iy1)
        if (inter <= 0f) return 0f
        val areaA = max(0f, a.x2 - a.x1) * max(0f, a.y2 - a.y1)
        val areaB = max(0f, b.x2 - b.x1) * max(0f, b.y2 - b.y1)
        return inter / (areaA + areaB - inter).coerceAtLeast(1e-6f)
    }

    /**
     * Aspect-preserving letterbox resize padded with ImageNet mean RGB (124, 116, 104)
     * so wide vans, trucks, and pickups retain grilles, headlights, taillights, and badges.
     */
    fun letterboxBitmap(
        src: Bitmap,
        targetSize: Int,
        padR: Int = 124,
        padG: Int = 116,
        padB: Int = 104
    ): Bitmap {
        val sz = targetSize.coerceAtLeast(16)
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val scale = min(sz.toFloat() / w.toFloat(), sz.toFloat() / h.toFloat())
        val nw = (w * scale).roundToInt().coerceIn(1, sz)
        val nh = (h * scale).roundToInt().coerceIn(1, sz)
        val padX = (sz - nw) / 2
        val padY = (sz - nh) / 2
        val out = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        out.eraseColor(Color.rgb(padR, padG, padB))
        val canvas = Canvas(out)
        val dst = Rect(padX, padY, padX + nw, padY + nh)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, null, dst, paint)
        return out
    }

    fun isNegativeClassToken(token: String?): Boolean {
        val norm = token?.trim()?.uppercase()?.replace('-', '_')?.replace(' ', '_') ?: return true
        return norm.isEmpty() || norm in NEGATIVE_TOKENS
    }

    /**
     * Calibrated hierarchical MMR abstention:
     * 1. Rejects explicit NOT_A_VEHICLE / BACKGROUND classes immediately.
     * 2. Full Make + Model + Year requires best >= 0.55 and ((best - second) >= 0.10 or best >= 0.65).
     * 3. Make + BodyType only when best < 0.55 but makeConf >= 0.62 (model & year left blank).
     * 4. Otherwise leaves Make, Model, and Year honestly blank and keeps BodyType only if
     *    bodyConf >= 0.55 or YOLOX detected a bus/truck (COCO 5 or 7 -> "Truck/Van").
     */
    fun resolveHierarchicalMmrDecision(
        preds: List<CaptureCvAnalyzer.MmrPrediction>,
        makeConf: Float,
        bestMake: String = preds.firstOrNull()?.make.orEmpty(),
        bodyConf: Float = preds.firstOrNull()?.confidence ?: 0f,
        bestBodyType: String = preds.firstOrNull()?.bodyType.orEmpty(),
        yoloxCocoClass: Int? = null
    ): HierarchicalMmrDecision {
        val fallbackHeavyBody = if (yoloxCocoClass == 5 || yoloxCocoClass == 7) "Truck/Van" else ""
        val best = preds.firstOrNull()
            ?: return HierarchicalMmrDecision(
                rejectedAsBackground = false,
                make = "",
                model = "",
                year = "",
                bodyType = fallbackHeavyBody,
                mmrConfidence = 0f,
                makeConfidence = 0f,
                widthM = null
            )

        if (isNegativeClassToken(best.make) || isNegativeClassToken(best.model) || isNegativeClassToken(best.bodyType)) {
            return HierarchicalMmrDecision(
                rejectedAsBackground = true,
                make = "",
                model = "",
                year = "",
                bodyType = "",
                mmrConfidence = 0f,
                makeConfidence = 0f,
                widthM = null
            )
        }

        val secondConf = preds.getOrNull(1)?.confidence ?: 0f
        val margin = best.confidence - secondConf

        if (best.confidence >= 0.55f && (margin >= 0.10f || best.confidence >= 0.65f)) {
            return HierarchicalMmrDecision(
                rejectedAsBackground = false,
                make = best.make.trim(),
                model = best.model.trim(),
                year = best.year.trim(),
                bodyType = best.bodyType.trim(),
                mmrConfidence = best.confidence,
                makeConfidence = max(makeConf, best.confidence),
                widthM = best.widthM
            )
        }

        val cleanMake = bestMake.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val cleanBody = bestBodyType.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()

        if (makeConf >= 0.62f && cleanMake.isNotEmpty()) {
            val resolvedBody = when {
                bodyConf >= 0.55f && cleanBody.isNotEmpty() -> cleanBody
                fallbackHeavyBody.isNotEmpty() -> fallbackHeavyBody
                cleanBody.isNotEmpty() -> cleanBody
                else -> ""
            }
            return HierarchicalMmrDecision(
                rejectedAsBackground = false,
                make = cleanMake,
                model = "",
                year = "",
                bodyType = resolvedBody,
                mmrConfidence = best.confidence,
                makeConfidence = makeConf,
                widthM = best.widthM
            )
        }

        val abstainedBody = when {
            bodyConf >= 0.55f && cleanBody.isNotEmpty() -> cleanBody
            fallbackHeavyBody.isNotEmpty() -> fallbackHeavyBody
            else -> ""
        }
        return HierarchicalMmrDecision(
            rejectedAsBackground = false,
            make = "",
            model = "",
            year = "",
            bodyType = abstainedBody,
            mmrConfidence = 0f,
            makeConfidence = 0f,
            widthM = null
        )
    }

    /**
     * Open-set prototype-bank Ground VMMR v4 decision:
     * 1. Rejects when `bgProb >= maxBgProb` or matched class is a negative/background token.
     * 2. Accepts full Make + Model + Year strictly when [CapturePrototypeBank.acceptsOpenSet] holds.
     * 3. Falls back cleanly to make-only (`makeConf >= 0.62`) or body-type-only (`bodyConf >= 0.55`)
     *    when open-set cosine or margin abstains, never hallucinating a model.
     */
    internal fun resolvePrototypeMmrDecision(
        match: CapturePrototypeBank.MatchResult,
        classes: List<CaptureCvOnnxRunners.ClassEntry>,
        makeConf: Float,
        bestMake: String,
        bodyConf: Float,
        bestBodyType: String,
        yearEst: Float? = null,
        bgProb: Float = 0f,
        minCosine: Float = CapturePrototypeBank.DEFAULT_MIN_COSINE,
        minMargin: Float = CapturePrototypeBank.DEFAULT_MIN_MARGIN,
        maxBgProb: Float = CapturePrototypeBank.DEFAULT_MAX_BG_PROB,
        isTacticalApc: Boolean = false
    ): HierarchicalMmrDecision {
        if (bgProb >= maxBgProb) {
            return HierarchicalMmrDecision(
                rejectedAsBackground = true,
                make = "",
                model = "",
                year = "",
                bodyType = "",
                mmrConfidence = 0f,
                makeConfidence = 0f,
                widthM = null
            )
        }
        val matchedEntry = classes.getOrNull(match.classIdx)
        if (matchedEntry != null &&
            (isNegativeClassToken(matchedEntry.make) || isNegativeClassToken(matchedEntry.model))
        ) {
            return HierarchicalMmrDecision(
                rejectedAsBackground = true,
                make = "",
                model = "",
                year = "",
                bodyType = "",
                mmrConfidence = 0f,
                makeConfidence = 0f,
                widthM = null
            )
        }

        val cleanMake = bestMake.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val cleanBody = bestBodyType.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val fallbackBody = when {
            bodyConf >= 0.55f && cleanBody.isNotEmpty() -> cleanBody
            isTacticalApc -> "APC"
            else -> ""
        }

        if (matchedEntry != null && CapturePrototypeBank.acceptsOpenSet(match, minCosine, minMargin, bgProb, maxBgProb)) {
            val resolvedYear = matchedEntry.year.trim().ifBlank {
                yearEst?.takeIf { it.isFinite() && it in 1990f..2027f }?.roundToInt()?.toString().orEmpty()
            }
            val resolvedBody = matchedEntry.bodyType.trim().takeIf { !isNegativeClassToken(it) }
                ?: fallbackBody
            return HierarchicalMmrDecision(
                rejectedAsBackground = false,
                make = matchedEntry.make.trim(),
                model = matchedEntry.model.trim(),
                year = resolvedYear,
                bodyType = resolvedBody,
                mmrConfidence = match.topCosine.coerceIn(0f, 1f),
                makeConfidence = max(makeConf, match.topCosine.coerceIn(0f, 1f)),
                widthM = matchedEntry.widthM
            )
        }

        if (makeConf >= 0.62f && cleanMake.isNotEmpty()) {
            return HierarchicalMmrDecision(
                rejectedAsBackground = false,
                make = cleanMake,
                model = "",
                year = "",
                bodyType = fallbackBody,
                mmrConfidence = match.topCosine.coerceIn(0f, 1f),
                makeConfidence = makeConf,
                widthM = matchedEntry?.widthM
            )
        }

        return HierarchicalMmrDecision(
            rejectedAsBackground = false,
            make = "",
            model = "",
            year = "",
            bodyType = fallbackBody,
            mmrConfidence = 0f,
            makeConfidence = 0f,
            widthM = null
        )
    }

    /**
     * Formats the live HUD bounding-box label (before the overlay appends ` · <distance> ft`)
     * for `VEHICLE` and `TACTICAL_APC` detections:
     * - Confident civilian vehicle: `Vehicle · 2014 Mazda CX-5` (HUD renders `Vehicle · 2014 Mazda CX-5 · 8 ft`)
     * - Confident tactical APC: `APC · Lenco BearCat` (HUD renders `APC · Lenco BearCat · 45 ft`)
     * - Confident military vehicle: `Military · Oshkosh JLTV`
     * - Abstaining vehicle: `Vehicle` (or `White Van` when body color + body type are known)
     */
    fun formatLiveVehicleBadgeLabel(
        kind: String,
        make: String,
        model: String,
        year: String = "",
        bodyType: String = "",
        color: String = "",
        cocoClass: Int? = null
    ): String {
        val cleanMake = make.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val cleanModel = model.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val cleanYear = year.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val cleanBody = bodyType.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val cleanColor = color.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val bodyUp = cleanBody.uppercase().replace(' ', '_').replace('-', '_')
        val isApcKind = kind.equals("TACTICAL_APC", ignoreCase = true)
        val isApcBody = bodyUp in TACTICAL_APC_BODY_TOKENS
        val isMilBody = bodyUp in MILITARY_GROUND_BODY_TOKENS

        val prefix = when {
            isApcBody -> "APC"
            isMilBody -> "Military"
            isApcKind -> "APC"
            else -> "Vehicle"
        }

        if (cleanMake.isNotEmpty() && cleanModel.isNotEmpty()) {
            val mm = if (cleanModel.startsWith(cleanMake, ignoreCase = true)) {
                cleanModel
            } else {
                "$cleanMake $cleanModel"
            }
            val includeYear = cleanYear.isNotEmpty() && prefix == "Vehicle"
            return if (includeYear) "$prefix · $cleanYear $mm" else "$prefix · $mm"
        }
        if (cleanMake.isNotEmpty()) {
            return if (cleanBody.isNotEmpty() &&
                !cleanBody.equals("Vehicle", ignoreCase = true) &&
                !cleanBody.equals(prefix, ignoreCase = true)
            ) {
                "$prefix · $cleanMake $cleanBody"
            } else {
                "$prefix · $cleanMake"
            }
        }
        if (prefix != "Vehicle") return prefix
        if (cleanColor.isNotEmpty() && cleanBody.isNotEmpty() && !cleanBody.equals("Vehicle", ignoreCase = true)) {
            return "$cleanColor $cleanBody"
        }
        if (cocoClass == 5 || cocoClass == 7) return "Truck/Van"
        return "Vehicle"
    }

    const val AIRCRAFT_MIN_CROP_SHORT_EDGE_PX = 32
    const val AIRCRAFT_FULL_DETAIL_CROP_SHORT_EDGE_PX = 44
    const val AIRCRAFT_SMALL_CROP_MIN_COSINE = 0.60f
    const val AIRCRAFT_SMALL_CROP_MIN_MARGIN = 0.12f

    data class AircraftCropGate(
        val shouldRunFineGrained: Boolean,
        val effectiveMinCosine: Float,
        val effectiveMinMargin: Float
    )

    /**
     * Guards fine-grained aircraft prototype classification (`aircraft_v4`) against distant sky-speck
     * hallucinations:
     * - Short edge < 32 px: skip fine-grained classification completely and keep generic kind/ADS-B label.
     * - Short edge in 32..43 px: require stricter cosine (>= 0.60) and margin (>= 0.12) thresholds.
     * - Short edge >= 44 px: run with normal thresholds unchanged.
     */
    fun resolveAircraftCropGate(
        cropWidthPx: Int,
        cropHeightPx: Int,
        normalMinCosine: Float,
        normalMinMargin: Float
    ): AircraftCropGate {
        val shortEdgePx = min(cropWidthPx, cropHeightPx)
        return when {
            shortEdgePx < AIRCRAFT_MIN_CROP_SHORT_EDGE_PX -> AircraftCropGate(
                shouldRunFineGrained = false,
                effectiveMinCosine = max(normalMinCosine, AIRCRAFT_SMALL_CROP_MIN_COSINE),
                effectiveMinMargin = max(normalMinMargin, AIRCRAFT_SMALL_CROP_MIN_MARGIN)
            )
            shortEdgePx < AIRCRAFT_FULL_DETAIL_CROP_SHORT_EDGE_PX -> AircraftCropGate(
                shouldRunFineGrained = true,
                effectiveMinCosine = max(normalMinCosine, AIRCRAFT_SMALL_CROP_MIN_COSINE),
                effectiveMinMargin = max(normalMinMargin, AIRCRAFT_SMALL_CROP_MIN_MARGIN)
            )
            else -> AircraftCropGate(
                shouldRunFineGrained = true,
                effectiveMinCosine = normalMinCosine,
                effectiveMinMargin = normalMinMargin
            )
        }
    }

    /**
     * Formats the live HUD bounding-box label (before the overlay appends optional ` · <distance> ft`)
     * for `AIRCRAFT`, `HELICOPTER`, and `DRONE` detections:
     * - Confident: `<Aircraft type> · <Model>` (e.g., `Helicopter · AS350`, `Military Jet · A-10`)
     * - Abstaining: `Helicopter`, `Aircraft`, or `Drone`
     */
    fun formatLiveAircraftBadgeLabel(
        kind: String,
        airframeType: String,
        model: String
    ): String {
        val cleanType = airframeType.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val typeLabel = cleanType.ifEmpty {
            when (kind.trim().uppercase()) {
                "HELICOPTER" -> "Helicopter"
                "DRONE" -> "Drone"
                else -> "Aircraft"
            }
        }
        val cleanModel = model.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        return if (cleanModel.isNotEmpty()) "$typeLabel · $cleanModel" else typeLabel
    }

    /**
     * 2-frame temporal hysteresis + IoU box cache for live HUD classification labels so live
     * viewfinder boxes stay smooth and never flicker between frames.
     */
    class LiveLabelHysteresisTracker(
        private val minHitsToCommit: Int = 2,
        private val maxAgeMs: Long = 2_500L,
        private val minIou: Float = 0.35f,
        private val classifyEveryNFrames: Int = 2
    ) {
        private data class Track(
            var box: NormBox,
            var kind: String,
            var committedLabel: String,
            var pendingLabel: String,
            var pendingHits: Int,
            var lastClassifiedFrame: Long,
            var lastSeenMs: Long
        )

        private val tracks = ArrayList<Track>()
        private var frameCounter: Long = 0L

        @Synchronized
        fun reset() {
            tracks.clear()
            frameCounter = 0L
        }

        @Synchronized
        fun nextFrameIndex(nowMs: Long = System.currentTimeMillis()): Long {
            frameCounter++
            tracks.removeAll { nowMs - it.lastSeenMs > maxAgeMs }
            return frameCounter
        }

        private fun findBestTrack(box: NormBox, kind: String): Track? {
            var best: Track? = null
            var bestIou = minIou
            for (t in tracks) {
                if (!kindsCompatible(t.kind, kind)) continue
                val iou = normBoxIou(t.box, box)
                if (iou >= bestIou) {
                    bestIou = iou
                    best = t
                }
            }
            return best
        }

        private fun kindsCompatible(a: String, b: String): Boolean {
            if (a.equals(b, ignoreCase = true)) return true
            val ground = setOf("VEHICLE", "TACTICAL_APC")
            val air = setOf("AIRCRAFT", "HELICOPTER", "DRONE")
            val ua = a.uppercase()
            val ub = b.uppercase()
            return (ua in ground && ub in ground) || (ua in air && ub in air)
        }

        @Synchronized
        fun shouldClassify(
            box: NormBox,
            kind: String,
            frameIdx: Long,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            val t = findBestTrack(box, kind) ?: return true
            t.box = box
            t.lastSeenMs = nowMs
            if (t.pendingHits > 0 && t.pendingHits < minHitsToCommit) return true
            return (frameIdx - t.lastClassifiedFrame) >= classifyEveryNFrames.coerceAtLeast(1)
        }

        @Synchronized
        fun cachedLabel(box: NormBox, kind: String, fallbackLabel: String, nowMs: Long = System.currentTimeMillis()): String {
            val t = findBestTrack(box, kind) ?: return fallbackLabel
            t.box = box
            t.lastSeenMs = nowMs
            return t.committedLabel.ifBlank { fallbackLabel }
        }

        @Synchronized
        fun observeClassification(
            box: NormBox,
            kind: String,
            candidateLabel: String,
            fallbackLabel: String,
            frameIdx: Long,
            nowMs: Long = System.currentTimeMillis()
        ): String {
            val existing = findBestTrack(box, kind)
            if (existing == null) {
                val initialCommitted = if (minHitsToCommit <= 1) candidateLabel else fallbackLabel
                val initialPendingHits = if (candidateLabel == initialCommitted) 0 else 1
                tracks += Track(
                    box = box,
                    kind = kind,
                    committedLabel = initialCommitted,
                    pendingLabel = candidateLabel,
                    pendingHits = initialPendingHits,
                    lastClassifiedFrame = frameIdx,
                    lastSeenMs = nowMs
                )
                return initialCommitted
            }
            existing.box = box
            existing.kind = kind
            existing.lastClassifiedFrame = frameIdx
            existing.lastSeenMs = nowMs
            if (candidateLabel == existing.committedLabel) {
                existing.pendingLabel = candidateLabel
                existing.pendingHits = 0
                return existing.committedLabel
            }
            if (candidateLabel == existing.pendingLabel) {
                existing.pendingHits++
            } else {
                existing.pendingLabel = candidateLabel
                existing.pendingHits = 1
            }
            if (existing.pendingHits >= minHitsToCommit) {
                existing.committedLabel = candidateLabel
                existing.pendingHits = 0
            }
            return existing.committedLabel
        }
    }

    data class LiveTrackInput(
        val x1Norm: Float,
        val y1Norm: Float,
        val x2Norm: Float,
        val y2Norm: Float,
        val kind: String,
        val label: String,
        val confidence: Float,
        val distanceM: Double? = null
    )

    data class SmoothedLiveTrack(
        val x1Norm: Float,
        val y1Norm: Float,
        val x2Norm: Float,
        val y2Norm: Float,
        val kind: String,
        val label: String,
        val distanceM: Double? = null,
        val isCoasting: Boolean = false
    )

    /**
     * Temporal EMA smoother + entry/exit hysteresis tracker for live viewfinder bounding boxes
     * and rangefinder distances so 1-2 noisy frames never cause box or distance flicker:
     * - EMA-smooths bounding-box coordinates and rangefinder distance (`alpha = 0.35f`) across
     *   matched IoU tracks (`minIou >= 0.35f`).
     * - Requires `minHitsToSurface` frames (default 2) OR single-frame confidence >= `0.72f`
     *   to surface a track.
     * - Holds/coasts surfaced tracks for up to `maxMissedFrames` missed frames (default 2, ~650 ms
     *   at live 320 ms HUD cadence) before dropping them cleanly.
     */
    class LiveBoxTemporalSmoother(
        private val alpha: Float = 0.35f,
        private val minIou: Float = 0.35f,
        private val minHitsToSurface: Int = 2,
        private val immediateSurfaceConf: Float = 0.72f,
        private val maxMissedFrames: Int = 2,
        private val maxCoastMs: Long = 900L
    ) {
        private data class BoxTrack(
            var box: NormBox,
            var kind: String,
            var label: String,
            var distanceM: Double?,
            var hitCount: Int,
            var surfaced: Boolean,
            var missedFrames: Int,
            var lastSeenMs: Long
        )

        private val tracks = ArrayList<BoxTrack>()

        @Synchronized
        fun reset() {
            tracks.clear()
        }

        private fun kindsCompatible(a: String, b: String): Boolean {
            if (a.equals(b, ignoreCase = true)) return true
            val ground = setOf("VEHICLE", "TACTICAL_APC")
            val air = setOf("AIRCRAFT", "HELICOPTER", "DRONE")
            val ua = a.uppercase(Locale.US)
            val ub = b.uppercase(Locale.US)
            return (ua in ground && ub in ground) || (ua in air && ub in air)
        }

        @Synchronized
        fun update(
            inputs: List<LiveTrackInput>,
            nowMs: Long = System.currentTimeMillis()
        ): List<SmoothedLiveTrack> {
            val safeAlpha = alpha.coerceIn(0.05f, 1.0f)
            val keepWeight = 1f - safeAlpha

            // Drop tracks that have already expired by wall-clock age before matching.
            tracks.removeAll { t -> nowMs > t.lastSeenMs && (nowMs - t.lastSeenMs) > maxCoastMs }

            // Compute all compatible (inputIdx, trackIdx, iou) pairs and match greedily by highest IoU.
            data class MatchPair(val inputIdx: Int, val trackIdx: Int, val iou: Float)
            val candidatePairs = ArrayList<MatchPair>()
            for (i in inputs.indices) {
                val inp = inputs[i]
                val inpBox = NormBox(inp.x1Norm, inp.y1Norm, inp.x2Norm, inp.y2Norm)
                for (j in tracks.indices) {
                    val tr = tracks[j]
                    if (!kindsCompatible(tr.kind, inp.kind)) continue
                    val iou = normBoxIou(tr.box, inpBox)
                    if (iou >= minIou) {
                        candidatePairs += MatchPair(i, j, iou)
                    }
                }
            }
            candidatePairs.sortByDescending { it.iou }

            val matchedInputs = BooleanArray(inputs.size)
            val matchedTracks = BooleanArray(tracks.size)
            for (pair in candidatePairs) {
                if (matchedInputs[pair.inputIdx] || matchedTracks[pair.trackIdx]) continue
                matchedInputs[pair.inputIdx] = true
                matchedTracks[pair.trackIdx] = true

                val inp = inputs[pair.inputIdx]
                val tr = tracks[pair.trackIdx]
                val nx1 = (safeAlpha * inp.x1Norm + keepWeight * tr.box.x1).coerceIn(0f, 1f)
                val ny1 = (safeAlpha * inp.y1Norm + keepWeight * tr.box.y1).coerceIn(0f, 1f)
                val nx2 = (safeAlpha * inp.x2Norm + keepWeight * tr.box.x2).coerceIn(nx1, 1f)
                val ny2 = (safeAlpha * inp.y2Norm + keepWeight * tr.box.y2).coerceIn(ny1, 1f)
                tr.box = NormBox(nx1, ny1, nx2, ny2)
                tr.kind = inp.kind
                if (inp.label.isNotBlank()) tr.label = inp.label
                val obsDist = inp.distanceM?.takeIf { it.isFinite() && it > 0.25 }
                if (obsDist != null) {
                    val prevDist = tr.distanceM?.takeIf { it.isFinite() && it > 0.25 }
                    tr.distanceM = if (prevDist != null) {
                        safeAlpha.toDouble() * obsDist + keepWeight.toDouble() * prevDist
                    } else {
                        obsDist
                    }
                }
                tr.hitCount++
                tr.missedFrames = 0
                tr.lastSeenMs = nowMs
                if (tr.hitCount >= minHitsToSurface || inp.confidence >= immediateSurfaceConf) {
                    tr.surfaced = true
                }
            }

            // Age unmatched existing tracks (coast surfaced tracks up to maxMissedFrames, drop unsurfaced noise).
            val nextTracks = ArrayList<BoxTrack>(tracks.size + inputs.size)
            for (j in tracks.indices) {
                val tr = tracks[j]
                if (matchedTracks[j]) {
                    nextTracks += tr
                } else if (tr.surfaced) {
                    tr.missedFrames++
                    val withinAge = (nowMs - tr.lastSeenMs) <= maxCoastMs
                    if (tr.missedFrames <= maxMissedFrames && withinAge) {
                        nextTracks += tr
                    }
                }
            }

            // Spawn new tracks for unmatched inputs.
            for (i in inputs.indices) {
                if (matchedInputs[i]) continue
                val inp = inputs[i]
                val x1 = inp.x1Norm.coerceIn(0f, 1f)
                val y1 = inp.y1Norm.coerceIn(0f, 1f)
                val x2 = inp.x2Norm.coerceIn(x1, 1f)
                val y2 = inp.y2Norm.coerceIn(y1, 1f)
                val dist = inp.distanceM?.takeIf { it.isFinite() && it > 0.25 }
                val surfacedNow = minHitsToSurface <= 1 || inp.confidence >= immediateSurfaceConf
                nextTracks += BoxTrack(
                    box = NormBox(x1, y1, x2, y2),
                    kind = inp.kind,
                    label = inp.label,
                    distanceM = dist,
                    hitCount = 1,
                    surfaced = surfacedNow,
                    missedFrames = 0,
                    lastSeenMs = nowMs
                )
            }

            tracks.clear()
            tracks.addAll(nextTracks)

            return tracks.filter { it.surfaced }.map { tr ->
                SmoothedLiveTrack(
                    x1Norm = tr.box.x1,
                    y1Norm = tr.box.y1,
                    x2Norm = tr.box.x2,
                    y2Norm = tr.box.y2,
                    kind = tr.kind,
                    label = tr.label,
                    distanceM = tr.distanceM,
                    isCoasting = tr.missedFrames > 0
                )
            }
        }
    }

    enum class PlateDbReconcileStatus {
        NO_MATCH,
        MATCH_CONSISTENT,
        MATCH_VEHICLE_CONFLICT
    }

    data class PlateDbReconcileResult(
        val status: PlateDbReconcileStatus,
        val normalizedPlate: String,
        val matchedRecord: KokohoHubClient.SyncedPlateRecord? = null,
        val resolvedAgencyCode: String = "",
        val resolvedAgencyLabel: String = "",
        val resolvedVehicleNumber: String = "",
        val resolvedPlateState: String = "",
        val resolvedMake: String = "",
        val resolvedModel: String = "",
        val resolvedColor: String = "",
        val resolvedBodyType: String = "",
        val plateSwapWarning: Boolean = false,
        val conflictReasons: List<String> = emptyList(),
        val dbVehicleSummary: String = "",
        val observedVehicleSummary: String = ""
    )

    private val VEHICLE_NUM_REGEX = Regex(
        """\b(?:veh(?:icle)?|unit|fleet|car)\s*(?:#\s*([A-Z0-9-]{1,10})|(?=[A-Z0-9-]*\d)([A-Z0-9-]{1,10}))\b""",
        RegexOption.IGNORE_CASE
    )

    /** Uppercase alphanumeric plate lookup key with spaces, hyphens, and punctuation stripped. */
    fun normalizePlateKey(raw: String): String =
        raw.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")

    /** Extracts a fleet/unit number (e.g. `412` from `Veh #412` or `Unit 412`) from DB details text. */
    fun extractVehicleNumberFromDetails(details: String): String {
        val m = VEHICLE_NUM_REGEX.find(details.trim()) ?: return ""
        return (m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: m.groupValues.getOrNull(2).orEmpty()).trim()
    }

    /** Formats a clean agency label for a synced plate DB match (zero em/en-dashes). */
    fun formatAgencyDisplayForPlateMatch(rec: KokohoHubClient.SyncedPlateRecord): String {
        val rawSus = rec.suspectedAgency.trim()
        if (rawSus.isNotEmpty() && !rawSus.equals("Unknown", ignoreCase = true)) {
            return rawSus
        }
        val ag = KokohoAgency.fromCode(rec.agencyCode)
        return when (ag) {
            KokohoAgency.DHS_ICE -> "DHS / ICE"
            KokohoAgency.DHS_CBP -> "DHS / CBP"
            KokohoAgency.DHS_HSI -> "DHS / HSI"
            KokohoAgency.DHS_AMO -> "DHS / AMO"
            KokohoAgency.DHS_FPS -> "DHS / FPS"
            null -> rec.agencyCode.trim().takeIf { it.isNotEmpty() && !it.equals("UNKNOWN", ignoreCase = true) } ?: "DB Match"
            else -> ag.friendlyLabel
        }
    }

    private fun canonicalVehicleMake(raw: String): String {
        val clean = raw.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
        return when (clean) {
            "chevy" -> "chevrolet"
            "vw" -> "volkswagen"
            "mercedesbenz", "merc", "mb" -> "mercedes"
            "landrover" -> "landrover"
            else -> clean
        }
    }

    private fun canonicalVehicleModelTokens(model: String, make: String): Set<String> {
        val makeCanon = canonicalVehicleMake(make)
        val rawTokens = model.trim().lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 }
        return rawTokens.filterNot { tok ->
            tok == makeCanon || tok in setOf("suv", "sedan", "truck", "van", "wagon", "pickup", "vehicle")
        }.toSet()
    }

    private fun colorsCompatible(obsColor: String, dbColor: String): Boolean {
        fun normColor(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
            "grey", "charcoal", "graphite", "slate" -> "gray"
            "beige", "sand", "champagne", "khaki" -> "tan"
            "burgundy", "crimson" -> "maroon"
            "navy" -> "blue"
            else -> raw.trim().lowercase(Locale.US)
        }
        val a = normColor(obsColor)
        val b = normColor(dbColor)
        if (a.isEmpty() || b.isEmpty() || a == b) return true
        val pair = setOf(a, b)
        return pair == setOf("silver", "gray") ||
            pair == setOf("white", "silver") ||
            pair == setOf("tan", "brown") ||
            pair == setOf("tan", "gold") ||
            pair == setOf("red", "maroon")
    }

    private fun formatVehicleSummary(color: String, make: String, model: String, bodyType: String): String {
        val mm = when {
            make.isNotBlank() && model.isNotBlank() ->
                if (model.startsWith(make, ignoreCase = true)) model else "$make $model"
            make.isNotBlank() -> make
            model.isNotBlank() -> model
            else -> ""
        }
        val parts = ArrayList<String>()
        if (color.isNotBlank()) parts += color
        if (mm.isNotBlank()) {
            parts += mm
        } else if (bodyType.isNotBlank() && !bodyType.equals("Vehicle", ignoreCase = true)) {
            parts += bodyType
        }
        return parts.joinToString(" ").trim()
    }

    /**
     * Reconciles a CV-detected or user-typed license plate against local synced Plate DB records:
     * - `NO_MATCH`: preserves observed CV fields unchanged.
     * - `MATCH_CONSISTENT`: observed CV make/model/color either agrees or is blank/zoomed-in/low-conf ->
     *   reverse-populates agency, vehicle number, plate state, and missing/low-conf vehicle fields from DB.
     * - `MATCH_VEHICLE_CONFLICT`: plate matches DB, AND directly observed CV make/model or color clearly
     *   contradicts DB record -> flags `plateSwapWarning = true`, preserves directly observed CV vehicle
     *   fields, and retains DB record metadata for prior-plate audit.
     */
    fun reconcilePlateWithDb(
        observedPlate: String,
        syncedPlates: List<KokohoHubClient.SyncedPlateRecord>,
        observedMake: String = "",
        observedModel: String = "",
        observedColor: String = "",
        observedBodyType: String = "",
        observedMmrConfidence: Float = 1.0f,
        observedMakeConfidence: Float = 1.0f
    ): PlateDbReconcileResult {
        val normPlate = normalizePlateKey(observedPlate)
        val obsMake = observedMake.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val obsModel = observedModel.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val obsColor = observedColor.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val obsBody = observedBodyType.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val obsSummary = formatVehicleSummary(obsColor, obsMake, obsModel, obsBody)

        if (normPlate.length < 3 || syncedPlates.isEmpty()) {
            return PlateDbReconcileResult(
                status = PlateDbReconcileStatus.NO_MATCH,
                normalizedPlate = normPlate,
                resolvedMake = obsMake,
                resolvedModel = obsModel,
                resolvedColor = obsColor,
                resolvedBodyType = obsBody,
                observedVehicleSummary = obsSummary
            )
        }

        val matched = syncedPlates
            .filter { !it.partialPlate && normalizePlateKey(it.plateNumber) == normPlate }
            .maxWithOrNull(
                compareBy<KokohoHubClient.SyncedPlateRecord>(
                    { it.confidencePct },
                    { it.sightingCount },
                    { it.updatedAtMs }
                )
            )
            ?: return PlateDbReconcileResult(
                status = PlateDbReconcileStatus.NO_MATCH,
                normalizedPlate = normPlate,
                resolvedMake = obsMake,
                resolvedModel = obsModel,
                resolvedColor = obsColor,
                resolvedBodyType = obsBody,
                observedVehicleSummary = obsSummary
            )

        val dbMake = matched.make.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val dbModel = matched.model.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val dbColor = matched.color.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val dbBody = matched.bodyType.trim().takeIf { !isNegativeClassToken(it) }.orEmpty()
        val dbSummary = formatVehicleSummary(dbColor, dbMake, dbModel, dbBody)

        val resolvedAgencyEnum = KokohoAgency.fromCode(matched.agencyCode)
            ?: KokohoAgency.fromCode(matched.suspectedAgency)
        val agencyCode = resolvedAgencyEnum?.id
            ?: matched.agencyCode.trim().takeIf { it.isNotEmpty() && !it.equals("UNKNOWN", ignoreCase = true) }.orEmpty()
        val agencyLabel = formatAgencyDisplayForPlateMatch(matched)
        val vehNum = extractVehicleNumberFromDetails(matched.details)
        val plateState = matched.stateCode.trim().uppercase(Locale.US).ifBlank { "AZ" }

        val makeAuthoritative = obsMake.isNotEmpty() && max(observedMmrConfidence, observedMakeConfidence) >= 0.50f
        val modelAuthoritative = obsModel.isNotEmpty() && observedMmrConfidence >= 0.50f
        // On zoomed-in plate-only close-ups (blank make/model + low MMR confidence), dominant color
        // often reflects the plate background rather than vehicle paint.
        val colorAuthoritative = obsColor.isNotEmpty() &&
            (obsMake.isNotEmpty() || obsModel.isNotEmpty() || observedMmrConfidence >= 0.45f)

        val conflicts = ArrayList<String>()
        if (makeAuthoritative && dbMake.isNotEmpty()) {
            if (canonicalVehicleMake(obsMake) != canonicalVehicleMake(dbMake)) {
                conflicts += "make ($obsMake vs DB $dbMake)"
            }
        }
        if (modelAuthoritative && dbModel.isNotEmpty()) {
            val obsTokens = canonicalVehicleModelTokens(obsModel, obsMake)
            val dbTokens = canonicalVehicleModelTokens(dbModel, dbMake)
            val modelsAgree = obsModel.equals(dbModel, ignoreCase = true) ||
                (obsTokens.isNotEmpty() && dbTokens.isNotEmpty() && obsTokens.any { it in dbTokens })
            if (!modelsAgree) {
                conflicts += "model ($obsModel vs DB $dbModel)"
            }
        }
        if (colorAuthoritative && dbColor.isNotEmpty() && !colorsCompatible(obsColor, dbColor)) {
            conflicts += "color ($obsColor vs DB $dbColor)"
        }

        if (conflicts.isNotEmpty()) {
            return PlateDbReconcileResult(
                status = PlateDbReconcileStatus.MATCH_VEHICLE_CONFLICT,
                normalizedPlate = normPlate,
                matchedRecord = matched,
                resolvedAgencyCode = agencyCode,
                resolvedAgencyLabel = agencyLabel,
                resolvedVehicleNumber = vehNum,
                resolvedPlateState = plateState,
                resolvedMake = obsMake,
                resolvedModel = obsModel,
                resolvedColor = obsColor,
                resolvedBodyType = obsBody,
                plateSwapWarning = true,
                conflictReasons = conflicts,
                dbVehicleSummary = dbSummary,
                observedVehicleSummary = obsSummary
            )
        }

        val finalMake = if (makeAuthoritative) obsMake else dbMake.ifBlank { obsMake }
        val finalModel = if (modelAuthoritative) obsModel else dbModel.ifBlank { obsModel }
        val finalColor = if (colorAuthoritative) obsColor else dbColor.ifBlank { obsColor }
        val finalBody = obsBody.ifBlank { dbBody }

        return PlateDbReconcileResult(
            status = PlateDbReconcileStatus.MATCH_CONSISTENT,
            normalizedPlate = normPlate,
            matchedRecord = matched,
            resolvedAgencyCode = agencyCode,
            resolvedAgencyLabel = agencyLabel,
            resolvedVehicleNumber = vehNum,
            resolvedPlateState = plateState,
            resolvedMake = finalMake,
            resolvedModel = finalModel,
            resolvedColor = finalColor,
            resolvedBodyType = finalBody,
            plateSwapWarning = false,
            conflictReasons = emptyList(),
            dbVehicleSummary = dbSummary,
            observedVehicleSummary = obsSummary
        )
    }

    /**
     * Shade-aware dominant body color estimator with clamped gray-world illumination compensation.
     * Removes mild blue-sky shadow cast on white/silver paint without desaturating chromatic paint,
     * and separates shaded White (sat < 0.14 && v > 0.58) from metallic Silver (sat < 0.16 && v in 0.42..0.58).
     */
    fun estimateDominantBodyColorShadeAware(bitmap: Bitmap): String {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 4 || h <= 4) return ""
        val x0 = (w * 0.25f).toInt()
        val x1 = (w * 0.75f).toInt().coerceAtLeast(x0 + 1)
        val y0 = (h * 0.25f).toInt()
        val y1 = (h * 0.75f).toInt().coerceAtLeast(y0 + 1)
        val stepX = max(1, (x1 - x0) / 28)
        val stepY = max(1, (y1 - y0) / 28)

        val sampled = ArrayList<Int>(784)
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val px = bitmap.getPixel(x, y)
                sampled += px
                sumR += Color.red(px)
                sumG += Color.green(px)
                sumB += Color.blue(px)
                x += stepX
            }
            y += stepY
        }
        if (sampled.isEmpty()) return ""

        val n = sampled.size.toDouble()
        val meanR = (sumR / n).coerceAtLeast(1.0)
        val meanG = (sumG / n).coerceAtLeast(1.0)
        val meanB = (sumB / n).coerceAtLeast(1.0)
        val meanGray = (meanR + meanG + meanB) / 3.0
        // Clamped gray-world gains neutralize mild shade color casts while preserving chromatic paint
        val gainR = (meanGray / meanR).coerceIn(0.86, 1.16)
        val gainG = (meanGray / meanG).coerceIn(0.86, 1.16)
        val gainB = (meanGray / meanB).coerceIn(0.86, 1.16)

        val hsv = FloatArray(3)
        val counts = HashMap<String, Int>()
        for (px in sampled) {
            val r = (Color.red(px) * gainR).roundToInt().coerceIn(0, 255)
            val g = (Color.green(px) * gainG).roundToInt().coerceIn(0, 255)
            val b = (Color.blue(px) * gainB).roundToInt().coerceIn(0, 255)
            Color.RGBToHSV(r, g, b, hsv)
            val hue = hsv[0]
            val sat = hsv[1]
            val v = hsv[2]
            val bucket = when {
                v < 0.19f -> "Black"
                sat < 0.14f && v > 0.58f -> "White"
                sat < 0.16f && v in 0.42f..0.58f -> "Silver"
                sat < 0.16f && v > 0.58f -> "White"
                sat < 0.19f -> "Gray"
                hue < 15f || hue >= 342f -> "Red"
                hue in 15f..36f -> if (v < 0.45f) "Brown" else "Tan"
                hue in 36f..65f -> "Gold"
                hue in 65f..162f -> "Green"
                hue in 162f..258f -> "Blue"
                else -> "Maroon"
            }
            counts[bucket] = (counts[bucket] ?: 0) + 1
        }
        return counts.maxByOrNull { it.value }?.key.orEmpty()
    }

    /**
     * Computes the angular FOV along the frame's short edge so zero-stretch center-crop-to-fill
     * depth inference has identical angular scale in both portrait (`3:4`, `9:16`) and landscape
     * (`4:3`, `16:9`) orientations while preserving exact optical zoom scaling.
     */
    fun computeShortEdgeFovDeg(effectiveHfovDeg: Float, imgW: Int, imgH: Int): Float {
        if (imgW <= 0 || imgH <= 0 || imgW <= imgH) return effectiveHfovDeg
        val halfH = tan(Math.toRadians(effectiveHfovDeg.toDouble().coerceIn(4.0, 125.0) * 0.5))
        val halfV = halfH * (imgH.toDouble() / imgW.toDouble())
        return Math.toDegrees(2.0 * kotlin.math.atan(halfV)).toFloat().coerceIn(4f, 125f)
    }

    /**
     * Computes pinhole focal-length depth scaling factor from a reference training FOV
     * to the camera's current effective FOV.
     */
    fun computeIntrinsicsDepthScale(effectiveHfovDeg: Float, refHfovDeg: Float): Double {
        if (refHfovDeg <= 1f) return 1.0
        val refHalfTan = tan(Math.toRadians(refHfovDeg.toDouble().coerceIn(5.0, 120.0) * 0.5))
        val curHalfTan = tan(Math.toRadians(effectiveHfovDeg.toDouble().coerceIn(4.0, 125.0) * 0.5))
        return (refHalfTan / curHalfTan.coerceAtLeast(1e-4)).coerceIn(0.25, 10.0)
    }

    /**
     * Converts raw Virtual KITTI metric depth output into smartphone-calibrated meters using the
     * monotonic power-law curve verified on real handheld photos (`a * d_raw^b`), modulated by
     * optical zoom/short-edge FOV scale. Defaults to linear (`a=1.0, b=1.0`) when linear calibration is passed.
     */
    fun calibrateSmartphoneMetricDepthM(
        rawDepthM: Double,
        depthScale: Double = 1.0,
        calA: Double = 1.0,
        calB: Double = 1.0
    ): Double {
        val base = if (kotlin.math.abs(calA - 1.0) < 1e-6 && kotlin.math.abs(calB - 1.0) < 1e-6) {
            rawDepthM
        } else {
            (calA * Math.pow(rawDepthM.coerceAtLeast(0.5), calB)).coerceIn(0.4, 80.0)
        }
        return (base * depthScale).coerceIn(0.35, 150.0)
    }

    /**
     * Computes median metric depth inside the center 8% crosshair patch `[0.46..0.54] x [0.46..0.54]`.
     */
    fun sampleCenterPatchMedianM(
        depthMap: FloatArray,
        width: Int,
        height: Int,
        depthScale: Double = 1.0,
        calA: Double = 1.0,
        calB: Double = 1.0
    ): Double? {
        if (width <= 0 || height <= 0 || depthMap.size < width * height) return null
        val x0 = (width * 0.46f).toInt().coerceIn(0, width - 1)
        val x1 = (width * 0.54f).roundToInt().coerceIn(x0 + 1, width)
        val y0 = (height * 0.46f).toInt().coerceIn(0, height - 1)
        val y1 = (height * 0.54f).roundToInt().coerceIn(y0 + 1, height)
        return medianDepthInWindow(depthMap, width, x0, y0, x1, y1, depthScale, calA, calB)
    }

    /**
     * Computes median metric depth over the interior 60% of a detected box (shrunk 20% on all 4 sides),
     * projecting source-frame normalized box coordinates through the depth map's center-crop window.
     * Returns `null` if the box lies entirely outside the center-cropped depth region so callers fall back
     * cleanly to focal-normalized rangefinder/pinhole geometry.
     */
    fun sampleBoxInteriorMedianM(
        depthMap: FloatArray,
        width: Int,
        height: Int,
        x1Norm: Float,
        y1Norm: Float,
        x2Norm: Float,
        y2Norm: Float,
        depthScale: Double = 1.0,
        calA: Double = 1.0,
        calB: Double = 1.0,
        cropX0Norm: Float = 0f,
        cropY0Norm: Float = 0f,
        cropWNorm: Float = 1f,
        cropHNorm: Float = 1f
    ): Double? {
        if (width <= 0 || height <= 0 || depthMap.size < width * height) return null
        val safeCW = cropWNorm.coerceAtLeast(1e-4f)
        val safeCH = cropHNorm.coerceAtLeast(1e-4f)
        val bw = (x2Norm - x1Norm).coerceAtLeast(0.01f)
        val bh = (y2Norm - y1Norm).coerceAtLeast(0.01f)
        val sx1 = (x1Norm + bw * 0.20f)
        val sx2 = (x2Norm - bw * 0.20f)
        val sy1 = (y1Norm + bh * 0.20f)
        val sy2 = (y2Norm - bh * 0.20f)
        val mx1 = (sx1 - cropX0Norm) / safeCW
        val mx2 = (sx2 - cropX0Norm) / safeCW
        val my1 = (sy1 - cropY0Norm) / safeCH
        val my2 = (sy2 - cropY0Norm) / safeCH
        if (mx2 <= 0.01f || mx1 >= 0.99f || my2 <= 0.01f || my1 >= 0.99f) return null
        val rx1 = mx1.coerceIn(0f, 1f)
        val rx2 = mx2.coerceIn(rx1, 1f)
        val ry1 = my1.coerceIn(0f, 1f)
        val ry2 = my2.coerceIn(ry1, 1f)
        if (rx2 - rx1 < 0.005f || ry2 - ry1 < 0.005f) return null
        val x0 = (rx1 * width).toInt().coerceIn(0, width - 1)
        val x1 = (rx2 * width).roundToInt().coerceIn(x0 + 1, width)
        val y0 = (ry1 * height).toInt().coerceIn(0, height - 1)
        val y1 = (ry2 * height).roundToInt().coerceIn(y0 + 1, height)
        return medianDepthInWindow(depthMap, width, x0, y0, x1, y1, depthScale, calA, calB)
    }

    /**
     * Computes median metric depth in the lower 30% (and central 60% width) of a detected box,
     * anchoring distance on the vehicle's wheels/bumper or person's feet rather than background sky.
     */
    fun sampleBoxLower30MedianM(
        depthMap: FloatArray,
        width: Int,
        height: Int,
        x1Norm: Float,
        y1Norm: Float,
        x2Norm: Float,
        y2Norm: Float,
        depthScale: Double = 1.0,
        calA: Double = 1.0,
        calB: Double = 1.0
    ): Double? {
        if (width <= 0 || height <= 0 || depthMap.size < width * height) return null
        val bw = (x2Norm - x1Norm).coerceAtLeast(0.01f)
        val bh = (y2Norm - y1Norm).coerceAtLeast(0.01f)
        val rx1 = (x1Norm + bw * 0.20f).coerceIn(0f, 1f)
        val rx2 = (x2Norm - bw * 0.20f).coerceIn(rx1, 1f)
        val ry1 = (y1Norm + bh * 0.70f).coerceIn(0f, 1f)
        val ry2 = y2Norm.coerceIn(ry1, 1f)
        val x0 = (rx1 * width).toInt().coerceIn(0, width - 1)
        val x1 = (rx2 * width).roundToInt().coerceIn(x0 + 1, width)
        val y0 = (ry1 * height).toInt().coerceIn(0, height - 1)
        val y1 = (ry2 * height).roundToInt().coerceIn(y0 + 1, height)
        return medianDepthInWindow(depthMap, width, x0, y0, x1, y1, depthScale, calA, calB)
    }

    private fun medianDepthInWindow(
        depthMap: FloatArray,
        width: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        depthScale: Double,
        calA: Double = 1.0,
        calB: Double = 1.0
    ): Double? {
        val vals = ArrayList<Double>((x1 - x0) * (y1 - y0))
        for (y in y0 until y1) {
            val row = y * width
            for (x in x0 until x1) {
                val raw = depthMap[row + x].toDouble()
                if (raw.isFinite() && raw > 0.15 && raw < 250.0) {
                    vals += calibrateSmartphoneMetricDepthM(raw, depthScale, calA, calB)
                }
            }
        }
        if (vals.isEmpty()) return null
        vals.sort()
        val mid = vals.size / 2
        return if (vals.size % 2 == 1) vals[mid] else 0.5 * (vals[mid - 1] + vals[mid])
    }
}
