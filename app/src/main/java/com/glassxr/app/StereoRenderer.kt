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
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random

class StereoRenderer(
    private val context: Context,
    private val onCameraSurfaceReady: (SurfaceTexture) -> Unit,
    private val onWebAction: (String, Float, Float, String) -> Unit
) : GLSurfaceView.Renderer {

    @Volatile
    var handStatus: String = "No Hand"

    // Authentic visionOS defaults: clean real-world passthrough (optional Space Environment toggle in Dock)
    private var spaceEnvironmentOn = false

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

    // Cardboard Offscreen Stereo FBO + Barrel Distortion (Zero Double Vision)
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

    private var envProgram = 0
    private var envBuffer: FloatBuffer? = null
    private var envStarCount = 0

    private var quadProgram = 0
    private var overlayProgram = 0

    private lateinit var unitQuadBuffer: FloatBuffer
    private lateinit var boneOverlayBuffer: FloatBuffer
    private lateinit var ringOverlayBuffer: FloatBuffer
    private lateinit var dotOverlayBuffer: FloatBuffer

    private var statusTexId = 0
    private val statusBitmap = Bitmap.createBitmap(440, 56, Bitmap.Config.ARGB_8888)
    private val statusCanvas = Canvas(statusBitmap)
    private var lastStatusText = ""

    private val model3D = Model3DRenderer()
    private val calcLogic = CalculatorLogic()
    private val browserOverlay = BrowserOverlayRenderer()
    private val galleryOverlay = Gallery3DOverlayRenderer(model3D)
    private var typedBuffer = ""
    private val keyboardLogic = KeyboardLogic { key -> handleVirtualKey(key) }

    private val windows = listOf(
        XRWindow(AppType.BROWSER, "Safari", -16f, 5f, 2.05f, 1.48f, 1.06f).apply { isVisible = true },
        XRWindow(AppType.CALCULATOR, "Calculator", 22f, 5f, 2.05f, 0.84f, 1.04f).apply { isVisible = true },
        XRWindow(AppType.KEYBOARD, "Keyboard", 0f, -15f, 1.85f, 1.44f, 0.78f).apply { isVisible = false },
        XRWindow(AppType.GALLERY_3D, "Spatial 3D", 0f, -10f, 2.05f, 1.02f, 0.66f).apply { isVisible = false }
    )

    // Authentic Apple visionOS Floating Home Dock (toggled by making a Fist!)
    private var dockVisible = true
    private var dockYaw = 0f
    private var dockPitch = -24f
    private var dockDist = 1.78f
    private var hoveredDockSlot = -1
    private val dockModelMatrix = FloatArray(16)
    private val dockInvMatrix = FloatArray(16)
    private val dockBitmap = Bitmap.createBitmap(980, 168, Bitmap.Config.ARGB_8888)
    private val dockCanvas = Canvas(dockBitmap)
    private var dockTexId = 0
    private var dockDirty = true

    @Volatile
    private var latestHands: List<TrackedHand> = emptyList()
    private var draggingWindow: XRWindow? = null
    private var dragMode = "NONE" // DRAG, RESIZE, WEB_SCROLL
    private var dragYawOffset = 0f
    private var dragPitchOffset = 0f
    private var dragStartHandScale = 0.16f
    private var dragStartDist = 2.0f
    private var resizeStartW = 1.4f
    private var resizeStartH = 1.0f
    private var resizeStartYaw = 0f
    private var resizeStartPitch = 0f
    private var webScrollLastPitch = 0f
    private var webScrollMoved = false
    private var webClickU = 0f
    private var webClickV = 0f
    private var wasPinching = false

    private val webLock = Any()
    private val webTransferBitmap: Bitmap = Bitmap.createBitmap(1024, 640, Bitmap.Config.ARGB_8888)
    private val webTransferCanvas: Canvas = Canvas(webTransferBitmap)
    private val webDirty = AtomicBoolean(false)

    private val handConnections = listOf(
        0 to 1, 1 to 2, 2 to 3, 3 to 4,
        0 to 5, 5 to 6, 6 to 7, 7 to 8,
        5 to 9, 9 to 10, 10 to 11, 11 to 12,
        9 to 13, 13 to 14, 14 to 15, 15 to 16,
        13 to 17, 17 to 18, 18 to 19, 19 to 20,
        0 to 17
    )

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
                dockVisible = !dockVisible
                if (dockVisible) {
                    dockYaw = currentHeadYawDeg
                    dockPitch = -24f
                }
                dockDirty = true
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
            dockVisible = !dockVisible
            if (dockVisible) dockYaw = currentHeadYawDeg
            dockDirty = true
        } else {
            pendingRecenter = true
        }
    }

    private fun handleVirtualKey(key: String) {
        when (key) {
            "Search" -> onWebAction("LOAD_URL", 0f, 0f, typedBuffer)
            "CLR" -> { typedBuffer = ""; onWebAction("SYNC_TEXT", 0f, 0f, "") }
            "⌫" -> {
                if (typedBuffer.isNotEmpty()) typedBuffer = typedBuffer.dropLast(1)
                onWebAction("SYNC_TEXT", 0f, 0f, typedBuffer)
            }
            "SPACE" -> {
                typedBuffer += " "
                onWebAction("SYNC_TEXT", 0f, 0f, typedBuffer)
            }
            else -> {
                typedBuffer += key
                onWebAction("SYNC_TEXT", 0f, 0f, typedBuffer)
            }
        }
        keyboardLogic.previewText = typedBuffer
        keyboardLogic.render(windows.first { it.id == AppType.KEYBOARD })
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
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
        initStarfield()
        initQuadProgram()
        initOverlayProgram()
        model3D.init()

        for (w in windows) w.textureId = createTexture()
        dockTexId = createTexture()
        statusTexId = createTexture()

        rerenderAllWindows()
        renderDockBitmap()
        renderStatusPill()
    }

    private fun rerenderWindow(w: XRWindow) {
        when (w.id) {
            AppType.CALCULATOR -> calcLogic.render(w)
            AppType.KEYBOARD -> keyboardLogic.render(w)
            AppType.BROWSER -> synchronized(webLock) { browserOverlay.render(w, webTransferBitmap) }
            AppType.GALLERY_3D -> galleryOverlay.render(w)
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
        updateDockTransform()

        model3D.step(dt)
        processGazeAndPinch(currentHeadView)

        if (dockDirty) {
            renderDockBitmap()
            dockDirty = false
        }
        val fullStatus = "visionOS · $handStatus · IPD ${lensSpacingMm.toInt()}mm"
        if (fullStatus != lastStatusText) {
            renderStatusPill(fullStatus)
            lastStatusText = fullStatus
        }

        if (webDirty.getAndSet(false)) {
            val browserWin = windows.firstOrNull { it.id == AppType.BROWSER }
            if (browserWin != null && browserWin.isVisible && !browserWin.isMinimized) {
                synchronized(webLock) {
                    browserOverlay.render(browserWin, webTransferBitmap)
                }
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
        GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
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
            GLES30.glClearColor(0.02f, 0.03f, 0.06f, 1.0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            if (!spaceEnvironmentOn) {
                drawCameraBackground()
            }
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)

            val eyeOffset = if (eye == 0) ipdHalf else -ipdHalf
            val eyeTrans = FloatArray(16)
            Matrix.setIdentityM(eyeTrans, 0)
            Matrix.translateM(eyeTrans, 0, eyeOffset, 0f, 0f)

            Matrix.multiplyMM(viewMatrix, 0, eyeTrans, 0, currentHeadView, 0)
            Matrix.multiplyMM(viewProjMatrix, 0, projMatrix, 0, viewMatrix, 0)

            if (spaceEnvironmentOn) {
                drawStarfield(viewProjMatrix)
            }

            val gal = windows.first { it.id == AppType.GALLERY_3D }
            if (gal.isVisible && !gal.isMinimized) {
                val radYaw = Math.toRadians(gal.yawDeg.toDouble())
                val radPitch = Math.toRadians((gal.pitchDeg + 18f).toDouble())
                val gx = (gal.distance * cos(radPitch) * sin(radYaw)).toFloat()
                val gy = (gal.distance * sin(radPitch)).toFloat()
                val gz = (-gal.distance * cos(radPitch) * cos(radYaw)).toFloat()
                model3D.draw(viewProjMatrix, gx, gy, gz)
            }

            for (w in windows) {
                if (w.isVisible && !w.isMinimized) {
                    drawOrientedQuad(viewProjMatrix, w.modelMatrix, w.textureId, w.width, w.height)
                }
            }

            if (dockVisible) {
                drawOrientedQuad(viewProjMatrix, dockModelMatrix, dockTexId, 1.48f, 0.25f)
            }

            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            drawStatusPill()
            drawHandHaloAndGazeReticle()
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            val eyeCenterX = if (eye == 0) centerScreenX - halfLensPx else centerScreenX + halfLensPx
            val boxX = (eyeCenterX - eyeBox * 0.5f).toInt()
            GLES30.glViewport(boxX, boxY, eyeBox, eyeBox)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            drawDistortedEye()
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        }
    }

    // Pure Apple visionOS Gaze-and-Pinch:
    // Look at anything (0-lag center gaze ray) -> it highlights; Pinch your fingers comfortably low -> click/drag/resize/scroll!
    private fun processGazeAndPinch(headView: FloatArray) {
        val primary = latestHands.firstOrNull()
        val isPinching = primary?.isPinching == true

        // 0-Lag Center Gaze Ray (identical to Vision Pro eye-gaze aiming, rock steady at 120Hz)
        val rayDir = pointerToWorldRay(0f, 0f, headView)
        val rayYaw = Math.toDegrees(atan2(rayDir[0].toDouble(), (-rayDir[2]).toDouble())).toFloat()
        val rayPitch = Math.toDegrees(asin(rayDir[1].coerceIn(-0.85f, 0.85f).toDouble())).toFloat()

        // 1. Live Hover on visionOS Floating Dock
        var newDockHover = -1
        if (dockVisible && dragMode == "NONE") {
            val hit = raycastQuad(rayDir, dockInvMatrix, 1.48f, 0.25f)
            if (hit != null) {
                newDockHover = (hit.first * 7f).toInt().coerceIn(0, 6)
            }
        }
        if (newDockHover != hoveredDockSlot) {
            hoveredDockSlot = newDockHover
            dockDirty = true
        }

        // 2. Live Hover on visionOS Windows
        var hitWindow: XRWindow? = null
        var hitU = -1f
        var hitV = -1f
        var hitZone = "NONE"

        if (newDockHover == -1 && dragMode == "NONE") {
            for (w in windows.reversed()) {
                if (!w.isVisible || w.isMinimized) continue
                val h = raycastQuad(rayDir, w.invModelMatrix, w.width, w.height)
                if (h != null) {
                    val zone = w.hitTestAction(h.first, h.second)
                    if (zone != "NONE") {
                        hitWindow = w
                        hitU = h.first
                        hitV = h.second
                        hitZone = zone
                        break
                    }
                }
            }
        }

        for (w in windows) {
            val desiredHover = if (w == hitWindow) hitZone else "NONE"
            val desiredActive = if (w == draggingWindow && (dragMode == "DRAG" || dragMode == "RESIZE")) dragMode else "NONE"
            val needRefresh = (w.hoveredZone != desiredHover) ||
                (w.activeZone != desiredActive) ||
                (w == hitWindow && (abs(w.hoverU - hitU) > 0.025f || abs(w.hoverV - hitV) > 0.025f))

            w.hoveredZone = desiredHover
            w.activeZone = desiredActive
            if (w == hitWindow) {
                w.hoverU = hitU
                w.hoverV = hitV
            }
            if (needRefresh) rerenderWindow(w)
        }

        // 3. Pinch Actions
        if (primary == null) {
            finishPinch()
            return
        }

        if (isPinching) {
            if (!wasPinching) {
                if (dockVisible && newDockHover != -1) {
                    handleDockClick(newDockHover)
                    wasPinching = true
                    return
                }

                val w = hitWindow
                if (w != null) {
                    when (hitZone) {
                        "CLOSE" -> { w.isVisible = false; dockDirty = true }
                        "MAX" -> w.toggleMaximize(currentHeadYawDeg)
                        "DRAG" -> {
                            draggingWindow = w
                            dragMode = "DRAG"
                            dragYawOffset = w.yawDeg - rayYaw
                            dragPitchOffset = w.pitchDeg - rayPitch
                            dragStartHandScale = primary.handScale
                            dragStartDist = w.distance
                            w.activeZone = "DRAG"
                            rerenderWindow(w)
                        }
                        "RESIZE" -> {
                            draggingWindow = w
                            dragMode = "RESIZE"
                            resizeStartW = w.width
                            resizeStartH = w.height
                            resizeStartYaw = rayYaw
                            resizeStartPitch = rayPitch
                            w.activeZone = "RESIZE"
                            rerenderWindow(w)
                        }
                        "CONTENT" -> {
                            if (w.id == AppType.BROWSER && (hitV * w.bmpHeight) > 94f && (hitV * w.bmpHeight) < w.contentBottomPx) {
                                draggingWindow = w
                                dragMode = "WEB_SCROLL"
                                webScrollLastPitch = rayPitch
                                webScrollMoved = false
                                val px = hitU * w.bmpWidth
                                val py = hitV * w.bmpHeight
                                webClickU = ((px - 30f) / (w.bmpWidth - 60f)).coerceIn(0f, 1f)
                                webClickV = ((py - 94f) / (w.contentBottomPx - 98f)).coerceIn(0f, 1f)
                            } else {
                                dispatchWindowContentClick(w, hitU, hitV)
                            }
                        }
                    }
                }
            } else {
                if (dragMode == "WEB_SCROLL") {
                    val dp = rayPitch - webScrollLastPitch
                    if (abs(dp) > 1.1f) {
                        webScrollMoved = true
                        onWebAction("SCROLL", 0f, dp * 0.16f, "")
                        webScrollLastPitch = rayPitch
                    }
                } else if (draggingWindow != null) {
                    val w = draggingWindow!!
                    if (dragMode == "DRAG") {
                        w.yawDeg = rayYaw + dragYawOffset
                        w.pitchDeg = (rayPitch + dragPitchOffset).coerceIn(-55f, 55f)
                        val ratio = (dragStartHandScale / primary.handScale.coerceAtLeast(0.045f)).coerceIn(0.45f, 2.5f)
                        w.distance = (dragStartDist * ratio).coerceIn(0.90f, 4.8f)
                    } else if (dragMode == "RESIZE") {
                        val dYawRad = Math.toRadians((rayYaw - resizeStartYaw).toDouble()).toFloat()
                        val dPitchRad = Math.toRadians((resizeStartPitch - rayPitch).toDouble()).toFloat()
                        w.width = (resizeStartW + w.distance * dYawRad * 2.4f).coerceIn(0.50f, 4.5f)
                        w.height = (resizeStartH + w.distance * dPitchRad * 2.4f).coerceIn(0.40f, 3.2f)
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
        wasPinching = false
        draggingWindow = null
        dragMode = "NONE"
        if (prevWin != null) {
            prevWin.activeZone = "NONE"
            rerenderWindow(prevWin)
        }
    }

    private fun handleDockClick(idx: Int) {
        when (idx) {
            0 -> toggleAppWindow(AppType.BROWSER)
            1 -> toggleAppWindow(AppType.CALCULATOR)
            2 -> toggleAppWindow(AppType.KEYBOARD)
            3 -> toggleAppWindow(AppType.GALLERY_3D)
            4 -> { spaceEnvironmentOn = !spaceEnvironmentOn; dockDirty = true }
            5 -> { pendingRecenter = true }
            6 -> { lensSpacingMm = if (lensSpacingMm >= 71f) 55f else lensSpacingMm + 2f; dockDirty = true }
        }
    }

    private fun toggleAppWindow(type: AppType) {
        val w = windows.firstOrNull { it.id == type } ?: return
        if (!w.isVisible || w.isMinimized) {
            w.isVisible = true
            w.isMinimized = false
            w.yawDeg = currentHeadYawDeg
        } else {
            w.isVisible = false
        }
        dockDirty = true
    }

    private fun dispatchWindowContentClick(w: XRWindow, u: Float, v: Float) {
        when (w.id) {
            AppType.CALCULATOR -> calcLogic.onClick(w, u, v)
            AppType.KEYBOARD -> keyboardLogic.onClick(w, u, v)
            AppType.GALLERY_3D -> galleryOverlay.onClick(w, u, v)
            AppType.BROWSER -> {
                val px = u * w.bmpWidth
                val py = v * w.bmpHeight
                if (py in 30f..82f) {
                    when {
                        px in 32f..82f -> onWebAction("BACK", 0f, 0f, "")
                        px in 90f..140f -> onWebAction("RELOAD", 0f, 0f, "")
                        px in 148f..206f -> onWebAction("LOAD_URL", 0f, 0f, "https://m.youtube.com")
                        px in (w.bmpWidth - 318f)..(w.bmpWidth - 268f) -> onWebAction("SCROLL", 0f, -0.8f, "")
                        px in (w.bmpWidth - 260f)..(w.bmpWidth - 210f) -> onWebAction("SCROLL", 0f, 0.8f, "")
                        px in (w.bmpWidth - 202f)..(w.bmpWidth - 148f) -> onWebAction("ZOOM_OUT", 0f, 0f, "")
                        px in (w.bmpWidth - 140f)..(w.bmpWidth - 86f) -> onWebAction("ZOOM_IN", 0f, 0f, "")
                        px >= w.bmpWidth - 78f -> toggleAppWindow(AppType.KEYBOARD)
                    }
                }
            }
        }
    }

    private fun renderDockBitmap() {
        dockBitmap.eraseColor(Color.TRANSPARENT)
        val rect = RectF(8f, 10f, 972f, 158f)

        // visionOS Smoked Frosted Glass Pill
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 10f, 0f, 158f,
                Color.argb(215, 48, 52, 62),
                Color.argb(200, 28, 31, 38),
                Shader.TileMode.CLAMP
            )
        }
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2.5f; color = Color.argb(130, 255, 255, 255)
        }
        dockCanvas.drawRoundRect(rect, 74f, 74f, bg)
        dockCanvas.drawRoundRect(rect, 74f, 74f, rim)

        val items = listOf(
            Triple("Safari", "🧭", Color.rgb(10, 132, 255)),
            Triple("Calc", "🧮", Color.rgb(255, 159, 10)),
            Triple("Keys", "⌨", Color.rgb(142, 142, 147)),
            Triple("3D", "🧊", Color.rgb(175, 82, 222)),
            Triple(if (spaceEnvironmentOn) "Real" else "Space", "✦", Color.rgb(50, 173, 230)),
            Triple("Center", "◎", Color.rgb(48, 209, 88)),
            Triple("IPD " + lensSpacingMm.toInt(), "👓", Color.rgb(99, 99, 102))
        )

        val slotW = 924f / items.size
        val startX = 28f
        val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 36f; textAlign = Paint.Align.CENTER
        }
        val lblPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 240, 244, 250); textSize = 18f; isFakeBoldText = true; textAlign = Paint.Align.CENTER
        }
        val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val hoverRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 4.5f; color = Color.WHITE
        }

        for (i in items.indices) {
            val (name, glyph, col) = items[i]
            val cx = startX + i * slotW + slotW * 0.5f
            val cy = 68f
            val isHov = (hoveredDockSlot == i)
            val r = if (isHov) 44f else 38f

            circlePaint.color = col
            dockCanvas.drawCircle(cx, cy, r, circlePaint)
            if (isHov) {
                dockCanvas.drawCircle(cx, cy, r + 3f, hoverRing)
            }
            dockCanvas.drawText(glyph, cx, cy + 13f, iconPaint)
            dockCanvas.drawText(name, cx, 140f, lblPaint)
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dockTexId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, dockBitmap, 0)
    }

    private fun renderStatusPill(text: String = "visionOS") {
        statusBitmap.eraseColor(Color.TRANSPARENT)
        val rect = RectF(6f, 6f, 434f, 50f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(155, 32, 35, 42) }
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.8f; color = Color.argb(115, 255, 255, 255)
        }
        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 245, 248, 255); textSize = 20f; isFakeBoldText = true; textAlign = Paint.Align.CENTER
        }
        statusCanvas.drawRoundRect(rect, 24f, 24f, bg)
        statusCanvas.drawRoundRect(rect, 24f, 24f, border)
        statusCanvas.drawText(text, 220f, 35f, txt)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, statusTexId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, statusBitmap, 0)
    }

    private fun drawStatusPill() {
        val model = FloatArray(16)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, 0f, 0.82f, 0f)
        drawOrientedQuad(identityMatrix, model, statusTexId, 0.58f, 0.08f)
    }

    private fun drawHandHaloAndGazeReticle() {
        GLES30.glUseProgram(overlayProgram)
        val uCol = GLES30.glGetUniformLocation(overlayProgram, "uColor")
        GLES30.glEnableVertexAttribArray(0)

        // 1. Subtle Frosted-White visionOS Hand Halo (gentle translucent outline, never distracting)
        val hands = latestHands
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
            if (hand.isPinching) {
                GLES30.glUniform4f(uCol, 0.25f, 0.65f, 1.0f, 0.22f)
            } else {
                GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 0.16f)
            }
            GLES30.glDrawArrays(GLES30.GL_LINES, 0, handConnections.size * 2)

            GLES30.glLineWidth(3.5f)
            if (hand.isPinching) {
                GLES30.glUniform4f(uCol, 0.45f, 0.80f, 1.0f, 0.55f)
            } else {
                GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 0.38f)
            }
            GLES30.glDrawArrays(GLES30.GL_LINES, 0, handConnections.size * 2)
        }

        // 2. Minimalist Apple visionOS Center Gaze Reticle
        val primary = hands.firstOrNull()
        val pinching = primary?.isPinching == true
        val pinchRatio = primary?.pinchRatio ?: 0f
        val radius = 0.026f - pinchRatio * 0.013f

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
            pinching -> GLES30.glUniform4f(uCol, 0.04f, 0.52f, 1.0f, 1.0f) // Apple Blue
            primary != null -> GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 0.92f)
            else -> GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 0.55f)
        }
        GLES30.glDrawArrays(GLES30.GL_LINE_LOOP, 0, 28)

        dotOverlayBuffer.clear()
        dotOverlayBuffer.put(0f)
        dotOverlayBuffer.put(0f)
        dotOverlayBuffer.position(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, dotOverlayBuffer)
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, 1)

        GLES30.glDisableVertexAttribArray(0)
    }

    private fun initEyeFbo() {
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        eyeFboId = fbos[0]

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        eyeColorTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, eyeColorTexId)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, fboSize, fboSize,
            0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val rbs = IntArray(1)
        GLES30.glGenRenderbuffers(1, rbs, 0)
        eyeDepthRbId = rbs[0]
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

    private fun updateDockTransform() {
        Matrix.setIdentityM(dockModelMatrix, 0)
        Matrix.rotateM(dockModelMatrix, 0, -dockYaw, 0f, 1f, 0f)
        Matrix.rotateM(dockModelMatrix, 0, dockPitch, 1f, 0f, 0f)
        Matrix.translateM(dockModelMatrix, 0, 0f, 0f, -dockDist)
        Matrix.invertM(dockInvMatrix, 0, dockModelMatrix, 0)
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
        val ox = invModel[12]
        val oy = invModel[13]
        val oz = invModel[14]

        val lx = invModel[0] * rayDir[0] + invModel[4] * rayDir[1] + invModel[8] * rayDir[2]
        val ly = invModel[1] * rayDir[0] + invModel[5] * rayDir[1] + invModel[9] * rayDir[2]
        val lz = invModel[2] * rayDir[0] + invModel[6] * rayDir[1] + invModel[10] * rayDir[2]

        if (abs(lz) < 1e-4f) return null
        val t = -oz / lz
        if (t <= 0f) return null

        val hx = ox + t * lx
        val hy = oy + t * ly
        if (hx in (-width * 0.5f)..(width * 0.5f) && hy in (-height * 0.5f)..(height * 0.5f)) {
            val u = (hx + width * 0.5f) / width
            val v = 1f - (hy + height * 0.5f) / height
            return u to v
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
            void main() {
                fragColor = vec4(texture(uCamTex, vUV).rgb, 1.0);
            }
        """.trimIndent()
        cameraProgram = buildProgram(vs, fs)

        val quad = floatArrayOf(
            -1f,  1f, 0.04f, 0.0f,
            -1f, -1f, 0.04f, 1.0f,
             1f,  1f, 0.96f, 0.0f,
             1f, -1f, 0.96f, 1.0f
        )
        cameraQuadBuffer = toFloatBuffer(quad)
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

    private fun initStarfield() {
        val vs = """
            #version 300 es
            uniform mat4 uMVP;
            layout(location = 0) in vec3 aPos;
            void main() {
                gl_Position = uMVP * vec4(aPos, 1.0);
                gl_PointSize = 3.5;
            }
        """.trimIndent()
        val fs = """
            #version 300 es
            precision mediump float;
            uniform vec4 uColor;
            out vec4 fragColor;
            void main() { fragColor = uColor; }
        """.trimIndent()
        envProgram = buildProgram(vs, fs)

        val stars = mutableListOf<Float>()
        val rnd = Random(42)
        envStarCount = 600
        for (s in 0 until envStarCount) {
            val theta = rnd.nextFloat() * 2f * Math.PI.toFloat()
            val phi = (rnd.nextFloat() - 0.5f) * Math.PI.toFloat() * 0.9f
            val r = 20f
            stars.addAll(listOf(
                r * cos(phi) * cos(theta),
                r * sin(phi),
                r * cos(phi) * sin(theta)
            ))
        }
        envBuffer = toFloatBuffer(stars.toFloatArray())
    }

    private fun drawStarfield(mvp: FloatArray) {
        GLES30.glUseProgram(envProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(envProgram, "uMVP"), 1, false, mvp, 0)
        val buf = envBuffer ?: return
        buf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, buf)
        GLES30.glUniform4f(GLES30.glGetUniformLocation(envProgram, "uColor"), 0.88f, 0.94f, 1.0f, 0.9f)
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, envStarCount)
        GLES30.glDisableVertexAttribArray(0)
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
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                gl_PointSize = 10.0;
            }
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
            GLES30.glShaderSource(it, vsSrc)
            GLES30.glCompileShader(it)
        }
        val fs = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER).also {
            GLES30.glShaderSource(it, fsSrc)
            GLES30.glCompileShader(it)
        }
        return GLES30.glCreateProgram().also {
            GLES30.glAttachShader(it, vs)
            GLES30.glAttachShader(it, fs)
            GLES30.glLinkProgram(it)
        }
    }
}
