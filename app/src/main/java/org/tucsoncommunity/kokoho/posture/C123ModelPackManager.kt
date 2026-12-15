package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/**
 * Manages download, SHA-256 verification, atomic disk caching, startup auto-loading, and live
 * JNI hot-swapping of the decoupled C1/C2/C3 model pack (`C123ModelPack`) from Kokoho Hub.
 *
 * Cache layout:
 * - Pack payload: `filesDir/models/c123/active.json`
 * - Metadata prefs (stored in canonical `kokoho_settings_prefs`):
 *   `c123_pack_version`, `c123_pack_sha256`, `c123_pack_abi`, `c123_pack_synced_at_ms`.
 *
 * Any ABI mismatch, SHA-256 mismatch, corrupt cache file, or Rust validation error falls back
 * silently to the previously active verified pack or compiled-in Rust defaults.
 */
object C123ModelPackManager {

    private const val TAG = "C123ModelPackManager"

    const val EXPECTED_C123_ABI: Int = 1
    const val DEFAULT_PACK_VERSION: String = "compiled-default"
    const val MANIFEST_PATH: String = "/v1/models/c123/manifest"
    const val DEFAULT_PACK_PATH: String = "/v1/models/c123/pack"

    private const val MODEL_SUBDIR = "models/c123"
    private const val ACTIVE_FILE_NAME = "active.json"
    private const val TEMP_FILE_NAME = "active.json.tmp"
    internal const val MAX_PACK_BYTES: Long = 4L * 1024L * 1024L
    internal const val DEFAULT_SYNC_INTERVAL_MS: Long = 15L * 60_000L

    internal const val KEY_PACK_VERSION = "c123_pack_version"
    internal const val KEY_PACK_SHA256 = "c123_pack_sha256"
    internal const val KEY_PACK_ABI = "c123_pack_abi"
    internal const val KEY_PACK_SYNCED_AT_MS = "c123_pack_synced_at_ms"
    internal const val KEY_PACK_CHECKED_AT_MS = "c123_pack_checked_at_ms"

    data class C123Manifest(
        val packVersion: String,
        val c123Abi: Int,
        val sha256: String,
        val bytes: Long,
        val url: String,
        val channel: String = "",
        val createdAtMs: Long = 0L
    )

    data class PackLoadResult(
        val ok: Boolean,
        val packVersion: String? = null,
        val c123Abi: Int? = null,
        val error: String? = null
    )

    enum class SyncOutcome {
        UPDATED,
        UP_TO_DATE,
        SKIPPED_ABI_MISMATCH,
        SKIPPED_THROTTLED,
        REJECTED_SHA_MISMATCH,
        REJECTED_LOADER,
        FAILED_NETWORK_OR_PARSE
    }

    data class SyncResult(
        val outcome: SyncOutcome,
        val activeVersion: String,
        val detail: String = ""
    )

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncLock = Any()

    @Volatile
    private var startupLoadAttempted: Boolean = false

    @Volatile
    private var lastAttemptedFileStamp: Long = -1L

    @Volatile
    private var lastKnownActiveVersion: String? = null

    @Volatile
    internal var nativeVersionReaderForTest: (() -> String?)? = null

    fun packDir(context: Context): File {
        val app = context.applicationContext ?: context
        return File(app.filesDir, MODEL_SUBDIR)
    }

    fun activePackFile(context: Context): File = File(packDir(context), ACTIVE_FILE_NAME)

