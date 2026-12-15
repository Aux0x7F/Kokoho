package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.sdr.FreqNames
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import org.tucsoncommunity.kokoho.util.Units
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs
import kotlin.math.roundToInt
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.FleetOuiSig
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.WatchlistTier
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.InvestigativeMacPrefix
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.InvestigativeRfRange
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.BleTacticalKind
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.fleetOuis
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.investigativeWatchlists
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.ensureLoaded
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isDmAfbTrunkChannel
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchFrequency
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchCloseRangeFederalBand
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchPublicSafetyMobileUplink
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.lookupMacIntel
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.lookupAssignedMacBlock
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.canonicalTpmsFacetKey
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isOwnVehicleTpms
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.lookupVerifiedAgentTpms

/**
 * Wi-Fi/BLE MAC, OUI, SSID, drone, retail-filter, BLE tactical payload, companion-kit,
 * capability inference, and Tier-A/Tier-B investigative signal classification.
 */
object KokohoHardwareSignatures {
    /**
     * Maximum 802.11 Beacon TSF continuous uptime (48 hours, aligned with kokoho-graph PersistenceModel)
     * expected for a 24/7 patrol shift router or temporary battery/Pelican pole deployment before
     * classifying as fixed building infrastructure. Stationary commercial/office routers are still
     * caught earlier by FixedRouter multi-session familiarity and commercial/open-AP rules.
     */
    const val MAX_MOBILE_BEACON_UPTIME_MS = 48L * 3600_000L

    private val ROOM_OR_BUILDING_SSID_REGEX = Regex(
        "(?i)^\\s*(\\d{1,4}[A-Z]?|room\\s*\\d+.*|apt\\s*\\d+.*|unit\\s*\\d+A|suite\\s*\\d+.*|guest.*|lobby.*|staff.*)\\s*$"
    )

    private val IGNORED_INFRA_MAC_PREFIXES = listOf(
        "00:01:21:",    // WatchGuard Technologies commercial firewall/retail APs (e.g. "CBCAlohaMobile")
        "00:30:44:55:", // City of Tucson "rmat" Regional Metropolitan Arterial Traffic signal cabinets
        "10:56:CA:D1:", // GoEnergy commercial gas station fixed Peplink POS routers
        "10:56:CA:D4:", // GoEnergy commercial gas station fixed Peplink POS routers
        "10:56:CA:E5:", // GoEnergy commercial gas station fixed Peplink POS routers
        "10:56:CA:F5:", // GoEnergy commercial gas station fixed Peplink POS routers
        "10:56:CA:F6:", // GoEnergy commercial gas station fixed Peplink POS routers
        "00:0D:67:8B:", // Comcast Xfinity aerial strand-mounted Wi-Fi APs ("OutOfService" / "XFINITY")
        "88:4F:59:8E:", // City of Tucson fixed municipal building Cisco APs ("cotwifi" / "cotpublic")
        "88:4F:59:BB:", // City of Tucson fixed municipal building Cisco APs ("cotwifi" / "cotpublic")
        "88:9C:AD:B9:", // City of Tucson fixed municipal building Cisco APs ("cotwifi" / "cotpublic")
        "88:9C:AD:BD:", // City of Tucson fixed municipal building Cisco APs ("cotwifi" / "cotpublic")
        "AC:2A:A1:9D:", // City of Tucson fixed municipal building Cisco APs ("cotpublic" / "cot-iot")
        "04:F0:21:",    // Compex Systems highway light-pole / intersection V2X backhaul modules
        "00:40:29:",    // Compex Systems fixed wireless backhaul modules
        "00:80:48:",    // Compex Incorporated fixed wireless backhaul modules
        "EC:C5:7F:",    // Suzhou Pairlink smart-furniture BLE/Wi-Fi controllers (e.g. SOFA3544654BDEN)
        "24:B2:B9:"     // Flock Safety / Liteon ALPR cameras (collected in local DB, never shown on maps)
    )

    private val MUNICIPAL_TRAFFIC_OR_TRANSIT_SSID_REGEX = Regex(
        "(?i)^\\s*(rmat|cotwifi|cotpublic|cot-iot|SunTran.*|SunLink.*|CatTran.*|TD-Wi-?Fi|Veh\\s+\\d{2,4}(?:[-_ ]?(?:2\\.?4|5)g?)?|MimoSeries.*|SUSD-BUS.*|TUSD[-_ ].*|MUSD[-_ ].*|VAIL[-_ ].*|.*-BUS.*)\\s*$"
    )

    /** Fixed indoor branch/failover router SSIDs (NEVER R920/R980/R1900/IBR900/IBR1700, which are ruggedized IN-VEHICLE patrol routers!). */
    private val FIXED_BRANCH_ROUTER_MODEL_SSID_REGEX = Regex(
        "(?i)^\\s*(E10[0-9][A-Z]?-.*|E11[0-9][A-Z]?-.*|E30[0-9][A-Z]?-.*|E3000[A-Z]?-.*|IBR[236][05]0[A-Z]?-.*|S700-[0-9A-Za-z_-]*|G5-[0-9A-Za-z_-]*|CBA[78]50.*|W185[05].*|FX3100.*|FX4100.*|FX4200.*|Verizon[-_ ]?(?:M3100|MiFi|Jetpack).*|T-?Mobile[-_ ]?(?:Broadband|Home|5G|Hotspot|MiFi).*|Inseego.*|MiFi.*|AISMobile.*|MimoSeries.*)\\s*$"
    )

    /** Civilian carrier broadband / MiFi / Jetpack consumer hotspots (e.g. Sierra Wireless CC:93:4A "T-Mobile Broadband*"). */
    private val CONSUMER_CARRIER_BROADBAND_SSID_REGEX = Regex(
        "(?i)^\\s*(T-?Mobile[-_ ]?(?:Broadband|Home|5G|Hotspot|MiFi).*|Verizon[-_ ]?(?:Jetpack|MiFi|M3100|M2100|8800L).*|Inseego[-_ ]?.*|MiFi[-_ ]?.*)\\s*$"
    )

    fun isConsumerCarrierBroadbandHotspot(ssidOrName: String?, mac: String? = null): Boolean {
        val clean = ssidOrName?.trim().orEmpty()
        if (clean.isEmpty()) return false
        if (isExplicitAgencyOrTacticalSsid(clean, mac)) return false
        return CONSUMER_CARRIER_BROADBAND_SSID_REGEX.matches(clean)
    }

    /** Smart-furniture BLE/Wi-Fi names (e.g. Suzhou Pairlink motorized sofa controllers `SOFA3544654BDEN`). */
    private val SMART_FURNITURE_BLE_NAME_REGEX = Regex("(?i)\\bSOFA[0-9A-Z]{6,}\\b")

    /** Word-bounded Sierra Wireless / AirLink matcher so "Suzhou Pairlink" never matches "AirLink". */
    private val SIERRA_AIRLINK_REGEX = Regex("(?i)(?:\\bSierra\\s+Wireless\\b|\\bAirLink\\b)")

    /** Enterprise facility AP OUIs (Cisco Meraki, Aruba/HPE, Ruckus, Ubiquiti UniFi). */
    internal val ENTERPRISE_FACILITY_AP_OUIs = setOf(
        // Cisco Meraki
        "E4:55:A8", "00:18:0A", "AC:17:C8", "88:15:44", "0C:8D:DB", "34:56:FE",
        "68:3A:1E", "E0:CB:BC", "EA:CB:BC", "74:90:BC", "98:18:88", "E0:55:3D",
        // Aruba / HPE
        "00:0B:86", "24:DE:C6", "9C:1C:12", "D8:C7:C8", "AC:A3:1E", "20:4C:03",
        "80:8D:B7", "94:B4:0F",
        // Ruckus Wireless
        "00:13:92", "00:24:82", "58:93:96", "74:91:1A", "C4:10:8A", "EC:58:EA", "F0:B0:52",
        // Ubiquiti UniFi
        "74:AC:B9", "B4:FB:E4", "78:8A:20", "FC:EC:DA", "18:E8:29", "68:D7:9A",
        "E4:38:83", "D0:21:F9"
    )

    private val ENTERPRISE_FACILITY_VENDOR_REGEX = Regex(
        "(?i)\\b(?:Cisco\\s+Meraki|Meraki|Aruba|Ruckus|Ubiquiti|UniFi)\\b"
    )

    private val MAC_EXTRACT_REGEX = Regex("(?i)\\b([0-9A-F]{2}(?::[0-9A-F]{2}){5})\\b")

    /** KARR Auto Security (Directed Electronics) aftermarket dealership lot-management/car-alarm BLE modules (`QT <8hex>` / `DR <8hex>`). */
    internal val KARR_DEALER_BLE_ALARM_REGEX = Regex("^\\s*(DR|QT)\\s+[0-9A-Fa-f]{8}\\s*$")

    private val IGNORED_INFRA_OR_RETAIL_SSID_REGEX = Regex(
        "(?i)^\\s*(rmat|cotwifi|cotpublic|cot-iot|AMRED[-_ ]?(?:COLLECTIONS|RAPIDPASS|GUEST|LAN|.*)|CBCAloha.*|SunTran.*|SunLink.*|CatTran.*|TD-Wi-?Fi|Job\\s*Air\\s*CP|PPCSec|Veh\\s+\\d{2,4}(?:[-_ ]?(?:2\\.?4|5)g?)?|MimoSeries.*|Chill N NW|Tap4G.*|RAI-SIGNAGE.*|H&R Block.*|Saladandgo.*|McDonalds.*|McD[-_ ].*|Waystation.*|eBOS|CrystalMT|GoEnergy.*|HCI Mobile.*|MWMBackUp.*|AISMobile.*|Phone|Guys Win|Tucsonmemorials|Club Demonstration.*|TeslaWiFi.*|sscw_Store_WIFI.*|SBXL.*|Aloha_POS.*|Toast_POS.*|sc-RD.*-Maint|TrakkaStream.*|PEPLINK_[0-9A-Fa-f]{4}|E10[0-9][A-Z]?-.*|E11[0-9][A-Z]?-.*|E30[0-9][A-Z]?-.*|E3000[A-Z]?-.*|IBR[236][05]0[A-Z]?-.*|S700-[0-9A-Za-z_-]*|G5-[0-9A-Za-z_-]*|CBA[78]50.*|W185[05].*|FX3100.*|FX4100.*|FX4200.*|Verizon-M3100.*|Verizon-MiFi.*|Verizon Jetpack.*|Young Donut.*|ArmMan WiFi.*|NWAF.*|SUSD-BUS.*|TUSD[-_ ].*|MUSD[-_ ].*|VAIL[-_ ].*|.*-BUS.*|PioneerStore.*|WRANGLERS.*|OutOfService|XFINITY|xfinitywifi|CableWiFi)\\s*$"
    )

    /** Inseego / Novatel 5G FWA & MiFi OUIs widely deployed as Verizon/T-Mobile business broadband gateways. */
    internal val INSEEGO_FWA_OR_MIFI_OUIS = setOf(
        "00:15:FF", "18:EE:86", "28:80:A2", "78:0C:71", "E0:86:14"
    )

    /** Peplink / Pepwave OUIs: unmarked HSI/federal fleet deployments hide SSID (`""`), whereas commercial/RV/SOHO units broadcast cleartext SSIDs. */
    internal val PEPLINK_OUIS = setOf(
        "D4:13:F8", "10:56:CA", "00:11:6E", "6C:A3:D3", "00:1A:DD", "A8:C0:EA"
    )

    private val FIRE_SSID_REGEX = Regex("(?i)^(GMREPCR.*|TFDCP.*|KNOX|KNOX[-_ ]?(BOX|MED|WIFI|EKEY|KEY).*|\\s*(TFD_|TFD\\d+|TUCSON_?FIRE|NWFD.*|GRFD.*|GVFD.*|AVFD.*|OVFD.*|RMFD.*|PCFD.*|SVFD.*|RVFD.*|MTFD.*|PTFD.*))$")
    private val MOBILE_VEHICLE_ROUTER_SSID_REGEX = Regex("(?i)^\\s*(R1900|R920|R980|IBR900|IBR1700)-[0-9A-Za-z_-]+\\s*$")
    private val DEFAULT_ROUTER_MODEL_SSID_REGEX = Regex("(?i)^\\s*(IBR900|IBR1700|R920|R980|R1900)-[0-9A-Za-z_-]+\\s*$")
    private val FLEET_UNIT_SSID_REGEX = Regex("(?i)^\\s*(Unit|Car|SQD|K9|TAHOE|RAM|SUP)[\\s_-]*\\d+.*$")
    internal val MULTI_RADIO_ROUTER_OUIs = setOf(
        "00:30:44", "00:E0:1C",                                     // Cradlepoint / Ericsson Enterprise Wireless
        "D4:13:F8", "10:56:CA", "00:11:6E", "6C:A3:D3", "00:1A:DD", "A8:C0:EA", // Peplink / Pepwave
        "00:14:3E", "00:A0:D5", "28:A3:31", "50:13:9D", "64:CE:6E", // Sierra Wireless AirLink
        "84:DB:2F", "CC:93:4A", "00:16:C0",                         // Sierra Wireless / Semtech
        "00:15:FF", "18:EE:86", "28:80:A2", "78:0C:71", "E0:86:14", // Inseego / Novatel MiFi & Vehicle
        "00:40:9D", "00:1E:42", "00:18:0A", "E4:3E:D7"              // Digi International / Teltonika / Meraki
    )
    private val GENERIC_FLEET_ROUTER_OUIs = MULTI_RADIO_ROUTER_OUIs
    private val EXPLICIT_STRUCTURED_FEDERAL_SSID_REGEX = Regex(
        "(?i)(?:(?:^|[^A-Z0-9])(CBP[_-]|DHS[_-]|ICE_|ICE-ERO|ICE-TAC|HSI[_-]|FPS[_-])|\\b(USBP|CBP|DHS|HSI|FPS|BP[_-]\\d+)\\b)"
    )
    private val BARE_FEDERAL_SSID_REGEX = Regex("(?i)\\b(ICE|ERO|FED|BP)\\b")
    private val EXPLICIT_AGENCY_PREFIX_TOKENS = listOf(
        "CBP_", "CBP-", "DHS_", "DHS-", "ICE_", "ICE-ERO", "ICE-TAC", "HSI_", "HSI-", "FPS_", "FPS-", "TPD_", "PCSD_", "PCSD-"
    )
    private val EXPLICIT_AGENCY_SSID_PREFIX_REGEX = Regex(
        "(?i)(?:^|[^A-Z0-9])(CBP[_-]|DHS[_-]|ICE_|ICE-ERO|ICE-TAC|HSI[_-]|FPS[_-]|TPD_|PCSD_|PCSD-)"
    )
    private val FACILITY_SSID_REGEX = Regex(
        "(?i)^\\s*(CBP|DHS|ICE|HSI|FPS|TPD|PCSD|PCSO)[_-]?(HOME|GUEST(?:[_-]?[A-Z0-9]+)?|HQ|FACILITY|OFFICE|STATION|BLDG)\\s*$"
    )

