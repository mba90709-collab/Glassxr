package com.glassxr.app

import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

enum class VisionEnvironment(val displayName: String, val skyTop: FloatArray, val skyBot: FloatArray) {
    PASSTHROUGH("Passthrough", floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 0f)),
    MOUNT_HOOD("Mount Hood", floatArrayOf(0.05f, 0.09f, 0.20f), floatArrayOf(0.18f, 0.28f, 0.42f)),
    MOON("The Moon", floatArrayOf(0.01f, 0.01f, 0.03f), floatArrayOf(0.06f, 0.07f, 0.10f)),
    JOSHUA_TREE("Joshua Tree", floatArrayOf(0.18f, 0.10f, 0.24f), floatArrayOf(0.75f, 0.36f, 0.18f)),
    BORA_BORA("Bora Bora", floatArrayOf(0.12f, 0.48f, 0.78f), floatArrayOf(0.45f, 0.80f, 0.90f)),
    DEEP_SPACE("Deep Space", floatArrayOf(0.02f, 0.02f, 0.07f), floatArrayOf(0.08f, 0.04f, 0.16f))
}

class Environments3D {
    private var domeProgram = 0
    private var starProgram = 0
    private var domeBuffer: FloatBuffer? = null
    private var domeVertexCount = 0
    private var terrainBuffer: FloatBuffer? = null
    private var terrainVertexCount = 0
    private var starBuffer: FloatBuffer? = null
    private var starCount = 0

    fun init() {
        val domeVs = """
            #version 300 es
            uniform mat4 uMVP;
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in float aHeight;
            out float vH;
            void main() {
                vH = aHeight;
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """.trimIndent()
        val domeFs = """
            #version 300 es
            precision mediump float;
            uniform vec3 uTopColor;
            uniform vec3 uBotColor;
            uniform float uAlpha;
            in float vH;
            out vec4 fragColor;
            void main() {
                float t = clamp((vH + 0.25) / 1.15, 0.0, 1.0);
                vec3 col = mix(uBotColor, uTopColor, t);
                fragColor = vec4(col, uAlpha);
            }
        """.trimIndent()
        domeProgram = buildProgram(domeVs, domeFs)

        val starVs = """
            #version 300 es
            uniform mat4 uMVP;
            layout(location = 0) in vec3 aPos;
            void main() {
                gl_Position = uMVP * vec4(aPos, 1.0);
                gl_PointSize = 3.2;
            }
        """.trimIndent()
        val starFs = """
            #version 300 es
            precision mediump float;
            uniform vec4 uColor;
            out vec4 fragColor;
            void main() { fragColor = uColor; }
        """.trimIndent()
        starProgram = buildProgram(starVs, starFs)

        buildSkyDome()
        buildHorizonMountains()
        buildStars()
    }

    private fun buildSkyDome() {
        val v = mutableListOf<Float>()
        val stacks = 14
        val slices = 28
        val r = 26f
        for (i in 0 until stacks) {
            val phi1 = -PI / 2.0 + PI * i / stacks
            val phi2 = -PI / 2.0 + PI * (i + 1) / stacks
            for (j in 0 until slices) {
                val t1 = 2.0 * PI * j / slices
                val t2 = 2.0 * PI * (j + 1) / slices

                fun addPt(phi: Double, theta: Double) {
                    val x = (r * cos(phi) * cos(theta)).toFloat()
                    val y = (r * sin(phi)).toFloat()
                    val z = (r * cos(phi) * sin(theta)).toFloat()
                    val h = sin(phi).toFloat()
                    v.add(x); v.add(y); v.add(z); v.add(h)
                }
                addPt(phi1, t1); addPt(phi2, t1); addPt(phi1, t2)
                addPt(phi1, t2); addPt(phi2, t1); addPt(phi2, t2)
            }
        }
        domeVertexCount = v.size / 4
        domeBuffer = toFloatBuffer(v.toFloatArray())
    }

