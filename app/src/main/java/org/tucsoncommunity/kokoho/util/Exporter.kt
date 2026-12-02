package org.tucsoncommunity.kokoho.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.tucsoncommunity.kokoho.data.DetectionEntity
import org.tucsoncommunity.kokoho.oui.OuiWatchlist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Exports the match log (CSV with every field, GPX / KML of GPS-tagged
 * matches for any maps app) and the user's watchlist (JSON). Files go to the
 * app cache and leave the phone only through the share sheet the user picks.
 */
object Exporter {

    /** What can be exported, and in which formats. */
    private enum class Scope(val title: String, val formats: List<String>) {
        EVERYTHING("Everything (one JSON file)", listOf("json")),
        SESSION("All nearby devices - this scan (matched or not)", listOf("csv", "json", "kml")),
        HISTORY("All devices ever seen - history", listOf("csv", "json")),
        MATCHES("Match log only", listOf("csv", "json", "gpx", "kml")),
        WATCHLIST("My watchlist entries", listOf("json"))
    }

    private val FORMAT_LABELS = mapOf(
        "csv" to "CSV - spreadsheet (Excel, Sheets)",
        "json" to "JSON - full detail, for tools and scripts",
        "kml" to "KML - map (Google Earth / My Maps)",
        "gpx" to "GPX - map / GPS apps"
    )

