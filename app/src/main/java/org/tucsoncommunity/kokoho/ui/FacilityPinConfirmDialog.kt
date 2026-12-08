package org.tucsoncommunity.kokoho.ui

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.tucsoncommunity.kokoho.posture.KokohoDirectory
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import java.util.Locale

/**
 * Interactive pin-adjustable confirmation dialog for Intelligence reviewers confirming a
 * `SUSPECTED` emerged facility. Allows editing title, address, and adjusted building coordinates
 * before locking the facility to `CONFIRMED_PIN` (which immediately prunes server solver obs).
 */
object FacilityPinConfirmDialog {

    fun show(
        context: Context,
        loc: KokohoDirectory.FacilityLocation,
        onConfirmed: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        val hintTv = TextView(context).apply {
            text = if (loc.uncertaintyRadiusM != null) {
                "Verify or adjust the building pin coordinates before locking this facility as Confirmed (~${loc.uncertaintyRadiusM.toInt()} m current uncertainty)."
            } else {
                "Verify or adjust the building pin coordinates before locking this facility as Confirmed."
            }
            textSize = 13f
            setPadding(0, 0, 0, dp(10))
        }
        container.addView(hintTv)

        if (loc.candidateBuildings.isNotEmpty()) {
            val candTv = TextView(context).apply {
                text = "Plausible buildings:\n" + loc.candidateBuildings.joinToString("\n") { "  • $it" }
                textSize = 12.5f
                setPadding(0, 0, 0, dp(10))
            }
            container.addView(candTv)
        }

        val titleEt = EditText(context).apply {
            hint = "Facility title"
            setText(loc.title.replace(" Suspected Facility", " Facility", ignoreCase = true))
        }
        val addrEt = EditText(context).apply {
            hint = "Street address (optional)"
            setText(loc.address.removePrefix("Near ").trim())
        }
        val latEt = EditText(context).apply {
            hint = "Latitude"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(String.format(Locale.US, "%.6f", loc.lat))
        }
        val lonEt = EditText(context).apply {
            hint = "Longitude"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(String.format(Locale.US, "%.6f", loc.lon))
        }

        fun addField(label: String, et: EditText) {
            container.addView(TextView(context).apply {
                text = label
                textSize = 11.5f
                setPadding(0, dp(6), 0, dp(2))
            })
            container.addView(et)
        }

        addField("Title", titleEt)
        addField("Address", addrEt)
        addField("Pin Latitude", latEt)
        addField("Pin Longitude", lonEt)

        val scroll = ScrollView(context).apply { addView(container) }

        AlertDialog.Builder(context)
            .setTitle("Confirm & Place Facility Pin")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Lock Confirmed Pin") { _, _ ->
                val lat = latEt.text.toString().trim().toDoubleOrNull()
                val lon = lonEt.text.toString().trim().toDoubleOrNull()
                if (lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                    Toast.makeText(context, "Enter valid latitude and longitude.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                KokohoHubClient.reviewFacilityLocation(
                    context = context,
                    locationId = loc.id,
                    status = "CONFIRMED",
                    lat = lat,
                    lon = lon,
                    title = titleEt.text.toString().trim().ifEmpty { null },
                    address = addrEt.text.toString().trim().ifEmpty { null }
                ) { ok, msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    if (ok) onConfirmed()
                }
            }
            .show()
    }
}