    private fun buildHorizonMountains() {
        val v = mutableListOf<Float>()
        val segs = 72
        val r = 18f
        val baseY = -3.8f
        for (i in 0 until segs) {
            val a1 = (2.0 * PI * i / segs).toFloat()
            val a2 = (2.0 * PI * (i + 1) / segs).toFloat()
            val h1 = (sin(a1 * 3f) * 1.4f + cos(a1 * 7f) * 0.7f + sin(a1 * 13f) * 0.3f).coerceAtLeast(-0.4f)
            val h2 = (sin(a2 * 3f) * 1.4f + cos(a2 * 7f) * 0.7f + sin(a2 * 13f) * 0.3f).coerceAtLeast(-0.4f)
            val x1 = cos(a1) * r; val z1 = sin(a1) * r
            val x2 = cos(a2) * r; val z2 = sin(a2) * r

            // Two triangles forming mountain silhouette band
            v.addAll(listOf(x1, baseY, z1, -0.3f, x1, baseY + 2.6f + h1, z1, 0.35f, x2, baseY, z2, -0.3f))
            v.addAll(listOf(x2, baseY, z2, -0.3f, x1, baseY + 2.6f + h1, z1, 0.35f, x2, baseY + 2.6f + h2, z2, 0.35f))
        }
        terrainVertexCount = v.size / 4
        terrainBuffer = toFloatBuffer(v.toFloatArray())
    }

    private fun buildStars() {
        val pts = mutableListOf<Float>()
        val rnd = Random(99)
        starCount = 650
        for (i in 0 until starCount) {
            val theta = rnd.nextFloat() * 2f * PI.toFloat()
            val phi = (rnd.nextFloat() * 0.85f - 0.05f) * (PI.toFloat() * 0.5f)
            val r = 22f
            pts.add(r * cos(phi) * cos(theta))
            pts.add(r * sin(phi))
            pts.add(r * cos(phi) * sin(theta))
        }
        starBuffer = toFloatBuffer(pts.toFloatArray())
    }

    fun draw(mvp: FloatArray, env: VisionEnvironment, immersion: Float) {
        if (env == VisionEnvironment.PASSTHROUGH || immersion <= 0.01f) return
        val alpha = immersion.coerceIn(0f, 1f)

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)

        // 1. 360° Sky Dome
        GLES30.glUseProgram(domeProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(domeProgram, "uMVP"), 1, false, mvp, 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(domeProgram, "uTopColor"), 1, env.skyTop, 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(domeProgram, "uBotColor"), 1, env.skyBot, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(domeProgram, "uAlpha"), alpha)

        val dBuf = domeBuffer ?: return
        dBuf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 16, dBuf)
        dBuf.position(3)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 1, GLES30.GL_FLOAT, false, 16, dBuf)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, domeVertexCount)

        // 2. Horizon Mountain / Crater / Island Ridge
        if (env != VisionEnvironment.DEEP_SPACE) {
            val ridgeTop = when (env) {
                VisionEnvironment.MOUNT_HOOD -> floatArrayOf(0.24f, 0.30f, 0.42f)
                VisionEnvironment.MOON -> floatArrayOf(0.32f, 0.34f, 0.38f)
                VisionEnvironment.JOSHUA_TREE -> floatArrayOf(0.38f, 0.18f, 0.14f)
                VisionEnvironment.BORA_BORA -> floatArrayOf(0.08f, 0.36f, 0.30f)
                else -> floatArrayOf(0.1f, 0.1f, 0.15f)
            }
            val ridgeBot = when (env) {
                VisionEnvironment.BORA_BORA -> floatArrayOf(0.05f, 0.28f, 0.48f)
                else -> floatArrayOf(0.04f, 0.05f, 0.08f)
            }
            GLES30.glUniform3fv(GLES30.glGetUniformLocation(domeProgram, "uTopColor"), 1, ridgeTop, 0)
            GLES30.glUniform3fv(GLES30.glGetUniformLocation(domeProgram, "uBotColor"), 1, ridgeBot, 0)

            val tBuf = terrainBuffer ?: return
            tBuf.position(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 16, tBuf)
            tBuf.position(3)
            GLES30.glVertexAttribPointer(1, 1, GLES30.GL_FLOAT, false, 16, tBuf)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, terrainVertexCount)
        }
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)

        // 3. Stars for Night/Moon/Space/Mount Hood environments
        if (env == VisionEnvironment.MOUNT_HOOD || env == VisionEnvironment.MOON || env == VisionEnvironment.DEEP_SPACE) {
            GLES30.glUseProgram(starProgram)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(starProgram, "uMVP"), 1, false, mvp, 0)
            GLES30.glUniform4f(GLES30.glGetUniformLocation(starProgram, "uColor"), 0.92f, 0.96f, 1.0f, 0.90f * alpha)
            val sBuf = starBuffer ?: return
            sBuf.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, sBuf)
            GLES30.glDrawArrays(GLES30.GL_POINTS, 0, starCount)
            GLES30.glDisableVertexAttribArray(0)
        }

        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private fun toFloatBuffer(arr: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(arr); position(0)
        }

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