    /** Two steps: what to export, then which format. */
    fun showExportMenu(activity: AppCompatActivity) {
        val scopes = Scope.entries
        MaterialAlertDialogBuilder(activity)
            .setTitle("Export")
            .setItems(scopes.map { it.title }.toTypedArray()) { _, which -> chooseFormat(activity, scopes[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Shortcut straight to the device history's formats (CSV / JSON): what Import history reads back. */
    fun showHistoryExport(activity: AppCompatActivity) = chooseFormat(activity, Scope.HISTORY)

    /** The false alerts you marked (History > False alerts), in the match log's formats. */
    fun showFalseAlertExport(activity: AppCompatActivity) {
        val formats = Scope.MATCHES.formats
        MaterialAlertDialogBuilder(activity)
            .setTitle("Export false alerts")
            .setItems(formats.map { FORMAT_LABELS.getValue(it) }.toTypedArray()) { _, which ->
                exportLog(activity, formats[which], "false_alerts", "No false alerts logged yet") {
                    org.tucsoncommunity.kokoho.data.FalseAlerts.rows(activity)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Shortcut straight to the watchlist file (it has one format). */
    fun showWatchlistExport(activity: AppCompatActivity) = exportWatchlist(activity)

    /** Shortcut straight to the "all nearby devices" formats. */
    fun showExportAll(activity: AppCompatActivity) = chooseFormat(activity, Scope.SESSION)

    private fun chooseFormat(activity: AppCompatActivity, scope: Scope) {
        if (scope.formats.size == 1) {
            run(activity, scope, scope.formats[0])
            return
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(scope.title)
            .setItems(scope.formats.map { FORMAT_LABELS.getValue(it) }.toTypedArray()) { _, which ->
                run(activity, scope, scope.formats[which])
            }
            .setNegativeButton("Back") { _, _ -> showExportMenu(activity) }
            .show()
    }

    private fun run(activity: AppCompatActivity, scope: Scope, format: String) {
        when (scope) {
            Scope.MATCHES -> exportLog(activity, format)
            Scope.WATCHLIST -> exportWatchlist(activity)
            Scope.EVERYTHING -> exportEverything(activity)
            else -> exportDevices(activity, scope, format)
        }
    }

    private val flags = DeviceExport.Flags(
        whitelisted = { org.tucsoncommunity.kokoho.data.WhitelistCache.contains(it) },
        favorite = { org.tucsoncommunity.kokoho.data.Favorites.contains(it) }
    )

    /**
     * Runs an export; a failure (out of memory on a huge history, a full disk) says so instead of
     * taking the app down with it.
     */
    private fun launchExport(activity: AppCompatActivity, block: suspend () -> Unit) {
        activity.lifecycleScope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w("Exporter", "export failed", e)
                toast(activity, if (e is OutOfMemoryError) "Export failed: not enough memory for this much data"
                    else "Export failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** Full snapshots include the raw advertisement, RSSI history and positions. */
    private fun sessionDevices() = org.tucsoncommunity.kokoho.service.DeviceRegistry.snapshot()
        .mapNotNull { org.tucsoncommunity.kokoho.service.DeviceRegistry.get(it.mac) }
        .sortedWith(compareByDescending<org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot> { it.best != null }.thenByDescending { it.rssi })

    /**
     * Everything in one JSON file, written to it as it's read: the device history and the match
     * log come from the database a batch at a time, so a long history fits in memory.
     */
    private fun exportEverything(activity: AppCompatActivity) = launchExport(activity) {
        val intentional = org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2.intentionalDetectionRows(activity)
        val session = sessionDevices()
        var emittedMatches = false
        shareWritten(activity, "kokoho_full_export_${stamp()}.json", "application/json", "Export") { out ->
            DeviceExport.writeEverything(
                out, org.tucsoncommunity.kokoho.BuildConfig.VERSION_NAME, session, flags,
                historyBatches = { emptyList() },
                matchBatches = {
                    if (emittedMatches) emptyList() else {
                        emittedMatches = true
                        intentional
                    }
                },
                watchlist = OuiWatchlist.allEntries().filter { it.isCustom }
            )
        }
    }

    private const val BATCH = 500

    private fun exportDevices(activity: AppCompatActivity, scope: Scope, format: String) {
        launchExport(activity) {
            if (scope == Scope.HISTORY) {
                exportLog(activity, format, "detections", "No detections logged yet") {
                    org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2.intentionalDetectionRows(activity)
                }
                return@launchExport
            }
            val session = sessionDevices()
            val (name, text, mime) = withContext(Dispatchers.Default) {
                when (scope) {
                    Scope.SESSION -> {
                        if (session.isEmpty()) return@withContext null
                        when (format) {
                            "csv" -> Triple("nearby_devices", DeviceExport.sessionCsv(session, flags), "text/csv")
                            "kml" -> {
                                if (session.none { it.path.isNotEmpty() }) return@withContext Triple("", "", "nogps")
                                Triple("nearby_devices", DeviceExport.sessionKml(session), "application/vnd.google-earth.kml+xml")
                            }
                            else -> Triple("nearby_devices", DeviceExport.pretty(DeviceExport.sessionJson(session, flags)), "application/json")
                        }
                    }
                    else -> null
                }
            } ?: run {
                toast(activity, if (scope == Scope.SESSION) "No devices heard yet - start scanning first" else "No detections logged yet")
                return@launchExport
            }
            if (mime == "nogps") {
                toast(activity, "No GPS positions yet - turn on location while scanning")
                return@launchExport
            }
            share(activity, "kokoho_${name}_${stamp()}.$format", text, mime, "Export")
        }
    }

    fun exportLog(activity: AppCompatActivity, format: String, name: String = "detections", none: String = "No detections logged yet",
                  load: suspend () -> List<DetectionEntity> = { org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2.intentionalDetectionRows(activity) }) {
        launchExport(activity) {
            val rows = load()
            val usable = if (format == "csv" || format == "json") rows else rows.filter { it.latitude != null && it.longitude != null }
            if (usable.isEmpty()) {
                toast(
                    activity,
                    if (format == "csv" || format == "json") none
                    else "No GPS-tagged detections yet"
                )
                return@launchExport
            }
            val text = when (format) {
                "gpx" -> gpx(usable)
                "kml" -> kml(usable)
                "json" -> DeviceExport.pretty(DeviceExport.matchesJson(usable))
                else -> csv(usable)
            }
            val mime = when (format) {
                "gpx" -> "application/gpx+xml"
                "kml" -> "application/vnd.google-earth.kml+xml"
                "json" -> "application/json"
                else -> "text/csv"
            }
            share(activity, "kokoho_${name}_${stamp()}.$format", text, mime, "Export ${name.replace('_', ' ')}")
        }
    }

    private fun exportWatchlist(activity: AppCompatActivity) {
        launchExport(activity) {
            val json = OuiWatchlist.exportCustomJson(activity)
            share(activity, "kokoho_watchlist_${stamp()}.json", json, "application/json", "Export watchlist")
        }
    }

    fun csv(rows: List<DetectionEntity>): String {
        val sb = StringBuilder("timestamp,mac,label,category,confidence,source,rssi,vendor,device_name,evidence,latitude,longitude\n")
        rows.forEach { r ->
            sb.append(ExportText.local(r.timestamp)).append(',')
                .append(r.mac).append(',')
                .append(q(r.label)).append(',')
                .append(r.category).append(',')
                .append(r.confidence).append(',')
                .append(q(r.source)).append(',')
                .append(r.rssi).append(',')
                .append(q(r.vendor)).append(',')
                .append(q(r.deviceName)).append(',')
                .append(q(r.evidence)).append(',')
                .append(r.latitude ?: "").append(',')
                .append(r.longitude ?: "").append('\n')
        }
        return sb.toString()
    }

    private fun q(s: String?): String = ExportText.csv(s)

    fun gpx(rows: List<DetectionEntity>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"Kokoho\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        rows.forEach { r ->
            sb.append(String.format(Locale.US, "  <wpt lat=\"%.7f\" lon=\"%.7f\">\n", r.latitude, r.longitude))
            sb.append("    <time>").append(ExportText.iso(r.timestamp)).append("</time>\n")
            sb.append("    <name>").append(x(r.label)).append("</name>\n")
            sb.append("    <desc>").append(x("${r.category} ${r.confidence}% - ${r.mac} - ${r.rssi} dBm - ${r.evidence}")).append("</desc>\n")
            sb.append("    <type>").append(x(r.category)).append("</type>\n")
            sb.append("  </wpt>\n")
        }
        sb.append("</gpx>\n")
        return sb.toString()
    }

    fun kml(rows: List<DetectionEntity>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n")
        sb.append("  <name>Kokoho matches</name>\n")
        rows.forEach { r ->
            sb.append("  <Placemark>\n")
            sb.append("    <name>").append(x(r.label)).append("</name>\n")
            sb.append("    <description>").append(x("${ExportText.local(r.timestamp)} - ${r.category} ${r.confidence}% - ${r.mac} - ${r.rssi} dBm")).append("</description>\n")
            sb.append(String.format(Locale.US, "    <Point><coordinates>%.7f,%.7f,0</coordinates></Point>\n", r.longitude, r.latitude))
            sb.append("  </Placemark>\n")
        }
        sb.append("</Document>\n</kml>\n")
        return sb.toString()
    }

    private fun x(s: String): String = ExportText.xml(s)

    internal fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    internal suspend fun share(context: Context, fileName: String, content: String, mime: String, title: String) =
        shareWritten(context, fileName, mime, title) { it.write(content) }

    /** Writes the export file with [write] (on a background thread), then offers it in the share sheet. */
    internal suspend fun shareWritten(context: Context, fileName: String, mime: String, title: String,
                                      write: suspend (java.io.Writer) -> Unit) {
        val uri: Uri? = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            val file = File(dir, fileName)
            try {
                file.bufferedWriter().use { write(it) }
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } catch (e: Exception) {
                file.delete()
                null
            } catch (e: OutOfMemoryError) {
                file.delete() // no half-written file left behind
                throw e
            }
        }
        if (uri == null) {
            toast(context, "Export failed")
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, title))
    }

    private fun toast(context: Context, msg: String) = Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
}
