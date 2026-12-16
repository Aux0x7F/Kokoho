package org.tucsoncommunity.kokoho.settings

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor
import org.tucsoncommunity.kokoho.posture.CautionPolicy
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.ui.DeviceDetailActivity
import org.tucsoncommunity.kokoho.ui.KokohoJourneyUi
import org.tucsoncommunity.kokoho.usb.UsbWifi

/**
 * Native `KokohoDatabaseV2`-backed Detection Log bottom sheet and Sensor Health detail sheet
 * hosted inside `Settings -> System` (zero separate Utility Activities or drawer items).
 */
object DetectionLogSheet {

    const val DEFAULT_LIMIT = 100

    data class LogRowModel(
        val uuid: String,
        val agencyLabel: String,
        val agencyColorArgb: Int,
        val title: String,
        val threatLevel: Int,
        val threatLabel: String,
        val metaLine: String,
        val updatedAtMs: Long
    )

    fun loadRecentEntries(
        context: Context,
        limit: Int = DEFAULT_LIMIT,
        nowMs: Long = System.currentTimeMillis()
    ): List<LogRowModel> {
        // Ensure unified SQLite v2 DB is open and hydrated before reading persisted detections.
        KokohoDatabaseV2.getDatabase(context)
        val persisted: List<EvaluatedThreat> = KokohoEntityLedger.allPersisted(context)
        return persisted
            .sortedByDescending { it.updatedAtMs }
            .take(limit)
            .map { threat -> toRowModel(context, threat, nowMs) }
    }

    internal fun toRowModel(
        context: Context,
        threat: EvaluatedThreat,
        nowMs: Long = System.currentTimeMillis()
    ): LogRowModel {
        val distStr = KokohoPostureEngine.formatShortDistance(context, threat.effectiveProximityM)
        val ageStr = KokohoPostureEngine.formatStalenessAge((nowMs - threat.updatedAtMs).coerceAtLeast(0L))
        val levelLabel = threatLevelLabel(context, threat.threatLevel)
        val title = threat.friendlyLabel.ifBlank { threat.agency.friendlyLabel }
        return LogRowModel(
            uuid = threat.uuid,
            agencyLabel = threat.agency.friendlyLabel,
            agencyColorArgb = threat.agency.mapColorArgb,
            title = title,
            threatLevel = threat.threatLevel,
            threatLabel = levelLabel,
            metaLine = "$levelLabel · $distStr · $ageStr",
            updatedAtMs = threat.updatedAtMs
        )
    }

    internal fun threatLevelLabel(context: Context, level: Int): String = when (level) {
        CautionPolicy.THREAT_VERY_HIGH -> KokohoLocale.t(context, "T5 Confirmed", "T5 Confirmado")
        CautionPolicy.THREAT_HIGH -> KokohoLocale.t(context, "T4 High", "T4 Alto")
        CautionPolicy.THREAT_MEDIUM -> KokohoLocale.t(context, "T3 Medium", "T3 Medio")
        CautionPolicy.THREAT_LOW -> KokohoLocale.t(context, "T2 Low", "T2 Bajo")
        else -> KokohoLocale.t(context, "T1 Very Low", "T1 Muy bajo")
    }

