package org.tucsoncommunity.kokoho.posture

import android.content.Context
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.PINPOINT_POINT_RADIUS_M
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.SpatialSample
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.TriangulationResult
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.CachedTriangulation
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.spatialHistory
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.triangulationCache
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache

/**
 * Spatial localization, 2D polar-annulus triangulation, bearing/distance estimators,
 * RF coordinate resolution, remote RF echo deduplication, and distance/staleness formatters.
 */
object KokohoSpatialLocalization {
    fun recordAndTriangulate(
        uuid: String,
        gpsLat: Double?,
        gpsLon: Double?,
        signalDb: Int,
        estDistanceM: Int,
        nowMs: Long,
        decayMs: Long,
        userLat: Double? = gpsLat,
        userLon: Double? = gpsLon,
        evalNowMs: Long = nowMs
    ): TriangulationResult {
        val refClockMs = max(nowMs, evalNowMs)
        val list = spatialHistory.getOrPut(uuid) { mutableListOf() }
        synchronized(list) {
            list.removeAll { refClockMs - it.timestampMs > decayMs }
            val prevBest = list.maxByOrNull { it.signalDb }
            var geometryChanged = false
            val last = list.lastOrNull()
            // Strictly require advancing observation timestamp (`nowMs > last.timestampMs`) so silent cached devices
            // NEVER accumulate synthetic samples along the user's driving route.
            if (gpsLat != null && gpsLon != null && (last == null || nowMs > last.timestampMs)) {
                if (last != null && haversineMeters(last.lat, last.lon, gpsLat, gpsLon) < 12.0) {
                    if (abs(last.signalDb - signalDb) >= 2) geometryChanged = true
                    if (signalDb >= last.signalDb) {
                        last.lat = gpsLat
                        last.lon = gpsLon
                    }
                    last.signalDb = signalDb
                    last.estDistanceM = estDistanceM
                    last.timestampMs = nowMs
                } else {
                    if (last != null &&
                        nowMs - last.timestampMs >= 60_000L &&
                        estDistanceM <= 350 &&
                        haversineMeters(last.lat, last.lon, gpsLat, gpsLon) > 600.0
                    ) {
                        // Short-range mobile emitter relocated to a new scene (> 600m away after >= 60s): start fresh anchor.
                        list.clear()
                        triangulationCache.remove(uuid)
                    }
                    list.add(SpatialSample(gpsLat, gpsLon, signalDb, estDistanceM, nowMs))
                    if (list.size > 32) {
                        val peakSample = list.maxBy { it.signalDb }
                        val dropIdx = if (list.first() === peakSample && list.size > 1) 1 else 0
                        list.removeAt(dropIdx)
                    }
                    geometryChanged = true
                }
            }

            if (list.isEmpty()) {
                val cLat = gpsLat
                val cLon = gpsLon
                val effDist = if (cLat != null && cLon != null && userLat != null && userLon != null) {
                    max(haversineMeters(userLat, userLon, cLat, cLon).roundToInt(), estDistanceM)
                } else {
                    estDistanceM
                }
                return TriangulationResult(
                    centerLat = cLat,
                    centerLon = cLon,
                    estimatedDistanceM = effDist,
                    uncertaintyRadiusM = estDistanceM,
                    spatialConfidence = 40,
                    isApproximatedPosition = false,
                    isPinpointed = false,
                    isClosing = false
                )
            }

            val first = list.first()
            val latest = list.last()
            val best = list.maxBy { it.signalDb }
            val peakEstDistM = list.minOf { it.estDistanceM }
            // Never shrink uncertainty radius by `1/sqrt(N)` without genuine 2D spatial baseline diversity:
            // repeated pings from one parking stall share 100% correlated shadowing/multipath bias.
            val convergedPeakRadiusM = peakEstDistM.coerceAtLeast(18)
            val curUserLat = userLat ?: gpsLat ?: latest.lat
            val curUserLon = userLon ?: gpsLon ?: latest.lon
            val obsIsFresh = evalNowMs - latest.timestampMs <= 8_000L

            // Return cached triangulation if no new observation arrived:
            // Keep centerLat/centerLon strictly anchored at the emitter's cached position (NEVER teleported onto curUserLat/Lon!)
            val cached = triangulationCache[uuid]
            if (!geometryChanged && cached != null && cached.sampleCount == list.size) {
                val cLat = cached.result.centerLat ?: best.lat
                val cLon = cached.result.centerLon ?: best.lon
                val distFromUser = haversineMeters(curUserLat, curUserLon, cLat, cLon).roundToInt()
                val effDist = if (obsIsFresh && !cached.result.isApproximatedPosition && list.size == 1 && distFromUser < 10) {
                    latest.estDistanceM
                } else {
                    distFromUser
                }
                return cached.result.copy(
                    centerLat = cLat,
                    centerLon = cLon,
                    estimatedDistanceM = effDist,
                    isClosing = if (obsIsFresh) cached.result.isClosing else false
                )
            }

            val isClosing = if (obsIsFresh && list.size >= 2) {
                val prev = list[max(0, list.size - 2)]
                latest.estDistanceM < (prev.estDistanceM * 0.88).toInt() || (latest.signalDb - prev.signalDb >= 4)
            } else false

            // Compute total travel baseline across all recorded samples to detect genuine co-moving vehicles
            var totalSpreadM = 0.0
            for (i in list.indices) {
                for (j in i + 1 until list.size) {
                    val d = haversineMeters(list[i].lat, list[i].lon, list[j].lat, list[j].lon)
                    if (d > totalSpreadM) totalSpreadM = d
                }
            }
            val obsSpanMs = latest.timestampMs - first.timestampMs
            val isLiveCoMoving = (evalNowMs - latest.timestampMs <= 20_000L) &&
                list.size >= 3 &&
                obsSpanMs >= 30_000L &&
                totalSpreadM >= 250.0 &&
                (best.signalDb - latest.signalDb) <= 14 &&
                latest.estDistanceM <= 220

            // Stationary RF centroid lock when driving away:
            // When >= 4 samples have localized a stationary source (isApproximatedPosition && uncertaintyRadiusM <= 120)
            // and a new sample arrives further from best (> uncertaintyRadiusM) with weaker signal (<= best.signalDb - 6),
            // keep centerLat/centerLon and uncertaintyRadiusM strictly locked unless a stronger signal (> best.signalDb - 3)
            // appears at a genuinely displaced location.
            val referenceBest = prevBest ?: best
            val hasConvergedStationaryAnchor = list.size >= 4 &&
                cached != null &&
                cached.result.isApproximatedPosition &&
                cached.result.uncertaintyRadiusM <= 120 &&
                cached.result.centerLat != null &&
                cached.result.centerLon != null
            if (hasConvergedStationaryAnchor) {
                val anchorLat = cached!!.result.centerLat!!
                val anchorLon = cached.result.centerLon!!
                val distFromBest = haversineMeters(referenceBest.lat, referenceBest.lon, latest.lat, latest.lon)
                if (distFromBest > cached.result.uncertaintyRadiusM && latest.signalDb <= referenceBest.signalDb - 6) {
                    val keptDistM = haversineMeters(curUserLat, curUserLon, anchorLat, anchorLon).roundToInt()
                    val lockedRes = cached.result.copy(
                        centerLat = anchorLat,
                        centerLon = anchorLon,
                        estimatedDistanceM = keptDistM,
                        isClosing = false,
                        sampleCount = list.size
                    )
                    triangulationCache[uuid] = CachedTriangulation(
                        list.size,
                        curUserLat,
                        curUserLon,
                        signalDb,
                        lockedRes,
                        max(cached.peakSignalDb, best.signalDb)
                    )
                    return lockedRes
                }
                val displacedThresholdM = max(220.0, (referenceBest.estDistanceM + latest.estDistanceM) * 1.45)
                if (distFromBest > displacedThresholdM && latest.signalDb > referenceBest.signalDb - 3 && !isLiveCoMoving) {
                    val recentDisplaced = list.filter {
                        haversineMeters(latest.lat, latest.lon, it.lat, it.lon) <= 120.0 &&
                            latest.timestampMs - it.timestampMs <= 20_000L
                    }.ifEmpty { listOf(latest) }
                    var wSum = 0.0
                    var latW = 0.0
                    var lonW = 0.0
                    for (s in recentDisplaced) {
                        val w = 10.0.pow(s.signalDb / 8.0).coerceIn(1e-12, 1e6)
                        wSum += w
                        latW += s.lat * w
                        lonW += s.lon * w
                    }
                    val dispLat = if (wSum > 0.0) latW / wSum else latest.lat
                    val dispLon = if (wSum > 0.0) lonW / wSum else latest.lon
                    val dispRadM = latest.estDistanceM.coerceIn(20, 150)
                    val dispDistM = haversineMeters(curUserLat, curUserLon, dispLat, dispLon).roundToInt()
                    val dispRes = TriangulationResult(
                        centerLat = dispLat,
                        centerLon = dispLon,
                        estimatedDistanceM = dispDistM,
                        uncertaintyRadiusM = dispRadM,
                        spatialConfidence = 68,
                        isApproximatedPosition = recentDisplaced.size >= 2 || dispRadM <= 35,
                        isPinpointed = false,
                        isClosing = isClosing,
                        sampleCount = list.size
                    )
                    triangulationCache[uuid] = CachedTriangulation(
                        list.size,
                        curUserLat,
                        curUserLon,
                        signalDb,
                        dispRes,
                        max(cached.peakSignalDb, best.signalDb)
                    )
                    return dispRes
                }
            }

            if (isLiveCoMoving) {
                // Genuinely co-moving emitter travelling with the observer: anchor at the live recent window
                // (never lagged hundreds of meters behind at the historical path midpoint).
                val recentWindow = list.filter { latest.timestampMs - it.timestampMs <= 15_000L }.ifEmpty { listOf(latest) }
                var wSum = 0.0
                var latWeighted = 0.0
                var lonWeighted = 0.0
                for (s in recentWindow) {
                    val recencyWeight = kotlin.math.exp(-(latest.timestampMs - s.timestampMs).coerceAtLeast(0L) / 3500.0)
                    val w = 10.0.pow(s.signalDb / 10.0).coerceIn(1e-9, 1e6) * recencyWeight
                    wSum += w
                    latWeighted += s.lat * w
                    lonWeighted += s.lon * w
                }
                val liveLat = if (wSum > 0.0) latWeighted / wSum else latest.lat
                val liveLon = if (wSum > 0.0) lonWeighted / wSum else latest.lon
                val liveRadiusM = latest.estDistanceM.coerceIn(20, 150)
                val rawLiveDist = haversineMeters(curUserLat, curUserLon, liveLat, liveLon).roundToInt()
                val distFromUser = if (list.size == 1 && rawLiveDist < 8) latest.estDistanceM else rawLiveDist
                val res = TriangulationResult(
                    centerLat = liveLat,
                    centerLon = liveLon,
                    estimatedDistanceM = distFromUser,
                    uncertaintyRadiusM = liveRadiusM,
                    spatialConfidence = 74,
                    isApproximatedPosition = true,
                    isPinpointed = false,
                    isClosing = isClosing,
                    sampleCount = list.size
                )
                triangulationCache[uuid] = CachedTriangulation(list.size, curUserLat, curUserLon, signalDb, res)
                return res
            }

            // Stationary emitter: restrict triangulation to the local neighborhood (<= 450m) around peak reception
            // and exclude weak receding tail samples so departing drives never drag or bloom a settled source.
            val recedingGuardRadiusM = (cached?.result?.uncertaintyRadiusM ?: 120).coerceAtLeast(45).toDouble()
            val localSamples = list.filter {
                val distM = haversineMeters(best.lat, best.lon, it.lat, it.lon)
                distM <= 450.0 && !(distM > recedingGuardRadiusM && it.signalDb <= best.signalDb - 6)
            }.ifEmpty { listOf(best) }
            var maxSpreadM = 0.0
            var farA = localSamples.first()
            var farB = localSamples.last()
            for (i in localSamples.indices) {
                for (j in i + 1 until localSamples.size) {
                    val d = haversineMeters(localSamples[i].lat, localSamples[i].lon, localSamples[j].lat, localSamples[j].lon)
                    if (d > maxSpreadM) {
                        maxSpreadM = d
                        farA = localSamples[i]
                        farB = localSamples[j]
                    }
                }
            }

            val crossTrackM = if (localSamples.size >= 3 && maxSpreadM >= 45.0) {
                computeMaxCrossTrackMeters(localSamples, farA, farB)
            } else {
                0.0
            }

            val hasTwoPassGeometry = localSamples.size >= 3 && maxSpreadM >= 45.0 && crossTrackM >= 18.0

            if (!hasTwoPassGeometry) {
                // Single sighting or straight road pass-by:
                // When peak normalized signal is moderate/weak (`<= -70 dBm`) and displaced weaker observations exist
                // (`>= 45m` away, `<= best - 4 dB`), solve the 2D Bayesian polar half-annulus so a weak `USB_WIFI`
                // plug-in + drive-away shifts off the observer's van into the stronger half-annulus while symmetric
                // straight-line pass-bys stay centered abeam CPA.
                val annulusSolved = solvePolarAnnulus2d(best, list)
                val (anchorCandidateLat, anchorCandidateLon, annulusRadM) = if (annulusSolved != null) {
                    annulusSolved
                } else if (localSamples.size >= 2 && latest.signalDb <= best.signalDb - 4) {
                    Triple(best.lat, best.lon, convergedPeakRadiusM)
                } else {
                    var wSum = 0.0
                    var latWeighted = 0.0
                    var lonWeighted = 0.0
                    for (s in localSamples) {
                        val w = 10.0.pow(s.signalDb / 8.0).coerceIn(1e-12, 1e6)
                        wSum += w
                        latWeighted += s.lat * w
                        lonWeighted += s.lon * w
                    }
                    val clat = if (wSum > 0.0) latWeighted / wSum else best.lat
                    val clon = if (wSum > 0.0) lonWeighted / wSum else best.lon
                    Triple(clat, clon, convergedPeakRadiusM)
                }
                val prevCenterLat = cached?.result?.centerLat
                val prevCenterLon = cached?.result?.centerLon
                val prevRad = cached?.result?.uncertaintyRadiusM ?: annulusRadM
                val strongerPeak = cached == null || best.signalDb >= cached.peakSignalDb + 10 || annulusSolved != null
                val (anchorLat, anchorLon, settledRadiusM) = if (!strongerPeak && prevCenterLat != null && prevCenterLon != null) {
                    val shiftM = haversineMeters(prevCenterLat, prevCenterLon, anchorCandidateLat, anchorCandidateLon)
                    if (shiftM > 450.0) {
                        Triple(anchorCandidateLat, anchorCandidateLon, annulusRadM)
                    } else {
                        val widenedRad = if (shiftM > max(40.0, prevRad * 0.70)) {
                            max(annulusRadM, min(prevRad + 25, (shiftM * 0.8).roundToInt()))
                        } else {
                            min(prevRad, annulusRadM)
                        }
                        Triple(prevCenterLat, prevCenterLon, widenedRad)
                    }
                } else {
                    Triple(anchorCandidateLat, anchorCandidateLon, annulusRadM)
                }
                val distFromUserToAnchor = haversineMeters(curUserLat, curUserLon, anchorLat, anchorLon).roundToInt()
                val effDistM = if (obsIsFresh && localSamples.size == 1 && distFromUserToAnchor < 10) {
                    latest.estDistanceM
                } else {
                    distFromUserToAnchor
                }
                val baseSpatialConf = (38 + min(26, (maxSpreadM / 3.0).toInt())).coerceIn(38, 64)
                val res = TriangulationResult(
                    centerLat = anchorLat,
                    centerLon = anchorLon,
                    estimatedDistanceM = effDistM,
                    uncertaintyRadiusM = settledRadiusM,
                    spatialConfidence = baseSpatialConf,
                    isApproximatedPosition = localSamples.size >= 2 && (maxSpreadM >= 25.0 || settledRadiusM <= 35),
                    isPinpointed = false,
                    isClosing = isClosing,
                    sampleCount = list.size
                )
                val keptPeakDb = if (strongerPeak) {
                    max(cached?.peakSignalDb ?: best.signalDb, best.signalDb)
                } else {
                    cached?.peakSignalDb ?: best.signalDb
                }
                triangulationCache[uuid] = CachedTriangulation(list.size, curUserLat, curUserLon, signalDb, res, keptPeakDb)
                return res
            }

            // Genuine 2D local baseline (>= 45m spread AND >= 18m cross-track turn around a stationary target): solve 2D range-annulus intersection
            val refLat = best.lat
            val refLon = best.lon
            val mPerDegLat = 111_132.0
            val mPerDegLon = 111_320.0 * cos(Math.toRadians(refLat)).coerceAtLeast(0.1)

            val searchSpanM = maxOf(maxSpreadM * 1.5, peakEstDistM * 1.25).coerceIn(80.0, 1200.0)
            val steps = 11
            var bestX = 0.0
            var bestY = 0.0
            var bestScore = Double.MAX_VALUE

            val sampleXY = localSamples.map { s ->
                val x = (s.lon - refLon) * mPerDegLon
                val y = (s.lat - refLat) * mPerDegLat
                val w = 1.0 / max(s.estDistanceM.toDouble(), 25.0).pow(1.5)
                Triple(x to y, s.estDistanceM.toDouble(), w)
            }
            val totalWeight = sampleXY.sumOf { it.third }.coerceAtLeast(1e-9)
            val meanX = sampleXY.sumOf { it.first.first * it.third } / totalWeight
            val meanY = sampleXY.sumOf { it.first.second * it.third } / totalWeight

            for (ix in -steps..steps) {
                val cx = (ix.toDouble() / steps) * searchSpanM
                for (iy in -steps..steps) {
                    val cy = (iy.toDouble() / steps) * searchSpanM
                    var err = 0.0
                    for ((pt, r, w) in sampleXY) {
                        val d = sqrt((cx - pt.first).pow(2) + (cy - pt.second).pow(2))
                        val diff = d - r
                        err += w * diff * diff
                    }
                    // Symmetry-breaking regularizer toward weighted sample centroid so N-S road travel does not bias Westward
                    err += 0.015 * totalWeight * ((cx - meanX).pow(2) + (cy - meanY).pow(2))
                    if (err < bestScore) {
                        bestScore = err
                        bestX = cx
                        bestY = cy
                    }
                }
            }

            val approxLat = refLat + (bestY / mPerDegLat)
            val approxLon = refLon + (bestX / mPerDegLon)
            val rmsResidualM = sqrt(bestScore / totalWeight)
            val distFromUserM = haversineMeters(curUserLat, curUserLon, approxLat, approxLon).roundToInt()

            // Safe range bounds: prevent IllegalArgumentException when distFromUserM * 0.85 < 15.0
            val maxDilution = max(15.0, convergedPeakRadiusM * 0.85)
            val dilutionM = (convergedPeakRadiusM * 36.0 / maxSpreadM.coerceAtLeast(1.0)).coerceIn(15.0, maxDilution)
            val minReasonableRadius = max(18, (peakEstDistM * 0.32).roundToInt())
            val maxReasonableRadius = max(minReasonableRadius, convergedPeakRadiusM)
            val approxRadiusM = maxOf(rmsResidualM * 0.65, dilutionM, minReasonableRadius.toDouble())
                .roundToInt()
                .coerceIn(minReasonableRadius, maxReasonableRadius)

            // Only collapse to a pinpointed point if 2D cross-track spread is wide (>= 45m) AND uncertainty <= 25m
            val isPinpointed = crossTrackM >= 45.0 && approxRadiusM <= PINPOINT_POINT_RADIUS_M
            val spatialConf = (88 - (approxRadiusM * 30 / max(distFromUserM, 80))).coerceIn(55, 92)

            // Stationary centroid prior (30m current-investigation invariant):
            // Never bloom an already-settled uncertainty radius or drift its centroid unless >= 3 recent
            // strong observations (> peak - 3 dB) genuinely relocate (> max(50m, 1.2 * r_settled)).
            val prevSettled = cached?.result
            if (prevSettled != null && prevSettled.centerLat != null && prevSettled.centerLon != null && approxRadiusM > prevSettled.uncertaintyRadiusM) {
                val shiftThresholdM = max(50.0, prevSettled.uncertaintyRadiusM * 1.2)
                val recentTail = list.takeLast(3)
                val sustainedDeparture = recentTail.size >= 3 && recentTail.all { s ->
                    s.signalDb > cached.peakSignalDb - 3 &&
                        haversineMeters(s.lat, s.lon, prevSettled.centerLat, prevSettled.centerLon) > shiftThresholdM
                }
                if (!sustainedDeparture) {
                    val keptDistM = haversineMeters(curUserLat, curUserLon, prevSettled.centerLat, prevSettled.centerLon).roundToInt()
                    val stableRes = prevSettled.copy(
                        estimatedDistanceM = keptDistM,
                        isClosing = isClosing,
                        sampleCount = list.size
                    )
                    triangulationCache[uuid] = CachedTriangulation(list.size, curUserLat, curUserLon, signalDb, stableRes, max(cached.peakSignalDb, best.signalDb))
                    return stableRes
                }
            }

            val res = TriangulationResult(
                centerLat = approxLat,
                centerLon = approxLon,
                estimatedDistanceM = distFromUserM,
                uncertaintyRadiusM = approxRadiusM,
                spatialConfidence = spatialConf,
                isApproximatedPosition = true,
                isPinpointed = isPinpointed,
                isClosing = isClosing,
                sampleCount = list.size
            )
            triangulationCache[uuid] = CachedTriangulation(list.size, curUserLat, curUserLon, signalDb, res, best.signalDb)
            return res
        }
    }

