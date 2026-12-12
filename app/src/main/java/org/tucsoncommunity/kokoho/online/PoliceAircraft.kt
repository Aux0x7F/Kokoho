package org.tucsoncommunity.kokoho.online

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.Hit
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import kotlin.math.abs

/**
 * Police and government aircraft overhead, from community ADS-B networks (adsb.fi,
 * adsb.lol: no key, and unlike the commercial flight trackers they don't hide
 * law-enforcement flights). An aircraft counts when its ICAO address is in the bundled
 * registry of law-enforcement airframes (FAA + Transport Canada), when the feed names a
 * police owner, or when an unlisted aircraft keeps circling low over the same spot.
 */
object PoliceAircraft {

    /** One aircraft from the feed. Altitude in feet, speed in knots, track in degrees. */
    data class Plane(
        val hex: String,
        val callsign: String?,
        val registration: String?,
        val type: String?,
        val owner: String?,
        val lat: Double,
        val lon: Double,
        val altitudeFt: Int?,
        val speedKt: Double?,
        val trackDeg: Double?,
        val military: Boolean,
        val onGround: Boolean = false,
        val category: String? = null,
        val nonIcaoTisb: Boolean = false
    )

    data class Entry(val registration: String, val owner: String, val model: String)

    /** Matches police / federal law-enforcement owner names (also in the feed's owner field). */
    private val LE_OWNER = Regex(
        "POLICE|SHERIFF|HIGHWAY PATROL|STATE PATROL|TROOPER|PUBLIC SAFETY|CONSTABLE|MARSHALS?\\b|" +
            "CUSTOMS|BORDER (PROTECTION|SERVICES)|HOMELAND SECURITY|FEDERAL BUREAU OF INVESTIGATION|" +
            "DRUG ENFORCEMENT|LAW ENFORCEMENT|GENDARMERIE",
        RegexOption.IGNORE_CASE
    )

    /** Government owners (agencies, states, counties, cities, the Crown): not proof of police, but a public-service flight. */
    private val GOV_OWNER = Regex(
        "GOVERNMENT|DEPARTMENT OF|DEPT OF|MINISTRY|STATE OF|COMMONWEALTH OF|PROVINCE OF|COUNTY OF|CITY OF|" +
            "HIS MAJESTY|HER MAJESTY|COAST GUARD",
        RegexOption.IGNORE_CASE
    )

    private val GLIDER_OR_TRAINER_REGEX = Regex(
        "(MOTOR)?GLIDER|\\b(GLID|SAILPLANE|ASK-?21|DG-?1000|TG-?1[0-9]|G-?10[23]|L-?13|L-?23|BLANIK|SGS ?2-33|GROB ?103|CIRRUS ?STD|PA-?38|PA38|TOMAHAWK|PA-?44|PA44|SEMINOLE|PA-?24|PA24|COMANCHE|P28[A-Z]|PA-?28|PA28|CHEROKEE|ARCHER|WARRIOR|DAKOTA|C140|C150|C152|C170|C172|C177|CARDINAL|CESSNA 15[02]|CESSNA 17[027]|SKYHAWK|CUTLASS|DA20|DA40|SR20|AA-?5|CHEETAH|TIGER|M20[A-Z]?|MOONEY|RV-[0-9]{1,2})\\b",
        RegexOption.IGNORE_CASE
    )

    private data class AirfieldPattern(val code: String, val lat: Double, val lon: Double, val fieldElevFt: Int)

    private val REGIONAL_AIRFIELDS = listOf(
        AirfieldPattern("KTUS", 32.1161, -110.9410, 2643),
        AirfieldPattern("KRYN", 32.1422, -111.1746, 2419),
        AirfieldPattern("KAVQ", 32.4095, -111.2184, 2031),
        AirfieldPattern("KDMA", 32.1665, -110.8830, 2704),
        AirfieldPattern("E77", 32.6366, -110.6409, 3275),
        AirfieldPattern("KOLS", 31.4177, -110.8479, 3955),
        AirfieldPattern("KFHU", 31.5885, -110.3444, 4719),
        AirfieldPattern("57AZ", 32.4339, -111.0061, 2940),
        AirfieldPattern("E95", 31.9993, -110.3582, 3829)
    )

    fun isAirportTrafficPattern(
        centerLat: Double,
        centerLon: Double,
        altitudeFt: Int?,
        isExplicitLeOrGov: Boolean = false
    ): Boolean {
        if (isExplicitLeOrGov) return false
        org.tucsoncommunity.kokoho.posture.KokohoReferenceTables
            .findMatchingAirfieldPattern(centerLat, centerLon, altitudeFt, isExplicitLeOrGov = false)
            ?.let { return true }
        for (af in REGIONAL_AIRFIELDS) {
            val d = DeviceRegistry.metersBetween(centerLat, centerLon, af.lat, af.lon)
            if (d <= 3_800.0 && (altitudeFt == null || altitudeFt <= af.fieldElevFt + 2_200)) {
                return true
            }
        }
        return false
    }

    private val MILITARY_NON_LE_AIRFRAME_REGEX = Regex(
        "\\b(UH-?72|LUH-?72|LAKOTA|UH-?60|MH-?60|HH-?60|S-?70|BLACK ?HAWK|CH-?47|AH-?64|EC-?145|BK-?117|T-?38|T-?6|KC-?135|KC-?46|C-?130|C-?20|C-?12|C-?17|C-?5|E-?3|B-?52|V-?22|A-?10|F-?35|F-?16|USAF|AIR FORCE|ARMY|NAVY|MARINES|NATIONAL GUARD)\\b",
        RegexOption.IGNORE_CASE
    )

    fun evaluateFlightPhase(
        p: Plane,
        wasRecentlyAirborne: Boolean = false,
        isOrbiting: Boolean = false,
        isCombGrid: Boolean = false
    ): org.tucsoncommunity.kokoho.posture.FlightPhaseAssessment {
        val ref = org.tucsoncommunity.kokoho.posture.KokohoReferenceTables.lookupAircraft(p.hex)
        val icaoType = ref?.icaoType?.takeIf { it.isNotBlank() }
            ?: p.type?.trim()?.takeIf { it.length in 2..5 && it.none { c -> c.isWhitespace() } }
        val airframeDesc = listOfNotNull(
            p.type?.takeIf { it.isNotBlank() },
            ref?.model?.takeIf { it.isNotBlank() }
        ).joinToString(" ").ifBlank { null }
        val altIsGround = p.onGround || (p.altitudeFt != null && p.altitudeFt <= 0)
        val altMslFt = if (altIsGround) 0.0 else p.altitudeFt?.toDouble()
        return org.tucsoncommunity.kokoho.posture.KokohoGraphBridge.evaluateFlightPhase(
            org.tucsoncommunity.kokoho.posture.FlightPhaseInput(
                lat = p.lat,
                lon = p.lon,
                altMslFt = altMslFt,
                altBaroIsGround = altIsGround,
                gsKt = p.speedKt,
                icaoType = icaoType,
                airframeDesc = airframeDesc,
                emitterCategory = p.category,
                wasRecentlyAirborne = wasRecentlyAirborne,
                isOrbiting = isOrbiting,
                isCombGrid = isCombGrid
            )
        )
    }

    fun isGroundedOrParked(p: Plane, wasRecentlyAirborne: Boolean = false): Boolean {
        if (p.onGround) return true
        // Unlocated Mode-S frames lack coordinates for apron/elevation checks.
        if (!p.lat.isFinite() || !p.lon.isFinite()) {
            val alt = p.altitudeFt
            return alt != null && alt <= 100
        }
        return evaluateFlightPhase(p, wasRecentlyAirborne = wasRecentlyAirborne).shouldDiscardGrounded
    }

    fun isGliderOrExcludedTrainer(p: Plane): Boolean {
        val policyDecision = org.tucsoncommunity.kokoho.posture.KokohoAviationRules.evaluate(
            hex = p.hex,
            registration = p.registration,
            callsign = p.callsign,
            owner = p.owner,
            type = p.type
        )
        if (policyDecision != null) {
            if (policyDecision.isBenign) return true
            return false
        }
        if (p.category.equals("B1", ignoreCase = true)) return true
        val combined = listOfNotNull(p.type, p.callsign, p.owner, p.registration).joinToString(" ")
        if (GLIDER_OR_TRAINER_REGEX.containsMatchIn(combined)) return true
        val isExplicitLeOrDhs = LE_OWNER.containsMatchIn(combined)
        if (!isExplicitLeOrDhs && p.nonIcaoTisb) return true
        val ref = org.tucsoncommunity.kokoho.posture.KokohoReferenceTables.lookupAircraft(p.hex)
        if (!isExplicitLeOrDhs && ref != null && (ref.disposition == "TRN" || ref.disposition == "MED" || ref.disposition == "MIL" || ref.airframeKind == 'G')) {
            return true
        }
        // Exclude anonymous FAA TIS-B primary-radar pseudo-addresses (`200000..27FFFF` without registration/owner/catalog entry)
        if (!isExplicitLeOrDhs && ref == null && combined.isBlank()) {
            val hexInt = p.hex.trim().removePrefix("~").toIntOrNull(16)
            if (hexInt != null && hexInt in 0x200000..0x27FFFF) return true
        }
        // Exclude pure US military / National Guard airframes (e.g. AE* ICAO hex, Blackhawk/Lakota) unless explicitly LE/DHS.
        if (!isExplicitLeOrDhs && (p.hex.startsWith("ae", ignoreCase = true) || MILITARY_NON_LE_AIRFRAME_REGEX.containsMatchIn(combined))) {
            return true
        }
        return false
    }

    /** Enriches a raw ADS-B plane (especially offline RTL-SDR 1090 MHz packets) from `KokohoReferenceTables`. */
    fun enrichPlane(p: Plane): Plane {
        val ref = org.tucsoncommunity.kokoho.posture.KokohoReferenceTables.lookupAircraft(p.hex) ?: return p
        val reg = p.registration?.takeIf { it.isNotBlank() } ?: ref.registration.takeIf { it.isNotBlank() }
        val tp = p.type?.takeIf { it.isNotBlank() } ?: ref.icaoType.takeIf { it.isNotBlank() }
        val own = p.owner?.takeIf { it.isNotBlank() } ?: ref.owner.takeIf { it.isNotBlank() }
        return if (reg === p.registration && tp === p.type && own === p.owner) {
            p
        } else {
            p.copy(registration = reg, type = tp, owner = own)
        }
    }

