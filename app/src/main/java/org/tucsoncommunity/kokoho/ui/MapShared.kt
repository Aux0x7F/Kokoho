package org.tucsoncommunity.kokoho.ui

import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import java.util.Locale

/*
 * What the map ([MapFragment] / [RfMap]) and its saved-trace view share: which devices go on
 * the map and how they're described, the dialogs that open when something is tapped, and the
 * shapes drawn around things.
 */

/** One device to draw, from the live registry or a saved trip. */
internal data class MapPin(
    val mac: String, val lat: Double, val lon: Double, val label: String, val flagged: Boolean,
    val color: Int, val details: String,
    /** Pinpointed (see [org.tucsoncommunity.kokoho.detect.Locator]): the circle it is very likely in. */
    val radiusM: Double? = null,
    val whereNote: String = "Position = where your phone was when this device's signal was strongest (approximate).",
    val showDot: Boolean = true,
    val opacity: Double = 1.0,
    val iconKind: MapIcons.BadgeIconKind = MapIcons.BadgeIconKind.CAR,
    val agencyId: String = "DHS_CBP",
    val customIconId: String? = null,
    val groupFacilities: List<org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation> = emptyList(),
    val groupMembers: List<org.tucsoncommunity.kokoho.posture.EvaluatedThreat> = emptyList(),
    val isDroneDome: Boolean = false,
    val isTrackConstrained: Boolean = false,
    /** Innermost max-precision ring (m) anchored inside [radiusM] when tighter precision was achieved. */
    val minPrecisionRadiusM: Double? = null,
    /** Ephemeral faint dashed outer live-drift ring (m) for fresh moving/sparse RF-only ground tracks. */
    val liveDriftRadiusM: Double? = null
)

internal object MapPins {

    /** The live devices [filter] shows, with a position (pinpointed, broadcast or where heard strongest). */
    fun live(context: android.content.Context, devices: List<DeviceRegistry.Snapshot>, filter: DeviceFilter): List<MapPin> =
        devices.mapNotNull { s ->
            val pos = s.place ?: return@mapNotNull null
            val flagged = DeviceColors.isFlagged(s)
            val located = s.located?.takeIf { flagged && s.broadcast == null }
            if (!filter.matches(s) || filter == DeviceFilter.RADIO || filter == DeviceFilter.TALKGROUPS) return@mapNotNull null
            val best = s.best
            MapPin(
                s.mac, pos.lat, pos.lon,
                org.tucsoncommunity.kokoho.data.DeviceNames.of(s.mac) ?: best?.label ?: s.name ?: s.deviceType,
                flagged,
                DeviceColors.forDevice(context, s),
                buildString {
                    append(s.mac)
                    s.vendor?.let { append("\n").append(it) }
                    if (best != null) append("\n${best.category.title} · ${best.tier.label} ${best.confidence}%\n${best.evidence}")
                    if (located != null) append("\nPinpointed ${org.tucsoncommunity.kokoho.detect.Locator.describe(located)}")
                    append("\nStrongest signal: ${s.bestRssi} dBm")
                },
                radiusM = located?.radiusM,
                whereNote = if (s.broadcast != null)
                    "Position = the vehicle's own GPS, broadcast over V2X (exact, not an estimate)."
                else if (located != null)
                    "Position = pinpointed from the signal at the many spots you passed: very likely inside the circle " +
                        "(${located.radiusM.toInt()} m). The more sides you pass it from, the smaller the circle."
                else if (flagged)
                    "Position = where your phone was when this device's signal was strongest (approximate). " +
                        "Drive or walk past it from another side - around the block - to pinpoint it."
                else "Position = where your phone was when this device's signal was strongest (approximate)."
            )
        }
}

internal object MapDialogs {

