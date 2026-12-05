package com.glassxr.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader

enum class AppType {
    BROWSER,
    CALCULATOR,
    KEYBOARD,
    GALLERY_3D
}

class XRWindow(
    val id: AppType,
    val title: String,
    var x: Float,
    var y: Float,
    var z: Float,
    var width: Float,
    var height: Float,
    val bmpWidth: Int = 720,
    val bmpHeight: Int = 480
) {
    var isVisible = false
    var isMinimized = false
    var isMaximized = false

    private var savedX = x
    private var savedY = y
    private var savedW = width
    private var savedH = height

    val bitmap: Bitmap = Bitmap.createBitmap(bmpWidth, bmpHeight, Bitmap.Config.ARGB_8888)
    val canvas: Canvas = Canvas(bitmap)
    var textureId = 0
    var needsUpload = true

    private val glassBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, bmpWidth.toFloat(), bmpHeight.toFloat(),
            Color.argb(185, 18, 30, 52),
            Color.argb(165, 12, 22, 40),
            Shader.TileMode.CLAMP
        )
    }
    private val titleBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 35, 60, 95)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(210, 120, 220, 255)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
        isFakeBoldText = true
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    val titleBarHeightPx = 56f

    fun toggleMaximize() {
        if (!isMaximized) {
            savedX = x; savedY = y; savedW = width; savedH = height
            x = 0f; y = 0.05f; width = 1.85f; height = 1.25f
            isMaximized = true
        } else {
            x = savedX; y = savedY; width = savedW; height = savedH
            isMaximized = false
        }
        needsUpload = true
    }

    fun drawGlassFrame() {
        bitmap.eraseColor(Color.TRANSPARENT)
        val rect = RectF(4f, 4f, bmpWidth - 4f, bmpHeight - 4f)
        canvas.drawRoundRect(rect, 26f, 26f, glassBgPaint)

        // Title bar
        val titleRect = RectF(4f, 4f, bmpWidth - 4f, titleBarHeightPx)
        canvas.drawRoundRect(titleRect, 22f, 22f, titleBarPaint)

        // Outer glowing glass border
        canvas.drawRoundRect(rect, 26f, 26f, borderPaint)

        canvas.drawText(title, 24f, 39f, titlePaint)

        // Windows-style buttons: Minimize (-), Maximize ([]), Close (X)
        val by = 29f
        val r = 16f
        val closeX = bmpWidth - 34f
        val maxX = bmpWidth - 78f
        val minX = bmpWidth - 122f

        btnPaint.color = Color.argb(210, 240, 185, 50)
        canvas.drawCircle(minX, by, r, btnPaint)
        canvas.drawText("-", minX, by + 7f, btnTextPaint)

        btnPaint.color = Color.argb(210, 65, 200, 120)
        canvas.drawCircle(maxX, by, r, btnPaint)
        canvas.drawText(if (isMaximized) "❐" else "□", maxX, by + 7f, btnTextPaint)

        btnPaint.color = Color.argb(215, 235, 75, 85)
        canvas.drawCircle(closeX, by, r, btnPaint)
        canvas.drawText("×", closeX, by + 8f, btnTextPaint)

        // Resize corner indicator (bottom-right)
        canvas.drawText("◢", bmpWidth - 28f, bmpHeight - 14f, btnTextPaint)
    }

    // Returns action: "NONE", "DRAG", "RESIZE", "MIN", "MAX", "CLOSE", "CONTENT"
    fun hitTestAction(u: Float, v: Float): String {
        val px = u * bmpWidth
        val py = v * bmpHeight
        if (py <= titleBarHeightPx) {
            if (px >= bmpWidth - 54f) return "CLOSE"
            if (px >= bmpWidth - 98f) return "MAX"
            if (px >= bmpWidth - 142f) return "MIN"
            return "DRAG"
        }
        if (px >= bmpWidth - 52f && py >= bmpHeight - 52f) {
            return "RESIZE"
        }
        return "CONTENT"
    }
}
