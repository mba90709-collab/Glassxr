package com.glassxr.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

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
    private val opBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 255, 159, 10) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 36f; isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val dispPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 68f; isFakeBoldText = true; textAlign = Paint.Align.RIGHT
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        c.drawText(displayText.takeLast(12), w - 44f, 122f, dispPaint)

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
                txtPaint.color = if (isHover || (r == 0 && col < 3)) Color.rgb(25, 28, 34) else Color.WHITE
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
            "±" -> { val cur = currentInput.toDoubleOrNull() ?: return; currentInput = formatNum(-cur); displayText = currentInput }
            "%" -> { val cur = currentInput.toDoubleOrNull() ?: return; currentInput = formatNum(cur / 100.0); displayText = currentInput }
            "⌫" -> { if (currentInput.isNotEmpty()) { currentInput = currentInput.dropLast(1); displayText = currentInput.ifEmpty { "0" } } }
            "÷", "×", "-", "+" -> {
                val cur = currentInput.toDoubleOrNull() ?: storedValue
                storedValue = if (pendingOp.isNotEmpty() && currentInput.isNotEmpty()) eval(storedValue, cur, pendingOp) else cur
                pendingOp = k; currentInput = ""; displayText = formatNum(storedValue) + " " + k; resetOnNext = false
            }
            "=" -> {
                val cur = currentInput.toDoubleOrNull() ?: return
                if (pendingOp.isNotEmpty()) {
                    storedValue = eval(storedValue, cur, pendingOp)
                    displayText = formatNum(storedValue); currentInput = displayText; pendingOp = ""; resetOnNext = true
                }
            }
            else -> {
                if (resetOnNext) { currentInput = ""; resetOnNext = false }
                if (k == "." && currentInput.contains(".")) return
                currentInput += k; displayText = currentInput
            }
        }
    }

    private fun eval(a: Double, b: Double, op: String): Double = when (op) {
        "+" -> a + b; "-" -> a - b; "×" -> a * b; "÷" -> if (b != 0.0) a / b else 0.0; else -> b
    }

    private fun formatNum(d: Double): String =
        if (d % 1.0 == 0.0) d.toLong().toString() else String.format("%.4f", d).trimEnd('0').trimEnd('.')
}

class NotesLogic(private val onOpenKeyboard: () -> Unit) {
    val notes = mutableListOf(
        "Welcome to GlassOS v3.0 — Spatial Computing on Android!",
        "Shopping List: Coffee, Headphones, USB-C Cable",
        "Ideas: Build custom visionOS apps & 3D worlds"
    )
    var selectedIdx = 0

