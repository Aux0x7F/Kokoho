package org.tucsoncommunity.kokoho.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.WitnessReportRecord
import java.io.File

class ConvergedReportCatalogTest {

    private fun loadRepoCatalog(): KokohoReportCatalog.LoadedCatalog {
        val candidates = listOf(
            File("src/main/assets/kokoho_report_catalog.json"),
            File("app/src/main/assets/kokoho_report_catalog.json")
        )
        val file = candidates.firstOrNull { it.isFile }
        assertNotNull("kokoho_report_catalog.json must exist in assets", file)
        return KokohoReportCatalog.parseJson(file!!.readText(Charsets.UTF_8))
    }

    @Test
    fun catalogSuspicionDefaultsAndAffiliationSemanticsMatchContract() {
        val cat = loadRepoCatalog()
        assertEquals(5, cat.suspicionLevels.size)
        assertTrue(cat.aircraftCatalog.size >= 150)
        assertTrue(cat.vehicleCatalog.size >= 80)
        assertTrue(cat.droneCatalog.size >= 25)

        // Civilian, Commercial, Firefighter/EMS -> benign (-1.0)
        assertEquals(-1.0, KokohoReportCatalog.defaultSuspicionForPills(cat, listOf("Civilian")), 0.001)
        assertEquals(-1.0, KokohoReportCatalog.defaultSuspicionForPills(cat, listOf("Commercial")), 0.001)
        assertEquals(-1.0, KokohoReportCatalog.defaultSuspicionForPills(cat, listOf("Firefighter/EMS")), 0.001)
        assertTrue(KokohoReportCatalog.isBenignSelected(cat, listOf("Firefighter/EMS")))

        // Military -> +1.0 suspicious and NOT benign
        assertEquals(1.0, KokohoReportCatalog.defaultSuspicionForPills(cat, listOf("Military")), 0.001)
        assertTrue(KokohoReportCatalog.isMilitarySelected(cat, listOf("Military")))
        assertFalse(KokohoReportCatalog.isBenignSelected(cat, listOf("Military")))

        // Specific LE -> +1.0, broad parent -> +0.5
        assertEquals(1.0, KokohoReportCatalog.defaultSuspicionForPills(cat, listOf("DHS", "ICE")), 0.001)
        assertEquals(0.5, KokohoReportCatalog.defaultSuspicionForPills(cat, listOf("Local LE")), 0.001)
        assertEquals(0.0, KokohoReportCatalog.defaultSuspicionForPills(cat, emptyList()), 0.001)
    }

    @Test
    fun autocompleteIsEmptyUntilTypingAndResolvesParents() {
        val cat = loadRepoCatalog()
        assertTrue(
            "Autocomplete must return zero pills before typing starts",
            KokohoReportCatalog.searchCatalog(cat, "AIRCRAFT", "", "", "").isEmpty()
        )
        assertTrue(
            KokohoReportCatalog.searchCatalog(cat, "VEHICLE", "   ", "", "").isEmpty()
        )

        val airMatches = KokohoReportCatalog.searchCatalog(cat, "AIRCRAFT", "AS350", "", "")
        assertTrue(airMatches.any { it.make == "Airbus Helicopters" && it.icao == "AS50" })

        val caravanMatches = KokohoReportCatalog.searchCatalog(cat, "AIRCRAFT", "C208", "", "")
        assertTrue(caravanMatches.any { it.make == "Cessna" && it.model.contains("208") })

        val vehMatches = KokohoReportCatalog.searchCatalog(cat, "VEHICLE", "Tahoe", "", "")
        assertTrue(vehMatches.any { it.make == "Chevrolet" && it.model == "Tahoe" && it.version == "SUV" })

        val droneMatches = KokohoReportCatalog.searchCatalog(cat, "DRONE", "M30T", "", "")
        assertTrue(droneMatches.any { it.make == "DJI" && it.version == "M30T" })
    }

    @Test
    fun contextualAccessorySwitchingAndCoordsParserWork() {
        val cat = loadRepoCatalog()
        val civAcc = KokohoReportCatalog.accessoryTypesForPills(cat, listOf("Civilian"))
        val leAcc = KokohoReportCatalog.accessoryTypesForPills(cat, listOf("DHS", "CBP"))
        val milAcc = KokohoReportCatalog.accessoryTypesForPills(cat, listOf("Military"))
        assertTrue(civAcc.any { it.contains("Civilian", ignoreCase = true) })
        assertTrue(leAcc.any { it.contains("Fleet Router", ignoreCase = true) })
        assertTrue(milAcc.any { it.contains("Military", ignoreCase = true) })

        assertEquals(32.2226 to -110.9747, KokohoReportCatalog.parseCoordsText("32.2226, -110.9747"))
        assertNull(KokohoReportCatalog.parseCoordsText("Speedway & Campbell"))
    }

    @Test
    fun witnessSerializationIncludesNormalizedConvergedFields() {
        val rec = WitnessReportRecord(
            targetKey = "witness:test-1",
            agencyCode = "MILITARY",
            agencyPills = listOf("Military"),
            suspicionRating = 1.0,
            subjectKind = "AIRCRAFT",
            vehicleMake = "Airbus Helicopters",
            vehicleModel = "H125 / AS350",
            vehicleVersion = "AS350 B3e",
            icaoType = "AS50",
            customTags = listOf("FLIR turret"),
            locationMode = "CROSS_STREETS",
            location = "Speedway & Campbell"
        )
        val json = KokohoHubClient.serializeWitnessReportJson(rec, null)
        assertTrue(json.contains("\"suspicion_rating\":1.0"))
        assertTrue(json.contains("\"location_mode\":\"CROSS_STREETS\""))
        assertTrue(json.contains("\"vehicle_version\":\"AS350 B3e\""))
        assertTrue(json.contains("\"icao_type\":\"AS50\""))
        assertTrue(json.contains("\"FLIR turret\""))
        assertTrue(json.contains("\"agency_pills\":[\"Military\"]"))
    }
}
