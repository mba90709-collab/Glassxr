package com.glassxr.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix as AndroidMatrix
import android.media.Image
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

data class TrackedHand(
    val isRight: Boolean,
    val pointerX: Float,   // -1..1
    val pointerY: Float,   // -1..1
    val handScale: Float,  // apparent palm size (used for push/pull depth)
    val isPinching: Boolean,
    val pinchRatio: Float, // 0..1
    val isFistEdge: Boolean,
    val joints: FloatArray // 21 * 2 (-1..1)
)

class HandTracker(
    context: Context,
    private val onHandsUpdated: (List<TrackedHand>) -> Unit
) {
    private var handLandmarker: HandLandmarker? = null
    private val mlExecutor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private val isClosed = AtomicBoolean(false)
    private var lastTimestampMs = 0L

    private var cropPixels: IntArray? = null
    private var cropBitmap: Bitmap? = null

    private var lastValidHands: List<TrackedHand> = emptyList()
    private var lastValidTimeMs: Long = 0L

    @Volatile
    var statusText: String = "Init..."
        private set

    private class HandSmoother {
        var initialized = false
        var x = 0f
        var y = 0f
        var scale = 0.16f
        var wasPinching = false
        var fistFrames = 0
        var openFrames = 0
        var fistArmed = true
        var lastFistTime = 0L
    }

    private val leftSmoother = HandSmoother()
    private val rightSmoother = HandSmoother()

    init {
        // Strictly Delegate.CPU on Galaxy A55 (Exynos 1480) to guarantee zero GPU stalls/freezes
        handLandmarker = try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath("hand_landmarker.task")
                .setDelegate(Delegate.CPU)
                .build()

            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.30f)
                .setMinHandPresenceConfidence(0.30f)
                .setMinTrackingConfidence(0.28f)
                .setResultListener { result, _ ->
                    processResult(result)
                    busy.set(false)
                }
                .setErrorListener {
                    busy.set(false)
                }
                .build()
            HandLandmarker.createFromOptions(context, options)
        } catch (_: Exception) {
            null
        }
        statusText = if (handLandmarker != null) "No Hand" else "MP Error"
    }

    fun submitYuvFrame(image: Image, rotationDeg: Int) {
        if (isClosed.get()) return
        val landmarker = handLandmarker ?: return
        if (!busy.compareAndSet(false, true)) return

        try {
            val srcW = image.width
            val srcH = image.height

            // Fast 240px downsample covering full ultrawide view (including low resting hands!)
            val dstW = 240
            val dstH = (dstW * srcH / srcW.coerceAtLeast(1)).coerceIn(136, 200)

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer

            val yRowStride = yPlane.rowStride
            val uvRowStride = uPlane.rowStride
            val uvPixelStride = uPlane.pixelStride

            val total = dstW * dstH
            var pixels = cropPixels
            if (pixels == null || pixels.size != total) {
                pixels = IntArray(total)
                cropPixels = pixels
                cropBitmap = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
            }

            var idx = 0
            for (dy in 0 until dstH) {
                val sy = (dy * srcH) / dstH
                val yRowOff = sy * yRowStride
                val uvRowOff = (sy shr 1) * uvRowStride
                for (dx in 0 until dstW) {
                    val sx = (dx * srcW) / dstW
                    val yVal = (yBuf.get(yRowOff + sx).toInt() and 0xFF) - 16
                    val uvCol = (sx shr 1) * uvPixelStride
                    val uVal = (uBuf.get(uvRowOff + uvCol).toInt() and 0xFF) - 128
                    val vVal = (vBuf.get(uvRowOff + uvCol).toInt() and 0xFF) - 128

                    val y1192 = if (yVal < 0) 0 else 1192 * yVal
                    var r = (y1192 + 1634 * vVal) shr 10
                    var g = (y1192 - 833 * vVal - 400 * uVal) shr 10
                    var b = (y1192 + 2066 * uVal) shr 10

                    if (r < 0) r = 0 else if (r > 255) r = 255
                    if (g < 0) g = 0 else if (g > 255) g = 255
                    if (b < 0) b = 0 else if (b > 255) b = 255

                    pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }

            val bmp = cropBitmap!!
            bmp.setPixels(pixels, 0, dstW, 0, 0, dstW, dstH)
            val copyBmp = if (rotationDeg != 0) {
                val m = AndroidMatrix().apply { postRotate(rotationDeg.toFloat()) }
                Bitmap.createBitmap(bmp, 0, 0, dstW, dstH, m, false)
            } else {
                bmp.copy(Bitmap.Config.ARGB_8888, false)
            }

            mlExecutor.execute {
                try {
                    if (isClosed.get()) { busy.set(false); return@execute }
                    val nowTs = SystemClock.uptimeMillis()
                    val ts = if (nowTs > lastTimestampMs) nowTs else lastTimestampMs + 1L
                    lastTimestampMs = ts
                    val mpImage = BitmapImageBuilder(copyBmp).build()
                    landmarker.detectAsync(mpImage, ts)
                } catch (_: Throwable) {
                    busy.set(false)
                }
            }
        } catch (_: Exception) {
            busy.set(false)
        }
    }

    private fun processResult(result: HandLandmarkerResult) {
        val landmarksList = result.landmarks()
        val handednessList = result.handedness()
        val outHands = ArrayList<TrackedHand>(2)
        val nowMs = SystemClock.uptimeMillis()

        for (i in landmarksList.indices) {
            val lms = landmarksList[i]
            if (lms.size < 21) continue

            val label = handednessList.getOrNull(i)?.firstOrNull()?.categoryName() ?: "Right"
            val isRight = label.equals("Right", ignoreCase = true)
            val smoother = if (isRight) rightSmoother else leftSmoother

            val thumbTip = lms[4]
            val indexTip = lms[8]
            val wrist = lms[0]
            val middleMcp = lms[9]

            val rawX = ((indexTip.x() - 0.5f) * 2.0f).coerceIn(-1f, 1f)
            val rawY = ((0.5f - indexTip.y()) * 2.0f).coerceIn(-1f, 1f)

            val rawScale = hypot(
                (middleMcp.x() - wrist.x()).toDouble(),
                (middleMcp.y() - wrist.y()).toDouble()
            ).toFloat().coerceAtLeast(0.035f)

            if (!smoother.initialized) {
                smoother.x = rawX
                smoother.y = rawY
                smoother.scale = rawScale
                smoother.initialized = true
            } else {
                val dist = hypot((rawX - smoother.x).toDouble(), (rawY - smoother.y).toDouble()).toFloat()
                val alpha = (0.28f + dist * 2.2f).coerceIn(0.28f, 0.85f)
                smoother.x += alpha * (rawX - smoother.x)
                smoother.y += alpha * (rawY - smoother.y)
                smoother.scale += 0.22f * (rawScale - smoother.scale)
            }

            // Fist detection: all 4 fingertips curled close to palm/wrist -> toggles visionOS Home Dock
            val tipIds = intArrayOf(8, 12, 16, 20)
            val pipIds = intArrayOf(6, 10, 14, 18)
            var curledCount = 0
            for (k in 0..3) {
                val tipDist = hypot((lms[tipIds[k]].x() - wrist.x()).toDouble(), (lms[tipIds[k]].y() - wrist.y()).toDouble())
                val pipDist = hypot((lms[pipIds[k]].x() - wrist.x()).toDouble(), (lms[pipIds[k]].y() - wrist.y()).toDouble())
                if (tipDist < pipDist * 1.12) curledCount++
            }
            val isFistNow = curledCount >= 4

            if (isFistNow) {
                smoother.fistFrames++
                smoother.openFrames = 0
            } else {
                smoother.fistFrames = 0
                if (curledCount <= 1) {
                    smoother.openFrames++
                    if (smoother.openFrames >= 3) smoother.fistArmed = true
                }
            }

            val isFistEdge = if (smoother.fistFrames >= 3 && smoother.fistArmed && (nowMs - smoother.lastFistTime > 850L)) {
                smoother.fistArmed = false
                smoother.lastFistTime = nowMs
                true
            } else {
                false
            }

            // Sticky visionOS pinch detection (works effortlessly even when hand rests low)
            val pinchDist = hypot(
                (thumbTip.x() - indexTip.x()).toDouble(),
                (thumbTip.y() - indexTip.y()).toDouble()
            ).toFloat() / rawScale

            val pinchThreshold = if (smoother.wasPinching) 0.65f else 0.45f
            val isPinching = !isFistNow && (pinchDist < pinchThreshold)
            smoother.wasPinching = isPinching
            val pinchRatio = if (isFistNow) 0f else (1.0f - (pinchDist - 0.35f) / 0.55f).coerceIn(0f, 1f)

            val joints = FloatArray(42)
            for (j in 0 until 21) {
                joints[j * 2] = ((lms[j].x() - 0.5f) * 2.0f).coerceIn(-1.1f, 1.1f)
                joints[j * 2 + 1] = ((0.5f - lms[j].y()) * 2.0f).coerceIn(-1.1f, 1.1f)
            }

            outHands.add(
                TrackedHand(
                    isRight = isRight,
                    pointerX = smoother.x,
                    pointerY = smoother.y,
                    handScale = smoother.scale,
                    isPinching = isPinching,
                    pinchRatio = pinchRatio,
                    isFistEdge = isFistEdge,
                    joints = joints
                )
            )
        }

        if (outHands.isNotEmpty()) {
            lastValidHands = outHands
            lastValidTimeMs = nowMs
            val pinchTag = if (outHands.any { it.isPinching }) "Pinch" else "Hand OK"
            statusText = pinchTag
            onHandsUpdated(outHands)
        } else if (nowMs - lastValidTimeMs < 240L && lastValidHands.isNotEmpty()) {
            val held = lastValidHands.map { it.copy(isFistEdge = false) }
            onHandsUpdated(held)
        } else {
            leftSmoother.initialized = false
            rightSmoother.initialized = false
            lastValidHands = emptyList()
            statusText = "No Hand"
            onHandsUpdated(emptyList())
        }
    }

    fun close() {
        isClosed.set(true)
        try { handLandmarker?.close() } catch (_: Throwable) {}
        handLandmarker = null
        mlExecutor.shutdownNow()
    }
}