    fun buildDetailIntent(context: Context, uuid: String): Intent =
        Intent(context, DeviceDetailActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$uuid")

    fun show(context: Context, onEntryOpened: ((String) -> Unit)? = null): Dialog {
        val dialog = BottomSheetDialog(context)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val surfaceBg = KokohoJourneyUi.surfaceBg(context)
        val cardBg = KokohoJourneyUi.surfaceElevated(context)
        val borderColor = KokohoJourneyUi.borderSubtle(context)
        val primaryInk = KokohoJourneyUi.inkPrimary(context)
        val secondaryInk = KokohoJourneyUi.inkSecondary(context)

        val entries = loadRecentEntries(context)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceBg)
            setPadding(dp(16), dp(16), dp(16), dp(20))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply {
                text = KokohoLocale.t(context, "Detection Log", "Registro de Detecciones")
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryInk)
            })
            addView(TextView(context).apply {
                text = KokohoLocale.t(
                    context,
                    "${entries.size} persisted in kokoho_v2.db · tap an entry for details",
                    "${entries.size} guardadas en kokoho_v2.db · toca una entrada para detalles"
                )
                textSize = 12.5f
                setTextColor(secondaryInk)
            })
        }
        val closeBtn = MaterialButton(context).apply {
            text = KokohoLocale.t(context, "Close", "Cerrar")
            isAllCaps = false
            textSize = 12.5f
            setTextColor(primaryInk)
            backgroundTintList = android.content.res.ColorStateList.valueOf(cardBg)
            strokeColor = android.content.res.ColorStateList.valueOf(KokohoJourneyUi.borderStrong(context))
            strokeWidth = dp(1)
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(titleCol)
        headerRow.addView(closeBtn)
        root.addView(headerRow)

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        if (entries.isEmpty()) {
            listContainer.addView(TextView(context).apply {
                text = KokohoLocale.t(
                    context,
                    "No persisted detections recorded yet.",
                    "Aun no hay detecciones guardadas."
                )
                textSize = 14f
                setTextColor(secondaryInk)
                setPadding(dp(4), dp(24), dp(4), dp(24))
                gravity = Gravity.CENTER_HORIZONTAL
            })
        } else {
            for (row in entries) {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(cardBg)
                        setStroke(dp(1), borderColor)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(8)
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog.dismiss()
                        if (onEntryOpened != null) {
                            onEntryOpened(row.uuid)
                        } else {
                            context.startActivity(buildDetailIntent(context, row.uuid))
                        }
                    }
                }

                val topLine = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val agencyPill = TextView(context).apply {
                    text = row.agencyLabel
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(6).toFloat()
                        setColor(row.agencyColorArgb)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = dp(8)
                    }
                }
                val titleTv = TextView(context).apply {
                    text = row.title
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(primaryInk)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                topLine.addView(agencyPill)
                topLine.addView(titleTv)
                card.addView(topLine)

                val metaTv = TextView(context).apply {
                    text = row.metaLine
                    textSize = 12.5f
                    setTextColor(secondaryInk)
                    setPadding(0, dp(4), 0, 0)
                }
                card.addView(metaTv)
                listContainer.addView(card)
            }
        }

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(420)
            )
            addView(listContainer)
        }
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.show()
        return dialog
    }

    /**
     * Shows the automated Sensor Health detail sheet (BLE, Onboard Wi-Fi, USB Wi-Fi, USB SDR, GPS)
     * with tappable USB Wi-Fi / USB SDR rows that trigger immediate retry/reconciliation, live
     * badge updates while open, and an explicit Android Developer Options shortcut when Wi-Fi
     * scan throttling is detected.
     */
    fun showSensorHealthSheet(context: Context): Dialog {
        val dialog = BottomSheetDialog(context)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val initialSnap = SensorHealthSupervisor.snapshot()
        val surfaceBg = KokohoJourneyUi.surfaceBg(context)
        val cardBg = KokohoJourneyUi.surfaceElevated(context)
        val borderColor = KokohoJourneyUi.borderSubtle(context)
        val primaryInk = KokohoJourneyUi.inkPrimary(context)
        val secondaryInk = KokohoJourneyUi.inkSecondary(context)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceBg)
            setPadding(dp(16), dp(16), dp(16), dp(20))
        }

        root.addView(TextView(context).apply {
            text = KokohoLocale.t(context, "Sensor Health Summary", "Resumen de Salud de Sensores")
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryInk)
            setPadding(0, 0, 0, dp(10))
        })

        data class SensorRowViews(
            val badgeTv: TextView,
            val badgeBg: GradientDrawable,
            val detailTv: TextView
        )

        val rowViews = LinkedHashMap<SensorHealthSupervisor.SensorKind, SensorRowViews>()

        for (kind in SensorHealthSupervisor.SensorKind.entries) {
            val isUsbTappable = kind == SensorHealthSupervisor.SensorKind.USB_WIFI ||
                kind == SensorHealthSupervisor.SensorKind.USB_SDR
            val rowCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                tag = "sensor_health_row_${kind.name}"
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(cardBg)
                    setStroke(dp(1), borderColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                if (isUsbTappable) {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        when (kind) {
                            SensorHealthSupervisor.SensorKind.USB_WIFI -> {
                                Toast.makeText(
                                    context,
                                    KokohoLocale.t(context, "Checking USB Wi-Fi...", "Verificando Wi-Fi USB..."),
                                    Toast.LENGTH_SHORT
                                ).show()
                                UsbWifi.retry(context)
                            }
                            SensorHealthSupervisor.SensorKind.USB_SDR -> {
                                Toast.makeText(
                                    context,
                                    KokohoLocale.t(context, "Checking USB SDR...", "Verificando SDR USB..."),
                                    Toast.LENGTH_SHORT
                                ).show()
                                SdrRadio.retry(context)
                            }
                            else -> Unit
                        }
                    }
                }
            }
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(context).apply {
                text = kind.label(context)
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryInk)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val badgeBg = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
            }
            val badgeTv = TextView(context).apply {
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(dp(8), dp(2), dp(8), dp(2))
                background = badgeBg
            }
            top.addView(badgeTv)
            rowCard.addView(top)

            val detailTv = TextView(context).apply {
                textSize = 12.5f
                setTextColor(secondaryInk)
                setPadding(0, dp(4), 0, 0)
            }
            rowCard.addView(detailTv)
            root.addView(rowCard)
            rowViews[kind] = SensorRowViews(badgeTv = badgeTv, badgeBg = badgeBg, detailTv = detailTv)
        }

        val hintTextTv = TextView(context).apply {
            textSize = 12.5f
            setTextColor(primaryInk)
        }
        val hintCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "sensor_health_wifi_throttle_hint"
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0x33D84315)
                setStroke(dp(1), 0xFFD84315.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(8) }
            addView(hintTextTv)
            addView(MaterialButton(context).apply {
                text = KokohoLocale.t(context, "Open Developer Options", "Abrir Opciones de Desarrollador")
                isAllCaps = false
                textSize = 12.5f
                setTextColor(primaryInk)
                backgroundTintList = android.content.res.ColorStateList.valueOf(cardBg)
                setOnClickListener {
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                }
            })
        }
        root.addView(hintCard)

        val usbGuidanceTextTv = TextView(context).apply {
            textSize = 12.5f
            setTextColor(secondaryInk)
            setLineSpacing(0f, 1.2f)
        }
        val usbGuidanceCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "sensor_health_wifi_usb_guidance"
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(cardBg)
                setStroke(dp(1), borderColor)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(8) }
            addView(usbGuidanceTextTv)
            val hostActivity = context as? androidx.appcompat.app.AppCompatActivity
            if (hostActivity != null) {
                addView(MaterialButton(context).apply {
                    text = KokohoLocale.t(context, "External Wi-Fi & Hardware Guide", "Guia de Wi-Fi externo y hardware")
                    isAllCaps = false
                    textSize = 12.5f
                    setTextColor(primaryInk)
                    backgroundTintList = android.content.res.ColorStateList.valueOf(surfaceBg)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                    setOnClickListener {
                        org.tucsoncommunity.kokoho.posture.KokohoViews.showExternalWifiHardwareModal(hostActivity)
                    }
                })
            }
        }
        root.addView(usbGuidanceCard)

        fun renderSnapshot(snap: SensorHealthSupervisor.HealthSnapshot) {
            val osThrottled = org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler.refreshOsThrottleSettingEnabled(context)
            val effectiveSnap = if (!osThrottled && snap.isWifiThrottled) SensorHealthSupervisor.snapshot() else snap
            for (kind in SensorHealthSupervisor.SensorKind.entries) {
                val views = rowViews[kind] ?: continue
                val status = effectiveSnap.statusOf(kind)
                val badgeColor = when (status.health) {
                    is SensorHealthSupervisor.SensorHealth.Healthy -> if (status.active) 0xFF1B5E20.toInt() else 0xFF475569.toInt()
                    is SensorHealthSupervisor.SensorHealth.Degraded -> 0xFFB26A00.toInt()
                    is SensorHealthSupervisor.SensorHealth.Throttled -> 0xFFD84315.toInt()
                    is SensorHealthSupervisor.SensorHealth.Dropped -> 0xFFB71C1C.toInt()
                }
                views.badgeTv.text = status.health.displayLabel(context, status.active)
                views.badgeBg.setColor(badgeColor)
                views.detailTv.text = buildString {
                    append(SensorHealthSupervisor.localizeHealthText(context, status.detail))
                    if (status.recoveryCount > 0) {
                        append(" · ")
                        append(
                            KokohoLocale.t(
                                context,
                                "${status.recoveryCount} auto-recoveries",
                                "${status.recoveryCount} recuperaciones automaticas"
                            )
                        )
                    }
                }
            }
            val guidance = SensorHealthSupervisor.resolveWifiGuidance(
                context = context,
                snap = effectiveSnap,
                osThrottleEnabled = osThrottled
            )
            when (guidance?.kind) {
                SensorHealthSupervisor.WifiGuidanceKind.THROTTLE_WARNING -> {
                    hintTextTv.text = guidance.text
                    hintCard.visibility = View.VISIBLE
                    usbGuidanceCard.visibility = View.GONE
                }
                SensorHealthSupervisor.WifiGuidanceKind.UNTHROTTLED_EXTERNAL_USB_NOTE -> {
                    usbGuidanceTextTv.text = guidance.text
                    hintCard.visibility = View.GONE
                    usbGuidanceCard.visibility = View.VISIBLE
                }
                null -> {
                    hintCard.visibility = View.GONE
                    usbGuidanceCard.visibility = View.GONE
                }
            }
        }

        renderSnapshot(initialSnap)

        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val unsubscribe = SensorHealthSupervisor.addListener { updatedSnap ->
            mainHandler.post {
                if (dialog.isShowing) {
                    renderSnapshot(updatedSnap)
                }
            }
        }
        dialog.setOnDismissListener {
            unsubscribe()
        }

        val closeBtn = MaterialButton(context).apply {
            text = KokohoLocale.t(context, "Close", "Cerrar")
            isAllCaps = false
            setTextColor(primaryInk)
            backgroundTintList = android.content.res.ColorStateList.valueOf(cardBg)
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(closeBtn)

        dialog.setContentView(root)
        dialog.show()
        return dialog
    }
}