    /** The label of an unlisted aircraft circling overhead ([classify]). */
    const val CIRCLING = "Aircraft circling overhead"

    @Volatile private var registry: Map<String, Entry>? = null

    fun load(context: Context): Map<String, Entry> {
        org.tucsoncommunity.kokoho.posture.KokohoReferenceTables.ensureLoaded(context)
        return registry ?: synchronized(this) {
            registry ?: parseRegistry(
                context.assets.open("aircraft/law_enforcement.tsv").bufferedReader().use { it.readText() }
            ).also { registry = it }
        }
    }

    internal fun parseRegistry(text: String): Map<String, Entry> = text.lineSequence()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .mapNotNull { line ->
            val f = line.split('\t')
            if (f.size < 3) null else f[0].lowercase() to Entry(f[1], f[2], f.getOrElse(3) { "" })
        }
        .toMap()

    /** Aircraft from an adsb.fi ("aircraft") or adsb.lol ("ac") response. */
    internal fun parseFeed(json: String): List<Plane> {
        val root = JsonParser.parseString(json).asJsonObject
        val list = (root.getAsJsonArray("aircraft") ?: root.getAsJsonArray("ac")) ?: return emptyList()
        return list.mapNotNull { e ->
            val o = e.asJsonObject
            val lat = o.num("lat") ?: return@mapNotNull null
            val lon = o.num("lon") ?: return@mapNotNull null
            val rawHex = o.str("hex")?.lowercase() ?: return@mapNotNull null
            val nonIcao = rawHex.startsWith("~") || o.str("type")?.startsWith("tisb", ignoreCase = true) == true
            val hex = rawHex.removePrefix("~")
            val baroStr = o.str("alt_baro")
            val onGround = baroStr.equals("ground", ignoreCase = true)
            val altFt = if (onGround) 0 else (o.num("alt_baro")?.toInt() ?: o.num("alt_geom")?.toInt())
            Plane(
                hex = hex,
                callsign = o.str("flight")?.trim()?.ifEmpty { null },
                registration = o.str("r"),
                type = o.str("desc") ?: o.str("t"),
                owner = o.str("ownOp"),
                lat = lat, lon = lon,
                // alt_baro is "ground" for aircraft on the ground (never overwrite 0 with alt_geom).
                altitudeFt = altFt,
                speedKt = o.num("gs"),
                trackDeg = o.num("track"),
                military = ((o.num("dbFlags")?.toInt() ?: 0) and 1) != 0,
                onGround = onGround,
                category = o.str("category"),
                nonIcaoTisb = nonIcao
            )
        }
    }

    private fun JsonObject.str(k: String): String? =
        get(k)?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.ifEmpty { null }

    private fun JsonObject.num(k: String): Double? =
        get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble

    /**
     * What an aircraft is, or null when it's ordinary traffic. [circling] comes from
     * [LoiterTracker]; [distanceM] is the ground distance from you.
     */
    fun classify(p: Plane, registry: Map<String, Entry>, circling: Boolean, distanceM: Double?, via: String = VIA_ONLINE, alertM: Double = ALERT_M): Hit? {
        if (isGliderOrExcludedTrainer(p)) return null
        val where = describe(p, distanceM)
        // One 40 km away is listed, but it isn't overhead.
        val over = if (distanceM != null && distanceM <= alertM) " overhead" else ""
        registry[p.hex]?.let { e ->
            return Hit(Category.AIRCRAFT, "Police aircraft$over: ${titleCase(e.owner)}", if (circling) 90 else 85,
                "${e.registration} (${e.model.ifBlank { p.type ?: "aircraft" }}), registered to ${titleCase(e.owner)}. $where" +
                    if (circling) " It is circling." else "",
                "FAA / Transport Canada aircraft registry; $via")
        }
        p.owner?.takeIf { LE_OWNER.containsMatchIn(it) }?.let { owner ->
            return Hit(Category.AIRCRAFT, "Police aircraft$over: ${titleCase(owner)}", if (circling) 85 else 80,
                "${p.registration ?: p.hex.uppercase()} (${p.type ?: "aircraft"}), operated by ${titleCase(owner)}. $where" +
                    if (circling) " It is circling." else "",
                "ADS-B owner / operator (adsb.fi)")
        }
        p.owner?.takeIf { GOV_OWNER.containsMatchIn(it) }?.let { owner ->
            return Hit(Category.AIRCRAFT, "Government aircraft$over: ${titleCase(owner)}", if (circling) 85 else 80,
                "${p.registration ?: p.hex.uppercase()} (${p.type ?: "aircraft"}), operated by ${titleCase(owner)}. $where" +
                    (if (circling) " It is circling." else "") + " A government owner isn't always police - verify.",
                "ADS-B owner / operator (adsb.fi)")
        }
        if (circling) {
            val low = (p.altitudeFt ?: 0) in 1..3_000
            return Hit(Category.AIRCRAFT, CIRCLING, if (low) 55 else 45,
                "${p.registration ?: p.callsign ?: p.hex.uppercase()} (${p.type ?: "aircraft"}) keeps circling over the same area. $where " +
                    "Police and surveillance flights orbit like this, but so do news, training and survey flights - verify.",
                "$via track (loiter detection)")
        }
        if (p.military) {
            return Hit(Category.AIRCRAFT, "Military / government aircraft nearby", 40,
                "${p.registration ?: p.callsign ?: p.hex.uppercase()} (${p.type ?: "aircraft"}). $where",
                "ADS-B database flag (military)")
        }
        return null
    }

    /**
     * A law-enforcement aircraft the RTL-SDR heard (its transponder answering radar, or ADS-B
     * without a position): in radio range - tens of km - but where exactly isn't known.
     */
    fun heardNearby(hex: String, registry: Map<String, Entry>): Hit? = registry[hex]?.let { e ->
        Hit(Category.AIRCRAFT, "Police aircraft in radio range: ${titleCase(e.owner)}", 60,
            "${e.registration} (${e.model.ifBlank { "aircraft" }}), registered to ${titleCase(e.owner)}. Its transponder was " +
                "heard by your RTL-SDR, so it is within radio range (usually under 100 km), but it sent no position.",
            "FAA / Transport Canada aircraft registry; $VIA_LOCAL")
    }

    /** The default alert distance (ground distance, Settings): closer, a strong match alerts; farther, or weaker, it's only logged and listed. */
    const val ALERT_M = 5_000.0

    /**
     * Whether a hit alerts (sound, voice, notification): a strong match (police, government) within [alertM], or with
     * [circlingOn] (Settings) any aircraft circling within it; otherwise it's only logged.
     */
    fun alerts(hit: Hit, distanceM: Double?, circlingOn: Boolean = false, alertM: Double = ALERT_M): Boolean =
        distanceM != null && distanceM <= alertM &&
            (hit.confidence >= org.tucsoncommunity.kokoho.detect.Tier.STRONG.min || (circlingOn && hit.label == CIRCLING))

    const val VIA_ONLINE = "ADS-B (adsb.fi / adsb.lol)"
    const val VIA_LOCAL = "ADS-B heard by your RTL-SDR"

    private fun describe(p: Plane, distanceM: Double?): String =
        listOfNotNull(
            distanceM?.let { "About ${org.tucsoncommunity.kokoho.util.Units.distance(it)} from you" },
            p.altitudeFt?.let { if (it <= 0) "on the ground" else "at ${it} ft" },
            p.speedKt?.let { "${it.toInt()} kt" }
        ).joinToString(", ") + "."

    internal fun titleCase(s: String): String = s.lowercase().split(' ').joinToString(" ") { w ->
        if (w.length <= 3 && w in setOf("us", "fbi", "dea", "cbp", "dps", "rcmp", "opp")) w.uppercase()
        else w.replaceFirstChar { it.uppercase() }
    }

    enum class OrbitPattern {
        NONE,
        SUSTAINED_ORBIT,
        TENTATIVE_LOITER,
        FLIGHT_TRAINING,
        GRID_SURVEY
    }

    data class OrbitEvaluation(
        val pattern: OrbitPattern = OrbitPattern.NONE,
        val orbitScore: Double = 0.0,
        val recentSustainedOrbitScore: Double = 0.0,
        val signedTurnDeg: Double = 0.0,
        val absTurnDeg: Double = 0.0,
        val turnConsistency: Double = 0.0,
        val orbitCenterLat: Double? = null,
        val orbitCenterLon: Double? = null,
        val radialCv: Double = 1.0,
        val terminalHeadingDeg: Double? = null,
        val orbitRadiusM: Double? = null
    ) {
        val isSustainedCircling: Boolean
            get() = pattern == OrbitPattern.SUSTAINED_ORBIT
    }

    data class CpaProjection(
        val currentDistM: Double,
        val minOrbitOrPointDistM: Double,
        val cpaDistM: Double,
        val timeToCpaSec: Double,
        val closingSpeedMps: Double,
        val inObserverZone: Boolean,
        val closingIntoObserverZone: Boolean
    )

    data class FlightSuspicionAssessment(
        val totalScore: Double,
        val wIdentity: Double,
        val wOrbit: Double,
        val wTrajectory: Double,
        val wRfSide: Double,
        val wFeedback: Double,
        val bCaution: Double,
        val orbit: OrbitEvaluation,
        val cpa: CpaProjection?,
        val cautionLevel: org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel,
        val observerRadiusM: Double,
        val qualifiesForVisibility: Boolean,
        val qualifiesForAlert: Boolean
    )

    private const val SUSTAINED_ORBIT_DECAY_TAU_MS = 20 * 60_000.0

