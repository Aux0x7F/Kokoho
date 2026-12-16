package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Shared localization (English / Spanish) and Imperial/Metric unit formatting.
 * Defaults to system locale and Imperial units unless overridden in Settings.
 */
object KokohoLocale {
    private const val KEY_LOCALE = "locale_override" // "en" | "es" | "" (system)
    private const val KEY_METRIC = "use_metric_units"

    private fun systemLocaleCode(): String =
        if (Locale.getDefault().language.equals("es", ignoreCase = true)) "es" else "en"

    private val _localeFlow = MutableStateFlow(systemLocaleCode())
    val localeFlow: StateFlow<String> = _localeFlow.asStateFlow()

    fun getLocaleCode(context: Context): String {
        val saved = KokohoPrefsStore.settings(context)
            .getString(KEY_LOCALE, "")
            .orEmpty()
            .trim()
            .lowercase(Locale.US)
        val resolved = if (saved == "en" || saved == "es") saved else systemLocaleCode()
        if (_localeFlow.value != resolved) {
            _localeFlow.value = resolved
        }
        return resolved
    }

    fun isSpanish(context: Context): Boolean = getLocaleCode(context) == "es"

    fun setLocaleOverride(context: Context, code: String) {
        val clean = when (code.trim().lowercase(Locale.US)) {
            "es" -> "es"
            "en" -> "en"
            else -> ""
        }
        KokohoPrefsStore.settings(context).edit {
            putString(KEY_LOCALE, clean)
        }
        val resolved = if (clean == "en" || clean == "es") clean else systemLocaleCode()
        _localeFlow.value = resolved
    }

    fun isMetric(context: Context): Boolean = !KokohoSignatures.isImperialUnits(context)

    fun useMetricUnits(context: Context): Boolean = isMetric(context)

