package com.glassxr.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF

class CalculatorLogic {
    var displayText = "0"
    private var currentInput = ""
    private var pendingOp = ""
    private var storedValue = 0.0
    private var resetOnNext = false

    val buttons = listOf(
        listOf("C", "(", ")", "÷"),
        listOf("7", "8", "9", "×"),
        listOf("4", "5", "6", "-"),
        listOf("1", "2", "3", "+"),
        listOf("0", ".", "⌫", "=")
    )

    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(145, 55, 85, 130) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 70, 195, 255) }
    private val opBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(180, 40, 145, 210) }
    private val eqBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 45, 190, 140) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val dispPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(160, 245, 255)
        textSize = 54f
        isFakeBoldText = true
        textAlign = Paint.Align.RIGHT
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val h = win.bmpHeight.toFloat()

        val dispRect = RectF(24f, 76f, w - 24f, 162f)
        c.drawRoundRect(dispRect, 18f, 18f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(165, 10, 18, 32)
        })
        c.drawText(displayText.takeLast(16), w - 42f, 138f, dispPaint)

        val top = 178f
        val rows = 5
        val cols = 4
        val cellW = (w - 48f) / cols
        val cellH = (h - top - 88f) / rows
        val hPx = win.hoverU * w
        val hPy = win.hoverV * h

        for (r in 0 until rows) {
            for (col in 0 until cols) {
                val label = buttons[r][col]
                val rect = RectF(
                    24f + col * cellW + 6f,
                    top + r * cellH + 5f,
                    24f + (col + 1) * cellW - 6f,
                    top + (r + 1) * cellH - 5f
                )
                val isHover = win.hoveredZone == "CONTENT" && rect.contains(hPx, hPy)
                val paint = when {
                    isHover -> hoverBg
                    label == "=" -> eqBg
                    label in listOf("÷", "×", "-", "+", "C") -> opBg
                    else -> btnBg
                }
                c.drawRoundRect(rect, 16f, 16f, paint)
                c.drawText(label, rect.centerX(), rect.centerY() + 12f, txtPaint)
            }
        }
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val px = u * win.bmpWidth
        val py = v * win.bmpHeight
        val top = 178f
        val bottom = win.bmpHeight - 88f
        if (py < top || py > bottom) return
        val col = ((px - 24f) / ((win.bmpWidth - 48f) / 4f)).toInt().coerceIn(0, 3)
        val row = ((py - top) / ((bottom - top) / 5f)).toInt().coerceIn(0, 4)
        press(buttons[row][col])
        render(win)
    }

    private fun press(k: String) {
        when (k) {
            "C" -> { displayText = "0"; currentInput = ""; pendingOp = ""; storedValue = 0.0 }
            "⌫" -> {
                if (currentInput.isNotEmpty()) {
                    currentInput = currentInput.dropLast(1)
                    displayText = currentInput.ifEmpty { "0" }
                }
            }
            "÷", "×", "-", "+" -> {
                val cur = currentInput.toDoubleOrNull() ?: storedValue
                storedValue = if (pendingOp.isNotEmpty() && currentInput.isNotEmpty()) eval(storedValue, cur, pendingOp) else cur
                pendingOp = k
                currentInput = ""
                displayText = formatNum(storedValue) + " " + k
                resetOnNext = false
            }
            "=" -> {
                val cur = currentInput.toDoubleOrNull() ?: return
                if (pendingOp.isNotEmpty()) {
                    storedValue = eval(storedValue, cur, pendingOp)
                    displayText = formatNum(storedValue)
                    currentInput = displayText
                    pendingOp = ""
                    resetOnNext = true
                }
            }
            else -> {
                if (k == "(" || k == ")") return
                if (resetOnNext) { currentInput = ""; resetOnNext = false }
                if (k == "." && currentInput.contains(".")) return
                currentInput += k
                displayText = currentInput
            }
        }
    }

    private fun eval(a: Double, b: Double, op: String): Double = when (op) {
        "+" -> a + b
        "-" -> a - b
        "×" -> a * b
        "÷" -> if (b != 0.0) a / b else 0.0
        else -> b
    }

    private fun formatNum(d: Double): String =
        if (d % 1.0 == 0.0) d.toLong().toString() else String.format("%.4f", d).trimEnd('0').trimEnd('.')
}

class KeyboardLogic(private val onKey: (String) -> Unit) {
    var previewText: String = ""

    private val rows = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "."),
        listOf("z", "x", "c", "v", "b", "n", "m", "/", "⌫", "CLR"),
        listOf("https://", "SPACE", ".com", "SEARCH / GO")
    )

    private val previewBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 10, 18, 34) }
    private val previewTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(160, 245, 255)
        textSize = 26f
        isFakeBoldText = true
    }
    private val keyBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 50, 80, 125) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(225, 70, 200, 255) }
    private val accentBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 40, 175, 140) }
    private val keyTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 23f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val h = win.bmpHeight.toFloat()

        val pRect = RectF(16f, 70f, w - 16f, 118f)
        c.drawRoundRect(pRect, 14f, 14f, previewBg)
        val shown = if (previewText.isEmpty()) "Type here & press SEARCH / GO..." else previewText.takeLast(44) + "|"
        c.drawText(shown, 28f, 103f, previewTxt)

        val top = 128f
        val bottom = h - 84f
        val rowH = (bottom - top) / rows.size
        val hPx = win.hoverU * w
        val hPy = win.hoverV * h

        for (r in rows.indices) {
            val row = rows[r]
            val colW = (w - 32f) / row.size
            for (col in row.indices) {
                val rect = RectF(
                    16f + col * colW + 4f,
                    top + r * rowH + 4f,
                    16f + (col + 1) * colW - 4f,
                    top + (r + 1) * rowH - 4f
                )
                val label = row[col]
                val isHover = win.hoveredZone == "CONTENT" && rect.contains(hPx, hPy)
                val p = when {
                    isHover -> hoverBg
                    label == "SEARCH / GO" -> accentBg
                    else -> keyBg
                }
                c.drawRoundRect(rect, 12f, 12f, p)
                c.drawText(label, rect.centerX(), rect.centerY() + 8f, keyTxt)
            }
        }
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val px = u * win.bmpWidth
        val py = v * win.bmpHeight
        val top = 128f
        val bottom = win.bmpHeight - 84f
        if (py < top || py > bottom) return
        val rowH = (bottom - top) / rows.size
        val r = ((py - top) / rowH).toInt().coerceIn(0, rows.size - 1)
        val row = rows[r]
        val colW = (win.bmpWidth - 32f) / row.size
        val col = ((px - 16f) / colW).toInt().coerceIn(0, row.size - 1)
        onKey(row[col])
    }
}