    fun evaluatePolylineOrbitKinematics(
        points: List<Pair<Double, Double>>,
        explicitLeOrGov: Boolean = false,
        altitudeFt: Int? = null,
        isHelicopter: Boolean = false
    ): OrbitEvaluation {
        val clean = ArrayList<Pair<Double, Double>>(points.size)
        for (pt in points) {
            if (!pt.first.isFinite() || !pt.second.isFinite() || (abs(pt.first) < 1e-5 && abs(pt.second) < 1e-5)) continue
            val prev = clean.lastOrNull()
            if (prev == null || DeviceRegistry.metersBetween(prev.first, prev.second, pt.first, pt.second) >= 25.0) {
                clean += pt
            }
        }
        if (clean.size < 5) {
            val termHdg = if (clean.size >= 2) {
                val a = clean[clean.size - 2]
                val b = clean.last()
                sphericalBearingDeg(a.first, a.second, b.first, b.second)
            } else null
            return OrbitEvaluation(terminalHeadingDeg = termHdg)
        }

        fun analyzeSlice(slice: List<Pair<Double, Double>>): OrbitEvaluation {
            if (slice.size < 5) return OrbitEvaluation()
            val cLat = slice.sumOf { it.first } / slice.size
            val cLon = slice.sumOf { it.second } / slice.size
            if (isAirportTrafficPattern(cLat, cLon, altitudeFt, explicitLeOrGov)) {
                return OrbitEvaluation(pattern = OrbitPattern.FLIGHT_TRAINING, orbitCenterLat = cLat, orbitCenterLon = cLon)
            }
            val segBearings = DoubleArray(slice.size - 1)
            val segLengths = DoubleArray(slice.size - 1)
            for (i in 0 until slice.size - 1) {
                val a = slice[i]
                val b = slice[i + 1]
                segBearings[i] = sphericalBearingDeg(a.first, a.second, b.first, b.second)
                segLengths[i] = DeviceRegistry.metersBetween(a.first, a.second, b.first, b.second)
            }
            var signedTurn = 0.0
            var absTurn = 0.0
            var straightLegCount = 0
            var curStraightM = segLengths[0]
            val turnaroundSigns = ArrayList<Int>()
            var curTurnAccum = 0.0
            for (i in 1 until segBearings.size) {
                val dTheta = normalizeSignedAngleDeg(segBearings[i] - segBearings[i - 1])
                signedTurn += dTheta
                absTurn += abs(dTheta)
                if (abs(dTheta) <= 14.0) {
                    if (abs(curTurnAccum) in 125.0..235.0) {
                        turnaroundSigns += if (curTurnAccum > 0) 1 else -1
                    }
                    curTurnAccum = 0.0
                    curStraightM += segLengths[i]
                } else {
                    if (curStraightM >= 1_100.0) straightLegCount++
                    curStraightM = 0.0
                    curTurnAccum += dTheta
                }
            }
            if (curStraightM >= 1_100.0) straightLegCount++
            if (abs(curTurnAccum) in 125.0..235.0) {
                turnaroundSigns += if (curTurnAccum > 0) 1 else -1
            }

            val consistency = if (absTurn > 1e-3) (abs(signedTurn) / absTurn).coerceIn(0.0, 1.0) else 0.0
            val radii = slice.map { DeviceRegistry.metersBetween(cLat, cLon, it.first, it.second) }
            val meanR = radii.average()
            val maxR = radii.maxOrNull() ?: 0.0
            val varianceR = radii.sumOf { (it - meanR) * (it - meanR) } / radii.size
            val radialCv = if (meanR > 1.0) kotlin.math.sqrt(varianceR) / meanR else 1.0

            var around = 0.0
            for (i in 1 until slice.size) {
                val bPrev = Math.toDegrees(kotlin.math.atan2((slice[i - 1].second - cLon) * kotlin.math.cos(Math.toRadians(cLat)), slice[i - 1].first - cLat))
                val bCur = Math.toDegrees(kotlin.math.atan2((slice[i].second - cLon) * kotlin.math.cos(Math.toRadians(cLat)), slice[i].first - cLat))
                var w = bCur - bPrev
                if (w > 180.0) w -= 360.0
                if (w < -180.0) w += 360.0
                around += w
            }
            val termHdg = segBearings.lastOrNull()

            // 1. Sustained monolithic surveillance orbit
            if (abs(signedTurn) >= 300.0 &&
                consistency >= 0.82 &&
                abs(around) >= 270.0 &&
                signedTurn * around > 0.0 &&
                meanR in 150.0..4_200.0 &&
                maxR <= 4_800.0 &&
                radialCv <= 0.34
            ) {
                val turnFactor = ((abs(signedTurn) - 300.0) / 240.0).coerceIn(0.0, 1.0)
                val tightFactor = (1.0 - (radialCv / 0.34) * 0.25).coerceIn(0.75, 1.0)
                val score = (0.68 + 0.32 * turnFactor) * tightFactor
                return OrbitEvaluation(
                    pattern = OrbitPattern.SUSTAINED_ORBIT,
                    orbitScore = score.coerceIn(0.65, 1.0),
                    recentSustainedOrbitScore = score.coerceIn(0.65, 1.0),
                    signedTurnDeg = signedTurn,
                    absTurnDeg = absTurn,
                    turnConsistency = consistency,
                    orbitCenterLat = cLat,
                    orbitCenterLon = cLon,
                    radialCv = radialCv,
                    terminalHeadingDeg = termHdg,
                    orbitRadiusM = meanR.takeIf { it.isFinite() && it > 0.0 }
                )
            }

            // 2. Lawnmower / grid aerial survey: parallel long straight legs with alternating U-turns.
            //    Never classify helicopters or tight local orbits as GRID_SURVEY.
            val hasAlternatingTurnarounds = turnaroundSigns.size >= 2 &&
                (1 until turnaroundSigns.size).any { turnaroundSigns[it] != turnaroundSigns[it - 1] }
            if (!isHelicopter &&
                maxR >= 1_100.0 &&
                consistency <= 0.55 &&
                ((straightLegCount >= 2 && hasAlternatingTurnarounds) ||
                    (straightLegCount >= 3 && absTurn >= 280.0 && consistency <= 0.42))
            ) {
                return OrbitEvaluation(
                    pattern = OrbitPattern.GRID_SURVEY,
                    orbitScore = 0.0,
                    recentSustainedOrbitScore = 0.0,
                    signedTurnDeg = signedTurn,
                    absTurnDeg = absTurn,
                    turnConsistency = consistency,
                    orbitCenterLat = cLat,
                    orbitCenterLon = cLon,
                    radialCv = radialCv,
                    terminalHeadingDeg = termHdg
                )
            }

            // 3. Sporadic flight training / mixed S-turns
            if (absTurn >= 280.0 && consistency < 0.58) {
                return OrbitEvaluation(
                    pattern = OrbitPattern.FLIGHT_TRAINING,
                    orbitScore = 0.0,
                    recentSustainedOrbitScore = 0.0,
                    signedTurnDeg = signedTurn,
                    absTurnDeg = absTurn,
                    turnConsistency = consistency,
                    orbitCenterLat = cLat,
                    orbitCenterLon = cLon,
                    radialCv = radialCv,
                    terminalHeadingDeg = termHdg
                )
            }

            // 4. Partial / tentative loiter arc (only surfaces in Paranoid)
            if (abs(signedTurn) >= 210.0 && consistency >= 0.75 && meanR in 140.0..4_500.0 && radialCv <= 0.45) {
                return OrbitEvaluation(
                    pattern = OrbitPattern.TENTATIVE_LOITER,
                    orbitScore = 0.35,
                    recentSustainedOrbitScore = 0.0,
                    signedTurnDeg = signedTurn,
                    absTurnDeg = absTurn,
                    turnConsistency = consistency,
                    orbitCenterLat = cLat,
                    orbitCenterLon = cLon,
                    radialCv = radialCv,
                    terminalHeadingDeg = termHdg,
                    orbitRadiusM = meanR.takeIf { it.isFinite() && it > 0.0 }
                )
            }

            return OrbitEvaluation(
                pattern = OrbitPattern.NONE,
                signedTurnDeg = signedTurn,
                absTurnDeg = absTurn,
                turnConsistency = consistency,
                orbitCenterLat = cLat,
                orbitCenterLon = cLon,
                radialCv = radialCv,
                terminalHeadingDeg = termHdg
            )
        }

        val fullEval = analyzeSlice(clean)
        if (fullEval.pattern == OrbitPattern.SUSTAINED_ORBIT || fullEval.pattern == OrbitPattern.GRID_SURVEY) {
            return fullEval
        }

        // Check whether an earlier contiguous sub-window completed a sustained orbit before rolling out onto a heading
        var bestPriorOrbit: OrbitEvaluation? = null
        val n = clean.size
        if (n >= 7) {
            val winSizes = listOf(8, 10, 12, 16, 20).filter { it < n }
            for (w in winSizes) {
                val step = maxOf(1, w / 4)
                var start = 0
                while (start + w <= n - 1) {
                    val sub = analyzeSlice(clean.subList(start, start + w))
                    if (sub.pattern == OrbitPattern.SUSTAINED_ORBIT &&
                        (bestPriorOrbit == null || sub.orbitScore > bestPriorOrbit!!.orbitScore)
                    ) {
                        bestPriorOrbit = sub
                    }
                    start += step
                }
            }
        }
        if (bestPriorOrbit != null) {
            val tailA = clean[clean.size - 2]
            val tailB = clean.last()
            val rolloutHdg = sphericalBearingDeg(tailA.first, tailA.second, tailB.first, tailB.second)
            return OrbitEvaluation(
                pattern = OrbitPattern.NONE,
                orbitScore = 0.0,
                recentSustainedOrbitScore = bestPriorOrbit.orbitScore,
                signedTurnDeg = fullEval.signedTurnDeg,
                absTurnDeg = fullEval.absTurnDeg,
                turnConsistency = bestPriorOrbit.turnConsistency,
                orbitCenterLat = bestPriorOrbit.orbitCenterLat,
                orbitCenterLon = bestPriorOrbit.orbitCenterLon,
                radialCv = bestPriorOrbit.radialCv,
                terminalHeadingDeg = rolloutHdg,
                orbitRadiusM = bestPriorOrbit.orbitRadiusM
            )
        }
        return fullEval
    }

