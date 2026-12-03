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
import org.tucsoncommunity.kokoho.runtime.KokohoRuntime
import org.tucsoncommunity.kokoho.runtime.WidgetRenderState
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
        @Volatile private var lastRenderedWidgetState: WidgetRenderState? = null
        @Volatile private var cachedOpenAppPi: PendingIntent? = null
        @Volatile internal var renderCountForTest: Int = 0
            private set
        @Volatile internal var lastPresentationForTest: Presentation? = null
            private set

        internal fun resetThrottleForTest() {
            lastRenderedSig = null
            lastRenderedWidgetState = null
            cachedOpenAppPi = null
            renderCountForTest = 0
            lastPresentationForTest = null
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

        /**
         * Push-driven widget update invoked from [KokohoRuntime.widgetStateFlow] (`distinctUntilChanged`).
         * Deduplicates on both [WidgetRenderState] and rendered presentation signature so duplicate
         * posture or sensor emissions cause zero spurious widget redraws.
         */
        fun onRuntimeWidgetState(
            context: Context,
            state: WidgetRenderState,
            snapshot: PostureSnapshot
        ) {
            if (state == lastRenderedWidgetState) return
            val app = context.applicationContext ?: context
            val sensorSubtitle = when (state.usbState) {
                UsbSensorSupervisor.State.USB_DROPPED ->
                    KokohoLocale.t(app, "USB Dropped!", "¡USB desconectado!")
                UsbSensorSupervisor.State.USB_ACTIVE ->
                    KokohoLocale.t(app, "USB scanning", "Escaneo USB")
                UsbSensorSupervisor.State.ONBOARD_ONLY ->
                    KokohoLocale.t(app, "Onboard scanning", "Escaneo integrado")
            }
            val pres = buildPresentation(
                context = app,
                isRunning = state.isRunning,
                snapshot = snapshot,
                sensorSubtitle = sensorSubtitle
            )
            lastRenderedWidgetState = state
            applyPresentationIfChanged(app, pres, force = false)
        }

        private fun applyPresentationIfChanged(
            app: Context,
            pres: Presentation,
            force: Boolean
        ) {
            val sig = "${pres.tone.name}|${pres.headline}|${pres.subtitle}"
            if (!force && sig == lastRenderedSig) return
            lastRenderedSig = sig
            lastPresentationForTest = pres
            renderCountForTest += 1
            val manager = runCatching { AppWidgetManager.getInstance(app) }.getOrNull() ?: return
            val ids = manager.getAppWidgetIds(ComponentName(app, StatusWidget::class.java))
            if (ids.isNotEmpty()) {
                val views = buildRemoteViews(app, pres)
                manager.updateAppWidget(ids, views)
            }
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
            val snap = snapshotOverride
                ?: KokohoRuntime.postureFlow.value.takeIf { it.evaluatedAtMs > 0L }
                ?: KokohoPostureEngine.peekLatestSnapshot()
            val pres = buildPresentation(app, running, snap)
            applyPresentationIfChanged(app, pres, force = force)
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val app = context.applicationContext ?: context
            val snap = KokohoRuntime.postureFlow.value.takeIf { it.evaluatedAtMs > 0L }
                ?: KokohoPostureEngine.peekLatestSnapshot()
            val pres = buildPresentation(
                context = app,
                isRunning = ScanForegroundService.isRunning,
                snapshot = snap
            )
            val views = buildRemoteViews(app, pres)
            manager.updateAppWidget(ids, views)
        }
    }
}