    private val sideBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(120, 18, 20, 26) }
    private val itemBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(120, 75, 80, 92) }
    private val activeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(225, 255, 214, 10) } // Apple Notes Yellow
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 90, 96, 110) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 24f; isFakeBoldText = true }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 245, 248, 255); textSize = 27f }

    fun appendKey(key: String) {
        if (selectedIdx !in notes.indices) return
        when (key) {
            "CLR" -> notes[selectedIdx] = ""
            "⌫" -> notes[selectedIdx] = notes[selectedIdx].dropLast(1)
            "SPACE" -> notes[selectedIdx] += " "
            "Search" -> notes[selectedIdx] += "\n"
            else -> notes[selectedIdx] += key
        }
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight

        // Left Apple Notes sidebar
        val sideRect = RectF(32f, 34f, 270f, win.contentBottomPx - 8f)
        c.drawRoundRect(sideRect, 24f, 24f, sideBg)
        txtPaint.color = Color.rgb(255, 214, 10)
        txtPaint.textAlign = Paint.Align.LEFT
        c.drawText("Notes", 52f, 74f, txtPaint)

        for (i in notes.indices.take(5)) {
            val r = RectF(44f, 94f + i * 74f, 258f, 156f + i * 74f)
            val isSel = i == selectedIdx
            val isHov = win.hoveredZone == "CONTENT" && r.contains(hPx, hPy)
            c.drawRoundRect(r, 16f, 16f, when {
                isSel -> activeBg
                isHov -> hoverBg
                else -> itemBg
            })
            txtPaint.color = if (isSel || isHov) Color.rgb(25, 28, 34) else Color.WHITE
            txtPaint.textSize = 20f
            c.drawText(notes[i].ifEmpty { "Empty Note" }.take(16), 58f, r.centerY() + 7f, txtPaint)
        }
        txtPaint.textSize = 24f

        // Top-right action buttons (+ New, Keyboard, Clear)
        val newBtn = RectF(290f, 34f, 430f, 84f)
        val kbBtn = RectF(446f, 34f, 626f, 84f)
        val clrBtn = RectF(642f, 34f, w - 34f, 84f)
        for ((lbl, rect) in listOf("+ New" to newBtn, "⌨ Type" to kbBtn, "Clear" to clrBtn)) {
            val hov = win.hoveredZone == "CONTENT" && rect.contains(hPx, hPy)
            c.drawRoundRect(rect, 20f, 20f, if (hov) hoverBg else btnBg)
            txtPaint.textAlign = Paint.Align.CENTER
            txtPaint.color = if (hov) Color.rgb(25, 28, 34) else Color.WHITE
            c.drawText(lbl, rect.centerX(), rect.centerY() + 8f, txtPaint)
        }

        // Active note text (wrapped cleanly)
        val text = notes.getOrElse(selectedIdx) { "" } + "|"
        val maxChars = 34
        val lines = mutableListOf<String>()
        for (para in text.split("\n")) {
            var p = para
            while (p.length > maxChars) {
                lines.add(p.take(maxChars))
                p = p.drop(maxChars)
            }
            lines.add(p)
        }
        var y = 136f
        for (ln in lines.take(9)) {
            c.drawText(ln, 300f, y, bodyPaint)
            y += 40f
        }
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val px = u * win.bmpWidth
        val py = v * win.bmpHeight
        if (px in 44f..258f && py >= 94f) {
            val idx = ((py - 94f) / 74f).toInt()
            if (idx in notes.indices) selectedIdx = idx
            render(win)
            return
        }
        if (py in 34f..84f) {
            when {
                px in 290f..430f -> {
                    if (notes.size < 5) { notes.add(""); selectedIdx = notes.lastIndex }
                }
                px in 446f..626f -> onOpenKeyboard()
                px >= 642f -> if (selectedIdx in notes.indices) notes[selectedIdx] = ""
            }
            render(win)
        }
    }
}

class ClockLogic {
    private var swRunning = false
    private var swElapsedSec = 0f
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("EEEE, MMM d", Locale.getDefault())

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 6f; color = Color.argb(180, 255, 255, 255)
    }
    private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 90, 96, 110) }
    private val accentBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 48, 209, 88) }
    private val orangeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 255, 159, 10) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }

    fun step(dt: Float) {
        if (swRunning) swElapsedSec += dt
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight

        // Left: Minimalist Apple Analog Clock
        val cx = 225f
        val cy = 265f
        val r = 155f
        c.drawCircle(cx, cy, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(145, 20, 22, 28) })
        c.drawCircle(cx, cy, r, ringPaint)

        val now = Date()
        val cal = java.util.Calendar.getInstance().apply { time = now }
        val sec = cal.get(java.util.Calendar.SECOND)
        val min = cal.get(java.util.Calendar.MINUTE)
        val hr = cal.get(java.util.Calendar.HOUR)

        fun drawHand(angleDeg: Float, len: Float, stroke: Float, col: Int) {
            val rad = Math.toRadians((angleDeg - 90f).toDouble())
            handPaint.strokeWidth = stroke
            handPaint.color = col
            c.drawLine(cx, cy, cx + (cos(rad) * len).toFloat(), cy + (sin(rad) * len).toFloat(), handPaint)
        }
        drawHand((hr + min / 60f) * 30f, r * 0.52f, 10f, Color.WHITE)
        drawHand((min + sec / 60f) * 6f, r * 0.74f, 7f, Color.WHITE)
        drawHand(sec * 6f, r * 0.84f, 3.5f, Color.rgb(255, 159, 10))
        c.drawCircle(cx, cy, 8f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 159, 10) })

        // Right: Digital Time + Stopwatch
        txtPaint.textSize = 64f
        txtPaint.color = Color.WHITE
        c.drawText(timeFmt.format(now), 610f, 165f, txtPaint)
        txtPaint.textSize = 26f
        txtPaint.color = Color.argb(200, 215, 220, 232)
        c.drawText(dateFmt.format(now), 610f, 208f, txtPaint)

        val mins = (swElapsedSec / 60f).toInt()
        val secs = (swElapsedSec % 60f).toInt()
        val tenths = ((swElapsedSec * 10f).toInt() % 10)
        val swStr = String.format(Locale.US, "%02d:%02d.%d", mins, secs, tenths)
        txtPaint.textSize = 54f
        txtPaint.color = Color.rgb(255, 159, 10)
        c.drawText(swStr, 610f, 315f, txtPaint)

        val startBtn = RectF(445f, 360f, 600f, 434f)
        val resetBtn = RectF(620f, 360f, 775f, 434f)
        val sHov = win.hoveredZone == "CONTENT" && startBtn.contains(hPx, hPy)
        val rHov = win.hoveredZone == "CONTENT" && resetBtn.contains(hPx, hPy)

        c.drawRoundRect(startBtn, 26f, 26f, if (sHov) hoverBg else if (swRunning) orangeBg else accentBg)
        c.drawRoundRect(resetBtn, 26f, 26f, if (rHov) hoverBg else btnBg)
        txtPaint.textSize = 26f
        txtPaint.color = if (sHov) Color.rgb(25, 28, 34) else Color.WHITE
        c.drawText(if (swRunning) "Pause" else "Start", startBtn.centerX(), startBtn.centerY() + 9f, txtPaint)
        txtPaint.color = if (rHov) Color.rgb(25, 28, 34) else Color.WHITE
        c.drawText("Reset", resetBtn.centerX(), resetBtn.centerY() + 9f, txtPaint)

        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val px = u * win.bmpWidth
        val py = v * win.bmpHeight
        if (py in 360f..434f) {
            if (px in 445f..600f) swRunning = !swRunning
            else if (px in 620f..775f) { swRunning = false; swElapsedSec = 0f }
            render(win)
        }
    }
}