    fun computeObserverCpa(
        observerLat: Double,
        observerLon: Double,
        aircraftLat: Double,
        aircraftLon: Double,
        speedMps: Double?,
        trackDeg: Double?,
        observerRadiusM: Double,
        orbitCenterLat: Double? = null,
        orbitCenterLon: Double? = null,
        horizonSec: Double = 600.0
    ): CpaProjection {
        val mPerDegLat = 111_132.0
        val mPerDegLon = 111_320.0 * kotlin.math.cos(Math.toRadians(observerLat)).coerceAtLeast(0.1)
        val x0 = (aircraftLon - observerLon) * mPerDegLon
        val y0 = (aircraftLat - observerLat) * mPerDegLat
        val d0 = kotlin.math.hypot(x0, y0)
        val orbitDist = if (orbitCenterLat != null && orbitCenterLon != null) {
            DeviceRegistry.metersBetween(observerLat, observerLon, orbitCenterLat, orbitCenterLon)
        } else {
            Double.POSITIVE_INFINITY
        }
        val minRefDist = minOf(d0, orbitDist)
        val inZone = minRefDist <= observerRadiusM

        val v = speedMps?.takeIf { it.isFinite() && it >= 5.0 }
        val hdg = trackDeg?.takeIf { it.isFinite() }
        if (v == null || hdg == null) {
            return CpaProjection(
                currentDistM = d0,
                minOrbitOrPointDistM = minRefDist,
                cpaDistM = minRefDist,
                timeToCpaSec = 0.0,
                closingSpeedMps = 0.0,
                inObserverZone = inZone,
                closingIntoObserverZone = inZone
            )
        }
        val rad = Math.toRadians(hdg)
        val vx = v * kotlin.math.sin(rad)
        val vy = v * kotlin.math.cos(rad)
        val v2 = vx * vx + vy * vy
        val dot = x0 * vx + y0 * vy
        val closingSpeed = if (d0 > 1.0) (-dot / d0) else 0.0
        val tRaw = if (v2 > 1e-6) (-dot / v2) else 0.0
        val tCpa = tRaw.coerceIn(0.0, horizonSec)
        val xCpa = x0 + vx * tCpa
        val yCpa = y0 + vy * tCpa
        val dCpa = kotlin.math.hypot(xCpa, yCpa)
        val closingIntoZone = inZone || (tRaw > 0.0 && tCpa <= horizonSec && closingSpeed >= 5.0 && dCpa <= observerRadiusM)
        return CpaProjection(
            currentDistM = d0,
            minOrbitOrPointDistM = minRefDist,
            cpaDistM = minOf(minRefDist, dCpa),
            timeToCpaSec = tCpa,
            closingSpeedMps = closingSpeed,
            inObserverZone = inZone,
            closingIntoObserverZone = closingIntoZone
        )
    }

    /**
     * Evaluates the continuous additive Flight Suspicion Surface:
     * `S = w_identity + w_orbit + w_trajectory + w_rf_side + w_feedback + b_caution`
     * and determines both Map/Monitor visibility and alert qualification under [cautionLevel]
     * relative to the single user-configured observer radius [observerRadiusM] (default 1.5 mi).
     */
    fun evaluateFlightSuspicion(
        owner: String?,
        registration: String?,
        callsign: String?,
        type: String?,
        hex: String?,
        label: String?,
        agency: org.tucsoncommunity.kokoho.posture.KokohoAgency?,
        orbit: OrbitEvaluation,
        observerLat: Double?,
        observerLon: Double?,
        aircraftLat: Double?,
        aircraftLon: Double?,
        speedMps: Double?,
        trackDeg: Double?,
        observerRadiusM: Double,
        cautionLevel: org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel,
        rfSideWeight: Double = 0.0,
        feedbackWeight: Double = 0.0,
        feedbackMuted: Boolean = false,
        polylineMinDistM: Double? = null
    ): FlightSuspicionAssessment {
        val policyDecision = org.tucsoncommunity.kokoho.posture.KokohoAviationRules.evaluate(
            hex = hex,
            registration = registration,
            callsign = callsign,
            owner = owner,
            type = type,
            label = label,
            lat = aircraftLat,
            lon = aircraftLon
        )
        if (policyDecision?.isBenign == true) {
            return FlightSuspicionAssessment(
                totalScore = -0.60,
                wIdentity = -0.60,
                wOrbit = 0.0,
                wTrajectory = 0.0,
                wRfSide = 0.0,
                wFeedback = 0.0,
                bCaution = 0.0,
                orbit = orbit,
                cpa = null,
                cautionLevel = cautionLevel,
                observerRadiusM = observerRadiusM,
                qualifiesForVisibility = false,
                qualifiesForAlert = false
            )
        }
        val suppressPmcAlerts = policyDecision?.isPmc == true && policyDecision.suppressCirclingAndSuspicious
        val wIdentity = org.tucsoncommunity.kokoho.posture.KokohoSignatures.flightIdentitySuspicionWeight(
            owner = owner,
            registration = registration,
            callsign = callsign,
            type = type,
            hex = hex,
            label = label,
            agency = agency
        )
        val isConfirmedAgency = wIdentity >= 0.78

        val wOrbit = when {
            orbit.pattern == OrbitPattern.SUSTAINED_ORBIT -> 0.50 + 0.35 * orbit.orbitScore.coerceIn(0.0, 1.0)
            orbit.recentSustainedOrbitScore >= 0.65 -> 0.45 * orbit.recentSustainedOrbitScore.coerceIn(0.0, 1.0)
            orbit.pattern == OrbitPattern.TENTATIVE_LOITER -> 0.20
            orbit.pattern == OrbitPattern.GRID_SURVEY -> -0.15
            orbit.pattern == OrbitPattern.FLIGHT_TRAINING -> -0.20
            else -> 0.0
        }

        val effTrackDeg = trackDeg ?: orbit.terminalHeadingDeg
        val cpa = if (observerLat != null && observerLon != null && aircraftLat != null && aircraftLon != null &&
            aircraftLat.isFinite() && aircraftLon.isFinite()
        ) {
            val rawCpa = computeObserverCpa(
                observerLat = observerLat,
                observerLon = observerLon,
                aircraftLat = aircraftLat,
                aircraftLon = aircraftLon,
                speedMps = speedMps,
                trackDeg = effTrackDeg,
                observerRadiusM = observerRadiusM,
                orbitCenterLat = orbit.orbitCenterLat,
                orbitCenterLon = orbit.orbitCenterLon
            )
            if (polylineMinDistM != null && polylineMinDistM < rawCpa.minOrbitOrPointDistM) {
                val inZonePoly = polylineMinDistM <= observerRadiusM
                rawCpa.copy(
                    minOrbitOrPointDistM = polylineMinDistM,
                    cpaDistM = minOf(rawCpa.cpaDistM, polylineMinDistM),
                    inObserverZone = rawCpa.inObserverZone || inZonePoly,
                    closingIntoObserverZone = rawCpa.closingIntoObserverZone || inZonePoly
                )
            } else {
                rawCpa
            }
        } else {
            null
        }

        val orbitPathInZone = if (cpa != null &&
            orbit.pattern == OrbitPattern.SUSTAINED_ORBIT &&
            observerLat != null && observerLon != null &&
            orbit.orbitCenterLat != null && orbit.orbitCenterLon != null &&
            orbit.orbitCenterLat.isFinite() && orbit.orbitCenterLon.isFinite()
        ) {
            val centerDist = DeviceRegistry.metersBetween(observerLat, observerLon, orbit.orbitCenterLat, orbit.orbitCenterLon)
            val effR = orbit.orbitRadiusM?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            maxOf(0.0, centerDist - effR) <= observerRadiusM
        } else {
            cpa?.inObserverZone == true
        }

        val wTrajectory = when {
            cpa == null -> 0.0
            orbit.pattern == OrbitPattern.SUSTAINED_ORBIT && orbitPathInZone -> 0.35
            cpa.inObserverZone -> 0.15
            else -> 0.0
        }

        val wRfSide = rfSideWeight.coerceIn(0.0, 0.40)
        val wFeedback = (feedbackWeight.coerceIn(-1.0, 1.0) * 1.15)
        val bCaution = when (cautionLevel) {
            org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID -> 0.35
            org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.ATTENTIVE -> 0.0
            org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.CASUAL -> -0.15
        }

        val totalScore = wIdentity + wOrbit + wTrajectory + wRfSide + wFeedback + bCaution
        val isThreateningOrSustainedCircling = (isConfirmedAgency && totalScore >= 0.65) ||
            (orbit.pattern == OrbitPattern.SUSTAINED_ORBIT && totalScore >= 0.50)

        val (visOk, alertOk) = if (cpa == null) {
            // No observer GPS fix available: show confirmed/orbiting aircraft on map, never fire proximity alert
            val fallbackVis = when (cautionLevel) {
                org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID -> totalScore >= 0.25
                org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.ATTENTIVE -> isThreateningOrSustainedCircling
                org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.CASUAL -> isConfirmedAgency && orbit.isSustainedCircling
            }
            fallbackVis to false
        } else {
            when (cautionLevel) {
                org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.CASUAL -> {
                    val vis = (cpa.inObserverZone || orbitPathInZone) && isThreateningOrSustainedCircling && totalScore >= 0.65
                    val alrt = !feedbackMuted &&
                        isConfirmedAgency &&
                        orbit.pattern == OrbitPattern.SUSTAINED_ORBIT &&
                        orbitPathInZone &&
                        totalScore >= 0.65
                    vis to alrt
                }
                org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.ATTENTIVE -> {
                    val vis = isThreateningOrSustainedCircling &&
                        orbit.pattern != OrbitPattern.FLIGHT_TRAINING &&
                        orbit.pattern != OrbitPattern.GRID_SURVEY
                    val alrt = !feedbackMuted &&
                        orbitPathInZone &&
                        orbit.pattern == OrbitPattern.SUSTAINED_ORBIT &&
                        isThreateningOrSustainedCircling &&
                        totalScore >= 0.55
                    vis to alrt
                }
                org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID -> {
                    val vis = totalScore >= 0.25 &&
                        orbit.pattern != OrbitPattern.FLIGHT_TRAINING &&
                        orbit.pattern != OrbitPattern.GRID_SURVEY
                    val alrt = vis && !feedbackMuted && (cpa.inObserverZone || (orbit.pattern == OrbitPattern.SUSTAINED_ORBIT && orbitPathInZone))
                    vis to alrt
                }
            }
        }

        return FlightSuspicionAssessment(
            totalScore = totalScore,
            wIdentity = wIdentity,
            wOrbit = wOrbit,
            wTrajectory = wTrajectory,
            wRfSide = wRfSide,
            wFeedback = wFeedback,
            bCaution = bCaution,
            orbit = orbit,
            cpa = cpa,
            cautionLevel = cautionLevel,
            observerRadiusM = observerRadiusM,
            qualifiesForVisibility = visOk,
            qualifiesForAlert = if (suppressPmcAlerts) false else alertOk
        )
    }

