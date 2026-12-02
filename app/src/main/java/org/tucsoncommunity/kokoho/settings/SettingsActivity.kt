package org.tucsoncommunity.kokoho.settings

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.ui.KokohoJourneyUi
import org.tucsoncommunity.kokoho.util.Permissions
import org.tucsoncommunity.kokoho.util.Prefs
import org.tucsoncommunity.kokoho.util.UpdateChecker
import org.tucsoncommunity.kokoho.util.applySystemBarInsets

/**
 * Kokoho `v1.3.x` Settings Activity.
 *
 * Agency & Location filters now live cleanly in the root `☰ -> Filters` menu (with independent
 * Alarm + Map Eye toggles). Settings focuses on scan rate permissions, privacy, units, alerts,
 * live updates, and diagnostic exports using the unified Subjourney header and WCAG AAA contrast.
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SECTION = "open_section"
        const val SECTION_MAP = "map"
        const val SECTION_NAV = "navigation"
        const val SECTION_DATA = "data"
        const val WAZE_WARNING_SHORT =
            "Use at your own risk. Reports come from third-party services."
        const val WAZE_WARNING =
            "Waze police reports are read through OpenWeb Ninja's Waze API with your own API key."
        const val WAZE_DIRECT_WARNING =
            "Direct reads Waze police reports from Waze itself."

        internal fun screenModeShortLabel(context: android.content.Context, mode: Prefs.ScreenMode): String = when (mode) {
            Prefs.ScreenMode.ALWAYS_ON -> KokohoLocale.t(context, "Always awake", "Siempre encendida")
            Prefs.ScreenMode.ON_WHILE_CHARGING -> KokohoLocale.t(context, "While charging (Default)", "Mientras carga (Por defecto)")
            Prefs.ScreenMode.NORMAL -> KokohoLocale.t(context, "Normal system timeout", "Tiempo de espera normal")
        }

        internal fun screenModeSubtitle(context: android.content.Context, mode: Prefs.ScreenMode): String {
            val modeName = screenModeShortLabel(context, mode)
            val opsecNote = KokohoLocale.t(
                context,
                "Press your phone's physical power button to lock the screen before stowing or setting down your device, and never leave an unlocked phone unattended. Background scanning stays active while locked.",
                "Presiona el boton fisico de encendido para bloquear la pantalla antes de guardar o dejar tu telefono, y nunca dejes el dispositivo desbloqueado sin supervision. El escaneo continua en segundo plano."
            )
            return "$modeName. $opsecNote"
        }
    }

    private data class SearchableRow(
        val view: View,
        val keywords: String
    )

    private data class SearchableSection(
        val container: LinearLayout,
        val rows: MutableList<SearchableRow> = mutableListOf()
    )

    private val sections = mutableListOf<SearchableSection>()
    private var bgPermSubView: TextView? = null
    private var batterySubView: TextView? = null
    internal var screenAwakeSubView: TextView? = null
    private var cautionSubView: TextView? = null
    private var createdDarkUi: Boolean = true
    private var createdLocaleCode: String = "en"

    private val bgLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        bgPermSubView?.text = if (granted || Permissions.hasBackgroundLocation(this)) {
            "Granted: unthrottled background Wi-Fi & BLE scanning active"
        } else {
            "Not granted: allow 'All the time' in Android Location permissions for background scanning"
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KokohoSignatures.ensureLoaded(this)

        val darkUi = KokohoJourneyUi.isDarkUi(this)
        createdDarkUi = darkUi
        createdLocaleCode = KokohoLocale.getLocaleCode(this)
        val bgColor = KokohoPostureEngine.currentPostureColorArgb(this)
        val cardBg = if (darkUi) 0xCC0F172A.toInt() else 0xF5FFFFFF.toInt()
        val cardStroke = KokohoJourneyUi.borderSubtle(this)
        val primaryInk = KokohoJourneyUi.inkPrimary(this)
        val secondaryInk = KokohoJourneyUi.inkSecondary(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.applySystemBarInsets()

        val T = { en: String, es: String -> org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, en, es) }
        val header = KokohoJourneyUi.createSubjourneyHeader(
            activity = this,
            initialTitle = T("Settings", "Ajustes"),
            showCloseAll = false,
            menuItemsProvider = {
                listOf(
                    KokohoJourneyUi.SubjourneyMenuItem(T("Check for App Updates", "Buscar Actualizaciones")) {
                        UpdateChecker.check(this, silent = false)
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(T("Export Diagnostic Logs", "Exportar Registros de Diagnostico")) {
                        exportCrashAndDebugLogs()
                    }
                )
            }
        )
        root.addView(header.root)

        val searchBox = EditText(this).apply {
            hint = T(
                "Search settings (e.g. background, battery, privacy, units, logs)…",
                "Buscar ajustes (ej. idioma, bateria, privacidad, unidades, registros)…"
            )
            setSingleLine(true)
            textSize = 14.5f
            setTextColor(primaryInk)
            setHintTextColor(KokohoJourneyUi.inkMuted(this@SettingsActivity))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(cardBg)
                setStroke(dp(1), cardStroke)
            }
        }
        val searchWrapper = FrameLayout(this).apply {
            setPadding(dp(14), dp(10), dp(14), dp(8))
            addView(searchBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(searchWrapper)

        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(28))
        }
        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(scrollContent)
        }
        root.addView(scrollView)

        fun createSection(titleText: String, subtitleText: String? = null): SearchableSection {
            val secLayout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(cardBg)
                    setStroke(dp(1), cardStroke)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(12)
                }
            }
            val headerBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8))
            }
            val titleTv = TextView(this).apply {
                text = titleText
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryInk)
            }
            headerBox.addView(titleTv)
            if (!subtitleText.isNullOrBlank()) {
                val subTv = TextView(this).apply {
                    text = subtitleText
                    textSize = 13f
                    setTextColor(secondaryInk)
                    setPadding(0, dp(2), 0, 0)
                }
                headerBox.addView(subTv)
            }
            secLayout.addView(headerBox)
            scrollContent.addView(secLayout)
            return SearchableSection(secLayout).also { sections += it }
        }

        fun addSwitchRow(
            section: SearchableSection,
            titleText: String,
            subtitleText: String?,
            checked: Boolean,
            keywords: String = "",
            onChanged: (Boolean) -> Unit
        ): SwitchMaterial {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val sw = SwitchMaterial(this).apply {
                text = titleText
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryInk)
                isChecked = checked
                setOnCheckedChangeListener { _, isOn -> onChanged(isOn) }
            }
            row.addView(sw)
            if (!subtitleText.isNullOrBlank()) {
                val sub = TextView(this).apply {
                    text = subtitleText
                    textSize = 13f
                    setTextColor(secondaryInk)
                    setPadding(dp(4), 0, dp(48), dp(2))
                }
                row.addView(sub)
            }
            section.container.addView(row)
            section.rows += SearchableRow(row, "$titleText ${subtitleText.orEmpty()} $keywords".lowercase())
            return sw
        }

        fun addActionRow(
            section: SearchableSection,
            titleText: String,
            subtitleText: String,
            buttonLabel: String,
            keywords: String = "",
            onClick: (TextView) -> Unit
        ): TextView {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            }
            val t = TextView(this).apply {
                text = titleText
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryInk)
            }
            val s = TextView(this).apply {
                text = subtitleText
                textSize = 13f
                setTextColor(secondaryInk)
                setPadding(0, dp(2), 0, 0)
            }
            textCol.addView(t)
            textCol.addView(s)

            val btn = MaterialButton(this).apply {
                text = buttonLabel
                isAllCaps = false
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                cornerRadius = dp(10)
                backgroundTintList = android.content.res.ColorStateList.valueOf(KokohoJourneyUi.surfaceElevated(this@SettingsActivity))
                setTextColor(primaryInk)
                strokeColor = android.content.res.ColorStateList.valueOf(KokohoJourneyUi.borderStrong(this@SettingsActivity))
                strokeWidth = dp(1)
                setOnClickListener { onClick(s) }
            }
            row.addView(textCol)
            row.addView(btn)
            section.container.addView(row)
            section.rows += SearchableRow(row, "$titleText $subtitleText $buttonLabel $keywords".lowercase())
            return s
        }

        // ---- SECTION 1: High-Rate Background Scanning & Permissions ----
        val secPermissions = createSection(
            T("Scan Rate & Background Permissions", "Velocidad de Escaneo y Permisos"),
            T(
                "Grant background location and unrestricted battery so BLE, Wi-Fi, and USB SDR never throttle while driving with the screen off.",
                "Permite ubicacion en segundo plano y bateria sin restricciones para que BLE, Wi-Fi y radio SDR no se pausen al manejar con la pantalla apagada."
            )
        )

        bgPermSubView = addActionRow(
            section = secPermissions,
            titleText = T("Background Location ('Allow all the time')", "Ubicacion en Segundo Plano ('Permitir todo el tiempo')"),
            subtitleText = if (Permissions.hasBackgroundLocation(this)) {
                T("Granted: unthrottled background Wi-Fi & BLE scanning active", "Concedido: escaneo Wi-Fi y BLE continuo en segundo plano activo")
            } else {
                T("Recommended: prevents Android from pausing Wi-Fi & BLE scans when Kokoho is in the background", "Recomendado: evita que Android pause el escaneo Wi-Fi y BLE en segundo plano")
            },
            buttonLabel = if (Permissions.hasBackgroundLocation(this)) T("Granted", "Concedido") else T("Allow", "Permitir"),
            keywords = "background location ubicacion scan rate permissions permisos wifi ble"
        ) { _ ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !Permissions.hasBackgroundLocation(this)) {
                bgLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            } else {
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null)
                        )
                    )
                }
            }
        }

        batterySubView = addActionRow(
            section = secPermissions,
            titleText = T("Unrestricted Battery Usage", "Uso de Bateria Sin Restricciones"),
            subtitleText = if (Permissions.isIgnoringBatteryOptimizations(this)) {
                T("Active: Android Doze will not throttle sensor sweeps", "Activo: Android no pausara los barridos en reposo")
            } else {
                T("Recommended: exempt Kokoho from battery throttling for continuous RTL-SDR & BLE sweeps", "Recomendado: exime a Kokoho del ahorro de bateria para barridos continuos de radio y BLE")
            },
            buttonLabel = if (Permissions.isIgnoringBatteryOptimizations(this)) T("Active", "Activo") else T("Exempt", "Eximir"),
            keywords = "battery bateria optimization unrestricted doze scan rate"
        ) { _ ->
            runCatching { startActivity(Permissions.batteryOptimizationExemptionIntent(this)) }
        }

        // ---- SECTION 2: Privacy ----
        val secPrivacy = createSection(
            T("Privacy", "Privacidad"),
            T(
                "Sharing defaults to OFF on every startup. Use the top-bar Share / Stop button when you choose to contribute.",
                "Compartir inicia APAGADO cada vez. Usa el boton Compartir / Pausar arriba cuando decidas colaborar."
            )
        )

        addSwitchRow(
            section = secPrivacy,
            titleText = T("Allow Observation Sharing (Share Button)", "Permitir Compartir Observaciones (Boton Compartir)"),
            subtitleText = T(
                "Master switch for the top-bar Share / Stop button. Turning this off purges contributed observations immediately.",
                "Interruptor principal del boton Compartir. Apagarlo borra de inmediato las observaciones aportadas."
            ),
            checked = KokohoSignatures.isContributionAllowedInSettings(this),
            keywords = "privacy privacidad contribute observations share compartir stop server purge"
        ) { isOn ->
            KokohoSignatures.setContributionAllowedInSettings(this, isOn)
            Toast.makeText(
                this,
                if (isOn) T("Sharing capability enabled (currently stopped until you tap Share)", "Compartir habilitado (pausado hasta que toques Compartir)")
                else T("Sharing disabled & observations purged", "Compartir desactivado y observaciones borradas"),
                Toast.LENGTH_SHORT
            ).show()
        }

        addSwitchRow(
            section = secPrivacy,
            titleText = T("Self-Hosted Push Alerts", "Alertas Comunitarias Directas"),
            subtitleText = T(
                "Uses zero Google Play Services. Receives real-time Auxnet sector updates.",
                "Sin servicios de Google. Recibe avisos en tiempo real de tu sector."
            ),
            checked = KokohoSignatures.isPushNotificationsEnabled(this),
            keywords = "privacy push notifications alerts alertas self hosted"
        ) { isOn ->
            KokohoSignatures.setPushNotificationsEnabled(this, isOn)
        }

        // ---- SECTION 3: Units, Alerts & Diagnostics ----
        val secDisplay = createSection(
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Localization, Units & Alerts", "Idioma, Unidades y Alertas"),
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                this,
                "Language preference, distance formatting, alert sound/vibration, and diagnostics.",
                "Preferencia de idioma, formato de distancia, sonido/vibracion de alertas y diagnosticos."
            )
        )

        val locRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val locLabelCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(this@SettingsActivity).apply {
                text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this@SettingsActivity, "Localization", "Idioma")
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryInk)
            })
            addView(TextView(this@SettingsActivity).apply {
                text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                    this@SettingsActivity,
                    "Auto-detects system language; tap a flag to override.",
                    "Detecta el idioma del sistema; toca una bandera para cambiar."
                )
                textSize = 12f
                setTextColor(secondaryInk)
            })
        }
        val locRadioGroup = android.widget.RadioGroup(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val rbUs = android.widget.RadioButton(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = "\uD83C\uDDFA\uD83C\uDDF8"
                textSize = 18f
                setTextColor(primaryInk)
                buttonTintList = android.content.res.ColorStateList.valueOf(KokohoJourneyUi.accentFill(this@SettingsActivity))
                setPadding(dp(4), 0, dp(10), 0)
            }
            val rbMx = android.widget.RadioButton(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = "\uD83C\uDDF2\uD83C\uDDFD"
                textSize = 18f
                setTextColor(primaryInk)
                buttonTintList = android.content.res.ColorStateList.valueOf(KokohoJourneyUi.accentFill(this@SettingsActivity))
                setPadding(dp(4), 0, dp(4), 0)
            }
            addView(rbUs)
            addView(rbMx)
            val isEs = org.tucsoncommunity.kokoho.posture.KokohoLocale.isSpanish(this@SettingsActivity)
            check(if (isEs) rbMx.id else rbUs.id)
            setOnCheckedChangeListener { _, checkedId ->
                val next = if (checkedId == rbMx.id) "es" else "en"
                org.tucsoncommunity.kokoho.posture.KokohoLocale.setLocaleOverride(this@SettingsActivity, next)
                recreate()
            }
        }
        locRow.addView(locLabelCol)
        locRow.addView(locRadioGroup)
        secDisplay.container.addView(locRow)
        secDisplay.rows += SearchableRow(locRow, "localization idioma language spanish english")

        addActionRow(
            section = secDisplay,
            titleText = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Distance Units", "Unidades de Distancia"),
            subtitleText = if (KokohoSignatures.isImperialUnits(this)) {
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Imperial (ft / mi), Default", "Imperial (pies / millas), Por defecto")
            } else {
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Metric (m / km)", "Metrico (m / km)")
            },
            buttonLabel = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Change", "Cambiar"),
            keywords = "units imperial metric miles feet kilometers meters distance localization language spanish"
        ) { subTv ->
            KokohoJourneyUi.showActionSheetModal(
                this,
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Distance Units", "Unidades de Distancia"),
                listOf(
                    KokohoJourneyUi.SubjourneyMenuItem(org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Imperial (ft / mi), Default", "Imperial (pies / millas), Por defecto")) {
                        KokohoSignatures.setImperialUnits(this, true)
                        subTv.text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Imperial (ft / mi), Default", "Imperial (pies / millas), Por defecto")
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Metric (m / km)", "Metrico (m / km)")) {
                        KokohoSignatures.setImperialUnits(this, false)
                        subTv.text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Metric (m / km)", "Metrico (m / km)")
                    }
                )
            )
        }

        fun themeModeLabel(mode: String): String = when (mode) {
            Prefs.THEME_DAY_NIGHT -> T("Day/Night (Solar Cycle)", "Dia/Noche (Ciclo Solar)")
            Prefs.THEME_LIGHT -> T("Light", "Claro")
            Prefs.THEME_DARK -> T("Dark", "Oscuro")
            else -> T("System (Default)", "Sistema (Por defecto)")
        }

        addActionRow(
            section = secDisplay,
            titleText = T("Map & Surface Theme", "Tema de Mapa e Interfaz"),
            subtitleText = themeModeLabel(Prefs.themeMode(this)),
            buttonLabel = T("Change", "Cambiar"),
            keywords = "theme dark light day night solar system map appearance tema oscuro claro"
        ) { subTv ->
            KokohoJourneyUi.showActionSheetModal(
                this,
                T("Map & Surface Theme", "Tema de Mapa e Interfaz"),
                listOf(
                    KokohoJourneyUi.SubjourneyMenuItem(themeModeLabel(Prefs.THEME_SYSTEM)) {
                        Prefs.setThemeMode(this, Prefs.THEME_SYSTEM)
                        subTv.text = themeModeLabel(Prefs.THEME_SYSTEM)
                        recreate()
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(themeModeLabel(Prefs.THEME_DAY_NIGHT)) {
                        Prefs.setThemeMode(this, Prefs.THEME_DAY_NIGHT)
                        subTv.text = themeModeLabel(Prefs.THEME_DAY_NIGHT)
                        recreate()
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(themeModeLabel(Prefs.THEME_LIGHT)) {
                        Prefs.setThemeMode(this, Prefs.THEME_LIGHT)
                        subTv.text = themeModeLabel(Prefs.THEME_LIGHT)
                        recreate()
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(themeModeLabel(Prefs.THEME_DARK)) {
                        Prefs.setThemeMode(this, Prefs.THEME_DARK)
                        subTv.text = themeModeLabel(Prefs.THEME_DARK)
                        recreate()
                    }
                )
            )
        }

        screenAwakeSubView = addActionRow(
            section = secDisplay,
            titleText = T("Keep Screen Awake (Wakelock)", "Mantener Pantalla Activa"),
            subtitleText = screenModeSubtitle(this, Prefs.screenMode(this)),
            buttonLabel = T("Change", "Cambiar"),
            keywords = "wakelock screen awake keep on timeout lock power button display pantalla activa bloqueo"
        ) { subTv ->
            KokohoJourneyUi.showActionSheetModal(
                this,
                T("Keep Screen Awake (Wakelock)", "Mantener Pantalla Activa"),
                listOf(
                    KokohoJourneyUi.SubjourneyMenuItem(screenModeShortLabel(this, Prefs.ScreenMode.ON_WHILE_CHARGING)) {
                        Prefs.setScreenMode(this, Prefs.ScreenMode.ON_WHILE_CHARGING)
                        org.tucsoncommunity.kokoho.ui.ScreenAwake.apply(this)
                        subTv.text = screenModeSubtitle(this, Prefs.ScreenMode.ON_WHILE_CHARGING)
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(screenModeShortLabel(this, Prefs.ScreenMode.ALWAYS_ON)) {
                        Prefs.setScreenMode(this, Prefs.ScreenMode.ALWAYS_ON)
                        org.tucsoncommunity.kokoho.ui.ScreenAwake.apply(this)
                        subTv.text = screenModeSubtitle(this, Prefs.ScreenMode.ALWAYS_ON)
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(screenModeShortLabel(this, Prefs.ScreenMode.NORMAL)) {
                        Prefs.setScreenMode(this, Prefs.ScreenMode.NORMAL)
                        org.tucsoncommunity.kokoho.ui.ScreenAwake.apply(this)
                        subTv.text = screenModeSubtitle(this, Prefs.ScreenMode.NORMAL)
                    }
                )
            )
        }
        screenAwakeSubView?.text = screenModeSubtitle(this, Prefs.screenMode(this))

        cautionSubView = addActionRow(
            section = secDisplay,
            titleText = T("Caution Level", "Nivel de Precaucion"),
            subtitleText = cautionRowSubtitle(Prefs.cautionLevel(this)),
            buttonLabel = T("Cycle", "Cambiar"),
            keywords = "caution level radius paranoid attentive casual alert visibility flight aircraft drone precaucion radio"
        ) { subTv ->
            val next = Prefs.cycleCautionLevel(this)
            subTv.text = cautionRowSubtitle(next)
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.clearFlightTracksForFilterChange()
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.requestEvaluationAsync(this, urgent = true)
            val trendsWindowMs = org.tucsoncommunity.kokoho.posture.KokohoHubClient.activeMapTrendsWindowMs(this)
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchStateSnapshot(this) {}
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.syncHistoricalEntities(this, explicitWindowMs = trendsWindowMs) {}
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(this, target = null, windowMs = trendsWindowMs) {}
        }

        addSwitchRow(
            section = secDisplay,
            titleText = T("Alert Sound", "Sonido de Alerta"),
            subtitleText = T(
                "Play audible alert tone when an Alarm-enabled category is detected",
                "Reproduce tono audible cuando se detecta una categoria con alarma"
            ),
            checked = Prefs.soundEnabled(this),
            keywords = "alert sound sonido audio tone beep"
        ) { isOn ->
            Prefs.setSoundEnabled(this, isOn)
        }

        addSwitchRow(
            section = secDisplay,
            titleText = T("Alert Vibration", "Vibracion de Alerta"),
            subtitleText = T(
                "Vibrate when Monitor posture escalates",
                "Vibrar cuando sube el nivel de alerta en el Monitor"
            ),
            checked = Prefs.vibrateEnabled(this),
            keywords = "alert vibrate vibration vibracion haptic"
        ) { isOn ->
            Prefs.setVibrateEnabled(this, isOn)
        }

        addActionRow(
            section = secDisplay,
            titleText = T("Live App Updates", "Actualizaciones de la App"),
            subtitleText = T(
                "Check Kokoho Hub (${KokohoHubClient.hubUrl(this)}) for newer releases on your channel (${org.tucsoncommunity.kokoho.BuildConfig.RELEASE_CHANNEL})",
                "Revisar en el servidor (${KokohoHubClient.hubUrl(this)}) si hay una version nueva en tu canal (${org.tucsoncommunity.kokoho.BuildConfig.RELEASE_CHANNEL})"
            ),
            buttonLabel = T("Check Now", "Revisar"),
            keywords = "update actualizar live apk version upgrade"
        ) { _ ->
            UpdateChecker.check(this, silent = false)
        }

        addActionRow(
            section = secDisplay,
            titleText = T("Export Crash & Debug Logs", "Exportar Registros de Fallos"),
            subtitleText = T(
                "Share crash_log.txt, SDR telemetry, and process logcat for diagnostics",
                "Comparte crash_log.txt, telemetria SDR y registros para diagnostico"
            ),
            buttonLabel = T("Export", "Exportar"),
            keywords = "crash log debug export exportar diagnostics share bug report"
        ) { _ ->
            exportCrashAndDebugLogs()
        }

        searchBox.doAfterTextChanged { editable ->
            val q = editable?.toString()?.trim()?.lowercase().orEmpty()
            for (sec in sections) {
                if (q.isEmpty()) {
                    sec.container.visibility = View.VISIBLE
                    for (r in sec.rows) r.view.visibility = View.VISIBLE
                } else {
                    var anyVisible = false
                    for (r in sec.rows) {
                        val match = r.keywords.contains(q)
                        r.view.visibility = if (match) View.VISIBLE else View.GONE
                        if (match) anyVisible = true
                    }
                    sec.container.visibility = if (anyVisible) View.VISIBLE else View.GONE
                }
            }
        }

        KokohoLocale.translateViewTree(this, root)
        setContentView(root)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                KokohoLocale.localeFlow.collect { code ->
                    if (code != createdLocaleCode && !isFinishing && !isDestroyed) {
                        recreate()
                    }
                }
            }
        }
    }

    private fun cautionRowSubtitle(level: Prefs.FlightCautionLevel): String {
        val rMi = Prefs.cautionRadiusMilesFloat(this)
        val rStr = if (kotlin.math.abs(rMi - kotlin.math.round(rMi)) < 0.01f) "${kotlin.math.round(rMi).toInt()} mi" else String.format(java.util.Locale.US, "%.1f mi", rMi)
        return when (level) {
            Prefs.FlightCautionLevel.PARANOID -> KokohoLocale.t(
                this,
                "Paranoid: alerts and shows Low+ single-signal detections, drones, and flights within $rStr Radius",
                "Paranoico: alerta y muestra detecciones de nivel Bajo+, drones y vuelos dentro de $rStr"
            )
            Prefs.FlightCautionLevel.ATTENTIVE -> KokohoLocale.t(
                this,
                "Attentive (Default): alerts and shows Medium+ corroborated detections and agencies within $rStr Radius",
                "Atento (Por defecto): alerta y muestra detecciones corroboradas y agencias dentro de $rStr"
            )
            Prefs.FlightCautionLevel.CASUAL -> KokohoLocale.t(
                this,
                "Casual: alerts only on Confirmed reports within $rStr Radius; Medium+ detections still appear quietly on Map",
                "Casual: alerta solo en reportes Confirmados dentro de $rStr; detecciones moderadas siguen visibles en el Mapa"
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (KokohoJourneyUi.isDarkUi(this) != createdDarkUi || KokohoLocale.getLocaleCode(this) != createdLocaleCode) {
            recreate()
            return
        }
        bgPermSubView?.text = if (Permissions.hasBackgroundLocation(this)) {
            KokohoLocale.t(this, "Granted: unthrottled background Wi-Fi & BLE scanning active", "Concedido: escaneo Wi-Fi y BLE continuo en segundo plano activo")
        } else {
            KokohoLocale.t(this, "Recommended: prevents Android from pausing Wi-Fi & BLE scans when Kokoho is in the background", "Recomendado: evita que Android pause el escaneo Wi-Fi y BLE en segundo plano")
        }
        batterySubView?.text = if (Permissions.isIgnoringBatteryOptimizations(this)) {
            KokohoLocale.t(this, "Active: Android Doze will not throttle sensor sweeps", "Activo: Android no pausara los barridos en reposo")
        } else {
            KokohoLocale.t(this, "Recommended: exempt Kokoho from battery throttling for continuous RTL-SDR & BLE sweeps", "Recomendado: exime a Kokoho del ahorro de bateria para barridos continuos de radio y BLE")
        }
        screenAwakeSubView?.text = screenModeSubtitle(this, Prefs.screenMode(this))
        cautionSubView?.text = cautionRowSubtitle(Prefs.cautionLevel(this))
    }

    private fun exportCrashAndDebugLogs() {
        val sb = StringBuilder()
        sb.appendLine("=== KOKOHO DIAGNOSTIC & CRASH LOG EXPORT ===")
        sb.appendLine("Version: ${org.tucsoncommunity.kokoho.BuildConfig.VERSION_NAME} (${org.tucsoncommunity.kokoho.BuildConfig.VERSION_CODE})")
        sb.appendLine("Timestamp: ${java.util.Date()}")
        sb.appendLine()

        val crashFile = java.io.File(filesDir, "crash_log.txt")
        sb.appendLine("--- crash_log.txt ---")
        if (crashFile.exists()) {
            sb.appendLine(runCatching { crashFile.readText().takeLast(32_000) }.getOrDefault("(read error)"))
        } else {
            sb.appendLine("(No crash_log.txt recorded)")
        }
        sb.appendLine()

        sb.appendLine("--- Recent SDR RadioLog ---")
        for (r in org.tucsoncommunity.kokoho.sdr.RadioLog.current().take(30)) {
            sb.appendLine("${r.mhz} MHz | name=${r.name ?: "none"} | snr=${r.peakSnrDb} dB | last=${r.lastSeen}")
        }
        sb.appendLine()

        sb.appendLine("--- Recent Process Logcat ---")
        runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "250"))
            val logText = proc.inputStream.bufferedReader().use { it.readText() }
            sb.appendLine(logText.takeLast(32_000))
        }

        val fullReport = sb.toString()
        KokohoJourneyUi.showActionSheetModal(
            this,
            "Crash & Debug Logs",
            listOf(
                KokohoJourneyUi.SubjourneyMenuItem("Share / Export Diagnostic Bundle") {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Kokoho Crash & Debug Logs")
                        putExtra(Intent.EXTRA_TEXT, fullReport)
                    }
                    startActivity(Intent.createChooser(share, "Export Crash & Debug Logs"))
                },
                KokohoJourneyUi.SubjourneyMenuItem("Clear Crash Log") {
                    runCatching { if (crashFile.exists()) crashFile.delete() }
                    Toast.makeText(this, "Crash log cleared", Toast.LENGTH_SHORT).show()
                }
            )
        )
    }
}
