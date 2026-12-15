package org.tucsoncommunity.kokoho.posture

import androidx.annotation.Keep
import java.io.File

/**
 * JNI bindings to the compiled Rust `kokoho-graph` crate (`libkokoho_graph.so` on Android ABIs,
 * `kokoho_graph.dll` on Windows host JVM for JUnit and Robolectric unit tests).
 */
@Keep
object KokohoGraphNative {

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    var lastLoadError: String? = null
        private set

    val isAvailable: Boolean
        get() = ensureLoaded()

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        try {
            System.loadLibrary("kokoho_graph")
            if (nativeOntologyJson().isNotEmpty()) {
                loaded = true
                lastLoadError = null
                return true
            }
        } catch (primaryErr: UnsatisfiedLinkError) {
            val hostDll = resolveHostJniLibrary()
            if (hostDll != null) {
                val path = hostDll.canonicalPath
                try {
                    Runtime.getRuntime().load(path)
                    if (nativeOntologyJson().isNotEmpty()) {
                        loaded = true
                        lastLoadError = null
                        return true
                    }
                } catch (rtErr: Throwable) {
                    try {
                        System.load(path)
                        if (nativeOntologyJson().isNotEmpty()) {
                            loaded = true
                            lastLoadError = null
                            return true
                        }
                    } catch (dllErr: Throwable) {
                        val msg = "${rtErr.message.orEmpty()} ${dllErr.message.orEmpty()}"
                        if (msg.contains("already loaded", ignoreCase = true)) {
                            try {
                                val ext = hostDll.extension.ifEmpty { "dll" }
                                val tmp = File.createTempFile("kokoho_graph_", ".$ext").apply {
                                    deleteOnExit()
                                    hostDll.copyTo(this, overwrite = true)
                                }
                                System.load(tmp.canonicalPath)
                                if (nativeOntologyJson().isNotEmpty()) {
                                    loaded = true
                                    lastLoadError = null
                                    return true
                                }
                            } catch (copyErr: Throwable) {
                                lastLoadError = "Host JNI temp-copy load failed: $copyErr"
                                return false
                            }
                        }
                        lastLoadError = "Host JNI load($path) failed: $dllErr / $rtErr (after $primaryErr)"
                        return false
                    }
                }
            }
            lastLoadError = "kokoho_graph native library not found ($primaryErr)"
            return false
        } catch (err: Throwable) {
            lastLoadError = "kokoho_graph load failed: $err"
            return false
        }
        return false
    }

    private fun resolveHostJniLibrary(): File? {
        val userDir = System.getProperty("user.dir") ?: "."
        val baseDir = runCatching { File(userDir).canonicalFile }.getOrNull()
            ?: return null
        val relativeCandidates = listOf(
            "build/host-jni/kokoho_graph.dll",
            "app/build/host-jni/kokoho_graph.dll",
            "build/host-jni/libkokoho_graph.so",
            "app/build/host-jni/libkokoho_graph.so",
            "build/host-jni/libkokoho_graph.dylib",
            "app/build/host-jni/libkokoho_graph.dylib"
        )
        var cursor: File? = baseDir
        repeat(4) {
            val dir = cursor ?: return@repeat
            for (rel in relativeCandidates) {
                val candidate = File(dir, rel)
                if (candidate.isFile && candidate.length() > 0L) {
                    return candidate
                }
            }
            cursor = dir.parentFile
        }
        return null
    }

    @JvmStatic
    external fun nativeCreate(): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeReset(handle: Long)

    @JvmStatic
    external fun nativeIngestBatchJson(handle: Long, obsBatchJson: String, nowMs: Long): String

    @JvmStatic
    external fun nativeTickJson(handle: Long, nowMs: Long): String

    @JvmStatic
    external fun nativeSnapshotJson(handle: Long, nowMs: Long, locale: String): String

    @JvmStatic
    external fun nativeOntologyJson(): String

    @JvmStatic
    external fun nativeHexRes5DiskCsv(lat: Double, lon: Double, radiusM: Double): String

    @JvmStatic
    external fun nativeReconcileCheckpointsJson(
        handle: Long,
        checkpointsJson: String,
        unackedObsJson: String,
        nowMs: Long
    ): String

    @JvmStatic
    external fun nativeLoadClutterBin(handle: Long, bytes: ByteArray): Int

    @JvmStatic
    external fun nativeEvaluateFlightPhaseJson(inputJson: String): String

    @JvmStatic
    external fun nativeCorrelateVisualReelJson(inputJson: String): String

    @JvmStatic
    external fun nativeLoadC123Pack(jsonBytes: ByteArray): String

    @JvmStatic
    external fun nativeActiveC123PackVersion(): String

    @JvmStatic
    external fun nativeResolveFacetAuthorityJson(facetKey: String): String

    @JvmStatic
    external fun nativeResolveEntityDisplayJson(inputJson: String): String

    /**
     * Graceful wrapper around [nativeResolveFacetAuthorityJson] that catches [UnsatisfiedLinkError]
     * and returns null only when the native library is unavailable.
     */
    fun resolveFacetAuthorityJsonSafe(facetKey: String): String? {
        if (facetKey.isBlank() || !ensureLoaded()) return null
        return runCatching {
            nativeResolveFacetAuthorityJson(facetKey).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /**
     * Graceful wrapper around [nativeResolveEntityDisplayJson] that catches [UnsatisfiedLinkError]
     * and returns null only when the native library is unavailable.
     */
    fun resolveEntityDisplayJsonSafe(inputJson: String): String? {
        if (inputJson.isBlank() || !ensureLoaded()) return null
        return runCatching {
            nativeResolveEntityDisplayJson(inputJson).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /**
     * Graceful wrapper around [nativeEvaluateFlightPhaseJson] that returns null only when the
     * native library is unavailable.
     */
    fun evaluateFlightPhaseJsonSafe(inputJson: String): String? {
        if (!ensureLoaded()) return null
        return runCatching {
            nativeEvaluateFlightPhaseJson(inputJson)
        }.getOrNull()
    }

    /**
     * Single-source Rust multimodal Capture Reel corroboration, pass-by trajectory-to-RF/TPMS
     * correlation, TPMS make LLR disambiguation, and ADS-B sky trajectory matching.
     */
    fun correlateVisualReelJsonSafe(inputJson: String): String? {
        if (!ensureLoaded()) return null
        return runCatching {
            nativeCorrelateVisualReelJson(inputJson)
        }.getOrNull()
    }

    /**
     * Graceful wrapper around [nativeReconcileCheckpointsJson] that catches [UnsatisfiedLinkError]
     * against pre-staged host/device JNI binaries and automatically activates once rebuilt.
     */
    fun reconcileCheckpointsJsonSafe(
        handle: Long,
        checkpointsJson: String,
        unackedObsJson: String,
        nowMs: Long
    ): String? {
        if (handle == 0L || !ensureLoaded()) return null
        return runCatching {
            nativeReconcileCheckpointsJson(handle, checkpointsJson, unackedObsJson, nowMs)
        }.getOrNull()
    }

    /**
     * Graceful wrapper around [nativeLoadClutterBin] that catches [UnsatisfiedLinkError]
     * against pre-staged host/device JNI binaries and automatically activates once rebuilt.
     */
    fun loadClutterBinSafe(handle: Long, bytes: ByteArray): Boolean {
        if (handle == 0L || bytes.isEmpty() || !ensureLoaded()) return false
        return runCatching {
            nativeLoadClutterBin(handle, bytes) >= 0
        }.getOrDefault(false)
    }

    /**
     * Graceful wrapper around [nativeLoadC123Pack] that catches [UnsatisfiedLinkError]
     * against pre-staged host/device JNI binaries and returns null when unavailable.
     */
    fun loadC123PackSafe(jsonBytes: ByteArray): String? {
        if (jsonBytes.isEmpty() || !ensureLoaded()) return null
        return runCatching {
            nativeLoadC123Pack(jsonBytes)
        }.getOrNull()
    }

    /**
     * Graceful wrapper around [nativeActiveC123PackVersion] that catches [UnsatisfiedLinkError]
     * against pre-staged host/device JNI binaries and returns null when unavailable.
     */
    fun activeC123PackVersionSafe(): String? {
        if (!ensureLoaded()) return null
        return runCatching {
            nativeActiveC123PackVersion().trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }
}
