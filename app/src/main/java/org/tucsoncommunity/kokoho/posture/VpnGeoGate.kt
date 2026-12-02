package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Role-scoped observer-city GeoIP VPN gate for elevated Kokoho seats.
 *
 *  - Standard functions (scanning, map/state sync, app updates, sharing, witness sightings, bug reports,
 *    and `RESPONDER`-only seats) NEVER require a VPN.
 *  - Elevated seats (`VALIDATOR`, `INTELLIGENCE`, `MANAGER`, `ADMIN`, `DEV`, `OWNER`) operating from an
 *    egress IP inside the observer's current city (`< 45 km` from observer GPS) gracefully cap standard
 *    Hub requests to `STANDARD` scope (`X-Kokoho-Scope-Cap: STANDARD`) and surface a silent notice
 *    when accessing validation, editing, or intelligence features.
 */
object VpnGeoGate {

    enum class Verdict {
        ALLOWED,
        BLOCKED_TUCSON,
        UNSEATED;

        companion object {
            val BLOCKED_OBSERVER_CITY: Verdict get() = BLOCKED_TUCSON
        }
    }

    data class GeoSample(
        val country: String = "",
        val region: String = "",
        val city: String = "",
        val lat: Double = Double.NaN,
        val lon: Double = Double.NaN
    )

    const val STATUS_VPN_REQUIRED_OBSERVER_CITY = "VPN_REQUIRED_OBSERVER_CITY"
    const val STATUS_VPN_REQUIRED_TUCSON = STATUS_VPN_REQUIRED_OBSERVER_CITY

    const val OBSERVER_METRO_RADIUS_KM = 45.0

    const val VPN_NOTICE_TEXT_EN = "VPN needed for elevated features"
    const val VPN_NOTICE_TEXT_ES = "Se requiere VPN para funciones elevadas"

    const val VPN_ADVISORY_MESSAGE =
        "Local metro network detected without an active VPN. Standard scanning, map updates, and sharing remain active, " +
            "while elevated validation, editing, and intelligence features require a VPN exit outside your current city."

    const val TUCSON_VPN_ADVISORY_MESSAGE = VPN_ADVISORY_MESSAGE

    private const val ALLOWED_TTL_MS = 90_000L
    private const val BLOCKED_TTL_MS = 20_000L
    private const val CONNECT_TIMEOUT_MS = 3_500
    private const val READ_TIMEOUT_MS = 3_500

    private val FALLBACK_LOCAL_METRO_REGEX = Regex(
        "\\b(tucson|south tucson|oro valley|marana|sahuarita|vail|catalina|cortaro|" +
            "green valley|rita ranch|flowing wells|casas adobes|tanque verde|" +
            "drexel heights|picture rocks|three points|corona de tucson)\\b",
        RegexOption.IGNORE_CASE
    )

    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(scopeJob + Dispatchers.IO)
    private val cacheLock = Any()
    private val callbackRegistered = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    @Volatile
    private var cachedVerdict: Verdict? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    @Volatile
    private var lastObservedBlockedMetro: Boolean = false

    @Volatile
    private var lastVpnTransportActive: Boolean? = null

    /** Optional deterministic override for JVM / Robolectric unit tests. */
    @Volatile
    internal var testOverrideVerdict: Verdict? = null

    /** Optional deterministic observer coordinates override for unit tests. */
    @Volatile
    internal var testObserverCoords: Pair<Double, Double>? = null

    fun isBlockedObserverCity(): Boolean = lastObservedBlockedMetro

    fun isBlockedTucson(): Boolean = isBlockedObserverCity()

    /**
     * Strict elevated-only UI gate for the VPN notice pill:
     * visible ONLY when the device holds an elevated role (VALIDATOR, MANAGER, ADMIN, DEV, INTELLIGENCE, OWNER)
     * AND egress is in the observer's local metro. Unseated and RESPONDER-only users ALWAYS get false.
     */
    fun shouldShowVpnNotice(context: Context): Boolean =
        DeviceTrustManager.hasElevatedRole(context) && isBlockedObserverCity()

    fun addListener(listener: (blockedMetro: Boolean) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private fun updateBlockedFlagAndNotify(blocked: Boolean) {
        val changed = lastObservedBlockedMetro != blocked
        lastObservedBlockedMetro = blocked
        if (!changed && listeners.isEmpty()) return
        if (changed) {
            val dispatch = Runnable {
                for (l in listeners) {
                    runCatching { l(blocked) }
                }
            }
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper != null && Looper.myLooper() != mainLooper) {
                Handler(mainLooper).post(dispatch)
            } else {
                dispatch.run()
            }
            DeviceTrustManager.notifyTrustStateListeners()
        }
    }

    fun invalidateCache() {
        synchronized(cacheLock) {
            cachedVerdict = null
            cachedAtMs = 0L
        }
    }