    fun setMetric(context: Context, metric: Boolean) {
        KokohoSignatures.setImperialUnits(context, !metric)
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_METRIC, metric)
        }
    }

    fun t(context: Context, en: String, es: String): String =
        if (isSpanish(context)) es else en

    /**
     * Returns a [Context] configured with Kokoho's active effective locale (`"es"` or `"en"`),
     * ensuring Android `values` / `values-es` string resources honor the in-app language toggle
     * immediately without recreating the process.
     */
    fun localizedContext(context: Context): Context {
        val code = getLocaleCode(context)
        val cfg = Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(code))
        }
        return runCatching { context.createConfigurationContext(cfg) }.getOrDefault(context)
    }

    /**
     * Resolves a string resource (`values/strings.xml` / `values-es/strings.xml`) using Kokoho's
     * active effective locale (`en` or `es`).
     */
    fun resString(context: Context, @StringRes resId: Int, vararg formatArgs: Any): String {
        val res = localizedContext(context).resources
        return if (formatArgs.isEmpty()) res.getString(resId) else res.getString(resId, *formatArgs)
    }

    fun formatDistance(context: Context, meters: Double): String {
        val safeM = meters.coerceAtLeast(0.0)
        return if (isMetric(context)) {
            if (safeM >= 1000.0) {
                String.format(Locale.US, "%.1f km", safeM / 1000.0)
            } else {
                "${safeM.roundToInt()} m"
            }
        } else {
            val feet = safeM * 3.28084
            if (feet >= 1320.0) {
                String.format(Locale.US, "%.1f mi", feet / 5280.0)
            } else {
                "${feet.roundToInt()} ft"
            }
        }
    }

    fun formatAway(context: Context, meters: Double): String {
        val dist = formatDistance(context, meters)
        return if (isSpanish(context)) "a $dist" else "$dist away"
    }

    fun kyrTitle(context: Context): String =
        t(context, "Know Your Rights", "Conoce Tus Derechos")

    fun kyrBody(context: Context): String = if (isSpanish(context)) {
        """
        • Mantén la calma. No corras ni discutas con los agentes.
        • Tienes derecho a guardar silencio. Puedes decir en voz clara:
          "Ejerzo mi derecho a guardar silencio y deseo hablar con un abogado."
        • No abras la puerta de tu casa sin una orden judicial firmada por un juez (con tu nombre y dirección correctos). Pide que la pasen por debajo de la puerta o la muestren en la ventana.
        • No firmes ningún documento sin antes consultar con un abogado.
        • Tienes derecho a grabar en espacios públicos siempre que no interfieras físicamente.
        • Avisa a tu familia o a la red comunitaria de apoyo tan pronto te sea seguro.
        """.trimIndent()
    } else {
        """
        • Stay calm. Do not run, argue, or resist.
        • You have the right to remain silent. Say clearly:
          "I am exercising my right to remain silent and I want to speak with an attorney."
        • Do not open your home door unless officers show a judicial warrant signed by a judge with your correct name and address. Ask them to slide it under the door or hold it to a window.
        • Do not sign anything without speaking to a lawyer first.
        • You have the right to record in public spaces as long as you do not physically interfere.
        • Contact family or your community rapid-response line as soon as it is safe.
        """.trimIndent()
    }

    private val ES_EXACT: Map<String, String> = mapOf(
        "Monitor" to "Monitor",
        "Map" to "Mapa",
        "Search" to "Buscar",
        "Share" to "Compartir",
        "Scan" to "Escanear",
        "Stop" to "Pausar",
        "Pause" to "Pausar",
        "Casual" to "Casual",
        "Attentive" to "Atento",
        "Paranoid" to "Paranoico",
        "Filters" to "Filtros",
        "Utilities" to "Utilidades",
        "Settings" to "Ajustes",
        "Guide" to "Guia",
        "Monitoring" to "Vigilando",
        "Local Private" to "Privado Local",
        "Monitoring · Local Private" to "Vigilando · Privado Local",
        "Monitoring · Local private" to "Vigilando · Privado Local",
        "Local private" to "Privado Local",
        "Sharing live" to "Compartiendo en vivo",
        "Onboard scanning" to "Escaneo integrado",
        "USB scanning" to "Escaneo USB",
        "USB Dropped!" to "¡USB desconectado!",
        "VPN needed for elevated features" to "Se requiere VPN para funciones elevadas",
        "Caution Level" to "Nivel de Precaucion",
        "Radius" to "Radio",
        "Confirm/Refine" to "Confirmar / Afinar",
        "View Details" to "Ver Detalles",
        "Drop Pin" to "Soltar Pin",
        "Back" to "Volver",
        "Scanning · Local Private" to "Escaneando · Privado Local",
        "Standby · Tap Scan to monitor" to "En espera · Toca Escanear para vigilar",
        "No threats detected" to "Sin alertas activas",
        "+ Plate" to "+ Placa",
        "+ Add Plate" to "+ Agregar Placa",
        "Submit Report" to "Enviar Reporte",
        "Report Sighting" to "Reportar Avistamiento",
        "Confirm / Refine" to "Confirmar / Afinar",
        "Confirm / Refine Detection" to "Confirmar / Afinar Deteccion",
        "Report Law Enforcement Sighting" to "Reportar Avistamiento",
        "Report False Positive" to "Reportar Falso Positivo",
        "Submit Bug Report" to "Reportar Falla",
        "False Positive" to "Falso Positivo",
        "Bug Report" to "Reportar Falla",
        "Law Enforcement" to "Agentes / Policia",
        "Save Report" to "Guardar Reporte",
        "Cancel" to "Cancelar",
        "Close" to "Cerrar",
        "Details" to "Detalles",
        "License Plate:" to "Placa:",
        "Open in Plate Ledger" to "Abrir en Registro de Placas",
        "P25 Trunking" to "Radio P25",
        "P25 Trunking Monitor" to "Monitor de Radio P25",
        "Radio Waterfall" to "Espectro de Radio",
        "Antenna Check" to "Prueba de Antena",
        "Detection Logs" to "Registros de Deteccion",
        "Logs" to "Registros",
        "Update App" to "Actualizar App",
        "Check for App Updates" to "Buscar Actualizaciones",
        "Export Diagnostic Logs" to "Exportar Registros de Diagnostico",
        "Crash & Debug Logs" to "Registros de Fallos y Diagnostico",
        "Share / Export Diagnostic Bundle" to "Compartir / Exportar Diagnostico",
        "Clear Crash Log" to "Borrar Registro de Fallos",
        "Web Hub Login" to "Acceso al Tablero Web",
        "Authenticate Web Hub (QR)" to "Autenticar Tablero Web (QR)",
        "Back-sync" to "Sincronizar historial",
        "Share recent local detections from this device" to "Compartir detecciones locales recientes de este dispositivo",
        "Uploading..." to "Subiendo...",
        "Nothing to upload in this window." to "Nada que subir en esta ventana.",
        "About" to "Acerca de",
        "About Kokoho" to "Acerca de Kokoho",
        "Permissions & Background" to "Permisos y Segundo Plano",
        "Permissions & Background Scanning" to "Permisos y Escaneo en Segundo Plano",
        "Background Location" to "Ubicacion en Segundo Plano",
        "Unrestricted Battery Usage" to "Uso de Bateria Sin Restricciones",
        "Granted" to "Concedido",
        "Allow" to "Permitir",
        "Active" to "Activo",
        "Exempt" to "Eximir",
        "Change" to "Cambiar",
        "Alert Sound" to "Sonido de Alerta",
        "Alert Vibration" to "Vibracion de Alerta",
        "Vibrate on Alert" to "Vibrar al Alertar",
        "Keep Screen Awake" to "Mantener Pantalla Encendida",
        "Screen Awake" to "Pantalla Encendida",
        "Confirmed" to "Confirmado",
        "Unconfirmed" to "Sin Confirmar",
        "Suspicious Aircraft" to "Aeronave Sospechosa",
        "Unknown Fleet Router" to "Router de Flotilla Desconocido",
        "Tactical Drone" to "Dron Tactico",
        "Vehicle" to "Vehiculo",
        "Aircraft" to "Aeronave",
        "Agent" to "Agente",
        "Facility" to "Instalacion",
        "Accessory" to "Equipo",
        "Police" to "Policia",
        "Sheriff" to "Alguacil / Sheriff",
        "Fire" to "Bomberos",
        "SAR" to "Rescate (SAR)",
        "Military" to "Militar",
        "Civilian" to "Civil",
        "Commercial" to "Comercial",
        "Reset Filters" to "Restablecer Filtros",
        "Show Military" to "Mostrar Militar",
        "Heat" to "Calor",
        "Dropped Point" to "Punto marcado",
        "Confirm/Adjust" to "Confirmar / Ajustar",
        "New Sighting" to "Nuevo Avistamiento",
        "Pending Review" to "Pendiente de revisión"
    )

    private val ES_REPLACEMENTS: List<Pair<String, String>> = listOf(
        "Monitoring · " to "Vigilando · ",
        "Scanning · " to "Escaneando · ",
        "Local Private" to "Privado Local",
        "Sector Tempo" to "Ritmo del Sector",
        "License Plate:" to "Placa:",
        "Open in Plate Ledger" to "Abrir en Registro de Placas",
        "Confidence:" to "Confianza:",
        "Distance:" to "Distancia:",
        "Accuracy:" to "Precision:",
        "Play audible alert tone when an Alarm-enabled category is detected" to "Reproduce tono audible cuando se detecta una categoria con alarma",
        "Recommended: prevents Android from pausing Wi-Fi & BLE scans when Kokoho is in the background" to "Recomendado: evita que Android pause el escaneo Wi-Fi y BLE en segundo plano",
        "Recommended: exempt Kokoho from battery throttling for continuous RTL-SDR & BLE sweeps" to "Recomendado: evita recortes de bateria para escaneos continuos de radio y BLE",
        "Active: Android Doze will not throttle sensor sweeps" to "Activo: Android no pausara los escaneos en reposo",
        "Granted: unthrottled background Wi-Fi & BLE scanning active" to "Concedido: escaneo Wi-Fi y BLE en segundo plano activo"
    )

    private val ES_TO_EN_EXACT: Map<String, String> by lazy {
        val rev = LinkedHashMap<String, String>()
        for ((en, es) in ES_EXACT) {
            if (!rev.containsKey(es)) {
                rev[es] = en
            }
        }
        rev
    }

    private fun translateToSpanish(raw: String): String {
        if (raw.isBlank()) return raw
        val trimmed = raw.trim()
        ES_EXACT[trimmed]?.let { return raw.replace(trimmed, it) }
        var out = raw
        for ((en, es) in ES_REPLACEMENTS) {
            if (out.contains(en)) out = out.replace(en, es)
        }
        return out
    }

    private fun canonicalizeToEnglish(raw: String): String {
        if (raw.isBlank()) return raw
        val trimmed = raw.trim()
        ES_TO_EN_EXACT[trimmed]?.let { return raw.replace(trimmed, it) }
        var out = raw
        for ((en, es) in ES_REPLACEMENTS) {
            if (out.contains(es)) out = out.replace(es, en)
        }
        return out
    }

    fun translateString(context: Context, raw: String): String {
        if (raw.isBlank()) return raw
        val canonicalEn = canonicalizeToEnglish(raw)
        return if (isSpanish(context)) translateToSpanish(canonicalEn) else canonicalEn
    }

    fun tagCanonicalText(view: android.widget.TextView, canonicalEn: String) {
        view.setTag(R.id.tag_canonical_text, canonicalEn)
    }

    fun tagCanonicalHint(view: android.widget.TextView, canonicalEn: String) {
        view.setTag(R.id.tag_canonical_hint, canonicalEn)
    }

    fun translateViewTree(context: Context, root: android.view.View?) {
        if (root == null) return
        val spanish = isSpanish(context)
        if (root is android.widget.TextView) {
            val cur = root.text?.toString()
            if (!cur.isNullOrBlank()) {
                val tagged = root.getTag(R.id.tag_canonical_text) as? String
                val canonical = if (tagged != null && (cur == tagged || cur == translateToSpanish(tagged))) {
                    tagged
                } else {
                    canonicalizeToEnglish(cur).also { root.setTag(R.id.tag_canonical_text, it) }
                }
                val desired = if (spanish) translateToSpanish(canonical) else canonical
                if (desired != cur) root.text = desired
            }
            val hint = root.hint?.toString()
            if (!hint.isNullOrBlank()) {
                val taggedH = root.getTag(R.id.tag_canonical_hint) as? String
                val canonicalH = if (taggedH != null && (hint == taggedH || hint == translateToSpanish(taggedH))) {
                    taggedH
                } else {
                    canonicalizeToEnglish(hint).also { root.setTag(R.id.tag_canonical_hint, it) }
                }
                val desiredH = if (spanish) translateToSpanish(canonicalH) else canonicalH
                if (desiredH != hint) root.hint = desiredH
            }
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                translateViewTree(context, root.getChildAt(i))
            }
        }
    }
}
