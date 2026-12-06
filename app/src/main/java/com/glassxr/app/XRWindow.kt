package com.glassxr.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.opengl.Matrix

enum class AppType {
    BROWSER,
    NOTES,
    CALCULATOR,
    CLOCK,
    MUSIC,
    GALLERY_3D,
    KEYBOARD,
    SETTINGS
}

class XRWindow(
    val id: AppType,
    val title: String,
    var yawDeg: Float,
    var pitchDeg: Float,
    var distance: Float,
    var width: Float,
    var height: Float,
    val bmpWidth: Int = 860,
    val bmpHeight: Int = 620
) {
    var isVisible = false
    var isMinimized = false
    var isMaximized = false

    var hoveredZone: String = "NONE"   // NONE, DRAG, RESIZE_R, RESIZE_L, MAX, CLOSE, CONTENT
    var activeZone: String = "NONE"    // NONE, DRAG, RESIZE_R, RESIZE_L
    var hoverU: Float = -1f
    var hoverV: Float = -1f
    var glassOpacity: Float = 0.84f

    private var savedYaw = yawDeg
    private var savedPitch = pitchDeg
    private var savedW = width
    private var savedH = height

    val modelMatrix = FloatArray(16)
    val invModelMatrix = FloatArray(16)

    val bitmap: Bitmap = Bitmap.createBitmap(bmpWidth, bmpHeight, Bitmap.Config.ARGB_8888)
    val canvas: Canvas = Canvas(bitmap)
    var textureId = 0
    var needsUpload = true

    val glassMarginX = 18f
    val glassTopPx = 14f
    val glassBottomPx = bmpHeight - 78f
    val glassCornerR = 46f
    val contentTopPx = 28f
    val contentBottomPx = glassBottomPx - 18f

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 0, 0, 0)
    }
    private val glassFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val topSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, glassTopPx, 0f, glassTopPx + 140f,
            Color.argb(56, 255, 255, 255),
            Color.argb(0, 255, 255, 255),
            Shader.TileMode.CLAMP
        )
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val gazeLightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 24f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(232, 10, 132, 255)
    }
    private val badgeTxtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 21f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val resizeArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    fun updateTransform() {
        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.rotateM(modelMatrix, 0, -yawDeg, 0f, 1f, 0f)
        Matrix.rotateM(modelMatrix, 0, pitchDeg, 1f, 0f, 0f)
        Matrix.translateM(modelMatrix, 0, 0f, 0f, -distance)
        Matrix.invertM(invModelMatrix, 0, modelMatrix, 0)
    }

    fun toggleMaximize(currentHeadYaw: Float) {
        if (!isMaximized) {
            savedYaw = yawDeg; savedPitch = pitchDeg; savedW = width; savedH = height
            yawDeg = currentHeadYaw; pitchDeg = 3f; width = 3.5f; height = 2.4f
            isMaximized = true
        } else {
            yawDeg = savedYaw; pitchDeg = savedPitch; width = savedW; height = savedH
            isMaximized = false
        }
        needsUpload = true
    }

    fun drawGlassFrame() {
        bitmap.eraseColor(Color.TRANSPARENT)

        // 0. Subtle ambient depth drop shadow
        val shadowRect = RectF(glassMarginX - 4f, glassTopPx + 6f, bmpWidth - glassMarginX + 4f, glassBottomPx + 10f)
        canvas.drawRoundRect(shadowRect, glassCornerR + 2f, glassCornerR + 2f, shadowPaint)

        // 1. Main visionOS Smoked Frosted Glass Panel
        val aTop = (230 * glassOpacity).toInt().coerceIn(90, 245)
        val aBot = (212 * glassOpacity).toInt().coerceIn(80, 235)
        glassFillPaint.shader = LinearGradient(
            0f, glassTopPx, 0f, glassBottomPx,
            Color.argb(aTop, 46, 50, 58),
            Color.argb(aBot, 26, 29, 36),
            Shader.TileMode.CLAMP
        )
        val glassRect = RectF(glassMarginX, glassTopPx, bmpWidth - glassMarginX, glassBottomPx)
        canvas.drawRoundRect(glassRect, glassCornerR, glassCornerR, glassFillPaint)
        canvas.drawRoundRect(glassRect, glassCornerR, glassCornerR, topSheenPaint)

        // 2. Dynamic visionOS Gaze Specular Highlight (soft light follows where you look!)
        if (hoveredZone != "NONE" && hoverU in 0f..1f && hoverV in 0f..1f) {
            val gx = hoverU * bmpWidth
            val gy = hoverV * bmpHeight
            if (gy <= glassBottomPx) {
                gazeLightPaint.shader = RadialGradient(
                    gx, gy, 150f,
                    Color.argb(38, 255, 255, 255),
                    Color.argb(0, 255, 255, 255),
                    Shader.TileMode.CLAMP
                )
                canvas.save()
                val clip = android.graphics.Path().apply { addRoundRect(glassRect, glassCornerR, glassCornerR, android.graphics.Path.Direction.CW) }
                canvas.clipPath(clip)
                canvas.drawCircle(gx, gy, 150f, gazeLightPaint)
                canvas.restore()
            }
        }

        // 3. Specular frosted rim highlight
        rimPaint.strokeWidth = if (activeZone != "NONE") 5.5f else 2.6f
        rimPaint.color = when {
            activeZone != "NONE" -> Color.argb(245, 10, 132, 255)
            hoveredZone != "NONE" -> Color.argb(190, 255, 255, 255)
            else -> Color.argb(110, 255, 255, 255)
        }
        canvas.drawRoundRect(glassRect, glassCornerR, glassCornerR, rimPaint)

        // 4. Dual visionOS Curved Corner Resize Arcs (bottom-right AND bottom-left)
        val arcR = 54f
        // Bottom-Right Arc
        val arcRight = RectF(
            bmpWidth - glassMarginX - arcR * 2f + 10f,
            glassBottomPx - arcR * 2f + 10f,
            bmpWidth - glassMarginX + 10f,
            glassBottomPx + 10f
        )
        resizeArcPaint.strokeWidth = when {
            activeZone == "RESIZE_R" -> 12f
            hoveredZone == "RESIZE_R" -> 10f
            else -> 5.5f
        }
        resizeArcPaint.color = when {
            activeZone == "RESIZE_R" -> Color.argb(255, 10, 132, 255)
            hoveredZone == "RESIZE_R" -> Color.argb(255, 255, 255, 255)
            else -> Color.argb(125, 235, 240, 250)
        }
        canvas.drawArc(arcRight, 12f, 66f, false, resizeArcPaint)

        // Bottom-Left Arc
        val arcLeft = RectF(
            glassMarginX - 10f,
            glassBottomPx - arcR * 2f + 10f,
            glassMarginX + arcR * 2f - 10f,
            glassBottomPx + 10f
        )
        resizeArcPaint.strokeWidth = when {
            activeZone == "RESIZE_L" -> 12f
            hoveredZone == "RESIZE_L" -> 10f
            else -> 5.5f
        }
        resizeArcPaint.color = when {
            activeZone == "RESIZE_L" -> Color.argb(255, 10, 132, 255)
            hoveredZone == "RESIZE_L" -> Color.argb(255, 255, 255, 255)
            else -> Color.argb(125, 235, 240, 250)
        }
        canvas.drawArc(arcLeft, 102f, 66f, false, resizeArcPaint)

        // 5. Authentic Apple visionOS Floating Window Bar underneath the window
        val barCenterY = bmpHeight - 33f
        val cx = bmpWidth * 0.5f

        val closeX = cx - 160f
        val closeR = if (hoveredZone == "CLOSE") 25f else 21f
        circlePaint.color = if (hoveredZone == "CLOSE") Color.argb(245, 255, 69, 58) else Color.argb(175, 215, 220, 230)
        canvas.drawCircle(closeX, barCenterY, closeR, circlePaint)
        iconPaint.color = if (hoveredZone == "CLOSE") Color.WHITE else Color.rgb(35, 38, 45)
        canvas.drawText("×", closeX, barCenterY + 9f, iconPaint)

        val pillHalfW = if (hoveredZone == "DRAG" || activeZone == "DRAG") 118f else 104f
        val pillHalfH = if (hoveredZone == "DRAG" || activeZone == "DRAG") 12f else 9f
        pillPaint.color = when {
            activeZone == "DRAG" -> Color.argb(255, 10, 132, 255)
            hoveredZone == "DRAG" -> Color.argb(255, 255, 255, 255)
            else -> Color.argb(185, 230, 235, 245)
        }
        val pillRect = RectF(cx - pillHalfW, barCenterY - pillHalfH, cx + pillHalfW, barCenterY + pillHalfH)
        canvas.drawRoundRect(pillRect, pillHalfH, pillHalfH, pillPaint)

        val maxX = cx + 160f
        val maxR = if (hoveredZone == "MAX") 25f else 21f
        circlePaint.color = if (hoveredZone == "MAX") Color.argb(245, 255, 255, 255) else Color.argb(175, 215, 220, 230)
        canvas.drawCircle(maxX, barCenterY, maxR, circlePaint)
        iconPaint.color = Color.rgb(35, 38, 45)
        canvas.drawText(if (isMaximized) "⤡" else "⤢", maxX, barCenterY + 8f, iconPaint)

        if (activeZone != "NONE") {
            val label = if (activeZone == "DRAG") "Moving · Push/Pull Hand for Depth" else "Resizing Window"
            val bw = 350f
            val badgeRect = RectF(cx - bw * 0.5f, glassTopPx + 14f, cx + bw * 0.5f, glassTopPx + 52f)
            canvas.drawRoundRect(badgeRect, 19f, 19f, badgeBgPaint)
            canvas.drawText(label, cx, glassTopPx + 40f, badgeTxtPaint)
        }
    }

    fun hitTestAction(u: Float, v: Float): String {
        val px = u * bmpWidth
        val py = v * bmpHeight
        val cx = bmpWidth * 0.5f

        if (py >= glassBottomPx - 4f) {
            if (px in (cx - 200f)..(cx - 120f)) return "CLOSE"
            if (px in (cx - 120f)..(cx + 120f)) return "DRAG"
            if (px in (cx + 120f)..(cx + 200f)) return "MAX"
            return "NONE"
        }
        if (px >= bmpWidth - 108f && py >= glassBottomPx - 100f) return "RESIZE_R"
        if (px <= 108f && py >= glassBottomPx - 100f) return "RESIZE_L"
        return "CONTENT"
    }
}
