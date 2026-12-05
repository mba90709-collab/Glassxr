package com.glassxr.app

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import kotlin.math.hypot

data class TrackedHand(
    val isRight: Boolean,
    val pointerX: Float, // normalized -1..1 in view space
    val pointerY: Float, // normalized -1..1 in view space
    val isPinching: Boolean,
    val isFist: Boolean,
    val joints: FloatArray // 21 * 2 normalized coords (-1..1)
)

class HandTracker(
    context: Context,
    private val onHandsUpdated: (List<TrackedHand>) -> Unit
) {
    private var handLandmarker: HandLandmarker? = null
    private var rgbBuffer: IntArray? = null
    private var reusableBitmap: Bitmap? = null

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

    @Volatile
    var isBusy = false
        private set

    init {
        try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath("hand_landmarker.task")
                .setDelegate(Delegate.GPU)
                .build()

            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.45f)
                .setMinHandPresenceConfidence(0.45f)
                .setMinTrackingConfidence(0.45f)
                .setResultListener { result, _ ->
                    processResult(result)
                    isBusy = false
                }
                .setErrorListener {
                    isBusy = false
                }
                .build()

            handLandmarker = HandLandmarker.createFromOptions(context, options)
        } catch (_: Exception) {
            // Fallback to CPU delegate if GPU delegate fails
            try {
                val baseOptions = BaseOptions.builder()
                    .setModelAssetPath("hand_landmarker.task")
                    .setDelegate(Delegate.CPU)
                    .build()
                val options = HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(baseOptions)
                    .setRunningMode(RunningMode.LIVE_STREAM)
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.45f)
                    .setMinHandPresenceConfidence(0.45f)
                    .setMinTrackingConfidence(0.45f)
                    .setResultListener { result, _ ->
                        processResult(result)
                        isBusy = false
                    }
                    .setErrorListener {
                        isBusy = false
                    }
                    .build()
                handLandmarker = HandLandmarker.createFromOptions(context, options)
            } catch (_: Exception) {
                handLandmarker = null
            }
        }
    }

    fun processYuvImage(image: Image) {
        val landmarker = handLandmarker ?: return
        if (isBusy) return
        isBusy = true

        try {
            val w = image.width
            val h = image.height
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer

            val yRowStride = yPlane.rowStride
            val uvRowStride = uPlane.rowStride
            val uvPixelStride = uPlane.pixelStride

            val total = w * h
            var pixels = rgbBuffer
            if (pixels == null || pixels.size != total) {
                pixels = IntArray(total)
                rgbBuffer = pixels
                reusableBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            }

            var idx = 0
            for (row in 0 until h) {
                val yRowOff = row * yRowStride
                val uvRowOff = (row shr 1) * uvRowStride
                for (col in 0 until w) {
                    val yVal = (yBuf.get(yRowOff + col).toInt() and 0xFF) - 16
                    val uvCol = (col shr 1) * uvPixelStride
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

            val bmp = reusableBitmap!!
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            val mpImage = BitmapImageBuilder(bmp).build()
            landmarker.detectAsync(mpImage, SystemClock.uptimeMillis())
        } catch (_: Exception) {
            isBusy = false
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
            // Rear camera mirrors handedness relative to front-facing perspective
            val isRight = label.equals("Left", ignoreCase = true) || label.equals("Right", ignoreCase = true) && i == 0 && label == "Right"
            val smoother = if (label.equals("Right", ignoreCase = true)) rightSmoother else leftSmoother

            val thumbTip = lms[4]
            val indexTip = lms[8]
            val wrist = lms[0]
            val middleMcp = lms[9]

            // Map camera 0..1 -> -1..1
            val rawX = (indexTip.x() - 0.5f) * 2.0f
            val rawY = (0.5f - indexTip.y()) * 2.0f

            if (!smoother.initialized) {
                smoother.x = rawX
                smoother.y = rawY
                smoother.initialized = true
            } else {
                val alpha = 0.42f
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

            val pinchThreshold = if (smoother.wasPinching) 0.48f else 0.34f
            val isPinching = pinchDist < pinchThreshold
            smoother.wasPinching = isPinching

            // Fist detection: all 4 fingertips close to palm center (wrist/middleMcp)
            val palmX = (wrist.x() + middleMcp.x()) * 0.5f
            val palmY = (wrist.y() + middleMcp.y()) * 0.5f
            val tipIndices = intArrayOf(8, 12, 16, 20)
            var curledCount = 0
            for (ti in tipIndices) {
                val d = hypot((lms[ti].x() - palmX).toDouble(), (lms[ti].y() - palmY).toDouble()).toFloat() / handScale
                if (d < 0.85f) curledCount++
            }
            val rawFist = curledCount >= 4 && !isPinching
            if (rawFist) {
                smoother.fistFrames++
            } else {
                smoother.fistFrames = 0
                smoother.fistTriggered = false
            }
            val isFistEdge = if (smoother.fistFrames >= 5 && !smoother.fistTriggered) {
                smoother.fistTriggered = true
                true
            } else {
                false
            }

            val joints = FloatArray(42)
            for (j in 0 until 21) {
                joints[j * 2] = (lms[j].x() - 0.5f) * 2.0f
                joints[j * 2 + 1] = (0.5f - lms[j].y()) * 2.0f
            }

            outHands.add(
                TrackedHand(
                    isRight = label.equals("Right", ignoreCase = true),
                    pointerX = smoother.x,
                    pointerY = smoother.y,
                    isPinching = isPinching,
                    isFist = isFistEdge,
                    joints = joints
                )
            )
        }

        if (outHands.isEmpty()) {
            leftSmoother.initialized = false
            rightSmoother.initialized = false
        }
        onHandsUpdated(outHands)
    }

    fun close() {
        handLandmarker?.close()
        handLandmarker = null
    }
}
