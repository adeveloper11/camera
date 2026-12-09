package com.abhinav.mediacompressor

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Environment
import android.util.Range
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.abhinav.mediacompressor.databinding.ActivityCameraBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Pro camera built on CameraX:
 *  Photo: max-quality capture (CAPTURE_MODE_MAXIMIZE_QUALITY, JPEG 100, highest resolution the
 *         phone exposes), optional HDR / Night / Auto vendor extensions, flash, tap-to-focus,
 *         pinch & preset zoom (0.6x ultrawide / 1x / 3x telephoto where exposed).
 *  Video: 4K or 1080p, optional 60 fps, stabilisation, 10-bit HDR (HLG), high bitrate.
 *  After capture: photo -> WebP q90, video -> HEVC re-encode (CaptureProcessor).
 */
class CameraActivity : AppCompatActivity() {

    private lateinit var b: ActivityCameraBinding
    private lateinit var prefs: CameraPrefs

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var videoMode = false
    private var rotation = Surface.ROTATION_0

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true) startCamera()
        else {
            Toast.makeText(this, R.string.camera_permission_needed, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val r = when (o) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (r != rotation) {
                    rotation = r
                    imageCapture?.targetRotation = r
                    // video rotation is fixed for the length of a recording
                    if (recording == null) videoCapture?.targetRotation = r
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        b = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = CameraPrefs(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        ViewCompat.setOnApplyWindowInsetsListener(b.controls) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            b.topBar.updatePadding(top = bars.top + dp(8))
            v.updatePadding(bottom = bars.bottom + dp(16))
            insets
        }

        b.btnShutter.setOnClickListener { if (videoMode) toggleRecording() else takePhoto() }
        b.btnFlip.setOnClickListener {
            if (recording != null) return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            bind()
        }
        b.modePhoto.setOnClickListener { setMode(false) }
        b.modeVideo.setOnClickListener { setMode(true) }
        b.btnFlash.setOnClickListener { cycleFlash() }
        b.btnEffect.setOnClickListener { cycleEffect() }
        b.btnSettings.setOnClickListener { showSettings() }
        b.btnLast.setOnClickListener { openLast() }
        setupTouch()
        refreshTopBar()
        setMode(false, rebind = false)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { CaptureProcessor.status.collect { b.status.text = it; b.status.visibility = if (it.isEmpty()) View.GONE else View.VISIBLE } }
                launch { CaptureProcessor.lastSaved.collect { b.btnLast.isEnabled = it != null } }
            }
        }

        val needed = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) startCamera() else permissions.launch(needed.toTypedArray())
    }

    override fun onStart() {
        super.onStart()
        orientationListener.enable()
    }

    override fun onStop() {
        super.onStop()
        orientationListener.disable()
        recording?.stop()   // finalises the file; it is still processed
    }

    // ---------------------------------------------------------------- binding

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val p = future.get()
            provider = p
            val extFuture = ExtensionsManager.getInstanceAsync(this, p)
            extFuture.addListener({
                extensions = runCatching { extFuture.get() }.getOrNull()
                refreshTopBar()
                bind()
            }, ContextCompat.getMainExecutor(this))
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bind() {
        val p = provider ?: return
        p.unbindAll()
        val base = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        if (!p.hasCamera(base)) {
            Toast.makeText(this, "Camera not available", Toast.LENGTH_SHORT).show(); return
        }
        try {
            if (videoMode) bindVideo(p, base) else bindPhoto(p, base)
        } catch (e: Exception) {
            Toast.makeText(this, "Camera error: ${e.message}", Toast.LENGTH_LONG).show()
        }
        refreshTopBar()
        observeZoom()
    }

    private fun previewFor(ratio: AspectRatioStrategy) = Preview.Builder()
        .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
        .build().also { it.setSurfaceProvider(b.preview.surfaceProvider) }

    private fun bindPhoto(p: ProcessCameraProvider, base: CameraSelector) {
        var selector = base
        val effect = prefs.photoEffect
        val em = extensions
        if (effect != ExtensionMode.NONE && em != null && em.isExtensionAvailable(base, effect)) {
            selector = em.getExtensionEnabledCameraSelector(base, effect)
        }

        val ic = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(100)
            .setFlashMode(prefs.flash)
            .setTargetRotation(rotation)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    // lets the phone hand over its full-res (e.g. 50 MP) stream if it allows it
                    .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                    .build()
            )
            .build()

        val preview = previewFor(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        camera = p.bindToLifecycle(this, selector, preview, ic)
        imageCapture = ic
        videoCapture = null
    }

    private fun bindVideo(p: ProcessCameraProvider, base: CameraSelector) {
        val info = base.filter(p.availableCameraInfos).first()
        val caps = Recorder.getVideoCapabilities(info)

        val wantHdr = prefs.hdrVideo && caps.supportedDynamicRanges.contains(DynamicRange.HLG_10_BIT)
        val range = if (wantHdr) DynamicRange.HLG_10_BIT else DynamicRange.SDR
        val supported = caps.getSupportedQualities(range)
        val quality = if (prefs.video4k && Quality.UHD in supported) Quality.UHD else Quality.FHD

        fun build(fps60: Boolean): VideoCapture<Recorder> {
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(quality))
                )
                // high bitrate for the master recording; the encoder clamps to what it supports
                .setTargetVideoEncodingBitRate(
                    when {
                        quality == Quality.UHD && fps60 -> 90_000_000
                        quality == Quality.UHD -> 60_000_000
                        fps60 -> 40_000_000
                        else -> 24_000_000
                    }
                )
                .setAspectRatio(AspectRatio.RATIO_16_9)
                .build()
            val vb = VideoCapture.Builder(recorder)
                .setDynamicRange(range)
                .setTargetRotation(rotation)
            if (prefs.stabilize && caps.isStabilizationSupported) vb.setVideoStabilizationEnabled(true)
            if (fps60) vb.setTargetFrameRate(Range(60, 60))
            return vb.build()
        }

        val preview = previewFor(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
        var vc = build(prefs.fps60)
        try {
            camera = p.bindToLifecycle(this, base, preview, vc)
        } catch (e: IllegalArgumentException) {
            if (!prefs.fps60) throw e
            // This phone can't do 60 fps at this quality/HDR combination – fall back to 30
            p.unbindAll()
            vc = build(false)
            camera = p.bindToLifecycle(this, base, preview, vc)
            Toast.makeText(this, R.string.fps60_unsupported, Toast.LENGTH_LONG).show()
        }
        videoCapture = vc
        imageCapture = null
        b.videoInfo.text = buildString {
            append(if (quality == Quality.UHD) "4K" else "1080p")
            append(if (prefs.fps60) " 60" else " 30")
            if (wantHdr) append(" · HDR10")
            if (prefs.stabilize && caps.isStabilizationSupported) append(" · Stab")
        }
    }

    // ---------------------------------------------------------------- capture

    private fun takePhoto() {
        val ic = imageCapture ?: return
        val file = File(cacheDir, "cap_${System.currentTimeMillis()}.jpg")
        val meta = ImageCapture.Metadata().apply {
            isReversedHorizontal = lensFacing == CameraSelector.LENS_FACING_FRONT
        }
        val options = ImageCapture.OutputFileOptions.Builder(file).setMetadata(meta).build()
        b.btnShutter.isEnabled = false
        flashScreen()
        ic.takePicture(options, ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    b.btnShutter.isEnabled = true
                    CaptureProcessor.photo(this@CameraActivity, file, prefs.photoToWebp, prefs.keepOriginals)
                }

                override fun onError(e: ImageCaptureException) {
                    b.btnShutter.isEnabled = true
                    file.delete()
                    Toast.makeText(this@CameraActivity, "Capture failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            })
    }

    @SuppressLint("MissingPermission")
    private fun toggleRecording() {
        recording?.let { it.stop(); return }
        val vc = videoCapture ?: return
        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: cacheDir
        val file = File(dir, "rec_${System.currentTimeMillis()}.mp4")
        var pending = vc.output.prepareRecording(this, FileOutputOptions.Builder(file).build())
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> setRecordingUi(true)
                is VideoRecordEvent.Status -> {
                    val s = TimeUnit.NANOSECONDS.toSeconds(event.recordingStats.recordedDurationNanos)
                    b.timer.text = "%02d:%02d".format(s / 60, s % 60)
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    setRecordingUi(false)
                    videoCapture?.targetRotation = rotation
                    // These errors still leave a playable file behind
                    val usable = !event.hasError() || event.error in setOf(
                        VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
                        VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
                        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
                        VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
                    )
                    if (usable && file.exists() && file.length() > 0) {
                        CaptureProcessor.video(this, file, prefs.compressVideo, prefs.keepOriginals)
                    } else {
                        file.delete()
                        Toast.makeText(this, "Recording failed (${event.error})", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- UI

    private fun setMode(video: Boolean, rebind: Boolean = true) {
        if (recording != null) return
        videoMode = video
        b.modePhoto.alpha = if (video) 0.5f else 1f
        b.modeVideo.alpha = if (video) 1f else 0.5f
        b.btnShutter.setImageResource(if (video) R.drawable.shutter_video else R.drawable.shutter_photo)
        b.videoInfo.visibility = if (video) View.VISIBLE else View.GONE
        b.btnFlash.visibility = if (video) View.GONE else View.VISIBLE
        b.btnEffect.visibility = if (video) View.GONE else View.VISIBLE
        if (rebind) bind()
    }

    private fun setRecordingUi(on: Boolean) {
        b.btnShutter.setImageResource(if (on) R.drawable.shutter_stop else R.drawable.shutter_video)
        b.timer.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) b.timer.text = "00:00"
        val enabled = !on
        listOf(b.btnFlip, b.modePhoto, b.modeVideo, b.btnSettings, b.btnLast).forEach { it.isEnabled = enabled }
    }

    private fun cycleFlash() {
        prefs.flash = when (prefs.flash) {
            ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
            ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
        imageCapture?.flashMode = prefs.flash
        refreshTopBar()
    }

    private fun availableEffects(): List<Int> {
        val em = extensions ?: return listOf(ExtensionMode.NONE)
        val base = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        return listOf(ExtensionMode.NONE) + listOf(ExtensionMode.AUTO, ExtensionMode.HDR, ExtensionMode.NIGHT)
            .filter { runCatching { em.isExtensionAvailable(base, it) }.getOrDefault(false) }
    }

    private fun cycleEffect() {
        val list = availableEffects()
        if (list.size == 1) {
            Toast.makeText(this, R.string.no_extensions, Toast.LENGTH_LONG).show(); return
        }
        val i = list.indexOf(prefs.photoEffect)
        prefs.photoEffect = list[(i + 1) % list.size]
        bind()
    }

    private fun refreshTopBar() {
        b.btnFlash.text = when (prefs.flash) {
            ImageCapture.FLASH_MODE_AUTO -> "Flash A"
            ImageCapture.FLASH_MODE_ON -> "Flash On"
            else -> "Flash Off"
        }
        val effects = availableEffects()
        // only reset once extensions are actually known for this lens
        if (extensions != null && prefs.photoEffect !in effects) prefs.photoEffect = ExtensionMode.NONE
        b.btnEffect.text = when (prefs.photoEffect) {
            ExtensionMode.HDR -> "HDR"
            ExtensionMode.NIGHT -> "Night"
            ExtensionMode.AUTO -> "Auto"
            else -> "Standard"
        }
        b.btnEffect.alpha = if (effects.size > 1) 1f else 0.5f
        b.saveInfo.text = buildString {
            append(if (prefs.photoToWebp) "Photo → WebP" else "Photo → JPEG")
            append("  ·  ")
            append(if (prefs.compressVideo) "Video → HEVC" else "Video → original")
            if (prefs.keepOriginals) append("  ·  + originals")
        }
    }

    private fun showSettings() {
        val labels = arrayOf(
            "Save photos as WebP (q90)",
            "Compress videos (HEVC)",
            "Also keep originals (JPEG / camera MP4)",
            "4K video (off = 1080p)",
            "60 fps video",
            "Video stabilisation",
            "10-bit HDR video (HLG)",
        )
        val checked = booleanArrayOf(
            prefs.photoToWebp, prefs.compressVideo, prefs.keepOriginals,
            prefs.video4k, prefs.fps60, prefs.stabilize, prefs.hdrVideo,
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.camera_settings)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                prefs.photoToWebp = checked[0]; prefs.compressVideo = checked[1]
                prefs.keepOriginals = checked[2]; prefs.video4k = checked[3]
                prefs.fps60 = checked[4]; prefs.stabilize = checked[5]; prefs.hdrVideo = checked[6]
                refreshTopBar()
                if (videoMode) bind()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openLast() {
        val (uri, mime) = CaptureProcessor.lastSaved.value ?: return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { Toast.makeText(this, "No app to open it", Toast.LENGTH_SHORT).show() }
    }

    // ---------------------------------------------------------------- zoom & focus

    private fun observeZoom() {
        val cam = camera ?: return
        cam.cameraInfo.zoomState.removeObservers(this)
        cam.cameraInfo.zoomState.observe(this) { z ->
            b.zoomLabel.text = "%.1fx".format(z.zoomRatio)
            buildZoomChips(z.minZoomRatio, z.maxZoomRatio, z.zoomRatio)
        }
    }

    private var chipsFor: Pair<Float, Float>? = null

    private fun buildZoomChips(min: Float, max: Float, current: Float) {
        if (chipsFor != min to max) {
            chipsFor = min to max
            b.zoomChips.removeAllViews()
            val stops = buildList {
                if (min < 0.95f) add(min)          // ultrawide when exposed as a logical camera
                add(1f)
                if (max >= 2f) add(2f)
                if (max >= 3f) add(3f)             // GT 7 Pro telephoto is 3x
                if (max >= 6f) add(6f)
            }
            for (s in stops) {
                val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = if (s < 1f) "%.1f".format(s) else "${s.toInt()}x"
                    minWidth = dp(48); minimumWidth = dp(48)
                    setTextColor(0xFFFFFFFF.toInt())
                    tag = s
                    setOnClickListener { camera?.cameraControl?.setZoomRatio(s) }
                }
                b.zoomChips.addView(btn)
            }
        }
        for (i in 0 until b.zoomChips.childCount) {
            val v = b.zoomChips.getChildAt(i)
            v.alpha = if (kotlin.math.abs((v.tag as Float) - current) < 0.05f) 1f else 0.6f
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return false
                val z = cam.cameraInfo.zoomState.value ?: return false
                cam.cameraControl.setZoomRatio(
                    (z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio)
                )
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val cam = camera ?: return false
                val point = b.preview.meteringPointFactory.createPoint(e.x, e.y)
                cam.cameraControl.startFocusAndMetering(
                    FocusMeteringAction.Builder(point).setAutoCancelDuration(4, TimeUnit.SECONDS).build()
                )
                showFocusRing(e.x, e.y)
                return true
            }
        })
        b.preview.setOnTouchListener { _, ev ->
            scale.onTouchEvent(ev)
            if (!scale.isInProgress) tap.onTouchEvent(ev)
            true
        }
    }

    private fun showFocusRing(x: Float, y: Float) {
        val r = b.focusRing
        r.x = x - r.width / 2f
        r.y = y - r.height / 2f
        r.alpha = 1f
        r.visibility = View.VISIBLE
        r.animate().alpha(0f).setStartDelay(700).setDuration(300).start()
    }

    private fun flashScreen() {
        b.flashOverlay.alpha = 0.7f
        b.flashOverlay.visibility = View.VISIBLE
        b.flashOverlay.animate().alpha(0f).setDuration(150).withEndAction {
            b.flashOverlay.visibility = View.GONE
        }.start()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
