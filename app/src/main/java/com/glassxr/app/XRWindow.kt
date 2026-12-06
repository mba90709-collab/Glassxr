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
    val bmpWidth: Int = 760,
    val bmpHeight: Int = 500
) {
    var isVisible = false
    var isMinimized = false
    var isMaximized = false

    // Hover & Active visual feedback state
    var hoveredZone: String = "NONE"   // NONE, DRAG, RESIZE, MIN, MAX, CLOSE, CONTENT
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

    private val glassBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, bmpWidth.toFloat(), bmpHeight.toFloat(),
            Color.argb(195, 16, 28, 52),
            Color.argb(175, 10, 20, 38),
            Shader.TileMode.CLAMP
        )
    }
    private val titleBarPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
        isFakeBoldText = true
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(110, 255, 175)
        textSize = 22f
        isFakeBoldText = true
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    val titleBarHeightPx = 60f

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
            yawDeg = currentHeadYaw; pitchDeg = 2f; width = 3.2f; height = 2.15f
            isMaximized = true
        } else {
            yawDeg = savedYaw; pitchDeg = savedPitch; width = savedW; height = savedH
            isMaximized = false
        }
        needsUpload = true
    }

    fun drawGlassFrame() {
        bitmap.eraseColor(Color.TRANSPARENT)
        val rect = RectF(5f, 5f, bmpWidth - 5f, bmpHeight - 5f)
        canvas.drawRoundRect(rect, 28f, 28f, glassBgPaint)

        // Title bar color reacts clearly to hover & active grab
        titleBarPaint.color = when {
            activeZone == "DRAG" -> Color.argb(215, 35, 175, 115)
            hoveredZone == "DRAG" -> Color.argb(195, 55, 130, 210)
            else -> Color.argb(150, 32, 60, 100)
        }
        val titleRect = RectF(5f, 5f, bmpWidth - 5f, titleBarHeightPx)
        canvas.drawRoundRect(titleRect, 24f, 24f, titleBarPaint)

        // Outer glowing border reacts clearly to drag/resize
        borderPaint.strokeWidth = if (activeZone != "NONE") 7f else if (hoveredZone != "NONE") 4.5f else 3f
        borderPaint.color = when (activeZone) {
            "DRAG", "RESIZE" -> Color.argb(245, 70, 255, 145)
            else -> if (hoveredZone != "NONE") Color.argb(235, 130, 235, 255) else Color.argb(180, 100, 195, 245)
        }
        canvas.drawRoundRect(rect, 28f, 28f, borderPaint)

        val statusSuffix = when (activeZone) {
            "DRAG" -> "  [MOVING]"
            "RESIZE" -> "  [RESIZING]"
            else -> ""
        }
        canvas.drawText(title, 24f, 41f, titlePaint)
        if (statusSuffix.isNotEmpty()) {
            canvas.drawText(statusSuffix, 24f + titlePaint.measureText(title), 41f, badgePaint)
        }

        // Windows-style buttons with hover highlight
        val by = 32f
        val r = 18f
        val closeX = bmpWidth - 36f
        val maxX = bmpWidth - 84f
        val minX = bmpWidth - 132f

        btnPaint.color = if (hoveredZone == "MIN") Color.rgb(255, 215, 70) else Color.argb(210, 235, 180, 45)
        canvas.drawCircle(minX, by, if (hoveredZone == "MIN") r + 3f else r, btnPaint)
        canvas.drawText("-", minX, by + 7f, btnTextPaint)

        btnPaint.color = if (hoveredZone == "MAX") Color.rgb(95, 245, 150) else Color.argb(210, 60, 195, 115)
        canvas.drawCircle(maxX, by, if (hoveredZone == "MAX") r + 3f else r, btnPaint)
        canvas.drawText(if (isMaximized) "❐" else "□", maxX, by + 7f, btnTextPaint)

        btnPaint.color = if (hoveredZone == "CLOSE") Color.rgb(255, 100, 110) else Color.argb(215, 230, 70, 80)
        canvas.drawCircle(closeX, by, if (hoveredZone == "CLOSE") r + 3f else r, btnPaint)
        canvas.drawText("×", closeX, by + 8f, btnTextPaint)

        // Large, unmistakable Resize Corner Handle (bottom-right)
        val resizeRect = RectF(bmpWidth - 78f, bmpHeight - 78f, bmpWidth - 8f, bmpHeight - 8f)
        val resizePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when {
                activeZone == "RESIZE" -> Color.argb(235, 50, 245, 130)
                hoveredZone == "RESIZE" -> Color.argb(220, 60, 200, 255)
                else -> Color.argb(145, 70, 130, 195)
            }
        }
        canvas.drawRoundRect(resizeRect, 18f, 18f, resizePaint)
        canvas.drawText("⤢", resizeRect.centerX(), resizeRect.centerY() + 9f, btnTextPaint)
    }

    fun hitTestAction(u: Float, v: Float): String {
        val px = u * bmpWidth
        val py = v * bmpHeight
        if (py <= titleBarHeightPx) {
            if (px >= bmpWidth - 58f) return "CLOSE"
            if (px >= bmpWidth - 108f) return "MAX"
            if (px >= bmpWidth - 156f) return "MIN"
            return "DRAG"
        }
        if (px >= bmpWidth - 84f && py >= bmpHeight - 84f) {
            return "RESIZE"
        }
        return "CONTENT"
    }
}
