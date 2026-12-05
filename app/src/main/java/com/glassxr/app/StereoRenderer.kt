package com.glassxr.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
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
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan
import kotlin.random.Random

class StereoRenderer(
    private val context: Context,
    private val onCameraSurfaceReady: (SurfaceTexture) -> Unit,
    private val onWebAction: (String, Float, Float, String) -> Unit
) : GLSurfaceView.Renderer {

    @Volatile
    var handStatus: String = "Hands: 0"

    private val rawHeadMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    @Volatile
    private var displayRotation = Surface.ROTATION_90
    private var yawOffsetDeg = 0f
    private var pendingRecenter = false

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val viewProjMatrix = FloatArray(16)
    private var currentHeadView = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    private var surfaceWidth = 1
    private var surfaceHeight = 1
    private var lastFrameTime = System.nanoTime()

    private var cameraTextureId = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraProgram = 0
    private var cameraQuadBuffer: FloatBuffer? = null
    @Volatile
    private var frameAvailable = false

    private var envProgram = 0
    private var envBuffer: FloatBuffer? = null
    private var envGridCount = 0
    private var envStarCount = 0

    private var quadProgram = 0
    private var overlayProgram = 0

    // Status pill
    private var statusTexId = 0
    private val statusBitmap = Bitmap.createBitmap(340, 64, Bitmap.Config.ARGB_8888)
    private val statusCanvas = Canvas(statusBitmap)
    private var lastStatusText = ""

    // 3D Models
    private val model3D = Model3DRenderer()

    // Windows
    private val calcLogic = CalculatorLogic()
    private val browserOverlay = BrowserOverlayRenderer()
    private val galleryOverlay = Gallery3DOverlayRenderer(model3D)
    private var typedBuffer = ""
    private val keyboardLogic = KeyboardLogic { key -> handleVirtualKey(key) }

    private val windows = listOf(
        XRWindow(AppType.BROWSER, "GlassBrowser", -0.58f, 0.22f, -2.0f, 1.30f, 0.90f).apply { isVisible = true },
        XRWindow(AppType.CALCULATOR, "Calculator", 0.68f, 0.20f, -1.95f, 0.76f, 0.92f).apply { isVisible = true },
        XRWindow(AppType.KEYBOARD, "Keyboard", 0.0f, -0.45f, -1.75f, 1.35f, 0.62f).apply { isVisible = false },
        XRWindow(AppType.GALLERY_3D, "3D Spatial Gallery", 0.0f, -0.40f, -2.05f, 0.95f, 0.56f).apply { isVisible = false }
    )

    // Floating Taskbar
    private var taskbarVisible = true
    private var taskbarX = 0f
    private var taskbarY = -0.80f
    private var taskbarZ = -1.75f
    private var taskbarScale = 1.0f
    private val taskbarBitmap = Bitmap.createBitmap(780, 120, Bitmap.Config.ARGB_8888)
    private val taskbarCanvas = Canvas(taskbarBitmap)
    private var taskbarTexId = 0
    private var taskbarDirty = true

    @Volatile
    private var latestHands: List<TrackedHand> = emptyList()
    private var draggingWindow: XRWindow? = null
    private var dragMode = "NONE"
    private var wasPinching = false

    @Volatile
    private var webBitmapCopy: Bitmap? = null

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
            if (h.isFist) {
                taskbarVisible = !taskbarVisible
                taskbarDirty = true
            }
        }
    }

    fun updateWebBitmap(bmp: Bitmap) {
        webBitmapCopy = bmp.copy(Bitmap.Config.ARGB_8888, false)
        val browserWin = windows.firstOrNull { it.id == AppType.BROWSER } ?: return
        if (browserWin.isVisible && !browserWin.isMinimized) {
            browserOverlay.render(browserWin, webBitmapCopy)
        }
    }

    fun onWebUrlChanged(url: String) {
        browserOverlay.currentUrl = url
        val browserWin = windows.firstOrNull { it.id == AppType.BROWSER } ?: return
        browserOverlay.render(browserWin, webBitmapCopy)
    }

    fun handleScreenTap(normX: Float, normY: Float) {
        if (normY > 0.78f) {
            taskbarVisible = !taskbarVisible
            taskbarDirty = true
        } else {
            pendingRecenter = true
        }
    }

    private fun handleVirtualKey(key: String) {
        when (key) {
            "GO", "SEARCH" -> {
                onWebAction("LOAD_URL", 0f, 0f, typedBuffer)
                typedBuffer = ""
            }
            "⌫" -> {
                if (typedBuffer.isNotEmpty()) typedBuffer = typedBuffer.dropLast(1)
                onWebAction("BACKSPACE", 0f, 0f, "")
            }
            "SPACE" -> {
                typedBuffer += " "
                onWebAction("TYPE", 0f, 0f, " ")
            }
            else -> {
                typedBuffer += key
                onWebAction("TYPE", 0f, 0f, key)
            }
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.02f, 0.04f, 0.08f, 1.0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        initCameraPassthrough()
        initEnvironment()
        initQuadProgram()
        initOverlayProgram()
        model3D.init()

        for (w in windows) w.textureId = createTexture()
        taskbarTexId = createTexture()
        statusTexId = createTexture()

        calcLogic.render(windows.first { it.id == AppType.CALCULATOR })
        keyboardLogic.render(windows.first { it.id == AppType.KEYBOARD })
        browserOverlay.render(windows.first { it.id == AppType.BROWSER }, webBitmapCopy)
        galleryOverlay.render(windows.first { it.id == AppType.GALLERY_3D })
        renderTaskbarBitmap()
        renderStatusPill()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        val eyeWidth = width / 2f
        val aspect = eyeWidth / height.toFloat().coerceAtLeast(1f)
        Matrix.perspectiveM(projMatrix, 0, 78f, aspect, 0.05f, 100f)
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = System.nanoTime()
        val dt = ((now - lastFrameTime) / 1_000_000_000f).coerceIn(0f, 0.05f)
        lastFrameTime = now

        if (frameAvailable) {
            cameraSurfaceTexture?.updateTexImage()
            frameAvailable = false
        }

        currentHeadView = computeHeadViewMatrix()
        model3D.step(dt)
        processHandInteractions(currentHeadView)

        if (taskbarDirty) {
            renderTaskbarBitmap()
            taskbarDirty = false
        }
        if (handStatus != lastStatusText) {
            renderStatusPill()
            lastStatusText = handStatus
        }

        for (w in windows) {
            if (w.needsUpload) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, w.textureId)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, w.bitmap, 0)
                w.needsUpload = false
            }
        }

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val halfW = surfaceWidth / 2
        val ipdHalf = 0.032f

        for (eye in 0..1) {
            GLES30.glViewport(eye * halfW, 0, halfW, surfaceHeight)

            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            drawCameraBackground()
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)

            val eyeOffset = if (eye == 0) ipdHalf else -ipdHalf
            val eyeTrans = FloatArray(16)
            Matrix.setIdentityM(eyeTrans, 0)
            Matrix.translateM(eyeTrans, 0, eyeOffset, 0f, 0f)

            Matrix.multiplyMM(viewMatrix, 0, eyeTrans, 0, currentHeadView, 0)
            Matrix.multiplyMM(viewProjMatrix, 0, projMatrix, 0, viewMatrix, 0)

            drawEnvironment(viewProjMatrix)

            val gal = windows.first { it.id == AppType.GALLERY_3D }
            if (gal.isVisible && !gal.isMinimized) {
                model3D.draw(viewProjMatrix, gal.x, gal.y + 0.65f, gal.z + 0.1f)
            }

            for (w in windows) {
                if (w.isVisible && !w.isMinimized) {
                    drawTexturedQuad(viewProjMatrix, w.textureId, w.x, w.y, w.z, w.width, w.height)
                }
            }

            if (taskbarVisible) {
                drawTexturedQuad(
                    viewProjMatrix,
                    taskbarTexId,
                    taskbarX,
                    taskbarY,
                    taskbarZ,
                    1.35f * taskbarScale,
                    0.22f * taskbarScale
                )
            }

            // Status pill & Apple Vision Pro-style Hand Aura + Mouse Cursor
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            drawStatusPill(eye)
            drawHandAuraAndCursor()
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        }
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

        if (pendingRecenter) {
            val inv = FloatArray(16)
            Matrix.transposeM(inv, 0, headView, 0)
            val fx = -inv[8]
            val fz = -inv[10]
            yawOffsetDeg = Math.toDegrees(kotlin.math.atan2(fx.toDouble(), (-fz).toDouble())).toFloat()
            pendingRecenter = false
        }

        val recenteredHead = FloatArray(16)
        Matrix.setIdentityM(recenteredHead, 0)
        Matrix.rotateM(recenteredHead, 0, yawOffsetDeg, 0f, 1f, 0f)
        val finalHead = FloatArray(16)
        Matrix.multiplyMM(finalHead, 0, headView, 0, recenteredHead, 0)
        return finalHead
    }

    // Raycast from View-Space NDC (pointerX, pointerY) against a world-space quad at z = quadZ
    private fun projectPointerOntoWorldPlane(
        pointerX: Float,
        pointerY: Float,
        headView: FloatArray,
        planeZ: Float
    ): Pair<Float, Float>? {
        val invHead = FloatArray(16)
        Matrix.invertM(invHead, 0, headView, 0)

        val eyeAspect = (surfaceWidth / 2f) / surfaceHeight.toFloat().coerceAtLeast(1f)
        val tanHalfFov = tan(Math.toRadians(78.0 / 2.0)).toFloat()

        // Ray direction in View Space
        val vx = pointerX * eyeAspect * tanHalfFov
        val vy = pointerY * tanHalfFov
        val vz = -1.0f

        // Ray origin in World Space = invHead * (0,0,0,1)
        val ox = invHead[12]
        val oy = invHead[13]
        val oz = invHead[14]

        // Ray direction in World Space = invHead * (vx,vy,vz,0)
        val dx = invHead[0] * vx + invHead[4] * vy + invHead[8] * vz
        val dy = invHead[1] * vx + invHead[5] * vy + invHead[9] * vz
        val dz = invHead[2] * vx + invHead[6] * vy + invHead[10] * vz

        if (kotlin.math.abs(dz) < 1e-4f) return null
        val t = (planeZ - oz) / dz
        if (t <= 0f) return null
        return (ox + t * dx) to (oy + t * dy)
    }

    private fun processHandInteractions(headView: FloatArray) {
        val hands = latestHands
        val primary = hands.firstOrNull() ?: run {
            wasPinching = false
            draggingWindow = null
            dragMode = "NONE"
            return
        }

        if (primary.isPinching) {
            if (!wasPinching) {
                // Check Taskbar
                if (taskbarVisible) {
                    val hit = projectPointerOntoWorldPlane(primary.pointerX, primary.pointerY, headView, taskbarZ)
                    if (hit != null) {
                        val (wx, wy) = hit
                        val tw = 1.35f * taskbarScale
                        val th = 0.22f * taskbarScale
                        if (wx in (taskbarX - tw / 2)..(taskbarX + tw / 2) &&
                            wy in (taskbarY - th / 2)..(taskbarY + th / 2)
                        ) {
                            val u = (wx - (taskbarX - tw / 2)) / tw
                            handleTaskbarClick(u)
                            wasPinching = true
                            return
                        }
                    }
                }

                // Check visible Windows
                for (w in windows.reversed()) {
                    if (!w.isVisible || w.isMinimized) continue
                    val hit = projectPointerOntoWorldPlane(primary.pointerX, primary.pointerY, headView, w.z) ?: continue
                    val (wx, wy) = hit
                    if (wx in (w.x - w.width / 2)..(w.x + w.width / 2) &&
                        wy in (w.y - w.height / 2)..(w.y + w.height / 2)
                    ) {
                        val u = (wx - (w.x - w.width / 2)) / w.width
                        val v = 1f - (wy - (w.y - w.height / 2)) / w.height
                        when (val act = w.hitTestAction(u, v)) {
                            "CLOSE" -> { w.isVisible = false; taskbarDirty = true }
                            "MIN" -> { w.isMinimized = true; taskbarDirty = true }
                            "MAX" -> w.toggleMaximize()
                            "DRAG", "RESIZE" -> { draggingWindow = w; dragMode = act }
                            "CONTENT" -> dispatchWindowContentClick(w, u, v)
                        }
                        break
                    }
                }
            } else if (draggingWindow != null) {
                val w = draggingWindow!!
                val hit = projectPointerOntoWorldPlane(primary.pointerX, primary.pointerY, headView, w.z)
                if (hit != null) {
                    val (wx, wy) = hit
                    if (dragMode == "DRAG") {
                        w.x = wx
                        w.y = wy - w.height * 0.42f
                    } else if (dragMode == "RESIZE") {
                        w.width = ((wx - w.x) * 2f).coerceIn(0.55f, 2.2f)
                        w.height = ((w.y - wy) * 2f).coerceIn(0.45f, 1.5f)
                    }
                }
            }
            wasPinching = true
        } else {
            wasPinching = false
            draggingWindow = null
            dragMode = "NONE"
        }
    }

    private fun handleTaskbarClick(u: Float) {
        val idx = (u * 6f).toInt().coerceIn(0, 5)
        when (idx) {
            0 -> toggleAppWindow(AppType.BROWSER)
            1 -> toggleAppWindow(AppType.CALCULATOR)
            2 -> toggleAppWindow(AppType.KEYBOARD)
            3 -> toggleAppWindow(AppType.GALLERY_3D)
            4 -> { taskbarScale = (taskbarScale - 0.15f).coerceAtLeast(0.65f); taskbarDirty = true }
            5 -> { taskbarScale = (taskbarScale + 0.15f).coerceAtMost(1.5f); taskbarDirty = true }
        }
    }

    private fun toggleAppWindow(type: AppType) {
        val w = windows.firstOrNull { it.id == type } ?: return
        if (!w.isVisible) {
            w.isVisible = true
            w.isMinimized = false
        } else if (w.isMinimized) {
            w.isMinimized = false
        } else {
            w.isMinimized = true
        }
        taskbarDirty = true
    }

    private fun dispatchWindowContentClick(w: XRWindow, u: Float, v: Float) {
        when (w.id) {
            AppType.CALCULATOR -> calcLogic.onClick(w, u, v)
            AppType.KEYBOARD -> keyboardLogic.onClick(w, u, v)
            AppType.GALLERY_3D -> galleryOverlay.onClick(w, u, v)
            AppType.BROWSER -> {
                val px = u * w.bmpWidth
                val py = v * w.bmpHeight
                if (py in 66f..114f) {
                    when {
                        px in 16f..76f -> onWebAction("BACK", 0f, 0f, "")
                        px in 84f..144f -> onWebAction("RELOAD", 0f, 0f, "")
                        px >= w.bmpWidth - 100f -> toggleAppWindow(AppType.KEYBOARD)
                    }
                } else if (py > 124f) {
                    val wu = ((px - 16f) / (w.bmpWidth - 32f)).coerceIn(0f, 1f)
                    val wv = ((py - 124f) / (w.bmpHeight - 140f)).coerceIn(0f, 1f)
                    onWebAction("CLICK", wu, wv, "")
                }
            }
        }
    }

    private fun renderTaskbarBitmap() {
        taskbarBitmap.eraseColor(Color.TRANSPARENT)
        val rect = RectF(4f, 4f, 776f, 116f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 20, 34, 58) }
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.argb(215, 110, 225, 255)
        }
        val btn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(165, 50, 95, 150) }
        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 23f; isFakeBoldText = true; textAlign = Paint.Align.CENTER
        }

        taskbarCanvas.drawRoundRect(rect, 32f, 32f, bg)
        taskbarCanvas.drawRoundRect(rect, 32f, 32f, border)

        val labels = listOf("🌐 Web", "🧮 Calc", "⌨ Keys", "🧊 3D", "➖", "➕")
        val slotW = 756f / labels.size
        for (i in labels.indices) {
            val r = RectF(12f + i * slotW + 5f, 16f, 12f + (i + 1) * slotW - 5f, 104f)
            taskbarCanvas.drawRoundRect(r, 20f, 20f, btn)
            taskbarCanvas.drawText(labels[i], r.centerX(), r.centerY() + 8f, txt)
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, taskbarTexId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, taskbarBitmap, 0)
    }

    private fun renderStatusPill() {
        statusBitmap.eraseColor(Color.TRANSPARENT)
        val rect = RectF(4f, 4f, 336f, 60f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(160, 15, 25, 42) }
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2f; color = Color.argb(190, 100, 220, 255)
        }
        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(160, 245, 255); textSize = 24f; isFakeBoldText = true; textAlign = Paint.Align.CENTER
        }
        statusCanvas.drawRoundRect(rect, 28f, 28f, bg)
        statusCanvas.drawRoundRect(rect, 28f, 28f, border)
        statusCanvas.drawText(handStatus, 170f, 40f, txt)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, statusTexId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, statusBitmap, 0)
    }

    private fun drawStatusPill(eye: Int) {
        val identity = FloatArray(16)
        Matrix.setIdentityM(identity, 0)
        drawTexturedQuad(identity, statusTexId, 0f, 0.85f, 0f, 0.48f, 0.12f)
    }

    private fun drawHandAuraAndCursor() {
        val hands = latestHands
        if (hands.isEmpty()) return

        GLES30.glUseProgram(overlayProgram)
        val uCol = GLES30.glGetUniformLocation(overlayProgram, "uColor")

        for (hand in hands) {
            // 1. Soft translucent hand aura (thick glowing skeleton bones)
            val boneVerts = mutableListOf<Float>()
            for ((a, b) in handConnections) {
                boneVerts.add(hand.joints[a * 2])
                boneVerts.add(hand.joints[a * 2 + 1])
                boneVerts.add(hand.joints[b * 2])
                boneVerts.add(hand.joints[b * 2 + 1])
            }
            val boneBuf = toFloatBuffer(boneVerts.toFloatArray())
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, boneBuf)

            // Outer translucent aura glow
            GLES30.glLineWidth(18f)
            if (hand.isRight) {
                GLES30.glUniform4f(uCol, 0.25f, 0.85f, 1.0f, 0.26f)
            } else {
                GLES30.glUniform4f(uCol, 0.85f, 0.45f, 1.0f, 0.26f)
            }
            GLES30.glDrawArrays(GLES30.GL_LINES, 0, boneVerts.size / 2)

            // Inner crisp skeleton glow
            GLES30.glLineWidth(6f)
            if (hand.isRight) {
                GLES30.glUniform4f(uCol, 0.55f, 0.95f, 1.0f, 0.65f)
            } else {
                GLES30.glUniform4f(uCol, 1.0f, 0.65f, 0.95f, 0.65f)
            }
            GLES30.glDrawArrays(GLES30.GL_LINES, 0, boneVerts.size / 2)

            // 2. Apple Vision Pro-style Mouse Cursor Ring at smoothed index pointer
            val ringSteps = 24
            val radius = if (hand.isPinching) 0.028f else 0.045f
            val aspect = (surfaceWidth / 2f) / surfaceHeight.toFloat().coerceAtLeast(1f)
            val ringVerts = FloatArray(ringSteps * 2)
            for (k in 0 until ringSteps) {
                val ang = (2.0 * PI * k / ringSteps).toFloat()
                ringVerts[k * 2] = hand.pointerX + cos(ang) * (radius / aspect)
                ringVerts[k * 2 + 1] = hand.pointerY + sin(ang) * radius
            }
            val ringBuf = toFloatBuffer(ringVerts)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, ringBuf)
            GLES30.glLineWidth(5f)
            if (hand.isPinching) {
                GLES30.glUniform4f(uCol, 0.2f, 1.0f, 0.45f, 0.95f)
            } else {
                GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 0.95f)
            }
            GLES30.glDrawArrays(GLES30.GL_LINE_LOOP, 0, ringSteps)

            // Center dot of mouse cursor
            val dotBuf = toFloatBuffer(floatArrayOf(hand.pointerX, hand.pointerY))
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, dotBuf)
            GLES30.glDrawArrays(GLES30.GL_POINTS, 0, 1)

            GLES30.glDisableVertexAttribArray(0)
        }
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
            setOnFrameAvailableListener { frameAvailable = true }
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
                vec2 d = vUV - vec2(0.5);
                float vig = smoothstep(0.75, 0.42, length(d));
                fragColor = vec4(texture(uCamTex, vUV).rgb, 0.85 * vig);
            }
        """.trimIndent()
        cameraProgram = buildProgram(vs, fs)

        val quad = floatArrayOf(
            -1f,  1f, 0.05f, 0.0f,
            -1f, -1f, 0.05f, 1.0f,
             1f,  1f, 0.95f, 0.0f,
             1f, -1f, 0.95f, 1.0f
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

    private fun initEnvironment() {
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

        val lines = mutableListOf<Float>()
        val size = 14
        val y = -1.4f
        for (i in -size..size) {
            val f = i.toFloat()
            lines.addAll(listOf(f, y, -size.toFloat(), f, y, size.toFloat()))
            lines.addAll(listOf(-size.toFloat(), y, f, size.toFloat(), y, f))
        }
        val ringSteps = 48
        val radius = 10f
        for (i in 0 until ringSteps) {
            val a1 = (2.0 * Math.PI * i / ringSteps).toFloat()
            val a2 = (2.0 * Math.PI * (i + 1) / ringSteps).toFloat()
            lines.addAll(listOf(cos(a1) * radius, 0f, sin(a1) * radius, cos(a2) * radius, 0f, sin(a2) * radius))
        }
        envGridCount = lines.size / 3

        val rnd = Random(42)
        val starCount = 350
        for (s in 0 until starCount) {
            val theta = rnd.nextFloat() * 2f * Math.PI.toFloat()
            val phi = (rnd.nextFloat() - 0.2f) * Math.PI.toFloat() * 0.6f
            val r = 18f
            lines.addAll(listOf(
                r * cos(phi) * cos(theta),
                r * sin(phi),
                r * cos(phi) * sin(theta)
            ))
        }
        envStarCount = starCount
        envBuffer = toFloatBuffer(lines.toFloatArray())
    }

    private fun drawEnvironment(mvp: FloatArray) {
        GLES30.glUseProgram(envProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(envProgram, "uMVP"), 1, false, mvp, 0)
        val buf = envBuffer ?: return
        buf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, buf)

        GLES30.glUniform4f(GLES30.glGetUniformLocation(envProgram, "uColor"), 0.22f, 0.68f, 0.98f, 0.48f)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, envGridCount)

        GLES30.glUniform4f(GLES30.glGetUniformLocation(envProgram, "uColor"), 0.75f, 0.92f, 1.0f, 0.8f)
        GLES30.glDrawArrays(GLES30.GL_POINTS, envGridCount, envStarCount)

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

    private fun drawTexturedQuad(mvp: FloatArray, texId: Int, cx: Float, cy: Float, cz: Float, w: Float, h: Float) {
        val hw = w * 0.5f
        val hh = h * 0.5f
        val quad = floatArrayOf(
            cx - hw, cy + hh, cz, 0f, 0f,
            cx - hw, cy - hh, cz, 0f, 1f,
            cx + hw, cy + hh, cz, 1f, 0f,
            cx + hw, cy - hh, cz, 1f, 1f
        )
        val buf = toFloatBuffer(quad)
        GLES30.glUseProgram(quadProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(quadProgram, "uMVP"), 1, false, mvp, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)

        buf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, buf)
        buf.position(3)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, buf)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun initOverlayProgram() {
        val vs = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                gl_PointSize = 14.0;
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

    private fun toFloatBuffer(arr: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(arr.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(arr)
                position(0)
            }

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