    internal fun resetForTest() {
        scopeJob.cancelChildren()
        testOverrideVerdict = null
        testObserverCoords = null
        invalidateCache()
        lastObservedBlockedMetro = false
        lastVpnTransportActive = null
    }

    internal fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val rKm = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2.0) * sin(dLon / 2.0)
        val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return rKm * c
    }

    /**
     * Generalized observer-city GeoIP check (`< 45 km` from observer's current GPS coordinates).
     * Falls back to [isTucsonGeo] only when observer GPS coordinates are unavailable.
     */
    fun isObserverCurrentMetro(
        sample: GeoSample?,
        observerLat: Double?,
        observerLon: Double?
    ): Boolean {
        if (sample == null) return false
        if (observerLat != null && observerLon != null &&
            observerLat.isFinite() && observerLon.isFinite() &&
            sample.lat.isFinite() && sample.lon.isFinite() &&
            (sample.lat != 0.0 || sample.lon != 0.0)
        ) {
            return haversineKm(observerLat, observerLon, sample.lat, sample.lon) < OBSERVER_METRO_RADIUS_KM
        }
        return isTucsonGeo(sample)
    }

    fun isTucsonGeo(sample: GeoSample?): Boolean {
        if (sample == null) return false
        val lat = sample.lat
        val lon = sample.lon
        if (lat.isFinite() && lon.isFinite() && (lat != 0.0 || lon != 0.0)) {
            if (lat in 31.80..32.60 && lon in -111.40..-110.50) {
                return true
            }
        }
        val country = sample.country.trim().uppercase()
        val region = sample.region.trim().uppercase()
        val city = sample.city.trim()
        val isUs = country.isEmpty() || country == "US" || country == "USA" || country == "UNITED STATES"
        val isAz = region.isEmpty() || region == "AZ" || region == "ARIZONA" || region == "US-AZ"
        return isUs && isAz && city.isNotEmpty() && FALLBACK_LOCAL_METRO_REGEX.containsMatchIn(city)
    }

    private fun resolveObserverCoords(context: Context): Pair<Double, Double>? {
        testObserverCoords?.let { return it }
        ScanForegroundService.lastFix?.let { fix ->
            if (fix.latitude.isFinite() && fix.longitude.isFinite()) {
                return fix.latitude to fix.longitude
            }
        }
        return runCatching {
            val lm = context.getSystemService(LocationManager::class.java) ?: return@runCatching null
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            providers.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
                .filter { it.latitude.isFinite() && it.longitude.isFinite() }
                .maxByOrNull { it.time }
                ?.let { it.latitude to it.longitude }
        }.getOrNull()
    }

    internal fun isLoopbackHubUrl(hubUrl: String): Boolean {
        val host = runCatching { URI(hubUrl.trim()).host?.lowercase().orEmpty() }.getOrDefault("")
        return host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
    }

    fun ensureNetworkCallbackRegistered(context: Context) {
        val app = context.applicationContext ?: context
        if (!callbackRegistered.compareAndSet(false, true)) return
        runCatching {
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onTopologyMaybeChanged(app, cm, network)
                }

                override fun onLost(network: Network) {
                    invalidateCache()
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val prevVpn = lastVpnTransportActive
                    if (prevVpn == null || prevVpn != hasVpn) {
                        lastVpnTransportActive = hasVpn
                        onTopologyMaybeChanged(app, cm, network)
                    }
                }
            })
        }
    }

    private fun onTopologyMaybeChanged(app: Context, cm: ConnectivityManager, network: Network) {
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
        if (caps != null) {
            lastVpnTransportActive = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        val wasBlocked = lastObservedBlockedMetro
        invalidateCache()
        if (wasBlocked || DeviceTrustManager.hasElevatedRole(app)) {
            scope.launch {
                val verdict = checkHubEgressAllowedBlocking(app, forceSeatedCheck = false, bypassCache = true)
                if (wasBlocked && verdict == Verdict.ALLOWED) {
                    DeviceTrustManager.ensureEnrolledAsync(app)
                    if (KokohoSignatures.isAuxnetEnabled(app)) {
                        KokohoHubClient.checkinNow(app)
                    }
                }
            }
        }
    }

    /**
     * Evaluates whether full elevated scope is permitted or must gracefully cap to `STANDARD`
     * because egress originates inside the observer's current metro without VPN.
     *
     * Unseated installs return [Verdict.UNSEATED]; `RESPONDER`-only seats return [Verdict.ALLOWED]
     * unless [forceSeatedCheck] is explicitly requested during pre-enrollment checks.
     */
    fun checkHubEgressAllowedBlocking(
        context: Context,
        forceSeatedCheck: Boolean = false,
        bypassCache: Boolean = false
    ): Verdict {
        val app = context.applicationContext ?: context
        ensureNetworkCallbackRegistered(app)

        val hasSeat = DeviceTrustManager.loadOrExtractSeatIdentity(app) != null
        if (!forceSeatedCheck && !hasSeat) {
            updateBlockedFlagAndNotify(false)
            return Verdict.UNSEATED
        }
        val isElevated = DeviceTrustManager.hasElevatedRole(app)
        if (!forceSeatedCheck && !isElevated) {
            updateBlockedFlagAndNotify(false)
            return Verdict.ALLOWED
        }

        testOverrideVerdict?.let { override ->
            updateBlockedFlagAndNotify(isElevated && override == Verdict.BLOCKED_TUCSON)
            return override
        }

        val hubBase = KokohoHubClient.hubUrl(app)
        if (isLoopbackHubUrl(hubBase)) {
            updateBlockedFlagAndNotify(false)
            return Verdict.ALLOWED
        }

        val now = System.currentTimeMillis()
        if (!bypassCache) {
            synchronized(cacheLock) {
                val cur = cachedVerdict
                if (cur != null) {
                    val ttl = if (cur == Verdict.BLOCKED_TUCSON) BLOCKED_TTL_MS else ALLOWED_TTL_MS
                    if (now - cachedAtMs in 0..ttl) {
                        updateBlockedFlagAndNotify(isElevated && cur == Verdict.BLOCKED_TUCSON)
                        return cur
                    }
                }
            }
        }

        val obs = resolveObserverCoords(app)
        val sample = resolveClientGeoBlocking()
        val resolvedVerdict = if (sample != null && isObserverCurrentMetro(sample, obs?.first, obs?.second)) {
            Verdict.BLOCKED_TUCSON
        } else {
            Verdict.ALLOWED
        }

        synchronized(cacheLock) {
            cachedVerdict = resolvedVerdict
            cachedAtMs = System.currentTimeMillis()
        }
        updateBlockedFlagAndNotify(isElevated && resolvedVerdict == Verdict.BLOCKED_TUCSON)
        return resolvedVerdict
    }

    fun recheckAsync(
        context: Context,
        forceSeatedCheck: Boolean = false,
        onResult: ((Verdict) -> Unit)? = null
    ) {
        val app = context.applicationContext ?: context
        scope.launch {
            val verdict = checkHubEgressAllowedBlocking(
                context = app,
                forceSeatedCheck = forceSeatedCheck,
                bypassCache = true
            )
            if (verdict == Verdict.ALLOWED && DeviceTrustManager.loadOrExtractSeatIdentity(app) != null) {
                DeviceTrustManager.ensureEnrolledAsync(app)
                if (KokohoSignatures.isAuxnetEnabled(app)) {
                    KokohoHubClient.checkinNow(app)
                }
            }
            if (onResult != null) {
                withContext(Dispatchers.Main) {
                    onResult(verdict)
                }
            }
        }
    }

    private fun resolveClientGeoBlocking(): GeoSample? {
        val providers: List<() -> GeoSample?> = listOf(
            {
                val raw = fetchGeoJson("https://get.geojs.io/v1/ip/geo.json") ?: return@listOf null
                val j = JSONObject(raw)
                GeoSample(
                    country = j.optString("country_code").ifBlank { j.optString("country") },
                    region = j.optString("region"),
                    city = j.optString("city"),
                    lat = j.optString("latitude").toDoubleOrNull() ?: Double.NaN,
                    lon = j.optString("longitude").toDoubleOrNull() ?: Double.NaN
                )
            },
            {
                val raw = fetchGeoJson("https://ipwho.is/") ?: return@listOf null
                val j = JSONObject(raw)
                if (j.has("success") && !j.optBoolean("success", true)) return@listOf null
                GeoSample(
                    country = j.optString("country_code").ifBlank { j.optString("country") },
                    region = j.optString("region_code").ifBlank { j.optString("region") },
                    city = j.optString("city"),
                    lat = j.optDouble("latitude", Double.NaN),
                    lon = j.optDouble("longitude", Double.NaN)
                )
            },
            {
                val raw = fetchGeoJson("https://freeipapi.com/api/json") ?: return@listOf null
                val j = JSONObject(raw)
                GeoSample(
                    country = j.optString("countryCode").ifBlank { j.optString("countryName") },
                    region = j.optString("regionName"),
                    city = j.optString("cityName"),
                    lat = j.optDouble("latitude", Double.NaN),
                    lon = j.optDouble("longitude", Double.NaN)
                )
            }
        )

        for (provider in providers) {
            val sample = runCatching { provider() }.getOrNull()
            if (sample != null && (sample.city.isNotBlank() || sample.lat.isFinite())) {
                return sample
            }
        }
        return null
    }

    private fun fetchGeoJson(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Cache-Control", "no-store")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}
