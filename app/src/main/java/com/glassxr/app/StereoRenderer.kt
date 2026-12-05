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
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class StereoRenderer(
    private val context: Context,
    private val onCameraSurfaceReady: (SurfaceTexture) -> Unit,
    private val onWebAction: (String, Float, Float, String) -> Unit
) : GLSurfaceView.Renderer {

    private val rawHeadMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    @Volatile
    private var displayRotation = Surface.ROTATION_90
    private var yawOffsetDeg = 0f
    private var pendingRecenter = false

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val viewProjMatrix = FloatArray(16)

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

    // 3D Models
    private val model3D = Model3DRenderer()

    // Windows
    private val calcLogic = CalculatorLogic()
    private val browserOverlay = BrowserOverlayRenderer()
    private val galleryOverlay = Gallery3DOverlayRenderer(model3D)
    private var typedBuffer = ""
    private val keyboardLogic = KeyboardLogic { key -> handleVirtualKey(key) }

    private val windows = listOf(
        XRWindow(AppType.BROWSER, "GlassBrowser", -0.65f, 0.25f, -2.0f, 1.35f, 0.92f).apply { isVisible = true },
        XRWindow(AppType.CALCULATOR, "Calculator", 0.72f, 0.22f, -1.95f, 0.78f, 0.95f).apply { isVisible = true },
        XRWindow(AppType.KEYBOARD, "Keyboard", 0.0f, -0.52f, -1.75f, 1.35f, 0.62f).apply { isVisible = false },
        XRWindow(AppType.GALLERY_3D, "3D Spatial Gallery", 0.0f, -0.45f, -2.1f, 0.95f, 0.56f).apply { isVisible = false }
    )

    // Movable & Resizable Floating Taskbar
    private var taskbarVisible = true
    private var taskbarX = 0f
    private var taskbarY = -0.82f
    private var taskbarZ = -1.75f
    private var taskbarScale = 1.0f
    private val taskbarBitmap = Bitmap.createBitmap(780, 120, Bitmap.Config.ARGB_8888)
    private val taskbarCanvas = Canvas(taskbarBitmap)
    private var taskbarTexId = 0
    private var taskbarDirty = true

    // Hands state
    @Volatile
    private var latestHands: List<TrackedHand> = emptyList()
    private var draggingWindow: XRWindow? = null
    private var dragMode = "NONE" // DRAG, RESIZE, TASKBAR
    private var wasPinching = false

    @Volatile
    private var webBitmapCopy: Bitmap? = null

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
        // Tapping bottom edge toggles taskbar; tapping center recenters view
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

        for (w in windows) {
            w.textureId = createTexture()
        }
        taskbarTexId = createTexture()

        // Initial render of window contents
        calcLogic.render(windows.first { it.id == AppType.CALCULATOR })
        keyboardLogic.render(windows.first { it.id == AppType.KEYBOARD })
        browserOverlay.render(windows.first { it.id == AppType.BROWSER }, webBitmapCopy)
        galleryOverlay.render(windows.first { it.id == AppType.GALLERY_3D })
        renderTaskbarBitmap()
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

        model3D.step(dt)
        processHandInteractions()

        if (taskbarDirty) {
            renderTaskbarBitmap()
            taskbarDirty = false
        }

        for (w in windows) {
            if (w.needsUpload) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, w.textureId)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, w.bitmap, 0)
                w.needsUpload = false
            }
        }

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val headView = computeHeadViewMatrix()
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

            Matrix.multiplyMM(viewMatrix, 0, eyeTrans, 0, headView, 0)
            Matrix.multiplyMM(viewProjMatrix, 0, projMatrix, 0, viewMatrix, 0)

            drawEnvironment(viewProjMatrix)

            // Draw active 3D model if Gallery is open
            val gal = windows.first { it.id == AppType.GALLERY_3D }
            if (gal.isVisible && !gal.isMinimized) {
                model3D.draw(viewProjMatrix, gal.x, gal.y + 0.65f, gal.z + 0.1f)
            }

            // Draw visible Windows
            for (w in windows) {
                if (w.isVisible && !w.isMinimized) {
                    drawTexturedQuad(viewProjMatrix, w.textureId, w.x, w.y, w.z, w.width, w.height)
                }
            }

            // Draw Floating Taskbar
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

            // Draw Dual-Hand Pointers & Joints (HUD overlay)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            drawHandOverlays()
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

    private fun processHandInteractions() {
        val hands = latestHands
        val primary = hands.firstOrNull() ?: run {
            wasPinching = false
            draggingWindow = null
            dragMode = "NONE"
            return
        }

        // Project pointer (-1..1) onto approx z = -1.9 plane in front of view
        val targetX = primary.pointerX * 1.45f
        val targetY = primary.pointerY * 0.95f

        if (primary.isPinching) {
            if (!wasPinching) {
                // Check Taskbar first
                if (taskbarVisible) {
                    val tw = 1.35f * taskbarScale
                    val th = 0.22f * taskbarScale
                    if (targetX in (taskbarX - tw / 2)..(taskbarX + tw / 2) &&
                        targetY in (taskbarY - th / 2)..(taskbarY + th / 2)
                    ) {
                        val u = (targetX - (taskbarX - tw / 2)) / tw
                        handleTaskbarClick(u)
                        wasPinching = true
                        return
                    }
                }

                // Check visible Windows (reverse order = top-most first)
                for (w in windows.reversed()) {
                    if (!w.isVisible || w.isMinimized) continue
                    if (targetX in (w.x - w.width / 2)..(w.x + w.width / 2) &&
                        targetY in (w.y - w.height / 2)..(w.y + w.height / 2)
                    ) {
                        val u = (targetX - (w.x - w.width / 2)) / w.width
                        val v = 1f - (targetY - (w.y - w.height / 2)) / w.height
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
                if (dragMode == "DRAG") {
                    w.x = targetX
                    w.y = targetY - w.height * 0.42f
                } else if (dragMode == "RESIZE") {
                    w.width = ((targetX - w.x) * 2f).coerceIn(0.55f, 2.2f)
                    w.height = ((w.y - targetY) * 2f).coerceIn(0.45f, 1.5f)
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
        // 6 buttons across taskbar: Browser, Calc, Keyboard, 3D Gallery, Size-, Size+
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

    private fun drawHandOverlays() {
        val hands = latestHands
        if (hands.isEmpty()) return
        GLES30.glUseProgram(overlayProgram)
        val uCol = GLES30.glGetUniformLocation(overlayProgram, "uColor")

        for (hand in hands) {
            val buf = toFloatBuffer(hand.joints)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, buf)
            if (hand.isRight) {
                GLES30.glUniform4f(uCol, 0.2f, 0.95f, 1.0f, 0.85f)
            } else {
                GLES30.glUniform4f(uCol, 1.0f, 0.45f, 0.85f, 0.85f)
            }
            GLES30.glDrawArrays(GLES30.GL_POINTS, 0, 21)

            // Draw bright cursor at smoothed pointer
            val ptrBuf = toFloatBuffer(floatArrayOf(hand.pointerX, hand.pointerY))
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, ptrBuf)
            if (hand.isPinching) {
                GLES30.glUniform4f(uCol, 0.25f, 1.0f, 0.45f, 1.0f)
            } else {
                GLES30.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, 1.0f)
            }
            GLES30.glDrawArrays(GLES30.GL_POINTS, 0, 1)
            GLES30.glDisableVertexAttribArray(0)
        }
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
