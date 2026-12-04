package org.codeaurora.snapcam

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.MediaCodec
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var transitionOverlay: ImageView
    private lateinit var zoomSlider: SeekBar
    private lateinit var zoomLabel: TextView
    private lateinit var btnLens06: TextView
    private lateinit var btnLens10: TextView
    private lateinit var btnLens20: TextView
    private lateinit var btnRecord: View
    private lateinit var recordTimer: TextView
    private lateinit var lensDebugText: TextView

    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private lateinit var captureRequestBuilder: CaptureRequest.Builder

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val uiHandler = Handler(Looper.getMainLooper())

    private var mainCameraId: String = "0"
    private var ultrawideCameraId: String? = null
    private var activeCameraId: String = "0"

    private var isSwitchingLens = false
    private var currentDisplayZoom = 1.0f
    private var zoomAnimator: ValueAnimator? = null
    private lateinit var scaleGestureDetector: ScaleGestureDetector

    // Video recording components (Persistent surface memungkinkan ganti lensa saat merekam)
    private var isRecording = false
    private var mediaRecorder: MediaRecorder? = null
    private var persistentVideoSurface: Surface? = null
    private var recordStartTimeMs: Long = 0L

    // Faktor crop ultrawide agar sudut pandang (FoV) menyamai lensa utama 1.0x
    private val uwToMainBridgeFactor = 1.66f

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (isRecording) {
                val elapsedSec = (System.currentTimeMillis() - recordStartTimeMs) / 1000
                val min = elapsedSec / 60
                val sec = elapsedSec % 60
                recordTimer.text = String.format(Locale.US, "%02d:%02d", min, sec)
                uiHandler.postDelayed(this, 500)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        textureView = findViewById(R.id.textureView)
        transitionOverlay = findViewById(R.id.transitionOverlay)
        zoomSlider = findViewById(R.id.zoomSlider)
        zoomLabel = findViewById(R.id.zoomLabel)
        btnLens06 = findViewById(R.id.btnLens06)
        btnLens10 = findViewById(R.id.btnLens10)
        btnLens20 = findViewById(R.id.btnLens20)
        btnRecord = findViewById(R.id.btnRecord)
        recordTimer = findViewById(R.id.recordTimer)
        lensDebugText = findViewById(R.id.lensDebugText)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        detectBackLenses()
        setupControls()

        if (!hasRequiredPermissions()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                101
            )
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        val cam = ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val mic = ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return cam && mic
    }

    private fun detectBackLenses() {
        // Gabungkan cameraIdList standar + probing ID tersembunyi khusus Xiaomi/Poco (ID 2, 3, 20, 21)
        val candidateIds = LinkedHashSet<String>()
        candidateIds.addAll(cameraManager.cameraIdList)
        listOf("0", "1", "2", "3", "4", "20", "21").forEach { candidateIds.add(it) }

        val backLenses = mutableListOf<Pair<String, Float>>()

        for (id in candidateIds) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    val focal = focals?.firstOrNull() ?: continue
                    if (backLenses.none { kotlin.math.abs(it.second - focal) < 0.15f }) {
                        backLenses.add(id to focal)
                    }
                }
            } catch (_: Exception) {
                // ID tidak tersedia pada perangkat ini
            }
        }

        // Urutkan berdasarkan focal length: terkecil = Ultrawide (0.6x), menengah = Main (1x)
        backLenses.sortBy { it.second }

        if (backLenses.size >= 2) {
            ultrawideCameraId = backLenses[0].first
            mainCameraId = backLenses[1].first
            lensDebugText.text = "UW:${ultrawideCameraId} | Main:${mainCameraId}"
        } else if (backLenses.size == 1) {
            mainCameraId = backLenses[0].first
            ultrawideCameraId = null
            lensDebugText.text = "Single:${mainCameraId}"
        } else {
            mainCameraId = "0"
            lensDebugText.text = "ID 0"
        }

        activeCameraId = mainCameraId
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        // 1. Pinch-to-Zoom pada layar viewfinder
        scaleGestureDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomAnimator?.cancel()
                val minZ = if (ultrawideCameraId != null) 0.60f else 1.00f
                val nextZoom = (currentDisplayZoom * detector.scaleFactor).coerceIn(minZ, 4.00f)
                setZoomDirectly(nextZoom)
                return true
            }
        })

        textureView.setOnTouchListener { _, event ->
            scaleGestureDetector.onTouchEvent(event)
            true
        }

        // 2. Slider Zoom (0..1000)
        // 0..339 -> 0.60x..0.99x | 340..1000 -> 1.00x..4.00x
        zoomSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val targetZoom = if (progress < 340) {
                    0.60f + (progress / 340f) * 0.40f
                } else {
                    1.00f + ((progress - 340) / 660f) * 3.00f
                }
                currentDisplayZoom = targetZoom
                zoomLabel.text = String.format(Locale.US, "%.2fx", targetZoom)
                updateLensButtonsHighlight(targetZoom)
                handleSeamlessZoom(targetZoom)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                zoomAnimator?.cancel()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // 3. Tombol Pintasan Lensa dengan Animasi Halus
        btnLens06.setOnClickListener {
            if (ultrawideCameraId == null) {
                Toast.makeText(this, "Lensa 0.6x tidak terdeteksi oleh sistem", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            animateZoomTo(0.60f)
        }

        btnLens10.setOnClickListener {
            animateZoomTo(1.00f)
        }

        btnLens20.setOnClickListener {
            animateZoomTo(2.00f)
        }

        // 4. Tombol Rekam Video
        btnRecord.setOnClickListener {
            if (!hasRequiredPermissions()) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                    101
                )
                return@setOnClickListener
            }
            if (isRecording) {
                stopVideoRecording()
            } else {
                startVideoRecording()
            }
        }
    }

    private fun setZoomDirectly(targetZoom: Float) {
        val progress = if (targetZoom < 1.0f) {
            (((targetZoom - 0.60f) / 0.40f) * 340f).toInt().coerceIn(0, 339)
        } else {
            (340f + ((targetZoom - 1.00f) / 3.00f) * 660f).toInt().coerceIn(340, 1000)
        }
        zoomSlider.progress = progress
    }

    private fun animateZoomTo(targetZoom: Float) {
        zoomAnimator?.cancel()
        val startZoom = currentDisplayZoom
        zoomAnimator = ValueAnimator.ofFloat(startZoom, targetZoom).apply {
            duration = 320L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                setZoomDirectly(anim.animatedValue as Float)
            }
            start()
        }
    }

    private fun updateLensButtonsHighlight(zoom: Float) {
        val activeBg = R.drawable.bg_lens_pill_active
        val idleBg = R.drawable.bg_lens_pill

        btnLens06.setBackgroundResource(if (zoom < 0.98f) activeBg else idleBg)
        btnLens06.setTextColor(if (zoom < 0.98f) 0xFFFFD700.toInt() else 0xFFFFFFFF.toInt())

        btnLens10.setBackgroundResource(if (zoom in 0.98f..1.85f) activeBg else idleBg)
        btnLens10.setTextColor(if (zoom in 0.98f..1.85f) 0xFFFFD700.toInt() else 0xFFFFFFFF.toInt())

        btnLens20.setBackgroundResource(if (zoom > 1.85f) activeBg else idleBg)
        btnLens20.setTextColor(if (zoom > 1.85f) 0xFFFFD700.toInt() else 0xFFFFFFFF.toInt())
    }

    private fun handleSeamlessZoom(targetZoom: Float) {
        if (isSwitchingLens) return

        val uwId = ultrawideCameraId
        if (uwId != null && targetZoom < 1.0f) {
            // Rentang 0.60x - 0.99x memakai sensor Ultrawide + digital crop bertahap hingga 1.66x
            val sensorZoom = 1.0f + ((targetZoom - 0.60f) / 0.40f) * (uwToMainBridgeFactor - 1.0f)
            if (activeCameraId != uwId) {
                switchCameraWithCrossfade(uwId, sensorZoom)
            } else {
                applyDigitalCrop(sensorZoom)
            }
        } else {
            // Rentang 1.00x - 4.00x memakai sensor Utama
            val sensorZoom = targetZoom.coerceAtLeast(1.0f)
            if (activeCameraId != mainCameraId) {
                switchCameraWithCrossfade(mainCameraId, sensorZoom)
            } else {
                applyDigitalCrop(sensorZoom)
            }
        }
    }

    private fun switchCameraWithCrossfade(newCameraId: String, initialSensorZoom: Float) {
        isSwitchingLens = true

        val snapshot = textureView.bitmap
        if (snapshot != null) {
            transitionOverlay.setImageBitmap(snapshot)
            transitionOverlay.alpha = 1.0f
            transitionOverlay.visibility = View.VISIBLE
        }

        closeCameraOnly()
        activeCameraId = newCameraId
        openCamera(initialSensorZoom)
    }

    private fun applyDigitalCrop(zoomRatio: Float) {
        val session = captureSession ?: return
        try {
            val chars = cameraManager.getCameraCharacteristics(activeCameraId)
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
            val clampedZoom = zoomRatio.coerceIn(1.0f, maxZoom)

            val centerX = activeArray.width() / 2
            val centerY = activeArray.height() / 2
            val deltaX = (0.5f * activeArray.width() / clampedZoom).toInt()
            val deltaY = (0.5f * activeArray.height() / clampedZoom).toInt()

            val cropRect = Rect(
                centerX - deltaX,
                centerY - deltaY,
                centerX + deltaX,
                centerY + deltaY
            )

            captureRequestBuilder.set(CaptureRequest.SCALER_CROP_REGION, cropRect)
            session.setRepeatingRequest(captureRequestBuilder.build(), null, backgroundHandler)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth == 0 || viewHeight == 0) return
        val previewWidth = 1920f
        val previewHeight = 1080f

        val scaleX = viewWidth.toFloat() / previewHeight
        val scaleY = viewHeight.toFloat() / previewWidth
        val maxScale = maxOf(scaleX, scaleY)

        val matrix = Matrix()
        matrix.setScale(
            maxScale / scaleX,
            maxScale / scaleY,
            viewWidth / 2f,
            viewHeight / 2f
        )
        textureView.setTransform(matrix)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(initialZoom: Float = 1.0f) {
        if (!hasRequiredPermissions()) {
            isSwitchingLens = false
            return
        }
        try {
            cameraManager.openCamera(activeCameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createCameraSession(initialZoom)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                    isSwitchingLens = false
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    isSwitchingLens = false
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            isSwitchingLens = false
            uiHandler.post {
                Toast.makeText(this, "Gagal buka kamera: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun createCameraSession(initialZoom: Float) {
        val camera = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(1920, 1080)
        uiHandler.post { configureTransform(textureView.width, textureView.height) }

        val previewSurface = Surface(texture)
        val targets = mutableListOf(previewSurface)
        val recSurface = persistentVideoSurface
        if (isRecording && recSurface != null && recSurface.isValid) {
            targets.add(recSurface)
        }

        captureRequestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        for (surface in targets) {
            captureRequestBuilder.addTarget(surface)
        }

        // Aktifkan EIS bawaan Camera2 & Continuous Autofocus
        captureRequestBuilder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
        )
        captureRequestBuilder.set(
            CaptureRequest.CONTROL_AF_MODE,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        )

        @Suppress("DEPRECATION")
        camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                applyDigitalCrop(initialZoom)

                uiHandler.post {
                    if (transitionOverlay.visibility == View.VISIBLE) {
                        transitionOverlay.animate()
                            .alpha(0f)
                            .setDuration(180L)
                            .withEndAction {
                                transitionOverlay.visibility = View.GONE
                                isSwitchingLens = false
                            }
                            .start()
                    } else {
                        isSwitchingLens = false
                    }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                isSwitchingLens = false
            }
        }, backgroundHandler)
    }

    private fun startVideoRecording() {
        try {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "VID_FLUXCAM_$timestamp.mp4"

            val pSurface = MediaCodec.createPersistentInputSurface()
            persistentVideoSurface = pSurface

            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setVideoEncodingBitRate(16_000_000)
                setVideoFrameRate(30)
                setVideoSize(1920, 1080)
                setAudioEncodingBitRate(128_000)
                setAudioSamplingRate(44100)
                setOrientationHint(90)
                setInputSurface(pSurface)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/FluxCam")
                    }
                    val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    val pfd = uri?.let { contentResolver.openFileDescriptor(it, "w") }
                    if (pfd != null) {
                        setOutputFile(pfd.fileDescriptor)
                    }
                } else {
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "FluxCam")
                    if (!dir.exists()) dir.mkdirs()
                    setOutputFile(File(dir, fileName).absolutePath)
                }

                prepare()
                start()
            }

            mediaRecorder = recorder
            isRecording = true
            recordStartTimeMs = System.currentTimeMillis()

            val currentSensorZoom = if (activeCameraId == ultrawideCameraId) {
                1.0f + ((currentDisplayZoom - 0.60f) / 0.40f) * (uwToMainBridgeFactor - 1.0f)
            } else {
                currentDisplayZoom.coerceAtLeast(1.0f)
            }
            captureSession?.close()
            captureSession = null
            createCameraSession(currentSensorZoom)

            btnRecord.setBackgroundResource(R.drawable.bg_record_active)
            recordTimer.visibility = View.VISIBLE
            uiHandler.post(timerRunnable)

        } catch (e: Exception) {
            isRecording = false
            Toast.makeText(this, "Gagal mulai rekam: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopVideoRecording() {
        isRecording = false
        uiHandler.removeCallbacks(timerRunnable)
        recordTimer.visibility = View.GONE
        btnRecord.setBackgroundResource(R.drawable.bg_record_idle)

        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        } finally {
            mediaRecorder?.release()
            mediaRecorder = null
        }

        persistentVideoSurface?.release()
        persistentVideoSurface = null

        val currentSensorZoom = if (activeCameraId == ultrawideCameraId) {
            1.0f + ((currentDisplayZoom - 0.60f) / 0.40f) * (uwToMainBridgeFactor - 1.0f)
        } else {
            currentDisplayZoom.coerceAtLeast(1.0f)
        }
        captureSession?.close()
        captureSession = null
        createCameraSession(currentSensorZoom)

        Toast.makeText(this, "Video tersimpan di Movies/FluxCam", Toast.LENGTH_SHORT).show()
    }

    private fun closeCameraOnly() {
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
    }

    override fun onResume() {
        super.onResume()
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)

        if (textureView.isAvailable) {
            configureTransform(textureView.width, textureView.height)
            openCamera(1.0f)
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    configureTransform(width, height)
                    openCamera(1.0f)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    configureTransform(width, height)
                }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    override fun onPause() {
        if (isRecording) {
            stopVideoRecording()
        }
        closeCameraOnly()
        backgroundThread?.quitSafely()
        backgroundThread?.join()
        backgroundThread = null
        backgroundHandler = null
        super.onPause()
    }
}