class MusicLogic(private val audio: AmbientAudioEngine) {
    private var animPhase = 0f
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 90, 96, 110) }
    private val playBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 250, 45, 72) } // Apple Music Pink-Red
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }

    fun step(dt: Float) {
        if (audio.isPlaying) animPhase += dt * 4.5f
    }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight

        // Apple Music Album Art Card
        val artRect = RectF(56f, 52f, 340f, 336f)
        val artPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                56f, 52f, 340f, 336f,
                Color.rgb(250, 45, 72), Color.rgb(88, 86, 214),
                Shader.TileMode.CLAMP
            )
        }
        c.drawRoundRect(artRect, 30f, 30f, artPaint)
        txtPaint.textSize = 96f
        txtPaint.color = Color.argb(235, 255, 255, 255)
        c.drawText("♫", artRect.centerX(), artRect.centerY() + 34f, txtPaint)

        // Track info & live equalizer bars
        txtPaint.textAlign = Paint.Align.LEFT
        txtPaint.textSize = 36f
        txtPaint.color = Color.WHITE
        val name = audio.trackNames.getOrElse(audio.currentTrack) { "Spatial Audio" }
        c.drawText(name, 380f, 128f, txtPaint)
        txtPaint.textSize = 24f
        txtPaint.color = Color.argb(195, 210, 215, 228)
        c.drawText("visionOS Spatial Soundscape", 380f, 168f, txtPaint)

        val eqPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(250, 75, 100) }
        for (i in 0 until 14) {
            val amp = if (audio.isPlaying) (0.25f + 0.75f * ((sin(animPhase + i * 0.7f) + 1f) * 0.5f)) else 0.15f
            val bh = amp * 110f
            val bx = 380f + i * 30f
            c.drawRoundRect(RectF(bx, 315f - bh, bx + 18f, 315f), 8f, 8f, eqPaint)
        }

        // Detached playback controls
        val prevBtn = RectF(220f, 392f, 340f, 476f)
        val playBtn = RectF(370f, 382f, 490f, 486f)
        val nextBtn = RectF(520f, 392f, 640f, 476f)

        txtPaint.textAlign = Paint.Align.CENTER
        txtPaint.textSize = 34f
        for ((lbl, rect, isPlay) in listOf(
            Triple("⏮", prevBtn, false),
            Triple(if (audio.isPlaying) "⏸" else "▶", playBtn, true),
            Triple("⏭", nextBtn, false)
        )) {
            val hov = win.hoveredZone == "CONTENT" && rect.contains(hPx, hPy)
            c.drawRoundRect(rect, 32f, 32f, if (hov) hoverBg else if (isPlay) playBg else btnBg)
            txtPaint.color = if (hov) Color.rgb(25, 28, 34) else Color.WHITE
            c.drawText(lbl, rect.centerX(), rect.centerY() + 12f, txtPaint)
        }
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val px = u * win.bmpWidth
        val py = v * win.bmpHeight
        if (py in 380f..490f) {
            when {
                px in 220f..340f -> audio.prevTrack()
                px in 370f..490f -> audio.togglePlay()
                px in 520f..640f -> audio.nextTrack()
            }
            render(win)
        }
    }
}

