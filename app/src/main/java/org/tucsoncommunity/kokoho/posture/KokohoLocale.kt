package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.core.content.edit
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Shared localization (English / Sonoran Spanish es-MX) and Imperial/Metric unit formatting.
 * Defaults to system locale and Imperial units unless overridden in Settings.
 */
object KokohoLocale {
    private const val PREFS = "kokoho_locale_prefs"
    private const val KEY_LOCALE = "locale_override" // "en" | "es" | "" (system)
    private const val KEY_METRIC = "use_metric_units"

    fun getLocaleCode(context: Context): String {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LOCALE, "")
            .orEmpty()
            .trim()
            .lowercase(Locale.US)
        if (saved == "en" || saved == "es") return saved
        return if (Locale.getDefault().language.equals("es", ignoreCase = true)) "es" else "en"
    }

    fun isSpanish(context: Context): Boolean = getLocaleCode(context) == "es"

    fun setLocaleOverride(context: Context, code: String) {
        val clean = when (code.trim().lowercase(Locale.US)) {
            "es" -> "es"
            "en" -> "en"
            else -> ""
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY_LOCALE, clean)
        }
    }

    fun isMetric(context: Context): Boolean = !KokohoSignatures.isImperialUnits(context)

    fun setMetric(context: Context, metric: Boolean) {
        KokohoSignatures.setImperialUnits(context, !metric)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_METRIC, metric)
        }
    }

    fun t(context: Context, en: String, es: String): String =
        if (isSpanish(context)) es else en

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
}