    /**
     * Spots aircraft orbiting over one area while rejecting sporadic flight training and parallel
     * grid/aerial survey legs, and retains decaying memory (`recentSustainedOrbitScore`) when an
     * orbiting aircraft rolls out onto a linear trajectory.
     */
    class LoiterTracker {
        private data class Fix(val time: Long, val lat: Double, val lon: Double, val track: Double, val altFt: Int?)
        private data class LatchedOrbit(val score: Double, val atMs: Long, val cLat: Double?, val cLon: Double?, val radiusM: Double? = null)
        private val tracks = HashMap<String, ArrayDeque<Fix>>()
        private val latchedOrbits = HashMap<String, LatchedOrbit>()

        fun evaluate(p: Plane, now: Long): OrbitEvaluation {
            val normHex = p.hex.lowercase(java.util.Locale.US)
            val q = tracks.getOrPut(normHex) { ArrayDeque() }
            val airborne = !isGroundedOrParked(p) && !isGliderOrExcludedTrainer(p) && (p.speedKt ?: MIN_SPEED_KT) >= MIN_SPEED_KT
            val last = q.lastOrNull()
            val fresh = last == null || (now - last.time >= MIN_GAP_MS && (last.lat != p.lat || last.lon != p.lon))
            if (airborne && fresh) p.trackDeg?.let { q.addLast(Fix(now, p.lat, p.lon, it, p.altitudeFt)) }
            while (q.isNotEmpty() && now - q.first().time > WINDOW_MS) q.removeFirst()

            val decayedLatch = latchedOrbits[normHex]?.let { lo ->
                val dt = (now - lo.atMs).coerceAtLeast(0L)
                if (dt <= 35 * 60_000L) {
                    val s = lo.score * kotlin.math.exp(-dt.toDouble() / SUSTAINED_ORBIT_DECAY_TAU_MS)
                    if (s >= 0.20) lo.copy(score = s) else null
                } else null
            }

            if (!airborne || q.size < 6 || now - q.first().time < 4 * 60_000L) {
                return OrbitEvaluation(
                    recentSustainedOrbitScore = decayedLatch?.score ?: 0.0,
                    orbitCenterLat = decayedLatch?.cLat,
                    orbitCenterLon = decayedLatch?.cLon,
                    terminalHeadingDeg = p.trackDeg,
                    orbitRadiusM = decayedLatch?.radiusM
                )
            }
            if ((p.altitudeFt ?: 0) > 9_500 || (p.speedKt ?: 0.0) > 195.0) {
                return OrbitEvaluation(
                    recentSustainedOrbitScore = decayedLatch?.score ?: 0.0,
                    orbitCenterLat = decayedLatch?.cLat,
                    orbitCenterLon = decayedLatch?.cLon,
                    terminalHeadingDeg = p.trackDeg,
                    orbitRadiusM = decayedLatch?.radiusM
                )
            }
            val ownerTxt = listOfNotNull(p.owner, p.callsign, p.type).joinToString(" ")
            val explicitLeOrGov = LE_OWNER.containsMatchIn(ownerTxt) || GOV_OWNER.containsMatchIn(ownerTxt)
            val isHeli = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isHelicopterAirframe(
                p.type,
                p.category,
                ownerTxt,
                hex = p.hex
            )
            val polyEval = evaluatePolylineOrbitKinematics(
                points = q.map { it.lat to it.lon },
                explicitLeOrGov = explicitLeOrGov,
                altitudeFt = p.altitudeFt,
                isHelicopter = isHeli
            )

            // Also verify heading-delta consistency on recent active orbit fixes to guard against stationary radar jitter
            var signedTrackTurn = 0.0
            for (i in 1 until q.size) signedTrackTurn += wrap(q[i].track - q[i - 1].track)
            val verifiedSustained = polyEval.pattern == OrbitPattern.SUSTAINED_ORBIT && abs(signedTrackTurn) >= 360.0
            if (verifiedSustained) {
                latchedOrbits[normHex] = LatchedOrbit(
                    score = polyEval.orbitScore,
                    atMs = now,
                    cLat = polyEval.orbitCenterLat,
                    cLon = polyEval.orbitCenterLon,
                    radiusM = polyEval.orbitRadiusM
                )
                return polyEval.copy(terminalHeadingDeg = p.trackDeg ?: polyEval.terminalHeadingDeg)
            }

            val bestRecent = maxOf(polyEval.recentSustainedOrbitScore, decayedLatch?.score ?: 0.0)
            return polyEval.copy(
                pattern = if (polyEval.pattern == OrbitPattern.SUSTAINED_ORBIT) OrbitPattern.TENTATIVE_LOITER else polyEval.pattern,
                orbitScore = if (polyEval.pattern == OrbitPattern.SUSTAINED_ORBIT) 0.35 else polyEval.orbitScore,
                recentSustainedOrbitScore = if (polyEval.pattern == OrbitPattern.GRID_SURVEY || polyEval.pattern == OrbitPattern.FLIGHT_TRAINING) 0.0 else bestRecent,
                orbitCenterLat = polyEval.orbitCenterLat ?: decayedLatch?.cLat,
                orbitCenterLon = polyEval.orbitCenterLon ?: decayedLatch?.cLon,
                terminalHeadingDeg = p.trackDeg ?: polyEval.terminalHeadingDeg,
                orbitRadiusM = polyEval.orbitRadiusM ?: decayedLatch?.radiusM
            )
        }

        fun update(p: Plane, now: Long): Boolean = evaluate(p, now).isSustainedCircling

        fun peekOrbit(hex: String, now: Long, isHelicopter: Boolean = false): OrbitEvaluation? {
            val normHex = hex.trim().removePrefix("~").lowercase(java.util.Locale.US)
            val q = tracks[normHex]
            val latch = latchedOrbits[normHex]?.let { lo ->
                val dt = (now - lo.atMs).coerceAtLeast(0L)
                if (dt <= 35 * 60_000L) lo.copy(score = lo.score * kotlin.math.exp(-dt.toDouble() / SUSTAINED_ORBIT_DECAY_TAU_MS)) else null
            }
            if (q == null || q.size < 5) {
                return latch?.takeIf { it.score >= 0.20 }?.let {
                    OrbitEvaluation(
                        recentSustainedOrbitScore = it.score,
                        orbitCenterLat = it.cLat,
                        orbitCenterLon = it.cLon,
                        orbitRadiusM = it.radiusM
                    )
                }
            }
            val polyEval = evaluatePolylineOrbitKinematics(
                q.map { it.lat to it.lon },
                altitudeFt = q.lastOrNull()?.altFt,
                isHelicopter = isHelicopter
            )
            return polyEval.copy(
                recentSustainedOrbitScore = maxOf(polyEval.recentSustainedOrbitScore, latch?.score ?: 0.0),
                orbitCenterLat = polyEval.orbitCenterLat ?: latch?.cLat,
                orbitCenterLon = polyEval.orbitCenterLon ?: latch?.cLon,
                orbitRadiusM = polyEval.orbitRadiusM ?: latch?.radiusM
            )
        }

        private fun wrap(d: Double): Double = when { d > 180 -> d - 360; d < -180 -> d + 360; else -> d }

        /** Forgets aircraft not heard for a while. */
        fun prune(now: Long) {
            tracks.entries.removeAll { (_, q) -> q.isEmpty() || now - q.last().time > WINDOW_MS }
            latchedOrbits.entries.removeAll { (_, lo) -> now - lo.atMs > 35 * 60_000L }
        }

        fun clear() {
            tracks.clear()
            latchedOrbits.clear()
        }

        companion object {
            private const val WINDOW_MS = 12 * 60_000L
            private const val MIN_GAP_MS = 5_000L
            private const val MIN_SPEED_KT = 30.0
        }
    }

    val sharedOrbitTracker = LoiterTracker()

    /** Ground distance in metres. */
    fun distance(p: Plane, lat: Double, lon: Double): Double = DeviceRegistry.metersBetween(lat, lon, p.lat, p.lon)

    /** One aircraft as last heard, with what it matched (null: ordinary traffic). */
    data class Seen(val plane: Plane, val hit: Hit?)

    data class FlightFix(
        val timeMs: Long,
        val lat: Double,
        val lon: Double,
        val altM: Double? = null
    )

    data class LandedSpot(
        val hex: String,
        val agencyId: String,
        val lat: Double,
        val lon: Double,
        val hitCount: Int,
        val updatedAtMs: Long
    )

    private const val KEY_LANDED_JSON = "landed_spots_json"
    private const val TRAIL_MAX_AGE_MS = 24 * 60 * 60_000L
    private const val GROUNDED_RECENT_MS = 15 * 60_000L
    private const val FLIGHT_GAP_BREAK_MS = 20 * 60_000L

    data class LocalDroneTrail(
        val entityUuid: String,
        val agencyId: String,
        val label: String,
        val points: List<Pair<Double, Double>>,
        val endedAtMs: Long
    )

