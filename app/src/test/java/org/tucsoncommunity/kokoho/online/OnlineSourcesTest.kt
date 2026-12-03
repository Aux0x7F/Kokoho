package org.tucsoncommunity.kokoho.online

import org.tucsoncommunity.kokoho.detect.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineSourcesTest {

    private val feed = """{"now":1,"aircraft":[
        {"hex":"a27635","flight":"N258LE  ","r":"N258LE","t":"OH58","lat":10.10,"lon":-20.10,"alt_baro":1200,"gs":90.0,"track":10.0},
        {"hex":"ab6800","flight":"JBU698","r":"N834JB","t":"A320","ownOp":"JETBLUE AIRWAYS","lat":10.12,"lon":-20.11,"alt_baro":"ground"},
        {"hex":"c0ffee","r":"N1PD","t":"B407","ownOp":"CITY OF SPRINGFIELD POLICE DEPARTMENT","lat":10.11,"lon":-20.12,"alt_baro":800},
        {"hex":"000001","lat":10.0}
    ]}"""

    @Test
    fun parsesBothFeedFormats() {
        val planes = PoliceAircraft.parseFeed(feed)
        assertEquals(3, planes.size) // the one without a longitude is dropped
        assertEquals("N258LE", planes[0].callsign)
        assertEquals(0, planes[1].altitudeFt) // "ground"
        val lol = PoliceAircraft.parseFeed("""{"ac":[{"hex":"~abc123","lat":1.0,"lon":2.0,"dbFlags":1}]}""")
        assertEquals("abc123", lol.single().hex)
        assertTrue(lol.single().military)
    }

    @Test
    fun registryOwnerAndOrdinaryTraffic() {
        val registry = PoliceAircraft.parseRegistry("# header\na27635\tN258LE\tCOLLIER COUNTY SHERIFFS OFFICE\tBELL OH-58A\n")
        val (sheriff, airline, police) = PoliceAircraft.parseFeed(feed)
        val h1 = PoliceAircraft.classify(sheriff, registry, circling = false, distanceM = 800.0)!!
        assertEquals(Category.AIRCRAFT, h1.category)
        assertEquals(85, h1.confidence)
        assertTrue(h1.label.contains("Collier County Sheriffs Office"))
        assertNull(PoliceAircraft.classify(airline, registry, circling = false, distanceM = 2000.0))
        assertEquals(80, PoliceAircraft.classify(police, registry, circling = false, distanceM = 3000.0)!!.confidence)
        val circling = PoliceAircraft.classify(airline.copy(altitudeFt = 1500), registry, circling = true, distanceM = 500.0)!!
        assertEquals(PoliceAircraft.CIRCLING, circling.label)
        assertTrue(!PoliceAircraft.alerts(circling, 500.0) && PoliceAircraft.alerts(circling, 500.0, circlingOn = true))
        assertTrue(!PoliceAircraft.alerts(circling, 9000.0, circlingOn = true))
        val gov = PoliceAircraft.classify(airline.copy(owner = "STATE OF MINNESOTA DEPT OF NATURAL RESOURCES"), registry, circling = false, distanceM = 900.0)!!
        assertTrue(gov.label.startsWith("Government aircraft") && PoliceAircraft.alerts(gov, 900.0))
        assertTrue(!PoliceAircraft.alerts(gov, 9000.0) && PoliceAircraft.alerts(gov, 9000.0, alertM = 10_000.0))
        assertTrue(!PoliceAircraft.alerts(gov, 3000.0, alertM = 2_000.0))
        // Listed from 43 km away, but only "overhead" inside the alert range.
        val far = PoliceAircraft.classify(sheriff, registry, circling = false, distanceM = 43_000.0, alertM = 5_000.0)!!
        assertTrue(far.label.startsWith("Police aircraft: "))
        assertTrue(h1.label.startsWith("Police aircraft overhead: "))
        assertEquals("Police aircraft overhead", org.tucsoncommunity.kokoho.util.Spoken.aircraft(h1, 300.0, 0.0))
        assertEquals("Police aircraft, 2 kilometers northeast", org.tucsoncommunity.kokoho.util.Spoken.aircraft(h1, 2000.0, 50.0))
        assertEquals(
            null,
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifyAircraftAgency(
                "UNITED STATES AIR FORCE", "N16TG", "GLIDER1", "Military / government aircraft nearby", type = "TG16", hex = "ae1234", speedKt = 65.0
            )
        )
        assertEquals(
            null,
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifyAircraftAgency(
                "ARIZONA ARMY NATIONAL GUARD", "20-2111", "R2111", "Government aircraft: National Guard", type = "UH72", hex = "ae5678", speedKt = 95.0
            )
        )
        assertEquals(
            null,
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifyAircraftAgency(
                "SOUTHWEST AIRLINES", "N834SW", "SWA123", null, type = "B738", hex = "ab1234", speedKt = 240.0
            )
        )
        val groundWithGeom = PoliceAircraft.parseFeed(
            """{"now":1,"aircraft":[{"hex":"a99999","flight":"N72PD","t":"H60","lat":32.11,"lon":-110.94,"alt_baro":"ground","alt_geom":2650,"gs":2.0}]}"""
        ).single()
        assertTrue(groundWithGeom.onGround)
        assertEquals(0, groundWithGeom.altitudeFt)
        assertTrue(PoliceAircraft.isGroundedOrParked(groundWithGeom))
        val motorglider = PoliceAircraft.Plane(
            hex = "a6692f", callsign = null, registration = "N512DG", type = "Motorglider",
            owner = null, lat = 32.1, lon = -111.0, altitudeFt = 5175, speedKt = 68.0,
            trackDeg = 180.0, military = true
        )
        assertNull(PoliceAircraft.classify(motorglider, registry, circling = false, distanceM = 4500.0))
        assertEquals(
            null,
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifyAircraftAgency(
                null, "N512DG", null, "Military / government aircraft nearby", type = "Motorglider", hex = "a6692f", speedKt = 68.0
            )
        )
        assertEquals(
            org.tucsoncommunity.kokoho.posture.KokohoAgency.DHS_AMO,
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifyAircraftAgency(
                "US CUSTOMS AND BORDER PROTECTION", "N123BP", "OMAHA1", "Police aircraft overhead: US Customs"
            )
        )
    }

    @Test
    fun loiterNeedsCirclesOverOneSpot() {
        val base = PoliceAircraft.parseFeed(feed)[0]
        val orbit = PoliceAircraft.LoiterTracker()
        var circling = false
        for (i in 0..24) { // a full turn every 4 minutes, a fix every 30 s, about 1 km around one spot
            val a = Math.toRadians(i * 45.0)
            val p = base.copy(trackDeg = (i * 45.0 + 90) % 360, lat = 10.10 + 0.009 * kotlin.math.cos(a), lon = -20.10 + 0.009 * kotlin.math.sin(a))
            circling = orbit.update(p, i * 30_000L)
        }
        assertTrue(circling)
        val straight = PoliceAircraft.LoiterTracker()
        var flagged = false
        for (i in 0..12) flagged = straight.update(base.copy(trackDeg = 10.0, lat = 10.10 + 0.02 * i), i * 60_000L)
        assertFalse(flagged)
    }

    @Test
    fun straightFlightWithAJumpyHeadingIsNotCircling() {
        val base = PoliceAircraft.parseFeed(feed)[0].copy(speedKt = 60.0)
        val t = PoliceAircraft.LoiterTracker()
        var flagged = false
        // Slow and straight, but the reported heading keeps stepping round (a bad heading source).
        for (i in 0..24) flagged = flagged || t.update(base.copy(trackDeg = (i * 100.0) % 360, lat = 10.10 + 0.0008 * i), i * 30_000L)
        assertFalse(flagged)
        // On the ground: taxiing turns don't count.
        val ground = PoliceAircraft.LoiterTracker()
        for (i in 0..24) {
            val a = Math.toRadians(i * 45.0)
            flagged = flagged || ground.update(base.copy(altitudeFt = 0, trackDeg = (i * 45.0 + 90) % 360,
                lat = 10.10 + 0.009 * kotlin.math.cos(a), lon = -20.10 + 0.009 * kotlin.math.sin(a)), i * 30_000L)
        }
        assertFalse(flagged)
    }
}
