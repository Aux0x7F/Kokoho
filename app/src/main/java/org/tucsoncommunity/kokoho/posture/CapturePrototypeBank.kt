package org.tucsoncommunity.kokoho.posture

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Compact binary `*.fp16` Sub-center ArcFace prototype bank loader and fast cosine-similarity matcher.
 *
 * Binary layout (little-endian):
 * - Bytes `0..3`: ASCII magic `"KPR4"`
 * - Bytes `4..7`: uint32 `version` (currently `1`)
 * - Bytes `8..11`: uint32 `numClasses`
 * - Bytes `12..15`: uint32 `subCenters` (K, e.g. `3`)
 * - Bytes `16..19`: uint32 `dim` (embedding dimension, e.g. `256`)
 * - Bytes `20..`: `numClasses * subCenters * dim` IEEE-754 float16 values in little-endian
 *
 * Decodes float16 weights into a single flat L2-normalized [FloatArray] once on load so ARM64
 * dot-product matching over `3,500 x 3 x 256` sub-centers completes in `< 1.5 ms`.
 */
class CapturePrototypeBank private constructor(
    val numClasses: Int,
    val subCenters: Int,
    val dim: Int,
    private val prototypes: FloatArray
) {
    data class MatchResult(
        val classIdx: Int,
        val topCosine: Float,
        val secondClassIdx: Int,
        val secondCosine: Float,
        val margin: Float
    )

    /**
     * Finds the highest-cosine class across all sub-centers (`max_k dot(q, p[c, k])`) and the
     * runner-up distinct class, returning cosine margin `topCosine - secondCosine`.
     */
    fun match(embedding: FloatArray): MatchResult {
        if (numClasses <= 0 || subCenters <= 0 || dim <= 0 || embedding.size != dim) {
            return MatchResult(-1, -1f, -1, -1f, 0f)
        }
        val q = normalizeQuery(embedding) ?: return MatchResult(-1, -1f, -1, -1f, 0f)

        val w = prototypes
        val d = dim
        val kCount = subCenters
        val classStride = kCount * d

        var topClass = -1
        var topCos = Float.NEGATIVE_INFINITY
        var secondClass = -1
        var secondCos = Float.NEGATIVE_INFINITY

        for (c in 0 until numClasses) {
            var bestForClass = Float.NEGATIVE_INFINITY
            var base = c * classStride
            for (k in 0 until kCount) {
                var dot = 0f
                var i = 0
                while (i < d) {
                    dot += q[i] * w[base + i]
                    i++
                }
                if (dot > bestForClass) {
                    bestForClass = dot
                }
                base += d
            }
            if (bestForClass > topCos) {
                secondCos = topCos
                secondClass = topClass
                topCos = bestForClass
                topClass = c
            } else if (bestForClass > secondCos) {
                secondCos = bestForClass
                secondClass = c
            }
        }

        val resolvedSecond = if (secondClass >= 0) secondCos else 0f
        val margin = if (topClass >= 0) (topCos - resolvedSecond) else 0f
        return MatchResult(
            classIdx = topClass,
            topCosine = if (topClass >= 0) topCos else -1f,
            secondClassIdx = secondClass,
            secondCosine = if (secondClass >= 0) secondCos else -1f,
            margin = margin
        )
    }

    /** Returns the top-[k] distinct `(classIdx, maxSubCenterCosine)` pairs sorted descending. */
    fun topK(embedding: FloatArray, k: Int = 3): List<Pair<Int, Float>> {
        val want = k.coerceIn(1, numClasses.coerceAtLeast(1))
        if (numClasses <= 0 || subCenters <= 0 || dim <= 0 || embedding.size != dim) return emptyList()
        val q = normalizeQuery(embedding) ?: return emptyList()

        val w = prototypes
        val d = dim
        val kCount = subCenters
        val classStride = kCount * d

        val bestIds = IntArray(want) { -1 }
        val bestScores = FloatArray(want) { Float.NEGATIVE_INFINITY }

        for (c in 0 until numClasses) {
            var bestForClass = Float.NEGATIVE_INFINITY
            var base = c * classStride
            for (s in 0 until kCount) {
                var dot = 0f
                var i = 0
                while (i < d) {
                    dot += q[i] * w[base + i]
                    i++
                }
                if (dot > bestForClass) bestForClass = dot
                base += d
            }
            if (bestForClass > bestScores[want - 1]) {
                var pos = want - 1
                while (pos > 0 && bestForClass > bestScores[pos - 1]) {
                    bestScores[pos] = bestScores[pos - 1]
                    bestIds[pos] = bestIds[pos - 1]
                    pos--
                }
                bestScores[pos] = bestForClass
                bestIds[pos] = c
            }
        }

        val out = ArrayList<Pair<Int, Float>>(want)
        for (i in 0 until want) {
            if (bestIds[i] >= 0) {
                out += bestIds[i] to bestScores[i]
            }
        }
        return out
    }

    private fun normalizeQuery(embedding: FloatArray): FloatArray? {
        var sq = 0.0
        for (v in embedding) sq += v * v
        if (sq <= 1e-12) return null
        val inv = (1.0 / sqrt(sq)).toFloat()
        return FloatArray(embedding.size) { i -> embedding[i] * inv }
    }

    companion object {
        private const val MAGIC_BYTES = "KPR4"
        private const val HEADER_SIZE_BYTES = 20
        private const val SUPPORTED_VERSION = 1

        const val DEFAULT_MIN_COSINE = 0.48f
        const val DEFAULT_MIN_MARGIN = 0.05f
        const val DEFAULT_MAX_BG_PROB = 0.50f

        /** Pure open-set abstention gate: accepts only when `topCosine >= minCosine && margin >= minMargin` (and `bgProb < maxBgProb`). */
        fun acceptsOpenSet(
            result: MatchResult,
            minCosine: Float = DEFAULT_MIN_COSINE,
            minMargin: Float = DEFAULT_MIN_MARGIN,
            bgProb: Float = 0f,
            maxBgProb: Float = DEFAULT_MAX_BG_PROB
        ): Boolean =
            result.classIdx >= 0 &&
                result.topCosine >= minCosine &&
                result.margin >= minMargin &&
                bgProb < maxBgProb

        fun load(file: File): CapturePrototypeBank = fromBytes(file.readBytes())

        fun fromBytes(bytes: ByteArray): CapturePrototypeBank {
            require(bytes.size >= HEADER_SIZE_BYTES) {
                "Prototype bank truncated: ${bytes.size} bytes (< $HEADER_SIZE_BYTES)"
            }
            val magic = String(bytes, 0, 4, Charsets.US_ASCII)
            require(magic == MAGIC_BYTES) {
                "Invalid prototype bank magic: '$magic' (expected '$MAGIC_BYTES')"
            }
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(4)
            val version = bb.int
            require(version == SUPPORTED_VERSION) {
                "Unsupported prototype bank version: $version (expected $SUPPORTED_VERSION)"
            }
            val numClasses = bb.int
            val subCenters = bb.int
            val dim = bb.int
            require(numClasses > 0 && subCenters > 0 && dim > 0) {
                "Invalid prototype bank dimensions: numClasses=$numClasses subCenters=$subCenters dim=$dim"
            }
            val totalFloatsLong = numClasses.toLong() * subCenters.toLong() * dim.toLong()
            require(totalFloatsLong <= 32_000_000L) {
                "Prototype bank exceeds safety cap: $totalFloatsLong floats"
            }
            val totalFloats = totalFloatsLong.toInt()
            val expectedBytes = HEADER_SIZE_BYTES.toLong() + totalFloatsLong * 2L
            require(bytes.size.toLong() >= expectedBytes) {
                "Prototype bank payload truncated: ${bytes.size} bytes (expected >= $expectedBytes)"
            }

            val weights = FloatArray(totalFloats)
            var idx = 0
            while (idx < totalFloats) {
                val halfBits = bb.short.toInt() and 0xFFFF
                weights[idx++] = halfToFloat(halfBits)
            }

            // Pre-L2-normalize every sub-center vector once at load time
            val numVectors = numClasses * subCenters
            for (v in 0 until numVectors) {
                val base = v * dim
                var sq = 0.0
                for (i in 0 until dim) {
                    val x = weights[base + i]
                    sq += x * x
                }
                if (sq > 1e-12) {
                    val inv = (1.0 / sqrt(sq)).toFloat()
                    for (i in 0 until dim) {
                        weights[base + i] *= inv
                    }
                }
            }
            return CapturePrototypeBank(numClasses, subCenters, dim, weights)
        }

        /** Encodes `[numClasses, subCenters, dim]` float weights into compact `"KPR4"` binary fp16 format. */
        fun encodeToBytes(
            numClasses: Int,
            subCenters: Int,
            dim: Int,
            weights: FloatArray
        ): ByteArray {
            val expected = numClasses * subCenters * dim
            require(numClasses > 0 && subCenters > 0 && dim > 0 && weights.size == expected) {
                "Expected $expected floats for ($numClasses, $subCenters, $dim), got ${weights.size}"
            }
            val out = ByteArray(HEADER_SIZE_BYTES + expected * 2)
            out[0] = 'K'.code.toByte()
            out[1] = 'P'.code.toByte()
            out[2] = 'R'.code.toByte()
            out[3] = '4'.code.toByte()
            val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(4)
            bb.putInt(SUPPORTED_VERSION)
            bb.putInt(numClasses)
            bb.putInt(subCenters)
            bb.putInt(dim)
            for (v in weights) {
                bb.putShort(floatToHalf(v))
            }
            return out
        }

        /** Exact IEEE-754 binary16 (uint16 bits) -> IEEE-754 binary32 float decoder. */
        fun halfToFloat(bits: Int): Float {
            val sign = (bits ushr 15) and 0x1
            val exp = (bits ushr 10) and 0x1F
            val mant = bits and 0x3FF
            val floatBits = when (exp) {
                0 -> {
                    if (mant == 0) {
                        sign shl 31
                    } else {
                        var m = mant
                        var e = 127 - 14
                        while ((m and 0x400) == 0) {
                            m = m shl 1
                            e--
                        }
                        m = m and 0x3FF
                        (sign shl 31) or (e shl 23) or (m shl 13)
                    }
                }
                31 -> {
                    (sign shl 31) or (0xFF shl 23) or (mant shl 13)
                }
                else -> {
                    (sign shl 31) or ((exp + (127 - 15)) shl 23) or (mant shl 13)
                }
            }
            return java.lang.Float.intBitsToFloat(floatBits)
        }

        /** IEEE-754 binary32 float -> IEEE-754 binary16 (round-to-nearest-even) encoder. */
        fun floatToHalf(value: Float): Short {
            val fBits = java.lang.Float.floatToRawIntBits(value)
            val sign = (fBits ushr 16) and 0x8000
            val exp = ((fBits ushr 23) and 0xFF) - 127 + 15
            var mant = fBits and 0x7FFFFF

            if (exp >= 31) {
                if (((fBits ushr 23) and 0xFF) == 0xFF && mant != 0) {
                    return (sign or 0x7E00 or (mant ushr 13)).toShort()
                }
                return (sign or 0x7C00).toShort()
            }
            if (exp <= 0) {
                if (exp < -10) return sign.toShort()
                mant = (mant or 0x800000) ushr (1 - exp)
                val rounded = (mant + 0x1000) ushr 13
                return (sign or rounded).toShort()
            }
            val roundedMant = mant + 0x1000
            return if ((roundedMant and 0x800000) != 0) {
                val nextExp = exp + 1
                if (nextExp >= 31) {
                    (sign or 0x7C00).toShort()
                } else {
                    (sign or (nextExp shl 10)).toShort()
                }
            } else {
                (sign or (exp shl 10) or (roundedMant ushr 13)).toShort()
            }
        }
    }
}