    /** One device, or a list to pick from when several were heard at the same spot. */
    fun showPins(a: AppCompatActivity, list: List<MapPin>) {
        if (list.isEmpty()) return
        if (list.size == 1) { showPin(a, list[0]); return }
        val sorted = list.sortedByDescending { it.flagged }
        MaterialAlertDialogBuilder(a)
            .setTitle("${list.size} devices here")
            .setItems(sorted.map { (if (it.flagged) "⚠ " else "") + it.label }.toTypedArray()) { _, i -> showPin(a, sorted[i]) }
            .setNegativeButton("Close", null)
            .show()
    }

    fun showPin(a: AppCompatActivity, p: MapPin) {
        if (p.groupFacilities.isNotEmpty() || p.groupMembers.size > 1) {
            showGroupClusterModal(a, p.groupFacilities, p.groupMembers)
            return
        }
        MaterialAlertDialogBuilder(a)
            .setTitle(p.label)
            .setMessage(p.details + "\n\n" + p.whereNote)
            .setPositiveButton("Details") { _, _ -> DeviceActions.openDetails(a, p.mac) }
            .setNegativeButton("Close", null)
            .show()
    }

    /**
     * High-contrast WCAG AAA list modal of probable agents (and any colocated Station/Facility) in a tapped cluster/group.
     * Invokes [onPickFacility] / [onPickDetection] if provided (e.g. to select on map and open contextual footer), else opens Details directly.
     */
    fun showGroupClusterModal(
        a: AppCompatActivity,
        facilities: List<org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation>,
        members: List<org.tucsoncommunity.kokoho.posture.EvaluatedThreat>,
        onPickFacility: ((org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation) -> Unit)? = null,
        onPickDetection: ((org.tucsoncommunity.kokoho.posture.EvaluatedThreat) -> Unit)? = null
    ) {
        val distinctFacilities = facilities.distinctBy { it.id }
            .sortedWith(
                compareBy<org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation> { it.agency.priorityRank }
                    .thenBy { it.title }
            )
        val distinctMembers = members.distinctBy { it.uuid }
            .sortedWith(
                compareBy<org.tucsoncommunity.kokoho.posture.EvaluatedThreat> {
                    if (it.whatCode.equals("FACILITY", ignoreCase = true)) 0 else 1
                }
                    .thenBy { it.agency.priorityRank }
                    .thenBy { it.nearestEdgeDistanceM }
            )
        val totalCount = distinctFacilities.size + distinctMembers.size
        if (totalCount == 0) return
        if (totalCount == 1) {
            if (distinctFacilities.isNotEmpty()) {
                val loc = distinctFacilities.first()
                if (onPickFacility != null) onPickFacility(loc) else DeviceDetailActivity.openLocation(a, loc.id)
            } else {
                val only = distinctMembers.first()
                if (onPickDetection != null) onPickDetection(only) else DeviceActions.openDetails(a, "kokoho:${only.uuid}")
            }
            return
        }
        val nowMs = System.currentTimeMillis()
        val leadFacMember = distinctMembers.firstOrNull { it.whatCode.equals("FACILITY", ignoreCase = true) }
        val modalTitle = when {
            distinctFacilities.isNotEmpty() -> "${distinctFacilities.first().title} & Detections ($totalCount)"
            leadFacMember != null -> "${leadFacMember.title.ifBlank { leadFacMember.friendlyLabel }} & Detections ($totalCount)"
            else -> "Detections Here ($totalCount)"
        }
        KokohoJourneyUi.showModal(
            activity = a,
            title = modalTitle,
            subtitle = if (distinctFacilities.isNotEmpty() || leadFacMember != null) "Select a facility or entity" else "Select an entity"
        ) { body, dismiss ->
            for (loc in distinctFacilities) {
                val addrPart = loc.address.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                val row = KokohoJourneyUi.buildActionRow(
                    ctx = a,
                    title = loc.title,
                    subtitle = "Location · ${loc.agency.friendlyLabel}$addrPart",
                    onClick = {
                        dismiss()
                        if (onPickFacility != null) onPickFacility(loc) else DeviceDetailActivity.openLocation(a, loc.id)
                    }
                )
                body.addView(row)
            }
            for (t in distinctMembers) {
                val isFacMember = t.whatCode.equals("FACILITY", ignoreCase = true)
                val radStr = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatAccuracyRadius(a, t.uncertaintyRadiusM)
                val ageStr = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(nowMs, t.lastSeenMs)
                val hits = t.sightingCount.coerceAtLeast(1)
                val rowTitle = if (isFacMember) {
                    t.title.ifBlank { t.label.ifBlank { t.friendlyLabel } }
                } else {
                    t.label.ifBlank { t.title.ifBlank { t.friendlyLabel } }
                }
                val rowSubtitle = if (isFacMember) {
                    "Facility · ${t.agency.friendlyLabel} · $radStr · ${hits}x · $ageStr"
                } else {
                    "${t.agency.friendlyLabel} · $radStr · ${hits}x · $ageStr"
                }
                val row = KokohoJourneyUi.buildActionRow(
                    ctx = a,
                    title = rowTitle,
                    subtitle = rowSubtitle,
                    onClick = {
                        dismiss()
                        if (onPickDetection != null) onPickDetection(t) else DeviceActions.openDetails(a, "kokoho:${t.uuid}")
                    }
                )
                body.addView(row)
            }
        }
    }

