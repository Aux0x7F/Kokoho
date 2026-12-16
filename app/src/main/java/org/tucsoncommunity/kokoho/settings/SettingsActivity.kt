package org.tucsoncommunity.kokoho.settings

import android.Manifest
import android.content.Context
import android.content.Intent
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
import android.widget.RadioButton
import android.widget.RadioGroup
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
import org.tucsoncommunity.kokoho.BuildConfig
import org.tucsoncommunity.kokoho.capture.ScanSchedulerTelemetry
import org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor
import org.tucsoncommunity.kokoho.posture.DeviceTrustManager
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.ui.KokohoJourneyUi
import org.tucsoncommunity.kokoho.ui.ScreenAwake
import org.tucsoncommunity.kokoho.ui.StatusWidget
import org.tucsoncommunity.kokoho.util.Permissions
import org.tucsoncommunity.kokoho.util.Prefs
import org.tucsoncommunity.kokoho.util.UpdateChecker
import org.tucsoncommunity.kokoho.util.applySystemBarInsets

/**
 * Kokoho `v1.5.x` Settings Activity.
 *
 * Organized into three focused sections (Caution Level lives solely in Map Filters):
 *  1. Privacy & Sharing: Seat/Enrollment status, Allow Sharing, Self-Hosted Push Alerts.
 *  2. Preferences: Theme, Language, Units, Screen Awake, Audio/Vibration Alerts.
 *  3. System: Background Scanning & Battery Exemption, Sensor Health Summary, Detection Log
 *     (native `KokohoDatabaseV2`-backed viewer), Export Diagnostic & Crash Logs, OTA Updates,
 *     Clear Cache, and Version/Build info.
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SECTION = "open_section"
        const val SECTION_MAP = "map"
        const val SECTION_NAV = "navigation"
        const val SECTION_DATA = "data"

        internal fun screenModeShortLabel(context: Context, mode: Prefs.ScreenMode): String = when (mode) {
            Prefs.ScreenMode.ALWAYS_ON -> KokohoLocale.t(context, "Always awake", "Siempre encendida")
            Prefs.ScreenMode.ON_WHILE_CHARGING -> KokohoLocale.t(context, "While charging (Default)", "Mientras carga (Por defecto)")
            Prefs.ScreenMode.NORMAL -> KokohoLocale.t(context, "Normal system timeout", "Tiempo de espera normal")
        }

        internal fun screenModeSubtitle(context: Context, mode: Prefs.ScreenMode): String {
            val modeName = screenModeShortLabel(context, mode)
            val opsecNote = KokohoLocale.t(
                context,
                "Press your phone's physical power button to lock the screen before stowing or setting down your device, and never leave an unlocked phone unattended. Background scanning stays active while locked.",
                "Presiona el boton fisico de encendido para bloquear la pantalla antes de guardar o dejar tu telefono, y nunca dejes el dispositivo desbloqueado sin supervision. El escaneo continua en segundo plano."
            )
            return "$modeName. $opsecNote"
        }

        internal fun seatStatusSummary(context: Context): String {
            val enrolled = DeviceTrustManager.isEnrolled(context)
            return if (enrolled) {
                val roles = DeviceTrustManager.enrolledRoles(context)
                    .joinToString(", ") { it.lowercase().replaceFirstChar { c -> c.uppercase() } }
                    .ifBlank { "Responder" }
                KokohoLocale.t(context, "Seated ($roles)", "Asiento activo ($roles)")
            } else {
                KokohoLocale.t(
                    context,
                    "Public Mode (Unseated): Monitor, Map, and Search work without an invite",
                    "Modo Publico (Sin asiento): Monitor, Mapa y Busqueda funcionan sin invitacion"
                )
            }
        }
    }

    private data class SearchableRow(
        val view: View,
        val keywords: String
    )

    private data class SearchableSection(
        val title: String,
        val container: LinearLayout,
        val rows: MutableList<SearchableRow> = mutableListOf()
    )

    private val sections = mutableListOf<SearchableSection>()
    private var seatStatusSubView: TextView? = null
    private var bgPermSubView: TextView? = null
    private var batterySubView: TextView? = null
    internal var screenAwakeSubView: TextView? = null
    internal var sensorHealthSubView: TextView? = null
    internal var detectionLogSubView: TextView? = null
    private var removeHealthListener: (() -> Unit)? = null
    private var createdDarkUi: Boolean = true
    private var createdLocaleCode: String = "en"

    private val bgLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        bgPermSubView?.text = if (granted || Permissions.hasBackgroundLocation(this)) {
            KokohoLocale.t(this, "Granted: unthrottled background Wi-Fi & BLE scanning active", "Concedido: escaneo Wi-Fi y BLE continuo en segundo plano activo")
        } else {
            KokohoLocale.t(this, "Not granted: allow 'All the time' in Android Location permissions for background scanning", "No concedido: permite 'Todo el tiempo' en permisos de ubicacion para escaneo en segundo plano")
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    internal fun sectionTitlesForTest(): List<String> = sections.map { it.title }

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

        val T = { en: String, es: String -> KokohoLocale.t(this, en, es) }
        val header = KokohoJourneyUi.createSubjourneyHeader(
            activity = this,
            initialTitle = T("Settings", "Ajustes"),
            showCloseAll = false,
            menuItemsProvider = {
                listOf(
                    KokohoJourneyUi.SubjourneyMenuItem(T("Detection Log", "Registro de Detecciones")) {
                        DetectionLogSheet.show(this)
                    },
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
                "Search settings (e.g. theme, language, sensor, log, cache)...",
                "Buscar ajustes (ej. tema, idioma, sensor, registro, cache)..."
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
            headerBox.addView(TextView(this).apply {
                text = titleText
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryInk)
            })
            if (!subtitleText.isNullOrBlank()) {
                headerBox.addView(TextView(this).apply {
                    text = subtitleText
                    textSize = 13f
                    setTextColor(secondaryInk)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            secLayout.addView(headerBox)
            scrollContent.addView(secLayout)
            return SearchableSection(titleText, secLayout).also { sections += it }
        }

        fun addInfoRow(
            section: SearchableSection,
            titleText: String,
            subtitleText: String,
            keywords: String = ""
        ): TextView {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            row.addView(TextView(this).apply {
                text = titleText
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryInk)
            })
            val sub = TextView(this).apply {
                text = subtitleText
                textSize = 13f
                setTextColor(secondaryInk)
                setPadding(0, dp(2), 0, 0)
            }
            row.addView(sub)
            section.container.addView(row)
            section.rows += SearchableRow(row, "$titleText $subtitleText $keywords".lowercase())
            return sub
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
                row.addView(TextView(this).apply {
                    text = subtitleText
                    textSize = 13f
                    setTextColor(secondaryInk)
                    setPadding(dp(4), 0, dp(48), dp(2))
                })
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

        // ---- SECTION 1: Privacy & Sharing ----
        val secPrivacy = createSection(
            T("Privacy & Sharing", "Privacidad y Compartir"),
            T(
                "Sharing defaults to OFF on every startup. Use the top-bar Share / Stop button when you choose to contribute.",
                "Compartir inicia APAGADO cada vez. Usa el boton Compartir / Pausar arriba cuando decidas colaborar."
            )
        )

        seatStatusSubView = addInfoRow(
            section = secPrivacy,
            titleText = T("Seat & Enrollment Status", "Estado de Asiento e Inscripcion"),
            subtitleText = seatStatusSummary(this),
            keywords = "seat enrollment status responder validator public invite asiento"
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

        // ---- SECTION 2: Preferences ----
        val secPreferences = createSection(
            T("Preferences", "Preferencias"),
            T(
                "Theme, language, distance units, screen awake mode, and audio/vibration alerts.",
                "Tema, idioma, unidades de distancia, pantalla activa y alertas de sonido o vibracion."
            )
        )

        fun themeModeLabel(mode: String): String = when (mode) {
            Prefs.THEME_DAY_NIGHT -> T("Day/Night (Solar Cycle)", "Dia/Noche (Ciclo Solar)")
            Prefs.THEME_LIGHT -> T("Light", "Claro")
            Prefs.THEME_DARK -> T("Dark", "Oscuro")
            else -> T("System (Default)", "Sistema (Por defecto)")
        }

        addActionRow(
            section = secPreferences,
            titleText = T("Theme", "Tema"),
            subtitleText = themeModeLabel(Prefs.themeMode(this)),
            buttonLabel = T("Change", "Cambiar"),
            keywords = "theme dark light day night solar system map appearance tema oscuro claro"
        ) { subTv ->
            KokohoJourneyUi.showActionSheetModal(
                this,
                T("Theme", "Tema"),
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

        val locRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val locLabelCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(this@SettingsActivity).apply {
                text = T("Language", "Idioma")
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryInk)
            })
            addView(TextView(this@SettingsActivity).apply {
                text = T(
                    "English or Spanish (auto-detects system language).",
                    "Ingles o Espanol (detecta el idioma del sistema)."
                )
                textSize = 12.5f
                setTextColor(secondaryInk)
            })
        }
        val locRadioGroup = RadioGroup(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val rbEn = RadioButton(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = "English"
                textSize = 13.5f
                setTextColor(primaryInk)
                buttonTintList = android.content.res.ColorStateList.valueOf(KokohoJourneyUi.accentFill(this@SettingsActivity))
                setPadding(dp(4), 0, dp(10), 0)
            }
            val rbEs = RadioButton(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = T("Spanish", "Espanol")
                textSize = 13.5f
                setTextColor(primaryInk)
                buttonTintList = android.content.res.ColorStateList.valueOf(KokohoJourneyUi.accentFill(this@SettingsActivity))
                setPadding(dp(4), 0, dp(4), 0)
            }
            addView(rbEn)
            addView(rbEs)
            val isEs = KokohoLocale.isSpanish(this@SettingsActivity)
            check(if (isEs) rbEs.id else rbEn.id)
            setOnCheckedChangeListener { _, checkedId ->
                val next = if (checkedId == rbEs.id) "es" else "en"
                KokohoLocale.setLocaleOverride(this@SettingsActivity, next)
                recreate()
            }
        }
        locRow.addView(locLabelCol)
        locRow.addView(locRadioGroup)
        secPreferences.container.addView(locRow)
        secPreferences.rows += SearchableRow(locRow, "language localization idioma spanish espanol english")

        addActionRow(
            section = secPreferences,
            titleText = T("Distance Units", "Unidades de Distancia"),
            subtitleText = if (KokohoSignatures.isImperialUnits(this)) {
                T("Imperial (ft / mi), Default", "Imperial (pies / millas), Por defecto")
            } else {
                T("Metric (m / km)", "Metrico (m / km)")
            },
            buttonLabel = T("Change", "Cambiar"),
            keywords = "units imperial metric miles feet kilometers meters distance"
        ) { subTv ->
            KokohoJourneyUi.showActionSheetModal(
                this,
                T("Distance Units", "Unidades de Distancia"),
                listOf(
                    KokohoJourneyUi.SubjourneyMenuItem(T("Imperial (ft / mi), Default", "Imperial (pies / millas), Por defecto")) {
                        KokohoSignatures.setImperialUnits(this, true)
                        subTv.text = T("Imperial (ft / mi), Default", "Imperial (pies / millas), Por defecto")
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(T("Metric (m / km)", "Metrico (m / km)")) {
                        KokohoSignatures.setImperialUnits(this, false)
                        subTv.text = T("Metric (m / km)", "Metrico (m / km)")
                    }
                )
            )
        }

        screenAwakeSubView = addActionRow(
            section = secPreferences,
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
                        ScreenAwake.apply(this)
                        subTv.text = screenModeSubtitle(this, Prefs.ScreenMode.ON_WHILE_CHARGING)
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(screenModeShortLabel(this, Prefs.ScreenMode.ALWAYS_ON)) {
                        Prefs.setScreenMode(this, Prefs.ScreenMode.ALWAYS_ON)
                        ScreenAwake.apply(this)
                        subTv.text = screenModeSubtitle(this, Prefs.ScreenMode.ALWAYS_ON)
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(screenModeShortLabel(this, Prefs.ScreenMode.NORMAL)) {
                        Prefs.setScreenMode(this, Prefs.ScreenMode.NORMAL)
                        ScreenAwake.apply(this)
                        subTv.text = screenModeSubtitle(this, Prefs.ScreenMode.NORMAL)
                    }
                )
            )
        }
        screenAwakeSubView?.text = screenModeSubtitle(this, Prefs.screenMode(this))

        addSwitchRow(
            section = secPreferences,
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
            section = secPreferences,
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

        // ---- SECTION 3: System ----
        val secSystem = createSection(
            T("System", "Sistema"),
            T(
                "Background permissions, automated sensor health, native detection log, logs export, updates, and cache.",
                "Permisos en segundo plano, salud de sensores, registro de detecciones, diagnosticos, actualizaciones y cache."
            )
        )

        bgPermSubView = addActionRow(
            section = secSystem,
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
            section = secSystem,
            titleText = T("Unrestricted Battery Usage", "Uso de Bateria Sin Restricciones"),
            subtitleText = if (Permissions.isIgnoringBatteryOptimizations(this)) {
                T("Active: Android Doze will not throttle sensor sweeps", "Activo: Android no pausara los barridos en reposo")
            } else {
                T("Recommended: exempt Kokoho from battery throttling for continuous RTL-SDR & BLE sweeps", "Recomendado: exime a Kokoho del ahorro de bateria para barridos continuos de radio y BLE")
            },
            buttonLabel = if (Permissions.isIgnoringBatteryOptimizations(this)) T("Active", "Activo") else T("Exempt", "Eximir"),
            keywords = "battery bateria optimization unrestricted doze scan rate background"
        ) { _ ->
            runCatching { startActivity(Permissions.batteryOptimizationExemptionIntent(this)) }
        }

        sensorHealthSubView = addActionRow(
            section = secSystem,
            titleText = T("Sensor Health Summary", "Resumen de Salud de Sensores"),
            subtitleText = formatSensorHealthSubtitle(),
            buttonLabel = T("Inspect", "Ver"),
            keywords = "sensor health ble wifi usb sdr gps throttle stall watchdog supervisor"
        ) { _ ->
            DetectionLogSheet.showSensorHealthSheet(this)
        }

        detectionLogSubView = addActionRow(
            section = secSystem,
            titleText = T("Detection Log", "Registro de Detecciones"),
            subtitleText = formatDetectionLogSubtitle(),
            buttonLabel = T("Open", "Abrir"),
            keywords = "detection log history entities kokoho_v2 database registros detecciones"
        ) { _ ->
            DetectionLogSheet.show(this)
        }

        addActionRow(
            section = secSystem,
            titleText = T("Export Diagnostic & Crash Logs", "Exportar Registros de Diagnostico y Fallos"),
            subtitleText = T(
                "Share crash_log.txt, sensor health, SDR telemetry, and process logcat for diagnostics",
                "Comparte crash_log.txt, salud de sensores, telemetria SDR y registros para diagnostico"
            ),
            buttonLabel = T("Export", "Exportar"),
            keywords = "crash log debug export exportar diagnostics share bug report telemetry"
        ) { _ ->
            exportCrashAndDebugLogs()
        }

        addActionRow(
            section = secSystem,
            titleText = T("OTA Updates", "Actualizaciones OTA"),
            subtitleText = T(
                "Check Kokoho Hub (${KokohoHubClient.hubUrl(this)}) for newer releases on channel (${BuildConfig.RELEASE_CHANNEL})",
                "Revisar en el servidor (${KokohoHubClient.hubUrl(this)}) si hay una version nueva en tu canal (${BuildConfig.RELEASE_CHANNEL})"
            ),
            buttonLabel = T("Check Now", "Revisar"),
            keywords = "update actualizar live ota apk version upgrade"
        ) { _ ->
            UpdateChecker.check(this, silent = false)
        }

        addActionRow(
            section = secSystem,
            titleText = T("Clear Cache", "Limpiar Cache"),
            subtitleText = T(
                "Clears local detection cache and triggers clean resync while preserving seat trust and preferences",
                "Limpia el cache local de detecciones y resincroniza conservando tu asiento y preferencias"
            ),
            buttonLabel = T("Clear", "Limpiar"),
            keywords = "clear cache reset database resync limpiar"
        ) { _ ->
            confirmClearCache()
        }

        addInfoRow(
            section = secSystem,
            titleText = T("Version & Build Info", "Informacion de Version y Compilacion"),
            subtitleText = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.RELEASE_CHANNEL}",
            keywords = "version build info release channel about"
        )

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

        removeHealthListener = SensorHealthSupervisor.addListener {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    sensorHealthSubView?.text = formatSensorHealthSubtitle()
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

    override fun onDestroy() {
        removeHealthListener?.invoke()
        removeHealthListener = null
        super.onDestroy()
    }

    private fun formatSensorHealthSubtitle(): String {
        val osThrottled = org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler.refreshOsThrottleSettingEnabled(this)
        val snap = SensorHealthSupervisor.snapshot()
        val base = snap.compactSummary(this)
        val hint = if (osThrottled && !snap.hasActiveUsbWifi) {
            SensorHealthSupervisor.wifiThrottleHintLocalized(this)
        } else {
            null
        }
        return if (hint != null) "$base\n$hint" else base
    }

    private fun formatDetectionLogSubtitle(): String {
        val count = KokohoEntityLedger.allPersisted(this).size
        return KokohoLocale.t(
            this,
            "$count persisted detections in kokoho_v2.db · tap to view and inspect details",
            "$count detecciones guardadas en kokoho_v2.db · toca para ver detalles"
        )
    }

    private fun confirmClearCache() {
        KokohoJourneyUi.showActionSheetModal(
            this,
            KokohoLocale.t(this, "Clear Local Cache?", "Limpiar Cache Local?"),
            listOf(
                KokohoJourneyUi.SubjourneyMenuItem(
                    KokohoLocale.t(this, "Clear Local Detection Cache (Keep Trust & Settings)", "Limpiar Cache de Detecciones (Conservar Asiento y Ajustes)")
                ) {
                    KokohoEntityLedger.clearAll(this, synchronous = false)
                    KokohoPostureEngine.clearLocalState()
                    KokohoPostureEngine.requestEvaluationAsync(this, urgent = true)
                    StatusWidget.updateAll(this, force = true)
                    detectionLogSubView?.text = formatDetectionLogSubtitle()
                    Toast.makeText(
                        this,
                        KokohoLocale.t(this, "Local detection cache cleared", "Cache local de detecciones limpiado"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
        )
    }

    override fun onResume() {
        super.onResume()
        if (KokohoJourneyUi.isDarkUi(this) != createdDarkUi || KokohoLocale.getLocaleCode(this) != createdLocaleCode) {
            recreate()
            return
        }
        seatStatusSubView?.text = seatStatusSummary(this)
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
        sensorHealthSubView?.text = formatSensorHealthSubtitle()
        detectionLogSubView?.text = formatDetectionLogSubtitle()
    }

    internal fun buildDiagnosticExportText(): String {
        val sb = StringBuilder()
        sb.appendLine("=== KOKOHO DIAGNOSTIC & CRASH LOG EXPORT ===")
        sb.appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) [${BuildConfig.RELEASE_CHANNEL}]")
        sb.appendLine("Timestamp: ${java.util.Date()}")
        sb.appendLine()

        sb.appendLine("--- Sensor Health Summary ---")
        sb.appendLine(SensorHealthSupervisor.formatDiagnosticReport())
        sb.appendLine()

        if (BuildConfig.DEBUG) {
            sb.appendLine("--- ScanScheduler Telemetry (DEBUG) ---")
            sb.appendLine(ScanSchedulerTelemetry.formatReport())
            sb.appendLine()
        }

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
        return sb.toString()
    }

    private fun exportCrashAndDebugLogs() {
        val crashFile = java.io.File(filesDir, "crash_log.txt")
        val fullReport = buildDiagnosticExportText()
        KokohoJourneyUi.showActionSheetModal(
            this,
            KokohoLocale.resString(this, org.tucsoncommunity.kokoho.R.string.settings_crash_logs_title),
            listOf(
                KokohoJourneyUi.SubjourneyMenuItem(
                    KokohoLocale.resString(this, org.tucsoncommunity.kokoho.R.string.settings_crash_logs_share)
                ) {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Kokoho Crash & Debug Logs")
                        putExtra(Intent.EXTRA_TEXT, fullReport)
                    }
                    startActivity(
                        Intent.createChooser(
                            share,
                            KokohoLocale.resString(this, org.tucsoncommunity.kokoho.R.string.settings_crash_logs_export_chooser)
                        )
                    )
                },
                KokohoJourneyUi.SubjourneyMenuItem(
                    KokohoLocale.resString(this, org.tucsoncommunity.kokoho.R.string.settings_crash_logs_clear)
                ) {
                    runCatching { if (crashFile.exists()) crashFile.delete() }
                    Toast.makeText(
                        this,
                        KokohoLocale.resString(this, org.tucsoncommunity.kokoho.R.string.settings_crash_logs_cleared_toast),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
        )
    }
}