    internal fun computeMaxCrossTrackMeters(
        samples: List<SpatialSample>,
        a: SpatialSample,
        b: SpatialSample
    ): Double {
        val mPerDegLat = 111_132.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(a.lat)).coerceAtLeast(0.1)
        val bx = (b.lon - a.lon) * mPerDegLon
        val by = (b.lat - a.lat) * mPerDegLat
        val len = sqrt(bx * bx + by * by)
        if (len < 1.0) return 0.0
        var maxPerp = 0.0
        for (s in samples) {
            val px = (s.lon - a.lon) * mPerDegLon
            val py = (s.lat - a.lat) * mPerDegLat
            val perp = abs(bx * py - by * px) / len
            if (perp > maxPerp) maxPerp = perp
        }
        return maxPerp
    }

    /** Default non-circling aircraft alert distance: 1.5 miles (2,414 m); circling remains 3.0 miles (4,828 m). */

    internal fun spatiallyCompatible(lat1: Double?, lon1: Double?, lat2: Double?, lon2: Double?, maxDistM: Double): Boolean {
        if (lat1 == null || lon1 == null || lat2 == null || lon2 == null) return true
        return haversineMeters(lat1, lon1, lat2, lon2) <= maxDistM
    }

    internal fun resolveRfCoords(
        rf: RadioLog.Entry,
        userLoc: android.location.Location?,
        nowMs: Long
    ): Pair<Double?, Double?> {
        val freshUserLoc = userLoc?.takeIf { abs(nowMs - rf.lastSeen) <= 5_000L }
        val rLat = rf.lastLat ?: rf.peakLat ?: freshUserLoc?.latitude
        val rLon = rf.lastLon ?: rf.peakLon ?: freshUserLoc?.longitude
        return rLat to rLon
    }

    internal fun deduplicateRemoteRfEchoes(
        evaluated: MutableMap<String, EvaluatedThreat>,
        keepUuid: String,
        freqHz: Long,
        refLat: Double?,
        refLon: Double?,
        refTsMs: Long
    ) {
        val rfPrefix = "rf:chan:$freqHz:"
        val dupKeys = evaluated.entries
            .filter { (otherUuid, other) ->
                otherUuid != keepUuid &&
                    !other.isAircraft &&
                    !other.isDrone &&
                    other.evidenceSources.isNotEmpty() &&
                    other.evidenceSources.all { it.facetKey.startsWith("rf:") } &&
                    other.evidenceSources.any { it.facetKey.startsWith(rfPrefix) } &&
                    abs(other.updatedAtMs - refTsMs) <= 10 * 60_000L &&
                    spatiallyCompatible(refLat, refLon, other.lat, other.lon, 450.0)
            }
            .map { it.key }
        for (dk in dupKeys) {
            val dup = evaluated.remove(dk) ?: continue
            val kept = evaluated[keepUuid] ?: continue
            val tighterRadius = if (dup.sightingCount >= 2 && dup.uncertaintyRadiusM < kept.uncertaintyRadiusM) {
                dup.uncertaintyRadiusM
            } else {
                kept.uncertaintyRadiusM
            }
            val updated = kept.copy(
                uncertaintyRadiusM = tighterRadius,
                sightingCount = max(kept.sightingCount, dup.sightingCount),
                isApproximatedPosition = kept.isApproximatedPosition || (dup.sightingCount >= 2 && dup.isApproximatedPosition)
            )
            evaluated[keepUuid] = updated
            if (localThreatCache.containsKey(keepUuid)) {
                localThreatCache[keepUuid] = updated
            }
        }
    }


    fun formatStalenessAge(ageMs: Long): String {
        val sec = max(0L, ageMs / 1000L)
        return when {
            sec < 10L -> "just now"
            sec < 60L -> "${sec}s ago"
            sec < 3600L -> "${sec / 60L}m ago"
            sec < 2L * 86_400L -> {
                val h = sec / 3600L
                val m = (sec % 3600L) / 60L
                if (m > 0) "${h}h ${m}m ago" else "${h}h ago"
            }
            else -> {
                val d = sec / 86_400L
                val h = (sec % 86_400L) / 3600L
                if (d < 7L && h > 0L) "${d}d ${h}h ago" else "${d}d ago"
            }
        }
    }

    fun formatStaleness(nowMs: Long, lastSeenMs: Long): String =
        formatStalenessAge(max(0L, nowMs - lastSeenMs))

    /**
     * Formats center-centroid distance + `(±accuracy)` in parentheses whenever a detection has
     * a known centroid (`lat != null && lon != null`), or exact distance for pinpointed targets,
     * falling back to bare `±accuracy` only when no GPS centroid exists.
     */
    fun formatAccuracyOrEdge(context: Context, threat: EvaluatedThreat): String {
        if (threat.isPinpointed) {
            return formatShortDistance(context, threat.estimatedDistanceM)
        }
        val radStr = formatAccuracyRadius(context, threat.uncertaintyRadiusM)
        return if (threat.lat != null && threat.lon != null) {
            "${formatShortDistance(context, threat.estimatedDistanceM)} ($radStr)"
        } else {
            radStr
        }
    }

    /**
     * Formats distance cleanly without bearing or internal math:
     *  - Imperial (default): "Distance: ~1.2 mi" or "Distance: ~650 ft"
     *  - Metric: "Distance: ~16.8 km" or "Distance: ~250 m"
     */
    fun formatUserDistance(context: Context, distM: Int): String {
        val imperial = KokohoSignatures.isImperialUnits(context)
        return formatDistanceValue(distM, imperial, withPrefix = true)
    }

    fun formatUserDistance(context: Context, nearestEdgeDistM: Number, uncertaintyRadiusM: Int): String {
        val edgeM = nearestEdgeDistM.toInt()
        val radStr = formatAccuracyRadius(context, uncertaintyRadiusM)
        return if (edgeM <= 0) {
            "Accuracy: $radStr"
        } else {
            "${formatUserDistance(context, edgeM)} ($radStr)"
        }
    }

    fun formatShortDistance(context: Context, distM: Int): String {
        val imperial = KokohoSignatures.isImperialUnits(context)
        return formatDistanceValue(distM, imperial, withPrefix = false, symbol = "~")
    }

    /** Formats accuracy radius using the ± symbol (e.g. "±0.6 mi" or "±500 ft"). */
    fun formatAccuracyRadius(context: Context, radiusM: Int): String {
        val imperial = KokohoSignatures.isImperialUnits(context)
        return formatDistanceValue(radiusM, imperial, withPrefix = false, symbol = "±")
    }

    fun formatDistanceValue(distM: Int, imperial: Boolean, withPrefix: Boolean, symbol: String = "~"): String {
        val prefix = if (withPrefix) "Distance: " else ""
        return if (imperial) {
            val miles = distM / 1609.344
            if (miles >= 0.25) {
                "${prefix}${symbol}${"%.1f".format(Locale.US, miles)} mi"
            } else {
                val feet = ((distM * 3.28084 / 50.0).roundToInt() * 50).coerceAtLeast(50)
                "${prefix}${symbol}$feet ft"
            }
        } else {
            if (distM >= 1000) {
                "${prefix}${symbol}${"%.1f".format(Locale.US, distM / 1000.0)} km"
            } else {
                val meters = ((distM / 10.0).roundToInt() * 10).coerceAtLeast(10)
                "${prefix}${symbol}$meters m"
            }
        }
    }

    internal fun estimateRfDistanceMeters(snrDb: Int, role: String): Int {
        val baseM = when (role.uppercase()) {
            "AIR_ASSET" -> 12000.0 * 10.0.pow(-(snrDb - 10) / 30.0)
            "MOBILE_INPUT" -> 1200.0 * 10.0.pow(-(snrDb - 10) / 22.0)
            else -> 1600.0 * 10.0.pow(-(snrDb - 10) / 22.0)
        }
        return baseM.roundToInt().coerceIn(35, 18_000)
    }

    internal fun estimateRssiDistanceMeters(rssiDbm: Int): Int = when {
        rssiDbm >= -54 -> 24
        rssiDbm >= -62 -> 42
        rssiDbm >= -70 -> 80
        rssiDbm >= -78 -> 145
        rssiDbm >= -84 -> 225
        rssiDbm >= -90 -> 310
        else -> 380
    }

    /** Honest 1 mW BLE path-loss estimate for bodycams and wearables, strictly capped at <= 60 m. */
    internal fun estimateBleRssiDistanceMeters(rssiDbm: Int): Int = when {
        rssiDbm >= -58 -> 12
        rssiDbm >= -68 -> 20
        rssiDbm >= -76 -> 32
        rssiDbm >= -84 -> 45
        rssiDbm >= -92 -> 54
        else -> 60
    }

    internal fun solvePolarAnnulus2d(
        best: SpatialSample,
        samples: List<SpatialSample>
    ): Triple<Double, Double, Int>? {
        val nearSigs = samples
            .filter { it.signalDb < 0 && haversineMeters(best.lat, best.lon, it.lat, it.lon) <= 35.0 }
            .map { it.signalDb }
            .sorted()
        val effSig = if (nearSigs.size >= 3) {
            val q50 = nearSigs[nearSigs.size / 2]
            if (best.signalDb >= q50 + 5) q50 else best.signalDb
        } else {
            best.signalDb
        }
        val baseR = estimateRssiDistanceMeters(effSig).toDouble().coerceIn(20.0, 2500.0)
        if (effSig >= 0 || effSig > -68 || baseR < 65.0) return null
        val mPerDegLat = 111_132.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(best.lat)).coerceAtLeast(0.1)
        val displaced = ArrayList<Triple<Double, Double, Double>>()
        for (s in samples) {
            if (s.signalDb >= 0) continue
            if (abs(s.timestampMs - best.timestampMs) > 30 * 60_000L) continue
            val dropDb = (effSig - s.signalDb).toDouble()
            if (dropDb < 4.0) continue
            val dx = (s.lon - best.lon) * mPerDegLon
            val dy = (s.lat - best.lat) * mPerDegLat
            val distM = kotlin.math.hypot(dx, dy)
            if (distM in 45.0..1500.0) {
                displaced += Triple(dx, dy, dropDb.coerceAtMost(30.0))
            }
        }
        if (displaced.isEmpty()) return null

        val radialFracs = doubleArrayOf(0.55, 0.75, 0.95, 1.15, 1.35)
        val azimuthSteps = 24
        val radialSigma = max(baseR * 0.32, 30.0)
        val gradSigmaDb = 3.5
        data class PolarPt(val gx: Double, val gy: Double, val logL: Double, val rf: Double)
        val gridPts = ArrayList<PolarPt>(radialFracs.size * azimuthSteps)
        var maxLogL = Double.NEGATIVE_INFINITY
        val normDiv = sqrt(displaced.size.toDouble()).coerceAtLeast(1.0)

        for (rf in radialFracs) {
            val r = baseR * rf
            val eRad = ((r - baseR) / radialSigma).pow(2)
            val d1 = max(r, 20.0)
            for (ia in 0 until azimuthSteps) {
                val theta = ia.toDouble() * (2.0 * Math.PI / azimuthSteps.toDouble())
                val gx = r * kotlin.math.sin(theta)
                val gy = r * cos(theta)
                var eGrad = 0.0
                for ((sx, sy, obsDropDb) in displaced) {
                    val di = max(kotlin.math.hypot(gx - sx, gy - sy), 20.0)
                    val predDropDb = 26.0 * kotlin.math.log10(di / d1)
                    val resid = (predDropDb - obsDropDb) / gradSigmaDb
                    eGrad += resid * resid
                }
                val logL = -0.5 * (eRad + eGrad / normDiv)
                if (logL > maxLogL) maxLogL = logL
                gridPts += PolarPt(gx, gy, logL, rf)
            }
        }
        var wSum = 0.0
        var meanX = 0.0
        var meanY = 0.0
        for (p in gridPts) {
            val w = p.rf * kotlin.math.exp(p.logL - maxLogL)
            wSum += w
            meanX += w * p.gx
            meanY += w * p.gy
        }
        if (wSum <= 1e-12) return null
        meanX /= wSum
        meanY /= wSum
        var varM2 = 0.0
        for (p in gridPts) {
            val w = (p.rf * kotlin.math.exp(p.logL - maxLogL)) / wSum
            varM2 += w * ((p.gx - meanX).pow(2) + (p.gy - meanY).pow(2))
        }
        val estLat = best.lat + meanY / mPerDegLat
        val estLon = best.lon + meanX / mPerDegLon
        val postSigma = sqrt(varM2).roundToInt().coerceIn(max((baseR * 0.60).roundToInt(), 55), max((baseR * 1.15).roundToInt(), 65))
        return Triple(estLat, estLon, postSigma)
    }

    internal fun isHeadingTowardUser(
        userLat: Double?,
        userLon: Double?,
        objLat: Double,
        objLon: Double,
        objBearingDeg: Double?,
        objVelocityMps: Double?
    ): Boolean {
        if ((objVelocityMps ?: 0.0) < 1.2) return false
        if (userLat == null || userLon == null || objBearingDeg == null) {
            return (objVelocityMps ?: 0.0) >= 2.0
        }
        val bearingObjToUser = bearingDeg(objLat, objLon, userLat, userLon)
        val diff = angularDiffDeg(objBearingDeg, bearingObjToUser)
        return diff <= 45.0
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2.0)
        return 2.0 * r * atan2(sqrt(a), sqrt(1.0 - a))
    }

    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    internal fun angularDiffDeg(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return if (d > 180.0) 360.0 - d else d
    }
}