    fun showGroupAgentsModal(
        a: AppCompatActivity,
        members: List<org.tucsoncommunity.kokoho.posture.EvaluatedThreat>,
        onPick: ((org.tucsoncommunity.kokoho.posture.EvaluatedThreat) -> Unit)? = null
    ) {
        showGroupClusterModal(
            a = a,
            facilities = emptyList(),
            members = members,
            onPickFacility = null,
            onPickDetection = onPick
        )
    }

    /** A place where [ssid] was asked for; [hide] takes that network's places off the map. */
    fun showAsked(a: AppCompatActivity, ssid: String, s: org.tucsoncommunity.kokoho.data.ProbeBook.Spot, me: Pair<Double, Double>?, hide: () -> Unit) {
        val df = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        val maker = if (org.tucsoncommunity.kokoho.util.MacUtil.isRandomized(s.mac)) "random address"
            else org.tucsoncommunity.kokoho.detect.VendorDb.macVendor(s.mac) ?: "unknown maker"
        val text = buildString {
            append("Asked for by ${s.mac}  $maker\n")
            append("Last heard here: ${df.format(java.util.Date(s.at))}\n")
            append("Signal: ${s.rssi} dBm\n")
            me?.let { append("Distance: " + org.tucsoncommunity.kokoho.util.Units.distance(
                DeviceRegistry.metersBetween(it.first, it.second, s.lat, s.lon)) + "\n") }
            append("\nWhere this phone was when it heard the strongest request at this spot. The device was within WiFi range of it.")
        }
        MaterialAlertDialogBuilder(a)
            .setTitle(ssid)
            .setMessage(text)
            .setPositiveButton("Hide from map") { _, _ -> hide() }
            .setNegativeButton("Close", null)
            .show()
    }

    /** [me] = your position (lat, lon) for the distance, when known. */
    fun showAircraft(a: AppCompatActivity, p: org.tucsoncommunity.kokoho.online.PoliceAircraft.Plane, hit: org.tucsoncommunity.kokoho.detect.Hit?,
                     me: Pair<Double, Double>?) {
        val text = buildString {
            hit?.let { append(it.evidence).append("\n\n") }
            p.registration?.let { append("Registration: $it\n") }
            p.callsign?.let { append("Callsign: $it\n") }
            p.type?.let { append("Type: $it\n") }
            p.owner?.let { append("Owner / operator: $it\n") }
            p.altitudeFt?.let { append(if (it <= 0) "On the ground\n" else "Altitude: ${org.tucsoncommunity.kokoho.util.Units.altitude(it)}\n") }
            p.speedKt?.let { append(String.format(Locale.US, "Speed: %.0f kt (%s)\n", it, org.tucsoncommunity.kokoho.util.Units.speed(it * 0.514444))) }
            p.trackDeg?.let { append(String.format(Locale.US, "Heading: %.0f°\n", it)) }
            me?.let { append("Distance: " + org.tucsoncommunity.kokoho.util.Units.distance(
                DeviceRegistry.metersBetween(it.first, it.second, p.lat, p.lon)) + "\n") }
            append("ICAO address: ${p.hex.uppercase()}\nSource: community ADS-B (adsb.fi / adsb.lol)")
        }
        MaterialAlertDialogBuilder(a)
            .setTitle(hit?.label ?: (p.registration ?: p.callsign ?: "Aircraft"))
            .setMessage(text)
            .setPositiveButton("OK", null)
            .show()
    }

