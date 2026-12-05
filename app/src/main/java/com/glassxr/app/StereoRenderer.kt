package com.glassxr.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class StereoRenderer(private val context: Context) : GLSurfaceView.Renderer {

    @Volatile
    var cameraSummary: String = "Scanning cameras..."

    private val headMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    private var surfaceWidth = 1
    private var surfaceHeight = 1

    private var frameCount = 0
    private var lastFpsTime = System.nanoTime()
    @Volatile
    private var currentFps = 0

    private var gridProgram = 0
    private var gridBuffer: FloatBuffer? = null
    private var gridVertexCount = 0

    private var hudProgram = 0
    private var hudTextureId = 0
    private var hudQuadBuffer: FloatBuffer? = null
    private var lastHudUpdate = 0L

    private val hudBitmap = Bitmap.createBitmap(720, 320, Bitmap.Config.ARGB_8888)
    private val hudCanvas = Canvas(hudBitmap)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 22, 34, 56)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.argb(190, 120, 210, 255)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(110, 235, 255)
        textSize = 36f
        isFakeBoldText = true
    }

    fun updateHeadRotation(matrix: FloatArray) {
        synchronized(headMatrix) {
            System.arraycopy(matrix, 0, headMatrix, 0, 16)
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.03f, 0.05f, 0.09f, 1.0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        initGrid()
        initHud()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        val eyeWidth = width / 2f
        val aspect = eyeWidth / height.toFloat().coerceAtLeast(1f)
        Matrix.perspectiveM(projMatrix, 0, 72f, aspect, 0.1f, 100f)
    }

    override fun onDrawFrame(gl: GL10?) {
        frameCount++
        val now = System.nanoTime()
        if (now - lastFpsTime >= 1_000_000_000L) {
            currentFps = frameCount
            frameCount = 0
            lastFpsTime = now
        }

        if (now - lastHudUpdate >= 200_000_000L) {
            updateHudTexture()
            lastHudUpdate = now
        }

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val localHead = FloatArray(16)
        synchronized(headMatrix) {
            System.arraycopy(headMatrix, 0, localHead, 0, 16)
        }

        val halfW = surfaceWidth / 2
        val ipdHalf = 0.032f

        for (eye in 0..1) {
            GLES30.glViewport(eye * halfW, 0, halfW, surfaceHeight)
            val eyeOffset = if (eye == 0) ipdHalf else -ipdHalf

            Matrix.setIdentityM(viewMatrix, 0)
            Matrix.translateM(viewMatrix, 0, eyeOffset, 0f, 0f)
            val transposedHead = FloatArray(16)
            Matrix.transposeM(transposedHead, 0, localHead, 0)
            val combined = FloatArray(16)
            Matrix.multiplyMM(combined, 0, viewMatrix, 0, transposedHead, 0)
            Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, combined, 0)

            drawGrid(mvpMatrix)
            drawHud(mvpMatrix)
        }
    }

    private fun initGrid() {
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
                fragColor = vec4(0.18, 0.55, 0.85, 0.45);
            }
        """.trimIndent()
        gridProgram = buildProgram(vs, fs)

        val lines = mutableListOf<Float>()
        val size = 12
        val y = -1.4f
        for (i in -size..size) {
            val f = i.toFloat()
            lines.addAll(listOf(f, y, -size.toFloat(), f, y, size.toFloat()))
            lines.addAll(listOf(-size.toFloat(), y, f, size.toFloat(), y, f))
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

    private fun drawGrid(mvp: FloatArray) {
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
            -0.9f,  0.45f, -2.2f, 0f, 0f,
            -0.9f, -0.35f, -2.2f, 0f, 1f,
             0.9f,  0.45f, -2.2f, 1f, 0f,
             0.9f, -0.35f, -2.2f, 1f, 1f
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
        val rect = RectF(8f, 8f, 712f, 312f)
        hudCanvas.drawRoundRect(rect, 28f, 28f, bgPaint)
        hudCanvas.drawRoundRect(rect, 28f, 28f, borderPaint)

        hudCanvas.drawText("GlassXR - Phase 1 (Galaxy A55 Test)", 32f, 64f, accentPaint)
        hudCanvas.drawText("FPS: $currentFps Hz", 32f, 120f, textPaint)
        hudCanvas.drawText("Head Tracking: 3DoF Gyro Active", 32f, 168f, textPaint)

        val camLines = cameraSummary.chunked(46)
        var y = 220f
        for (line in camLines.take(2)) {
            hudCanvas.drawText(line, 32f, y, textPaint)
            y += 38f
        }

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
