package com.glassxr.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.os.BatteryManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class NoSoftKeyboardWebView(context: Context) : WebView(context) {
    override fun onCheckIsTextEditor(): Boolean = false
}

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var glSurfaceView: GLSurfaceView
    private lateinit var renderer: StereoRenderer
    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null

    private lateinit var handTracker: HandTracker
    private lateinit var webView: NoSoftKeyboardWebView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val webBitmap = Bitmap.createBitmap(1024, 640, Bitmap.Config.ARGB_8888)
    private val webCanvas = Canvas(webBitmap)
    private var currentZoomPercent = 75

    private val rotationMatrix = FloatArray(16)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var pendingSurfaceTexture: SurfaceTexture? = null
    private var sensorOrientation = 90

    private val webCaptureRunnable = object : Runnable {
        override fun run() {
            if (::webView.isInitialized && ::renderer.isInitialized) {
                try {
                    webView.draw(webCanvas)
                    val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                    val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
                    renderer.batteryPercent = pct.coerceIn(0, 100)
                    renderer.updateWebBitmap(webBitmap)
                } catch (_: Throwable) {}
            }
            mainHandler.postDelayed(this, 100)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestHighRefreshRate()

        handTracker = HandTracker(this) { hands ->
            if (::renderer.isInitialized) {
                renderer.handStatus = handTracker.statusText
                renderer.updateHands(hands)
            }
        }

        val root = FrameLayout(this)

        webView = NoSoftKeyboardWebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.textZoom = currentZoomPercent
            setInitialScale(currentZoomPercent)
            isFocusable = false
            isFocusableInTouchMode = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    url?.let { renderer.onWebUrlChanged(it) }
                }
            }
            loadUrl("https://www.google.com")
        }
        root.addView(webView, FrameLayout.LayoutParams(1024, 640))

        renderer = StereoRenderer(
            context = this,
            onCameraSurfaceReady = { surfaceTexture ->
                pendingSurfaceTexture = surfaceTexture
                runOnUiThread {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED
                    ) {
                        openUltrawideCamera(surfaceTexture)
                    }
                }
            },
            onWebAction = { action, x, y, text ->
                runOnUiThread { handleWebAction(action, x, y, text) }
            }
        )

        glSurfaceView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) = applySurfaceFrameRate(holder.surface)
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) =
                    applySurfaceFrameRate(holder.surface)
                override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
            })
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    renderer.handleScreenTap(event.x / width.coerceAtLeast(1), event.y / height.coerceAtLeast(1))
                }
                true
            }
        }
        root.addView(glSurfaceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        setContentView(root)
        hideSystemUI()

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 100)
        }
    }

    private fun hideSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
    }

    private fun handleWebAction(action: String, u: Float, v: Float, text: String) {
        hideSoftKeyboard()
        when (action) {
            "BACK" -> if (webView.canGoBack()) webView.goBack()
            "VOL_UP" -> (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            "VOL_DOWN" -> (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            "RELOAD" -> webView.reload()
            "ZOOM_IN" -> {
                currentZoomPercent = (currentZoomPercent + 15).coerceAtMost(180)
                webView.settings.textZoom = currentZoomPercent
                webView.setInitialScale(currentZoomPercent)
                renderer.onWebZoomChanged(currentZoomPercent)
            }
            "ZOOM_OUT" -> {
                currentZoomPercent = (currentZoomPercent - 15).coerceAtLeast(45)
                webView.settings.textZoom = currentZoomPercent
                webView.setInitialScale(currentZoomPercent)
                renderer.onWebZoomChanged(currentZoomPercent)
            }
            "SCROLL" -> {
                val dy = (v * 420f).toInt()
                webView.scrollBy(0, dy)
            }
            "LOAD_URL" -> {
                val trimmed = text.trim()
                if (trimmed.isNotEmpty()) {
                    val url = when {
                        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                        trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
                        else -> "https://www.google.com/search?q=${android.net.Uri.encode(trimmed)}"
                    }
                    webView.loadUrl(url)
                }
            }
            "SYNC_TEXT" -> {
                val escaped = text.replace("\\", "\\\\").replace("'", "\\'")
                webView.evaluateJavascript(
                    "(function(){var el=document.activeElement;if(!el||(el.tagName!=='INPUT'&&el.tagName!=='TEXTAREA')){el=document.querySelector('textarea[name=q],input[name=q],input[type=search],input[type=text]');}if(el){el.value='$escaped';el.dispatchEvent(new Event('input',{bubbles:true}));}})();",
                    null
                )
            }
            "CLICK" -> {
                val px = u * webView.width
                val py = v * webView.height
                val now = SystemClock.uptimeMillis()
                webView.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, px, py, 0))
                webView.dispatchTouchEvent(MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP, px, py, 0))
                hideSoftKeyboard()
            }
        }
    }

    private fun applySurfaceFrameRate(surface: Surface) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                surface.setFrameRate(120f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            } catch (_: Exception) {}
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            pendingSurfaceTexture?.let { openUltrawideCamera(it) }
        }
    }

    private fun requestHighRefreshRate() {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay
        display?.let { d ->
            val bestMode = d.supportedModes.maxByOrNull { it.refreshRate }
            if (bestMode != null) {
                val params = window.attributes
                params.preferredDisplayModeId = bestMode.modeId
                window.attributes = params
            }
        }
    }

    private fun hideSystemUI() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
    }

    private fun findWidestBackCamera(): String? {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        var bestId: String? = null
        var smallestFocal = Float.MAX_VALUE
        try {
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    val minFocal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: Float.MAX_VALUE
                    if (minFocal < smallestFocal) {
                        smallestFocal = minFocal
                        bestId = id
                    }
                }
            }
        } catch (_: Exception) {}
        return bestId
    }

    private fun computeMlRotation(): Int {
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_90
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        val deviceDeg = when (rot) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 90
        }
        return (sensorOrientation - deviceDeg + 360) % 360
    }

    @SuppressLint("MissingPermission")
    private fun openUltrawideCamera(surfaceTexture: SurfaceTexture) {
        if (cameraDevice != null) return
        val camId = findWidestBackCamera() ?: return

        startCameraThread()
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val chars = cm.getCameraCharacteristics(camId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

            val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)
            val previewSize = previewSizes
                ?.filter { it.width in 960..1920 && it.height in 540..1080 }
                ?.minByOrNull { kotlin.math.abs(it.width - 1280) }
                ?: Size(1280, 720)

            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            val mlSize = yuvSizes
                ?.filter { it.width >= 320 && it.height >= 240 }
                ?.minByOrNull { it.width * it.height }
                ?: Size(640, 480)

            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val bestFps: Range<Int>? = fpsRanges
                ?.filter { it.upper >= 30 }
                ?.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })

            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val previewSurface = Surface(surfaceTexture)

            imageReader = ImageReader.newInstance(mlSize.width, mlSize.height, ImageFormat.YUV_420_888, 3).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        handTracker.submitYuvFrame(img, computeMlRotation())
                    } finally {
                        img.close()
                    }
                }, cameraHandler)
            }
            val mlSurface = imageReader!!.surface

            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    try {
                        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            addTarget(mlSurface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            if (bestFps != null) {
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestFps)
                            }
                        }
                        camera.createCaptureSession(
                            listOf(previewSurface, mlSurface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    captureSession = session
                                    try {
                                        session.setRepeatingRequest(builder.build(), null, cameraHandler)
                                    } catch (_: Exception) {}
                                }
                                override fun onConfigureFailed(session: CameraCaptureSession) = Unit
                            },
                            cameraHandler
                        )
                    } catch (_: Exception) {}
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, cameraHandler)
        } catch (_: Exception) {}
    }

    private fun startCameraThread() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("CameraBackground").also { it.start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
    }

    private fun closeCamera() {
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        imageReader?.close()
        imageReader = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    override fun onResume() {
        super.onResume()
        glSurfaceView.onResume()
        mainHandler.post(webCaptureRunnable)
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        pendingSurfaceTexture?.let {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                openUltrawideCamera(it)
            }
        }
        hideSystemUI()
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(webCaptureRunnable)
        sensorManager.unregisterListener(this)
        closeCamera()
        glSurfaceView.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::renderer.isInitialized) renderer.release()
        handTracker.close()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR ||
            event.sensor.type == Sensor.TYPE_ROTATION_VECTOR
        ) {
            SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
            val displayRot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.rotation ?: Surface.ROTATION_90
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.rotation
            }
            renderer.updateHeadRotation(rotationMatrix, displayRot)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