class KeyboardLogic(private val onKey: (String) -> Unit) {
    var previewText: String = ""
    var targetLabel: String = "Safari"

    private val rows = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "."),
        listOf("z", "x", "c", "v", "b", "n", "m", "/", "⌫", "CLR"),
        listOf("https://", "SPACE", ".com", "Search")
    )

    private val previewBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 18, 20, 26) }
    private val previewTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 26f; isFakeBoldText = true }
    private val keyBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 90, 96, 110) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val accentBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 10, 132, 255) }
    private val keyTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 25f; isFakeBoldText = true; textAlign = Paint.Align.CENTER }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()

        val pRect = RectF(32f, 34f, w - 32f, 92f)
        c.drawRoundRect(pRect, 24f, 24f, previewBg)
        val shown = if (previewText.isEmpty()) "[$targetLabel] Type & pinch Search..." else "[$targetLabel] ${previewText.takeLast(38)}|"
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
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 19f; isFakeBoldText = true }

    fun render(win: XRWindow, webBitmap: Bitmap?) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight

        val y1 = 30f
        val y2 = 80f
        val btns = listOf(
            "◀" to RectF(32f, y1, 78f, y2),
            "↻" to RectF(84f, y1, 130f, y2),
            "G" to RectF(136f, y1, 180f, y2),
            "YT" to RectF(186f, y1, 236f, y2),
            "▲" to RectF(w - 318f, y1, w - 270f, y2),
            "▼" to RectF(w - 264f, y1, w - 216f, y2),
            "A-" to RectF(w - 210f, y1, w - 156f, y2),
            "A+" to RectF(w - 150f, y1, w - 96f, y2),
            "⌨" to RectF(w - 90f, y1, w - 34f, y2)
        )
        val urlRect = RectF(244f, y1, w - 326f, y2)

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
        val cleanHost = currentUrl.removePrefix("https://").removePrefix("http://").removePrefix("www.").take(20)
        c.drawText("$cleanHost · ${zoomPercent}%", urlRect.centerX(), urlRect.centerY() + 7f, txtPaint)

        val dst = RectF(30f, 92f, w - 30f, win.contentBottomPx - 4f)
        if (webBitmap != null && !webBitmap.isRecycled) {
            c.save()
            val clipPath = Path().apply { addRoundRect(dst, 24f, 24f, Path.Direction.CW) }
            c.clipPath(clipPath)
            val src = Rect(0, 0, webBitmap.width, webBitmap.height)
            c.drawBitmap(webBitmap, src, dst, null)
            c.restore()
        }
        win.needsUpload = true
    }
}

class Gallery3DOverlayRenderer(private val model3D: Model3DRenderer) {
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 90, 96, 110) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val cardBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(145, 20, 22, 28) }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 26f; isFakeBoldText = true; textAlign = Paint.Align.CENTER }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight

        val infoRect = RectF(34f, 40f, w - 34f, 168f)
        c.drawRoundRect(infoRect, 26f, 26f, cardBg)
        val name = model3D.modelNames.getOrElse(model3D.activeModelIndex) { "3D Volume" }
        txtPaint.color = Color.WHITE
        c.drawText("3D Volume: $name", w / 2f, 96f, txtPaint)
        txtPaint.textSize = 21f
        txtPaint.color = Color.argb(200, 215, 220, 230)
        c.drawText("Scale: ${String.format(Locale.US, "%.1fx", model3D.modelScale)} · Auto-Spin: ${if (model3D.autoRotate) "ON" else "OFF"}", w / 2f, 138f, txtPaint)
        txtPaint.textSize = 25f

        val row1 = listOf(
            "◀ Prev" to RectF(34f, 192f, w * 0.48f, 326f),
            "Next ▶" to RectF(w * 0.52f, 192f, w - 34f, 326f)
        )
        val row2 = listOf(
            "Spin" to RectF(34f, 348f, w * 0.32f, win.contentBottomPx - 12f),
            "Size -" to RectF(w * 0.35f, 348f, w * 0.65f, win.contentBottomPx - 12f),
            "Size +" to RectF(w * 0.68f, 348f, w - 34f, win.contentBottomPx - 12f)
        )
        for ((lbl, rect) in row1 + row2) {
            val hov = win.hoveredZone == "CONTENT" && rect.contains(hPx, hPy)
            c.drawRoundRect(rect, 24f, 24f, if (hov) hoverBg else btnBg)
            txtPaint.color = if (hov) Color.rgb(25, 28, 34) else Color.WHITE
            c.drawText(lbl, rect.centerX(), rect.centerY() + 9f, txtPaint)
        }
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val px = u * win.bmpWidth
        val py = v * win.bmpHeight
        val w = win.bmpWidth.toFloat()
        if (py in 192f..326f) {
            if (u < 0.5f) model3D.activeModelIndex = (model3D.activeModelIndex - 1 + model3D.modelNames.size) % model3D.modelNames.size
            else model3D.activeModelIndex = (model3D.activeModelIndex + 1) % model3D.modelNames.size
        } else if (py in 348f..win.contentBottomPx) {
            when {
                px < w * 0.33f -> model3D.autoRotate = !model3D.autoRotate
                px < w * 0.66f -> model3D.modelScale = (model3D.modelScale - 0.2f).coerceAtLeast(0.5f)
                else -> model3D.modelScale = (model3D.modelScale + 0.2f).coerceAtMost(2.4f)
            }
        }
        render(win)
    }
}