    fun cachedPackVersion(context: Context): String? {
        val app = context.applicationContext ?: context
        return KokohoPrefsStore.settings(app)
            .getString(KEY_PACK_VERSION, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * Returns the live active C1/C2/C3 pack version from Rust JNI when loaded, or the cached /
     * default `"compiled-default"` version in JVM unit tests where JNI is unavailable.
     * Performs zero disk I/O so it is safe to call from telemetry hot paths.
     */
    fun activePackVersion(): String {
        val reader = nativeVersionReaderForTest ?: KokohoGraphNative::activeC123PackVersionSafe
        val fromNative = runCatching { reader() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if (fromNative != null) {
            return fromNative
        }
        return lastKnownActiveVersion?.takeIf { it.isNotBlank() } ?: DEFAULT_PACK_VERSION
    }

    /**
     * Parses a Hub `/v1/models/c123/manifest` JSON payload into a validated [C123Manifest].
     */
    fun parseManifest(jsonText: String): C123Manifest? {
        if (jsonText.isBlank()) return null
        return runCatching {
            val obj = JSONObject(jsonText)
            val packVersion = obj.optString("pack_version", "").trim()
            if (packVersion.isEmpty()) return null
            if (!obj.has("c123_abi")) return null
            val abi = obj.optInt("c123_abi", -1)
            if (abi < 0) return null
            val sha256 = obj.optString("sha256", "").trim().lowercase(Locale.US)
            if (!isValidSha256Hex(sha256)) return null
            val bytes = obj.optLong("bytes", 0L).coerceAtLeast(0L)
            val url = obj.optString("url", "").trim().ifEmpty { DEFAULT_PACK_PATH }
            val channel = obj.optString("channel", "").trim()
            val createdAtMs = obj.optLong("created_at_ms", 0L).coerceAtLeast(0L)
            C123Manifest(
                packVersion = packVersion,
                c123Abi = abi,
                sha256 = sha256,
                bytes = bytes,
                url = url,
                channel = channel,
                createdAtMs = createdAtMs
            )
        }.getOrNull()
    }

    /**
     * Parses the compact JSON result returned by `KokohoGraphNative.nativeLoadC123Pack`.
     */
    internal fun parseLoaderResponse(jsonText: String?): PackLoadResult {
        if (jsonText.isNullOrBlank()) {
            return PackLoadResult(ok = false, error = "native library unavailable")
        }
        return runCatching {
            val obj = JSONObject(jsonText)
            val ok = obj.optBoolean("ok", false)
            if (ok) {
                PackLoadResult(
                    ok = true,
                    packVersion = obj.optString("pack_version", "").trim().takeIf { it.isNotEmpty() },
                    c123Abi = if (obj.has("c123_abi")) obj.optInt("c123_abi", EXPECTED_C123_ABI) else null
                )
            } else {
                PackLoadResult(
                    ok = false,
                    error = obj.optString("error", "native loader rejected pack").trim()
                )
            }
        }.getOrElse { err ->
            PackLoadResult(ok = false, error = "malformed loader response: ${err.message}")
        }
    }

    /**
     * Default JNI loader that hot-swaps the active C1/C2/C3 weights in `kokoho-graph`.
     */
    internal fun loadPackIntoNative(bytes: ByteArray): PackLoadResult {
        val raw = KokohoGraphNative.loadC123PackSafe(bytes)
        return parseLoaderResponse(raw)
    }

    /**
     * Startup auto-loader invoked when the Rust native graph engine initializes.
     * If a cached `filesDir/models/c123/active.json` exists, verifies both SHA-256 and `c123_abi`
     * before calling `nativeLoadC123Pack(bytes)`. Falls back silently to compiled-in defaults if
     * absent, corrupt, or incompatible.
     */
    fun ensureCachedPackLoaded(
        context: Context,
        force: Boolean = false,
        packLoader: (ByteArray) -> PackLoadResult = ::loadPackIntoNative
    ): Boolean {
        val app = context.applicationContext ?: context
        synchronized(syncLock) {
            val file = activePackFile(app)
            val fileStamp = if (file.isFile) (file.length() * 31L) xor file.lastModified() else 0L
            if (!force && startupLoadAttempted && fileStamp == lastAttemptedFileStamp) {
                return lastKnownActiveVersion != null
            }
            startupLoadAttempted = true
            lastAttemptedFileStamp = fileStamp
            if (!file.isFile || file.length() !in 1L..MAX_PACK_BYTES) {
                return false
            }
            val prefs = KokohoPrefsStore.settings(app)
            val storedSha = prefs.getString(KEY_PACK_SHA256, null)?.trim()?.lowercase(Locale.US)
            val storedAbi = prefs.getInt(KEY_PACK_ABI, -1)
            val storedVersion = prefs.getString(KEY_PACK_VERSION, null)?.trim()
            if (storedAbi != EXPECTED_C123_ABI || storedSha == null || !isValidSha256Hex(storedSha)) {
                return false
            }
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
            if (bytes.isEmpty() || bytes.size.toLong() > MAX_PACK_BYTES) {
                return false
            }
            if (!sha256Hex(bytes).equals(storedSha, ignoreCase = true)) {
                runCatching { Log.w(TAG, "Cached C123 pack SHA-256 mismatch; keeping compiled defaults") }
                return false
            }
            val payloadAbi = extractPackAbi(bytes)
            if (payloadAbi != EXPECTED_C123_ABI) {
                runCatching { Log.w(TAG, "Cached C123 pack ABI $payloadAbi != $EXPECTED_C123_ABI; keeping compiled defaults") }
                return false
            }
            val res = runCatching { packLoader(bytes) }.getOrElse { err ->
                PackLoadResult(ok = false, error = err.message)
            }
            if (!res.ok) {
                if (res.error.equals("native library unavailable", ignoreCase = true)) {
                    // Retry automatically once KokohoGraphNative finishes loading.
                    startupLoadAttempted = false
                    lastAttemptedFileStamp = -1L
                }
                runCatching { Log.w(TAG, "Startup C123 pack load skipped: ${res.error}") }
                return false
            }
            val resolvedVersion = res.packVersion
                ?: extractPackVersion(bytes)
                ?: storedVersion
                ?: DEFAULT_PACK_VERSION
            lastKnownActiveVersion = resolvedVersion
            return true
        }
    }

    /**
     * Triggers an asynchronous background check and hot-swap sync against Hub
     * `/v1/models/c123/manifest` and `/v1/models/c123/pack`.
     */
    fun syncAsync(
        context: Context,
        force: Boolean = false,
        onComplete: ((SyncResult) -> Unit)? = null
    ) {
        val app = context.applicationContext ?: context
        syncScope.launch {
            val result = syncBlocking(app, force = force)
            if (onComplete != null) {
                withContext(Dispatchers.Main) { onComplete(result) }
            }
        }
    }

    /**
     * Synchronously checks `/v1/models/c123/manifest`, validates `c123_abi == EXPECTED_C123_ABI`,
     * downloads and SHA-256 verifies `/v1/models/c123/pack` when newer or cache is missing/corrupt,
     * atomically persists `filesDir/models/c123/active.json`, and hot-swaps live Rust weights.
     */
    fun syncBlocking(
        context: Context,
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        hubBaseUrl: String? = null,
        httpFetcher: (String) -> ByteArray? = ::httpGetBytes,
        packLoader: (ByteArray) -> PackLoadResult = ::loadPackIntoNative
    ): SyncResult {
        val app = context.applicationContext ?: context
        synchronized(syncLock) {
            val prefs = KokohoPrefsStore.settings(app)
            val lastChecked = prefs.getLong(KEY_PACK_CHECKED_AT_MS, 0L)
            if (!force && lastChecked > 0L && (nowMs - lastChecked) in 0L until DEFAULT_SYNC_INTERVAL_MS) {
                return SyncResult(
                    outcome = SyncOutcome.SKIPPED_THROTTLED,
                    activeVersion = activePackVersion(),
                    detail = "recently checked"
                )
            }

            val base = (hubBaseUrl ?: KokohoHubClient.hubUrl(app)).trim().trimEnd('/')
            if (base.isEmpty()) {
                return SyncResult(
                    outcome = SyncOutcome.FAILED_NETWORK_OR_PARSE,
                    activeVersion = activePackVersion(),
                    detail = "empty hub base url"
                )
            }

            val manifestUrl = "$base$MANIFEST_PATH"
            val manifestBytes = runCatching { httpFetcher(manifestUrl) }.getOrNull()
                ?: return SyncResult(
                    outcome = SyncOutcome.FAILED_NETWORK_OR_PARSE,
                    activeVersion = activePackVersion(),
                    detail = "manifest fetch failed"
                )
            val manifest = parseManifest(String(manifestBytes, Charsets.UTF_8))
                ?: return SyncResult(
                    outcome = SyncOutcome.FAILED_NETWORK_OR_PARSE,
                    activeVersion = activePackVersion(),
                    detail = "invalid manifest JSON"
                )

            prefs.edit().putLong(KEY_PACK_CHECKED_AT_MS, nowMs).apply()

            if (manifest.c123Abi != EXPECTED_C123_ABI) {
                return SyncResult(
                    outcome = SyncOutcome.SKIPPED_ABI_MISMATCH,
                    activeVersion = activePackVersion(),
                    detail = "manifest c123_abi=${manifest.c123Abi} expected=$EXPECTED_C123_ABI"
                )
            }

            if (manifest.bytes > MAX_PACK_BYTES) {
                return SyncResult(
                    outcome = SyncOutcome.FAILED_NETWORK_OR_PARSE,
                    activeVersion = activePackVersion(),
                    detail = "manifest pack size ${manifest.bytes} exceeds limit"
                )
            }

            val cachedVersion = cachedPackVersion(app)
            val cachedSha = prefs.getString(KEY_PACK_SHA256, null)?.trim()?.lowercase(Locale.US)
            val activeFile = activePackFile(app)
            val cacheValidAndMatching = cachedVersion == manifest.packVersion &&
                cachedSha == manifest.sha256 &&
                activeFile.isFile &&
                activeFile.length() in 1L..MAX_PACK_BYTES &&
                sha256FileHex(activeFile).equals(manifest.sha256, ignoreCase = true)

            if (cacheValidAndMatching) {
                if (activePackVersion() != manifest.packVersion) {
                    val cachedBytes = runCatching { activeFile.readBytes() }.getOrNull()
                    if (cachedBytes != null && extractPackAbi(cachedBytes) == EXPECTED_C123_ABI) {
                        val loaded = runCatching { packLoader(cachedBytes) }.getOrNull()
                        if (loaded?.ok == true) {
                            lastKnownActiveVersion = loaded.packVersion ?: manifest.packVersion
                            startupLoadAttempted = true
                        }
                    }
                }
                return SyncResult(
                    outcome = SyncOutcome.UP_TO_DATE,
                    activeVersion = activePackVersion(),
                    detail = "already at ${manifest.packVersion}"
                )
            }

            val packUrl = resolvePackUrl(base, manifest.url)
            val packBytes = runCatching { httpFetcher(packUrl) }.getOrNull()
                ?: return SyncResult(
                    outcome = SyncOutcome.FAILED_NETWORK_OR_PARSE,
                    activeVersion = activePackVersion(),
                    detail = "pack download failed"
                )
            if (packBytes.isEmpty() || packBytes.size.toLong() > MAX_PACK_BYTES) {
                return SyncResult(
                    outcome = SyncOutcome.FAILED_NETWORK_OR_PARSE,
                    activeVersion = activePackVersion(),
                    detail = "pack payload empty or oversized (${packBytes.size} bytes)"
                )
            }

            val actualSha = sha256Hex(packBytes)
            if (!actualSha.equals(manifest.sha256, ignoreCase = true)) {
                runCatching {
                    Log.w(TAG, "C123 pack SHA-256 mismatch: expected=${manifest.sha256} actual=$actualSha")
                }
                return SyncResult(
                    outcome = SyncOutcome.REJECTED_SHA_MISMATCH,
                    activeVersion = activePackVersion(),
                    detail = "sha256 mismatch"
                )
            }

            val payloadAbi = extractPackAbi(packBytes)
            if (payloadAbi != EXPECTED_C123_ABI) {
                return SyncResult(
                    outcome = SyncOutcome.SKIPPED_ABI_MISMATCH,
                    activeVersion = activePackVersion(),
                    detail = "payload c123_abi=$payloadAbi expected=$EXPECTED_C123_ABI"
                )
            }

            val dir = packDir(app)
            if (!dir.exists()) dir.mkdirs()
            val tmpFile = File(dir, TEMP_FILE_NAME)
            val stagedOk = runCatching {
                FileOutputStream(tmpFile).use { out ->
                    out.write(packBytes)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
                true
            }.getOrDefault(false)
            if (!stagedOk) {
                tmpFile.delete()
                return SyncResult(
                    outcome = SyncOutcome.FAILED_NETWORK_OR_PARSE,
                    activeVersion = activePackVersion(),
                    detail = "failed to stage pack file"
                )
            }

            val loadRes = runCatching { packLoader(packBytes) }.getOrElse { err ->
                PackLoadResult(ok = false, error = err.message ?: "loader threw exception")
            }
            if (!loadRes.ok) {
                tmpFile.delete()
                return SyncResult(
                    outcome = SyncOutcome.REJECTED_LOADER,
                    activeVersion = activePackVersion(),
                    detail = loadRes.error ?: "loader rejected pack"
                )
            }

            val committed = atomicReplace(tmpFile, activeFile)
            if (!committed) {
                tmpFile.delete()
                return SyncResult(
                    outcome = SyncOutcome.FAILED_NETWORK_OR_PARSE,
                    activeVersion = activePackVersion(),
                    detail = "failed to commit active.json"
                )
            }

            val resolvedVersion = loadRes.packVersion?.takeIf { it.isNotBlank() } ?: manifest.packVersion
            prefs.edit()
                .putString(KEY_PACK_VERSION, resolvedVersion)
                .putString(KEY_PACK_SHA256, actualSha)
                .putInt(KEY_PACK_ABI, EXPECTED_C123_ABI)
                .putLong(KEY_PACK_SYNCED_AT_MS, nowMs)
                .apply()

            lastKnownActiveVersion = resolvedVersion
            startupLoadAttempted = true
            lastAttemptedFileStamp = if (activeFile.isFile) (activeFile.length() * 31L) xor activeFile.lastModified() else 0L
            return SyncResult(
                outcome = SyncOutcome.UPDATED,
                activeVersion = activePackVersion(),
                detail = "activated $resolvedVersion"
            )
        }
    }

    internal fun resolvePackUrl(baseUrl: String, manifestUrl: String): String {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanUrl = manifestUrl.trim()
        if (cleanUrl.isEmpty()) return "$cleanBase$DEFAULT_PACK_PATH"
        if (cleanUrl.startsWith("/")) return "$cleanBase$cleanUrl"
        if (cleanUrl.startsWith("http://", ignoreCase = true) || cleanUrl.startsWith("https://", ignoreCase = true)) {
            val baseHost = runCatching { URL(cleanBase).host.lowercase(Locale.US) }.getOrNull()
            val targetHost = runCatching { URL(cleanUrl).host.lowercase(Locale.US) }.getOrNull()
            return if (baseHost != null && baseHost == targetHost) cleanUrl else "$cleanBase$DEFAULT_PACK_PATH"
        }
        return "$cleanBase/$cleanUrl"
    }

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun sha256FileHex(file: File): String = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val hash = digest.digest()
        val sb = StringBuilder(hash.size * 2)
        for (b in hash) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        }
        sb.toString()
    }.getOrDefault("")

    private fun isValidSha256Hex(value: String): Boolean {
        if (value.length != 64) return false
        for (ch in value) {
            val isHex = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
            if (!isHex) return false
        }
        return true
    }

    private fun extractPackAbi(bytes: ByteArray): Int = runCatching {
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        if (obj.has("c123_abi")) obj.optInt("c123_abi", -1) else -1
    }.getOrDefault(-1)

    private fun extractPackVersion(bytes: ByteArray): String? = runCatching {
        JSONObject(String(bytes, Charsets.UTF_8))
            .optString("pack_version", "")
            .trim()
            .takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun atomicReplace(source: File, target: File): Boolean {
        return runCatching {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Throwable) {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            true
        }.getOrElse {
            if (target.exists()) target.delete()
            if (source.renameTo(target)) {
                true
            } else {
                runCatching {
                    source.copyTo(target, overwrite = true)
                    source.delete()
                    true
                }.getOrDefault(false)
            }
        }
    }

    private fun httpGetBytes(urlStr: String): ByteArray? {
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true) {
            val host = runCatching { URL(urlStr).host.lowercase(Locale.US) }.getOrNull()
            if (host != "127.0.0.1" && host != "localhost") {
                return null
            }
        }
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "Kokoho-Android")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) return null
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_PACK_BYTES) return null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    internal fun resetForTest(context: Context? = null) {
        synchronized(syncLock) {
            startupLoadAttempted = false
            lastAttemptedFileStamp = -1L
            lastKnownActiveVersion = null
            nativeVersionReaderForTest = null
            if (context != null) {
                val app = context.applicationContext ?: context
                runCatching { packDir(app).deleteRecursively() }
                KokohoPrefsStore.settings(app).edit()
                    .remove(KEY_PACK_VERSION)
                    .remove(KEY_PACK_SHA256)
                    .remove(KEY_PACK_ABI)
                    .remove(KEY_PACK_SYNCED_AT_MS)
                    .remove(KEY_PACK_CHECKED_AT_MS)
                    .commit()
            }
        }
    }
}
