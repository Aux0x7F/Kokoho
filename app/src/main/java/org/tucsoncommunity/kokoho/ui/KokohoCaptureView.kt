package org.tucsoncommunity.kokoho.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Base64
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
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
import org.tucsoncommunity.kokoho.posture.CaptureCvAnalyzer
import org.tucsoncommunity.kokoho.posture.CaptureLosMatcher
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoGraphNative
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.atan
import kotlin.math.tan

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
        var cvResult: CaptureCvAnalyzer.CaptureCvResult
    )

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    val root: FrameLayout
    private val previewView: PreviewView
    val hudOverlayView: CaptureHudOverlayView
    private val permissionOverlay: LinearLayout
    private val hudHeadingTv: TextView
    val losMatchPill: TextView
    val cvPackPill: TextView
    val zoomPillsRow: LinearLayout
    private val thumbnailStripRow: LinearLayout
    private val thumbnailScroll: HorizontalScrollView
    val shutterButton: MaterialButton
    val submitArrowButton: MaterialButton

    private val cvExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-capture-cv").apply { isDaemon = true }
    }
    private val liveHudExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-capture-live-hud").apply { isDaemon = true }
    }
    private val liveHudBusy = AtomicBoolean(false)
    private var lastLiveHudMs: Long = 0L

    private val sensorManager = activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var isTabActive = false
    private var destroyed = false
    private var downloadingPack = false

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
    var baseHfovDeg: Float = 62f
        private set

    @Volatile
    var currentZoomRatio: Float = 1.0f
        private set

    private var minZoomRatio: Float = 1.0f
    private var maxZoomRatio: Float = 5.0f

    val currentEffectiveHfovDeg: Float
        get() = computeEffectiveHfovDeg(baseHfovDeg, currentZoomRatio)

    private var activeLosCandidate: CaptureLosMatcher.LosCandidate? = null
    private var forceDetachNewSighting: Boolean = false
    private var lastLosEvalMs: Long = 0L

    val capturedShots = ArrayList<CapturedShot>()
    private val zoomButtons = ArrayList<Pair<Float, TextView>>()

    init {
        baseHfovDeg = resolveRearCameraBaseHfovDeg(activity)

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
            text = KokohoLocale.t(activity, "New Sighting", "Nuevo Avistamiento")
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFDE68A.toInt())
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = pillBg(0xCC0F172A.toInt(), 0xAAFBBD23.toInt())
            setOnClickListener {
                forceDetachNewSighting = !forceDetachNewSighting
                renderLosChip()
            }
        }

        cvPackPill = TextView(activity).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                if (!downloadingPack) {
                    triggerCvPackDownload()
                }
            }
        }

        val topHudCol = LinearLayout(activity).apply {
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

        val hintVolTv = TextView(activity).apply {
            text = KokohoLocale.t(activity, "Vol +/- shutter", "Vol +/- disparar")
            textSize = 11f
            setTextColor(0xCCFFFFFF.toInt())
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val controlsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(14))
            addView(hintVolTv)
            addView(shutterButton, LinearLayout.LayoutParams(dp(68), dp(68)))
            val rightSpacer = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(
                    submitArrowButton,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END)
                )
            }
            addView(rightSpacer)
        }

        val bottomDock = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xBB0B1120.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            addView(zoomPillsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(thumbnailScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(controlsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
            addView(bottomDock)
        }

        syncCvPackBadge()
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

    fun onTabSelected() {
        isTabActive = true
        syncCvPackBadge()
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
    }

    fun onCameraPermissionResult(granted: Boolean) {
        if (!isTabActive || destroyed) return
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
        stopOrientationSensors()
        unbindCamera()
        runCatching { cvExecutor.shutdownNow() }
        runCatching { liveHudExecutor.shutdownNow() }
    }

    fun applyTheme() {
        syncCvPackBadge()
        renderLosChip()
    }

    private fun syncCvPackBadge() {
        if (downloadingPack) return
        val installed = CaptureCvAnalyzer.isPackInstalled(activity)
        if (installed) {
            val ver = CaptureCvAnalyzer.packVersionLabel(activity) ?: "ONNX"
            cvPackPill.text = KokohoLocale.t(activity, "Offline CV Ready ($ver) · tap to update", "CV Local Listo ($ver) · actualizar")
            cvPackPill.setTextColor(0xFF6EE7B7.toInt())
            cvPackPill.background = pillBg(0xCC064E3B.toInt(), 0x8834D399.toInt())
        } else {
            cvPackPill.text = KokohoLocale.t(
                activity,
                "Tap to Download Offline CV Pack (Rangefinder + ALPR + MMR)",
                "Toca para Descargar Paquete CV Local (Distancia + Placas + MMR)"
            )
            cvPackPill.setTextColor(0xFFFDE68A.toInt())
            cvPackPill.background = pillBg(0xCC1E293B.toInt(), 0xAAFBBD23.toInt())
        }
    }

    private fun triggerCvPackDownload() {
        downloadingPack = true
        cvPackPill.text = KokohoLocale.t(activity, "Downloading Offline CV Pack...", "Descargando Paquete CV...")
        cvExecutor.execute {
            val res = CaptureCvAnalyzer.downloadPack(activity) { label, pct ->
                activity.runOnUiThread {
                    if (!destroyed) cvPackPill.text = "$label ($pct%)"
                }
            }
            activity.runOnUiThread {
                downloadingPack = false
                if (destroyed) return@runOnUiThread
                res.onSuccess { ver ->
                    syncCvPackBadge()
                    Toast.makeText(activity, "Offline CV pack $ver ready.", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    syncCvPackBadge()
                    Toast.makeText(activity, "CV pack download failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun startOrientationSensors() {
        val sm = sensorManager ?: return
        val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        runCatching { sm.registerListener(this, rot, SensorManager.SENSOR_DELAY_UI) }
    }

    private fun stopOrientationSensors() {
        runCatching { sensorManager?.unregisterListener(this) }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ROTATION_VECTOR || !isTabActive) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.remapCoordinateSystem(
            rotationMatrix,
            SensorManager.AXIS_X,
            SensorManager.AXIS_Z,
            remappedMatrix
        )
        SensorManager.getOrientation(remappedMatrix, orientationAngles)
        val magAz = CaptureLosMatcher.normalizeDeg(Math.toDegrees(orientationAngles[0].toDouble()).toFloat())
        val pitch = (-Math.toDegrees(orientationAngles[1].toDouble())).toFloat().coerceIn(-89f, 89f)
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
        val threats = runCatching { KokohoPostureEngine.evaluate(activity).threats }.getOrDefault(emptyList())
        val ambient = KokohoHubClient.cachedAmbientAircraft()
        val cands = CaptureLosMatcher.scoreCandidates(
            observerLat = loc.latitude,
            observerLon = loc.longitude,
            azimuthDeg = currentAzimuthDeg,
            pitchDeg = currentPitchDeg,
            hfovDeg = currentEffectiveHfovDeg,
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
            effectiveHfovDeg = currentEffectiveHfovDeg,
            aspectRatioHOverW = aspect,
            candidates = cands
        )
        hudOverlayView.updateSkyCallouts(sky)
        renderLosChip()
    }

    private fun renderLosChip() {
        val cand = if (forceDetachNewSighting) null else activeLosCandidate
        if (cand != null) {
            val ft = (cand.distanceM * 3.28084).toInt()
            val distStr = if (ft >= 2640) {
                String.format(Locale.US, "%.1f mi", cand.distanceM / 1609.344)
            } else {
                "$ft ft"
            }
            losMatchPill.text = KokohoLocale.t(
                activity,
                "In line: ${cand.label} · $distStr (tap to detach)",
                "En linea: ${cand.label} · $distStr (toca para separar)"
            )
            losMatchPill.setTextColor(0xFFECFDF5.toInt())
            losMatchPill.background = pillBg(0xCC065F46.toInt(), 0xAA34D399.toInt())
        } else {
            losMatchPill.text = if (activeLosCandidate != null && forceDetachNewSighting) {
                KokohoLocale.t(activity, "New Sighting (tap to re-link)", "Nuevo Avistamiento (toca para enlazar)")
            } else {
                KokohoLocale.t(activity, "New Sighting", "Nuevo Avistamiento")
            }
            losMatchPill.setTextColor(0xFFFDE68A.toInt())
            losMatchPill.background = pillBg(0xCC0F172A.toInt(), 0xAAFBBD23.toInt())
        }
    }

    private fun bindCamera() {
        if (!hasCameraPermission() || destroyed) return
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (destroyed || !isTabActive) return@addListener
            runCatching {
                val provider = future.get()
                cameraProvider = provider
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                imageCapture = capture

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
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
                val bmp = proxy.toBitmap()
                val boxes = CaptureCvAnalyzer.analyzeLivePreviewFrame(activity, bmp, currentEffectiveHfovDeg)
                if (!bmp.isRecycled) bmp.recycle()
                hudOverlayView.updateLiveBoxes(boxes)
            } finally {
                liveHudBusy.set(false)
            }
        } catch (_: Throwable) {
            liveHudBusy.set(false)
        } finally {
            proxy.close()
        }
    }

    private fun unbindCamera() {
        runCatching { cameraProvider?.unbindAll() }
        boundCamera = null
        imageCapture = null
        imageAnalysis = null
        hudOverlayView.updateLiveBoxes(emptyList())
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

                val thumbW = 140
                val thumbH = ((imgH.toFloat() / imgW.coerceAtLeast(1)) * thumbW).toInt().coerceIn(72, 160)
                val thumb = Bitmap.createScaledBitmap(cleanBmp, thumbW, thumbH, true)

                val cv = CaptureCvAnalyzer.analyzeBitmap(activity, cleanBmp, effectiveHfovDeg = effHfov)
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
                        hfovDeg = effHfov,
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
                    hfovDeg = effHfov,
                    zoomRatio = zoom,
                    imageWidthPx = imgW,
                    imageHeightPx = imgH,
                    losMatch = matched,
                    cvResult = cv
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
            submitArrowButton.isEnabled = false
            submitArrowButton.alpha = 0.42f
            return
        }
        thumbnailScroll.visibility = View.VISIBLE
        submitArrowButton.isEnabled = true
        submitArrowButton.alpha = 1.0f
        submitArrowButton.text = "${capturedShots.size} ->"

        capturedShots.forEachIndexed { idx, shot ->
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
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    capturedShots.removeAt(idx)
                    renderThumbnailStrip()
                }
            }
            val iv = ImageView(activity).apply {
                setImageBitmap(shot.thumbnail)
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            }
            val badgeText = shot.cvResult.badgeSummary().ifBlank { "Shot ${idx + 1} ×" }
            val lbl = TextView(activity).apply {
                text = badgeText
                textSize = 10f
                setTextColor(Color.WHITE)
                maxLines = 1
                setPadding(dp(2), dp(2), dp(2), 0)
            }
            card.addView(iv)
            card.addView(lbl)
            thumbnailStripRow.addView(card)
        }
    }

    /**
     * Runs single-source Rust `kokoho-graph::visual_fusion::process_visual_capture_reel` across
     * the captured shot reel + active RF/BLE/TPMS threats + active ADS-B aircraft.
     */
    fun correlateCapturedReelWithRust(): JSONObject? {
        if (capturedShots.isEmpty()) return null
        val threats = runCatching { KokohoPostureEngine.evaluate(activity).threats }.getOrDefault(emptyList())
        val ambient = KokohoHubClient.cachedAmbientAircraft()

        val framesArr = JSONArray()
        for (s in capturedShots) {
            val detsArr = JSONArray()
            if (s.cvResult.detectedEntities.isNotEmpty()) {
                for (e in s.cvResult.detectedEntities) detsArr.put(e.toRustJson())
            } else if (s.cvResult.plateText.isNotBlank() || s.cvResult.vehicleMake.isNotBlank() || s.cvResult.estimatedDistanceM != null) {
                detsArr.put(
                    CaptureCvAnalyzer.DetectedFrameEntity(
                        detId = "det-0",
                        kind = "VEHICLE",
                        x1Norm = 0.2f, y1Norm = 0.25f, x2Norm = 0.8f, y2Norm = 0.75f,
                        confidence = s.cvResult.mmrConfidence.coerceAtLeast(0.6f),
                        rangefinderM = s.cvResult.estimatedDistanceM,
                        rangefinderSigmaM = s.cvResult.estimatedDistanceSigmaM,
                        plateWidthPx = s.cvResult.plateWidthPx,
                        plateText = s.cvResult.plateText,
                        plateConfidence = s.cvResult.plateConfidence,
                        vehicleMake = s.cvResult.vehicleMake,
                        vehicleModel = s.cvResult.vehicleModel,
                        vehicleYearRange = s.cvResult.vehicleYear,
                        vehicleBodyType = s.cvResult.vehicleBodyType,
                        vehicleColor = s.cvResult.dominantColor,
                        mmrConfidence = s.cvResult.mmrConfidence,
                        makeConfidence = s.cvResult.makeConfidence,
                        embedding128 = s.cvResult.embedding128
                    ).toRustJson()
                )
            }
            framesArr.put(JSONObject().apply {
                put("shot_id", s.shotId)
                put("captured_at_ms", s.capturedAtMs)
                put("observer_lat", s.lat ?: 0.0)
                put("observer_lon", s.lon ?: 0.0)
                put("observer_accuracy_m", (s.accuracyM ?: 6f).toDouble())
                put("true_azimuth_deg", s.azimuthDeg.toDouble())
                put("pitch_deg", s.pitchDeg.toDouble())
                put("effective_hfov_deg", s.hfovDeg.toDouble())
                put("zoom_ratio", s.zoomRatio.toDouble())
                put("image_width_px", s.imageWidthPx)
                put("image_height_px", s.imageHeightPx)
                put("detections", detsArr)
            })
        }

        val rfArr = JSONArray()
        val adsbArr = JSONArray()
        for (t in threats.take(30)) {
            if (t.isAircraft) {
                val lat = t.lat ?: continue
                val lon = t.lon ?: continue
                adsbArr.put(JSONObject().apply {
                    put("entity_uuid", t.uuid)
                    put("icao_hex", t.aircraftHex.orEmpty())
                    put("tail", t.derivedCard?.derivedIdentifier.orEmpty())
                    put("callsign", t.derivedCard?.derivedCallsign.orEmpty())
                    put("owner", t.derivedCard?.derivedOwner.orEmpty())
                    put("lat", lat)
                    put("lon", lon)
                    put("alt_ft_agl", (t.altitudeFtAgl ?: 1200).toDouble())
                    put("heading_deg", t.aircraftTrackDeg ?: 0.0)
                    put("speed_kt", (t.aircraftSpeedMps ?: 0.0) * 1.94384)
                    put("ts_ms", t.updatedAtMs)
                })
            } else {
                val facetKeys = t.evidenceSources.map { it.facetKey }
                val mod = when {
                    facetKeys.any { it.startsWith("hw:kit:tpms:", ignoreCase = true) } -> "TPMS"
                    facetKeys.any { it.startsWith("ble:", ignoreCase = true) || it.startsWith("bt:", ignoreCase = true) } -> "BLE"
                    facetKeys.any { it.startsWith("rf:", ignoreCase = true) } -> "P25"
                    else -> "WIFI"
                }
                rfArr.put(JSONObject().apply {
                    put("emitter_key", facetKeys.firstOrNull() ?: t.hardwareIdentifier ?: t.uuid)
                    put("entity_uuid", t.uuid)
                    put("modality", mod)
                    put("is_facility_candidate", t.whatCode.equals("FACILITY", ignoreCase = true))
                    if (t.lat != null) put("rf_lat", t.lat)
                    if (t.lon != null) put("rf_lon", t.lon)
                    put("rf_sigma_m", t.uncertaintyRadiusM.toDouble().coerceAtLeast(8.0))
                })
            }
        }
        for (ac in ambient.take(20)) {
            adsbArr.put(JSONObject().apply {
                put("icao_hex", ac.hex)
                put("tail", ac.tail)
                put("callsign", ac.callsign)
                put("owner", ac.owner)
                put("lat", ac.lat)
                put("lon", ac.lon)
                put("alt_ft_agl", ac.altFt ?: 1200.0)
                put("heading_deg", ac.trackDeg ?: 0.0)
                put("speed_kt", ac.gsKt ?: 0.0)
                put("ts_ms", System.currentTimeMillis())
            })
        }

        val payload = JSONObject().apply {
            put("frames", framesArr)
            put("rf_candidates", rfArr)
            put("adsb_candidates", adsbArr)
        }.toString()

        val rawOut = KokohoGraphNative.correlateVisualReelJsonSafe(payload) ?: return null
        return runCatching { JSONObject(rawOut) }.getOrNull()
    }

    fun openReportWizardWithCaptures(): android.app.Dialog? {
        if (capturedShots.isEmpty()) return null
        val photos = capturedShots.take(3).map { it.jpegDataUrl }
        val primary = capturedShots.first()
        val los = if (forceDetachNewSighting) null else (primary.losMatch ?: activeLosCandidate)
        val rustFusion = correlateCapturedReelWithRust()
        val primaryTrack = rustFusion?.optJSONArray("tracks")?.optJSONObject(0)

        // Prefer single-source Rust reel corroboration (which protects full-body MMR from zoomed plate frames)
        val bestPlate = capturedShots.maxByOrNull { it.cvResult.plateConfidence }
        val bestMmr = capturedShots.maxByOrNull { it.cvResult.mmrConfidence }
        val bestColor = capturedShots.firstOrNull { it.cvResult.dominantColor.isNotBlank() }?.cvResult?.dominantColor.orEmpty()
        val mergedCv = CaptureCvAnalyzer.CaptureCvResult(
            dominantColor = primaryTrack?.optString("vehicle_color").takeIf { !it.isNullOrBlank() } ?: bestColor,
            plateText = primaryTrack?.optString("plate_text").takeIf { !it.isNullOrBlank() }
                ?: bestPlate?.cvResult?.plateText.orEmpty(),
            plateConfidence = primaryTrack?.optDouble("plate_confidence", 0.0)?.toFloat()
                ?.takeIf { it > 0f } ?: (bestPlate?.cvResult?.plateConfidence ?: 0f),
            vehicleMake = primaryTrack?.optString("vehicle_make").takeIf { !it.isNullOrBlank() }
                ?: bestMmr?.cvResult?.vehicleMake.orEmpty(),
            vehicleModel = primaryTrack?.optString("vehicle_model").takeIf { !it.isNullOrBlank() }
                ?: bestMmr?.cvResult?.vehicleModel.orEmpty(),
            vehicleYear = primaryTrack?.optString("vehicle_year_range").takeIf { !it.isNullOrBlank() }
                ?: bestMmr?.cvResult?.vehicleYear.orEmpty(),
            vehicleBodyType = primaryTrack?.optString("vehicle_body_type").takeIf { !it.isNullOrBlank() }
                ?: bestMmr?.cvResult?.vehicleBodyType.orEmpty(),
            mmrConfidence = primaryTrack?.optDouble("mmr_confidence", 0.0)?.toFloat()
                ?.takeIf { it > 0f } ?: (bestMmr?.cvResult?.mmrConfidence ?: 0f),
            makeConfidence = primaryTrack?.optDouble("make_confidence", 0.0)?.toFloat()
                ?.takeIf { it > 0f } ?: (bestMmr?.cvResult?.makeConfidence ?: 0f),
            estimatedDistanceM = primaryTrack?.optDouble("min_distance_m")?.takeIf { it.isFinite() && it > 0.5 }
                ?: primary.cvResult.estimatedDistanceM,
            estimatedDistanceSigmaM = primaryTrack?.optDouble("est_sigma_m")?.takeIf { it.isFinite() && it > 0.5 }
                ?: primary.cvResult.estimatedDistanceSigmaM,
            matchedPriorShotId = capturedShots.firstNotNullOfOrNull { it.cvResult.matchedPriorShotId },
            matchedPriorSimilarity = capturedShots.maxOfOrNull { it.cvResult.matchedPriorSimilarity } ?: 0f,
            usedOnnxPack = capturedShots.any { it.cvResult.usedOnnxPack }
        )

        val visualEstLat = primaryTrack?.optDouble("est_lat")?.takeIf { it.isFinite() && it != 0.0 }
        val visualEstLon = primaryTrack?.optDouble("est_lon")?.takeIf { it.isFinite() && it != 0.0 }
        val visualEstSigma = primaryTrack?.optDouble("est_sigma_m")?.takeIf { it.isFinite() && it >= 2.0 }

        val metaJson = JSONObject().apply {
            put("schema", "kokoho_capture_v2")
            put("shot_count", capturedShots.size)
            put("used_onnx_pack", mergedCv.usedOnnxPack)
            if (visualEstLat != null && visualEstLon != null) {
                put("est_lat", visualEstLat)
                put("est_lon", visualEstLon)
            }
            if (visualEstSigma != null) put("est_sigma_m", visualEstSigma)
            if (mergedCv.plateText.isNotBlank()) {
                put("cv_plate", mergedCv.plateText)
                put("cv_plate_conf", mergedCv.plateConfidence.toDouble())
            }
            if (mergedCv.vehicleMake.isNotBlank()) {
                put("cv_make", mergedCv.vehicleMake)
                put("cv_model", mergedCv.vehicleModel)
                put("cv_year", mergedCv.vehicleYear)
                put("cv_body_type", mergedCv.vehicleBodyType)
                put("cv_mmr_conf", mergedCv.mmrConfidence.toDouble())
                put("cv_make_conf", mergedCv.makeConfidence.toDouble())
            }
            if (mergedCv.dominantColor.isNotBlank()) put("cv_color", mergedCv.dominantColor)
            if (!mergedCv.matchedPriorShotId.isNullOrBlank()) {
                put("matched_prior_shot_id", mergedCv.matchedPriorShotId)
                put("matched_prior_similarity", mergedCv.matchedPriorSimilarity.toDouble())
            }
            if (rustFusion != null) {
                put("corroborated_tracks", rustFusion.optJSONArray("tracks") ?: JSONArray())
                put("rf_associations", rustFusion.optJSONArray("rf_associations") ?: JSONArray())
                put("aircraft_matches", rustFusion.optJSONArray("aircraft_matches") ?: JSONArray())
            }
            val arr = JSONArray()
            for (s in capturedShots.take(5)) {
                arr.put(JSONObject().apply {
                    put("shot_id", s.shotId)
                    put("captured_at_ms", s.capturedAtMs)
                    if (s.lat != null) put("lat", s.lat)
                    if (s.lon != null) put("lon", s.lon)
                    if (s.accuracyM != null) put("accuracy_m", s.accuracyM.toDouble())
                    put("azimuth_deg", s.azimuthDeg.toDouble())
                    put("pitch_deg", s.pitchDeg.toDouble())
                    put("hfov_deg", s.hfovDeg.toDouble())
                    put("zoom_ratio", s.zoomRatio.toDouble())
                })
            }
            put("shots", arr)
        }.toString()

        // Prefer matched RF association entity UUID or ADS-B aircraft match UUID when LOS wasn't explicitly detached
        val rustLinkedUuid = if (forceDetachNewSighting) null else (
            rustFusion?.optJSONArray("rf_associations")?.optJSONObject(0)
                ?.takeIf { it.optDouble("delta_llr", 0.0) >= 0.70 }
                ?.optString("entity_uuid")?.takeIf { it.isNotBlank() }
                ?: rustFusion?.optJSONArray("aircraft_matches")?.optJSONObject(0)
                    ?.optString("entity_uuid")?.takeIf { it.isNotBlank() }
        )
        val effectiveUuid = los?.entityUuid ?: rustLinkedUuid
        val mode = if (effectiveUuid != null) {
            KokohoReportWizard.Mode.CONFIRM_ADJUST
        } else {
            KokohoReportWizard.Mode.NEW_SIGHTING
        }

        return KokohoReportWizard.open(
            activity = activity,
            mode = mode,
            existingEntityUuid = effectiveUuid,
            initialAgency = los?.agency,
            droppedLat = visualEstLat ?: los?.lat ?: primary.lat,
            droppedLon = visualEstLon ?: los?.lon ?: primary.lon,
            isAirborneHint = los?.isAirborne == true || (rustFusion?.optJSONArray("aircraft_matches")?.length() ?: 0) > 0,
            isDroneHint = los?.isDrone == true,
            initialPhotos = photos,
            initialCaptureCv = mergedCv,
            initialCaptureLos = los,
            initialCaptureMetadataJson = metaJson,
            allowFastSkipSubmit = true,
            onSubmitted = {
                capturedShots.clear()
                renderThumbnailStrip()
                onSubmittedReport()
            }
        )
    }

    companion object {
        fun computeEffectiveHfovDeg(baseHfovDeg: Float, zoomRatio: Float): Float {
            val halfTan = tan(Math.toRadians(baseHfovDeg.toDouble().coerceIn(15.0, 120.0) * 0.5))
            val eff = Math.toDegrees(2.0 * atan(halfTan / zoomRatio.toDouble().coerceAtLeast(0.5)))
            return eff.toFloat().coerceIn(4.0f, 125.0f)
        }

        fun resolveRearCameraBaseHfovDeg(context: Context): Float = runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return@runCatching 62f
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: continue
                val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: continue
                val focal = focals.firstOrNull()?.takeIf { it > 0.5f } ?: continue
                val hfovRad = 2.0 * atan((sensor.width / (2.0 * focal)).toDouble())
                return@runCatching Math.toDegrees(hfovRad).toFloat().coerceIn(30f, 110f)
            }
            62f
        }.getOrDefault(62f)
    }
}