    fun droneDetails(s: DeviceRegistry.Snapshot, r: org.tucsoncommunity.kokoho.detect.RemoteId.Info) = buildString {
        r.uasId?.let { append("ID: $it\n") }
        r.uaType?.let { append("Type: $it\n") }
        r.status?.let { append("Status: $it\n") }
        r.heightM?.let { append(String.format(Locale.US, "Height: %.0f m\n", it)) }
        r.altitudeGeoM?.let { append(String.format(Locale.US, "Altitude (GPS): %.0f m\n", it)) }
        r.speedMs?.let { append("Speed: " + org.tucsoncommunity.kokoho.util.Units.speed(it) + "\n") }
        r.directionDeg?.let { append("Heading: $it°\n") }
        r.operatorId?.let { append("Operator ID: $it\n") }
        r.selfIdDescription?.let { append("Description: $it\n") }
        append("Radio: ${s.mac} · ${s.rssi} dBm")
    }

    fun showDrone(a: AppCompatActivity, mac: String, text: String) {
        MaterialAlertDialogBuilder(a)
            .setTitle("Drone (Remote ID)")
            .setMessage(text + "\n\nPositions are broadcast by the drone itself (ASTM F3411 Remote ID).")
            .setPositiveButton("Details") { _, _ -> DeviceActions.openDetails(a, mac) }
            .setNegativeButton("Close", null)
            .show()
    }
}

/** Shapes on the map, as (lat, lon) rings (closed: the last point repeats the first). */
internal object MapGeo {
    private const val EARTH_M = 6_371_000.0

    /** The point [distM] metres from ([lat], [lon]) towards [bearingDeg] (clockwise from north). */
    fun offset(lat: Double, lon: Double, distM: Double, bearingDeg: Double): Pair<Double, Double> {
        val d = distM / EARTH_M
        val b = Math.toRadians(bearingDeg)
        val la = Math.toRadians(lat); val lo = Math.toRadians(lon)
        val la2 = kotlin.math.asin(kotlin.math.sin(la) * kotlin.math.cos(d) + kotlin.math.cos(la) * kotlin.math.sin(d) * kotlin.math.cos(b))
        val lo2 = lo + kotlin.math.atan2(kotlin.math.sin(b) * kotlin.math.sin(d) * kotlin.math.cos(la),
            kotlin.math.cos(d) - kotlin.math.sin(la) * kotlin.math.sin(la2))
        return Math.toDegrees(la2) to Math.toDegrees(lo2)
    }

    /** A circle of [radiusM] around a point. */
    fun circle(lat: Double, lon: Double, radiusM: Double, n: Int = 48): List<Pair<Double, Double>> =
        (0..n).map { offset(lat, lon, radiusM, 360.0 * (it % n) / n) }

    /** A wedge from a point: [sweepDeg] wide around [dirDeg], [rangeM] long (a CCTV camera's view). */
    fun wedge(lat: Double, lon: Double, dirDeg: Double, sweepDeg: Double, rangeM: Double): List<Pair<Double, Double>> {
        if (sweepDeg >= 359.0) return circle(lat, lon, rangeM)
        val steps = (sweepDeg / 6).toInt().coerceAtLeast(4)
        val arc = (0..steps).map { offset(lat, lon, rangeM, dirDeg - sweepDeg / 2 + sweepDeg * it / steps) }
        return listOf(lat to lon) + arc + listOf(lat to lon)
    }
}