    /** Confidently field-attested fixed agency facility / station / checkpoint NIC sub-blocks. */
    private val ATTESTED_FACILITY_SUBBLOCKS = listOf(
        "E4:55:A8:51:EF",
        "E4:55:A8:52:2C",
        "E6:55:B8:52:2C",
        "F6:55:A8:52:2C",
        "F6:55:B8:52:2C",
        "E4:55:A8:05:D2",
        "E4:55:A8:05:F6",
        "E2:55:A8:05:D2",
        "E2:55:A8:05:F6",
        "9C:05:D6:37:6D",
        "D8:B3:70:69:07",
        "74:90:BC:52:A4",
        "EA:CB:BC:8B:07"
    )

    /** Confidently field-attested NIC sub-blocks (> 24-bit) derived from multi-session Tucson telemetry. */
    private val ATTESTED_AGENCY_SUBBLOCKS = listOf(
        "00:30:44:74:",
        "00:30:44:6B:5F:",
        "9C:05:D6:37:6D:",
        "D8:B3:70:69:07:",
        "8C:1F:64:DF:0",
        "00:30:44:22:8",
        "00:30:44:22:9",
        "00:30:44:A2:E8:",
        "00:30:44:1D:46:",
        "40:ED:98:3",
        "D4:13:F8:61:29:",
        "D4:13:F8:0A:41:",
        "E4:55:A8:05:D2:",
        "E4:55:A8:05:F6:",
        "E2:55:A8:05:D2:",
        "E2:55:A8:05:F6:",
        "E4:55:A8:51:EF:",
        "E4:55:A8:52:2C:",
        "E6:55:B8:52:2C:",
        "F6:55:A8:52:2C:",
        "F6:55:B8:52:2C:",
        "74:90:BC:52:A4:",
        "EA:CB:BC:8B:07:",
        "00:30:44:B3:E7:",
        "00:30:44:9C:36:"
    )

