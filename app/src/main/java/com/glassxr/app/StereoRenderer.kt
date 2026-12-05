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

class StereoRenderer(
    private val context: Context,
    private val onCameraSurfaceReady: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer {

    @Volatile
    var cameraSummary: String = "Opening Ultrawide..."

    private val rawHeadMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    @Volatile
    private var displayRotation = Surface.ROTATION_90
    private var yawOffsetDeg = 0f
    private var pendingRecenter = false

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    private var surfaceWidth = 1
    private var surfaceHeight = 1

    private var frameCount = 0
    private var lastFpsTime = System.nanoTime()
    @Volatile
    private var currentFps = 0

    // Camera Passthrough
    private var cameraTextureId = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraProgram = 0
    private var cameraQuadBuffer: FloatBuffer? = null
    @Volatile
    private var frameAvailable = false

    // 3D Environment Grid + Horizon
    private var gridProgram = 0
    private var gridBuffer: FloatBuffer? = null
    private var gridVertexCount = 0

    // Glassmorphic HUD
    private var hudProgram = 0
    private var hudTextureId = 0
    private var hudQuadBuffer: FloatBuffer? = null
    private var lastHudUpdate = 0L

    private val hudBitmap = Bitmap.createBitmap(760, 280, Bitmap.Config.ARGB_8888)
    private val hudCanvas = Canvas(hudBitmap)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 18, 28, 48)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.argb(200, 120, 220, 255)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(110, 235, 255)
        textSize = 34f
        isFakeBoldText = true
    }

    fun updateHeadRotation(matrix: FloatArray, rotation: Int) {
        synchronized(rawHeadMatrix) {
            System.arraycopy(matrix, 0, rawHeadMatrix, 0, 16)
            displayRotation = rotation
        }
    }

    fun recenterYaw() {
        pendingRecenter = true
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.02f, 0.04f, 0.08f, 1.0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        initCameraPassthrough()
        initGridEnvironment()
        initHud()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        val eyeWidth = width / 2f
        val aspect = eyeWidth / height.toFloat().coerceAtLeast(1f)
        Matrix.perspectiveM(projMatrix, 0, 78f, aspect, 0.05f, 100f)
    }

    override fun onDrawFrame(gl: GL10?) {
        frameCount++
        val now = System.nanoTime()
        if (now - lastFpsTime >= 1_000_000_000L) {
            currentFps = frameCount
            frameCount = 0
            lastFpsTime = now
        }

        if (frameAvailable) {
            cameraSurfaceTexture?.updateTexImage()
            frameAvailable = false
        }

        if (now - lastHudUpdate >= 200_000_000L) {
            updateHudTexture()
            lastHudUpdate = now
        }

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val sensorWorldToDevice = FloatArray(16)
        val rot: Int
        synchronized(rawHeadMatrix) {
            // getRotationMatrixFromVector is row-major; OpenGL column-major reads it as R^T (World -> Device)
            System.arraycopy(rawHeadMatrix, 0, sensorWorldToDevice, 0, 16)
            rot = displayRotation
        }

        // Step 1: Convert OpenGL World (Y-up, -Z-forward) -> Android Sensor World (Z-up, Y-forward)
        val glWorldToSensorWorld = FloatArray(16)
        Matrix.setIdentityM(glWorldToSensorWorld, 0)
        Matrix.rotateM(glWorldToSensorWorld, 0, 90f, 1f, 0f, 0f)

        // Step 2: Convert Portrait Device -> Landscape Eye Camera
        val deviceToGlCam = FloatArray(16)
        Matrix.setIdentityM(deviceToGlCam, 0)
        val zAngle = if (rot == Surface.ROTATION_270) -90f else 90f
        Matrix.rotateM(deviceToGlCam, 0, zAngle, 0f, 0f, 1f)

        val temp = FloatArray(16)
        val headView = FloatArray(16)
        Matrix.multiplyMM(temp, 0, sensorWorldToDevice, 0, glWorldToSensorWorld, 0)
        Matrix.multiplyMM(headView, 0, deviceToGlCam, 0, temp, 0)

        if (pendingRecenter) {
            // Compute current yaw from forward vector (-Z column in world)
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

        val halfW = surfaceWidth / 2
        val ipdHalf = 0.032f

        for (eye in 0..1) {
            GLES30.glViewport(eye * halfW, 0, halfW, surfaceHeight)

            // Draw Ultrawide Camera Passthrough locked to head (acts as real-world background)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            drawCameraBackground(eye)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)

            val eyeOffset = if (eye == 0) ipdHalf else -ipdHalf
            val eyeTrans = FloatArray(16)
            Matrix.setIdentityM(eyeTrans, 0)
            Matrix.translateM(eyeTrans, 0, eyeOffset, 0f, 0f)

            Matrix.multiplyMM(viewMatrix, 0, eyeTrans, 0, finalHead, 0)
            Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)

            drawGridEnvironment(mvpMatrix)
            drawHud(mvpMatrix)
        }
    }

    private fun initCameraPassthrough() {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        cameraTextureId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        cameraSurfaceTexture = SurfaceTexture(cameraTextureId).apply {
            setOnFrameAvailableListener {
                frameAvailable = true
            }
        }
        onCameraSurfaceReady(cameraSurfaceTexture!!)

        val vs = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUV;
            out vec2 vUV;
            void main() {
                vUV = aUV;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """.trimIndent()
        val fs = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES uCamTex;
            in vec2 vUV;
            out vec4 fragColor;
            void main() {
                // Slight radial vignette so passthrough blends smoothly into the 3D space
                vec2 d = vUV - vec2(0.5);
                float vig = smoothstep(0.75, 0.42, length(d));
                vec3 col = texture(uCamTex, vUV).rgb;
                fragColor = vec4(col, 0.88 * vig);
            }
        """.trimIndent()
        cameraProgram = buildProgram(vs, fs)

        // Full-eye quad with 16:9 aspect crop centered
        val quad = floatArrayOf(
            -1f,  1f, 0.05f, 0.0f,
            -1f, -1f, 0.05f, 1.0f,
             1f,  1f, 0.95f, 0.0f,
             1f, -1f, 0.95f, 1.0f
        )
        cameraQuadBuffer = ByteBuffer.allocateDirect(quad.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quad)
                position(0)
            }
    }

    private fun drawCameraBackground(eye: Int) {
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

    private fun initGridEnvironment() {
        val vs = """
            #version 300 es
            uniform mat4 uMVP;
            layout(location = 0) in vec3 aPos;
            void main() {
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """.trimIndent()
        val fs = """
            #version 300 es
            precision mediump float;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(0.22, 0.68, 0.98, 0.55);
            }
        """.trimIndent()
        gridProgram = buildProgram(vs, fs)

        val lines = mutableListOf<Float>()
        val size = 14
        val y = -1.4f
        for (i in -size..size) {
            val f = i.toFloat()
            lines.addAll(listOf(f, y, -size.toFloat(), f, y, size.toFloat()))
            lines.addAll(listOf(-size.toFloat(), y, f, size.toFloat(), y, f))
        }
        // Add subtle 360-degree horizon ring at eye level
        val ringSteps = 48
        val radius = 10f
        for (i in 0 until ringSteps) {
            val a1 = (2.0 * Math.PI * i / ringSteps).toFloat()
            val a2 = (2.0 * Math.PI * (i + 1) / ringSteps).toFloat()
            lines.addAll(listOf(cos(a1) * radius, 0f, sin(a1) * radius, cos(a2) * radius, 0f, sin(a2) * radius))
        }
        gridVertexCount = lines.size / 3
        gridBuffer = ByteBuffer.allocateDirect(lines.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(lines.toFloatArray())
                position(0)
            }
    }

    private fun drawGridEnvironment(mvp: FloatArray) {
        GLES30.glUseProgram(gridProgram)
        val uMvp = GLES30.glGetUniformLocation(gridProgram, "uMVP")
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, gridBuffer)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, gridVertexCount)
        GLES30.glDisableVertexAttribArray(0)
    }

    private fun initHud() {
        val vs = """
            #version 300 es
            uniform mat4 uMVP;
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec2 aUV;
            out vec2 vUV;
            void main() {
                vUV = aUV;
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """.trimIndent()
        val fs = """
            #version 300 es
            precision mediump float;
            uniform sampler2D uTex;
            in vec2 vUV;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uTex, vUV);
            }
        """.trimIndent()
        hudProgram = buildProgram(vs, fs)

        val quad = floatArrayOf(
            -0.85f,  0.42f, -2.1f, 0f, 0f,
            -0.85f, -0.30f, -2.1f, 0f, 1f,
             0.85f,  0.42f, -2.1f, 1f, 0f,
             0.85f, -0.30f, -2.1f, 1f, 1f
        )
        hudQuadBuffer = ByteBuffer.allocateDirect(quad.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quad)
                position(0)
            }

        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        hudTextureId = tex[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hudTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        updateHudTexture()
    }

    private fun updateHudTexture() {
        hudBitmap.eraseColor(Color.TRANSPARENT)
        val rect = RectF(8f, 8f, 752f, 272f)
        hudCanvas.drawRoundRect(rect, 28f, 28f, bgPaint)
        hudCanvas.drawRoundRect(rect, 28f, 28f, borderPaint)

        hudCanvas.drawText("GlassXR - Phase 2 (Ultrawide + Gyro Fixed)", 32f, 60f, accentPaint)
        hudCanvas.drawText("FPS: $currentFps Hz  |  Tap screen to Recenter", 32f, 114f, textPaint)
        hudCanvas.drawText("Camera: $cameraSummary", 32f, 164f, textPaint)
        hudCanvas.drawText("3DoF Horizon & Glass Environment Active", 32f, 214f, textPaint)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hudTextureId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, hudBitmap, 0)
    }

    private fun drawHud(mvp: FloatArray) {
        GLES30.glUseProgram(hudProgram)
        val uMvp = GLES30.glGetUniformLocation(hudProgram, "uMVP")
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hudTextureId)

        val buf = hudQuadBuffer ?: return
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

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        return GLES30.glCreateProgram().also {
            GLES30.glAttachShader(it, vs)
            GLES30.glAttachShader(it, fs)
            GLES30.glLinkProgram(it)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        return GLES30.glCreateShader(type).also {
            GLES30.glShaderSource(it, src)
            GLES30.glCompileShader(it)
        }
    }
}
