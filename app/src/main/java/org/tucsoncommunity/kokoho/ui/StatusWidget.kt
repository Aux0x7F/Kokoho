package org.tucsoncommunity.kokoho.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.annotation.DrawableRes
import org.tucsoncommunity.kokoho.MainActivity
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.posture.PostureSnapshot
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor

/**
 * Observer-only home-screen widget tinted to the live Monitor posture color.
 * Zero interactive buttons: tapping anywhere on the card opens [MainActivity].
 */
class StatusWidget : AppWidgetProvider() {

    enum class CardTone(
        val colorArgb: Int,
        @param:DrawableRes val backgroundResId: Int
    ) {
        GREEN(PostureColor.GREEN.colorArgb, R.drawable.widget_bg_green),
        YELLOW(PostureColor.YELLOW.colorArgb, R.drawable.widget_bg_yellow),
        ORANGE(PostureColor.ORANGE.colorArgb, R.drawable.widget_bg_orange),
        RED(PostureColor.RED.colorArgb, R.drawable.widget_bg_red),
        SLATE(0xFF334155.toInt(), R.drawable.widget_bg_slate)
    }

    data class Presentation(
        val tone: CardTone,
        val headline: String,
        val subtitle: String
    )

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context, manager, ids)
    }

    companion object {
        @Volatile private var lastRenderedSig: String? = null
        @Volatile private var lastRenderAtMs: Long = 0L
        @Volatile private var cachedOpenAppPi: PendingIntent? = null

        internal fun resetThrottleForTest() {
            lastRenderedSig = null
            lastRenderAtMs = 0L
            cachedOpenAppPi = null
        }

        /**
         * Pure projection of Monitor posture + sensor state into observer-only widget card content.
         */
        fun buildPresentation(
            context: Context,
            isRunning: Boolean,
            snapshot: PostureSnapshot?,
            sensorSubtitle: String = UsbSensorSupervisor.subtitleFor(context).text
        ): Presentation {
            if (!isRunning) {
                return Presentation(
                    tone = CardTone.SLATE,
                    headline = KokohoLocale.t(context, "Scanning Paused", "Escaneo en pausa"),
                    subtitle = KokohoLocale.t(context, "Tap to open Kokoho", "Toca para abrir Kokoho")
                )
            }

            val active = snapshot?.activeThreats.orEmpty()
            val primary = snapshot?.primaryThreat ?: active.firstOrNull()
            val postureColor = snapshot?.color ?: PostureColor.GREEN

            val tone = when (postureColor) {
                PostureColor.GREEN -> CardTone.GREEN
                PostureColor.YELLOW -> CardTone.YELLOW
                PostureColor.ORANGE -> CardTone.ORANGE
                PostureColor.RED -> CardTone.RED
            }

            val headline = when (tone) {
                CardTone.GREEN -> KokohoLocale.t(context, "All Clear", "Sin alertas")
                CardTone.YELLOW -> KokohoLocale.t(context, "Suspicious Activity", "Actividad sospechosa")
                CardTone.ORANGE -> KokohoLocale.t(context, "Agency Nearby", "Agencia cercana")
                CardTone.RED -> KokohoLocale.t(context, "Confirmed Alert", "Alerta confirmada")
                CardTone.SLATE -> KokohoLocale.t(context, "Scanning Paused", "Escaneo en pausa")
            }

            val subtitle = if (active.isNotEmpty() && primary != null) {
                val countLabel = KokohoLocale.t(
                    context,
                    "${active.size} active nearby",
                    "${active.size} activos cerca"
                )
                val distText = KokohoPostureEngine.formatShortDistance(context, primary.effectiveProximityM)
                val leadTitle = primary.friendlyLabel.ifBlank { primary.agency.friendlyLabel }
                "$countLabel · $leadTitle $distText"
            } else {
                val zeroNearby = KokohoLocale.t(context, "0 nearby", "0 cerca")
                "$sensorSubtitle · $zeroNearby"
            }

            return Presentation(
                tone = tone,
                headline = headline,
                subtitle = subtitle
            )
        }

        fun buildRemoteViews(
            context: Context,
            presentation: Presentation
        ): RemoteViews {
            val app = context.applicationContext ?: context
            val views = RemoteViews(app.packageName, R.layout.widget_status)
            views.setInt(R.id.widgetRoot, "setBackgroundResource", presentation.tone.backgroundResId)
            views.setTextViewText(R.id.widgetHeadline, presentation.headline)
            views.setTextViewText(R.id.widgetSubtitle, presentation.subtitle)
            views.setContentDescription(
                R.id.widgetRoot,
                "${presentation.headline}. ${presentation.subtitle}"
            )
            val openAppPi = cachedOpenAppPi ?: PendingIntent.getActivity(
                app,
                0,
                Intent(app, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ).also { cachedOpenAppPi = it }
            views.setOnClickPendingIntent(R.id.widgetRoot, openAppPi)
            return views
        }

        fun updateAll(
            context: Context,
            @Suppress("UNUSED_PARAMETER") deviceCount: Int = 0,
            @Suppress("UNUSED_PARAMETER") flaggedCount: Int = 0,
            snapshotOverride: PostureSnapshot? = null,
            force: Boolean = false
        ) {
            val app = context.applicationContext ?: context
            val running = ScanForegroundService.isRunning
            val snap = snapshotOverride ?: KokohoPostureEngine.peekLatestSnapshot()
            val pres = buildPresentation(app, running, snap)
            val sig = "${pres.tone.name}|${pres.headline}|${pres.subtitle}"
            val now = System.currentTimeMillis()
            if (!force && sig == lastRenderedSig && now - lastRenderAtMs < 30_000L) return
            val manager = AppWidgetManager.getInstance(app) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(app, StatusWidget::class.java))
            lastRenderedSig = sig
            lastRenderAtMs = now
            if (ids.isNotEmpty()) {
                val views = buildRemoteViews(app, pres)
                manager.updateAppWidget(ids, views)
            }
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val app = context.applicationContext ?: context
            val pres = buildPresentation(
                context = app,
                isRunning = ScanForegroundService.isRunning,
                snapshot = KokohoPostureEngine.peekLatestSnapshot()
            )
            val views = buildRemoteViews(app, pres)
            manager.updateAppWidget(ids, views)
        }
    }
}
