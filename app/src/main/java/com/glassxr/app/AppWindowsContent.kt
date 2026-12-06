package com.glassxr.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF

class CalculatorLogic {
    var displayText = "0"
    private var currentInput = ""
    private var pendingOp = ""
    private var storedValue = 0.0
    private var resetOnNext = false

    val buttons = listOf(
        listOf("AC", "±", "%", "÷"),
        listOf("7", "8", "9", "×"),
        listOf("4", "5", "6", "-"),
        listOf("1", "2", "3", "+"),
        listOf("0", ".", "⌫", "=")
    )

    private val numBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(185, 72, 76, 86) }
    private val topBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 165, 170, 180) }
    private val opBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 255, 159, 10) } // Apple Orange
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 36f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val dispPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 68f
        isFakeBoldText = true
        textAlign = Paint.Align.RIGHT
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()

        // Clean Apple Calculator display area
        val dispBottom = 136f
        c.drawText(displayText.takeLast(12), w - 44f, dispBottom - 16f, dispPaint)

        val top = 148f
        val bottom = win.contentBottomPx - 8f
        val rows = 5
        val cols = 4
        val padX = 36f
        val cellW = (w - padX * 2f) / cols
        val cellH = (bottom - top) / rows
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight

        for (r in 0 until rows) {
            for (col in 0 until cols) {
                val label = buttons[r][col]
                val cx = padX + col * cellW + cellW * 0.5f
                val cy = top + r * cellH + cellH * 0.5f
                val radius = minOf(cellW, cellH) * 0.43f
                val hitRect = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
                val isHover = win.hoveredZone == "CONTENT" && hitRect.contains(hPx, hPy)

                val paint = when {
                    isHover -> hoverBg
                    col == 3 -> opBg
                    r == 0 -> topBg
                    else -> numBg
                }
                c.drawCircle(cx, cy, if (isHover) radius + 3f else radius, paint)

                txtPaint.color = when {
                    isHover -> Color.rgb(25, 28, 34)
                    r == 0 && col < 3 -> Color.rgb(25, 28, 34)
                    else -> Color.WHITE
                }
                c.drawText(label, cx, cy + 12f, txtPaint)
            }
        }
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val px = u * win.bmpWidth
        val py = v * win.bmpHeight
        val top = 148f
        val bottom = win.contentBottomPx - 8f
        if (py < top || py > bottom) return
        val col = ((px - 36f) / ((win.bmpWidth - 72f) / 4f)).toInt().coerceIn(0, 3)
        val row = ((py - top) / ((bottom - top) / 5f)).toInt().coerceIn(0, 4)
        press(buttons[row][col])
        render(win)
    }

    private fun press(k: String) {
        when (k) {
            "AC" -> { displayText = "0"; currentInput = ""; pendingOp = ""; storedValue = 0.0 }
            "±" -> {
                val cur = currentInput.toDoubleOrNull() ?: return
                currentInput = formatNum(-cur)
                displayText = currentInput
            }
            "%" -> {
                val cur = currentInput.toDoubleOrNull() ?: return
                currentInput = formatNum(cur / 100.0)
                displayText = currentInput
            }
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
        listOf("https://", "SPACE", ".com", "Search")
    )

    private val previewBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 18, 20, 26) }
    private val previewTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        isFakeBoldText = true
    }
    private val keyBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 90, 96, 110) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val accentBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 10, 132, 255) }
    private val keyTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 25f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()

        val pRect = RectF(32f, 34f, w - 32f, 92f)
        c.drawRoundRect(pRect, 24f, 24f, previewBg)
        val shown = if (previewText.isEmpty()) "Type & pinch Search..." else previewText.takeLast(44) + "|"
        c.drawText(shown, 52f, 72f, previewTxt)

        val top = 108f
        val bottom = win.contentBottomPx - 8f
        val rowH = (bottom - top) / rows.size
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight

        for (r in rows.indices) {
            val row = rows[r]
            val colW = (w - 64f) / row.size
            for (col in row.indices) {
                val rect = RectF(
                    32f + col * colW + 5f,
                    top + r * rowH + 5f,
                    32f + (col + 1) * colW - 5f,
                    top + (r + 1) * rowH - 5f
                )
                val label = row[col]
                val isHover = win.hoveredZone == "CONTENT" && rect.contains(hPx, hPy)
                val p = when {
                    isHover -> hoverBg
                    label == "Search" -> accentBg
                    else -> keyBg
                }
                c.drawRoundRect(rect, 16f, 16f, p)
                keyTxt.color = if (isHover) Color.rgb(25, 28, 34) else Color.WHITE
                c.drawText(label, rect.centerX(), rect.centerY() + 9f, keyTxt)
            }
        }
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val px = u * win.bmpWidth
        val py = v * win.bmpHeight
        val top = 108f
        val bottom = win.contentBottomPx - 8f
        if (py < top || py > bottom) return
        val rowH = (bottom - top) / rows.size
        val r = ((py - top) / rowH).toInt().coerceIn(0, rows.size - 1)
        val row = rows[r]
        val colW = (win.bmpWidth - 64f) / row.size
        val col = ((px - 32f) / colW).toInt().coerceIn(0, row.size - 1)
        onKey(row[col])
    }
}