class BrowserOverlayRenderer {
    var currentUrl = "https://www.google.com"
    var zoomPercent = 75
    private val barBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 20, 35, 60) }
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(185, 50, 110, 175) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20f
        isFakeBoldText = true
    }

    fun render(win: XRWindow, webBitmap: Bitmap?) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val h = win.bmpHeight.toFloat()

        // Toolbar row (y: 66..114)
        val backRect = RectF(14f, 66f, 62f, 114f)
        val reloadRect = RectF(68f, 66f, 116f, 114f)
        val ytRect = RectF(122f, 66f, 182f, 114f)
        val urlRect = RectF(188f, 66f, w - 294f, 114f)
        val scrollUpRect = RectF(w - 288f, 66f, w - 238f, 114f)
        val scrollDnRect = RectF(w - 232f, 66f, w - 182f, 114f)
        val zoomOutRect = RectF(w - 176f, 66f, w - 122f, 114f)
        val zoomInRect = RectF(w - 116f, 66f, w - 62f, 114f)
        val kbRect = RectF(w - 56f, 66f, w - 14f, 114f)

        for (r in listOf(backRect, reloadRect, ytRect, scrollUpRect, scrollDnRect, zoomOutRect, zoomInRect, kbRect)) {
            c.drawRoundRect(r, 12f, 12f, btnBg)
        }
        c.drawRoundRect(urlRect, 12f, 12f, barBg)

        txtPaint.textAlign = Paint.Align.CENTER
        c.drawText("◀", backRect.centerX(), 97f, txtPaint)
        c.drawText("↻", reloadRect.centerX(), 97f, txtPaint)
        c.drawText("YT", ytRect.centerX(), 97f, txtPaint)
        c.drawText("▲", scrollUpRect.centerX(), 97f, txtPaint)
        c.drawText("▼", scrollDnRect.centerX(), 97f, txtPaint)
        c.drawText("Z-", zoomOutRect.centerX(), 97f, txtPaint)
        c.drawText("Z+", zoomInRect.centerX(), 97f, txtPaint)
        c.drawText("⌨", kbRect.centerX(), 97f, txtPaint)

        txtPaint.textAlign = Paint.Align.LEFT
        c.drawText("${currentUrl.take(20)} (${zoomPercent}%)", 198f, 97f, txtPaint)

        if (webBitmap != null && !webBitmap.isRecycled) {
            val src = Rect(0, 0, webBitmap.width, webBitmap.height)
            val dst = RectF(14f, 122f, w - 14f, h - 84f)
            c.drawBitmap(webBitmap, src, dst, null)
        } else {
            txtPaint.textAlign = Paint.Align.CENTER
            c.drawText("Loading WebView...", w / 2f, h / 2f, txtPaint)
        }
        win.needsUpload = true
    }
}

class Gallery3DOverlayRenderer(private val model3D: Model3DRenderer) {
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(180, 45, 120, 195) }
    private val cardBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(130, 15, 25, 45) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 25f
        textAlign = Paint.Align.CENTER
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val h = win.bmpHeight.toFloat()

        val infoRect = RectF(20f, 76f, w - 20f, 178f)
        c.drawRoundRect(infoRect, 18f, 18f, cardBg)
        val name = model3D.modelNames.getOrElse(model3D.activeModelIndex) { "3D Model" }
        c.drawText("Active 3D Model: $name", w / 2f, 120f, txtPaint)
        c.drawText("Displayed live in 3D space above!", w / 2f, 158f, txtPaint)

        val prevRect = RectF(20f, 198f, w * 0.48f, h - 88f)
        val nextRect = RectF(w * 0.52f, 198f, w - 20f, h - 88f)
        c.drawRoundRect(prevRect, 18f, 18f, btnBg)
        c.drawRoundRect(nextRect, 18f, 18f, btnBg)
        c.drawText("◀ Previous 3D", prevRect.centerX(), prevRect.centerY() + 10f, txtPaint)
        c.drawText("Next 3D ▶", nextRect.centerX(), nextRect.centerY() + 10f, txtPaint)
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val py = v * win.bmpHeight
        if (py < 198f || py > win.bmpHeight - 88f) return
        if (u < 0.5f) {
            model3D.activeModelIndex = (model3D.activeModelIndex - 1 + model3D.modelNames.size) % model3D.modelNames.size
        } else {
            model3D.activeModelIndex = (model3D.activeModelIndex + 1) % model3D.modelNames.size
        }
        render(win)
    }
}