    private data class DroneTrailState(
        var agencyId: String,
        var label: String,
        val fixes: ArrayDeque<FlightFix> = ArrayDeque()
    )

    private val airborneTrails = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<FlightFix>>()
    private val droneTrails = java.util.concurrent.ConcurrentHashMap<String, DroneTrailState>()
    private val trailAliases = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val groundedAtByHex = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val landedSpotsByKey = java.util.concurrent.ConcurrentHashMap<String, LandedSpot>()
    @Volatile private var landedSpotsLoaded = false

    private fun normalizeTrailKey(raw: String): String {
        val stripped = raw.trim()
            .replace(Regex("^(?i)(adsb:icao:|icao:|uas:mac:|hw:mac:)"), "")
            .trim()
            .removePrefix("~")
            .uppercase(java.util.Locale.US)
        return trailAliases[stripped] ?: stripped
    }

    fun registerTrailAlias(entityUuid: String, rawKey: String) {
        val normKey = normalizeTrailKey(rawKey)
        val cleanUuid = entityUuid.trim().uppercase()
        if (cleanUuid.isNotEmpty() && normKey.isNotEmpty() && cleanUuid != normKey) {
            trailAliases[cleanUuid] = normKey
        }
    }

    /**
     * Non-destructively clips a timestamped [FlightFix] sequence to `[nowMs - windowMs, nowMs]`,
     * interpolating the entry boundary vertex at `cutoffMs` when a continuous leg crosses the cutoff.
     */
    fun clipFixesToWindow(
        fixes: List<FlightFix>,
        nowMs: Long,
        windowMs: Long
    ): List<Pair<Double, Double>> {
        if (windowMs <= 0L || fixes.size < 2) return emptyList()
        val cutoffMs = nowMs - windowMs
        val out = ArrayList<Pair<Double, Double>>(fixes.size)
        for (i in fixes.indices) {
            val cur = fixes[i]
            if (i > 0) {
                val prev = fixes[i - 1]
                val gap = cur.timeMs - prev.timeMs
                if (prev.timeMs < cutoffMs && cur.timeMs >= cutoffMs && gap in 1L..FLIGHT_GAP_BREAK_MS) {
                    val alpha = ((cutoffMs - prev.timeMs).toDouble() / gap.toDouble()).coerceIn(0.0, 1.0)
                    val lat = prev.lat + (cur.lat - prev.lat) * alpha
                    val lon = prev.lon + (cur.lon - prev.lon) * alpha
                    out += lat to lon
                }
            }
            if (cur.timeMs in cutoffMs..nowMs) {
                if (out.isNotEmpty() && i > 0 && cur.timeMs - fixes[i - 1].timeMs > FLIGHT_GAP_BREAK_MS) {
                    // Start fresh on the most recent contiguous flight leg within the window
                    out.clear()
                }
                out += cur.lat to cur.lon
            }
        }
        return if (out.size >= 2) out else emptyList()
    }

    @JvmOverloads
    fun recordAirborneFix(
        hex: String,
        lat: Double,
        lon: Double,
        nowMs: Long = System.currentTimeMillis(),
        altM: Double? = null,
        entityUuid: String? = null
    ) {
        recordPinpoint4DFix(
            rawKey = hex,
            lat = lat,
            lon = lon,
            altM = altM,
            nowMs = nowMs,
            minGapMs = 4_000L,
            minDistM = 75.0,
            minAltDeltaM = 15.0,
            entityUuid = entityUuid
        )
    }

    fun recordDroneFlightFix(
        droneKey: String,
        lat: Double,
        lon: Double,
        altM: Double?,
        nowMs: Long = System.currentTimeMillis(),
        entityUuid: String? = null
    ) {
        recordPinpoint4DFix(
            rawKey = droneKey,
            lat = lat,
            lon = lon,
            altM = altM,
            nowMs = nowMs,
            minGapMs = 1_000L,
            minDistM = 10.0,
            minAltDeltaM = 5.0,
            entityUuid = entityUuid
        )
    }

    private fun recordPinpoint4DFix(
        rawKey: String,
        lat: Double,
        lon: Double,
        altM: Double?,
        nowMs: Long,
        minGapMs: Long,
        minDistM: Double,
        minAltDeltaM: Double,
        entityUuid: String?
    ) {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return
        if (abs(lat) < 1e-5 && abs(lon) < 1e-5) return
        val normKey = normalizeTrailKey(rawKey)
        if (normKey.isEmpty()) return
        if (!entityUuid.isNullOrBlank()) {
            trailAliases[entityUuid.trim().uppercase()] = normKey
        }
        val validAltM = altM?.takeIf { it.isFinite() && it in -500.0..20_000.0 }
        groundedAtByHex.remove(normKey)
        val q = airborneTrails.getOrPut(normKey) { ArrayDeque() }
        synchronized(q) {
            val last = q.lastOrNull()
            val movedHoriz = last != null && DeviceRegistry.metersBetween(last.lat, last.lon, lat, lon) >= minDistM
            val movedVert = last != null && validAltM != null && last.altM != null && abs(validAltM - last.altM) >= minAltDeltaM
            if (last == null || (nowMs - last.timeMs >= minGapMs && (movedHoriz || movedVert))) {
                q.addLast(FlightFix(nowMs, lat, lon, validAltM ?: last?.altM))
            } else if (nowMs >= last.timeMs && last.altM == null && validAltM != null) {
                q.removeLast()
                q.addLast(last.copy(altM = validAltM))
            }
            while (q.isNotEmpty() && nowMs - q.first().timeMs > TRAIL_MAX_AGE_MS) q.removeFirst()
            while (q.size > 360) q.removeFirst()
        }
    }

    fun recentAirborneTrail(
        hex: String,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = TRAIL_MAX_AGE_MS,
        includeLandedWithinWindow: Boolean = false
    ): List<Pair<Double, Double>> {
        val normHex = normalizeTrailKey(hex)
        if (normHex.isEmpty() || (!includeLandedWithinWindow && normHex in currentlyGroundedHexes(nowMs))) return emptyList()
        val q = airborneTrails[normHex] ?: return emptyList()
        val snapshot = synchronized(q) {
            while (q.isNotEmpty() && nowMs - q.first().timeMs > TRAIL_MAX_AGE_MS) q.removeFirst()
            val newest = q.lastOrNull() ?: return emptyList()
            if (!includeLandedWithinWindow && nowMs - newest.timeMs > 5 * 60_000L) return emptyList()
            if (nowMs - newest.timeMs > maxAgeMs) return emptyList()
            q.toList()
        }
        return clipFixesToWindow(snapshot, nowMs, maxAgeMs)
    }

    fun recordPinpointDroneFix(
        entityUuid: String,
        agencyId: String,
        label: String,
        lat: Double,
        lon: Double,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val key = entityUuid.trim()
        if (key.isEmpty()) return
        val state = droneTrails.computeIfAbsent(key) { DroneTrailState(agencyId, label) }
        synchronized(state) {
            state.agencyId = agencyId
            if (label.isNotBlank()) state.label = label
            val last = state.fixes.lastOrNull()
            if (last == null || (nowMs - last.timeMs >= 2_500L && DeviceRegistry.metersBetween(last.lat, last.lon, lat, lon) >= 12.0)) {
                state.fixes.addLast(FlightFix(nowMs, lat, lon))
            }
            while (state.fixes.isNotEmpty() && nowMs - state.fixes.first().timeMs > TRAIL_MAX_AGE_MS) {
                state.fixes.removeFirst()
            }
            while (state.fixes.size > 300) state.fixes.removeFirst()
        }
    }

    fun recentDroneTrailsForWindow(nowMs: Long, windowMs: Long): List<LocalDroneTrail> {
        if (windowMs <= 0L) return emptyList()
        val out = ArrayList<LocalDroneTrail>()
        for ((uuid, state) in droneTrails) {
            val (agId, lbl, snap, endMs) = synchronized(state) {
                while (state.fixes.isNotEmpty() && nowMs - state.fixes.first().timeMs > TRAIL_MAX_AGE_MS) {
                    state.fixes.removeFirst()
                }
                val newest = state.fixes.lastOrNull() ?: continue
                if (nowMs - newest.timeMs > windowMs) continue
                listOf(state.agencyId, state.label, state.fixes.toList(), newest.timeMs)
            }
            @Suppress("UNCHECKED_CAST")
            val clipped = clipFixesToWindow(snap as List<FlightFix>, nowMs, windowMs)
            if (clipped.size >= 2) {
                out += LocalDroneTrail(
                    entityUuid = uuid,
                    agencyId = agId as String,
                    label = lbl as String,
                    points = clipped,
                    endedAtMs = endMs as Long
                )
            }
        }
        return out
    }

    internal fun clearTrailsForTest() {
        airborneTrails.clear()
        droneTrails.clear()
        trailAliases.clear()
        groundedAtByHex.clear()
        synchronized(sharedOrbitTracker) { sharedOrbitTracker.clear() }
        localUnlocated = emptyList()
        localUnlocatedFrames = emptyMap()
    }

    fun purgeMilitaryTrails() {
        latest = latest.filterNot { seen ->
            seen.plane.military || org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryOrPmcLabelOrCategory(
                seen.plane.category,
                "${seen.plane.owner.orEmpty()} ${seen.plane.callsign.orEmpty()} ${seen.plane.type.orEmpty()} ${seen.hit?.label.orEmpty()}"
            )
        }
        local = local.filterNot { seen ->
            seen.plane.military || org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryOrPmcLabelOrCategory(
                seen.plane.category,
                "${seen.plane.owner.orEmpty()} ${seen.plane.callsign.orEmpty()} ${seen.plane.type.orEmpty()} ${seen.hit?.label.orEmpty()}"
            )
        }
        shared.entries.removeIf { (_, pair) ->
            val seen = pair.second
            seen.plane.military || org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryOrPmcLabelOrCategory(
                seen.plane.category,
                "${seen.plane.owner.orEmpty()} ${seen.plane.callsign.orEmpty()} ${seen.plane.type.orEmpty()} ${seen.hit?.label.orEmpty()}"
            )
        }
    }

