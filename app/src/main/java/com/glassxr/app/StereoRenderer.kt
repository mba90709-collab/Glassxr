package com.glassxr.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

class StereoRenderer(
    private val context: Context,
    private val onCameraSurfaceReady: (SurfaceTexture) -> Unit,
    private val onWebAction: (String, Float, Float, String) -> Unit
) : GLSurfaceView.Renderer {

    @Volatile
    var handStatus: String = "No Hand"
    @Volatile
    var batteryPercent: Int = 100

    // visionOS System State
    private var activeEnv = VisionEnvironment.PASSTHROUGH
    private var immersionLevel = 0.0f // 0.0 = 100% Passthrough, 1.0 = 100% Environment
    private var showHandHalo = true
    private var lookToScrollEnabled = false
    private var glassOpacity = 0.84f

    private val rawHeadMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    @Volatile
    private var displayRotation = Surface.ROTATION_90
    private var yawOffsetDeg = 0f
    private var pendingRecenter = false
    private var currentHeadYawDeg = 0f

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val viewProjMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private var currentHeadView = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    private var surfaceWidth = 1
    private var surfaceHeight = 1
    private var lastFrameTime = System.nanoTime()
    private var clockRefreshAccum = 0f

    // Cardboard Offscreen Stereo FBO + Barrel Distortion
    private val fboSize = 1024
    private var eyeFboId = 0
    private var eyeColorTexId = 0
    private var eyeDepthRbId = 0
    private var distortProgram = 0
    private lateinit var distortQuadBuffer: FloatBuffer
    private var lensSpacingMm = 63f
    private var screenWidthMm = 152f

    private var cameraTextureId = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraProgram = 0
    private var cameraQuadBuffer: FloatBuffer? = null
    private val frameAvailable = AtomicBoolean(false)

    private var quadProgram = 0
    private var overlayProgram = 0
    private lateinit var unitQuadBuffer: FloatBuffer
    private lateinit var boneOverlayBuffer: FloatBuffer
    private lateinit var ringOverlayBuffer: FloatBuffer
    private lateinit var dotOverlayBuffer: FloatBuffer

    private val environments3D = Environments3D()
    private val model3D = Model3DRenderer()
    private val ambientAudio = AmbientAudioEngine()

    private val calcLogic = CalculatorLogic()
    private val browserOverlay = BrowserOverlayRenderer()
    private val galleryOverlay = Gallery3DOverlayRenderer(model3D)
    private val clockLogic = ClockLogic()
    private val musicLogic = MusicLogic(ambientAudio)
    private var keyboardTarget: AppType = AppType.BROWSER
    private var typedBuffer = ""
    private val notesLogic = NotesLogic {
        keyboardTarget = AppType.NOTES
        keyboardLogic.targetLabel = "Notes"
        keyboardLogic.previewText = ""
        openWindowInFront(AppType.KEYBOARD, pitch = -16f)
    }
    private val keyboardLogic = KeyboardLogic { key -> handleVirtualKey(key) }
    private val settingsOverlay = SettingsOverlayRenderer(
        getState = {
            mapOf(
                "ipd" to "${lensSpacingMm.toInt()} mm",
                "immersion" to "${(immersionLevel * 100).toInt()}%",
                "opacity" to "${(glassOpacity * 100).toInt()}%",
                "halo" to if (showHandHalo) "ON" else "OFF",
                "scroll" to if (lookToScrollEnabled) "ON" else "OFF"
            )
        },
        onSettingAction = { act -> handleSettingAction(act) }
    )

    private val windows = listOf(
        XRWindow(AppType.BROWSER, "Safari", -20f, 4f, 2.05f, 1.48f, 1.06f).apply { isVisible = true },
        XRWindow(AppType.NOTES, "Notes", 24f, 4f, 2.05f, 1.24f, 0.96f).apply { isVisible = false },
        XRWindow(AppType.CALCULATOR, "Calculator", 22f, 4f, 2.05f, 0.84f, 1.04f).apply { isVisible = false },
        XRWindow(AppType.CLOCK, "Clock", 0f, 12f, 2.05f, 1.18f, 0.78f).apply { isVisible = false },
        XRWindow(AppType.MUSIC, "Music", -24f, -6f, 2.0f, 1.18f, 0.78f).apply { isVisible = false },
        XRWindow(AppType.GALLERY_3D, "Spatial 3D", 0f, -10f, 2.05f, 1.04f, 0.72f).apply { isVisible = false },
        XRWindow(AppType.KEYBOARD, "Keyboard", 0f, -16f, 1.82f, 1.44f, 0.78f).apply { isVisible = false },
        XRWindow(AppType.SETTINGS, "Settings", 0f, 4f, 1.95f, 1.22f, 0.96f).apply { isVisible = false }
    )

    // --- Authentic Apple visionOS Home View (3-Tab Left Bar + Floating Circular Icons) ---
    private var homeViewVisible = true
    private var homeTab = 0 // 0 = Apps, 1 = Environments, 2 = Quick Controls
    private var homeYaw = 0f
    private var homePitch = -2f
    private var homeDist = 1.88f
    private var hoveredHomeTarget = "NONE"
    private val homeModelMatrix = FloatArray(16)
    private val homeInvMatrix = FloatArray(16)
    private val homeBitmap = Bitmap.createBitmap(1040, 560, Bitmap.Config.ARGB_8888)
    private val homeCanvas = Canvas(homeBitmap)
    private var homeTexId = 0
    private var homeDirty = true

    // --- Authentic Apple visionOS Control Center (Top Chevron -> Floating Panel) ---
    private var controlCenterVisible = false
    private var ccYaw = 0f
    private var ccPitch = 14f
    private var ccDist = 1.75f
    private var hoveredCcTarget = "NONE"
    private val ccModelMatrix = FloatArray(16)
    private val ccInvMatrix = FloatArray(16)
    private val ccBitmap = Bitmap.createBitmap(780, 380, Bitmap.Config.ARGB_8888)
    private val ccCanvas = Canvas(ccBitmap)
    private var ccTexId = 0
    private var ccDirty = true

    // Top Status Chevron Pill (always gently accessible when looking up)
    private var statusTexId = 0
    private val statusBitmap = Bitmap.createBitmap(480, 62, Bitmap.Config.ARGB_8888)
    private val statusCanvas = Canvas(statusBitmap)
    private var lastStatusText = ""
    private var hoveredStatusPill = false
    private val statusModelMatrix = FloatArray(16)
    private val statusInvMatrix = FloatArray(16)

    // Thread-safe WebView transfer buffer
    private val webLock = Any()
    private val webTransferBitmap: Bitmap = Bitmap.createBitmap(1024, 640, Bitmap.Config.ARGB_8888)
    private val webTransferCanvas: Canvas = Canvas(webTransferBitmap)
    private val webDirty = AtomicBoolean(false)

    // Interaction state
    @Volatile
    private var latestHands: List<TrackedHand> = emptyList()
    private var draggingWindow: XRWindow? = null
    private var dragMode = "NONE" // DRAG, RESIZE_R, RESIZE_L, WEB_SCROLL, TWO_HAND_ZOOM
    private var dragYawOffset = 0f
    private var dragPitchOffset = 0f
    private var dragStartHandScale = 0.16f
    private var dragStartDist = 2.0f
    private var resizeStartW = 1.4f
    private var resizeStartH = 1.0f
    private var resizeStartYaw = 0f
    private var resizeStartPitch = 0f
    private var twoHandStartSpan = 0.4f
    private var webScrollLastPitch = 0f
    private var webScrollMoved = false
    private var webClickU = 0f
    private var webClickV = 0f
    private var wasPinching = false

    private val shortTimeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val handConnections = listOf(
        0 to 1, 1 to 2, 2 to 3, 3 to 4,
        0 to 5, 5 to 6, 6 to 7, 7 to 8,
        5 to 9, 9 to 10, 10 to 11, 11 to 12,
        9 to 13, 13 to 14, 14 to 15, 15 to 16,
        13 to 17, 17 to 18, 18 to 19, 19 to 20,
        0 to 17
    )

    fun release() {
        ambientAudio.stop()
    }

    fun updateHeadRotation(matrix: FloatArray, rotation: Int) {
        synchronized(rawHeadMatrix) {
            System.arraycopy(matrix, 0, rawHeadMatrix, 0, 16)
            displayRotation = rotation
        }
    }

    fun updateHands(hands: List<TrackedHand>) {
        latestHands = hands
        for (h in hands) {
            if (h.isFistEdge) {
                homeViewVisible = !homeViewVisible
                if (homeViewVisible) {
                    homeYaw = currentHeadYawDeg
                    homePitch = -2f
                    controlCenterVisible = false
                }
                homeDirty = true
            }
        }
    }

    fun updateWebBitmap(bmp: Bitmap) {
        synchronized(webLock) {
            if (!bmp.isRecycled) {
                webTransferCanvas.drawBitmap(bmp, 0f, 0f, null)
            }
        }
        webDirty.set(true)
    }

    fun onWebUrlChanged(url: String) {
        browserOverlay.currentUrl = url
        webDirty.set(true)
    }

    fun onWebZoomChanged(zoom: Int) {
        browserOverlay.zoomPercent = zoom
        webDirty.set(true)
    }

    fun handleScreenTap(normX: Float, normY: Float) {
        if (normY > 0.78f) {
            homeViewVisible = !homeViewVisible
            if (homeViewVisible) homeYaw = currentHeadYawDeg
            homeDirty = true
        } else if (normY < 0.22f) {
            controlCenterVisible = !controlCenterVisible
            if (controlCenterVisible) ccYaw = currentHeadYawDeg
            ccDirty = true
        } else {
            pendingRecenter = true
        }
    }

    private fun openWindowInFront(type: AppType, pitch: Float = 4f) {
        val w = windows.firstOrNull { it.id == type } ?: return
        w.isVisible = true
        w.isMinimized = false
        w.yawDeg = currentHeadYawDeg
        w.pitchDeg = pitch
        rerenderWindow(w)
    }

    private fun handleVirtualKey(key: String) {
        if (keyboardTarget == AppType.NOTES) {
            notesLogic.appendKey(key)
            val nw = windows.first { it.id == AppType.NOTES }
            notesLogic.render(nw)
            keyboardLogic.previewText = notesLogic.notes.getOrElse(notesLogic.selectedIdx) { "" }
            keyboardLogic.render(windows.first { it.id == AppType.KEYBOARD })
            return
        }
        when (key) {
            "Search" -> onWebAction("LOAD_URL", 0f, 0f, typedBuffer)
            "CLR" -> { typedBuffer = ""; onWebAction("SYNC_TEXT", 0f, 0f, "") }
            "⌫" -> { if (typedBuffer.isNotEmpty()) typedBuffer = typedBuffer.dropLast(1); onWebAction("SYNC_TEXT", 0f, 0f, typedBuffer) }
            "SPACE" -> { typedBuffer += " "; onWebAction("SYNC_TEXT", 0f, 0f, typedBuffer) }
            else -> { typedBuffer += key; onWebAction("SYNC_TEXT", 0f, 0f, typedBuffer) }
        }
        keyboardLogic.previewText = typedBuffer
        keyboardLogic.render(windows.first { it.id == AppType.KEYBOARD })
    }

    private fun handleSettingAction(act: String) {
        when (act) {
            "IPD-" -> lensSpacingMm = (lensSpacingMm - 2f).coerceAtLeast(55f)
            "IPD+" -> lensSpacingMm = (lensSpacingMm + 2f).coerceAtMost(71f)
            "IMM-" -> immersionLevel = (immersionLevel - 0.2f).coerceAtLeast(0f)
            "IMM+" -> {
                if (activeEnv == VisionEnvironment.PASSTHROUGH) activeEnv = VisionEnvironment.MOUNT_HOOD
                immersionLevel = (immersionLevel + 0.2f).coerceAtMost(1f)
            }
            "OP-" -> {
                glassOpacity = (glassOpacity - 0.1f).coerceAtLeast(0.45f)
                for (w in windows) { w.glassOpacity = glassOpacity; rerenderWindow(w) }
            }
            "OP+" -> {
                glassOpacity = (glassOpacity + 0.1f).coerceAtMost(0.98f)
                for (w in windows) { w.glassOpacity = glassOpacity; rerenderWindow(w) }
            }
            "HALO" -> showHandHalo = !showHandHalo
            "SCROLL" -> lookToScrollEnabled = !lookToScrollEnabled
            "RECENTER" -> pendingRecenter = true
            "CLOSE_ALL" -> {
                for (w in windows) w.isVisible = false
                homeViewVisible = true
                homeYaw = currentHeadYawDeg
                homeDirty = true
            }
        }
        ccDirty = true
        homeDirty = true
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        val dm = context.resources.displayMetrics
        val longPx = maxOf(dm.widthPixels, dm.heightPixels).toFloat()
        val xdpi = if (dm.xdpi > 100f) dm.xdpi else 390f
        screenWidthMm = (longPx / xdpi) * 25.4f

        unitQuadBuffer = toFloatBuffer(floatArrayOf(
            -0.5f,  0.5f, 0f, 0f, 0f,
            -0.5f, -0.5f, 0f, 0f, 1f,
             0.5f,  0.5f, 0f, 1f, 0f,
             0.5f, -0.5f, 0f, 1f, 1f
        ))
        distortQuadBuffer = toFloatBuffer(floatArrayOf(
            -1f,  1f, 0f, 1f,
            -1f, -1f, 0f, 0f,
             1f,  1f, 1f, 1f,
             1f, -1f, 1f, 0f
        ))
        boneOverlayBuffer = allocFloatBuffer(handConnections.size * 4)
        ringOverlayBuffer = allocFloatBuffer(28 * 2)
        dotOverlayBuffer = allocFloatBuffer(2)

        initEyeFbo()
        initDistortionProgram()
        initCameraPassthrough()
        environments3D.init()
        initQuadProgram()
        initOverlayProgram()
        model3D.init()

        for (w in windows) w.textureId = createTexture()
        homeTexId = createTexture()
        ccTexId = createTexture()
        statusTexId = createTexture()

        rerenderAllWindows()
        renderHomeViewBitmap()
        renderControlCenterBitmap()
        renderStatusPill()
    }

    private fun rerenderWindow(w: XRWindow) {
        when (w.id) {
            AppType.CALCULATOR -> calcLogic.render(w)
            AppType.NOTES -> notesLogic.render(w)
            AppType.CLOCK -> clockLogic.render(w)
            AppType.MUSIC -> musicLogic.render(w)
            AppType.KEYBOARD -> keyboardLogic.render(w)
            AppType.BROWSER -> synchronized(webLock) { browserOverlay.render(w, webTransferBitmap) }
            AppType.GALLERY_3D -> galleryOverlay.render(w)
            AppType.SETTINGS -> settingsOverlay.render(w)
        }
    }

    private fun rerenderAllWindows() {
        for (w in windows) rerenderWindow(w)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        Matrix.perspectiveM(projMatrix, 0, 82f, 1.0f, 0.05f, 100f)
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = System.nanoTime()
        val dt = ((now - lastFrameTime) / 1_000_000_000f).coerceIn(0f, 0.05f)
        lastFrameTime = now

        if (frameAvailable.getAndSet(false)) {
            try { cameraSurfaceTexture?.updateTexImage() } catch (_: Exception) {}
        }

        currentHeadView = computeHeadViewMatrix()
        for (w in windows) w.updateTransform()
        updatePanelTransform(homeModelMatrix, homeInvMatrix, homeYaw, homePitch, homeDist)
        updatePanelTransform(ccModelMatrix, ccInvMatrix, ccYaw, ccPitch, ccDist)
        updatePanelTransform(statusModelMatrix, statusInvMatrix, currentHeadYawDeg, 26f, 1.85f)

        model3D.step(dt)
        clockLogic.step(dt)
        musicLogic.step(dt)
        clockRefreshAccum += dt
        if (clockRefreshAccum >= 0.16f) {
            clockRefreshAccum = 0f
            val cw = windows.first { it.id == AppType.CLOCK }
            if (cw.isVisible && !cw.isMinimized) clockLogic.render(cw)
            val mw = windows.first { it.id == AppType.MUSIC }
            if (mw.isVisible && !mw.isMinimized && ambientAudio.isPlaying) musicLogic.render(mw)
        }

        processGazeAndPinch(currentHeadView)

        if (homeDirty) { renderHomeViewBitmap(); homeDirty = false }
        if (ccDirty) { renderControlCenterBitmap(); ccDirty = false }

        val timeStr = shortTimeFmt.format(Date())
        val fullStatus = "⌄  $timeStr · ${batteryPercent}% · $handStatus"
        if (fullStatus != lastStatusText) {
            renderStatusPill(fullStatus)
            lastStatusText = fullStatus
        }

        if (webDirty.getAndSet(false)) {
            val browserWin = windows.firstOrNull { it.id == AppType.BROWSER }
            if (browserWin != null && browserWin.isVisible && !browserWin.isMinimized) {
                synchronized(webLock) { browserOverlay.render(browserWin, webTransferBitmap) }
            }
        }

        for (w in windows) {
            if (w.needsUpload) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, w.textureId)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, w.bitmap, 0)
                w.needsUpload = false
            }
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val ipdHalf = (lensSpacingMm / 1000f) * 0.5f
        val pxPerMm = surfaceWidth.toFloat() / screenWidthMm.coerceAtLeast(100f)
        val halfLensPx = (lensSpacingMm * 0.5f) * pxPerMm
        val centerScreenX = surfaceWidth * 0.5f
        val eyeBox = minOf(surfaceHeight.toFloat(), halfLensPx * 2.0f).toInt()
        val boxY = (surfaceHeight - eyeBox) / 2

        for (eye in 0..1) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, eyeFboId)
            GLES30.glViewport(0, 0, fboSize, fboSize)
            GLES30.glClearColor(0.01f, 0.02f, 0.04f, 1.0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

            // 1. Live Ultrawide Camera Passthrough (underneath everything)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            if (immersionLevel < 0.99f || activeEnv == VisionEnvironment.PASSTHROUGH) {
                drawCameraBackground()
            }
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)

            val eyeOffset = if (eye == 0) ipdHalf else -ipdHalf
            val eyeTrans = FloatArray(16)
            Matrix.setIdentityM(eyeTrans, 0)
            Matrix.translateM(eyeTrans, 0, eyeOffset, 0f, 0f)

            Matrix.multiplyMM(viewMatrix, 0, eyeTrans, 0, currentHeadView, 0)
            Matrix.multiplyMM(viewProjMatrix, 0, projMatrix, 0, viewMatrix, 0)

            // 2. visionOS 360° Environment blended smoothly by Digital Crown Immersion Dial
            environments3D.draw(viewProjMatrix, activeEnv, immersionLevel)

            // 3. Spatial 3D Volume above the 3D Gallery window
            val gal = windows.first { it.id == AppType.GALLERY_3D }
            if (gal.isVisible && !gal.isMinimized) {
                val radYaw = Math.toRadians(gal.yawDeg.toDouble())
                val radPitch = Math.toRadians((gal.pitchDeg + 18f).toDouble())
                val gx = (gal.distance * cos(radPitch) * sin(radYaw)).toFloat()
                val gy = (gal.distance * sin(radPitch)).toFloat()
                val gz = (-gal.distance * cos(radPitch) * cos(radYaw)).toFloat()
                model3D.draw(viewProjMatrix, gx, gy, gz)
            }

            // 4. Open App Windows
            for (w in windows) {
                if (w.isVisible && !w.isMinimized) {
                    drawOrientedQuad(viewProjMatrix, w.modelMatrix, w.textureId, w.width, w.height)
                }
            }

            // 5. visionOS Home View (Floating Circular Launcher + Left Vertical Tab Bar)
            if (homeViewVisible) {
                drawOrientedQuad(viewProjMatrix, homeModelMatrix, homeTexId, 1.56f, 0.84f)
            }

            // 6. visionOS Control Center Floating Panel
            if (controlCenterVisible) {
                drawOrientedQuad(viewProjMatrix, ccModelMatrix, ccTexId, 1.24f, 0.60f)
            }

            // 7. Top Look-Up Status Chevron Pill (always accessible in 3D space above eye-line)
            drawOrientedQuad(viewProjMatrix, statusModelMatrix, statusTexId, 0.72f, 0.095f)

            // 8. Subtle Hand Halo + Center Gaze Reticle
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            drawHandHaloAndGazeReticle()
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)

            // 9. Cardboard Barrel Distortion to Screen
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            val eyeCenterX = if (eye == 0) centerScreenX - halfLensPx else centerScreenX + halfLensPx
            val boxX = (eyeCenterX - eyeBox * 0.5f).toInt()
            GLES30.glViewport(boxX, boxY, eyeBox, eyeBox)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            drawDistortedEye()
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        }
    }

    private fun processGazeAndPinch(headView: FloatArray) {
        val hands = latestHands
        val primary = hands.firstOrNull()
        val secondary = hands.getOrNull(1)
        val isPinching = primary?.isPinching == true
        val bothPinching = (primary?.isPinching == true) && (secondary?.isPinching == true)

        val rayDir = pointerToWorldRay(0f, 0f, headView)
        val rayYaw = Math.toDegrees(atan2(rayDir[0].toDouble(), (-rayDir[2]).toDouble())).toFloat()
        val rayPitch = Math.toDegrees(asin(rayDir[1].coerceIn(-0.85f, 0.85f).toDouble())).toFloat()

        // 1. Check Top Status Chevron Pill hover
        val statusHit = if (dragMode == "NONE") raycastQuad(rayDir, statusInvMatrix, 0.72f, 0.095f) else null
        val newStatusHover = statusHit != null
        if (newStatusHover != hoveredStatusPill) {
            hoveredStatusPill = newStatusHover
            renderStatusPill(lastStatusText.ifEmpty { "⌄ visionOS" })
        }

        // 2. Check Control Center hover
        var newCcHover = "NONE"
        if (controlCenterVisible && !newStatusHover && dragMode == "NONE") {
            val h = raycastQuad(rayDir, ccInvMatrix, 1.24f, 0.60f)
            if (h != null) newCcHover = hitTestControlCenter(h.first, h.second)
        }
        if (newCcHover != hoveredCcTarget) {
            hoveredCcTarget = newCcHover
            ccDirty = true
        }

        // 3. Check Home View hover
        var newHomeHover = "NONE"
        if (homeViewVisible && !newStatusHover && newCcHover == "NONE" && dragMode == "NONE") {
            val h = raycastQuad(rayDir, homeInvMatrix, 1.56f, 0.84f)
            if (h != null) newHomeHover = hitTestHomeView(h.first, h.second)
        }
        if (newHomeHover != hoveredHomeTarget) {
            hoveredHomeTarget = newHomeHover
            homeDirty = true
        }

        // 4. Check Windows hover
        var hitWindow: XRWindow? = null
        var hitU = -1f
        var hitV = -1f
        var hitZone = "NONE"
        if (!newStatusHover && newCcHover == "NONE" && newHomeHover == "NONE" && dragMode == "NONE") {
            for (w in windows.reversed()) {
                if (!w.isVisible || w.isMinimized) continue
                val h = raycastQuad(rayDir, w.invModelMatrix, w.width, w.height)
                if (h != null) {
                    val zone = w.hitTestAction(h.first, h.second)
                    if (zone != "NONE") {
                        hitWindow = w; hitU = h.first; hitV = h.second; hitZone = zone
                        break
                    }
                }
            }
        }

        // visionOS 2 Optional Look-to-Scroll inside Safari
        if (lookToScrollEnabled && dragMode == "NONE" && hitWindow?.id == AppType.BROWSER && hitZone == "CONTENT") {
            val py = hitV * hitWindow.bmpHeight
            if (py in 92f..150f) onWebAction("SCROLL", 0f, -0.06f, "")
            else if (py in (hitWindow.contentBottomPx - 58f)..hitWindow.contentBottomPx) onWebAction("SCROLL", 0f, 0.06f, "")
        }

        for (w in windows) {
            val desiredHover = if (w == hitWindow) hitZone else "NONE"
            val desiredActive = if (w == draggingWindow && (dragMode == "DRAG" || dragMode == "RESIZE_R" || dragMode == "RESIZE_L")) dragMode else "NONE"
            val needRefresh = (w.hoveredZone != desiredHover) ||
                (w.activeZone != desiredActive) ||
                (w == hitWindow && (abs(w.hoverU - hitU) > 0.025f || abs(w.hoverV - hitV) > 0.025f))

            w.hoveredZone = desiredHover
            w.activeZone = desiredActive
            if (w == hitWindow) { w.hoverU = hitU; w.hoverV = hitV }
            if (needRefresh) rerenderWindow(w)
        }

        // 5. Two-Hand Pinch & Spread Zoom (visionOS signature gesture!)
        if (bothPinching && primary != null && secondary != null) {
            val span = hypot((primary.pointerX - secondary.pointerX).toDouble(), (primary.pointerY - secondary.pointerY).toDouble()).toFloat().coerceAtLeast(0.08f)
            if (dragMode != "TWO_HAND_ZOOM" && hitWindow != null) {
                draggingWindow = hitWindow
                dragMode = "TWO_HAND_ZOOM"
                twoHandStartSpan = span
                resizeStartW = hitWindow.width
                resizeStartH = hitWindow.height
            } else if (dragMode == "TWO_HAND_ZOOM" && draggingWindow != null) {
                val scale = (span / twoHandStartSpan).coerceIn(0.45f, 2.5f)
                draggingWindow!!.width = (resizeStartW * scale).coerceIn(0.55f, 4.5f)
                draggingWindow!!.height = (resizeStartH * scale).coerceIn(0.42f, 3.2f)
            }
            wasPinching = true
            return
        }

        if (primary == null) {
            finishPinch()
            return
        }

        if (isPinching) {
            if (!wasPinching) {
                if (newStatusHover) {
                    controlCenterVisible = !controlCenterVisible
                    if (controlCenterVisible) {
                        ccYaw = currentHeadYawDeg
                        ccPitch = 14f
                        homeViewVisible = false
                        homeDirty = true
                    }
                    ccDirty = true
                    wasPinching = true
                    return
                }
                if (controlCenterVisible && newCcHover != "NONE") {
                    handleControlCenterClick(newCcHover)
                    wasPinching = true
                    return
                }
                if (homeViewVisible && newHomeHover != "NONE") {
                    handleHomeViewClick(newHomeHover)
                    wasPinching = true
                    return
                }

                val w = hitWindow
                if (w != null) {
                    when (hitZone) {
                        "CLOSE" -> { w.isVisible = false }
                        "MAX" -> w.toggleMaximize(currentHeadYawDeg)
                        "DRAG" -> {
                            draggingWindow = w; dragMode = "DRAG"
                            dragYawOffset = w.yawDeg - rayYaw
                            dragPitchOffset = w.pitchDeg - rayPitch
                            dragStartHandScale = primary.handScale
                            dragStartDist = w.distance
                            w.activeZone = "DRAG"
                            rerenderWindow(w)
                        }
                        "RESIZE_R", "RESIZE_L" -> {
                            draggingWindow = w; dragMode = hitZone
                            resizeStartW = w.width; resizeStartH = w.height
                            resizeStartYaw = rayYaw; resizeStartPitch = rayPitch
                            w.activeZone = hitZone
                            rerenderWindow(w)
                        }
                        "CONTENT" -> {
                            if (w.id == AppType.BROWSER && (hitV * w.bmpHeight) > 92f && (hitV * w.bmpHeight) < w.contentBottomPx) {
                                draggingWindow = w; dragMode = "WEB_SCROLL"
                                webScrollLastPitch = rayPitch; webScrollMoved = false
                                val px = hitU * w.bmpWidth; val py = hitV * w.bmpHeight
                                webClickU = ((px - 30f) / (w.bmpWidth - 60f)).coerceIn(0f, 1f)
                                webClickV = ((py - 92f) / (w.contentBottomPx - 96f)).coerceIn(0f, 1f)
                            } else {
                                dispatchWindowContentClick(w, hitU, hitV)
                            }
                        }
                    }
                }
            } else {
                if (dragMode == "WEB_SCROLL") {
                    val dp = rayPitch - webScrollLastPitch
                    if (abs(dp) > 1.0f) {
                        webScrollMoved = true
                        onWebAction("SCROLL", 0f, dp * 0.16f, "")
                        webScrollLastPitch = rayPitch
                    }
                } else if (draggingWindow != null) {
                    val w = draggingWindow!!
                    when (dragMode) {
                        "DRAG" -> {
                            w.yawDeg = rayYaw + dragYawOffset
                            w.pitchDeg = (rayPitch + dragPitchOffset).coerceIn(-55f, 55f)
                            val ratio = (dragStartHandScale / primary.handScale.coerceAtLeast(0.045f)).coerceIn(0.45f, 2.5f)
                            w.distance = (dragStartDist * ratio).coerceIn(0.90f, 4.8f)
                        }
                        "RESIZE_R" -> {
                            val dYawRad = Math.toRadians((rayYaw - resizeStartYaw).toDouble()).toFloat()
                            val dPitchRad = Math.toRadians((resizeStartPitch - rayPitch).toDouble()).toFloat()
                            w.width = (resizeStartW + w.distance * dYawRad * 2.4f).coerceIn(0.55f, 4.5f)
                            w.height = (resizeStartH + w.distance * dPitchRad * 2.4f).coerceIn(0.42f, 3.2f)
                        }
                        "RESIZE_L" -> {
                            val dYawRad = Math.toRadians((resizeStartYaw - rayYaw).toDouble()).toFloat()
                            val dPitchRad = Math.toRadians((resizeStartPitch - rayPitch).toDouble()).toFloat()
                            w.width = (resizeStartW + w.distance * dYawRad * 2.4f).coerceIn(0.55f, 4.5f)
                            w.height = (resizeStartH + w.distance * dPitchRad * 2.4f).coerceIn(0.42f, 3.2f)
                        }
                    }
                }
            }
            wasPinching = true
        } else {
            finishPinch()
        }
    }

    private fun finishPinch() {
        if (wasPinching && dragMode == "WEB_SCROLL" && !webScrollMoved) {
            onWebAction("CLICK", webClickU, webClickV, "")
        }
        val prevWin = draggingWindow
        wasPinching = false; draggingWindow = null; dragMode = "NONE"
        if (prevWin != null) {
            prevWin.activeZone = "NONE"
            rerenderWindow(prevWin)
        }
    }

    private fun dispatchWindowContentClick(w: XRWindow, u: Float, v: Float) {
        when (w.id) {
            AppType.CALCULATOR -> calcLogic.onClick(w, u, v)
            AppType.NOTES -> notesLogic.onClick(w, u, v)
            AppType.CLOCK -> clockLogic.onClick(w, u, v)
            AppType.MUSIC -> musicLogic.onClick(w, u, v)
            AppType.KEYBOARD -> keyboardLogic.onClick(w, u, v)
            AppType.GALLERY_3D -> galleryOverlay.onClick(w, u, v)
            AppType.SETTINGS -> settingsOverlay.onClick(w, u, v)
            AppType.BROWSER -> {
                val px = u * w.bmpWidth
                val py = v * w.bmpHeight
                if (py in 30f..80f) {
                    when {
                        px in 32f..78f -> onWebAction("BACK", 0f, 0f, "")
                        px in 84f..130f -> onWebAction("RELOAD", 0f, 0f, "")
                        px in 136f..180f -> onWebAction("LOAD_URL", 0f, 0f, "https://www.google.com")
                        px in 186f..236f -> onWebAction("LOAD_URL", 0f, 0f, "https://m.youtube.com")
                        px in (w.bmpWidth - 318f)..(w.bmpWidth - 270f) -> onWebAction("SCROLL", 0f, -0.8f, "")
                        px in (w.bmpWidth - 264f)..(w.bmpWidth - 216f) -> onWebAction("SCROLL", 0f, 0.8f, "")
                        px in (w.bmpWidth - 210f)..(w.bmpWidth - 156f) -> onWebAction("ZOOM_OUT", 0f, 0f, "")
                        px in (w.bmpWidth - 150f)..(w.bmpWidth - 96f) -> onWebAction("ZOOM_IN", 0f, 0f, "")
                        px >= w.bmpWidth - 90f -> {
                            keyboardTarget = AppType.BROWSER
                            keyboardLogic.targetLabel = "Safari"
                            keyboardLogic.previewText = typedBuffer
                            openWindowInFront(AppType.KEYBOARD, pitch = -16f)
                        }
                    }
                }
            }
        }
    }

    // --- Home View Rendering & Hit-Testing (Authentic visionOS Tab Bar + Circular Grid) ---
    private fun hitTestHomeView(u: Float, v: Float): String {
        val px = u * 1040f
        val py = v * 560f
        // Left vertical glass Tab Bar (x: 20..126)
        if (px in 20f..126f) {
            if (py in 110f..210f) return "TAB_0"
            if (py in 225f..325f) return "TAB_1"
            if (py in 340f..440f) return "TAB_2"
            return "NONE"
        }
        // Top-right Close Home button
        if (px in 945f..1020f && py in 16f..86f) return "HOME_CLOSE"
        // Main 4x2 grid area (x: 165..985, y: 80..500)
        if (px in 165f..985f && py in 80f..500f) {
            val col = ((px - 165f) / 205f).toInt().coerceIn(0, 3)
            val row = ((py - 80f) / 210f).toInt().coerceIn(0, 1)
            return "ITEM_${row * 4 + col}"
        }
        return "NONE"
    }

    private fun handleHomeViewClick(target: String) {
        when {
            target == "HOME_CLOSE" -> homeViewVisible = false
            target == "TAB_0" -> homeTab = 0
            target == "TAB_1" -> homeTab = 1
            target == "TAB_2" -> homeTab = 2
            target.startsWith("ITEM_") -> {
                val idx = target.removePrefix("ITEM_").toIntOrNull() ?: return
                when (homeTab) {
                    0 -> { // Apps Grid
                        val appList = listOf(
                            AppType.BROWSER, AppType.NOTES, AppType.CALCULATOR, AppType.CLOCK,
                            AppType.MUSIC, AppType.GALLERY_3D, AppType.KEYBOARD, AppType.SETTINGS
                        )
                        val app = appList.getOrNull(idx) ?: return
                        openWindowInFront(app, pitch = if (app == AppType.KEYBOARD) -16f else 4f)
                        homeViewVisible = false
                    }
                    1 -> { // Environments Grid
                        val envs = VisionEnvironment.values()
                        val env = envs.getOrNull(idx)
                        if (env != null) {
                            activeEnv = env
                            immersionLevel = if (env == VisionEnvironment.PASSTHROUGH) 0f else 0.85f
                        } else if (idx == 6) {
                            immersionLevel = (immersionLevel - 0.25f).coerceAtLeast(0f)
                        } else if (idx == 7) {
                            if (activeEnv == VisionEnvironment.PASSTHROUGH) activeEnv = VisionEnvironment.MOUNT_HOOD
                            immersionLevel = (immersionLevel + 0.25f).coerceAtMost(1f)
                        }
                    }
                    2 -> { // Quick System Controls
                        when (idx) {
                            0 -> { controlCenterVisible = true; ccYaw = currentHeadYawDeg; homeViewVisible = false; ccDirty = true }
                            1 -> pendingRecenter = true
                            2 -> handleSettingAction("IPD-")
                            3 -> handleSettingAction("IPD+")
                            4 -> handleSettingAction("HALO")
                            5 -> handleSettingAction("SCROLL")
                            6 -> openWindowInFront(AppType.SETTINGS)
                            7 -> handleSettingAction("CLOSE_ALL")
                        }
                    }
                }
            }
        }
        homeDirty = true
        ccDirty = true
    }

    private fun renderHomeViewBitmap() {
        homeBitmap.eraseColor(Color.TRANSPARENT)

        // 1. Left Vertical visionOS Glass Tab Bar (Apps / Environments / Controls)
        val tabRect = RectF(22f, 88f, 124f, 462f)
        val tabBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(22f, 88f, 124f, 462f, Color.argb(215, 52, 56, 66), Color.argb(195, 28, 31, 38), Shader.TileMode.CLAMP)
        }
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f; color = Color.argb(130, 255, 255, 255) }
        homeCanvas.drawRoundRect(tabRect, 51f, 51f, tabBg)
        homeCanvas.drawRoundRect(tabRect, 51f, 51f, rim)

        val tabs = listOf("Apps" to "⊞", "Worlds" to "⛰", "System" to "⚙")
        val circ = Paint(Paint.ANTI_ALIAS_FLAG)
        val iconP = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 36f; textAlign = Paint.Align.CENTER }
        val lblP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 20f; isFakeBoldText = true; textAlign = Paint.Align.CENTER }
        val hovRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4.5f; color = Color.WHITE }

        for (i in tabs.indices) {
            val cy = 160f + i * 115f
            val isSel = (homeTab == i)
            val isHov = (hoveredHomeTarget == "TAB_$i")
            circ.color = when {
                isSel -> Color.argb(245, 255, 255, 255)
                isHov -> Color.argb(165, 255, 255, 255)
                else -> Color.argb(80, 255, 255, 255)
            }
            homeCanvas.drawCircle(73f, cy, if (isHov) 39f else 35f, circ)
            iconP.color = if (isSel || isHov) Color.rgb(25, 28, 34) else Color.WHITE
            homeCanvas.drawText(tabs[i].second, 73f, cy + 12f, iconP)
        }

        // Top-right dismiss circle
        val closeHov = hoveredHomeTarget == "HOME_CLOSE"
        circ.color = if (closeHov) Color.argb(245, 255, 69, 58) else Color.argb(165, 50, 54, 64)
        homeCanvas.drawCircle(982f, 50f, if (closeHov) 28f else 24f, circ)
        iconP.textSize = 28f; iconP.color = Color.WHITE
        homeCanvas.drawText("×", 982f, 59f, iconP)

        // Header title
        val hdrP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 30f; isFakeBoldText = true }
        val headerStr = when (homeTab) {
            0 -> "Apps"
            1 -> "Environments · Immersion ${(immersionLevel * 100).toInt()}%"
            else -> "Quick System Controls"
        }
        homeCanvas.drawText(headerStr, 185f, 56f, hdrP)

        // 2. Floating Circular Icons Grid (4 columns x 2 rows, frameless just like Apple Vision Pro Home View!)
        val items: List<Triple<String, String, Int>> = when (homeTab) {
            0 -> listOf(
                Triple("Safari", "🧭", Color.rgb(10, 132, 255)),
                Triple("Notes", "📝", Color.rgb(255, 204, 0)),
                Triple("Calculator", "🧮", Color.rgb(255, 159, 10)),
                Triple("Clock", "🕒", Color.rgb(44, 46, 54)),
                Triple("Music", "♫", Color.rgb(250, 45, 72)),
                Triple("Spatial 3D", "🧊", Color.rgb(175, 82, 222)),
                Triple("Keyboard", "⌨", Color.rgb(120, 124, 134)),
                Triple("Settings", "⚙", Color.rgb(99, 102, 110))
            )
            1 -> listOf(
                Triple("Real Room", "👁", Color.rgb(72, 76, 86)),
                Triple("Mount Hood", "🏔", Color.rgb(42, 78, 135)),
                Triple("The Moon", "🌙", Color.rgb(88, 92, 104)),
                Triple("Joshua Tree", "🏜", Color.rgb(198, 95, 50)),
                Triple("Bora Bora", "🏝", Color.rgb(36, 156, 205)),
                Triple("Deep Space", "✦", Color.rgb(58, 36, 118)),
                Triple("Less Imm.", "−", Color.rgb(90, 96, 110)),
                Triple("More Imm.", "+", Color.rgb(10, 132, 255))
            )
            else -> listOf(
                Triple("Control Ctr", "🎛", Color.rgb(10, 132, 255)),
                Triple("Recenter", "◎", Color.rgb(48, 209, 88)),
                Triple("IPD -", "👓", Color.rgb(99, 99, 102)),
                Triple("IPD +", "👓", Color.rgb(99, 99, 102)),
                Triple("Halo ${if (showHandHalo) "ON" else "OFF"}", "✋", Color.rgb(94, 92, 230)),
                Triple("LookScroll", "↕", Color.rgb(50, 173, 230)),
                Triple("Settings", "⚙", Color.rgb(142, 142, 147)),
                Triple("Close All", "✕", Color.rgb(255, 69, 58))
            )
        }

        iconP.textSize = 52f
        for (i in items.indices) {
            val row = i / 4
            val col = i % 4
            val cx = 165f + col * 205f + 102f
            val cy = 80f + row * 210f + 86f
            val (name, glyph, colRgb) = items[i]
            val isHov = hoveredHomeTarget == "ITEM_$i"
            val r = if (isHov) 66f else 58f

            // Soft drop shadow behind circular visionOS icon
            circ.color = Color.argb(90, 0, 0, 0)
            homeCanvas.drawCircle(cx, cy + 8f, r, circ)

            // Icon circle + top specular gloss
            circ.color = colRgb
            homeCanvas.drawCircle(cx, cy, r, circ)
            if (isHov) homeCanvas.drawCircle(cx, cy, r + 4f, hovRing)

            iconP.color = Color.WHITE
            homeCanvas.drawText(glyph, cx, cy + 18f, iconP)
            homeCanvas.drawText(name, cx, cy + r + 32f, lblP)
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, homeTexId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, homeBitmap, 0)
    }

    // --- visionOS Control Center Rendering & Hit-Testing ---
    private fun hitTestControlCenter(u: Float, v: Float): String {
        val px = u * 780f
        val py = v * 380f
        if (py in 105f..215f) {
            return when {
                px in 36f..170f -> "CC_HOME"
                px in 182f..316f -> "CC_RECENTER"
                px in 328f..462f -> "CC_ENV"
                px in 474f..608f -> "CC_HALO"
                px in 620f..744f -> "CC_CLOSE"
                else -> "NONE"
            }
        }
        if (py in 235f..345f) {
            return when {
                px in 36f..145f -> "CC_IMM_DOWN"
                px in 155f..264f -> "CC_IMM_UP"
                px in 284f..393f -> "CC_VOL_DOWN"
                px in 403f..512f -> "CC_VOL_UP"
                px in 532f..635f -> "CC_IPD_DOWN"
                px in 645f..744f -> "CC_IPD_UP"
                else -> "NONE"
            }
        }
        return "NONE"
    }

    private fun handleControlCenterClick(target: String) {
        when (target) {
            "CC_HOME" -> { controlCenterVisible = false; homeViewVisible = true; homeYaw = currentHeadYawDeg; homeDirty = true }
            "CC_RECENTER" -> { pendingRecenter = true; controlCenterVisible = false }
            "CC_ENV" -> {
                val envs = VisionEnvironment.values()
                activeEnv = envs[(activeEnv.ordinal + 1) % envs.size]
                immersionLevel = if (activeEnv == VisionEnvironment.PASSTHROUGH) 0f else 0.85f
            }
            "CC_HALO" -> showHandHalo = !showHandHalo
            "CC_CLOSE" -> controlCenterVisible = false
            "CC_IMM_DOWN" -> handleSettingAction("IMM-")
            "CC_IMM_UP" -> handleSettingAction("IMM+")
            "CC_VOL_DOWN" -> onWebAction("VOL_DOWN", 0f, 0f, "")
            "CC_VOL_UP" -> onWebAction("VOL_UP", 0f, 0f, "")
            "CC_IPD_DOWN" -> handleSettingAction("IPD-")
            "CC_IPD_UP" -> handleSettingAction("IPD+")
        }
        ccDirty = true
    }

    private fun renderControlCenterBitmap() {
        ccBitmap.eraseColor(Color.TRANSPARENT)
        val rect = RectF(10f, 10f, 770f, 370f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 10f, 0f, 370f, Color.argb(232, 46, 50, 58), Color.argb(220, 26, 29, 36), Shader.TileMode.CLAMP)
        }
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f; color = Color.argb(145, 255, 255, 255) }
        ccCanvas.drawRoundRect(rect, 44f, 44f, bg)
        ccCanvas.drawRoundRect(rect, 44f, 44f, rim)

        val hdr = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 26f; isFakeBoldText = true }
        ccCanvas.drawText("Control Center · ${shortTimeFmt.format(Date())} · 🔋${batteryPercent}% · ${activeEnv.displayName}", 40f, 66f, hdr)

        val btnP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 86, 92, 106) }
        val hovP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
        val txtP = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 22f; isFakeBoldText = true; textAlign = Paint.Align.CENTER }

        val row1 = listOf(
            Triple("CC_HOME", "Home", RectF(36f, 105f, 170f, 215f)),
            Triple("CC_RECENTER", "Center", RectF(182f, 105f, 316f, 215f)),
            Triple("CC_ENV", "World", RectF(328f, 105f, 462f, 215f)),
            Triple("CC_HALO", "Halo", RectF(474f, 105f, 608f, 215f)),
            Triple("CC_CLOSE", "Done", RectF(620f, 105f, 744f, 215f))
        )
        val row2 = listOf(
            Triple("CC_IMM_DOWN", "Imm -", RectF(36f, 235f, 145f, 345f)),
            Triple("CC_IMM_UP", "Imm +", RectF(155f, 235f, 264f, 345f)),
            Triple("CC_VOL_DOWN", "Vol -", RectF(284f, 235f, 393f, 345f)),
            Triple("CC_VOL_UP", "Vol +", RectF(403f, 235f, 512f, 345f)),
            Triple("CC_IPD_DOWN", "IPD -", RectF(532f, 235f, 635f, 345f)),
            Triple("CC_IPD_UP", "IPD +", RectF(645f, 235f, 744f, 345f))
        )
        for ((id, lbl, r) in row1 + row2) {
            val hov = hoveredCcTarget == id
            ccCanvas.drawRoundRect(r, 24f, 24f, if (hov) hovP else btnP)
            txtP.color = if (hov) Color.rgb(25, 28, 34) else Color.WHITE
            ccCanvas.drawText(lbl, r.centerX(), r.centerY() + 8f, txtP)
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ccTexId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, ccBitmap, 0)
    }

    private fun renderStatusPill(text: String = "⌄ visionOS") {
        statusBitmap.eraseColor(Color.TRANSPARENT)
        val rect = RectF(6f, 6f, 474f, 56f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (hoveredStatusPill) Color.argb(235, 255, 255, 255) else Color.argb(150, 32, 35, 42)
        }
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2f; color = Color.argb(130, 255, 255, 255)
        }
        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (hoveredStatusPill) Color.rgb(25, 28, 34) else Color.argb(240, 245, 248, 255)
            textSize = 22f; isFakeBoldText = true; textAlign = Paint.Align.CENTER
        }
        statusCanvas.drawRoundRect(rect, 26f, 26f, bg)
        statusCanvas.drawRoundRect(rect, 26f, 26f, border)
        statusCanvas.drawText(text, 240f, 39f, txt)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, statusTexId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, statusBitmap, 0)
    }

    private fun drawHandHaloAndGazeReticle() {
        GLES30.glUseProgram(overlayProgram)
        val uCol = GLES30.glGetUniformLocation(overlayProgram, "uColor")
        GLES30.glEnableVertexAttribArray(0)

        val hands = latestHands
        if (showHandHalo) {
            for (hand in hands) {
                boneOverlayBuffer.clear()
                for ((a, b) in handConnections) {
                    boneOverlayBuffer.put(hand.joints[a * 2])
                    boneOverlayBuffer.put(hand.joints[a * 2 + 1])
                    boneOverlayBuffer.put(hand.joints[b * 2])
                    boneOverlayBuffer.put(hand.joints[b * 2 + 1])
                }
                boneOverlayBuffer.position(0)
                GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, boneOverlayBuffer)

                GLES30.glLineWidth(14f)
                if (hand.isPinching) GLES30.glUniform4f(uCol, 0.25f, 0.65f, 1.0f, 0.22f)
                else GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 0.15f)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, handConnections.size * 2)

                GLES30.glLineWidth(3.5f)
                if (hand.isPinching) GLES30.glUniform4f(uCol, 0.45f, 0.80f, 1.0f, 0.55f)
                else GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 0.36f)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, handConnections.size * 2)
            }
        }

        val primary = hands.firstOrNull()
        val pinching = primary?.isPinching == true
        val pinchRatio = primary?.pinchRatio ?: 0f
        val radius = 0.025f - pinchRatio * 0.012f

        ringOverlayBuffer.clear()
        for (k in 0 until 28) {
            val ang = (2.0 * PI * k / 28).toFloat()
            ringOverlayBuffer.put(cos(ang) * radius)
            ringOverlayBuffer.put(sin(ang) * radius)
        }
        ringOverlayBuffer.position(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, ringOverlayBuffer)
        GLES30.glLineWidth(4f)
        when {
            pinching -> GLES30.glUniform4f(uCol, 0.04f, 0.52f, 1.0f, 1.0f)
            primary != null -> GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 0.92f)
            else -> GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 0.55f)
        }
        GLES30.glDrawArrays(GLES30.GL_LINE_LOOP, 0, 28)

        dotOverlayBuffer.clear()
        dotOverlayBuffer.put(0f); dotOverlayBuffer.put(0f)
        dotOverlayBuffer.position(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, dotOverlayBuffer)
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, 1)

        GLES30.glDisableVertexAttribArray(0)
    }

    private fun updatePanelTransform(model: FloatArray, inv: FloatArray, yaw: Float, pitch: Float, dist: Float) {
        Matrix.setIdentityM(model, 0)
        Matrix.rotateM(model, 0, -yaw, 0f, 1f, 0f)
        Matrix.rotateM(model, 0, pitch, 1f, 0f, 0f)
        Matrix.translateM(model, 0, 0f, 0f, -dist)
        Matrix.invertM(inv, 0, model, 0)
    }

    private fun initEyeFbo() {
        val fbos = IntArray(1); GLES30.glGenFramebuffers(1, fbos, 0); eyeFboId = fbos[0]
        val texs = IntArray(1); GLES30.glGenTextures(1, texs, 0); eyeColorTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, eyeColorTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, fboSize, fboSize, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val rbs = IntArray(1); GLES30.glGenRenderbuffers(1, rbs, 0); eyeDepthRbId = rbs[0]
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, eyeDepthRbId)
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT16, fboSize, fboSize)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, eyeFboId)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, eyeColorTexId, 0)
        GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, eyeDepthRbId)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun initDistortionProgram() {
        val vs = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUV;
            out vec2 vUV;
            void main() { vUV = aUV; gl_Position = vec4(aPos, 0.0, 1.0); }
        """.trimIndent()
        val fs = """
            #version 300 es
            precision mediump float;
            uniform sampler2D uEyeTex;
            in vec2 vUV;
            out vec4 fragColor;
            void main() {
                vec2 p = vUV * 2.0 - 1.0;
                float r2 = dot(p, p);
                if (r2 > 1.0) { fragColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
                float k1 = 0.22;
                float k2 = 0.10;
                float scale = 1.0 + k1 * r2 + k2 * r2 * r2;
                vec2 warped = (p * scale * 0.84) * 0.5 + 0.5;
                if (warped.x < 0.0 || warped.x > 1.0 || warped.y < 0.0 || warped.y > 1.0) {
                    fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                } else {
                    fragColor = texture(uEyeTex, warped);
                }
            }
        """.trimIndent()
        distortProgram = buildProgram(vs, fs)
    }

    private fun drawDistortedEye() {
        GLES30.glUseProgram(distortProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, eyeColorTexId)
        distortQuadBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, distortQuadBuffer)
        distortQuadBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, distortQuadBuffer)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun computeHeadViewMatrix(): FloatArray {
        val sensorWorldToDevice = FloatArray(16)
        val rot: Int
        synchronized(rawHeadMatrix) {
            System.arraycopy(rawHeadMatrix, 0, sensorWorldToDevice, 0, 16)
            rot = displayRotation
        }
        val glWorldToSensorWorld = FloatArray(16)
        Matrix.setIdentityM(glWorldToSensorWorld, 0)
        Matrix.rotateM(glWorldToSensorWorld, 0, 90f, 1f, 0f, 0f)

        val deviceToGlCam = FloatArray(16)
        Matrix.setIdentityM(deviceToGlCam, 0)
        val zAngle = if (rot == Surface.ROTATION_270) -90f else 90f
        Matrix.rotateM(deviceToGlCam, 0, zAngle, 0f, 0f, 1f)

        val temp = FloatArray(16)
        val headView = FloatArray(16)
        Matrix.multiplyMM(temp, 0, sensorWorldToDevice, 0, glWorldToSensorWorld, 0)
        Matrix.multiplyMM(headView, 0, deviceToGlCam, 0, temp, 0)

        val invRaw = FloatArray(16)
        Matrix.transposeM(invRaw, 0, headView, 0)
        val rawYaw = Math.toDegrees(atan2((-invRaw[8]).toDouble(), invRaw[10].toDouble())).toFloat()

        if (pendingRecenter) {
            yawOffsetDeg = rawYaw
            pendingRecenter = false
        }

        val recenteredHead = FloatArray(16)
        Matrix.setIdentityM(recenteredHead, 0)
        Matrix.rotateM(recenteredHead, 0, yawOffsetDeg, 0f, 1f, 0f)
        val finalHead = FloatArray(16)
        Matrix.multiplyMM(finalHead, 0, headView, 0, recenteredHead, 0)

        val invFinal = FloatArray(16)
        Matrix.transposeM(invFinal, 0, finalHead, 0)
        currentHeadYawDeg = Math.toDegrees(atan2((-invFinal[8]).toDouble(), invFinal[10].toDouble())).toFloat()
        return finalHead
    }

    private fun pointerToWorldRay(pointerX: Float, pointerY: Float, headView: FloatArray): FloatArray {
        val invHead = FloatArray(16)
        Matrix.transposeM(invHead, 0, headView, 0)
        val tanHalfFov = tan(Math.toRadians(82.0 / 2.0)).toFloat()
        val vx = pointerX * tanHalfFov
        val vy = pointerY * tanHalfFov
        val vz = -1.0f
        val dx = invHead[0] * vx + invHead[4] * vy + invHead[8] * vz
        val dy = invHead[1] * vx + invHead[5] * vy + invHead[9] * vz
        val dz = invHead[2] * vx + invHead[6] * vy + invHead[10] * vz
        val len = sqrt((dx * dx + dy * dy + dz * dz).toDouble()).toFloat().coerceAtLeast(1e-5f)
        return floatArrayOf(dx / len, dy / len, dz / len)
    }

    private fun raycastQuad(rayDir: FloatArray, invModel: FloatArray, width: Float, height: Float): Pair<Float, Float>? {
        val ox = invModel[12]; val oy = invModel[13]; val oz = invModel[14]
        val lx = invModel[0] * rayDir[0] + invModel[4] * rayDir[1] + invModel[8] * rayDir[2]
        val ly = invModel[1] * rayDir[0] + invModel[5] * rayDir[1] + invModel[9] * rayDir[2]
        val lz = invModel[2] * rayDir[0] + invModel[6] * rayDir[1] + invModel[10] * rayDir[2]
        if (abs(lz) < 1e-4f) return null
        val t = -oz / lz
        if (t <= 0f) return null
        val hx = ox + t * lx; val hy = oy + t * ly
        if (hx in (-width * 0.5f)..(width * 0.5f) && hy in (-height * 0.5f)..(height * 0.5f)) {
            return ((hx + width * 0.5f) / width) to (1f - (hy + height * 0.5f) / height)
        }
        return null
    }

    private fun drawOrientedQuad(vp: FloatArray, model: FloatArray, texId: Int, w: Float, h: Float) {
        val scaled = FloatArray(16)
        System.arraycopy(model, 0, scaled, 0, 16)
        Matrix.scaleM(scaled, 0, w, h, 1f)
        Matrix.multiplyMM(mvpMatrix, 0, vp, 0, scaled, 0)
        GLES30.glUseProgram(quadProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(quadProgram, "uMVP"), 1, false, mvpMatrix, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        unitQuadBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, unitQuadBuffer)
        unitQuadBuffer.position(3)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, unitQuadBuffer)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun createTexture(): Int {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        return tex[0]
    }

    private fun initCameraPassthrough() {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        cameraTextureId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        cameraSurfaceTexture = SurfaceTexture(cameraTextureId).apply {
            setOnFrameAvailableListener({ frameAvailable.set(true) }, null)
        }
        onCameraSurfaceReady(cameraSurfaceTexture!!)

        val vs = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUV;
            out vec2 vUV;
            void main() { vUV = aUV; gl_Position = vec4(aPos, 0.0, 1.0); }
        """.trimIndent()
        val fs = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES uCamTex;
            in vec2 vUV;
            out vec4 fragColor;
            void main() { fragColor = vec4(texture(uCamTex, vUV).rgb, 1.0); }
        """.trimIndent()
        cameraProgram = buildProgram(vs, fs)
        cameraQuadBuffer = toFloatBuffer(floatArrayOf(
            -1f,  1f, 0.04f, 0.0f,
            -1f, -1f, 0.04f, 1.0f,
             1f,  1f, 0.96f, 0.0f,
             1f, -1f, 0.96f, 1.0f
        ))
    }

    private fun drawCameraBackground() {
        GLES30.glUseProgram(cameraProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        val buf = cameraQuadBuffer ?: return
        buf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, buf)
        buf.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, buf)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun initQuadProgram() {
        val vs = """
            #version 300 es
            uniform mat4 uMVP;
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec2 aUV;
            out vec2 vUV;
            void main() { vUV = aUV; gl_Position = uMVP * vec4(aPos, 1.0); }
        """.trimIndent()
        val fs = """
            #version 300 es
            precision mediump float;
            uniform sampler2D uTex;
            in vec2 vUV;
            out vec4 fragColor;
            void main() { fragColor = texture(uTex, vUV); }
        """.trimIndent()
        quadProgram = buildProgram(vs, fs)
    }

    private fun initOverlayProgram() {
        val vs = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); gl_PointSize = 10.0; }
        """.trimIndent()
        val fs = """
            #version 300 es
            precision mediump float;
            uniform vec4 uColor;
            out vec4 fragColor;
            void main() { fragColor = uColor; }
        """.trimIndent()
        overlayProgram = buildProgram(vs, fs)
    }

    private fun allocFloatBuffer(size: Int): FloatBuffer =
        ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun toFloatBuffer(arr: FloatArray): FloatBuffer =
        allocFloatBuffer(arr.size).apply { put(arr); position(0) }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = GLES30.glCreateShader(GLES30.GL_VERTEX_SHADER).also {
            GLES30.glShaderSource(it, vsSrc); GLES30.glCompileShader(it)
        }
        val fs = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER).also {
            GLES30.glShaderSource(it, fsSrc); GLES30.glCompileShader(it)
        }
        return GLES30.glCreateProgram().also {
            GLES30.glAttachShader(it, vs); GLES30.glAttachShader(it, fs); GLES30.glLinkProgram(it)
        }
    }
}
