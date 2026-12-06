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
    val pointerX: Float, // -1..1
    val pointerY: Float, // -1..1
    val isPinching: Boolean,
    val pinchRatio: Float, // 0..1 (higher = closer to pinch)
    val isFist: Boolean,
    val joints: FloatArray // 21 * 2 (-1..1)
)

class HandTracker(
    context: Context,
    private val onHandsUpdated: (List<TrackedHand>) -> Unit
) {
    private var handLandmarker: HandLandmarker? = null
    private val mlExecutor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    private var smallPixels: IntArray? = null
    private var smallBitmap: Bitmap? = null

    @Volatile
    var statusText: String = "Init..."
        private set

    private class HandSmoother {
        var initialized = false
        var x = 0f
        var y = 0f
        var wasPinching = false
        var fistFrames = 0
        var fistTriggered = false
    }

    private val leftSmoother = HandSmoother()
    private val rightSmoother = HandSmoother()

    init {
        handLandmarker = createLandmarker(context, Delegate.CPU)
        statusText = if (handLandmarker != null) "Hands: 0" else "MP Init Failed"
    }

    private fun createLandmarker(context: Context, delegate: Delegate): HandLandmarker? {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath("hand_landmarker.task")
                .setDelegate(delegate)
                .build()

            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.4f)
                .setMinHandPresenceConfidence(0.4f)
                .setMinTrackingConfidence(0.4f)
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
    }

    /**
     * Called on cameraHandler: ultra-fast downsampled copy (~1ms) so Camera2 NEVER stalls.
     * Actual MediaPipe inference runs on mlExecutor.
     */
    fun submitYuvFrame(image: Image, rotationDeg: Int) {
        val landmarker = handLandmarker ?: return
        if (!busy.compareAndSet(false, true)) return

        try {
            val srcW = image.width
            val srcH = image.height
            // Target ~240px width for fast, low-latency inference
            val step = (srcW / 240).coerceAtLeast(1)
            val dstW = srcW / step
            val dstH = srcH / step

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
            var pixels = smallPixels
            if (pixels == null || pixels.size != total) {
                pixels = IntArray(total)
                smallPixels = pixels
                smallBitmap = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
            }

            var idx = 0
            for (dy in 0 until dstH) {
                val sy = dy * step
                val yRowOff = sy * yRowStride
                val uvRowOff = (sy shr 1) * uvRowStride
                for (dx in 0 until dstW) {
                    val sx = dx * step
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

            val bmp = smallBitmap!!
            bmp.setPixels(pixels, 0, dstW, 0, 0, dstW, dstH)
            val copyBmp = if (rotationDeg != 0) {
                val m = AndroidMatrix().apply { postRotate(rotationDeg.toFloat()) }
                Bitmap.createBitmap(bmp, 0, 0, dstW, dstH, m, false)
            } else {
                bmp.copy(Bitmap.Config.ARGB_8888, false)
            }

            mlExecutor.execute {
                try {
                    val mpImage = BitmapImageBuilder(copyBmp).build()
                    landmarker.detectAsync(mpImage, SystemClock.uptimeMillis())
                } catch (_: Exception) {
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

            // Exact alignment with camera passthrough (0.05..0.95 UV crop -> -1..1)
            val rawX = (((indexTip.x() - 0.05f) / 0.90f) * 2.0f - 1.0f).coerceIn(-1f, 1f)
            val rawY = ((0.5f - indexTip.y()) * 2.0f).coerceIn(-1f, 1f)

            if (!smoother.initialized) {
                smoother.x = rawX
                smoother.y = rawY
                smoother.initialized = true
            } else {
                // Adaptive velocity-based smoothing: fast response when moving, steady when aiming
                val dist = hypot((rawX - smoother.x).toDouble(), (rawY - smoother.y).toDouble()).toFloat()
                val alpha = (0.28f + dist * 2.2f).coerceIn(0.28f, 0.85f)
                smoother.x += alpha * (rawX - smoother.x)
                smoother.y += alpha * (rawY - smoother.y)
            }

            val handScale = hypot(
                (middleMcp.x() - wrist.x()).toDouble(),
                (middleMcp.y() - wrist.y()).toDouble()
            ).toFloat().coerceAtLeast(0.05f)

            val pinchDist = hypot(
                (thumbTip.x() - indexTip.x()).toDouble(),
                (thumbTip.y() - indexTip.y()).toDouble()
            ).toFloat() / handScale

            val pinchThreshold = if (smoother.wasPinching) 0.50f else 0.36f
            val isPinching = pinchDist < pinchThreshold
            smoother.wasPinching = isPinching
            val pinchRatio = (1.0f - (pinchDist - 0.30f) / 0.55f).coerceIn(0f, 1f)

            val palmX = (wrist.x() + middleMcp.x()) * 0.5f
            val palmY = (wrist.y() + middleMcp.y()) * 0.5f
            val tipIndices = intArrayOf(8, 12, 16, 20)
            var curledCount = 0
            for (ti in tipIndices) {
                val d = hypot((lms[ti].x() - palmX).toDouble(), (lms[ti].y() - palmY).toDouble()).toFloat() / handScale
                if (d < 0.88f) curledCount++
            }
            val rawFist = curledCount >= 4 && !isPinching
            if (rawFist) smoother.fistFrames++ else {
                smoother.fistFrames = 0
                smoother.fistTriggered = false
            }
            val isFistEdge = if (smoother.fistFrames >= 4 && !smoother.fistTriggered) {
                smoother.fistTriggered = true
                true
            } else {
                false
            }

            val joints = FloatArray(42)
            for (j in 0 until 21) {
                joints[j * 2] = (((lms[j].x() - 0.05f) / 0.90f) * 2.0f - 1.0f).coerceIn(-1.2f, 1.2f)
                joints[j * 2 + 1] = ((0.5f - lms[j].y()) * 2.0f).coerceIn(-1.2f, 1.2f)
            }

            outHands.add(
                TrackedHand(
                    isRight = isRight,
                    pointerX = smoother.x,
                    pointerY = smoother.y,
                    isPinching = isPinching,
                    pinchRatio = pinchRatio,
                    isFist = isFistEdge,
                    joints = joints
                )
            )
        }

        if (outHands.isEmpty()) {
            leftSmoother.initialized = false
            rightSmoother.initialized = false
        }
        statusText = "Hands: ${outHands.size}"
        onHandsUpdated(outHands)
    }

    fun close() {
        handLandmarker?.close()
        handLandmarker = null
        mlExecutor.shutdownNow()
    }
}