    fun recentFlightFixes4D(
        key: String,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = TRAIL_MAX_AGE_MS
    ): List<FlightFix> {
        val normKey = normalizeTrailKey(key)
        if (normKey.isEmpty() || normKey in currentlyGroundedHexes(nowMs)) return emptyList()
        val q = airborneTrails[normKey] ?: return emptyList()
        synchronized(q) {
            while (q.isNotEmpty() && nowMs - q.first().timeMs > maxAgeMs) q.removeFirst()
            return q.toList()
        }
    }

    fun clearAirborneTrailsForTest() {
        airborneTrails.clear()
        droneTrails.clear()
        trailAliases.clear()
        groundedAtByHex.clear()
    }

    private fun ensureLandedLoaded(context: Context?) {
        if (landedSpotsLoaded || context == null) return
        synchronized(this) {
            if (landedSpotsLoaded) return
            runCatching {
                val raw = org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2.readMeta(context, KEY_LANDED_JSON)
                if (!raw.isNullOrBlank()) {
                    val arr = com.google.gson.JsonParser.parseString(raw).asJsonArray
                    for (el in arr) {
                        val o = el.asJsonObject
                        val key = o.get("key")?.asString ?: continue
                        val spot = LandedSpot(
                            hex = o.get("hex")?.asString ?: "",
                            agencyId = o.get("agencyId")?.asString ?: "DHS_AMO",
                            lat = o.get("lat")?.asDouble ?: continue,
                            lon = o.get("lon")?.asDouble ?: continue,
                            hitCount = o.get("hitCount")?.asInt ?: 1,
                            updatedAtMs = o.get("updatedAtMs")?.asLong ?: 0L
                        )
                        landedSpotsByKey[key] = spot
                    }
                }
            }
            landedSpotsLoaded = true
        }
    }

    private fun persistLandedSpots(context: Context) {
        val arr = com.google.gson.JsonArray()
        val sorted = landedSpotsByKey.entries
            .sortedByDescending { it.value.updatedAtMs }
            .take(64)
        for ((k, s) in sorted) {
            val o = JsonObject().apply {
                addProperty("key", k)
                addProperty("hex", s.hex)
                addProperty("agencyId", s.agencyId)
                addProperty("lat", s.lat)
                addProperty("lon", s.lon)
                addProperty("hitCount", s.hitCount)
                addProperty("updatedAtMs", s.updatedAtMs)
            }
            arr.add(o)
        }
        org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2.writeMeta(context, KEY_LANDED_JSON, arr.toString())
    }

    fun markGroundedAndRecordLanding(
        context: Context?,
        hex: String,
        agencyId: String,
        lat: Double,
        lon: Double,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val normHex = hex.trim().removePrefix("~").uppercase(java.util.Locale.US)
        if (normHex.isEmpty()) return
        groundedAtByHex[normHex] = nowMs
        airborneTrails.remove(normHex)
        ensureLandedLoaded(context)
        val existingEntry = landedSpotsByKey.entries.firstOrNull { (_, s) ->
            s.hex.equals(normHex, ignoreCase = true) && DeviceRegistry.metersBetween(s.lat, s.lon, lat, lon) <= 800.0
        }
        if (existingEntry != null) {
            val prev = existingEntry.value
            val n = prev.hitCount + 1
            // Throttle updates within 2 minutes at the exact same landing pad so hitCount doesn't inflate on every poll
            if (nowMs - prev.updatedAtMs >= 120_000L) {
                landedSpotsByKey[existingEntry.key] = prev.copy(
                    lat = ((prev.lat * prev.hitCount) + lat) / n,
                    lon = ((prev.lon * prev.hitCount) + lon) / n,
                    hitCount = n,
                    updatedAtMs = nowMs
                )
                context?.let { persistLandedSpots(it) }
            }
        } else {
            val key = "$normHex@${Math.round(lat * 100.0)}:${Math.round(lon * 100.0)}"
            landedSpotsByKey[key] = LandedSpot(normHex, agencyId, lat, lon, 1, nowMs)
            context?.let { persistLandedSpots(it) }
        }
    }

    fun currentlyGroundedHexes(nowMs: Long = System.currentTimeMillis()): Set<String> {
        groundedAtByHex.entries.removeIf { nowMs - it.value > GROUNDED_RECENT_MS }
        val out = HashSet<String>(groundedAtByHex.keys)
        for (seen in all(nowMs)) {
            if (isGroundedOrParked(seen.plane)) {
                out.add(seen.plane.hex.uppercase())
            }
        }
        return out
    }

    fun landedSpots(context: Context?): List<LandedSpot> {
        ensureLandedLoaded(context)
        return landedSpotsByKey.values.toList()
    }

    /** 2-pass Chaikin corner cutting smoothing preserving start and end coordinates. */
    fun chaikinSmooth(points: List<Pair<Double, Double>>, iterations: Int = 2): List<Pair<Double, Double>> {
        if (points.size < 3 || iterations <= 0) return points
        var cur = points
        repeat(iterations) {
            if (cur.size < 3) return cur
            val next = ArrayList<Pair<Double, Double>>(cur.size * 2)
            next.add(cur.first())
            for (i in 0 until cur.size - 1) {
                val p0 = cur[i]
                val p1 = cur[i + 1]
                next.add((0.75 * p0.first + 0.25 * p1.first) to (0.75 * p0.second + 0.25 * p1.second))
                next.add((0.25 * p0.first + 0.75 * p1.first) to (0.25 * p0.second + 0.75 * p1.second))
            }
            next.add(cur.last())
            cur = next
        }
        return cur
    }

    /**
     * Merges 4D trajectory fixes from complimentary sources (e.g. gate-smoothed Hub track + local RTL-SDR / online ADS-B),
     * preferring [primaryFixes] when timestamps collide within 2.5s and filtering single-frame radar teleportation spikes.
     */
    fun mergeMultiSourceFlightFixes(
        primaryFixes: List<FlightFix>,
        secondaryFixes: List<FlightFix>,
        nowMs: Long,
        windowMs: Long = 120_000L
    ): List<FlightFix> {
        val minTs = nowMs - windowMs
        val maxTs = nowMs + 5_000L
        fun valid(f: FlightFix): Boolean =
            f.lat.isFinite() && f.lon.isFinite() &&
                f.lat in -90.0..90.0 && f.lon in -180.0..180.0 &&
                !(abs(f.lat) < 1e-5 && abs(f.lon) < 1e-5) &&
                f.timeMs in minTs..maxTs

        val tagged = ArrayList<Pair<FlightFix, Boolean>>(primaryFixes.size + secondaryFixes.size)
        for (f in primaryFixes) if (valid(f)) tagged += f to true
        for (f in secondaryFixes) if (valid(f)) tagged += f to false
        if (tagged.isEmpty()) return emptyList()

        tagged.sortWith(compareBy<Pair<FlightFix, Boolean>> { it.first.timeMs }.thenByDescending { it.second })
        val deduped = ArrayList<Pair<FlightFix, Boolean>>(tagged.size)
        for (item in tagged) {
            val prev = deduped.lastOrNull()
            if (prev == null) {
                deduped += item
            } else if (item.first.timeMs - prev.first.timeMs >= 2_500L) {
                deduped += item
            } else if (item.second && !prev.second) {
                deduped[deduped.lastIndex] = item
            }
        }
        if (deduped.size < 3) return deduped.map { it.first }

        val cleaned = ArrayList<FlightFix>(deduped.size)
        for (i in deduped.indices) {
            val cur = deduped[i].first
            if (i > 0 && i < deduped.lastIndex) {
                val prev = cleaned.lastOrNull() ?: deduped[i - 1].first
                val next = deduped[i + 1].first
                val dt1 = (cur.timeMs - prev.timeMs) / 1000.0
                val dt2 = (next.timeMs - cur.timeMs) / 1000.0
                val dtSpan = (next.timeMs - prev.timeMs) / 1000.0
                if (dt1 > 0.2 && dt2 > 0.2 && dtSpan <= 50.0) {
                    val v1 = DeviceRegistry.metersBetween(prev.lat, prev.lon, cur.lat, cur.lon) / dt1
                    val v2 = DeviceRegistry.metersBetween(cur.lat, cur.lon, next.lat, next.lon) / dt2
                    val vBridge = DeviceRegistry.metersBetween(prev.lat, prev.lon, next.lat, next.lon) / dtSpan
                    if (v1 > 165.0 && v2 > 165.0 && vBridge <= 130.0) {
                        continue
                    }
                }
            }
            cleaned += cur
        }
        return cleaned
    }