class BrowserOverlayRenderer {
    var currentUrl = "https://www.google.com"
    var zoomPercent = 75

    private val barBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(165, 20, 22, 28) }
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(165, 95, 102, 116) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 20f
        isFakeBoldText = true
    }

    fun render(win: XRWindow, webBitmap: Bitmap?) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight

        // Apple visionOS Safari Floating Top Toolbar (y: 30..82)
        val y1 = 30f
        val y2 = 82f
        val btns = listOf(
            "◀" to RectF(32f, y1, 82f, y2),
            "↻" to RectF(90f, y1, 140f, y2),
            "YT" to RectF(148f, y1, 206f, y2),
            "▲" to RectF(w - 318f, y1, w - 268f, y2),
            "▼" to RectF(w - 260f, y1, w - 210f, y2),
            "A-" to RectF(w - 202f, y1, w - 148f, y2),
            "A+" to RectF(w - 140f, y1, w - 86f, y2),
            "⌨" to RectF(w - 78f, y1, w - 32f, y2)
        )
        val urlRect = RectF(216f, y1, w - 328f, y2)

        for ((label, rect) in btns) {
            val isHover = win.hoveredZone == "CONTENT" && rect.contains(hPx, hPy)
            c.drawRoundRect(rect, 22f, 22f, if (isHover) hoverBg else btnBg)
            txtPaint.textAlign = Paint.Align.CENTER
            txtPaint.color = if (isHover) Color.rgb(25, 28, 34) else Color.WHITE
            c.drawText(label, rect.centerX(), rect.centerY() + 7f, txtPaint)
        }

        c.drawRoundRect(urlRect, 24f, 24f, barBg)
        txtPaint.textAlign = Paint.Align.CENTER
        txtPaint.color = Color.argb(235, 235, 240, 250)
        val cleanHost = currentUrl.removePrefix("https://").removePrefix("http://").removePrefix("www.").take(22)
        c.drawText("$cleanHost · ${zoomPercent}%", urlRect.centerX(), urlRect.centerY() + 7f, txtPaint)

        // Rounded WebView content area
        val dst = RectF(30f, 94f, w - 30f, win.contentBottomPx - 4f)
        if (webBitmap != null && !webBitmap.isRecycled) {
            c.save()
            val clipPath = Path().apply { addRoundRect(dst, 24f, 24f, Path.Direction.CW) }
            c.clipPath(clipPath)
            val src = Rect(0, 0, webBitmap.width, webBitmap.height)
            c.drawBitmap(webBitmap, src, dst, null)
            c.restore()
        } else {
            txtPaint.textAlign = Paint.Align.CENTER
            txtPaint.color = Color.WHITE
            c.drawText("Loading Safari...", w / 2f, dst.centerY(), txtPaint)
        }
        win.needsUpload = true
    }
}

class Gallery3DOverlayRenderer(private val model3D: Model3DRenderer) {
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 90, 96, 110) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val cardBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(145, 20, 22, 28) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight

        val infoRect = RectF(34f, 40f, w - 34f, 168f)
        c.drawRoundRect(infoRect, 26f, 26f, cardBg)
        val name = model3D.modelNames.getOrElse(model3D.activeModelIndex) { "3D Object" }
        txtPaint.color = Color.WHITE
        c.drawText("Spatial 3D: $name", w / 2f, 96f, txtPaint)
        txtPaint.textSize = 22f
        txtPaint.color = Color.argb(200, 215, 220, 230)
        c.drawText("Floating live above this window", w / 2f, 138f, txtPaint)
        txtPaint.textSize = 28f

        val prevRect = RectF(34f, 192f, w * 0.48f, win.contentBottomPx - 14f)
        val nextRect = RectF(w * 0.52f, 192f, w - 34f, win.contentBottomPx - 14f)
        val prevHov = win.hoveredZone == "CONTENT" && prevRect.contains(hPx, hPy)
        val nextHov = win.hoveredZone == "CONTENT" && nextRect.contains(hPx, hPy)

        c.drawRoundRect(prevRect, 24f, 24f, if (prevHov) hoverBg else btnBg)
        c.drawRoundRect(nextRect, 24f, 24f, if (nextHov) hoverBg else btnBg)

        txtPaint.color = if (prevHov) Color.rgb(25, 28, 34) else Color.WHITE
        c.drawText("◀ Previous", prevRect.centerX(), prevRect.centerY() + 10f, txtPaint)
        txtPaint.color = if (nextHov) Color.rgb(25, 28, 34) else Color.WHITE
        c.drawText("Next ▶", nextRect.centerX(), nextRect.centerY() + 10f, txtPaint)
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val py = v * win.bmpHeight
        if (py < 192f || py > win.contentBottomPx) return
        if (u < 0.5f) {
            model3D.activeModelIndex = (model3D.activeModelIndex - 1 + model3D.modelNames.size) % model3D.modelNames.size
        } else {
            model3D.activeModelIndex = (model3D.activeModelIndex + 1) % model3D.modelNames.size
        }
        render(win)
    }
}