class SettingsOverlayRenderer(
    private val getState: () -> Map<String, String>,
    private val onSettingAction: (String) -> Unit
) {
    private val rowBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(135, 24, 27, 34) }
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(180, 90, 96, 110) }
    private val hoverBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 255, 255, 255) }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 30f; isFakeBoldText = true }
    private val lblPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 24f; isFakeBoldText = true }
    private val btnTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 23f; isFakeBoldText = true; textAlign = Paint.Align.CENTER }

    fun render(win: XRWindow) {
        win.drawGlassFrame()
        val c = win.canvas
        val w = win.bmpWidth.toFloat()
        val hPx = win.hoverU * w
        val hPy = win.hoverV * win.bmpHeight
        val st = getState()

        c.drawText("visionOS Settings", 44f, 72f, titlePaint)

        val rows = listOf(
            Triple("Lens IPD: ${st["ipd"]}", "IPD-", "IPD+"),
            Triple("Immersion Dial: ${st["immersion"]}", "IMM-", "IMM+"),
            Triple("Glass Opacity: ${st["opacity"]}", "OP-", "OP+"),
            Triple("Hand Halo: ${st["halo"]}", "HALO", "RECENTER"),
            Triple("Look-to-Scroll: ${st["scroll"]}", "SCROLL", "CLOSE_ALL")
        )

        val startY = 98f
        val rowH = 82f
        for (i in rows.indices) {
            val (label, act1, act2) = rows[i]
            val y1 = startY + i * rowH
            val y2 = y1 + 68f
            c.drawRoundRect(RectF(36f, y1, w - 36f, y2), 20f, 20f, rowBg)
            c.drawText(label, 58f, y1 + 43f, lblPaint)

            val b1 = RectF(w - 310f, y1 + 8f, w - 182f, y2 - 8f)
            val b2 = RectF(w - 170f, y1 + 8f, w - 46f, y2 - 8f)
            for ((act, rect) in listOf(act1 to b1, act2 to b2)) {
                val hov = win.hoveredZone == "CONTENT" && rect.contains(hPx, hPy)
                c.drawRoundRect(rect, 16f, 16f, if (hov) hoverBg else btnBg)
                btnTxt.color = if (hov) Color.rgb(25, 28, 34) else Color.WHITE
                val nice = when (act) {
                    "HALO", "SCROLL" -> "Toggle"
                    "RECENTER" -> "Center"
                    "CLOSE_ALL" -> "Close All"
                    else -> act
                }
                c.drawText(nice, rect.centerX(), rect.centerY() + 8f, btnTxt)
            }
        }
        win.needsUpload = true
    }

    fun onClick(win: XRWindow, u: Float, v: Float) {
        val px = u * win.bmpWidth
        val py = v * win.bmpHeight
        val w = win.bmpWidth.toFloat()
        val idx = ((py - 98f) / 82f).toInt()
        if (idx !in 0..4) return
        val actions = listOf(
            "IPD-" to "IPD+",
            "IMM-" to "IMM+",
            "OP-" to "OP+",
            "HALO" to "RECENTER",
            "SCROLL" to "CLOSE_ALL"
        )
        val (a1, a2) = actions[idx]
        if (px in (w - 310f)..(w - 182f)) onSettingAction(a1)
        else if (px in (w - 170f)..(w - 46f)) onSettingAction(a2)
        render(win)
    }
}