    private fun sphericalBearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLam = Math.toRadians(lon2 - lon1)
        val y = kotlin.math.sin(dLam) * kotlin.math.cos(phi2)
        val x = kotlin.math.cos(phi1) * kotlin.math.sin(phi2) -
            kotlin.math.sin(phi1) * kotlin.math.cos(phi2) * kotlin.math.cos(dLam)
        return ((Math.toDegrees(kotlin.math.atan2(y, x)) + 360.0) % 360.0)
    }

    private fun normalizeSignedAngleDeg(deg: Double): Double {
        var d = (deg + 180.0) % 360.0
        if (d < 0.0) d += 360.0
        return d - 180.0
    }

    private fun stepSphericalMeters(lat: Double, lon: Double, bearingDeg: Double, distM: Double): Pair<Double, Double> {
        val rad = Math.toRadians(bearingDeg)
        val dLat = (distM * kotlin.math.cos(rad)) / 111_132.0
        val cosLat = kotlin.math.cos(Math.toRadians(lat)).coerceAtLeast(0.1)
        val dLon = (distM * kotlin.math.sin(rad)) / (111_320.0 * cosLat)
        return (lat + dLat) to (lon + dLon)
    }

    /**
     * Projects a curvature-aware forward kinematic trend path from `(anchorLat, anchorLon)` over [horizonSec]
     * without moving the observed aircraft puck itself. Curves smoothly along active orbits (`|omega| >= 0.6 deg/s`),
     * projects a straight course vector during linear transit, and suppresses projections when primary radar / TIS-B
     * fixes exhibit wild alternating-sign position jitter around one spot.
     */
    fun projectKinematicTrendPath(
        anchorLat: Double,
        anchorLon: Double,
        recentFixes: List<FlightFix>,
        nowMs: Long,
        fallbackTrackDeg: Double? = null,
        fallbackSpeedMps: Double? = null,
        horizonSec: Double = 45.0
    ): List<Pair<Double, Double>> {
        if (!anchorLat.isFinite() || !anchorLon.isFinite() || horizonSec <= 2.0) return emptyList()
        val windowStart = nowMs - 105_000L
        val windowEnd = nowMs + 5_000L
        val sorted = recentFixes
            .filter {
                it.lat.isFinite() && it.lon.isFinite() &&
                    it.timeMs in windowStart..windowEnd &&
                    !(abs(it.lat) < 1e-5 && abs(it.lon) < 1e-5)
            }
            .sortedBy { it.timeMs }

        val clean = ArrayList<FlightFix>(sorted.size + 1)
        for (f in sorted) {
            val prev = clean.lastOrNull()
            if (prev == null) {
                clean += f
                continue
            }
            val dtSec = (f.timeMs - prev.timeMs) / 1000.0
            if (dtSec < 2.5) continue
            val distM = DeviceRegistry.metersBetween(prev.lat, prev.lon, f.lat, f.lon)
            val spd = distM / dtSec
            if (distM >= 12.0 && spd in 8.0..165.0) {
                clean += f
            }
        }
        val tail = clean.lastOrNull()
        if (tail != null) {
            val dtAnchor = (nowMs - tail.timeMs) / 1000.0
            val dAnchor = DeviceRegistry.metersBetween(tail.lat, tail.lon, anchorLat, anchorLon)
            if (dtAnchor in 2.5..45.0 && dAnchor >= 12.0 && (dAnchor / dtAnchor) in 8.0..165.0) {
                clean += FlightFix(nowMs, anchorLat, anchorLon, tail.altM)
            }
        }
        val newest = clean.lastOrNull()
        if (newest != null && nowMs - newest.timeMs > 75_000L) return emptyList()

        data class KinSeg(val dtSec: Double, val distM: Double, val speedMps: Double, val bearingDeg: Double, val endMs: Long)

        if (clean.size >= 3 && (clean.last().timeMs - clean.first().timeMs) >= 8_000L) {
            val segs = ArrayList<KinSeg>(clean.size - 1)
            for (i in 1 until clean.size) {
                val a = clean[i - 1]
                val b = clean[i]
                val dt = (b.timeMs - a.timeMs) / 1000.0
                if (dt <= 0.2) continue
                val d = DeviceRegistry.metersBetween(a.lat, a.lon, b.lat, b.lon)
                val spd = d / dt
                if (spd in 8.0..165.0) {
                    segs += KinSeg(dt, d, spd, sphericalBearingDeg(a.lat, a.lon, b.lat, b.lon), b.timeMs)
                }
            }
            if (segs.size >= 2) {
                val recentCutoff = segs.last().endMs - 65_000L
                val turnSegs = segs.filter { it.endMs >= recentCutoff }.let { if (it.size >= 2) it else segs.takeLast(minOf(6, segs.size)) }
                var sumSignedTurn = 0.0
                var sumAbsTurn = 0.0
                var turnDtSum = 0.0
                var turnCount = 0
                for (i in 1 until turnSegs.size) {
                    val prevSeg = turnSegs[i - 1]
                    val curSeg = turnSegs[i]
                    val delta = normalizeSignedAngleDeg(curSeg.bearingDeg - prevSeg.bearingDeg)
                    sumSignedTurn += delta
                    sumAbsTurn += abs(delta)
                    turnDtSum += 0.5 * (prevSeg.dtSec + curSeg.dtSec)
                    turnCount++
                }
                val meanAbsTurn = if (turnCount > 0) sumAbsTurn / turnCount else 0.0
                val isAlternatingJitter = turnCount >= 2 && meanAbsTurn > 48.0 && abs(sumSignedTurn) < 0.38 * sumAbsTurn
                val netDispM = DeviceRegistry.metersBetween(clean.first().lat, clean.first().lon, clean.last().lat, clean.last().lon)
                val totalSpanSec = ((clean.last().timeMs - clean.first().timeMs) / 1000.0).coerceAtLeast(1.0)
                if (isAlternatingJitter && netDispM < 160.0) {
                    return emptyList()
                }
                val speedSamples = turnSegs.map { it.speedMps }.sorted()
                val medianSpd = speedSamples[speedSamples.size / 2]
                val vMps = (if (isAlternatingJitter) (netDispM / totalSpanSec) else medianSpd).coerceIn(12.0, 145.0)
                val rawOmega = if (isAlternatingJitter || turnDtSum < 4.0) 0.0 else (sumSignedTurn / turnDtSum)
                val omegaDegPerSec = if (abs(rawOmega) < 0.60) 0.0 else rawOmega.coerceIn(-8.5, 8.5)
                val lastSeg = turnSegs.last()
                val theta0Deg = if (isAlternatingJitter) {
                    sphericalBearingDeg(clean.first().lat, clean.first().lon, clean.last().lat, clean.last().lon)
                } else {
                    ((lastSeg.bearingDeg + 0.5 * omegaDegPerSec * lastSeg.dtSec.coerceAtMost(12.0)) % 360.0 + 360.0) % 360.0
                }
                val steps = 10
                val dtStep = horizonSec / steps.toDouble()
                val pts = ArrayList<Pair<Double, Double>>(steps + 1)
                var curLat = anchorLat
                var curLon = anchorLon
                pts += curLat to curLon
                for (s in 1..steps) {
                    val midHdg = theta0Deg + omegaDegPerSec * ((s - 0.5) * dtStep)
                    val next = stepSphericalMeters(curLat, curLon, midHdg, vMps * dtStep)
                    curLat = next.first
                    curLon = next.second
                    pts += curLat to curLon
                }
                return pts
            }
        }

        if (clean.size == 2) {
            val a = clean[0]
            val b = clean[1]
            val dt = (b.timeMs - a.timeMs) / 1000.0
            val d = DeviceRegistry.metersBetween(a.lat, a.lon, b.lat, b.lon)
            val spd = if (dt > 0.2) d / dt else 0.0
            if (dt in 3.0..45.0 && spd in 12.0..145.0) {
                val hdg = sphericalBearingDeg(a.lat, a.lon, b.lat, b.lon)
                val shortHorizon = minOf(horizonSec, 30.0)
                val end = stepSphericalMeters(anchorLat, anchorLon, hdg, spd * shortHorizon)
                return listOf(anchorLat to anchorLon, end)
            }
        }

        if (sorted.size < 3 && fallbackTrackDeg != null && fallbackTrackDeg.isFinite() &&
            fallbackSpeedMps != null && fallbackSpeedMps.isFinite() && fallbackSpeedMps in 12.0..145.0
        ) {
            val shortHorizon = minOf(horizonSec, 30.0)
            val end = stepSphericalMeters(anchorLat, anchorLon, fallbackTrackDeg, fallbackSpeedMps * shortHorizon)
            return listOf(anchorLat to anchorLon, end)
        }
        return emptyList()
    }

    /** Every aircraft from the latest poll, for the map; empty when the source is off. */
    @Volatile var latest: List<Seen> = emptyList()
    @Volatile var latestAt = 0L
    /** Every aircraft the RTL-SDR's ADS-B receiver has a position for. */
    @Volatile var local: List<Seen> = emptyList()
    @Volatile var localAt = 0L
    /** Mode-S / ADS-B aircraft heard locally by RTL-SDR without CPR GPS coordinates. */
    @Volatile var localUnlocated: List<Seen> = emptyList()
    @Volatile var localUnlocatedFrames: Map<String, Plane> = emptyMap()

    /** Aircraft the other Sentinels sent: ICAO address to (when it arrived, as checked here). */
    val shared = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Seen>>()
    const val SHARED_MS = 5 * 60_000L

    /** This phone's own aircraft, heard by the RTL-SDR and from the online feeds, while fresh; the RTL-SDR's are newer. */
    fun own(now: Long = System.currentTimeMillis()): List<Seen> {
        val mine = if (now - localAt <= 30_000L) local else emptyList()
        val online = if (now - latestAt <= 3 * 60_000L) latest else emptyList()
        if (mine.isEmpty()) return online
        val heard = mine.mapTo(HashSet()) { it.plane.hex }
        return mine + online.filter { it.plane.hex !in heard }
    }

    /** The aircraft to draw: this phone's own, then those the other Sentinels sent that it doesn't have. */
    fun all(now: Long = System.currentTimeMillis()): List<Seen> {
        val own = own(now)
        if (shared.isEmpty()) return own
        shared.entries.removeIf { now - it.value.first > SHARED_MS }
        val heard = own.mapTo(HashSet()) { it.plane.hex }
        return own + shared.values.map { it.second }.filter { it.plane.hex !in heard }
    }

    /** Aircraft [hex] (ICAO address) as the map draws it, or null. */
    fun current(hex: String, now: Long = System.currentTimeMillis()): Seen? {
        val clean = hex.trim().removePrefix("~")
        return all(now).firstOrNull { it.plane.hex.removePrefix("~").equals(clean, ignoreCase = true) }
    }

    fun feedUrls(lat: Double, lon: Double, radiusKm: Int): List<String> {
        val nm = Math.round(radiusKm / 1.852).toInt().coerceIn(1, 250)
        // Rounded to ~1 km: the feeds don't need your exact position.
        val la = String.format(java.util.Locale.US, "%.2f", lat)
        val lo = String.format(java.util.Locale.US, "%.2f", lon)
        return listOf(
            "https://opendata.adsb.fi/api/v2/lat/$la/lon/$lo/dist/$nm",
            "https://api.adsb.lol/v2/point/$la/$lo/$nm"
        )
    }

}
