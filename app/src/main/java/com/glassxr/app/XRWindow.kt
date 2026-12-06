package com.glassxr.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.opengl.Matrix

enum class AppType {
    BROWSER,
    CALCULATOR,
    KEYBOARD,
    GALLERY_3D
}

class XRWindow(
    val id: AppType,
    val title: String,
    var yawDeg: Float,
    var pitchDeg: Float,
    var distance: Float,
    var width: Float,
    var height: Float,
    val bmpWidth: Int = 840,
    val bmpHeight: Int = 600
) {
    var isVisible = false
    var isMinimized = false
    var isMaximized = false

    // Hover & Active visual feedback state
    var hoveredZone: String = "NONE"   // NONE, DRAG, RESIZE, MAX, CLOSE, CONTENT
    var activeZone: String = "NONE"    // NONE, DRAG, RESIZE
    var hoverU: Float = -1f
    var hoverV: Float = -1f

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

    // Layout geometry inside the quad:
    // Top part (0 .. glassBottomPx) = Smoked Frosted Glass Window
    // Gap (glassBottomPx .. barTopPx) = Transparent floating separation
    // Bottom part (barTopPx .. bmpHeight) = Authentic Apple visionOS Floating Window Bar (×  [────────]  ⤢)
    val glassMarginX = 16f
    val glassTopPx = 12f
    val glassBottomPx = bmpHeight - 76f
    val glassCornerR = 44f
    val contentTopPx = 28f
    val contentBottomPx = glassBottomPx - 18f

    private val glassFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, glassTopPx, 0f, glassBottomPx,
            Color.argb(218, 42, 46, 54),
            Color.argb(206, 26, 29, 36),
            Shader.TileMode.CLAMP
        )
    }

    private val topSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, glassTopPx, 0f, glassTopPx + 120f,
            Color.argb(46, 255, 255, 255),
            Color.argb(0, 255, 255, 255),
            Shader.TileMode.CLAMP
        )
    }

    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 10, 132, 255) // Apple System Blue
    }
    private val badgeTxtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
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
            yawDeg = currentHeadYaw; pitchDeg = 3f; width = 3.4f; height = 2.35f
            isMaximized = true
        } else {
            yawDeg = savedYaw; pitchDeg = savedPitch; width = savedW; height = savedH
            isMaximized = false
        }
        needsUpload = true
    }

    fun drawGlassFrame() {
        bitmap.eraseColor(Color.TRANSPARENT)

        // 1. Main visionOS Smoked Frosted Glass Panel
        val glassRect = RectF(glassMarginX, glassTopPx, bmpWidth - glassMarginX, glassBottomPx)
        canvas.drawRoundRect(glassRect, glassCornerR, glassCornerR, glassFillPaint)
        canvas.drawRoundRect(glassRect, glassCornerR, glassCornerR, topSheenPaint)

        // Specular frosted rim highlight
        rimPaint.strokeWidth = if (activeZone != "NONE") 5.5f else 2.5f
        rimPaint.color = when (activeZone) {
            "DRAG", "RESIZE" -> Color.argb(240, 10, 132, 255)
            else -> if (hoveredZone != "NONE") Color.argb(185, 255, 255, 255) else Color.argb(105, 255, 255, 255)
        }
        canvas.drawRoundRect(glassRect, glassCornerR, glassCornerR, rimPaint)

        // 2. Authentic Apple visionOS Bottom-Right Curved Resize Arc
        val arcR = 54f
        val arcRect = RectF(
            bmpWidth - glassMarginX - arcR * 2f + 10f,
            glassBottomPx - arcR * 2f + 10f,
            bmpWidth - glassMarginX + 10f,
            glassBottomPx + 10f
        )
        resizeArcPaint.strokeWidth = when {
            activeZone == "RESIZE" -> 12f
            hoveredZone == "RESIZE" -> 10f
            else -> 6f
        }
        resizeArcPaint.color = when {
            activeZone == "RESIZE" -> Color.argb(255, 10, 132, 255)
            hoveredZone == "RESIZE" -> Color.argb(255, 255, 255, 255)
            else -> Color.argb(140, 235, 240, 250)
        }
        canvas.drawArc(arcRect, 12f, 66f, false, resizeArcPaint)

        // 3. Authentic Apple visionOS Floating Window Bar underneath the window
        val barCenterY = bmpHeight - 32f
        val cx = bmpWidth * 0.5f

        // Close button (left of pill)
        val closeX = cx - 156f
        val closeR = if (hoveredZone == "CLOSE") 25f else 21f
        circlePaint.color = if (hoveredZone == "CLOSE") Color.argb(240, 255, 69, 58) else Color.argb(175, 210, 215, 225)
        canvas.drawCircle(closeX, barCenterY, closeR, circlePaint)
        iconPaint.color = if (hoveredZone == "CLOSE") Color.WHITE else Color.rgb(35, 38, 45)
        canvas.drawText("×", closeX, barCenterY + 9f, iconPaint)

        // Center Grab Bar Pill (visionOS signature handle)
        val pillHalfW = if (hoveredZone == "DRAG" || activeZone == "DRAG") 116f else 102f
        val pillHalfH = if (hoveredZone == "DRAG" || activeZone == "DRAG") 12f else 9f
        pillPaint.color = when {
            activeZone == "DRAG" -> Color.argb(255, 10, 132, 255)
            hoveredZone == "DRAG" -> Color.argb(255, 255, 255, 255)
            else -> Color.argb(180, 230, 235, 245)
        }
        val pillRect = RectF(cx - pillHalfW, barCenterY - pillHalfH, cx + pillHalfW, barCenterY + pillHalfH)
        canvas.drawRoundRect(pillRect, pillHalfH, pillHalfH, pillPaint)

        // Maximize / Cinema toggle button (right of pill)
        val maxX = cx + 156f
        val maxR = if (hoveredZone == "MAX") 25f else 21f
        circlePaint.color = if (hoveredZone == "MAX") Color.argb(245, 255, 255, 255) else Color.argb(175, 210, 215, 225)
        canvas.drawCircle(maxX, barCenterY, maxR, circlePaint)
        iconPaint.color = Color.rgb(35, 38, 45)
        canvas.drawText(if (isMaximized) "⤡" else "⤢", maxX, barCenterY + 8f, iconPaint)

        // Active status pill badge when moving or resizing
        if (activeZone == "DRAG" || activeZone == "RESIZE") {
            val label = if (activeZone == "DRAG") "Moving · Push/Pull for Depth" else "Resizing Window"
            val bw = 320f
            val badgeRect = RectF(cx - bw * 0.5f, glassTopPx + 14f, cx + bw * 0.5f, glassTopPx + 54f)
            canvas.drawRoundRect(badgeRect, 20f, 20f, badgeBgPaint)
            canvas.drawText(label, cx, glassTopPx + 42f, badgeTxtPaint)
        }
    }

    fun hitTestAction(u: Float, v: Float): String {
        val px = u * bmpWidth
        val py = v * bmpHeight
        val cx = bmpWidth * 0.5f

        // Bottom Floating Window Bar hit targets (generous for effortless gaze aiming)
        if (py >= glassBottomPx - 4f) {
            if (px in (cx - 196f)..(cx - 118f)) return "CLOSE"
            if (px in (cx - 118f)..(cx + 118f)) return "DRAG"
            if (px in (cx + 118f)..(cx + 196f)) return "MAX"
            return "NONE"
        }

        // Bottom-Right Curved Resize Arc hit target
        if (px >= bmpWidth - 110f && py >= glassBottomPx - 100f) {
            return "RESIZE"
        }

        return "CONTENT"
    }
}
