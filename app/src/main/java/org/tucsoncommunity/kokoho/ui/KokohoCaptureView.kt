package org.tucsoncommunity.kokoho.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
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
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Top-level `Capture` tab view (`Monitor | Map | Capture | Search`):
 * - Lightweight FOSS CameraX viewfinder + ImageCapture (zero Play Services)
 * - On-screen shutter + hardware Volume Up/Down shutter (dispatched from MainActivity)
 * - Live true-north compass azimuth + pitch HUD with Line-of-Sight (LOS) detection prefill
 *   (tappable to attach/detach into New Sighting)
 * - Multi-photo capture strip (tap thumbnail to remove) + right-arrow (`->`) handoff to
 *   [KokohoReportWizard] with skippable fast-submit
 * - Real offline ONNX Runtime CV pipeline (`CaptureCvAnalyzer`: EXIF strip, body color,
 *   MIT `fast-alpr` plate detect+OCR, Make/Model/Year + 128-D visual re-ID embedding)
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
        val losMatch: CaptureLosMatcher.LosCandidate?,
        var cvResult: CaptureCvAnalyzer.CaptureCvResult
    )

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    val root: FrameLayout
    private val previewView: PreviewView
    private val permissionOverlay: LinearLayout
    private val hudHeadingTv: TextView
    val losMatchPill: TextView
    val cvPackPill: TextView
    private val thumbnailStripRow: LinearLayout
    private val thumbnailScroll: HorizontalScrollView
    val shutterButton: MaterialButton
    val submitArrowButton: MaterialButton

    private val cvExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-capture-cv").apply { isDaemon = true }
    }
    private val sensorManager = activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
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

    private var currentHfovDeg: Float = 62f
    private var activeLosCandidate: CaptureLosMatcher.LosCandidate? = null
    private var forceDetachNewSighting: Boolean = false
    private var lastLosEvalMs: Long = 0L

    val capturedShots = ArrayList<CapturedShot>()

    init {
        previewView = PreviewView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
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
                "Take rapid field photos with shutter or Volume keys. EXIF is stripped automatically and offline CV reads plates, make/model/year, and visual fingerprints.",
                "Toma fotos rapidas con el boton o teclas de volumen. EXIF se elimina automaticamente y la IA local lee placas, marca/modelo/ano y huella visual."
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

        // Top HUD bar (compass + pitch + LOS match chip + offline CV pack status)
        hudHeadingTv = TextView(activity).apply {
            text = "N 000° · 0°"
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
                if (!CaptureCvAnalyzer.isPackInstalled(activity) && !downloadingPack) {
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

        // Bottom dock: multi-photo thumbnail strip + shutter + right-arrow submit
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
            setPadding(dp(16), dp(10), dp(16), dp(14))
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
            cvPackPill.text = KokohoLocale.t(activity, "Offline CV Ready ($ver)", "CV Local Listo ($ver)")
            cvPackPill.setTextColor(0xFF6EE7B7.toInt())
            cvPackPill.background = pillBg(0xCC064E3B.toInt(), 0x8834D399.toInt())
        } else {
            cvPackPill.text = KokohoLocale.t(
                activity,
                "Tap to Download Offline CV Pack (ALPR + Make/Model/Year)",
                "Toca para Descargar Paquete CV Local (Placas + Marca/Modelo/Ano)"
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
                res.onSuccess {
                    syncCvPackBadge()
                    Toast.makeText(activity, "Offline CV pack installed (ALPR + Make/Model/Year ready).", Toast.LENGTH_SHORT).show()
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
        val card = CaptureLosMatcher.cardinalLabel(trueAz)
        val pSign = if (pitch >= 0f) "+" else ""
        hudHeadingTv.text = String.format(Locale.US, "%s %03.0f° · %s%.0f°", card, trueAz, pSign, pitch)
        refreshLosMatch(force = false)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun refreshLosMatch(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastLosEvalMs < 500L) return
        lastLosEvalMs = now
        val loc = ScanForegroundService.lastFix
        if (loc == null) {
            activeLosCandidate = null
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
            hfovDeg = currentHfovDeg,
            threats = threats,
            ambientAircraft = ambient
        )
        activeLosCandidate = cands.firstOrNull()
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
                provider.unbindAll()
                provider.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
            }.onFailure {
                // Keep UI usable in headless/emulator/Robolectric environments without camera hardware
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private fun unbindCamera() {
        runCatching { cameraProvider?.unbindAll() }
        imageCapture = null
    }

    /** Called by on-screen shutter button OR hardware Volume Up/Down key while Capture tab is active. */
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
        val hfov = currentHfovDeg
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
                val shotsDir = File(activity.filesDir, "capture_shots").apply { mkdirs() }
                val outFile = File(shotsDir, "$shotId.jpg")
                FileOutputStream(outFile).use { it.write(cleanBytes) }
                val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(cleanBytes, Base64.NO_WRAP)

                val thumbW = 140
                val thumbH = ((cleanBmp.height.toFloat() / cleanBmp.width.coerceAtLeast(1)) * thumbW).toInt().coerceIn(72, 160)
                val thumb = Bitmap.createScaledBitmap(cleanBmp, thumbW, thumbH, true)

                val cv = CaptureCvAnalyzer.analyzeBitmap(activity, cleanBmp)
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
                        hfovDeg = hfov,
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
                    hfovDeg = hfov,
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

    fun openReportWizardWithCaptures(): android.app.Dialog? {
        if (capturedShots.isEmpty()) return null
        val photos = capturedShots.take(3).map { it.jpegDataUrl }
        val primary = capturedShots.first()
        val los = if (forceDetachNewSighting) null else (primary.losMatch ?: activeLosCandidate)

        // Merge strongest CV predictions across captured shots
        val bestPlate = capturedShots.maxByOrNull { it.cvResult.plateConfidence }
        val bestMmr = capturedShots.maxByOrNull { it.cvResult.mmrConfidence }
        val bestColor = capturedShots.firstOrNull { it.cvResult.dominantColor.isNotBlank() }?.cvResult?.dominantColor.orEmpty()
        val mergedCv = CaptureCvAnalyzer.CaptureCvResult(
            dominantColor = bestColor,
            plateText = bestPlate?.cvResult?.plateText.orEmpty(),
            plateConfidence = bestPlate?.cvResult?.plateConfidence ?: 0f,
            vehicleMake = bestMmr?.cvResult?.vehicleMake.orEmpty(),
            vehicleModel = bestMmr?.cvResult?.vehicleModel.orEmpty(),
            vehicleYear = bestMmr?.cvResult?.vehicleYear.orEmpty(),
            vehicleBodyType = bestMmr?.cvResult?.vehicleBodyType.orEmpty(),
            mmrConfidence = bestMmr?.cvResult?.mmrConfidence ?: 0f,
            matchedPriorShotId = capturedShots.firstNotNullOfOrNull { it.cvResult.matchedPriorShotId },
            matchedPriorSimilarity = capturedShots.maxOfOrNull { it.cvResult.matchedPriorSimilarity } ?: 0f,
            usedOnnxPack = capturedShots.any { it.cvResult.usedOnnxPack }
        )

        val metaJson = JSONObject().apply {
            put("schema", "kokoho_capture_v1")
            put("shot_count", capturedShots.size)
            put("used_onnx_pack", mergedCv.usedOnnxPack)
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
            }
            if (mergedCv.dominantColor.isNotBlank()) put("cv_color", mergedCv.dominantColor)
            if (!mergedCv.matchedPriorShotId.isNullOrBlank()) {
                put("matched_prior_shot_id", mergedCv.matchedPriorShotId)
                put("matched_prior_similarity", mergedCv.matchedPriorSimilarity.toDouble())
            }
            val arr = JSONArray()
            for (s in capturedShots.take(3)) {
                arr.put(JSONObject().apply {
                    put("shot_id", s.shotId)
                    put("captured_at_ms", s.capturedAtMs)
                    if (s.lat != null) put("lat", s.lat)
                    if (s.lon != null) put("lon", s.lon)
                    if (s.accuracyM != null) put("accuracy_m", s.accuracyM.toDouble())
                    put("azimuth_deg", s.azimuthDeg.toDouble())
                    put("pitch_deg", s.pitchDeg.toDouble())
                    put("hfov_deg", s.hfovDeg.toDouble())
                })
            }
            put("shots", arr)
        }.toString()

        val mode = if (los?.entityUuid != null) {
            KokohoReportWizard.Mode.CONFIRM_ADJUST
        } else {
            KokohoReportWizard.Mode.NEW_SIGHTING
        }

        return KokohoReportWizard.open(
            activity = activity,
            mode = mode,
            existingEntityUuid = los?.entityUuid,
            initialAgency = los?.agency,
            droppedLat = los?.lat ?: primary.lat,
            droppedLon = los?.lon ?: primary.lon,
            isAirborneHint = los?.isAirborne == true,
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
}