    /** True when coordinates are unknown or lie inside the Pima / Greater Tucson regional bounding box. */
    fun inPimaTucsonRegion(lat: Double?, lon: Double?): Boolean {
        if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite()) return true
        return lat in 31.42..32.68 && lon in -113.35..-110.42
    }

    fun isAttestedFacilitySubblock(mac: String, lat: Double? = null, lon: Double? = null): Boolean {
        if (!inPimaTucsonRegion(lat, lon)) return false
        val rawNorm = normalizeMac(mac).removePrefix("HW:MAC:")
        val canon = canonicalHardwareOuiMac(rawNorm)
        return ATTESTED_FACILITY_SUBBLOCKS.any { pfx ->
            rawNorm.startsWith(pfx) || canon.startsWith(pfx)
        }
    }

    fun isFacilitySsid(ssid: String?): Boolean {
        val clean = ssid?.trim().orEmpty()
        return clean.isNotEmpty() && FACILITY_SSID_REGEX.matches(clean)
    }

    fun isFacilityCandidate(mac: String?, ssid: String?, lat: Double? = null, lon: Double? = null): Boolean {
        if (!mac.isNullOrBlank() && isAttestedFacilitySubblock(mac, lat, lon)) return true
        return isFacilitySsid(ssid)
    }

    fun isAttestedAgencySubblock(mac: String, lat: Double? = null, lon: Double? = null): Boolean {
        if (!inPimaTucsonRegion(lat, lon)) return false
        val rawNorm = normalizeMac(mac).removePrefix("HW:MAC:")
        val canon = canonicalHardwareOuiMac(rawNorm)
        return isAttestedFacilitySubblock(rawNorm, lat, lon) ||
            ATTESTED_AGENCY_SUBBLOCKS.any { rawNorm.startsWith(it) || canon.startsWith(it) }
    }

    fun isMobileVehicleRouterModelSsid(ssid: String?): Boolean =
        !ssid.isNullOrBlank() && MOBILE_VEHICLE_ROUTER_SSID_REGEX.matches(ssid.trim())

    /**
     * Maps locally-administered virtual BSSIDs (e.g. `06:30:44:74:AB:83` `PCSD-Vehicle`,
     * `D6:13:F8:7F:C6:48` `Guys Win`, or Cisco Meraki virtual VAPs `E6:55:B8`, `F6:55:A8`, `F6:55:B8`,
     * `E2:55:A8`) back to their physical hardware OUI (`00:30:44`, `D4:13:F8`, `E4:55:A8`)
     * so secondary/5GHz/guest VAPs group with their primary physical radio.
     */
    fun canonicalHardwareOuiMac(raw: String): String {
        val norm = normalizeMac(raw)
        if (norm.length != 17) return norm
        val tail = norm.substring(2) // ":BB:CC:DD:EE:FF"
        val nicTail = norm.substring(8) // ":DD:EE:FF"
        val prefix8 = norm.take(8)
        return when (prefix8) {
            "02:30:44", "06:30:44", "0A:30:44", "0E:30:44" -> "00$tail"
            "D2:13:F8", "D6:13:F8" -> "D4$tail"
            "12:56:CA", "16:56:CA" -> "10$tail"
            "02:11:6E", "06:11:6E" -> "00$tail"
            "6E:A3:D3", "6A:A3:D3" -> "6C$tail"
            "02:14:3E", "06:14:3E" -> "00$tail"
            "02:A0:D5", "06:A0:D5" -> "00$tail"
            "02:18:0A", "06:18:0A" -> "00$tail"
            "02:1E:42", "06:1E:42" -> "00$tail"
            "02:40:9D", "06:40:9D" -> "00$tail"
            "E2:3E:D7", "E6:3E:D7" -> "E4$tail"
            "02:E0:1C", "06:E0:1C" -> "00$tail"
            // Cisco Meraki E4:55:A8 derived virtual VAPs (E2/E6/F4/F6:55:A8/B8)
            "E2:55:A8", "E6:55:A8", "E6:55:B8", "F6:55:A8", "F6:55:B8",
            "E4:55:B8", "F4:55:A8", "F4:55:B8" -> "E4:55:A8$nicTail"
            else -> norm
        }
    }

    /** Returns true when [mac] or [vendorOrText] identifies an enterprise facility AP (Cisco Meraki, Aruba, Ruckus, UniFi). */
    fun isEnterpriseFacilityAp(mac: String?, vendorOrText: String? = null): Boolean {
        if (!mac.isNullOrBlank()) {
            val rawNorm = normalizeMac(mac).removePrefix("HW:MAC:")
            val canon = canonicalHardwareOuiMac(rawNorm)
            if (canon.length >= 8 && canon.take(8) in ENTERPRISE_FACILITY_AP_OUIs) return true
            if (rawNorm.length >= 8 && rawNorm.take(8) in ENTERPRISE_FACILITY_AP_OUIs) return true
        }
        val text = vendorOrText?.trim().orEmpty()
        if (text.isNotEmpty() && ENTERPRISE_FACILITY_VENDOR_REGEX.containsMatchIn(text)) {
            return true
        }
        return false
    }

    /** Scans [text] for any embedded MAC address belonging to an enterprise facility AP OUI (including Meraki VAPs). */
    fun containsEnterpriseFacilityApMac(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        if (ENTERPRISE_FACILITY_VENDOR_REGEX.containsMatchIn(text)) return true
        for (m in MAC_EXTRACT_REGEX.findAll(text)) {
            if (isEnterpriseFacilityAp(m.groupValues[1], null)) return true
        }
        return false
    }

    /**
     * Returns true when [mac] belongs to a known multi-radio fleet router OUI ([MULTI_RADIO_ROUTER_OUIs]),
     * curated `fleetOuis` entry, or field-attested agency subblock.
     */
    internal fun isFleetRouterOui(mac: String?): Boolean {
        if (mac.isNullOrBlank()) return false
        val rawNorm = normalizeMac(mac).removePrefix("HW:MAC:")
        val canon = canonicalHardwareOuiMac(rawNorm)
        if (canon.length >= 8 && canon.take(8) in MULTI_RADIO_ROUTER_OUIs) return true
        if (rawNorm.length >= 8 && rawNorm.take(8) in MULTI_RADIO_ROUTER_OUIs) return true
        if (isAttestedAgencySubblock(rawNorm)) return true
        return fleetOuis.any { sig ->
            val pfx = sig.prefix.trim().uppercase(java.util.Locale.US)
            pfx.isNotEmpty() && (rawNorm.startsWith(pfx) || canon.startsWith(pfx))
        }
    }

    private fun matchesFederalSsidForMac(cleanSsid: String, mac: String?): Boolean {
        if (cleanSsid.isEmpty()) return false
        if (KokohoOntologyCatalog.matchesCommercialDisconfirmKeyword(cleanSsid)) return false
        if (EXPLICIT_STRUCTURED_FEDERAL_SSID_REGEX.containsMatchIn(cleanSsid)) return true
        return isFleetRouterOui(mac) && BARE_FEDERAL_SSID_REGEX.containsMatchIn(cleanSsid)
    }

    /**
     * Returns true when [ssid] explicitly identifies a Law Enforcement, Sheriff, Fire, Federal, or Fleet Unit
     * vehicle/tactical/facility asset (which always overrides generic router suppression).
     * Commercial disconfirm phrases (e.g. "Thrifty ice cream") never match, and bare `\b(ICE|ERO|FED|BP)\b`
     * only matches on a known fleet router OUI.
     */
    fun isExplicitAgencyOrTacticalSsid(ssid: String?, mac: String? = null): Boolean {
        val clean = ssid?.trim().orEmpty()
        if (clean.isEmpty()) return false
        if (isFacilitySsid(clean) || FIRE_SSID_REGEX.matches(clean)) return true
        if (KokohoOntologyCatalog.matchesCommercialDisconfirmKeyword(clean)) return false
        if (EXPLICIT_AGENCY_PREFIX_TOKENS.any { clean.startsWith(it, ignoreCase = true) } ||
            EXPLICIT_AGENCY_SSID_PREFIX_REGEX.containsMatchIn(clean)
        ) {
            return true
        }
        return matchesFederalSsidForMac(clean, mac) ||
            LAW_ENFORCEMENT_SSID_REGEX.containsMatchIn(clean) ||
            SHERIFF_SSID_REGEX.containsMatchIn(clean) ||
            FIRE_SSID_REGEX.matches(clean) ||
            FLEET_UNIT_SSID_REGEX.matches(clean)
    }

    /**
     * Returns true when 802.11 beacon capabilities advertise an unencrypted Open `[ESS]` network
     * (typical of commercial guest portals like `Guys Win`, municipal `cotwifi`, etc., and never used on tactical vehicle routers).
     */
    fun isOpenPublicWifiCapabilities(capabilities: String?): Boolean {
        val cap = capabilities?.uppercase().orEmpty()
        if (!cap.contains("[ESS]")) return false
        return !cap.contains("WPA") && !cap.contains("RSN") && !cap.contains("WEP") && !cap.contains("SAE") && !cap.contains("OWE")
    }

    fun isMunicipalTrafficCabinetOrTransit(mac: String, ssidOrName: String?): Boolean {
        val normMac = normalizeMac(mac)
        if (IGNORED_INFRA_MAC_PREFIXES.any { normMac.startsWith(it) }) return true
        val ssid = ssidOrName?.trim().orEmpty()
        return ssid.isNotEmpty() && MUNICIPAL_TRAFFIC_OR_TRANSIT_SSID_REGEX.matches(ssid)
    }

    fun isFixedBranchRouterModelSsid(ssidOrName: String?): Boolean {
        val ssid = ssidOrName?.trim().orEmpty()
        return ssid.isNotEmpty() && FIXED_BRANCH_ROUTER_MODEL_SSID_REGEX.matches(ssid)
    }

    /**
     * Principled multi-BSSID hardware-group filter derived from field telemetry (`known_devices` + `device_details`):
     * Evaluates all sibling VAPs belonging to the same physical router (`routerRadioGroupKey(mac)`) together.
     * - If ANY sibling broadcasts an explicit agency/tactical SSID or belongs to an attested agency/facility sub-block,
     *   returns `false` (never suppress).
     * - Otherwise returns `true` (suppress from threats/alerts while still collecting in DB) if ANY sibling exhibits:
     *   1. Municipal traffic cabinet / transit / fixed branch router model / retail SSID (`isIgnoredInfrastructureOrRetail`)
     *   2. Continuous 802.11 Beacon TSF uptime > 16 hours (`MAX_MOBILE_BEACON_UPTIME_MS`)
     *   3. Unencrypted Open `[ESS]` public/guest Wi-Fi VAP (`isOpenPublicWifiCapabilities`)
     *   4. Multi-session stationary router familiarity (`isStaticBaselineRouter`)
     */
    fun isFixedRoomOrBuildingWifiAp(snap: org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot): Boolean {
        val wifi = snap.advert?.wifi ?: return false
        if (wifi.client) return false
        val ssid = snap.name?.trim().orEmpty()
        if (isExplicitAgencyOrTacticalSsid(ssid, snap.mac) || isAttestedAgencySubblock(snap.mac)) return false
        val upSince = snap.upSince ?: wifi.upSince
        if (upSince != null && snap.lastSeen > upSince && (snap.lastSeen - upSince) > MAX_MOBILE_BEACON_UPTIME_MS) {
            return true
        }
        val capUp = wifi.capabilities.uppercase()
        if (capUp.contains("[ESS]")) {
            if (ssid.isNotEmpty() && isOpenPublicWifiCapabilities(capUp)) return true
            if (capUp.contains("TKIP")) return true
            if (ssid.isNotEmpty() && ROOM_OR_BUILDING_SSID_REGEX.matches(ssid)) return true
            val normMac = normalizeMac(snap.mac)
            if (CITATION_PRINTER_OUIs.any { normMac.startsWith(it) } &&
                !ssid.startsWith("DIRECT-", ignoreCase = true) &&
                !ZEBRA_PRINTER_REGEX.containsMatchIn(ssid)
            ) {
                return true
            }
        }
        return false
    }

    fun isStationaryOrCommercialRouterGroup(
        groupSnapshots: List<org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot>,
        context: Context? = null
    ): Boolean {
        if (groupSnapshots.isEmpty()) return false
        if (groupSnapshots.any { isExplicitAgencyOrTacticalSsid(it.name, it.mac) || isAttestedAgencySubblock(it.mac) }) {
            return false
        }
        for (s in groupSnapshots) {
            if (isIgnoredInfrastructureOrRetail(s.mac, s.name, s.vendor)) return true
            if (isFixedRoomOrBuildingWifiAp(s)) return true
            val upSince = s.upSince ?: s.advert?.wifi?.upSince
            if (upSince != null && s.lastSeen > upSince && (s.lastSeen - upSince) > MAX_MOBILE_BEACON_UPTIME_MS) {
                return true
            }
            val wifi = s.advert?.wifi
            if (wifi != null && !wifi.client && (
                (!s.name.isNullOrBlank() && isOpenPublicWifiCapabilities(wifi.capabilities)) ||
                    org.tucsoncommunity.kokoho.detect.FixedRouter.isBranchDefaultOrOpenRouter(s.name, wifi.capabilities)
                )
            ) {
                return true
            }
            val pos = s.lastPosition ?: s.place
            if (isStaticBaselineRouter(context, s.mac, pos?.lat, pos?.lon)) {
                return true
            }
        }
        return false
    }

    /**
     * Returns true when [mac] matches a multi-agency cellular router OUI (Cradlepoint/Sierra/Peplink/Digi/Meraki)
     * without an explicit federal/agency SSID or explicit field-attested agency NIC sub-block (e.g. `00:30:44:74` PCSD-Vehicle).
     */
    fun isGenericUnmarkedFleetRouter(mac: String, ssid: String?): Boolean {
        if (isAttestedAgencySubblock(mac)) return false
        val canon = canonicalHardwareOuiMac(mac)
        val prefix = canon.take(8)
        if (prefix !in GENERIC_FLEET_ROUTER_OUIs) return false
        val clean = ssid?.trim().orEmpty()
        if (clean.isEmpty()) return true
        if (isExplicitAgencyOrTacticalSsid(clean, mac)) return false
        return true
    }

    private val HEX_CHARS = "0123456789ABCDEF"

    private fun hexDigitVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }

    /** Zero-allocation fast path when [raw] is already canonical `AA:BB:CC:DD:EE:FF`. */
    fun normalizeMac(raw: String): String {
        if (raw.length == 17 &&
            raw[2] == ':' && raw[5] == ':' && raw[8] == ':' && raw[11] == ':' && raw[14] == ':'
        ) {
            var alreadyUpper = true
            var validHex = true
            for (i in 0 until 17) {
                if (i == 2 || i == 5 || i == 8 || i == 11 || i == 14) continue
                val c = raw[i]
                if (c in '0'..'9' || c in 'A'..'F') continue
                if (c in 'a'..'f') {
                    alreadyUpper = false
                } else {
                    validHex = false
                    break
                }
            }
            if (validHex) {
                if (alreadyUpper) return raw
                val buf = CharArray(17)
                for (i in 0 until 17) {
                    val c = raw[i]
                    buf[i] = if (c in 'a'..'f') (c - 32) else c
                }
                return String(buf)
            }
        }
        val trimmed = raw.trim()
        if (trimmed.length == 17 &&
            trimmed[2] == ':' && trimmed[5] == ':' && trimmed[8] == ':' && trimmed[11] == ':' && trimmed[14] == ':'
        ) {
            val buf = CharArray(17)
            var ok = true
            for (i in 0 until 17) {
                val c = trimmed[i]
                if (i == 2 || i == 5 || i == 8 || i == 11 || i == 14) {
                    buf[i] = ':'
                } else if (c in '0'..'9' || c in 'A'..'F') {
                    buf[i] = c
                } else if (c in 'a'..'f') {
                    buf[i] = c - 32
                } else {
                    ok = false
                    break
                }
            }
            if (ok) return String(buf)
        }
        val hexBuf = CharArray(12)
        var count = 0
        for (i in trimmed.indices) {
            val c = trimmed[i]
            val up = when (c) {
                in '0'..'9', in 'A'..'F' -> c
                in 'a'..'f' -> c - 32
                else -> continue
            }
            if (count < 12) hexBuf[count] = up
            count++
        }
        if (count == 12) {
            val out = CharArray(17)
            var src = 0
            var dst = 0
            while (src < 12) {
                if (src > 0) out[dst++] = ':'
                out[dst++] = hexBuf[src++]
                out[dst++] = hexBuf[src++]
            }
            return String(out)
        }
        return trimmed.uppercase(java.util.Locale.US)
    }

    /**
     * Collapses dual-band and locally-administered virtual BSSIDs belonging to the same physical fleet router radio:
     *  - Cradlepoint (`00:30:44:` and `06:30:44:` canonicalized to `00:30:44:`) masks final byte `& 0xF0` (`/44`),
     *    unifying `:36..:39` (`IBR1700-d36`) into `00:30:44:74:AD:30`.
     *  - Other multi-radio fleet router OUIs (`D4:13:F8`, `10:56:CA`, etc.) mask final byte `& 0xF8` (`/45`).
     */
    fun routerRadioGroupKey(mac: String): String {
        val norm = canonicalHardwareOuiMac(mac)
        if (norm.length != 17 || norm[2] != ':' || norm[5] != ':' || norm[8] != ':' || norm[11] != ':' || norm[14] != ':') {
            return norm
        }
        val oui = norm.substring(0, 8)
        if (oui in MULTI_RADIO_ROUTER_OUIs) {
            val hi = hexDigitVal(norm[15])
            val lo = hexDigitVal(norm[16])
            if (hi >= 0 && lo >= 0) {
                val last = (hi shl 4) or lo
                val mask = if (oui == "00:30:44") 0xF0 else 0xF8
                val masked = last and mask
                val mHi = HEX_CHARS[(masked ushr 4) and 0x0F]
                val mLo = HEX_CHARS[masked and 0x0F]
                if (norm[15] == mHi && norm[16] == mLo) return norm
                val buf = norm.toCharArray()
                buf[15] = mHi
                buf[16] = mLo
                return String(buf)
            }
        }
        return norm
    }

    /**
     * Parses a canonicalized fleet router MAC into `(oui, u48)` for arithmetic sibling-band comparison.
     * Clears the locally-administered / multi-BSSID virtual-AP bit (`0x02`) via [canonicalHardwareOuiMac].
     */
    fun parseEffectiveFleetMacU48(mac: String): Pair<String, Long>? {
        val raw = normalizeMac(mac).removePrefix("HW:MAC:")
        val norm = canonicalHardwareOuiMac(raw)
        if (norm.length != 17 || norm[2] != ':' || norm[5] != ':' || norm[8] != ':' || norm[11] != ':' || norm[14] != ':') {
            return null
        }
        val oui = norm.substring(0, 8)
        if (oui !in MULTI_RADIO_ROUTER_OUIs) return null
        var acc = 0L
        for (idx in intArrayOf(0, 1, 3, 4, 6, 7, 9, 10, 12, 13, 15, 16)) {
            val d = hexDigitVal(norm[idx])
            if (d < 0) return null
            acc = (acc shl 4) or d.toLong()
        }
        return oui to acc
    }

    /**
     * Returns true when two multi-radio fleet router BSSIDs belong to the same physical router chassis,
     * handling Cradlepoint IBR1700/R1900 2.4 GHz + 5 GHz nibble rollovers (e.g. `:AF` / `:B1`, `:CF` / `:D1`,
     * `:DF` / `:E1`, numeric 48-bit MAC distance `<= 4` on the same fleet router OUI).
     */
    fun sameMultiRadioFleetChassis(macA: String, macB: String): Boolean {
        if (routerRadioGroupKey(macA) == routerRadioGroupKey(macB)) return true
        val (ouiA, uA) = parseEffectiveFleetMacU48(macA) ?: return false
        val (ouiB, uB) = parseEffectiveFleetMacU48(macB) ?: return false
        return ouiA == ouiB && abs(uA - uB) <= 4L
    }

    fun isLowConfidenceDefaultRouterSsid(ssid: String?): Boolean =
        !ssid.isNullOrBlank() && DEFAULT_ROUTER_MODEL_SSID_REGEX.matches(ssid.trim())

    fun isHighValueUnitSsid(ssid: String?): Boolean =
        !ssid.isNullOrBlank() && FLEET_UNIT_SSID_REGEX.matches(ssid.trim())

    /**
     * Returns true if a device/entity is a Flock / ALPR camera (which may be collected in the
     * local database to improve third-party services, but must never appear on any map).
     */
    fun isFlockCamera(macOrKey: String?, labelOrName: String?): Boolean {
        val m = macOrKey?.trim()?.uppercase().orEmpty()
        if (m.startsWith("24:B2:B9") || m.contains("24:B2:B9")) return true
        val txt = labelOrName?.trim().orEmpty()
        if (txt.contains("Flock", ignoreCase = true) ||
            txt.contains("ALPR", ignoreCase = true) ||
            txt.contains("LPR Optical", ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    private val DJI_ALL_OUIS = setOf(
        "20:1F:55", "60:60:1F", "34:D2:62", "48:1C:B9", "E4:7A:2C", "58:B8:58", "04:A8:5A",
        "8C:58:23", "0C:9A:E6", "88:29:85", "4C:43:F6", "9C:5A:8A", "EC:72:F7", "34:91:F0"
    )

    private val DJI_CONSUMER_NON_ENTERPRISE_24BIT_OUIS = setOf(
        "20:1F:55", "0C:9A:E6", "8C:58:23", "E4:7A:2C", "88:29:85", "58:B8:58", "4C:43:F6"
    )

    private val DJI_CONSUMER_HANDHELD_NAME_REGEX = Regex(
        "(?i)(?:^|\\b)(?:dji[-_ ]?)?(?:osmo(?:[-_ ]?(?:action|pocket|mobile|nano|360|\\d)\\w*|\\b)|om[-_ ]?(?:\\d|se)\\b\\w*|rs[-_ ]?\\d\\w*|ronin\\w*|dji[-_ ]?mic\\w*|mic[-_ ]?(?:mini|[123])\\w*)(?:\\b|$)"
    )

    private val DJI_SHORT_MIC_NAME_REGEX = Regex("(?i)^mic(?:[-_ ]|[0-9]|$)")

    /**
     * Returns true when a MAC / SSID / BLE name belongs to DJI consumer handheld cameras, gimbals,
     * or wireless microphones (`OsmoAction*`, `OsmoPocket*`, `OsmoMobile*`, `OM *`, `RS *`, `Ronin*`,
     * `DJI Mic*`, or DJI Osmo Technology OUI `20:1F:55`).
     */
    fun isDjiConsumerHandheld(mac: String?, ssidOrName: String?, vendor: String? = null): Boolean {
        val rawNorm = mac?.let { normalizeMac(it) }.orEmpty()
        val canonNorm = if (rawNorm.isNotEmpty()) canonicalHardwareOuiMac(rawNorm) else ""
        if (rawNorm.startsWith("20:1F:55") || canonNorm.startsWith("20:1F:55")) return true
        val vend = vendor?.trim().orEmpty()
        if (vend.contains("DJI Osmo", ignoreCase = true)) return true
        val name = ssidOrName?.trim().orEmpty()
        if (name.isEmpty()) return false
        if (DJI_CONSUMER_HANDHELD_NAME_REGEX.containsMatchIn(name)) return true
        val isDjiOui = (rawNorm.length >= 8 && rawNorm.take(8) in DJI_ALL_OUIS) ||
            (canonNorm.length >= 8 && canonNorm.take(8) in DJI_ALL_OUIS) ||
            vend.contains("DJI", ignoreCase = true)
        if (isDjiOui && DJI_SHORT_MIC_NAME_REGEX.containsMatchIn(name)) return true
        return false
    }

    /**
     * Returns true if a MAC / SSID belongs to fixed non-Flock highway/traffic infrastructure,
     * Compex light-pole backhaul (`MimoSeries*`), Axon Networks consumer ISP home routers (`00:58:28`),
     * fixed Cradlepoint/Inseego branch routers (`IBR600C-*`, `E100-*`), DJI consumer handhelds, or known retail POS backup Wi-Fi.
     */
    fun isNonFlockIgnoredInfraOrRetail(mac: String, ssidOrName: String?, vendor: String? = null): Boolean {
        val effectiveName = ssidOrName?.trim()?.takeIf { it.isNotEmpty() }
            ?: org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(mac)
        val vendLow = vendor?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        val effNameLow = effectiveName?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        if (vendLow.contains("pairlink") || effNameLow.contains("pairlink")) return true
        if (!effectiveName.isNullOrBlank() && SMART_FURNITURE_BLE_NAME_REGEX.containsMatchIn(effectiveName)) return true
        if (isRetailStoreBleOrWifiName(effectiveName)) return true
        if (isDesktopOrRetailZebraPrinter(effectiveName, vendor)) return true
        val normMac = normalizeMac(mac)
        val canonPrefix = canonicalHardwareOuiMac(normMac).take(8)
        if (!effectiveName.isNullOrBlank() && FIRE_SSID_REGEX.matches(effectiveName.trim())) return false
        if (!isFacilityCandidate(normMac, effectiveName) &&
            KokohoOntologyCatalog.matchesCommercialDisconfirmKeyword(effectiveName)
        ) {
            val lowName = effectiveName?.trim()?.lowercase(java.util.Locale.US).orEmpty()
            val guestOnlyOnFleetRouter = canonPrefix in MULTI_RADIO_ROUTER_OUIs &&
                KokohoOntologyCatalog.commercialDisconfirmKeywords()
                    .filter { kw -> kw.isNotEmpty() && lowName.contains(kw) }
                    .all { it == "guest" }
            if (!guestOnlyOnFleetRouter) return true
        }
        if (isExplicitAgencyOrTacticalSsid(effectiveName, mac)) return false
        val nameLow = effectiveName?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        if (nameLow.isNotEmpty() && AUTEL_AUTOMOTIVE_DISCONFIRM_KEYWORDS.any { nameLow.contains(it) }) return true
        if (isDjiConsumerHandheld(mac, effectiveName, vendor)) return true
        if (isAxonNetworksConsumerRouter(mac, effectiveName, vendor)) return true
        if (IGNORED_INFRA_MAC_PREFIXES.any { it != "24:B2:B9:" && normMac.startsWith(it) }) return true
        val ssid = effectiveName?.trim().orEmpty()
        if (isConsumerCarrierBroadbandHotspot(ssid, normMac)) return true
        if (isAttestedAgencySubblock(normMac) && ssid.startsWith("PEPLINK_", ignoreCase = true)) {
            return false
        }
        if (ssid.isNotEmpty() && (KARR_DEALER_BLE_ALARM_REGEX.matches(ssid) || IGNORED_INFRA_OR_RETAIL_SSID_REGEX.matches(ssid))) return true
        // Custom-named Inseego 5G FWA business gateways (e.g. "CrystalMT") are commercial internet modems unless explicitly tactical/fleet-named.
        if (canonPrefix in INSEEGO_FWA_OR_MIFI_OUIS &&
            ssid.isNotEmpty() &&
            !isMobileVehicleRouterModelSsid(ssid)
        ) {
            return true
        }
        // Commercial/RV/SOHO/utility Peplink routers with cleartext non-tactical SSIDs (e.g. "TrakkaStream", "sc-RD3147-Maint", "PEPLINK_3BE0")
        // are suppressed unless on an attested agency subblock or broadcasting an explicit tactical/mobile-router SSID.
        if (canonPrefix in PEPLINK_OUIS &&
            ssid.isNotEmpty() &&
            !isAttestedAgencySubblock(normMac) &&
            !isMobileVehicleRouterModelSsid(ssid)
        ) {
            return true
        }
        return false
    }

    /**
     * Returns true if a MAC / SSID belongs to a known municipal traffic-signal cabinet (`"rmat"`),
     * intersection V2X bridge, ambulance ePCR, Flock camera, DJI consumer handheld, or fixed commercial/retail POS backup router.
     */
    fun isIgnoredInfrastructureOrRetail(mac: String, ssidOrName: String?, vendor: String? = null): Boolean {
        val rawNorm = normalizeMac(mac)
        val cleanSsid = ssidOrName?.trim().orEmpty()
        val effKeySsid = cleanSsid.ifEmpty {
            org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(rawNorm).orEmpty()
        }
        val cleanVendor = vendor?.trim().orEmpty()
        val memoKey = "$rawNorm|$effKeySsid|$cleanVendor"
        ignoredInfraMemo[memoKey]?.let { return it }
        val computed = isFlockCamera(rawNorm, ssidOrName) || isNonFlockIgnoredInfraOrRetail(rawNorm, ssidOrName, vendor)
        if (ignoredInfraMemo.size > 4096) ignoredInfraMemo.clear()
        ignoredInfraMemo[memoKey] = computed
        return computed
    }

    private val TIER_B_INVESTIGATIVE_24BIT_OUIS = setOf(
        "00:18:0A", "00:1E:42", "E4:3E:D7", "00:0C:42", "74:AC:B9", "B4:FB:E4", "DC:A6:32"
    )

    fun isTierBInvestigativeOuiOnly(mac: String): Boolean {
        val rawNorm = normalizeMac(mac)
        val canonNorm = canonicalHardwareOuiMac(rawNorm)
        if (rawNorm.length >= 8 && rawNorm.take(8) in TIER_B_INVESTIGATIVE_24BIT_OUIS) return true
        if (canonNorm.length >= 8 && canonNorm.take(8) in TIER_B_INVESTIGATIVE_24BIT_OUIS) return true
        return investigativeWatchlists.macPrefixes.any { entry ->
            val pfx = entry.prefix.trim().uppercase()
            pfx.isNotEmpty() && (rawNorm.startsWith(pfx) || canonNorm.startsWith(pfx))
        }
    }

    private val CURATED_ATTESTED_SUBBLOCK_FALLBACKS = listOf(
        FleetOuiSig("00:30:44:74", "COUNTY_SHERIFF", "Pima County Sheriff Fleet Router (IBR1700 / PCSD-Vehicle)", 92),
        FleetOuiSig("00:30:44:6B:5F", "CITY_POLICE", "Patrol Fleet 5G Vehicle Router (Cradlepoint R920)", 86),
        FleetOuiSig("9C:05:D6:37:6D", "CITY_POLICE", "Tucson PD Anti-Gang Tactical AP", 92),
        FleetOuiSig("D8:B3:70:69:07", "CITY_POLICE", "Tucson PD Anti-Gang Tactical AP", 92),
        FleetOuiSig("8C:1F:64:DF:0", "CITY_POLICE", "Cyberkar Patrol Vehicle Integrated MDT/Router", 90),
        FleetOuiSig("00:30:44:22:8", "FIRE", "Tucson Fire Fleet Router / Knox eKey (IBR1700 / TFDCP)", 90),
        FleetOuiSig("00:30:44:22:9", "FIRE", "Tucson Fire Fleet Router / Knox eKey (IBR1700 / TFDCP)", 90),
        FleetOuiSig("00:30:44:A2:E8", "FIRE", "Tucson Fire Fleet Router (TFDCP / KNOX)", 90),
        FleetOuiSig("00:30:44:1D:46", "FIRE", "Avra Valley Fire District Fleet Router (AVFD)", 90),
        FleetOuiSig("40:ED:98:3", "FIRE", "Knox Company Fire Apparatus / MedVault eKey", 88),
        FleetOuiSig("D4:13:F8:61:29", "DHS_HSI", "DHS HSI Unmarked Tactical Peplink Router (Unit 20)", 90),
        FleetOuiSig("D4:13:F8:0A:41", "DHS_HSI", "DHS HSI Unmarked Mobile Peplink Router", 88),
        FleetOuiSig("E4:55:A8:05:D2", "DHS_HSI", "DHS HSI Arizona Tactical / Facility AP", 92),
        FleetOuiSig("E4:55:A8:05:F6", "DHS_HSI", "DHS HSI Arizona Tactical / Facility AP", 92),
        FleetOuiSig("E2:55:A8:05:D2", "DHS_HSI", "DHS HSI Arizona Tactical / Facility AP", 92),
        FleetOuiSig("E2:55:A8:05:F6", "DHS_HSI", "DHS HSI Arizona Tactical / Facility AP", 92),
        FleetOuiSig("E4:55:A8:51:EF", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("E4:55:A8:52:2C", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("E6:55:B8:52:2C", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("F6:55:A8:52:2C", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("F6:55:B8:52:2C", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("74:90:BC:52:A4", "DHS_CBP", "DHS CBP Tucson Facility AP (CBP_Home)", 92),
        FleetOuiSig("EA:CB:BC:8B:07", "DHS_CBP", "DHS CBP Tucson Facility Guest AP (CBP_GUEST_M)", 90),
        FleetOuiSig("00:30:44:B3:E7", "DHS_CBP", "DHS CBP Hidden Fleet Cradlepoint Router (WPA3)", 88),
        FleetOuiSig("00:30:44:9C:36", "DHS_CBP", "DHS CBP Hidden Fleet Cradlepoint Router", 86)
    )

    @Volatile
    private var cachedSpecificCuratedPool: List<FleetOuiSig>? = null
    @Volatile
    private var cachedUpperFleetOuis: List<Pair<String, FleetOuiSig>>? = null

    private val NO_OUI_MATCH = FleetOuiSig("", "UNKNOWN", "", 0)
    private val NO_SSID_MATCH = KokohoAgency.UNKNOWN to ""
    private val ignoredInfraMemo = java.util.concurrent.ConcurrentHashMap<String, Boolean>(1024)
    private val matchOuiMemo = java.util.concurrent.ConcurrentHashMap<String, FleetOuiSig>(1024)
    private val matchOuiOrSsidMemo = java.util.concurrent.ConcurrentHashMap<String, Pair<KokohoAgency, String>>(1024)

    fun invalidateSignatureMemoCaches() {
        cachedSpecificCuratedPool = null
        cachedUpperFleetOuis = null
        ignoredInfraMemo.clear()
        matchOuiMemo.clear()
        matchOuiOrSsidMemo.clear()
    }

    private fun ensureCompiledOuiPools(): Pair<List<FleetOuiSig>, List<Pair<String, FleetOuiSig>>> {
        var spec = cachedSpecificCuratedPool
        var upper = cachedUpperFleetOuis
        if (spec != null && upper != null) return spec to upper
        val combined = (fleetOuis + CURATED_ATTESTED_SUBBLOCK_FALLBACKS)
            .map { it.copy(prefix = it.prefix.uppercase(java.util.Locale.US)) }
            .distinctBy { it.prefix }
        spec = combined.filter { it.prefix.length > 8 }.sortedByDescending { it.prefix.length }
        upper = fleetOuis
            .map { it.prefix.uppercase(java.util.Locale.US) to it }
            .sortedByDescending { it.first.length }
        cachedSpecificCuratedPool = spec
        cachedUpperFleetOuis = upper
        return spec to upper
    }

    /** Matches a Wi-Fi / BLE MAC address against curated fleet router / tactical / drone OUI prefixes & IEEE 28/36-bit sub-blocks. */
    fun matchOui(mac: String, ssidOrName: String? = null): FleetOuiSig? {
        val rawNorm = normalizeMac(mac)
        val cleanSsid = ssidOrName?.trim().orEmpty()
        val effectiveKeySsid = cleanSsid.ifEmpty {
            org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(rawNorm).orEmpty()
        }
        val memoKey = "$rawNorm|$effectiveKeySsid"
        matchOuiMemo[memoKey]?.let { cached ->
            return if (cached === NO_OUI_MATCH) null else cached
        }
        val computed = matchOuiUncached(rawNorm, ssidOrName)
        if (matchOuiMemo.size > 4096) matchOuiMemo.clear()
        matchOuiMemo[memoKey] = computed ?: NO_OUI_MATCH
        return computed
    }

    private fun matchOuiUncached(rawNorm: String, ssidOrName: String?): FleetOuiSig? {
        if (isIgnoredInfrastructureOrRetail(rawNorm, ssidOrName)) return null
        val norm = canonicalHardwareOuiMac(rawNorm)
        val (specificPool, upperFleet) = ensureCompiledOuiPools()
        // Check explicit curated >24-bit sub-blocks first (longest-prefix match, pre-sorted descending by length)
        for (sig in specificPool) {
            if (rawNorm.startsWith(sig.prefix) || norm.startsWith(sig.prefix)) {
                return sig
            }
        }

        // Tier-B investigative OUIs (00:1E:42 Teltonika, E4:3E:D7 Digi, 00:18:0A Meraki, etc.) never match as Tier-A FleetOuiSig on bare OUI
        if (isTierBInvestigativeOuiOnly(rawNorm)) return null

        val sub = KokohoReferenceTables.lookupMacSubblock(norm)
        // Exclude non-tactical IEEE 28/36-bit sub-blocks sharing a 24-bit IEEE root (e.g. 70:B3:D5 / 8C:1F:64 / 00:50:C2)
        if (sub != null && (sub.role == "CIVIL_SUBBLOCK" || sub.role == "CONSUMER_ISP" || sub.role == "INFRA_BACKHAUL" || sub.role == "FLOCK_ALPR")) {
            return null
        }
        for ((pfx, sig) in upperFleet) {
            if (rawNorm.startsWith(pfx) || norm.startsWith(pfx)) {
                return sig
            }
        }
        if (sub != null && sub.agency != null && sub.role != "BODY_CAM" && sub.role != "LMR_RADIO") {
            if (sub.role == "DRONE" && norm.length >= 8 && norm.substring(0, 8) in DJI_CONSUMER_NON_ENTERPRISE_24BIT_OUIS) {
                return null
            }
            val subAgency = if (sub.bitLen <= 24 && sub.role != "DRONE" && norm.length >= 8 && norm.substring(0, 8) in GENERIC_FLEET_ROUTER_OUIs) {
                KokohoAgency.SUSPICIOUS
            } else if (sub.agency == KokohoAgency.DHS_INTEROP) {
                KokohoAgency.SUSPICIOUS
            } else {
                sub.agency
            }
            return FleetOuiSig(
                prefix = sub.prefixHex.chunked(2).joinToString(":"),
                agency = subAgency.id,
                label = sub.vendor,
                confidence = if (subAgency == KokohoAgency.SUSPICIOUS) 58 else if (sub.bitLen >= 28) 88 else 78
            )
        }
        return null
    }

    private val TACTICAL_DRONE_OUIs = setOf(
        "38:1D:14",                                     // Skydio (X2 / X10 Tactical)
        "D8:80:39", "B0:30:C8",                         // Teal Drones / Red Cat (Golden Eagle sUAS)
        "90:03:B7", "A0:14:3D", "00:12:1C", "00:26:7E", "90:3A:E6", // Parrot (Anafi USA / Gov)
        "00:1A:F9", "8C:1F:64:B0:7",                    // AeroVironment (Puma / Raven)
        "14:DD:48",                                     // Shield AI (Nova / V-BAT)
        "E8:B4:70:C",                                   // Anduril Industries (Ghost / Bolt)
        "AC:86:D1:7",                                   // Quantum Systems (Vector / Trinity)
        "34:B5:F3:2",                                   // Inspired Flight (IF800 / IF1200)
        "EC:71:5E",                                     // Freefly Systems (Astro)
        "04:71:4B:1", "54:6F:71",                       // uAvionix (UAS Remote ID / Avionics)
        "EC:5B:73", "18:D7:93",                         // Autel Robotics (EVO II Dual Enterprise)
        "60:60:1F", "48:1C:B9", "34:D2:62", "04:A8:5A", // DJI Enterprise (Matrice / Mavic Enterprise)
        "26:37:12",                                     // DJI DroneID Wi-Fi Beacon OUI
        "FA:0B:BC"                                      // ASTM F3411 Wi-Fi Beacon / NAN Remote ID
    )

    private val AUTEL_AUTOMOTIVE_DISCONFIRM_KEYWORDS = setOf(
        "bsro-autel", "maxisys", "maxitpms", "maxicheck", "autel-obd", "firestone", "autel intelligent"
    )

    private val TACTICAL_DRONE_TOKEN_REGEX =
        Regex("(?i)\\b(SKYDIO|ANAFI|BRINC|LEMUR|TEAL|MATRICE|MAVIC\\s*3E|MAVIC\\s*3T|AEROVIRONMENT|SHIELD\\s*AI|ANDURIL|FREEFLY|INSPIRED\\s*FLIGHT|REMOTE\\s*ID)\\b")

    private val AUTEL_ROBOTICS_DRONE_REGEX =
        Regex("(?i)(?:^\\s*AUTEL(?:[_-]|\\s+(?:ROBOTICS|EVO|DRAGONFISH|ALPHA|DRONE|MDX))|\\bAUTEL\\s+ROBOTICS\\b|\\bAUTEL\\s+(?:EVO|DRAGONFISH|ALPHA|DRONE)\\b|\\bEVO(?:[_\\- ]?(?:II|2|LITE|NANO|MAX|PRO|[0-9A-F]{4,}))\\b|\\bDRAGONFISH\\b)")

    fun isAutelAutomotiveOrCommercialDisconfirmed(ssidOrName: String?, vendor: String? = null): Boolean {
        val nameLow = ssidOrName?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        val vendLow = vendor?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        if (nameLow.isNotEmpty() && (
                AUTEL_AUTOMOTIVE_DISCONFIRM_KEYWORDS.any { nameLow.contains(it) } ||
                    KokohoOntologyCatalog.matchesCommercialDisconfirmKeyword(nameLow)
                )
        ) {
            return true
        }
        if (vendLow.isNotEmpty() && AUTEL_AUTOMOTIVE_DISCONFIRM_KEYWORDS.any { vendLow.contains(it) }) {
            return true
        }
        return false
    }

    /** Returns true if a device is a Pro / Enterprise / Military / Remote ID drone. */
    fun isTacticalOrRemoteIdDrone(
        mac: String,
        ssidOrName: String?,
        vendor: String?,
        hasRemoteId: Boolean
    ): Boolean {
        val effectiveName = ssidOrName?.trim()?.takeIf { it.isNotEmpty() }
            ?: org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(mac)
        val norm = normalizeMac(mac)
        // Commercial automotive scan tools (e.g. BSRO-Autel / MaxiSys / MaxiTPMS / Firestone) and ontology commercial
        // disconfirm keywords MUST never classify as DRONE or Tactical Drone.
        if (isAutelAutomotiveOrCommercialDisconfirmed(effectiveName, vendor)) return false
        if (!hasRemoteId && isDjiConsumerHandheld(mac, effectiveName, vendor)) return false
        if (hasRemoteId) return true
        if (TACTICAL_DRONE_OUIs.any { norm.startsWith(it) }) return true
        val combined = "${effectiveName.orEmpty()} ${vendor.orEmpty()}".trim()
        if (combined.isEmpty()) return false
        if (TACTICAL_DRONE_TOKEN_REGEX.containsMatchIn(combined)) return true
        if (!effectiveName.isNullOrBlank() && AUTEL_ROBOTICS_DRONE_REGEX.containsMatchIn(effectiveName)) return true
        if (!vendor.isNullOrBlank() && AUTEL_ROBOTICS_DRONE_REGEX.containsMatchIn(vendor)) return true
        return false
    }

    private val STATE_POLICE_SSID_REGEX =
        Regex("(?i)\\b(AZDPS|ARIZONA_?DPS|DPS_?PATROL|TROOPER|STATE_?PATROL|STATE_?POLICE|HIGHWAY_?PATROL)\\b")
    private val CAMPUS_POLICE_SSID_REGEX =
        Regex("(?i)(?:\\b(UAPD|UA_?PD|CAMPUS_?POLICE|UNIV(?:ERSITY)?_?POLICE)\\b|(?:^|[^A-Z0-9])UAPD[_-])")
    private val LAW_ENFORCEMENT_SSID_REGEX =
        Regex("(?i)(?:\\b(TUCSON_?PD|TPD_?[A-Z0-9]*|PHOENIX_?PD|MESA_?PD|TEMPE_?PD|SCOTTSDALE_?PD|FLORENCE_?PD|CASA_?GRANDE_?PD|ANTI_?GANG|SWAT|NARCOTICS|OVPD|ORO_?VALLEY_?PD|MARANA_?PD|SAHUARITA_?PD|COMMUNITY\\s+SERVICE(?:\\s+OFFICER)?)\\b|(?:^|[^A-Z0-9])(TPD_|TPD-CSO|CSO[-_]|[_-]CSO(?:$|[^A-Z0-9])))")
    private val SHERIFF_SSID_REGEX =
        Regex("(?i)(?:\\b(PCSO|PCSD|MCSO|PIMA_?SHERIFF|PINAL_?SHERIFF|MARICOPA_?SHERIFF|SHERIFF_?TAC|SHERIFF)\\b|(?:^|[^A-Z0-9])(PCSD_|PCSD-|MCSO_|MCSO-))")
    private val FED_ICE_SSID_REGEX = Regex("(?:\\b(ICE|ERO)\\b|(?:^|[^A-Z0-9])(ICE_|ICE-ERO|ICE-TAC))")
    private val FED_HSI_SSID_REGEX = Regex("(?:\\bHSI\\b|(?:^|[^A-Z0-9])HSI[_-])")
    private val FED_CBP_SSID_REGEX = Regex("(?:\\b(CBP|USBP|BP[_-]?\\d*)\\b|(?:^|[^A-Z0-9])CBP[_-])")
    private val FED_FPS_SSID_REGEX = Regex("(?:\\bFPS\\b|(?:^|[^A-Z0-9])FPS[_-])")

    /** Matches a Wi-Fi / BLE MAC address or SSID/vendor against curated fleet router / tactical / drone signatures. */
    fun matchOuiOrSsid(
        mac: String,
        ssid: String?,
        vendor: String?,
        hasRemoteId: Boolean = false
    ): Pair<KokohoAgency, String>? {
        val rawNorm = normalizeMac(mac)
        val cleanSsid = ssid?.trim().orEmpty()
        val effKeySsid = cleanSsid.ifEmpty {
            org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(rawNorm).orEmpty()
        }
        val cleanVendor = vendor?.trim().orEmpty()
        val memoKey = "$rawNorm|$effKeySsid|$cleanVendor|$hasRemoteId"
        matchOuiOrSsidMemo[memoKey]?.let { cached ->
            return if (cached === NO_SSID_MATCH) null else cached
        }
        val computed = matchOuiOrSsidUncached(rawNorm, ssid, vendor, hasRemoteId)
        if (matchOuiOrSsidMemo.size > 4096) matchOuiOrSsidMemo.clear()
        matchOuiOrSsidMemo[memoKey] = computed ?: NO_SSID_MATCH
        return computed
    }

    private fun matchOuiOrSsidUncached(
        mac: String,
        ssid: String?,
        vendor: String?,
        hasRemoteId: Boolean
    ): Pair<KokohoAgency, String>? {
        if (isIgnoredInfrastructureOrRetail(mac, ssid, vendor)) return null
        if (isTacticalOrRemoteIdDrone(mac, ssid, vendor, hasRemoteId)) {
            return KokohoAgency.DRONE to KokohoAgency.DRONE.friendlyLabel
        }
        val cleanSsid = ssid?.trim().orEmpty()
        if (cleanSsid.isNotEmpty()) {
            if (FIRE_SSID_REGEX.matches(cleanSsid)) {
                val fireLabel = if (cleanSsid.startsWith("GMREPCR", ignoreCase = true)) {
                    "AMR / GMR Ambulance (GMREPCR)"
                } else {
                    KokohoAgency.FIRE.friendlyLabel
                }
                return KokohoAgency.FIRE to fireLabel
            }
            val upSsid = cleanSsid.uppercase()
            when {
                upSsid.startsWith("CBP_") || upSsid.startsWith("CBP-") -> return KokohoAgency.DHS_CBP to KokohoAgency.DHS_CBP.friendlyLabel
                upSsid.startsWith("ICE_") || upSsid.startsWith("ICE-ERO") || upSsid.startsWith("ICE-TAC") -> return KokohoAgency.DHS_ICE to KokohoAgency.DHS_ICE.friendlyLabel
                upSsid.startsWith("HSI_") || upSsid.startsWith("HSI-") -> return KokohoAgency.DHS_HSI to KokohoAgency.DHS_HSI.friendlyLabel
                upSsid.startsWith("FPS_") || upSsid.startsWith("FPS-") -> return KokohoAgency.DHS_FPS to KokohoAgency.DHS_FPS.friendlyLabel
                upSsid.startsWith("DHS_") || upSsid.startsWith("DHS-") -> return KokohoAgency.FEDERAL to KokohoAgency.FEDERAL.friendlyLabel
                upSsid.startsWith("TPD_") || upSsid.startsWith("TPD-") -> return KokohoAgency.CITY_POLICE to KokohoAgency.CITY_POLICE.friendlyLabel
                upSsid.startsWith("UAPD_") || upSsid.startsWith("UAPD-") -> return KokohoAgency.CAMPUS_POLICE to KokohoAgency.CAMPUS_POLICE.friendlyLabel
                upSsid.startsWith("PCSD_") || upSsid.startsWith("PCSD-") || upSsid.startsWith("MCSO_") || upSsid.startsWith("MCSO-") ->
                    return KokohoAgency.COUNTY_SHERIFF to KokohoAgency.COUNTY_SHERIFF.friendlyLabel
                upSsid.startsWith("AZDPS") ->
                    return KokohoAgency.STATE_POLICE to KokohoAgency.STATE_POLICE.friendlyLabel
            }
            if (STATE_POLICE_SSID_REGEX.containsMatchIn(cleanSsid)) {
                return KokohoAgency.STATE_POLICE to KokohoAgency.STATE_POLICE.friendlyLabel
            }
            if (CAMPUS_POLICE_SSID_REGEX.containsMatchIn(cleanSsid)) {
                return KokohoAgency.CAMPUS_POLICE to KokohoAgency.CAMPUS_POLICE.friendlyLabel
            }
            if (LAW_ENFORCEMENT_SSID_REGEX.containsMatchIn(cleanSsid)) {
                return KokohoAgency.CITY_POLICE to KokohoAgency.CITY_POLICE.friendlyLabel
            }
            if (SHERIFF_SSID_REGEX.containsMatchIn(cleanSsid)) {
                return KokohoAgency.COUNTY_SHERIFF to KokohoAgency.COUNTY_SHERIFF.friendlyLabel
            }
            if (matchesFederalSsidForMac(cleanSsid, mac)) {
                val fedAg = when {
                    FED_ICE_SSID_REGEX.containsMatchIn(upSsid) -> KokohoAgency.DHS_ICE
                    FED_HSI_SSID_REGEX.containsMatchIn(upSsid) -> KokohoAgency.DHS_HSI
                    FED_CBP_SSID_REGEX.containsMatchIn(upSsid) -> KokohoAgency.DHS_CBP
                    FED_FPS_SSID_REGEX.containsMatchIn(upSsid) -> KokohoAgency.DHS_FPS
                    else -> KokohoAgency.FEDERAL
                }
                return fedAg to fedAg.friendlyLabel
            }
        }
        matchOui(mac, ssid)?.let { return it.agencyEnum to it.friendlyLabel }
        if (isTierBInvestigativeOuiOnly(mac)) return null
        val combined = "$cleanSsid ${vendor.orEmpty()}"
        if (combined.contains("Cradlepoint", ignoreCase = true) ||
            combined.contains("IBR900", ignoreCase = true) ||
            combined.contains("IBR1700", ignoreCase = true)
        ) {
            return KokohoAgency.SUSPICIOUS to KokohoAgency.SUSPICIOUS.friendlyLabel
        }
        if (!combined.contains("Pairlink", ignoreCase = true) &&
            SIERRA_AIRLINK_REGEX.containsMatchIn(combined)
        ) {
            return KokohoAgency.SUSPICIOUS to KokohoAgency.SUSPICIOUS.friendlyLabel
        }
        if (combined.contains("Peplink", ignoreCase = true) && cleanSsid.isEmpty()) {
            return KokohoAgency.SUSPICIOUS to KokohoAgency.SUSPICIOUS.friendlyLabel
        }
        return null
    }


    fun isStaticBaselineRouter(context: Context?, mac: String, lat: Double? = null, lon: Double? = null): Boolean {
        if (org.tucsoncommunity.kokoho.detect.FixedRouter.isFamiliarAt(mac, lat, lon)) return true
        val lm = lookupMacIntel(context, mac) ?: return false
        return lm.associationPattern == "STATIC_LOCALE" && lm.corroboratedHits == 0
    }

    /**
     * Excludes "Axon Networks Inc." (`00:58:28`, `00:C0:D4`, `84:70:03`), a consumer fiber-ISP Wi-Fi 7 home router ODM
     * (Quantum Fiber / CenturyLink residential gateways), which is unrelated to Axon Enterprise (`00:25:DF`).
     */
    fun isAxonNetworksConsumerRouter(mac: String, nameOrSsid: String?, vendor: String?): Boolean {
        val norm = normalizeMac(mac)
        if (norm.startsWith("00:58:28") || norm.startsWith("00:C0:D4") || norm.startsWith("84:70:03")) return true
        if ((vendor ?: "").contains("Axon Networks", ignoreCase = true)) return true
        if ((nameOrSsid ?: "").contains("Axon Networks", ignoreCase = true)) return true
        return false
    }

    private val PATROL_MDT_OUIs = setOf("4C:36:4E", "B8:20:8E", "BC:3E:0B", "8C:1F:64:DF:0")
    private val PATROL_MDT_REGEX = Regex("(?i)\\b(TOUGHBOOK|PANASONIC\\s+CONNECT|GETAC|CYBERKAR)\\b")

    fun isPatrolMdtDevice(mac: String, nameOrSsid: String?, vendor: String?): Boolean {
        val norm = normalizeMac(mac)
        if (PATROL_MDT_OUIs.any { norm.startsWith(it) }) return true
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}"
        return PATROL_MDT_REGEX.containsMatchIn(combined)
    }

    private val COMPANION_KIT_REGEX = Regex(
        "(?i)(?:\\b(BWCDEVICE|AXON(?!\\s+NETWORKS)|TASER|VIEVU|WATCHGUARD|BODYWORN|DIGITAL\\s*ALLY|ZEPCAM|ARBITRATOR|MOTOROLA\\s+SOLUTIONS|APX|XL-?200P|XL-?185P|ZEBRA|POCKETJET|PJ-?7|PJ-?8|RJ-?4|WHELEN|CENCOM|HAVIS|GAMBER|TOUGHBOOK)\\b|ZQ[35][0-9]{2}|PJ7[0-9]{2}|PJ8[0-9]{2}|\\bDFN[0-9A-Z]{5,}\\b)"
    )

    private val AXON_OR_APX_ACCESSORY_REGEX = Regex(
        "(?i)\\b(BWCDEVICE|AXON(?!\\s+NETWORKS)|TASER|VIEVU|WATCHGUARD|BODYWORN|DIGITAL\\s*ALLY|ZEPCAM|ARBITRATOR|BODY_?CAM|BODYCAM|MOTOROLA\\s+SOLUTIONS|APX|XL-?200P|XL-?185P|WHELEN|CENCOM|HAVIS|GAMBER|TOUGHBOOK)\\b"
    )

    /** Raw Bluetooth SIG Company IDs & 16-bit Service UUIDs for Axon/TASER, Motorola Solutions APX, and Zebra kits. */
    private const val BLE_COMPANY_TASER_AXON = 0x034D
    private const val BLE_COMPANY_MOTOROLA_SOLUTIONS = 0x04EC
    private const val BLE_COMPANY_ZEBRA = 0x01F1
    internal val BLE_AXON_SERVICE_UUID16 = setOf(0xFC81, 0xFE6B, 0xFE6C)
    internal val BLE_MOTOROLA_SERVICE_UUID16 = setOf(0xFD8E, 0xFE04)
    internal val BLE_ZEBRA_SERVICE_UUID16 = setOf(0xFD66, 0xFE79)
    private const val BLE_ZEBRA_TI_ZQ_UUID16 = 0x544B

    private val CONSUMER_BLE_WEARABLE_OR_AUDIO_REGEX = Regex(
        "(?i)^\\s*(?:IDW\\d+[A-Z]?|ID20\\d+[A-Z]?|VERYFIT.*|FITBIT.*|GARMIN.*|AMAZFIT.*|MI\\s*BAND.*|XIAOMI.*|REDMI.*|GALAXY\\s*WATCH.*|APPLE\\s*WATCH.*|AIRPODS.*|HBAND.*|DA\\s*FIT.*|ORAIMO.*|SOUNDCORE.*|JBL\\b.*|BOSE\\b.*|WHOOP.*|OURA.*|TILE\\b.*|CHIPOLO.*)\\s*$"
    )
    private val RETAIL_STORE_DEVICE_NAME_REGEX = Regex("(?i)^\\s*STORE[0-9A-Z_\\-\\s]*$")
    private val DESKTOP_OR_RETAIL_ZEBRA_REGEX = Regex(
        "(?i)\\b(?:ZD[246]\\d{2}[A-Z]?|GK4[12]0[A-Z]?|GX4[23]0[A-Z]?|GT800|ZT[2456]\\d{2}[A-Z]?|LP\\s*28[24]4|TLP\\s*28[24]4|GC420[A-Z]?)\\b"
    )
    private val PLAUSIBLE_TACTICAL_BLE_NAME_REGEX = Regex(
        "(?i)(?:AXON|TASER|BWC|X8[0-9A-Z]|SIGNAL|BODY|VIEVU|WATCHGUARD|MOTOROLA|APX|MOTO|ZEBRA|ZQ\\d|QLN|PJ-?[78]|RJ-?4|DIRECT-|DFN[0-9A-Z]{5,})"
    )

    /**
     * True when the MAC is a BLE random static address (`(firstByte & 0xC0) == 0xC0`, e.g. `FC:81:DF:...`)
     * or carries the IEEE locally-administered bit (`(firstByte & 0x02) != 0`, e.g. `02:E2:8C:...`),
     * matching Hub `reconsider_v3.rs::is_random_ble_mac` 1:1.
     */
    fun isRandomStaticBleMac(mac: String): Boolean {
        val clean = normalizeMac(mac)
        val firstOctet = clean.substringBefore(':').toIntOrNull(16) ?: return false
        return (firstOctet and 0xC0) == 0xC0 || (firstOctet and 0x02) != 0
    }

    /** True when the device name/vendor identifies a stationary desktop/retail Zebra label printer (e.g. ZD421). */
    fun isDesktopOrRetailZebraPrinter(nameOrSsid: String?, vendor: String? = null): Boolean {
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}".trim()
        return combined.isNotEmpty() && DESKTOP_OR_RETAIL_ZEBRA_REGEX.containsMatchIn(combined)
    }

    fun isRetailStoreBleOrWifiName(nameOrSsid: String?): Boolean {
        val clean = nameOrSsid?.trim().orEmpty()
        return clean.isNotEmpty() && (
            clean.startsWith("STORE", ignoreCase = true) ||
                RETAIL_STORE_DEVICE_NAME_REGEX.matches(clean) ||
                DESKTOP_OR_RETAIL_ZEBRA_REGEX.containsMatchIn(clean)
            )
    }

    /**
     * Suppresses retail Zebra inventory clusters (`STORE*` names or `>= 2` stationary/unpaired `88:BC:AC` devices
     * when no patrol fleet router is co-located) while preserving `DFN*` / `0xFE79` patrol citation printers.
     */
    fun isRetailZebraClusterMember(
        mac: String,
        nameOrSsid: String?,
        localDevices: Collection<org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot>,
        hasColocatedFleetRouter: Boolean = false
    ): Boolean {
        if (isRetailStoreBleOrWifiName(nameOrSsid)) return true
        val norm = normalizeMac(mac)
        if (!norm.startsWith("88:BC:AC")) return false
        val cleanName = nameOrSsid?.trim().orEmpty()
        if (cleanName.startsWith("DFN", ignoreCase = true)) return false
        if (hasColocatedFleetRouter) return false
        val distinct88BcAc = localDevices
            .map { normalizeMac(it.mac) }
            .distinct()
            .count { it.startsWith("88:BC:AC") }
        return distinct88BcAc >= 2
    }


    fun classifyBleTacticalPayload(advert: org.tucsoncommunity.kokoho.detect.Advert?): BleTacticalKind? {
        if (advert == null || !advert.isBle) return null
        val cleanName = advert.name?.trim().orEmpty()
        if (isRetailStoreBleOrWifiName(cleanName) || isDesktopOrRetailZebraPrinter(cleanName, null)) return null
        if (cleanName.isNotEmpty() && (CONSUMER_BLE_WEARABLE_OR_AUDIO_REGEX.matches(cleanName) || KARR_DEALER_BLE_ALARM_REGEX.matches(cleanName))) {
            return null
        }
        val shorts = (advert.serviceUuids + advert.serviceData.keys)
            .mapNotNull { org.tucsoncommunity.kokoho.detect.Advert.shortOf(it) }
        val hasAxonUuid = shorts.any { it in BLE_AXON_SERVICE_UUID16 }
        val hasMotoUuid = shorts.any { it in BLE_MOTOROLA_SERVICE_UUID16 }
        val hasZebraUuid = shorts.any { it in BLE_ZEBRA_SERVICE_UUID16 } ||
            (normalizeMac(advert.mac).startsWith("F4:60:77:") && shorts.any { it == BLE_ZEBRA_TI_ZQ_UUID16 })

        val isRandomStaticBle = isRandomStaticBleMac(advert.mac)
        // Guard against cheap consumer wearables (e.g. IDO "IDW26") using BLE random addresses that stuff
        // unregistered model/version bytes into 0xFF Manufacturer Data without matching tactical naming or SIG Service UUIDs.
        val allowMfgOnly = !advert.randomBle || cleanName.isEmpty() || PLAUSIBLE_TACTICAL_BLE_NAME_REGEX.containsMatchIn(cleanName)

        if (hasAxonUuid || (allowMfgOnly && BLE_COMPANY_TASER_AXON in advert.manufacturerData.keys)) {
            return BleTacticalKind.AXON_BODYCAM
        }
        // Block random/locally-administered BLE addresses ((firstByte & 0xC0) == 0xC0 or (firstByte & 0x02) != 0)
        // from classifying as MOTOROLA_RADIO so Android and Hub reconsider-v3 stay in 1:1 parity
        // (Hub purges any hw:kit:radio:* whose MAC matches is_random_ble_mac).
        if (!isRandomStaticBle && (
            hasMotoUuid ||
                (!advert.randomBle && BLE_COMPANY_MOTOROLA_SOLUTIONS in advert.manufacturerData.keys)
            )
        ) {
            return BleTacticalKind.MOTOROLA_RADIO
        }
        if (hasZebraUuid || (allowMfgOnly && BLE_COMPANY_ZEBRA in advert.manufacturerData.keys)) {
            return BleTacticalKind.ZEBRA_PRINTER
        }
        if (cleanName.startsWith("DFN", ignoreCase = true) && cleanName.length >= 8) {
            return BleTacticalKind.ZEBRA_PRINTER
        }
        return null
    }

    fun matchesBleTacticalPayload(advert: org.tucsoncommunity.kokoho.detect.Advert?): Boolean =
        classifyBleTacticalPayload(advert) != null

    private val ZEBRA_PRINTER_REGEX = Regex(
        "(?i)(?:\\b(ZEBRA|POCKETJET|PJ-?7|PJ-?8|RJ-?4)\\b|ZQ[35][0-9]{2}|PJ7[0-9]{2}|PJ8[0-9]{2}|\\bDFN[0-9A-Z]{5,}\\b)"
    )

    /**
     * Curated IEEE MA-L / MA-M / MA-S prefixes for Zebra Technologies (ZQ300/ZQ500/QLn) and
     * Brother Mobile Solutions (PocketJet PJ-7/PJ-8 / RuggedJet RJ-4) mobile citation printers.
     */
    private val CITATION_PRINTER_OUIs = setOf(
        // Zebra Technologies (17 IEEE blocks)
        "00:05:12", "00:07:4D", "00:15:70", "00:23:68", "00:A0:F8", "40:83:DE",
        "48:8E:B7", "60:95:32", "74:93:A4", "78:B8:D6", "84:24:8D", "88:BC:AC",
        "90:75:DE", "94:FB:29", "C4:7D:CC", "C8:1C:FE", "FC:59:7A",
        // Brother Mobile Solutions (7 IEEE blocks)
        "00:1B:A9", "00:80:77", "30:05:5C", "3C:2A:F4", "94:DD:F8", "B0:7C:8E", "B4:22:00"
    )

    /**
     * Curated IEEE MA-L / MA-M / MA-S and field-attributed OUI prefixes for agency-agnostic
     * officer/vehicle accessories (from `all-cameras-are-beacons`, `SignalSweep`, `flock-you`,
     * `oui-spy`, `wardrive-go`, `Fieldwatch`, and IEEE registries):
     *  - Body-Worn & In-Car Video: Axon (`00:25:DF`), field-attributed Axon `BWCDEVICE` block (`D8:1F:65`),
     *    Vievu/Axon (`FC:01:9E`), WatchGuard/Motorola V300/V700 (`00:1D:96`), Digital Ally (`00:23:BD`),
     *    Utility `BodyWorn` (`00:09:BC`, `00:16:ED`), Zepcam (`48:46:8D`), i-PRO/Arbitrator (`D4:2D:C5`),
     *    Pro-Vision (`9C:83:BF`), IPT VisionHawk (`00:1C:3F`), ICOP (`00:1B:BE`), L-3 Mobile-Vision (`00:50:C2:6D:C`, `00:50:C2:A4:B`, `38:73:EA:0`)
     *  - P25 / LMR Tactical Radios: Motorola Solutions APX (`00:1F:92`, `4C:CC:34`, `00:18:85`, `00:04:7D`, `10:74:6F`, `B8:E2:8C`, `9C:86:2B`),
     *    L3Harris XG/XL (`00:00:C3`, `00:02:68`, `00:06:EC`, `00:17:F3`), E.F. Johnson (`00:08:B8`),
     *    Codan/Daniels (`00:14:91`), Thales (`00:26:B3`, `00:50:C2:8A:D`), Tait (`00:0D:CA`, `8C:1F:64:A7:8`)
     *  - Upfit Consoles, Siren Telemetry & Toughbooks: Havis (`00:1F:9C`, `70:B3:D5:98:3`),
     *    Gamber-Johnson (`00:50:C2:84:F`, `00:50:C2:A7:2`, `00:50:C2:D9:C`, `68:DA:73:B`, `70:B3:D5:17:8`, `70:B3:D5:DB:C`, `70:B3:D5:E3:4`, `8C:1F:64:04:C`, `8C:1F:64:42:B`, `8C:1F:64:CB:5`),
     *    Federal Signal (`08:3C:03:0`), Patrol Products (`38:43:69`), Panasonic Toughbook (`4C:36:4E`, `B8:20:8E`, `BC:3E:0B`)
     */
    private val AGENCY_AGNOSTIC_ACCESSORY_OUIs = setOf(
        // Bodycams & In-Car Video
        "00:25:DF", "D8:1F:65", "D8:96:E0", "FC:01:9E", "00:1D:96", "00:23:BD",
        "00:09:BC", "00:16:ED", "48:46:8D", "D4:2D:C5", "9C:83:BF", "00:1C:3F",
        "00:1B:BE", "00:50:C2:6D:C", "00:50:C2:A4:B", "38:73:EA:0",
        // Motorola, L3Harris, EFJohnson, Codan, Thales, Tait P25 Radios
        "00:1F:92", "4C:CC:34", "00:18:85", "00:04:7D", "10:74:6F", "B8:E2:8C", "9C:86:2B",
        "00:00:C3", "00:02:68", "00:06:EC", "00:17:F3", "00:08:B8", "00:14:91",
        "00:26:B3", "00:50:C2:8A:D", "00:0D:CA", "8C:1F:64:A7:8",
        // Vehicle Upfit Consoles, Siren Telemetry & Toughbooks
        "00:1F:9C", "70:B3:D5:98:3", "00:50:C2:84:F", "00:50:C2:A7:2", "00:50:C2:D9:C",
        "68:DA:73:B", "70:B3:D5:17:8", "70:B3:D5:DB:C", "70:B3:D5:E3:4", "8C:1F:64:04:C",
        "8C:1F:64:42:B", "8C:1F:64:CB:5", "08:3C:03:0", "38:43:69",
        "4C:36:4E", "B8:20:8E", "BC:3E:0B"
    )

    fun isZebraCitationPrinter(mac: String, nameOrSsid: String?, vendor: String?): Boolean {
        if (isDesktopOrRetailZebraPrinter(nameOrSsid, vendor)) return false
        val norm = normalizeMac(mac)
        if (CITATION_PRINTER_OUIs.any { norm.startsWith(it) }) return true
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}"
        return ZEBRA_PRINTER_REGEX.containsMatchIn(combined)
    }

    /**
     * Returns true when a companion accessory is an agency-agnostic officer/vehicle accessory
     * (Axon Body 3/4 camera `00:25:DF`, field-attributed Axon `BWCDEVICE` `D8:1F:65`, Vievu `FC:01:9E`,
     * WatchGuard `00:1D:96`, Digital Ally `00:23:BD`, Utility `BodyWorn` `00:09:BC`/`00:16:ED`,
     * Motorola APX `00:1F:92`/`4C:CC:34`/`00:18:85`/`00:04:7D`, L3Harris XG/XL `00:00:C3`/`00:17:F3`,
     * Havis/Gamber-Johnson vehicle docks, Federal Signal/Whelen siren telemetry, or Panasonic Toughbook).
     * These are deployed across CBP, ICE, HSI, USMS, Police, and Sheriff and must NEVER be
     * conflated as PD (`POLICE`) by default; instead they bias toward the colocated primary agency presence.
     */
    fun isAxonOrAgencyAgnosticAccessory(
        mac: String,
        nameOrSsid: String?,
        vendor: String?,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean {
        if (isAxonNetworksConsumerRouter(mac, nameOrSsid, vendor)) return false
        val bleKind = classifyBleTacticalPayload(advert)
        if (bleKind == BleTacticalKind.AXON_BODYCAM || bleKind == BleTacticalKind.MOTOROLA_RADIO) return true
        val norm = normalizeMac(mac)
        if (AGENCY_AGNOSTIC_ACCESSORY_OUIs.any { norm.startsWith(it) }) return true
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}"
        return AXON_OR_APX_ACCESSORY_REGEX.containsMatchIn(combined)
    }

    private val EXPLICIT_AXON_BWC_SSID_REGEX = Regex("(?i)(?:AXON(?!\\s+NETWORKS)|BWC|TASER)")

    /**
     * Suppresses proven stationary/fixed (>48h uptime) hidden-SSID Wi-Fi docks on `00:25:DF`
     * when observed only over Wi-Fi with no BLE `0x034D` payload and no `"AXON"`/`"BWC"`/`"TASER"` SSID.
     * Fresh/mobile hidden-SSID `00:25:DF` Wi-Fi (Axon Fleet) passes through into kokoho-graph
     * so existence is inferred honestly and scored by threat_level/corroboration.
     */
    fun isHiddenWifiAxonOuiInfra(
        mac: String,
        source: org.tucsoncommunity.kokoho.detect.Advert.Source?,
        nameOrSsid: String?,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null,
        sources: Set<org.tucsoncommunity.kokoho.detect.Advert.Source> = emptySet(),
        uptimeMs: Long? = null,
        isStationary: Boolean = false
    ): Boolean {
        val norm = normalizeMac(mac)
        if (!norm.startsWith("00:25:DF")) return false
        if (classifyBleTacticalPayload(advert) == BleTacticalKind.AXON_BODYCAM) return false
        if (org.tucsoncommunity.kokoho.detect.Advert.Source.BLE in sources && advert?.isBle == true) return false
        val cleanSsid = nameOrSsid?.trim().orEmpty()
        if (cleanSsid.isNotEmpty() && EXPLICIT_AXON_BWC_SSID_REGEX.containsMatchIn(cleanSsid)) return false
        if (source != org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI || cleanSsid.isNotEmpty()) return false
        return isStationary || (uptimeMs != null && uptimeMs > MAX_MOBILE_BEACON_UPTIME_MS)
    }

    fun isCompanionKitDevice(
        mac: String,
        nameOrSsid: String?,
        vendor: String?,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean {
        if (isIgnoredInfrastructureOrRetail(mac, nameOrSsid, vendor)) return false
        if (isAxonNetworksConsumerRouter(mac, nameOrSsid, vendor)) return false
        if (advert != null && isHiddenWifiAxonOuiInfra(mac, advert.source, nameOrSsid, advert)) return false
        val cleanName = nameOrSsid?.trim().orEmpty()
        if (cleanName.isNotEmpty() && (CONSUMER_BLE_WEARABLE_OR_AUDIO_REGEX.matches(cleanName) || KARR_DEALER_BLE_ALARM_REGEX.matches(cleanName))) {
            return false
        }
        if (matchesBleTacticalPayload(advert)) return true
        val norm = normalizeMac(mac)
        if (AGENCY_AGNOSTIC_ACCESSORY_OUIs.any { norm.startsWith(it) } ||
            CITATION_PRINTER_OUIs.any { norm.startsWith(it) }
        ) return true
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}"
        return COMPANION_KIT_REGEX.containsMatchIn(combined)
    }

    fun inferCapabilitiesFromEvidence(facets: List<String>, details: List<String>): List<String> {
        val caps = ArrayList<String>()
        val isAircraftEvidence = facets.any { f ->
            val clean = f.trim()
            clean.startsWith("adsb:", ignoreCase = true) ||
                clean.startsWith("OUI:AIR", ignoreCase = true) ||
                clean.contains("MODE_S_AIR", ignoreCase = true) ||
                clean.contains("ADSB_AIR", ignoreCase = true) ||
                clean.startsWith("ICAO:", ignoreCase = true)
        } || details.any { d ->
            d.contains("OUI:AIR", ignoreCase = true) ||
                d.contains("MODE_S_AIR", ignoreCase = true) ||
                d.contains("ADSB_AIR", ignoreCase = true) ||
                d.contains("ADS-B Aircraft", ignoreCase = true) ||
                d.contains("Mode-S Transponder", ignoreCase = true)
        }
        val isDroneAirframe = facets.any { f ->
            f.startsWith("uas:mac:", ignoreCase = true) ||
                f.startsWith("uas:id:", ignoreCase = true) ||
                f.startsWith("uas:alt_", ignoreCase = true) ||
                f.startsWith("drone:", ignoreCase = true)
        } || details.any { d ->
            d.contains("Tactical Drone", ignoreCase = true) ||
                d.contains("Skydio", ignoreCase = true) ||
                d.contains("Remote ID", ignoreCase = true) ||
                d.contains("sUAS", ignoreCase = true)
        }
        if (!isDroneAirframe && facets.any { it.startsWith("uas:op:", ignoreCase = true) }) {
            caps.add("Drone Operator")
        }
        if (!isAircraftEvidence && facets.any { it.startsWith("hw:kit:bwc:", ignoreCase = true) }) {
            caps.add("Bodycam")
        }
        if (facets.any { it.startsWith("hw:kit:printer:", ignoreCase = true) }) {
            caps.add("Citation Printer")
        }
        if (facets.any { it.startsWith("hw:kit:radio:", ignoreCase = true) }) {
            caps.add("Tactical Radio (Bluetooth)")
        }
        if (facets.any { it.startsWith("hw:kit:mdt:", ignoreCase = true) }) {
            caps.add("Patrol MDT")
        }
        if (facets.any { it.startsWith("hw:kit:tpms:", ignoreCase = true) && !it.contains("DISAMBIG", ignoreCase = true) }) {
            caps.add("Vehicle TPMS")
        }
        val combined = (facets + details).joinToString(" ").uppercase()
        val sanitizedBodycam = combined
            .replace("AXON NETWORKS", "")
            .replace("00:58:28", "")
            .replace("00:C0:D4", "")
            .replace("84:70:03", "")
            .replace("HW:KIT:PRINTER:", "")
            .replace("HW:KIT:RADIO:", "")
            .replace("HW:KIT:MDT:", "")
            .replace("HW:KIT:TPMS:", "")
        if (!isAircraftEvidence && "Bodycam" !in caps && ("00:25:DF" in sanitizedBodycam || "D8:1F:65" in sanitizedBodycam || "FC:01:9E" in sanitizedBodycam || "00:1D:96" in sanitizedBodycam || "00:23:BD" in sanitizedBodycam || "BWCDEVICE" in sanitizedBodycam || "BODY_CAM" in sanitizedBodycam || "AXON" in sanitizedBodycam || "TASER" in sanitizedBodycam || "BODYCAM" in sanitizedBodycam || "WATCHGUARD" in sanitizedBodycam || "BODYWORN" in sanitizedBodycam)) {
            caps.add("Bodycam")
        }
        if (facets.any { it.startsWith("rf:chan:", ignoreCase = true) || it.startsWith("rf:rid:", ignoreCase = true) || it.startsWith("rf:tg:", ignoreCase = true) }) {
            caps.add("Tactical RF")
        }
        if ("Citation Printer" !in caps && ("ZEBRA" in combined || "POCKETJET" in combined || "RJ-4" in combined || "PJ-7" in combined || "PJ-8" in combined || "PRINTER" in combined)) {
            caps.add("Citation Printer")
        }
        if ("Tactical Radio (Bluetooth)" !in caps && ("MOTOROLA SOLUTIONS" in combined || "APX" in combined || "XL-200P" in combined)) {
            caps.add("Tactical Radio (Bluetooth)")
        }
        if ("Patrol MDT" !in caps && ("TOUGHBOOK" in combined || "PANASONIC CONNECT" in combined || "B8:20:8E" in combined || "4C:36:4E" in combined || "BC:3E:0B" in combined || "CYBERKAR" in combined)) {
            caps.add("Patrol MDT")
        }
        if (facets.any { it.startsWith("cell:anom:", ignoreCase = true) } || "CELL_ANOMALY" in combined || "00:50:C2:36:0" in combined || "DRTBOX" in combined) {
            caps.add("Cell Anomaly")
        }
        return caps.distinct()
    }


    fun isRelevantBleOrWifiCandidate(
        mac: String,
        nameOrSsid: String?,
        vendor: String?,
        hasRemoteId: Boolean,
        isBleTrackerPayload: Boolean,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean {
        if (hasRemoteId || isBleTrackerPayload) return true
        if (isRetailStoreBleOrWifiName(nameOrSsid)) return false
        if (isConsumerCarrierBroadbandHotspot(nameOrSsid, mac)) return false
        if (isAxonNetworksConsumerRouter(mac, nameOrSsid, vendor)) return false
        if (matchesBleTacticalPayload(advert)) return true
        val normMac = normalizeMac(mac)
        if (normMac.startsWith("04:F0:21:") || normMac.startsWith("00:40:29:") || normMac.startsWith("00:80:48:")) return false
        if (!nameOrSsid.isNullOrBlank() && nameOrSsid.trim().startsWith("MimoSeries", ignoreCase = true)) return false
        if (isCompanionKitDevice(mac, nameOrSsid, vendor, advert)) return true
        val canonMac = canonicalHardwareOuiMac(mac)
        if (canonMac.take(8) in GENERIC_FLEET_ROUTER_OUIs) return true
        if (isMunicipalTrafficCabinetOrTransit(mac, nameOrSsid) || isFlockCamera(mac, nameOrSsid)) return true
        if (lookupMacIntel(null, mac) != null || lookupAssignedMacBlock(null, mac) != null) return true
        return matchOuiOrSsid(canonMac, nameOrSsid, vendor, hasRemoteId = false) != null
    }

    /**
     * Matches a MAC address against the non-alerting `investigative_watchlists.mac_prefixes`
     * (`00:18:0A` Meraki, `00:1E:42` Teltonika, `E4:3E:D7` Digi, `00:0C:42` MikroTik,
     * `74:AC:B9`/`B4:FB:E4` Ubiquiti, `DC:A6:32` Raspberry Pi).
     */
    fun matchInvestigativeMac(context: Context?, mac: String, ssidOrName: String? = null): InvestigativeMacPrefix? {
        if (context != null) ensureLoaded(context)
        if (isIgnoredInfrastructureOrRetail(mac, ssidOrName)) return null
        val rawNorm = normalizeMac(mac)
        val canonNorm = canonicalHardwareOuiMac(rawNorm)
        return investigativeWatchlists.macPrefixes.firstOrNull { entry ->
            val pfx = entry.prefix.trim().uppercase()
            pfx.isNotEmpty() && (rawNorm.startsWith(pfx) || canonNorm.startsWith(pfx))
        }
    }

    /**
     * Matches an RF frequency (Hz) against `investigative_watchlists.rf_ranges_hz`, excluding
     * DM AFB military trunking, NOAA weather broadcasts, FRS walkie-talkies, and suppressed commercial/repeater licenses.
     */
    fun matchInvestigativeRfRange(context: Context?, hz: Long): InvestigativeRfRange? {
        if (context != null) ensureLoaded(context)
        if (isDmAfbTrunkChannel(hz) || KokohoSignatures.isMilitaryBaseRepeaterHz(hz)) return null
        if (hz in 162_395_000L..162_555_000L) return null
        if (abs(hz - 167_862_500L) <= 6_250L) return null
        if (hz in 462_545_000L..462_730_000L || hz in 467_545_000L..467_730_000L) return null
        val azRef = KokohoReferenceTables.lookupAzRf(hz, 1_200L)
        if (azRef != null && azRef.isSuppressedCommercialOrRepeater) return null
        return investigativeWatchlists.rfRangesHz.firstOrNull { r ->
            hz in r.minHz..r.maxHz
        }
    }

    /**
     * Classifies any Wi-Fi, BLE, RF, ADS-B, Drone, or TPMS signal into the Two-Tier Watchlist:
     *  - [WatchlistTier.TIER_A]: Confirmed alerting signatures + verified agency TPMS (`learned_tpms_v1`).
     *  - [WatchlistTier.TIER_B]: Non-alerting investigative MAC prefixes, investigative RF bands,
     *    and ALL non-own-vehicle TPMS readings (`!isOwnVehicleTpms(...)`).
     *  - [WatchlistTier.AMBIENT]: Own-vehicle TPMS and ordinary unflagged consumer signals.
     */
    fun classifySignalTier(
        context: Context?,
        macOrFacet: String,
        ssidOrName: String? = null,
        vendor: String? = null,
        freqHz: Long? = null,
        snrDb: Int? = null,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null,
        hasRemoteId: Boolean = false
    ): WatchlistTier {
        if (context != null) ensureLoaded(context)
        val trimmed = macOrFacet.trim()
        if (trimmed.isEmpty()) return WatchlistTier.AMBIENT

        // 1. TPMS wheel sensors: exclude own tires (`AMBIENT`), promote verified agent chassis (`TIER_A`),
        //    and classify all other non-own TPMS as `TIER_B` (`Investigative`, non-alerting).
        val tpmsFacet = canonicalTpmsFacetKey(trimmed)
        if (tpmsFacet != null) {
            if (investigativeWatchlists.excludeOwnVehicleTpms && isOwnVehicleTpms(context, tpmsFacet)) {
                return WatchlistTier.AMBIENT
            }
            if (lookupVerifiedAgentTpms(context, tpmsFacet) != null) {
                return WatchlistTier.TIER_A
            }
            return if (investigativeWatchlists.includeAllTpms) WatchlistTier.TIER_B else WatchlistTier.AMBIENT
        }

        // 2. Airborne ADS-B, Remote ID Drones, and P25 Unit RIDs / Talkgroups
        if (hasRemoteId ||
            trimmed.startsWith("adsb:", ignoreCase = true) ||
            trimmed.startsWith("uas:", ignoreCase = true) ||
            trimmed.startsWith("rf:rid:", ignoreCase = true) ||
            trimmed.startsWith("p25:tg:", ignoreCase = true) ||
            trimmed.startsWith("cell:anom:", ignoreCase = true)
        ) {
            return WatchlistTier.TIER_A
        }

        // 3. RF frequencies (`freqHz` or `rf:chan:<hz>:*` / `rf:inv:<hz>:*`)
        val resolvedHz = freqHz ?: when {
            trimmed.startsWith("rf:chan:", ignoreCase = true) ->
                trimmed.substringAfter("rf:chan:").substringBefore(':').toLongOrNull()
            trimmed.startsWith("rf:inv:", ignoreCase = true) ->
                trimmed.substringAfter("rf:inv:").substringBefore(':').toLongOrNull()
            else -> null
        }
        if (resolvedHz != null && resolvedHz > 0L) {
            val nacFromFacet = if (trimmed.startsWith("rf:chan:", ignoreCase = true)) {
                trimmed.substringAfter("rf:chan:").substringAfter(':', "").trim().takeIf {
                    it.isNotEmpty() && !it.equals("ANY", ignoreCase = true)
                }
            } else {
                null
            }
            if ((isDmAfbTrunkChannel(resolvedHz) || KokohoSignatures.isMilitaryBaseRepeaterHz(resolvedHz)) && nacFromFacet == null) {
                return WatchlistTier.AMBIENT
            }
            val allAgencies = KokohoAgency.entries.toSet()
            val directMatch = matchFrequency(resolvedHz, nacHex = nacFromFacet, snrDb = snrDb)
            if (directMatch != null && directMatch.isAlertableDirectOrMobile) return WatchlistTier.TIER_A
            if (snrDb != null) {
                if (matchPublicSafetyMobileUplink(resolvedHz, snrDb, enabledAgencies = allAgencies) != null) {
                    return WatchlistTier.TIER_A
                }
                if (matchCloseRangeFederalBand(resolvedHz, snrDb, enabledAgencies = allAgencies, nacHex = nacFromFacet) != null) {
                    return WatchlistTier.TIER_A
                }
            }
            if (matchInvestigativeRfRange(context, resolvedHz) != null) {
                return WatchlistTier.TIER_B
            }
            return WatchlistTier.AMBIENT
        }

        // 4. Wi-Fi / BLE MACs & Companion Kits
        val cleanMac = when {
            trimmed.startsWith("hw:mac:", ignoreCase = true) -> trimmed.substringAfter("hw:mac:")
            trimmed.startsWith("kitmac:", ignoreCase = true) -> trimmed.substringAfter("kitmac:")
            trimmed.startsWith("hw:kit:", ignoreCase = true) -> trimmed.substringAfter("hw:kit:").substringAfter(':')
            else -> trimmed
        }
        if (isRetailStoreBleOrWifiName(ssidOrName)) return WatchlistTier.AMBIENT
        if (isIgnoredInfrastructureOrRetail(cleanMac, ssidOrName, vendor)) return WatchlistTier.AMBIENT
        if (isAxonNetworksConsumerRouter(cleanMac, ssidOrName, vendor)) return WatchlistTier.AMBIENT
        if (isTacticalOrRemoteIdDrone(cleanMac, ssidOrName, vendor, hasRemoteId)) return WatchlistTier.TIER_A
        if (isCompanionKitDevice(cleanMac, ssidOrName, vendor, advert)) return WatchlistTier.TIER_A
        if (isExplicitAgencyOrTacticalSsid(ssidOrName, cleanMac) || isAttestedAgencySubblock(cleanMac)) return WatchlistTier.TIER_A

        val learnedMac = lookupMacIntel(context, cleanMac)
        if (learnedMac != null &&
            learnedMac.corroboratedHits >= 3 &&
            learnedMac.distinctDays >= 2 &&
            learnedMac.reputationScore >= 0.88
        ) {
            return WatchlistTier.TIER_A
        }
        if (lookupAssignedMacBlock(context, cleanMac) != null) {
            return WatchlistTier.TIER_A
        }

        if (matchInvestigativeMac(context, cleanMac, ssidOrName) != null) {
            return WatchlistTier.TIER_B
        }

        val ouiOrSsid = matchOuiOrSsid(canonicalHardwareOuiMac(cleanMac), ssidOrName, vendor, hasRemoteId = false)
        if (ouiOrSsid != null) {
            return WatchlistTier.TIER_A
        }

        val canonPrefix = canonicalHardwareOuiMac(cleanMac).take(8)
        if (canonPrefix in GENERIC_FLEET_ROUTER_OUIs) {
            return WatchlistTier.TIER_B
        }

        return WatchlistTier.AMBIENT
    }

    fun isTierBInvestigativeCandidate(
        context: Context?,
        mac: String,
        ssidOrName: String? = null,
        vendor: String? = null,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean = classifySignalTier(
        context = context,
        macOrFacet = mac,
        ssidOrName = ssidOrName,
        vendor = vendor,
        advert = advert
    ) == WatchlistTier.TIER_B

}
