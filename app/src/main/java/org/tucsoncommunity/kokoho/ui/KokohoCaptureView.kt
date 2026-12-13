package org.tucsoncommunity.kokoho.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Base64
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import org.json.JSONArray
import org.json.JSONObject
import org.tucsoncommunity.kokoho.detect.Tier
import org.tucsoncommunity.kokoho.posture.CaptureCvAnalyzer
import org.tucsoncommunity.kokoho.posture.CaptureCvPolicy
import org.tucsoncommunity.kokoho.posture.CaptureLosMatcher
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoGraphNative
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.util.AlertPlayer
import org.tucsoncommunity.kokoho.util.Prefs
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Top-level `Capture` tab view (`Monitor | Map | Capture | Search`):
 * - Lightweight FOSS CameraX viewfinder + ImageCapture + ImageAnalysis live rangefinder HUD
 * - Pinch-to-zoom + optical/telephoto zoom pills (`1x`, `2x`, `3x`, `5x`) with exact zoom-adjusted
 *   focal length & HFOV queried from `CameraCharacteristics`
 * - Live bounding boxes + metric rangefinder + sky-projected ADS-B aircraft callouts
 * - Multi-shot reel strip + single-source Rust `kokoho-graph` reel corroboration, pass-by
 *   trajectory-to-RF/BLE/TPMS correlation, TPMS make LLR disambiguation, and ADS-B matching
 * - Right-arrow (`->`) handoff to [KokohoReportWizard] supporting Skip, Prefill as-is, and Modify
 */
