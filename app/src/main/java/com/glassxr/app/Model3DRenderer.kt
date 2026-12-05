package com.glassxr.app

import android.opengl.GLES30
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class Model3DRenderer {

    private var program = 0
    private val modelMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    private data class Mesh(val buffer: FloatBuffer, val vertexCount: Int, val mode: Int)
    private val meshes = mutableListOf<Mesh>()

    val modelNames = listOf(
        "1. Planet & Orbit Rings",
        "2. Holographic Crystal",
        "3. DNA Double Helix",
        "4. Sci-Fi Torus Reactor",
        "5. 3D Mountain Terrain"
    )

    var activeModelIndex = 0
    var autoRotate = true
    var rotationY = 0f
    var rotationX = 12f
    var modelScale = 1.0f

    fun init() {
        val vs = """
            #version 300 es
            uniform mat4 uMVP;
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aCol;
            out vec3 vCol;
            void main() {
                vCol = aCol;
                gl_Position = uMVP * vec4(aPos, 1.0);
                gl_PointSize = 6.0;
            }
        """.trimIndent()

        val fs = """
            #version 300 es
            precision mediump float;
            in vec3 vCol;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(vCol, 0.92);
            }
        """.trimIndent()

        val vsId = GLES30.glCreateShader(GLES30.GL_VERTEX_SHADER).also {
            GLES30.glShaderSource(it, vs)
            GLES30.glCompileShader(it)
        }
        val fsId = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER).also {
            GLES30.glShaderSource(it, fs)
            GLES30.glCompileShader(it)
        }
        program = GLES30.glCreateProgram().also {
            GLES30.glAttachShader(it, vsId)
            GLES30.glAttachShader(it, fsId)
            GLES30.glLinkProgram(it)
        }

        meshes.clear()
        meshes.add(buildPlanetMesh())
        meshes.add(buildCrystalMesh())
        meshes.add(buildDnaMesh())
        meshes.add(buildTorusMesh())
        meshes.add(buildTerrainMesh())
    }

    fun step(dtSec: Float) {
        if (autoRotate) {
            rotationY = (rotationY + dtSec * 38f) % 360f
        }
    }

    fun draw(viewProj: FloatArray, cx: Float, cy: Float, cz: Float) {
        val mesh = meshes.getOrNull(activeModelIndex) ?: return
        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.translateM(modelMatrix, 0, cx, cy, cz)
        Matrix.rotateM(modelMatrix, 0, rotationY, 0f, 1f, 0f)
        Matrix.rotateM(modelMatrix, 0, rotationX, 1f, 0f, 0f)
        Matrix.scaleM(modelMatrix, 0, modelScale, modelScale, modelScale)
        Matrix.multiplyMM(mvpMatrix, 0, viewProj, 0, modelMatrix, 0)

        GLES30.glUseProgram(program)
        val uMvp = GLES30.glGetUniformLocation(program, "uMVP")
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvpMatrix, 0)

        val buf = mesh.buffer
        buf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 24, buf)
        buf.position(3)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 24, buf)

        GLES30.glDrawArrays(mesh.mode, 0, mesh.vertexCount)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun toMesh(data: List<Float>, mode: Int): Mesh {
        val buf = ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data.toFloatArray())
                position(0)
            }
        return Mesh(buf, data.size / 6, mode)
    }

    private fun buildPlanetMesh(): Mesh {
        val v = mutableListOf<Float>()
        val stacks = 14
        val slices = 22
        val r = 0.24f
        for (i in 0 until stacks) {
            val p1 = PI * i / stacks - PI / 2
            val p2 = PI * (i + 1) / stacks - PI / 2
            for (j in 0 until slices) {
                val t1 = 2 * PI * j / slices
                val t2 = 2 * PI * (j + 1) / slices
                val x1 = (r * cos(p1) * cos(t1)).toFloat()
                val y1 = (r * sin(p1)).toFloat()
                val z1 = (r * cos(p1) * sin(t1)).toFloat()

                val x2 = (r * cos(p2) * cos(t1)).toFloat()
                val y2 = (r * sin(p2)).toFloat()
                val z2 = (r * cos(p2) * sin(t1)).toFloat()

                val x3 = (r * cos(p1) * cos(t2)).toFloat()
                val y3 = (r * sin(p1)).toFloat()
                val z3 = (r * cos(p1) * sin(t2)).toFloat()

                val cR = 0.2f + 0.5f * ((y1 + r) / (2 * r))
                val cG = 0.65f
                val cB = 1.0f
                v.addAll(listOf(x1, y1, z1, cR, cG, cB, x2, y2, z2, cR, cG, cB))
                v.addAll(listOf(x1, y1, z1, cR, cG, cB, x3, y3, z3, cR, cG, cB))
            }
        }
        // Orbit rings
        for (ring in 0..1) {
            val rr = 0.34f + ring * 0.08f
            val steps = 48
            for (k in 0 until steps) {
                val a1 = (2 * PI * k / steps).toFloat()
                val a2 = (2 * PI * (k + 1) / steps).toFloat()
                v.addAll(listOf(cos(a1) * rr, 0.03f * ring, sin(a1) * rr, 0.3f, 0.95f, 1.0f))
                v.addAll(listOf(cos(a2) * rr, 0.03f * ring, sin(a2) * rr, 0.3f, 0.95f, 1.0f))
            }
        }
        return toMesh(v, GLES30.GL_LINES)
    }

    private fun buildCrystalMesh(): Mesh {
        val v = mutableListOf<Float>()
        val top = floatArrayOf(0f, 0.34f, 0f)
        val bot = floatArrayOf(0f, -0.34f, 0f)
        val ring = Array(6) { i ->
            val a = (2 * PI * i / 6).toFloat()
            floatArrayOf(cos(a) * 0.22f, 0f, sin(a) * 0.22f)
        }
        fun addTri(a: FloatArray, b: FloatArray, c: FloatArray, r: Float, g: Float, bl: Float) {
            v.addAll(listOf(a[0], a[1], a[2], r, g, bl))
            v.addAll(listOf(b[0], b[1], b[2], r * 0.8f, g * 0.9f, bl))
            v.addAll(listOf(c[0], c[1], c[2], r * 0.6f, g, bl * 0.9f))
        }
        for (i in 0 until 6) {
            val next = (i + 1) % 6
            val shade = 0.4f + 0.1f * i
            addTri(top, ring[i], ring[next], 0.2f * shade, 0.85f, 1.0f)
            addTri(bot, ring[next], ring[i], 0.55f, 0.35f * shade, 0.95f)
        }
        return toMesh(v, GLES30.GL_TRIANGLES)
    }

    private fun buildDnaMesh(): Mesh {
        val v = mutableListOf<Float>()
        val steps = 36
        for (i in 0 until steps) {
            val t = i / steps.toFloat()
            val y = (t - 0.5f) * 0.62f
            val a = (t * 4 * PI).toFloat()
            val r = 0.16f
            val x1 = cos(a) * r
            val z1 = sin(a) * r
            val x2 = -x1
            val z2 = -z1
            // Base pair rung
            v.addAll(listOf(x1, y, z1, 0.2f, 0.95f, 0.8f, x2, y, z2, 0.95f, 0.4f, 0.9f))
            if (i < steps - 1) {
                val tN = (i + 1) / steps.toFloat()
                val yN = (tN - 0.5f) * 0.62f
                val aN = (tN * 4 * PI).toFloat()
                val x1N = cos(aN) * r
                val z1N = sin(aN) * r
                v.addAll(listOf(x1, y, z1, 0.3f, 0.8f, 1.0f, x1N, yN, z1N, 0.3f, 0.8f, 1.0f))
                v.addAll(listOf(x2, y, z2, 1.0f, 0.5f, 0.85f, -x1N, yN, -z1N, 1.0f, 0.5f, 0.85f))
            }
        }
        return toMesh(v, GLES30.GL_LINES)
    }

    private fun buildTorusMesh(): Mesh {
        val v = mutableListOf<Float>()
        val major = 28
        val minor = 14
        val R = 0.22f
        val r = 0.08f
        for (i in 0 until major) {
            val u1 = (2 * PI * i / major).toFloat()
            val u2 = (2 * PI * (i + 1) / major).toFloat()
            for (j in 0 until minor) {
                val v1 = (2 * PI * j / minor).toFloat()
                val v2 = (2 * PI * (j + 1) / minor).toFloat()
                fun pt(u: Float, w: Float) = floatArrayOf(
                    (R + r * cos(w)) * cos(u),
                    r * sin(w),
                    (R + r * cos(w)) * sin(u)
                )
                val p1 = pt(u1, v1)
                val p2 = pt(u2, v1)
                val p3 = pt(u1, v2)
                v.addAll(listOf(p1[0], p1[1], p1[2], 0.2f, 0.9f, 1.0f, p2[0], p2[1], p2[2], 0.2f, 0.9f, 1.0f))
                v.addAll(listOf(p1[0], p1[1], p1[2], 0.6f, 0.4f, 1.0f, p3[0], p3[1], p3[2], 0.6f, 0.4f, 1.0f))
            }
        }
        return toMesh(v, GLES30.GL_LINES)
    }

    private fun buildTerrainMesh(): Mesh {
        val v = mutableListOf<Float>()
        val n = 16
        val span = 0.55f
        fun h(ix: Int, iz: Int): Float {
            val x = (ix - n / 2) * 0.4f
            val z = (iz - n / 2) * 0.4f
            return (sin(x) * cos(z) * 0.14f + cos(x * 1.7f) * 0.05f)
        }
        for (i in 0 until n) {
            for (j in 0 until n) {
                val x1 = (i / n.toFloat() - 0.5f) * span
                val z1 = (j / n.toFloat() - 0.5f) * span
                val y1 = h(i, j)
                val c = ((y1 + 0.2f) / 0.4f).coerceIn(0f, 1f)
                if (i < n - 1) {
                    val x2 = ((i + 1) / n.toFloat() - 0.5f) * span
                    val y2 = h(i + 1, j)
                    v.addAll(listOf(x1, y1, z1, 0.2f, 0.5f + 0.5f * c, 1.0f, x2, y2, z1, 0.2f, 0.5f + 0.5f * c, 1.0f))
                }
                if (j < n - 1) {
                    val z2 = ((j + 1) / n.toFloat() - 0.5f) * span
                    val y3 = h(i, j + 1)
                    v.addAll(listOf(x1, y1, z1, 0.2f, 0.5f + 0.5f * c, 1.0f, x1, y3, z2, 0.2f, 0.5f + 0.5f * c, 1.0f))
                }
            }
        }
        return toMesh(v, GLES30.GL_LINES)
    }
}
