package org.tucsoncommunity.kokoho.online

import android.content.Context
import android.location.Location
import org.tucsoncommunity.kokoho.BuildConfig
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.Hit
import org.tucsoncommunity.kokoho.util.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/**
 * Online and local ADS-B aircraft monitoring: police / government aircraft from community ADS-B
 * feeds (when Hub sector sync is offline) and local RTL-SDR Mode-S reception.
 */
class OnlineWatch(
    private val context: Context,
    private val scope: CoroutineScope,
    private val location: () -> Location?,
    @Suppress("UNUSED_PARAMETER") onCallout: (String) -> Unit = {},
    private val onAlert: (Alert) -> Unit
) {
    enum class Level { LOUD, QUIET, LOG }

    /** A new sighting for the service to log and, if it clears the alert threshold, to alert on. */
    data class Alert(
        val hit: Hit,
        val lat: Double,
        val lon: Double,
        val key: String,
        /** What to say aloud; null for the short word of the hit. */
        val spoken: String? = null,
        /** Sound and voice, a notification only, or nothing beyond the log. */
        val level: Level = Level.LOUD,
        /** False for a sighting already logged that only now clears the alert threshold. */
        val log: Boolean = true
    )

    /** An answer other than 200. */
    internal class HttpError(val code: Int) : Exception("HTTP $code")

    private var aircraftJob: Job? = null
    private val loiter get() = PoliceAircraft.sharedOrbitTracker
    private val lastAircraftHit = HashMap<String, Long>()

    private fun airOn() = Prefs.categoryEnabled(context, Category.AIRCRAFT)

    /** Starts or stops aircraft polling to match Settings. */
    fun sync() {
        val wantAir = airOn() && Prefs.aircraftOnline(context)
        if (wantAir && aircraftJob?.isActive != true) {
            aircraftJob = scope.launch(Dispatchers.IO) {
                while (isActive) { runCatching { pollAircraft() }.onFailure { aircraftStatus = "Error: ${it.message}" }; delay(Prefs.aircraftPollSec(context) * 1000L) }
            }
        } else if (!wantAir) {
            aircraftJob?.cancel(); aircraftJob = null; AmbientThreats.aircraft = null
            aircraftStatus = if (airOn()) "Online feeds off: only aircraft your RTL-SDR hears" else ""
            PoliceAircraft.latest = emptyList()
        }
    }

    fun stop() {
        aircraftJob?.cancel()
        aircraftJob = null
        AmbientThreats.clear()
        PoliceAircraft.latest = emptyList()
    }

    private fun pollAircraft() {
        val nowPoll = System.currentTimeMillis()
        if (org.tucsoncommunity.kokoho.posture.KokohoHubClient.hasFreshHubFlightSync(context, nowPoll)) {
            if (PoliceAircraft.latestAt > 0L && nowPoll - PoliceAircraft.latestAt > org.tucsoncommunity.kokoho.posture.KokohoHubClient.HUB_FLIGHT_SYNC_FRESH_MS) {
                PoliceAircraft.latest = emptyList()
            }
            aircraftStatus = "Synced via Auxnet Hub sector feed"
            return
        }
        val me = location() ?: run { aircraftStatus = "Waiting for a GPS fix"; return }
        val registry = PoliceAircraft.load(context)
        var lastError: String? = null
        val radiusKm = Prefs.aircraftRadiusKm(context)
        val json = PoliceAircraft.feedUrls(me.latitude, me.longitude, radiusKm).firstNotNullOfOrNull { url ->
            runCatching { httpGet(url, emptyMap()) }.onFailure { lastError = it.message }.getOrNull()
        } ?: run { aircraftStatus = "ADS-B feeds unreachable" + (lastError?.let { " ($it)" } ?: ""); return }
        val planes = PoliceAircraft.parseFeed(json)
        val now = System.currentTimeMillis()
        var best: Hit? = null
        val seen = ArrayList<PoliceAircraft.Seen>(planes.size)
        val cautionLevel = Prefs.flightCautionLevel(context)
        val observerRadiusM = Prefs.aircraftAlertDistanceMeters(context)
        val milAllowed = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapMilitaryEnabled(context)
        synchronized(loiter) {
            for (rawP in planes) {
                val p = PoliceAircraft.enrichPlane(rawP)
                val skip = PoliceAircraft.isGroundedOrParked(p) || PoliceAircraft.isGliderOrExcludedTrainer(p)
                val orbitEval = if (skip) PoliceAircraft.OrbitEvaluation() else loiter.evaluate(p, now)
                val circling = orbitEval.isSustainedCircling || orbitEval.recentSustainedOrbitScore >= 0.65
                val distanceM = PoliceAircraft.distance(p, me.latitude, me.longitude)
                val agency = if (skip) null else org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifyAircraftAgency(
                    owner = p.owner,
                    registration = p.registration,
                    callsign = p.callsign,
                    hitLabel = if (circling) PoliceAircraft.CIRCLING else null,
                    type = p.type,
                    hex = p.hex,
                    speedKt = p.speedKt,
                    isCircling = circling,
                    lat = p.lat,
                    lon = p.lon
                )
                if (agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.MILITARY || p.military) {
                    if (!milAllowed || !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryAircraftVisible(
                            context = context,
                            label = "${p.owner.orEmpty()} ${p.callsign.orEmpty()}".trim(),
                            facets = listOf("adsb:icao:${p.hex}"),
                            owner = p.owner
                        )
                    ) {
                        continue
                    }
                }
                val hexUpper = p.hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
                val uuid = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5("adsb:icao:$hexUpper")
                val fbWeight = org.tucsoncommunity.kokoho.posture.KokohoSignatures.suspicionFeedbackWeight(
                    context, uuid, hexUpper, listOf("adsb:icao:$hexUpper")
                )
                val fbMuted = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isEntityFeedbackMuted(
                    context, uuid, hexUpper, listOf("adsb:icao:$hexUpper")
                )
                val assessment = if (skip) null else PoliceAircraft.evaluateFlightSuspicion(
                    owner = p.owner,
                    registration = p.registration,
                    callsign = p.callsign,
                    type = p.type,
                    hex = hexUpper,
                    label = p.owner,
                    agency = agency,
                    orbit = orbitEval,
                    observerLat = me.latitude,
                    observerLon = me.longitude,
                    aircraftLat = p.lat,
                    aircraftLon = p.lon,
                    speedMps = p.speedKt?.let { it * 0.514444 },
                    trackDeg = p.trackDeg,
                    observerRadiusM = observerRadiusM,
                    cautionLevel = cautionLevel,
                    feedbackWeight = fbWeight,
                    feedbackMuted = fbMuted
                )
                val rawHit = if (skip || assessment?.qualifiesForVisibility != true) {
                    null
                } else {
                    PoliceAircraft.classify(p, registry, circling, distanceM, alertM = observerRadiusM)
                        ?: if (cautionLevel == Prefs.FlightCautionLevel.PARANOID) {
                            Hit(
                                Category.AIRCRAFT,
                                "Suspicious aircraft",
                                52,
                                "${p.registration ?: hexUpper} (${p.type ?: "aircraft"}). ${p.owner.orEmpty()}",
                                PoliceAircraft.VIA_ONLINE
                            )
                        } else null
                }
                seen += PoliceAircraft.Seen(p, rawHit)
                if (rawHit == null) continue
                val loud = assessment?.qualifiesForAlert == true
                if (loud && (best == null || rawHit.confidence > best!!.confidence)) best = rawHit
                reportAircraft(rawHit, p.hex, p.lat, p.lon, loud, now, said(rawHit, distanceM, me, p))
            }
            loiter.prune(now)
            lastAircraftHit.entries.removeAll { now - it.value > AIRCRAFT_REPEAT_MS }
        }
        PoliceAircraft.latest = seen
        PoliceAircraft.latestAt = now
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishLocalAircraft(PoliceAircraft.all(now), now)
        AmbientThreats.aircraft = best?.let { now to AmbientThreats.Threat(it.confidence, it.label, Category.AIRCRAFT) }
        aircraftStatus = "Updated ${clock(now)}: ${planes.size} aircraft within $radiusKm km" +
            ((best ?: seen.mapNotNull { it.hit }.maxByOrNull { it.confidence })?.let { " · ${it.label}" } ?: ", none police")
    }

    /**
     * Aircraft heard by the RTL-SDR's own ADS-B receiver (no internet): checked like the feed's,
     * every couple of seconds. [unlocated]: addresses heard without a position, flagged only
     * when they are in the law-enforcement registry.
     */
    fun localAircraft(planes: List<PoliceAircraft.Plane>, unlocated: List<String>) {
        val now = System.currentTimeMillis()
        if (!airOn()) {
            PoliceAircraft.local = emptyList()
            PoliceAircraft.localUnlocated = emptyList()
            return
        }
        val registry = PoliceAircraft.load(context)
        val me = location()
        val seen = ArrayList<PoliceAircraft.Seen>(planes.size)
        val unlocatedSeen = ArrayList<PoliceAircraft.Seen>()
        var best: Hit? = null
        val cautionLevel = Prefs.flightCautionLevel(context)
        val observerRadiusM = Prefs.aircraftAlertDistanceMeters(context)
        val milAllowed = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapMilitaryEnabled(context)
        synchronized(loiter) {
            for (rawP in planes) {
                val p = PoliceAircraft.enrichPlane(rawP)
                val skip = PoliceAircraft.isGroundedOrParked(p) || PoliceAircraft.isGliderOrExcludedTrainer(p)
                val orbitEval = if (skip) PoliceAircraft.OrbitEvaluation() else loiter.evaluate(p, now)
                val circling = orbitEval.isSustainedCircling || orbitEval.recentSustainedOrbitScore >= 0.65
                val distanceM = me?.let { PoliceAircraft.distance(p, it.latitude, it.longitude) }
                val agency = if (skip) null else org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifyAircraftAgency(
                    owner = p.owner,
                    registration = p.registration,
                    callsign = p.callsign,
                    hitLabel = if (circling) PoliceAircraft.CIRCLING else null,
                    type = p.type,
                    hex = p.hex,
                    speedKt = p.speedKt,
                    isCircling = circling,
                    lat = p.lat,
                    lon = p.lon
                )
                if (agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.MILITARY || p.military) {
                    if (!milAllowed || !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryAircraftVisible(
                            context = context,
                            label = "${p.owner.orEmpty()} ${p.callsign.orEmpty()}".trim(),
                            facets = listOf("adsb:icao:${p.hex}"),
                            owner = p.owner
                        )
                    ) {
                        continue
                    }
                }
                val hexUpper = p.hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
                val uuid = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5("adsb:icao:$hexUpper")
                val fbWeight = org.tucsoncommunity.kokoho.posture.KokohoSignatures.suspicionFeedbackWeight(
                    context, uuid, hexUpper, listOf("adsb:icao:$hexUpper")
                )
                val fbMuted = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isEntityFeedbackMuted(
                    context, uuid, hexUpper, listOf("adsb:icao:$hexUpper")
                )
                val assessment = if (skip) null else PoliceAircraft.evaluateFlightSuspicion(
                    owner = p.owner,
                    registration = p.registration,
                    callsign = p.callsign,
                    type = p.type,
                    hex = hexUpper,
                    label = p.owner,
                    agency = agency,
                    orbit = orbitEval,
                    observerLat = me?.latitude,
                    observerLon = me?.longitude,
                    aircraftLat = p.lat,
                    aircraftLon = p.lon,
                    speedMps = p.speedKt?.let { it * 0.514444 },
                    trackDeg = p.trackDeg,
                    observerRadiusM = observerRadiusM,
                    cautionLevel = cautionLevel,
                    feedbackWeight = fbWeight,
                    feedbackMuted = fbMuted
                )
                val hit = if (skip || assessment?.qualifiesForVisibility != true) {
                    null
                } else {
                    PoliceAircraft.classify(p, registry, circling, distanceM, PoliceAircraft.VIA_LOCAL, observerRadiusM)
                }
                seen += PoliceAircraft.Seen(p, hit)
                if (hit == null) continue
                val loud = assessment?.qualifiesForAlert == true
                if (loud && (best == null || hit.confidence > best!!.confidence)) best = hit
                reportAircraft(hit, p.hex, p.lat, p.lon, loud, now, said(hit, distanceM, me, p))
            }
            val hasLocatedAirCandidates = seen.any { !PoliceAircraft.isGroundedOrParked(it.plane) } ||
                PoliceAircraft.latest.any { now - PoliceAircraft.latestAt <= 3 * 60_000L }
            // Unlocated Mode-S frames carry no GPS coordinates: keep as airborne side-input cues rather than plotting on self-position.
            for (hex in unlocated) {
                val normHex = hex.lowercase()
                val rawUnloc = PoliceAircraft.localUnlocatedFrames[normHex] ?: PoliceAircraft.Plane(
                    hex = normHex,
                    callsign = null,
                    registration = null,
                    type = null,
                    owner = null,
                    lat = Double.NaN,
                    lon = Double.NaN,
                    altitudeFt = null,
                    speedKt = null,
                    trackDeg = null,
                    military = false
                )
                val enrichedUnloc = PoliceAircraft.enrichPlane(rawUnloc)
                if (PoliceAircraft.isGroundedOrParked(enrichedUnloc) || PoliceAircraft.isGliderOrExcludedTrainer(enrichedUnloc)) continue
                if (!milAllowed && enrichedUnloc.military) continue
                val hit = PoliceAircraft.heardNearby(normHex, registry)
                unlocatedSeen += PoliceAircraft.Seen(enrichedUnloc, hit)
                if (!hasLocatedAirCandidates && me != null && hit != null && cautionLevel == Prefs.FlightCautionLevel.PARANOID) {
                    reportAircraft(hit, normHex, me.latitude, me.longitude, false, now)
                }
            }
            loiter.prune(now)
        }
        PoliceAircraft.local = seen
        PoliceAircraft.localUnlocated = unlocatedSeen
        PoliceAircraft.localAt = now
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishLocalAircraft(PoliceAircraft.all(now), now)
        best?.let { best ->
            val cur = AmbientThreats.aircraft
            if (cur == null || now - cur.first > AIRCRAFT_MS || best.confidence >= cur.second.score)
                AmbientThreats.aircraft = now to AmbientThreats.Threat(best.confidence, best.label, Category.AIRCRAFT)
        }
    }

    /**
     * Aircraft another Sentinel sent over Sentinel Link: checked here like this phone's own (distance from here), so a
     * phone that only watches still lists and alerts for them. [quiet]: that path's alerts are off, they're only logged.
     */
    fun sharedAircraft(planes: List<PoliceAircraft.Plane>, via: String, quiet: Boolean) {
        if (planes.isEmpty() || !Prefs.categoryEnabled(context, Category.AIRCRAFT)) return
        val now = System.currentTimeMillis()
        val registry = PoliceAircraft.load(context)
        val me = location()
        var best: Hit? = null
        val cautionLevel = Prefs.flightCautionLevel(context)
        val observerRadiusM = Prefs.aircraftAlertDistanceMeters(context)
        val milAllowed = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapMilitaryEnabled(context)
        synchronized(loiter) {
            for (rawP in planes) {
                val p = PoliceAircraft.enrichPlane(rawP)
                val skip = PoliceAircraft.isGroundedOrParked(p) || PoliceAircraft.isGliderOrExcludedTrainer(p)
                val orbitEval = if (skip) PoliceAircraft.OrbitEvaluation() else loiter.evaluate(p, now)
                val circling = orbitEval.isSustainedCircling || orbitEval.recentSustainedOrbitScore >= 0.65
                val distanceM = me?.let { PoliceAircraft.distance(p, it.latitude, it.longitude) }
                val agency = if (skip) null else org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifyAircraftAgency(
                    owner = p.owner,
                    registration = p.registration,
                    callsign = p.callsign,
                    hitLabel = if (circling) PoliceAircraft.CIRCLING else null,
                    type = p.type,
                    hex = p.hex,
                    speedKt = p.speedKt,
                    isCircling = circling,
                    lat = p.lat,
                    lon = p.lon
                )
                if (agency == org.tucsoncommunity.kokoho.posture.KokohoAgency.MILITARY || p.military) {
                    if (!milAllowed || !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryAircraftVisible(
                            context = context,
                            label = "${p.owner.orEmpty()} ${p.callsign.orEmpty()}".trim(),
                            facets = listOf("adsb:icao:${p.hex}"),
                            owner = p.owner
                        )
                    ) {
                        continue
                    }
                }
                val hexUpper = p.hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
                val uuid = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5("adsb:icao:$hexUpper")
                val fbWeight = org.tucsoncommunity.kokoho.posture.KokohoSignatures.suspicionFeedbackWeight(
                    context, uuid, hexUpper, listOf("adsb:icao:$hexUpper")
                )
                val fbMuted = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isEntityFeedbackMuted(
                    context, uuid, hexUpper, listOf("adsb:icao:$hexUpper")
                )
                val assessment = if (skip) null else PoliceAircraft.evaluateFlightSuspicion(
                    owner = p.owner,
                    registration = p.registration,
                    callsign = p.callsign,
                    type = p.type,
                    hex = hexUpper,
                    label = p.owner,
                    agency = agency,
                    orbit = orbitEval,
                    observerLat = me?.latitude,
                    observerLon = me?.longitude,
                    aircraftLat = p.lat,
                    aircraftLon = p.lon,
                    speedMps = p.speedKt?.let { it * 0.514444 },
                    trackDeg = p.trackDeg,
                    observerRadiusM = observerRadiusM,
                    cautionLevel = cautionLevel,
                    feedbackWeight = fbWeight,
                    feedbackMuted = fbMuted
                )
                val hit = if (skip || assessment?.qualifiesForVisibility != true) {
                    null
                } else {
                    PoliceAircraft.classify(p, registry, circling, distanceM, "ADS-B shared by $via", observerRadiusM)
                }
                PoliceAircraft.shared[p.hex] = now to PoliceAircraft.Seen(p, hit)
                if (hit == null) continue
                val loud = !quiet && assessment?.qualifiesForAlert == true
                if (loud && (best == null || hit.confidence > best!!.confidence)) best = hit
                reportAircraft(hit, p.hex, p.lat, p.lon, loud, now, said(hit, distanceM, me, p))
            }
            loiter.prune(now)
        }
        best?.let { best ->
            val cur = AmbientThreats.aircraft
            if (cur == null || now - cur.first > AIRCRAFT_MS || best.confidence >= cur.second.score)
                AmbientThreats.aircraft = now to AmbientThreats.Threat(best.confidence, best.label, Category.AIRCRAFT)
        }
    }

    /**
     * Logs an aircraft hit once per aircraft per 20 minutes; [loud] (strong and close, [PoliceAircraft.alerts]) also
     * alerts, once more when one that was only logged comes close. Called with [loiter] held.
     */
    /** What an aircraft alert says: kind, distance and direction (short voice: the kind only). */
    private fun said(hit: Hit, distanceM: Double?, me: Location?, p: PoliceAircraft.Plane): String? =
        if (org.tucsoncommunity.kokoho.util.Spoken.short(context)) null else org.tucsoncommunity.kokoho.util.Spoken.aircraft(
            hit, distanceM, me?.let { bearingDeg(it.latitude, it.longitude, p.lat, p.lon) })

    private fun reportAircraft(hit: Hit, hex: String, lat: Double, lon: Double, loud: Boolean, now: Long, spoken: String? = null) {
        val key = if (loud) "$hex!" else hex
        if (now - (lastAircraftHit[key] ?: 0L) < AIRCRAFT_REPEAT_MS) return
        // Logged already while it was far: the alert needn't log it again.
        val loggedRecently = loud && now - (lastAircraftHit[hex] ?: 0L) < AIRCRAFT_REPEAT_MS
        lastAircraftHit[key] = now
        lastAircraftHit[hex] = now
        onAlert(Alert(hit, lat, lon, "air:$hex", spoken, level = if (loud) Level.LOUD else Level.LOG, log = !loggedRecently))
    }

    private fun clock(t: Long) = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(t))

    companion object {
        /** How long the receiver's own aircraft threat holds before a weaker one replaces it. */
        private const val AIRCRAFT_MS = 60_000L
        private const val AIRCRAFT_REPEAT_MS = 20 * 60_000L

        @Volatile var aircraftStatus = ""

        internal fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r1 = Math.toRadians(lat1)
            val r2 = Math.toRadians(lat2)
            val dl = Math.toRadians(lon2 - lon1)
            val y = kotlin.math.sin(dl) * kotlin.math.cos(r2)
            val x = kotlin.math.cos(r1) * kotlin.math.sin(r2) - kotlin.math.sin(r1) * kotlin.math.cos(r2) * kotlin.math.cos(dl)
            return (Math.toDegrees(kotlin.math.atan2(y, x)) + 360.0) % 360.0
        }

        /** A plain GET returning the body as text; throws [HttpError] for any answer other than 200. */
        internal fun httpGet(url: String, headers: Map<String, String>): String {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", "${BuildConfig.APPLICATION_ID}/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", "application/json")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            try {
                if (c.responseCode != 200) throw HttpError(c.responseCode)
                return org.tucsoncommunity.kokoho.util.LimitedInputStream(c.inputStream, 32L * 1024 * 1024).bufferedReader().use { it.readText() }
            } finally {
                c.disconnect()
            }
        }
    }
}