class KokohoCaptureView(
    private val activity: AppCompatActivity,
    private val onRequestCameraPermission: () -> Unit,
    private val onSubmittedReport: () -> Unit = {}
) : SensorEventListener {

    data class CapturedShot(
        val shotId: String,
        val capturedAtMs: Long,
        val photoFile: File,
        val jpegDataUrl: String,
        val thumbnail: Bitmap,
        val lat: Double?,
        val lon: Double?,
        val accuracyM: Float?,
        val azimuthDeg: Float,
        val pitchDeg: Float,
        val hfovDeg: Float,
        val zoomRatio: Float = 1.0f,
        val imageWidthPx: Int = 1600,
        val imageHeightPx: Int = 1200,
        val losMatch: CaptureLosMatcher.LosCandidate?,
        var cvResult: CaptureCvAnalyzer.CaptureCvResult,
        val thumbDataUrl: String = ""
    )

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    val root: FrameLayout
    val previewView: PreviewView
    val hudOverlayView: CaptureHudOverlayView
    private val permissionOverlay: LinearLayout
    private val hudHeadingTv: TextView
    val losMatchPill: TextView
    val plateMatchPill: TextView
    val cvPackPill: TextView
    private val topHudCol: LinearLayout
    val zoomPillsRow: LinearLayout
    val thumbnailStripRow: LinearLayout
    private val thumbnailScroll: HorizontalScrollView
    val thumbnailVerticalScroll: ScrollView
    val shutterButton: MaterialButton
    val submitArrowButton: MaterialButton
    private val hintVolTv: TextView
    private val portraitControlsRow: LinearLayout
    private val portraitRightSpacer: FrameLayout
    val portraitBottomDock: LinearLayout
    val landscapeRightRail: LinearLayout
    private val landscapeZoomSlot: FrameLayout
    private val landscapeShutterCol: LinearLayout
    private val landscapeSubmitSlot: FrameLayout
    private val landscapeHintSlot: FrameLayout

    var isLandscapeControlsActive: Boolean = false
        private set

    private val cvExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-capture-cv").apply { isDaemon = true }
    }
    private val cvUpdateExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-capture-cv-update").apply { isDaemon = true }
    }
    private val liveHudExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-capture-live-hud").apply { isDaemon = true }
    }
    private val liveHudBusy = AtomicBoolean(false)
    private var lastLiveHudMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activePlateMatchKey: String? = null
    private var lastPlateMatchSeenMs: Long = 0L
    private val plateMatchBeepLastMs = HashMap<String, Long>()
    private val plateMatchHideRunnable = Runnable {
        if (!destroyed) hidePlateMatchPill()
    }
    internal var plateMatchBeepCountForTest: Int = 0
        private set
    internal var lastBeepedPlateKeyForTest: String? = null
        private set
    internal var lastPlateMatchAgencyColorForTest: Int = 0
        private set

    private val sensorManager = activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var isTabActive = false
    private var isHostPaused = false
    private var destroyed = false
    internal var orientationSensorsRegisteredForTest: Boolean = false
        private set
    internal var cameraUnbindCountForTest: Int = 0
        private set
    internal var cameraBindAttemptCountForTest: Int = 0
        private set
    internal val isHostPausedForTest: Boolean get() = isHostPaused
    @Volatile
    private var downloadingPack = false
    @Volatile
    private var lastCvCheckFailedOffline = false

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    @Volatile
    var currentAzimuthDeg: Float = 0f
        private set

    @Volatile
    var currentPitchDeg: Float = 0f
        private set

    @Volatile
    var baseHfovDeg: Float = 50f
        private set

    @Volatile
    var currentZoomRatio: Float = 1.0f
        private set

    @Volatile
    private var lastLiveFrameWidth: Int = 0

    @Volatile
    private var lastLiveFrameHeight: Int = 0

    private var minZoomRatio: Float = 1.0f
    private var maxZoomRatio: Float = 5.0f

    val currentEffectiveHfovDeg: Float
        get() = computeEffectiveHfovDeg(baseHfovDeg, currentZoomRatio)

    val currentVisibleHfovDeg: Float
        get() {
            val fw = if (lastLiveFrameWidth > 0) lastLiveFrameWidth else if (isPortraitOrientation()) 3 else 4
            val fh = if (lastLiveFrameHeight > 0) lastLiveFrameHeight else if (isPortraitOrientation()) 4 else 3
            return computeFillCenterVisibleHfovDeg(
                sensorHfovDeg = currentEffectiveHfovDeg,
                imgW = fw,
                imgH = fh,
                viewW = previewView.width,
                viewH = previewView.height
            )
        }

    private var activeLosCandidate: CaptureLosMatcher.LosCandidate? = null
    private var forceDetachNewSighting: Boolean = false
    private var lastLosEvalMs: Long = 0L

    val capturedShots = ArrayList<CapturedShot>()
    private val zoomButtons = ArrayList<Pair<Float, TextView>>()

    init {
        baseHfovDeg = resolveRearCameraBaseHfovDeg(activity, isPortrait = isPortraitOrientation())

        previewView = PreviewView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }

        hudOverlayView = CaptureHudOverlayView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Pinch-to-zoom smoothly engages logical multi-camera telephoto lens on Android 11+
        val scaleDetector = ScaleGestureDetector(
            activity,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    setZoomRatio(currentZoomRatio * detector.scaleFactor)
                    return true
                }
            }
        )
        previewView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            true
        }

        val permBtn = MaterialButton(activity).apply {
            text = KokohoLocale.t(activity, "Enable Camera for Capture", "Activar Camara para Captura")
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            cornerRadius = dp(999)
            backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFF59E0B.toInt())
            setTextColor(0xFF0F172A.toInt())
            setOnClickListener { onRequestCameraPermission() }
        }
        val permHint = TextView(activity).apply {
            text = KokohoLocale.t(
                activity,
                "Take rapid field photos with shutter or Volume keys. EXIF is stripped automatically and offline CV runs live rangefinding, ALPR, make/model/year, and visual re-ID.",
                "Toma fotos rapidas con el boton o teclas de volumen. EXIF se elimina automaticamente y la IA local calcula distancia, placas, marca/modelo/ano y huella visual."
            )
            textSize = 13f
            setTextColor(0xFFE2E8F0.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(12), dp(24), dp(18))
        }
        permissionOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF0B1120.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(permHint)
            addView(permBtn)
        }

        hudHeadingTv = TextView(activity).apply {
            text = "N 000° · 0° · 1.0x"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = pillBg(0xAA0F172A.toInt(), 0x55FFFFFF)
        }

        losMatchPill = TextView(activity).apply {
            text = ""
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFDE68A.toInt())
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = pillBg(0xCC0F172A.toInt(), 0xAAFBBD23.toInt())
            visibility = View.GONE
            setOnClickListener {
                forceDetachNewSighting = !forceDetachNewSighting
                renderLosChip()
            }
        }

        plateMatchPill = TextView(activity).apply {
            text = ""
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            tag = "capture_plate_match_pill"
            setTextColor(Color.WHITE)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = pillBg(0xDD0F172A.toInt(), 0xCCFFFFFF.toInt())
            visibility = View.GONE
        }

        cvPackPill = TextView(activity).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            visibility = View.GONE
            setOnClickListener {
                if (!downloadingPack) {
                    triggerCvPackDownload(isUpdate = CaptureCvAnalyzer.isPackInstalled(activity), silentErrors = false)
                }
            }
        }

        topHudCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
            val row1 = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(hudHeadingTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                })
                addView(losMatchPill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            addView(row1)
            addView(plateMatchPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })
            addView(cvPackPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })
        }

        // Optical / Telephoto zoom selector strip (1x, 2x, 3x, 5x)
        zoomPillsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        rebuildZoomPills(listOf(1f, 2f, 3f, 5f))

        thumbnailStripRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        thumbnailScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(thumbnailStripRow)
        }
        thumbnailVerticalScroll = ScrollView(activity).apply {
            tag = "capture_landscape_thumb_scroll"
            isVerticalScrollBarEnabled = false
            setBackgroundColor(0x880B1120.toInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        shutterButton = MaterialButton(activity).apply {
            text = ""
            contentDescription = KokohoLocale.t(activity, "Capture Photo", "Capturar Foto")
            minWidth = dp(68)
            minimumWidth = dp(68)
            minHeight = dp(68)
            minimumHeight = dp(68)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(999)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            strokeColor = android.content.res.ColorStateList.valueOf(0xCCF59E0B.toInt())
            strokeWidth = dp(4)
            setOnClickListener { triggerShutter() }
        }

        submitArrowButton = MaterialButton(activity).apply {
            text = "->"
            contentDescription = KokohoLocale.t(activity, "Submit Captured Photos", "Enviar Fotos Capturadas")
            isAllCaps = false
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            minWidth = dp(56)
            minimumWidth = dp(56)
            minHeight = dp(52)
            minimumHeight = dp(52)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(999)
            backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF10B981.toInt())
            setTextColor(Color.WHITE)
            isEnabled = false
            alpha = 0.42f
            setOnClickListener { openReportWizardWithCaptures() }
        }

        hintVolTv = TextView(activity).apply {
            text = KokohoLocale.t(activity, "Vol +/- shutter", "Vol +/- disparar")
            textSize = 11f
            setTextColor(0xCCFFFFFF.toInt())
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        portraitRightSpacer = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        portraitControlsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(14))
        }

        portraitBottomDock = LinearLayout(activity).apply {
            tag = "capture_portrait_bottom_dock"
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xBB0B1120.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            addView(thumbnailScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(portraitControlsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        landscapeZoomSlot = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        landscapeSubmitSlot = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                0,
                1f
            )
        }

        landscapeHintSlot = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                0,
                1f
            )
        }

        landscapeShutterCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(landscapeSubmitSlot)
            addView(landscapeHintSlot)
        }

        landscapeRightRail = LinearLayout(activity).apply {
            tag = "capture_landscape_right_rail"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xBB0B1120.toInt())
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END
            )
            addView(thumbnailVerticalScroll)
            addView(landscapeZoomSlot)
            addView(landscapeShutterCol)
        }

        root = FrameLayout(activity).apply {
            setBackgroundColor(0xFF0B1120.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(previewView)
            addView(hudOverlayView)
            addView(permissionOverlay)
            addView(topHudCol)
            addView(portraitBottomDock)
            addView(landscapeRightRail)
        }

        applyOrientationLayout(!isPortraitOrientation())
        syncCvPackBadge()
    }

    private fun detachFromParent(view: View) {
        (view.parent as? ViewGroup)?.removeView(view)
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        if (destroyed) return
        applyOrientationLayout(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    /**
     * Twists the Capture camera controls in place between portrait (bottom dock) and
     * landscape (full-bleed viewfinder + right-side vertical shutter/zoom/reel rail).
     */
    fun applyOrientationLayout(landscape: Boolean) {
        if (destroyed) return
        isLandscapeControlsActive = landscape
        baseHfovDeg = resolveRearCameraBaseHfovDeg(activity, isPortrait = !landscape)
        val displayRot = resolveDisplayRotation(activity)
        imageCapture?.targetRotation = displayRot
        imageAnalysis?.targetRotation = displayRot

        detachFromParent(zoomPillsRow)
        detachFromParent(thumbnailStripRow)
        detachFromParent(shutterButton)
        detachFromParent(submitArrowButton)
        detachFromParent(hintVolTv)
        detachFromParent(portraitRightSpacer)

        if (landscape) {
            portraitBottomDock.visibility = View.GONE
            landscapeRightRail.visibility = View.VISIBLE

            zoomPillsRow.orientation = LinearLayout.VERTICAL
            zoomPillsRow.gravity = Gravity.CENTER
            zoomPillsRow.setPadding(dp(6), dp(8), dp(4), dp(8))
            landscapeZoomSlot.removeAllViews()
            landscapeZoomSlot.addView(
                zoomPillsRow,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
            styleZoomPillLayoutParams(vertical = true)

            thumbnailStripRow.orientation = LinearLayout.VERTICAL
            thumbnailStripRow.gravity = Gravity.CENTER_HORIZONTAL
            thumbnailStripRow.setPadding(dp(4), dp(8), dp(4), dp(8))
            thumbnailVerticalScroll.removeAllViews()
            thumbnailVerticalScroll.addView(
                thumbnailStripRow,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            hintVolTv.text = KokohoLocale.t(activity, "Vol +/-", "Vol +/-")
            hintVolTv.textSize = 10.5f
            hintVolTv.gravity = Gravity.CENTER
            landscapeSubmitSlot.removeAllViews()
            landscapeSubmitSlot.addView(
                submitArrowButton,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
            landscapeHintSlot.removeAllViews()
            landscapeHintSlot.addView(
                hintVolTv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
            landscapeShutterCol.removeAllViews()
            landscapeShutterCol.addView(landscapeSubmitSlot)
            landscapeShutterCol.addView(
                shutterButton,
                LinearLayout.LayoutParams(dp(64), dp(64)).apply {
                    topMargin = dp(8)
                    bottomMargin = dp(8)
                }
            )
            landscapeShutterCol.addView(landscapeHintSlot)

            topHudCol.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                marginEnd = dp(136)
            }
        } else {
            landscapeRightRail.visibility = View.GONE
            portraitBottomDock.visibility = View.VISIBLE

            zoomPillsRow.orientation = LinearLayout.HORIZONTAL
            zoomPillsRow.gravity = Gravity.CENTER
            zoomPillsRow.setPadding(dp(8), dp(4), dp(8), dp(4))
            portraitBottomDock.addView(
                zoomPillsRow,
                0,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            styleZoomPillLayoutParams(vertical = false)

            thumbnailStripRow.orientation = LinearLayout.HORIZONTAL
            thumbnailStripRow.gravity = Gravity.CENTER_VERTICAL
            thumbnailStripRow.setPadding(dp(8), dp(4), dp(8), dp(4))
            thumbnailScroll.removeAllViews()
            thumbnailScroll.addView(thumbnailStripRow)

            hintVolTv.text = KokohoLocale.t(activity, "Vol +/- shutter", "Vol +/- disparar")
            hintVolTv.textSize = 11f
            hintVolTv.gravity = Gravity.CENTER_VERTICAL
            portraitRightSpacer.removeAllViews()
            portraitRightSpacer.addView(
                submitArrowButton,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.END
                )
            )
            portraitControlsRow.removeAllViews()
            portraitControlsRow.addView(
                hintVolTv,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            portraitControlsRow.addView(shutterButton, LinearLayout.LayoutParams(dp(68), dp(68)))
            portraitControlsRow.addView(portraitRightSpacer)

            topHudCol.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        renderThumbnailStrip()
        updateHeadingHudText()
        if (isTabActive) {
            refreshLosMatch(force = true)
        }
        root.requestLayout()
    }

    private fun styleZoomPillLayoutParams(vertical: Boolean) {
        for ((_, tv) in zoomButtons) {
            if (vertical) {
                tv.setPadding(dp(8), dp(4), dp(8), dp(4))
                tv.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4); bottomMargin = dp(4) }
            } else {
                tv.setPadding(dp(11), dp(4), dp(11), dp(4))
                tv.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(4); marginEnd = dp(4) }
            }
        }
    }

    fun restoreShots(shots: List<CapturedShot>) {
        if (shots.isEmpty() || destroyed) return
        capturedShots.clear()
        capturedShots.addAll(shots)
        renderThumbnailStrip()
    }

    private fun pillBg(fill: Int, stroke: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(999).toFloat()
        setColor(fill)
        setStroke(dp(1), stroke)
    }

    private fun rebuildZoomPills(presets: List<Float>) {
        zoomPillsRow.removeAllViews()
        zoomButtons.clear()
        for (z in presets) {
            val lbl = if (z == z.toInt().toFloat()) "${z.toInt()}x" else String.format(Locale.US, "%.1fx", z)
            val tv = TextView(activity).apply {
                text = lbl
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(11), dp(4), dp(11), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(4); marginEnd = dp(4) }
                setOnClickListener { setZoomRatio(z) }
            }
            zoomButtons += z to tv
            zoomPillsRow.addView(tv)
        }
        styleZoomPillLayoutParams(vertical = isLandscapeControlsActive)
        highlightActiveZoomPill()
    }

    private fun highlightActiveZoomPill() {
        val activePreset = zoomButtons.minByOrNull { kotlin.math.abs(it.first - currentZoomRatio) }?.first
        for ((z, tv) in zoomButtons) {
            val selected = (z == activePreset)
            tv.setTextColor(if (selected) 0xFF0F172A.toInt() else 0xFFE2E8F0.toInt())
            tv.background = pillBg(
                if (selected) 0xFFF59E0B.toInt() else 0xAA1E293B.toInt(),
                if (selected) 0xFFFDE68A.toInt() else 0x55FFFFFF
            )
        }
    }

    fun setZoomRatio(ratio: Float) {
        val clamped = ratio.coerceIn(minZoomRatio, maxZoomRatio)
        currentZoomRatio = clamped
        runCatching { boundCamera?.cameraControl?.setZoomRatio(clamped) }
        highlightActiveZoomPill()
        updateHeadingHudText()
    }

    private fun updateHeadingHudText() {
        val card = CaptureLosMatcher.cardinalLabel(currentAzimuthDeg)
        val pSign = if (currentPitchDeg >= 0f) "+" else ""
        hudHeadingTv.text = String.format(
            Locale.US,
            "%s %03.0f° · %s%.0f° · %.1fx",
            card,
            currentAzimuthDeg,
            pSign,
            currentPitchDeg,
            currentZoomRatio
        )
    }

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun isPortraitOrientation(): Boolean =
        activity.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE

    fun onTabSelected() {
        isTabActive = true
        CaptureCvAnalyzer.cancelIdleSessionRelease()
        baseHfovDeg = resolveRearCameraBaseHfovDeg(activity, isPortrait = isPortraitOrientation())
        syncCvPackBadge()
        maybeCheckCvPackUpdateSilently()
        isHostPaused = !activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        if (isHostPaused) return
        startOrientationSensors()
        refreshLosMatch(force = true)
        if (hasCameraPermission()) {
            permissionOverlay.visibility = View.GONE
            bindCamera()
        } else {
            permissionOverlay.visibility = View.VISIBLE
        }
    }

    fun onTabUnselected() {
        isTabActive = false
        stopOrientationSensors()
        unbindCamera()
        CaptureCvAnalyzer.scheduleIdleSessionRelease()
    }

    /**
     * Immediately releases camera hardware and orientation sensors when the host Activity pauses
     * (e.g. screen turned off or app backgrounded), preventing screen-off camera power leaks.
     */
    fun onHostPause() {
        isHostPaused = true
        stopOrientationSensors()
        unbindCamera()
        CaptureCvAnalyzer.scheduleIdleSessionRelease()
    }

    /** Rebinds camera hardware and orientation sensors on Activity resume ONLY if Capture tab is active. */
    fun onHostResume() {
        isHostPaused = false
        if (destroyed || !isTabActive) return
        CaptureCvAnalyzer.cancelIdleSessionRelease()
        startOrientationSensors()
        refreshLosMatch(force = true)
        if (hasCameraPermission()) {
            permissionOverlay.visibility = View.GONE
            bindCamera()
        } else {
            permissionOverlay.visibility = View.VISIBLE
        }
    }

    fun onCameraPermissionResult(granted: Boolean) {
        if (!isTabActive || isHostPaused || destroyed) return
        if (granted) {
            permissionOverlay.visibility = View.GONE
            bindCamera()
        } else {
            permissionOverlay.visibility = View.VISIBLE
        }
    }

    fun destroy() {
        destroyed = true
        isTabActive = false
        mainHandler.removeCallbacks(plateMatchHideRunnable)
        stopOrientationSensors()
        unbindCamera()
        runCatching { cvExecutor.shutdownNow() }
        runCatching { cvUpdateExecutor.shutdownNow() }
        runCatching { liveHudExecutor.shutdownNow() }
    }

    fun applyTheme() {
        syncCvPackBadge()
        renderLosChip()
    }

    fun syncCvPackBadge() {
        if (downloadingPack) {
            cvPackPill.visibility = View.VISIBLE
            return
        }
        val installed = CaptureCvAnalyzer.isPackInstalled(activity)
        if (installed) {
            cvPackPill.visibility = View.GONE
        } else {
            cvPackPill.visibility = View.VISIBLE
            cvPackPill.text = if (lastCvCheckFailedOffline) {
                KokohoLocale.t(activity, "Offline CV unavailable · tap to retry", "CV local no disponible · reintentar")
            } else {
                KokohoLocale.t(activity, "Downloading offline CV...", "Descargando CV local...")
            }
            cvPackPill.setTextColor(0xFFFDE68A.toInt())
            cvPackPill.background = pillBg(0xCC1E293B.toInt(), 0xAAFBBD23.toInt())
        }
    }

    private fun maybeCheckCvPackUpdateSilently() {
        if (downloadingPack || destroyed) return
        val now = System.currentTimeMillis()
        val installed = CaptureCvAnalyzer.isPackInstalled(activity)
        if (installed && lastCvManifestCheckMs > 0L && (now - lastCvManifestCheckMs) < CV_MANIFEST_CHECK_INTERVAL_MS) {
            return
        }
        lastCvManifestCheckMs = now
        cvUpdateExecutor.execute {
            if (destroyed || downloadingPack) return@execute
            val installedNow = CaptureCvAnalyzer.isPackInstalled(activity)
            val installedVer = CaptureCvAnalyzer.packVersionLabel(activity)
            val remoteVer = CaptureCvAnalyzer.fetchRemotePackVersion(activity)
            if (remoteVer == null) {
                if (!installedNow && !destroyed) {
                    lastCvCheckFailedOffline = true
                    activity.runOnUiThread {
                        if (!destroyed) syncCvPackBadge()
                    }
                }
                return@execute
            }
            if (!installedNow || remoteVer != installedVer) {
                activity.runOnUiThread {
                    if (!destroyed && !downloadingPack) {
                        triggerCvPackDownload(isUpdate = installedNow, silentErrors = true)
                    }
                }
            }
        }
    }

    private fun triggerCvPackDownload(isUpdate: Boolean = false, silentErrors: Boolean = false) {
        downloadingPack = true
        lastCvCheckFailedOffline = false
        cvPackPill.visibility = View.VISIBLE
        cvPackPill.setTextColor(0xFFFDE68A.toInt())
        cvPackPill.background = pillBg(0xCC1E293B.toInt(), 0xAAFBBD23.toInt())
        cvPackPill.text = if (isUpdate) {
            KokohoLocale.t(activity, "Updating offline CV...", "Actualizando CV local...")
        } else {
            KokohoLocale.t(activity, "Downloading offline CV...", "Descargando CV local...")
        }
        cvUpdateExecutor.execute {
            val res = CaptureCvAnalyzer.downloadPack(activity) { label, pct ->
                activity.runOnUiThread {
                    if (!destroyed) {
                        cvPackPill.visibility = View.VISIBLE
                        cvPackPill.text = "$label ($pct%)"
                    }
                }
            }
            activity.runOnUiThread {
                downloadingPack = false
                if (destroyed) return@runOnUiThread
                res.onSuccess { ver ->
                    lastCvCheckFailedOffline = false
                    syncCvPackBadge()
                    if (!silentErrors) {
                        Toast.makeText(activity, "Offline CV pack $ver ready.", Toast.LENGTH_SHORT).show()
                    }
                }.onFailure { err ->
                    lastCvCheckFailedOffline = true
                    syncCvPackBadge()
                    if (!silentErrors) {
                        Toast.makeText(activity, "CV pack download failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun startOrientationSensors() {
        if (orientationSensorsRegisteredForTest) return
        val sm = sensorManager ?: return
        val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        val ok = runCatching { sm.registerListener(this, rot, SensorManager.SENSOR_DELAY_UI) }.getOrDefault(false)
        orientationSensorsRegisteredForTest = ok
    }

    private fun stopOrientationSensors() {
        runCatching { sensorManager?.unregisterListener(this) }
        orientationSensorsRegisteredForTest = false
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ROTATION_VECTOR || !isTabActive) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        val displayRot = resolveDisplayRotation(activity)
        val (magAz, pitch) = computeCameraAzimuthAndPitchDeg(
            rotationMatrix = rotationMatrix,
            displayRotation = displayRot,
            remappedScratch = remappedMatrix,
            anglesScratch = orientationAngles
        )
        val loc = ScanForegroundService.lastFix
        val trueAz = if (loc != null) {
            CaptureLosMatcher.trueNorthAzimuth(magAz, loc.latitude, loc.longitude, loc.altitude.toFloat())
        } else {
            magAz
        }
        currentAzimuthDeg = trueAz
        currentPitchDeg = pitch
        updateHeadingHudText()
        refreshLosMatch(force = false)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun refreshLosMatch(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastLosEvalMs < 350L) return
        lastLosEvalMs = now
        val loc = ScanForegroundService.lastFix
        if (loc == null) {
            activeLosCandidate = null
            hudOverlayView.updateSkyCallouts(emptyList())
            renderLosChip()
            return
        }
        val threats = KokohoPostureEngine.snapshotFlow.value?.threats.orEmpty()
        val ambient = KokohoHubClient.cachedAmbientAircraft()
        val visibleHfov = currentVisibleHfovDeg
        val cands = CaptureLosMatcher.scoreCandidates(
            observerLat = loc.latitude,
            observerLon = loc.longitude,
            azimuthDeg = currentAzimuthDeg,
            pitchDeg = currentPitchDeg,
            hfovDeg = visibleHfov,
            threats = threats,
            ambientAircraft = ambient
        )
        activeLosCandidate = cands.firstOrNull()
        val aspect = if (previewView.width > 0 && previewView.height > 0) {
            previewView.height.toFloat() / previewView.width.toFloat()
        } else 1.5f
        val sky = CaptureHudOverlayView.projectAircraftCallouts(
            observerLat = loc.latitude,
            observerLon = loc.longitude,
            cameraAzimuthDeg = currentAzimuthDeg,
            cameraPitchDeg = currentPitchDeg,
            effectiveHfovDeg = visibleHfov,
            aspectRatioHOverW = aspect,
            candidates = cands,
            useMetric = KokohoLocale.useMetricUnits(activity)
        )
        hudOverlayView.updateSkyCallouts(sky)
        renderLosChip()
    }

    internal fun setActiveLosCandidateForTest(candidate: CaptureLosMatcher.LosCandidate?) {
        activeLosCandidate = candidate
        renderLosChip()
    }

    private fun renderLosChip() {
        val active = activeLosCandidate
        if (active == null) {
            losMatchPill.visibility = View.GONE
            return
        }
        losMatchPill.visibility = View.VISIBLE
        if (!forceDetachNewSighting) {
            val distStr = CaptureHudOverlayView.formatHudDistance(
                active.distanceM,
                KokohoLocale.useMetricUnits(activity)
            )
            losMatchPill.text = KokohoLocale.t(
                activity,
                "In line: ${active.label} · $distStr (tap to detach)",
                "En linea: ${active.label} · $distStr (toca para separar)"
            )
            losMatchPill.setTextColor(0xFFECFDF5.toInt())
            losMatchPill.background = pillBg(0xCC065F46.toInt(), 0xAA34D399.toInt())
        } else {
            losMatchPill.text = KokohoLocale.t(
                activity,
                "Detached · tap to re-link",
                "Separado · toca para enlazar"
            )
            losMatchPill.setTextColor(0xFFFDE68A.toInt())
            losMatchPill.background = pillBg(0xCC0F172A.toInt(), 0xAAFBBD23.toInt())
        }
    }

    private fun bindCamera() {
        if (!hasCameraPermission() || isHostPaused || destroyed) return
        cameraBindAttemptCountForTest++
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (destroyed || !isTabActive || isHostPaused) return@addListener
            runCatching {
                val provider = future.get()
                cameraProvider = provider
                val targetRot = resolveDisplayRotation(activity)
                baseHfovDeg = resolveRearCameraBaseHfovDeg(activity, isPortrait = isPortraitOrientation())
                val preview = Preview.Builder()
                    .setTargetRotation(targetRot)
                    .build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setTargetRotation(targetRot)
                    .build()
                imageCapture = capture

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setTargetRotation(targetRot)
                    .build()
                analysis.setAnalyzer(liveHudExecutor) { proxy ->
                    processLivePreviewFrame(proxy)
                }
                imageAnalysis = analysis

                provider.unbindAll()
                val cam = provider.bindToLifecycle(
                    activity,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture,
                    analysis
                )
                boundCamera = cam
                val zs = cam.cameraInfo.zoomState.value
                if (zs != null) {
                    minZoomRatio = zs.minZoomRatio.coerceAtLeast(0.5f)
                    maxZoomRatio = zs.maxZoomRatio.coerceAtLeast(1.0f)
                    val presets = buildList {
                        if (minZoomRatio <= 0.65f) add(0.6f)
                        add(1f)
                        if (maxZoomRatio >= 2f) add(2f)
                        if (maxZoomRatio >= 3f) add(3f)
                        if (maxZoomRatio >= 5f) add(5f)
                    }
                    rebuildZoomPills(presets)
                }
                setZoomRatio(currentZoomRatio)
            }.onFailure {
                // Keep UI usable in headless/emulator/Robolectric environments without camera hardware
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private fun processLivePreviewFrame(proxy: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            if (destroyed || !isTabActive || now - lastLiveHudMs < 320L || !liveHudBusy.compareAndSet(false, true)) {
                return
            }
            lastLiveHudMs = now
            try {
                if (!CaptureCvAnalyzer.isPackInstalled(activity)) return
                val rot = proxy.imageInfo.rotationDegrees
                val rawBmp = proxy.toBitmap()
                val bmp = rotateBitmapUpright(rawBmp, rot)
                if (bmp !== rawBmp && !rawBmp.isRecycled) rawBmp.recycle()
                try {
                    val frameW = bmp.width
                    val frameH = bmp.height
                    lastLiveFrameWidth = frameW
                    lastLiveFrameHeight = frameH
                    val frameBaseHfov = resolveRearCameraBaseHfovDeg(activity, isPortrait = frameH >= frameW)
                    val frameEffHfov = computeEffectiveHfovDeg(frameBaseHfov, currentZoomRatio)
                    val res = CaptureCvAnalyzer.analyzeLivePreviewFrameDetailed(activity, bmp, frameEffHfov)
                    hudOverlayView.updateLiveBoxes(
                        boxes = res.boxes,
                        frameWidth = frameW,
                        frameHeight = frameH,
                        centerDistanceM = res.centerDistanceM
                    )
                    activity.runOnUiThread {
                        if (!destroyed) {
                            onLiveBoxesUpdated(res.boxes, now)
                        }
                    }
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            } finally {
                liveHudBusy.set(false)
            }
        } catch (_: Throwable) {
            liveHudBusy.set(false)
        } finally {
            proxy.close()
        }
    }

    private fun hidePlateMatchPill() {
        mainHandler.removeCallbacks(plateMatchHideRunnable)
        activePlateMatchKey = null
        plateMatchPill.visibility = View.GONE
    }

    /**
     * Evaluates temporally gated live ALPR boxes against local synced Plate DB records:
     * - Keeps `plateMatchPill` hidden when no plate matches.
     * - Displays agency-colored match pill (`<Agency> · <Plate> · Veh #<num>`) on DB match and
     *   auto-hides if the plate disappears for > 4 s.
     * - Fires a deduped detection beep via `AlertPlayer` (at most once per normalized plate per 60 s,
     *   strictly respecting `Prefs.alertsSilenced`).
     */
    internal fun onLiveBoxesUpdated(
        boxes: List<CaptureHudOverlayView.LiveBox>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (destroyed) return
        val plateBoxes = boxes.filter { box ->
            box.kind.equals("PLATE", ignoreCase = true) &&
                !box.label.equals("Plate", ignoreCase = true) &&
                CaptureCvPolicy.normalizePlateKey(box.label).length >= 4
        }
        val synced = if (plateBoxes.isNotEmpty()) {
            runCatching { KokohoHubClient.syncedPlates(activity) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        var matchedPair: Pair<CaptureHudOverlayView.LiveBox, CaptureCvPolicy.PlateDbReconcileResult>? = null
        for (box in plateBoxes) {
            val res = CaptureCvPolicy.reconcilePlateWithDb(
                observedPlate = box.label,
                syncedPlates = synced
            )
            if (res.status != CaptureCvPolicy.PlateDbReconcileStatus.NO_MATCH && res.matchedRecord != null) {
                matchedPair = box to res
                break
            }
        }

        if (matchedPair != null) {
            val (box, res) = matchedPair
            val rec = res.matchedRecord!!
            val normKey = res.normalizedPlate
            activePlateMatchKey = normKey
            lastPlateMatchSeenMs = nowMs

            val agColor = KokohoAgency.fromCode(rec.agencyCode)?.mapColorArgb
                ?: KokohoAgency.fromCode(rec.suspectedAgency)?.mapColorArgb
                ?: 0xFFF59E0B.toInt()
            lastPlateMatchAgencyColorForTest = agColor

            val displayPlate = rec.plateNumber.trim().uppercase(Locale.US)
                .ifBlank { box.label.trim().uppercase(Locale.US) }
            val parts = ArrayList<String>(3)
            parts += res.resolvedAgencyLabel.ifBlank { "DB Match" }
            parts += displayPlate
            if (res.resolvedVehicleNumber.isNotBlank()) {
                parts += "Veh #${res.resolvedVehicleNumber}"
            }
            plateMatchPill.text = parts.joinToString(" · ")

            val fillArgb = (0xDD shl 24) or (agColor and 0x00FFFFFF)
            val lum = 0.299 * Color.red(agColor) + 0.587 * Color.green(agColor) + 0.114 * Color.blue(agColor)
            plateMatchPill.setTextColor(if (lum > 175.0) 0xFF0F172A.toInt() else Color.WHITE)
            plateMatchPill.background = pillBg(fillArgb, 0xCCFFFFFF.toInt())
            plateMatchPill.visibility = View.VISIBLE

            mainHandler.removeCallbacks(plateMatchHideRunnable)
            mainHandler.postDelayed(plateMatchHideRunnable, PLATE_MATCH_AUTO_HIDE_MS)

            val prevBeepMs = plateMatchBeepLastMs[normKey]
            if (prevBeepMs == null || (nowMs - prevBeepMs) >= PLATE_MATCH_BEEP_DEDUPE_MS) {
                plateMatchBeepLastMs[normKey] = nowMs
                if (!Prefs.alertsSilenced(activity, nowMs)) {
                    plateMatchBeepCountForTest++
                    lastBeepedPlateKeyForTest = normKey
                    runCatching { AlertPlayer.play(activity, Tier.MEDIUM, spoken = null) }
                }
            }
        } else if (activePlateMatchKey != null && (nowMs - lastPlateMatchSeenMs) > PLATE_MATCH_AUTO_HIDE_MS) {
            hidePlateMatchPill()
        }
    }

    private fun unbindCamera() {
        cameraUnbindCountForTest++
        runCatching { cameraProvider?.unbindAll() }
        boundCamera = null
        imageCapture = null
        imageAnalysis = null
        CaptureCvAnalyzer.resetLiveTemporalTrackers()
        hidePlateMatchPill()
        hudOverlayView.updateLiveBoxes(emptyList(), 0, 0, null)
    }

    fun triggerShutter(): Boolean {
        if (!isTabActive || destroyed) return false
        val cap = imageCapture
        if (cap == null) {
            if (!hasCameraPermission()) {
                onRequestCameraPermission()
            } else {
                Toast.makeText(activity, "Camera initializing...", Toast.LENGTH_SHORT).show()
            }
            return true
        }
        shutterButton.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        cap.takePicture(
            ContextCompat.getMainExecutor(activity),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bytes = imageProxyToJpegBytes(image)
                    image.close()
                    if (bytes != null) {
                        ingestCapturedJpegBytes(bytes)
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    Toast.makeText(activity, "Capture failed: ${exception.message}", Toast.LENGTH_SHORT).show()
                }
            }
        )
        return true
    }

    private fun imageProxyToJpegBytes(image: ImageProxy): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buf = plane.buffer
        val out = ByteArray(buf.remaining())
        buf.get(out)
        return out
    }

    /** Public entrypoint (also testable from Robolectric) for processing a raw captured JPEG frame. */
    fun ingestCapturedJpegBytes(rawJpegBytes: ByteArray, onProcessed: ((CapturedShot) -> Unit)? = null) {
        val loc = ScanForegroundService.lastFix
        val az = currentAzimuthDeg
        val pitch = currentPitchDeg
        val zoom = currentZoomRatio
        val effHfov = currentEffectiveHfovDeg
        val matched = if (forceDetachNewSighting) null else activeLosCandidate
        val concurrentUuids = runCatching { KokohoPostureEngine.evaluate(activity).threats }
            .getOrDefault(emptyList())
            .take(20)
            .map { it.uuid }
        val shotId = "cap-${UUID.randomUUID().toString().take(12)}"
        val tsMs = System.currentTimeMillis()

        cvExecutor.execute {
            runCatching {
                val (cleanBytes, cleanBmp) = CaptureCvAnalyzer.stripExifAndCompressJpeg(rawJpegBytes, maxDim = 1600, quality = 82)
                val imgW = cleanBmp.width
                val imgH = cleanBmp.height
                val shotsDir = File(activity.filesDir, "capture_shots").apply { mkdirs() }
                val outFile = File(shotsDir, "$shotId.jpg")
                FileOutputStream(outFile).use { it.write(cleanBytes) }
                val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(cleanBytes, Base64.NO_WRAP)
                val thumbJpegBytes = CaptureCvAnalyzer.compressDetailThumbnailJpeg(cleanBmp, maxDim = 640, quality = 72)
                val thumbDataUrl = "data:image/jpeg;base64," + Base64.encodeToString(thumbJpegBytes, Base64.NO_WRAP)

                val thumb = CaptureOrientationGeometry.centerCropToFill(cleanBmp, 140, 140)

                val shotBaseHfov = resolveRearCameraBaseHfovDeg(activity, isPortrait = imgH >= imgW)
                val shotEffHfov = computeEffectiveHfovDeg(shotBaseHfov, zoom)
                val cv = CaptureCvAnalyzer.analyzeBitmap(activity, cleanBmp, effectiveHfovDeg = shotEffHfov)
                if (cleanBmp !== thumb) cleanBmp.recycle()

                val embB64 = cv.embedding128?.let { CaptureCvAnalyzer.encodeEmbeddingBase64(it) }.orEmpty()
                KokohoDatabaseV2.saveCaptureShot(
                    activity,
                    KokohoDatabaseV2.CaptureShotRecord(
                        shotId = shotId,
                        capturedAtMs = tsMs,
                        lat = loc?.latitude,
                        lon = loc?.longitude,
                        accuracyM = loc?.accuracy,
                        azimuthDeg = az,
                        pitchDeg = pitch,
                        hfovDeg = shotEffHfov,
                        matchedEntityUuid = matched?.entityUuid,
                        photoPath = outFile.absolutePath,
                        plateText = cv.plateText,
                        plateConf = cv.plateConfidence,
                        vehicleMake = cv.vehicleMake,
                        vehicleModel = cv.vehicleModel,
                        vehicleYear = cv.vehicleYear,
                        vehicleBodyType = cv.vehicleBodyType,
                        vehicleColor = cv.dominantColor,
                        mmrConf = cv.mmrConfidence,
                        visualEmbeddingB64 = embB64,
                        concurrentUuidsJson = JSONArray(concurrentUuids).toString()
                    )
                )

                val shot = CapturedShot(
                    shotId = shotId,
                    capturedAtMs = tsMs,
                    photoFile = outFile,
                    jpegDataUrl = dataUrl,
                    thumbnail = thumb,
                    lat = loc?.latitude,
                    lon = loc?.longitude,
                    accuracyM = loc?.accuracy,
                    azimuthDeg = az,
                    pitchDeg = pitch,
                    hfovDeg = shotEffHfov,
                    zoomRatio = zoom,
                    imageWidthPx = imgW,
                    imageHeightPx = imgH,
                    losMatch = matched,
                    cvResult = cv,
                    thumbDataUrl = thumbDataUrl
                )
                activity.runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    capturedShots.add(shot)
                    renderThumbnailStrip()
                    onProcessed?.invoke(shot)
                }
            }
        }
    }

    /** Direct synchronous reel-shot injection for deterministic end-to-end holdout-image tests. */
    internal fun addProcessedShotForTest(shot: CapturedShot) {
        capturedShots.add(shot)
        renderThumbnailStrip()
    }

    private fun renderThumbnailStrip() {
        thumbnailStripRow.removeAllViews()
        if (capturedShots.isEmpty()) {
            thumbnailScroll.visibility = View.GONE
            thumbnailVerticalScroll.visibility = View.GONE
            submitArrowButton.isEnabled = false
            submitArrowButton.alpha = 0.42f
            submitArrowButton.text = "->"
            return
        }
        if (isLandscapeControlsActive) {
            thumbnailScroll.visibility = View.GONE
            thumbnailVerticalScroll.visibility = View.VISIBLE
        } else {
            thumbnailVerticalScroll.visibility = View.GONE
            thumbnailScroll.visibility = View.VISIBLE
        }
        submitArrowButton.isEnabled = true
        submitArrowButton.alpha = 1.0f
        submitArrowButton.text = "${capturedShots.size} ->"

        val thumbPx = if (isLandscapeControlsActive) dp(52) else dp(64)
        val useMetric = KokohoLocale.useMetricUnits(activity)
        capturedShots.forEachIndexed { idx, shot ->
            val removeShot: () -> Unit = {
                if (capturedShots.remove(shot)) {
                    renderThumbnailStrip()
                }
            }
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = pillBg(0xCC1E293B.toInt(), 0x88FFFFFF.toInt()).apply {
                    cornerRadius = dp(10).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (isLandscapeControlsActive) {
                        bottomMargin = dp(6)
                    } else {
                        marginEnd = dp(8)
                    }
                }
                setOnClickListener { removeShot() }
            }
            val thumbContainer = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(thumbPx, thumbPx)
            }
            val iv = ImageView(activity).apply {
                setImageBitmap(shot.thumbnail)
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val removeBadgeSize = dp(18)
            val removeBadge = TextView(activity).apply {
                text = "x"
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                includeFontPadding = false
                tag = "thumb_remove_badge"
                contentDescription = "Remove shot ${idx + 1}"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xCC0F172A.toInt())
                    setStroke(dp(1), Color.WHITE)
                }
                layoutParams = FrameLayout.LayoutParams(removeBadgeSize, removeBadgeSize).apply {
                    gravity = Gravity.TOP or Gravity.END
                    topMargin = dp(2)
                    marginEnd = dp(2)
                }
                setOnClickListener { removeShot() }
            }
            thumbContainer.addView(iv)
            thumbContainer.addView(removeBadge)

            val badgeText = shot.cvResult.compactThumbnailLabel(useMetric = useMetric, shotIndex = idx + 1)
            val lbl = TextView(activity).apply {
                text = badgeText
                textSize = if (isLandscapeControlsActive) 9.5f else 10f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER_HORIZONTAL
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                tag = "thumb_footer_label"
                layoutParams = LinearLayout.LayoutParams(thumbPx, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(dp(2), dp(2), dp(2), 0)
            }
            card.addView(thumbContainer)
            card.addView(lbl)
            thumbnailStripRow.addView(card)
        }
    }

    /**
     * Runs single-source Rust `kokoho-graph::visual_fusion::process_visual_capture_reel` across
     * the captured shot reel + active RF/BLE/TPMS threats + active ADS-B aircraft.
     */
    fun correlateCapturedReelWithRust(): JSONObject? =
        CaptureReelFusionBridge.correlateCapturedReelWithRust(activity, capturedShots)

    fun openReportWizardWithCaptures(): android.app.Dialog? =
        CaptureReelFusionBridge.openReportWizardWithCaptures(
            activity = activity,
            capturedShots = capturedShots,
            activeLosCandidate = activeLosCandidate,
            forceDetachNewSighting = forceDetachNewSighting,
            onSubmitted = {
                capturedShots.clear()
                renderThumbnailStrip()
                onSubmittedReport()
            }
        )

    companion object {
        private const val CV_MANIFEST_CHECK_INTERVAL_MS = 6L * 3_600_000L
        internal const val PLATE_MATCH_AUTO_HIDE_MS = 4_000L
        internal const val PLATE_MATCH_BEEP_DEDUPE_MS = 60_000L

        @Volatile
        private var lastCvManifestCheckMs: Long = 0L

        internal fun resetCvManifestCheckThrottleForTest() {
            lastCvManifestCheckMs = 0L
        }

        private val stashedRotationReels = LinkedHashMap<String, List<CapturedShot>>()

        @Synchronized
        fun stashReelForRotation(shots: List<CapturedShot>): String? {
            if (shots.isEmpty()) return null
            while (stashedRotationReels.size >= 4) {
                val oldest = stashedRotationReels.keys.firstOrNull() ?: break
                stashedRotationReels.remove(oldest)
            }
            val token = UUID.randomUUID().toString()
            stashedRotationReels[token] = ArrayList(shots)
            return token
        }

        @Synchronized
        fun consumeStashedReel(token: String?): List<CapturedShot> {
            if (token.isNullOrBlank()) return emptyList()
            return stashedRotationReels.remove(token).orEmpty()
        }

        fun remapAxesForDisplayRotation(displayRotation: Int): Pair<Int, Int> =
            CaptureOrientationGeometry.remapAxesForDisplayRotation(displayRotation)

        fun resolveDisplayRotation(context: Context): Int =
            CaptureOrientationGeometry.resolveDisplayRotation(context)

        fun computeCameraAzimuthAndPitchDeg(
            rotationMatrix: FloatArray,
            displayRotation: Int,
            remappedScratch: FloatArray = FloatArray(9),
            anglesScratch: FloatArray = FloatArray(3)
        ): Pair<Float, Float> = CaptureOrientationGeometry.computeCameraAzimuthAndPitchDeg(
            rotationMatrix, displayRotation, remappedScratch, anglesScratch
        )

        /** Rotates a camera preview bitmap upright by 0/90/180/270 degrees before CV analysis. */
        fun rotateBitmapUpright(src: Bitmap, rotationDegrees: Int): Bitmap =
            CaptureOrientationGeometry.rotateBitmapUpright(src, rotationDegrees)

        fun computeEffectiveHfovDeg(baseHfovDeg: Float, zoomRatio: Float): Float =
            CaptureOrientationGeometry.computeEffectiveHfovDeg(baseHfovDeg, zoomRatio)

        fun computeSensorHfovDeg(
            sensorWidthMm: Float,
            sensorHeightMm: Float,
            focalLengthMm: Float,
            isPortrait: Boolean = true
        ): Float = CaptureOrientationGeometry.computeSensorHfovDeg(sensorWidthMm, sensorHeightMm, focalLengthMm, isPortrait)

        fun computeFillCenterVisibleHfovDeg(
            sensorHfovDeg: Float,
            imgW: Int,
            imgH: Int,
            viewW: Int,
            viewH: Int
        ): Float = CaptureOrientationGeometry.computeFillCenterVisibleHfovDeg(sensorHfovDeg, imgW, imgH, viewW, viewH)

        fun resolveRearCameraBaseHfovDeg(context: Context, isPortrait: Boolean = true): Float =
            CaptureOrientationGeometry.resolveRearCameraBaseHfovDeg(context, isPortrait)

        /**
         * Picks vehicle color from the shot with the largest detected `VEHICLE` box
         * (falling back to the best-lit shot) so a shaded close-up plate shot never overrides full-body color.
         */
        fun selectBestReelColor(shots: List<CapturedShot>): String {
            var bestArea = 0f
            var bestVehicleColor = ""
            for (s in shots) {
                for (e in s.cvResult.detectedEntities) {
                    if (e.kind == "VEHICLE") {
                        val area = (e.x2Norm - e.x1Norm).coerceAtLeast(0f) * (e.y2Norm - e.y1Norm).coerceAtLeast(0f)
                        val candidateColor = e.vehicleColor.ifBlank { s.cvResult.dominantColor }
                        if (area > bestArea && candidateColor.isNotBlank()) {
                            bestArea = area
                            bestVehicleColor = candidateColor
                        }
                    }
                }
            }
            if (bestVehicleColor.isNotBlank()) return bestVehicleColor

            val withColor = shots.filter { it.cvResult.dominantColor.isNotBlank() }
            if (withColor.isEmpty()) return ""
            val nonPlateOnly = withColor.filter { s ->
                s.cvResult.detectedEntities.none { it.kind == "PLATE" } ||
                    s.cvResult.detectedEntities.any { it.kind == "VEHICLE" }
            }
            val pool = nonPlateOnly.ifEmpty { withColor }
            return pool.maxByOrNull { shotAverageLuma(it.thumbnail) }?.cvResult?.dominantColor.orEmpty()
        }

        private fun shotAverageLuma(bmp: Bitmap): Double {
            if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return 0.0
            val stepX = max(1, bmp.width / 8)
            val stepY = max(1, bmp.height / 8)
            var sum = 0.0
            var n = 0
            var y = 0
            while (y < bmp.height) {
                var x = 0
                while (x < bmp.width) {
                    val c = bmp.getPixel(x, y)
                    sum += 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                    n++
                    x += stepX
                }
                y += stepY
            }
            return if (n > 0) sum / n else 0.0
        }
    }
}
