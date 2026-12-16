package org.tucsoncommunity.kokoho.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.posture.DeviceTrustManager
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.PriorityVault
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-GMS Camera2 + ZXing QR scanner & deep-link handler for single-session Hub authorization
 * (`kokoho://web-auth?c=...&s=...`) and invite seat enrollment (`kokoho://enroll?invite=...` / `/dashboard?invite=...`).
 */
object WebAuthQrDialog {

    const val CAMERA_PERMISSION_REQ_CODE = 49102

    private fun rs(context: Context, resId: Int, vararg args: Any): String =
        KokohoLocale.resString(context, resId, *args)

    fun openScannerOrRequestPermission(activity: AppCompatActivity) {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.CAMERA),
                CAMERA_PERMISSION_REQ_CODE
            )
            return
        }
        showScannerDialog(activity)
    }

    internal fun extractInviteKey(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val uri = runCatching { Uri.parse(text) }.getOrNull()
        if (uri != null) {
            if (uri.scheme.equals("kokoho", ignoreCase = true) &&
                uri.host.equals("enroll", ignoreCase = true)
            ) {
                val inv = (uri.getQueryParameter("invite") ?: uri.getQueryParameter("slug"))?.trim().orEmpty()
                if (inv.isNotEmpty()) return inv
            }
            if (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) {
                val path = uri.path.orEmpty()
                if (path == "/dashboard" || path == "/dashboard/") {
                    val inv = uri.getQueryParameter("invite")?.trim().orEmpty()
                    if (inv.isNotEmpty()) return inv
                }
            }
        }
        if (text.contains("/s/")) {
            val slug = text.substringAfter("/s/").substringBefore('?').substringBefore('/').trim()
            if (slug.isNotEmpty()) return slug
        }
        return null
    }

    fun handleDeepLinkUri(activity: AppCompatActivity, uri: Uri?): Boolean {
        if (uri == null) return false
        if (uri.scheme.equals("kokoho", ignoreCase = true) &&
            uri.host.equals("web-auth", ignoreCase = true)
        ) {
            val c = uri.getQueryParameter("c")?.trim().orEmpty()
            val s = uri.getQueryParameter("s")?.trim().orEmpty()
            val u = uri.getQueryParameter("u")?.trim()?.takeIf { it.isNotEmpty() }
            if (c.isNotEmpty() && s.isNotEmpty()) {
                promptConfirmWebGrant(activity, c, s, u, fromDeepLink = true)
                return true
            }
        }
        if (uri.scheme.equals("kokoho", ignoreCase = true) &&
            uri.host.equals("enroll", ignoreCase = true)
        ) {
            val inviteKey = (uri.getQueryParameter("invite") ?: uri.getQueryParameter("slug"))?.trim().orEmpty()
            if (inviteKey.isNotEmpty()) {
                handleInviteClaim(activity, inviteKey, fromDeepLink = true)
                return true
            }
        }
        return false
    }

    fun handleRawQrPayload(activity: AppCompatActivity, raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        val uri = runCatching { Uri.parse(text) }.getOrNull()
        if (uri != null && uri.scheme.equals("kokoho", ignoreCase = true) &&
            uri.host.equals("web-auth", ignoreCase = true)
        ) {
            val c = uri.getQueryParameter("c")?.trim().orEmpty()
            val s = uri.getQueryParameter("s")?.trim().orEmpty()
            val u = uri.getQueryParameter("u")?.trim()?.takeIf { it.isNotEmpty() }
            if (c.isNotEmpty() && s.isNotEmpty()) {
                promptConfirmWebGrant(activity, c, s, u, fromDeepLink = false)
                return true
            }
        }
        val inviteKey = extractInviteKey(text)
        if (!inviteKey.isNullOrEmpty()) {
            handleInviteClaim(activity, inviteKey, fromDeepLink = false)
            return true
        }
        return false
    }

    fun handleInviteClaim(
        activity: AppCompatActivity,
        inviteKey: String,
        fromDeepLink: Boolean = false
    ) {
        val cleanKey = inviteKey.trim().substringAfterLast('/').substringBefore('?').substringBefore('&').substringBefore('#').trim()
        if (cleanKey.isEmpty() || activity.isFinishing || activity.isDestroyed) return

        val existingSlug = DeviceTrustManager.currentSeatSlug(activity)
        if (DeviceTrustManager.isEnrolled(activity) &&
            !existingSlug.isNullOrBlank() &&
            !existingSlug.equals(cleanKey, ignoreCase = true)
        ) {
            val appLabel = resolveAppLabel(activity)
            val curRole = DeviceTrustManager.formatRoleForDisplay(DeviceTrustManager.enrolledRole(activity))
            val curLabel = DeviceTrustManager.enrolledLabel(activity).trim()
            val seatDesc = if (curLabel.isNotEmpty()) "\"$curLabel\" ($curRole)" else curRole
            KokohoJourneyUi.showModal(
                activity = activity,
                title = rs(activity, R.string.qr_switch_seat_title, appLabel),
                subtitle = rs(activity, R.string.qr_switch_seat_subtitle, appLabel, seatDesc)
            ) { body, dismiss ->
                val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
                val msgTv = TextView(activity).apply {
                    text = rs(activity, R.string.qr_switch_seat_body, appLabel, seatDesc)
                    textSize = 14.5f
                    setTextColor(KokohoJourneyUi.inkPrimary(activity))
                    setLineSpacing(0f, 1.28f)
                    setPadding(0, dp(2), 0, dp(14))
                }
                body.addView(msgTv)
                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val cancelBtn = KokohoJourneyUi.secondaryActionButton(activity, rs(activity, R.string.action_cancel)) {
                    dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                }
                val switchBtn = KokohoJourneyUi.primaryActionButton(activity, rs(activity, R.string.qr_switch_claim_button)) {
                    dismiss()
                    executeInviteClaim(activity, cleanKey, fromDeepLink)
                }
                btnRow.addView(cancelBtn)
                btnRow.addView(switchBtn)
                body.addView(btnRow)
            }
            return
        }

        executeInviteClaim(activity, cleanKey, fromDeepLink)
    }

    private fun executeInviteClaim(
        activity: AppCompatActivity,
        cleanKey: String,
        fromDeepLink: Boolean
    ) {
        DeviceTrustManager.claimSeatBySlug(activity, cleanKey) { ok, msg ->
            if (ok) {
                PriorityVault.syncAllAsync(activity)
            }
            showAuthResultModal(
                activity = activity,
                ok = ok,
                message = msg,
                isSeatClaim = true,
                fromDeepLink = fromDeepLink
            )
        }
    }

    private fun resolveAppLabel(activity: AppCompatActivity): String =
        runCatching {
            activity.applicationInfo.loadLabel(activity.packageManager).toString().trim()
        }.getOrDefault("").ifEmpty { "Kokoho" }

    private fun showAuthResultModal(
        activity: AppCompatActivity,
        ok: Boolean,
        message: String,
        isSeatClaim: Boolean = false,
        fromDeepLink: Boolean = false
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val appLabel = resolveAppLabel(activity)
        val title = when {
            ok && isSeatClaim -> rs(activity, R.string.qr_result_enrolled_title)
            isSeatClaim -> rs(activity, R.string.qr_result_enroll_failed_title)
            ok -> rs(activity, R.string.qr_result_auth_ok_title)
            else -> rs(activity, R.string.qr_result_auth_failed_title)
        }
        val subtitle = if (ok) {
            rs(activity, R.string.qr_result_confirmed_in, appLabel)
        } else {
            rs(activity, R.string.qr_result_handled_by, appLabel)
        }
        val bodyCopy = buildString {
            append(message.trim())
            if (ok && fromDeepLink && !message.contains("Switch back to your browser", ignoreCase = true)) {
                append("\n\n")
                append(rs(activity, R.string.qr_result_switch_back_browser))
            }
            if (!ok) {
                append("\n\n")
                append(rs(activity, R.string.qr_result_handled_by_app, appLabel))
            }
        }
        KokohoJourneyUi.showModal(
            activity = activity,
            title = title,
            subtitle = subtitle
        ) { body, dismiss ->
            val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
            val msgTv = TextView(activity).apply {
                text = bodyCopy
                textSize = 14.5f
                setTextColor(KokohoJourneyUi.inkPrimary(activity))
                setLineSpacing(0f, 1.28f)
                setPadding(0, dp(2), 0, dp(14))
            }
            body.addView(msgTv)

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val isVpnGateMessage = message.contains("VPN", ignoreCase = true) ||
                message.contains("metro", ignoreCase = true) ||
                message.contains("current city", ignoreCase = true)
            if (!ok && isVpnGateMessage) {
                val recheckBtn = KokohoJourneyUi.secondaryActionButton(activity, rs(activity, R.string.qr_recheck_vpn_button)) {
                    org.tucsoncommunity.kokoho.posture.VpnGeoGate.recheckAsync(activity, forceSeatedCheck = true) { verdict ->
                        if (verdict == org.tucsoncommunity.kokoho.posture.VpnGeoGate.Verdict.ALLOWED) {
                            dismiss()
                            android.widget.Toast.makeText(
                                activity,
                                rs(activity, R.string.qr_vpn_verified_toast),
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        } else {
                            android.widget.Toast.makeText(
                                activity,
                                rs(activity, R.string.qr_vpn_still_local_toast),
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                }
                btnRow.addView(recheckBtn)
            }
            val doneBtn = KokohoJourneyUi.primaryActionButton(
                activity,
                rs(activity, if (ok) R.string.action_done else R.string.action_ok)
            ) {
                dismiss()
            }
            btnRow.addView(doneBtn)
            body.addView(btnRow)
        }
    }

    private fun promptConfirmWebGrant(
        activity: AppCompatActivity,
        challengeId: String,
        secret: String,
        slugHint: String?,
        fromDeepLink: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val appLabel = resolveAppLabel(activity)
        KokohoJourneyUi.showModal(
            activity = activity,
            title = rs(activity, R.string.qr_confirm_web_title),
            subtitle = rs(activity, R.string.qr_confirm_web_subtitle, appLabel)
        ) { body, dismiss ->
            val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(10), 0, 0)
            }
            val cancelBtn = KokohoJourneyUi.secondaryActionButton(activity, rs(activity, R.string.action_cancel)) {
                dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            }
            val authBtn = KokohoJourneyUi.primaryActionButton(activity, rs(activity, R.string.qr_authorize_session_button)) {
                dismiss()
                DeviceTrustManager.grantWebSession(activity, challengeId, secret, slugHint) { ok, msg ->
                    showAuthResultModal(
                        activity = activity,
                        ok = ok,
                        message = msg,
                        isSeatClaim = false,
                        fromDeepLink = fromDeepLink
                    )
                }
            }
            btnRow.addView(cancelBtn)
            btnRow.addView(authBtn)
            body.addView(btnRow)
        }
    }

    @SuppressLint("MissingPermission")
    private fun showScannerDialog(activity: AppCompatActivity) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val modalW = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()

        val dialog = KokohoJourneyUi.createCustomModal(activity)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = modalW
            background = KokohoJourneyUi.cardDrawable(activity, KokohoJourneyUi.surfaceBg(activity), KokohoJourneyUi.borderStrong(activity), 18)
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val titleTv = TextView(activity).apply {
            text = rs(activity, R.string.qr_scanner_title)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = rs(activity, R.string.qr_scanner_close_cd)
            background = KokohoJourneyUi.pillDrawable(activity, KokohoJourneyUi.surfaceElevated(activity), KokohoJourneyUi.borderSubtle(activity))
            setImageDrawable(KokohoJourneyUi.VectorIconDrawable(activity, KokohoJourneyUi.VectorIconKind.CLOSE_X, strokeColor = KokohoJourneyUi.inkPrimary(activity)))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(titleTv)
        header.addView(closeBtn)
        outer.addView(header)

        val statusHint = TextView(activity).apply {
            val status = DeviceTrustManager.enrollmentStatus(activity)
            text = if (status == "ENROLLED") {
                rs(activity, R.string.qr_scanner_hint_enrolled)
            } else {
                rs(activity, R.string.qr_scanner_hint_unenrolled)
            }
            textSize = 13f
            setTextColor(KokohoJourneyUi.inkSecondary(activity))
            setPadding(0, 0, 0, dp(10))
        }
        outer.addView(statusHint)

        val previewFrame = FrameLayout(activity).apply {
            background = KokohoJourneyUi.cardDrawable(activity, 0xFF000000.toInt(), KokohoJourneyUi.borderSubtle(activity), 12)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(280))
        }
        val textureView = TextureView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        previewFrame.addView(textureView)
        outer.addView(previewFrame)

        var cameraThread: HandlerThread? = null
        var cameraHandler: Handler? = null
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null
        val consumed = AtomicBoolean(false)
        val qrReader = QRCodeReader()
        val qrHints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
            put(DecodeHintType.TRY_HARDER, true)
        }
        var activeSensorOrientation = 90
        val previewBufW = 640
        val previewBufH = 480

        fun applyPreviewCenterCrop(viewW: Int, viewH: Int) {
            if (viewW <= 0 || viewH <= 0) return
            val displayRotation = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    activity.display?.rotation ?: Surface.ROTATION_0
                } else {
                    @Suppress("DEPRECATION")
                    activity.windowManager.defaultDisplay.rotation
                }
            }.getOrDefault(Surface.ROTATION_0)
            val matrix = computeCenterCropTransform(
                viewWidth = viewW,
                viewHeight = viewH,
                bufferWidth = previewBufW,
                bufferHeight = previewBufH,
                sensorOrientationDeg = activeSensorOrientation,
                displayRotation = displayRotation
            )
            textureView.setTransform(matrix)
        }

        fun releaseCamera() {
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null
            runCatching { imageReader?.close() }
            imageReader = null
            runCatching { cameraThread?.quitSafely() }
            cameraThread = null
            cameraHandler = null
        }

        dialog.setOnDismissListener { releaseCamera() }

        fun startCameraPreview(st: SurfaceTexture) {
            val mgr = activity.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            val camId = runCatching {
                mgr.cameraIdList.firstOrNull { id ->
                    mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK
                } ?: mgr.cameraIdList.firstOrNull()
            }.getOrNull() ?: return
            activeSensorOrientation = runCatching {
                mgr.getCameraCharacteristics(camId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            }.getOrDefault(90)
            activity.runOnUiThread { applyPreviewCenterCrop(textureView.width, textureView.height) }

            val thread = HandlerThread("kokoho-qr-cam").apply { start() }
            cameraThread = thread
            val handler = Handler(thread.looper)
            cameraHandler = handler

            st.setDefaultBufferSize(previewBufW, previewBufH)
            val previewSurface = Surface(st)
            val reader = ImageReader.newInstance(previewBufW, previewBufH, ImageFormat.YUV_420_888, 2)
            imageReader = reader

            reader.setOnImageAvailableListener({ ir ->
                val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (consumed.get()) return@setOnImageAvailableListener
                    val plane = img.planes.firstOrNull() ?: return@setOnImageAvailableListener
                    val buf = plane.buffer
                    val rowStride = plane.rowStride
                    val w = img.width
                    val h = img.height
                    val yBytes = ByteArray(w * h)
                    if (rowStride == w) {
                        buf.get(yBytes, 0, w * h)
                    } else {
                        val rowBuf = ByteArray(rowStride)
                        for (row in 0 until h) {
                            val toRead = if (row == h - 1) minOf(rowStride, buf.remaining()) else rowStride
                            buf.get(rowBuf, 0, toRead)
                            System.arraycopy(rowBuf, 0, yBytes, row * w, w)
                        }
                    }
                    val source = PlanarYUVLuminanceSource(yBytes, w, h, 0, 0, w, h, false)
                    val bitmap = BinaryBitmap(HybridBinarizer(source))
                    val decoded = runCatching { qrReader.decode(bitmap, qrHints) }.getOrNull()
                    qrReader.reset()
                    val text = decoded?.text?.trim()
                    if (!text.isNullOrEmpty() && consumed.compareAndSet(false, true)) {
                        activity.runOnUiThread {
                            dialog.dismiss()
                            if (!handleRawQrPayload(activity, text)) {
                                showAuthResultModal(
                                    activity = activity,
                                    ok = false,
                                    message = rs(activity, R.string.qr_invalid_code_error),
                                    isSeatClaim = false,
                                    fromDeepLink = false
                                )
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    img.close()
                }
            }, handler)

            runCatching {
                mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                    override fun onOpened(cam: CameraDevice) {
                        cameraDevice = cam
                        runCatching {
                            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(previewSurface)
                                addTarget(reader.surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }
                            @Suppress("DEPRECATION")
                            cam.createCaptureSession(
                                listOf(previewSurface, reader.surface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(session: CameraCaptureSession) {
                                        captureSession = session
                                        runCatching { session.setRepeatingRequest(req.build(), null, handler) }
                                    }
                                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                                },
                                handler
                            )
                        }
                    }

                    override fun onDisconnected(cam: CameraDevice) {
                        cam.close()
                    }

                    override fun onError(cam: CameraDevice, error: Int) {
                        cam.close()
                    }
                }, handler)
            }
        }

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                applyPreviewCenterCrop(width, height)
                startCameraPreview(surface)
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                applyPreviewCenterCrop(width, height)
            }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        dialog.setContentView(outer, ViewGroup.LayoutParams(modalW, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(modalW, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /**
     * Computes a center-crop (FILL_CENTER) [Matrix] for a Camera2 [TextureView] so the preview
     * always preserves true 1:1 pixel aspect ratio and fills the viewport cleanly without stretching.
     */
    internal fun computeCenterCropTransform(
        viewWidth: Int,
        viewHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        sensorOrientationDeg: Int,
        displayRotation: Int
    ): Matrix {
        val matrix = Matrix()
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) {
            return matrix
        }
        val vw = viewWidth.toFloat()
        val vh = viewHeight.toFloat()
        val cx = vw / 2f
        val cy = vh / 2f
        val viewRect = RectF(0f, 0f, vw, vh)

        // Camera2 back sensors are typically 90 or 270 deg; when upright in portrait (ROTATION_0/180),
        // TextureView presents the sensor-rotated buffer with width=min(bufW,bufH), height=max(bufW,bufH).
        val sensorSwaps = (sensorOrientationDeg % 180) != 0
        val isLandscapeDisplay =
            displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270

        if (isLandscapeDisplay) {
            val bufRect = RectF(0f, 0f, bufferHeight.toFloat(), bufferWidth.toFloat())
            bufRect.offset(cx - bufRect.centerX(), cy - bufRect.centerY())
            matrix.setRectToRect(viewRect, bufRect, Matrix.ScaleToFit.FILL)
            val fillScale = maxOf(vh / bufferHeight.toFloat(), vw / bufferWidth.toFloat())
            matrix.postScale(fillScale, fillScale, cx, cy)
            matrix.postRotate(90f * (displayRotation - 2), cx, cy)
            return matrix
        }

        val naturalW = if (sensorSwaps) bufferHeight.toFloat() else bufferWidth.toFloat()
        val naturalH = if (sensorSwaps) bufferWidth.toFloat() else bufferHeight.toFloat()
        val scaleToFill = maxOf(vw / naturalW, vh / naturalH)
        val sx = (naturalW * scaleToFill) / vw
        val sy = (naturalH * scaleToFill) / vh
        matrix.setScale(sx, sy, cx, cy)
        if (displayRotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, cx, cy)
        }
        return matrix
    }
}
