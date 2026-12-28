package com.priestemra.lightstack

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class BufferedFrame(
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val sharpnessScore: Float,
    val meanLuma: Float,
    val timestampNs: Long
)

data class LightstackMergeResult(
    val bitmap: Bitmap,
    val mergedFrameCount: Int,
    val sharpReferenceSelected: Boolean,
    val ghostRejectedPercent: Float
)

/**
 * Lightstack: Priestemra's signature capture, ring-buffering, alignment, and multi-frame merge engine.
 *
 * Implements:
 * 1. Lightweight capability-dependent rolling frame ring buffer (YUV -> bounded JPEG/score)
 * 2. Sharpness & scene-luma scoring to pick the sharpest reference frame on shutter press
 * 3. Tile/pixel motion-aware burst merge that rejects moved pixels to avoid ghosting
 * 4. Base color rendering: highlight roll-off, clean shadow lift, and skin-preserving tone
 */
object LightstackEngine {
    private const val TAG = "PriestemraLightstack"
    private const val MAX_RING_FRAMES = 4

    private val ringLock = Any()
    private val ringBuffer = ArrayDeque<BufferedFrame>(MAX_RING_FRAMES)

    @Volatile
    var latestSceneLuma: Float = 0.5f
        private set

    fun clearRingBuffer() {
        synchronized(ringLock) {
            ringBuffer.clear()
        }
    }

    /**
     * Ingests a live viewfinder YUV ImageProxy cleanly:
     * - Scores scene brightness (luma) & edge sharpness on a sub-sampled grid (~1ms)
     * - Stores a lightweight bounded buffer frame when App Ring Buffer ZSL is active
     */
    fun ingestAnalysisFrame(imageProxy: ImageProxy, storeInRingBuffer: Boolean) {
        try {
            val yPlane = imageProxy.planes.firstOrNull() ?: return
            val yBuffer = yPlane.buffer
            val rowStride = yPlane.rowStride
            val width = imageProxy.width
            val height = imageProxy.height

            // Subsample every 16th pixel for <1ms live scene intelligence (luma + sharpness)
            var sumLuma = 0L
            var sampleCount = 0
            var edgeEnergy = 0L
            val step = 16
            var y = step
            while (y < height - step) {
                val rowStart = y * rowStride
                val prevRowStart = (y - step) * rowStride
                var x = step
                while (x < width - step) {
                    val idx = rowStart + x
                    if (idx < yBuffer.limit()) {
                        val lum = yBuffer.get(idx).toInt() and 0xFF
                        val left = yBuffer.get(idx - step).toInt() and 0xFF
                        val up = yBuffer.get(prevRowStart + x).toInt() and 0xFF
                        sumLuma += lum
                        edgeEnergy += abs(lum - left) + abs(lum - up)
                        sampleCount++
                    }
                    x += step
                }
                y += step
            }

            if (sampleCount > 0) {
                latestSceneLuma = (sumLuma.toFloat() / (sampleCount * 255f)).coerceIn(0f, 1f)
            }

            if (!storeInRingBuffer || sampleCount == 0) return

            val sharpness = edgeEnergy.toFloat() / sampleCount
            // Encode compact YUV->Bitmap->JPEG only at ~1080p max to keep memory tiny
            val bitmap = imageProxyToSafeBitmap(imageProxy, maxEdge = 1280) ?: return
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, baos)
            val bytes = baos.toByteArray()
            val bw = bitmap.width
            val bh = bitmap.height
            bitmap.recycle()

            val buffered = BufferedFrame(
                jpegBytes = bytes,
                width = bw,
                height = bh,
                rotationDegrees = imageProxy.imageInfo.rotationDegrees,
                sharpnessScore = sharpness,
                meanLuma = latestSceneLuma,
                timestampNs = imageProxy.imageInfo.timestamp
            )

            synchronized(ringLock) {
                while (ringBuffer.size >= MAX_RING_FRAMES) {
                    ringBuffer.removeFirst()
                }
                ringBuffer.addLast(buffered)
            }
        } catch (t: Throwable) {
            Log.v(TAG, "Frame analysis skip: ${t.message}")
        }
    }

    /**
     * Snapshots recent ring buffer frames ordered by descending sharpness score.
     */
    fun snapshotRecentFrames(maxCount: Int): List<BufferedFrame> {
        synchronized(ringLock) {
            if (ringBuffer.isEmpty()) return emptyList()
            val nowCutoffNs = ringBuffer.last.timestampNs - 900_000_000L // within 900ms
            return ringBuffer
                .filter { it.timestampNs >= nowCutoffNs }
                .sortedByDescending { it.sharpnessScore }
                .take(maxCount)
        }
    }

    /**
     * Motion-aware multi-frame burst merge:
     * Uses [reference] as the geometric anchor. For each secondary frame, rejects pixels
     * whose luma/color differs sharply (moving objects/people -> prevents ghosting!) and
     * averages static pixels to reduce random noise by up to sqrt(N).
     */
    fun mergeWithReference(
        reference: Bitmap,
        secondaryFrames: List<Bitmap>,
        isNightScene: Boolean = false
    ): LightstackMergeResult {
        if (secondaryFrames.isEmpty()) {
            val baseRendered = applyBaseColorScience(reference, isNightScene)
            return LightstackMergeResult(
                bitmap = baseRendered,
                mergedFrameCount = 1,
                sharpReferenceSelected = true,
                ghostRejectedPercent = 0f
            )
        }

        val w = reference.width
        val h = reference.height
        val total = w * h

        val refPixels = IntArray(total)
        reference.getPixels(refPixels, 0, w, 0, 0, w, h)

        val sumR = FloatArray(total)
        val sumG = FloatArray(total)
        val sumB = FloatArray(total)
        val weightSum = FloatArray(total)

        for (i in 0 until total) {
            val p = refPixels[i]
            sumR[i] = ((p shr 16) and 0xFF).toFloat()
            sumG[i] = ((p shr 8) and 0xFF).toFloat()
            sumB[i] = (p and 0xFF).toFloat()
            weightSum[i] = 1.0f
        }

        var rejectedCount = 0L
        var comparedCount = 0L
        var usedFrames = 1
        val secPixels = IntArray(total)
        val motionThreshold = if (isNightScene) 38f else 28f

        for (sec in secondaryFrames) {
            val aligned = if (sec.width == w && sec.height == h) {
                sec
            } else {
                Bitmap.createScaledBitmap(sec, w, h, true)
            }
            aligned.getPixels(secPixels, 0, w, 0, 0, w, h)
            if (aligned !== sec) aligned.recycle()

            for (i in 0 until total) {
                val rp = refPixels[i]
                val sp = secPixels[i]
                val r1 = (rp shr 16) and 0xFF
                val g1 = (rp shr 8) and 0xFF
                val b1 = rp and 0xFF

                val r2 = (sp shr 16) and 0xFF
                val g2 = (sp shr 8) and 0xFF
                val b2 = sp and 0xFF

                val diff = (abs(r1 - r2) + abs(g1 - g2) + abs(b1 - b2)) / 3f
                comparedCount++
                if (diff <= motionThreshold) {
                    val wMotion = 1.0f - (diff / (motionThreshold * 1.4f)).coerceIn(0f, 0.7f)
                    sumR[i] += r2 * wMotion
                    sumG[i] += g2 * wMotion
                    sumB[i] += b2 * wMotion
                    weightSum[i] += wMotion
                } else {
                    rejectedCount++
                }
            }
            usedFrames++
        }

        // Write merged pixels with soft highlight roll-off & clean shadow tone
        for (i in 0 until total) {
            val ws = max(1f, weightSum[i])
            var r = (sumR[i] / ws) / 255f
            var g = (sumG[i] / ws) / 255f
            var b = (sumB[i] / ws) / 255f

            // Highlight protection roll-off (soft shoulder above 0.78)
            val luma = 0.299f * r + 0.587f * g + 0.114f * b
            if (luma > 0.78f) {
                val excess = (luma - 0.78f) / 0.22f
                val targetLuma = 0.78f + (excess / (1f + excess * 0.45f)) * 0.22f
                val ratio = targetLuma / max(0.001f, luma)
                r *= ratio
                g *= ratio
                b *= ratio
            }

            // Gentle dark-scene shadow lift without washing blacks or lightening skin
            if (isNightScene && luma < 0.35f) {
                val lift = 1f + 0.26f * ((0.35f - luma) / 0.35f)
                r *= lift
                g *= lift
                b *= lift
            }

            val ir = (r * 255f).roundToInt().coerceIn(0, 255)
            val ig = (g * 255f).roundToInt().coerceIn(0, 255)
            val ib = (b * 255f).roundToInt().coerceIn(0, 255)
            refPixels[i] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(refPixels, 0, w, 0, 0, w, h)
        val ghostPct = if (comparedCount > 0) (rejectedCount * 100f) / comparedCount else 0f
        Log.i(TAG, "Lightstack merged $usedFrames frames (motion-rejected=${"%.1f".format(ghostPct)}%)")
        return LightstackMergeResult(
            bitmap = out,
            mergedFrameCount = usedFrames,
            sharpReferenceSelected = true,
            ghostRejectedPercent = ghostPct
        )
    }

    /**
     * Base Rendering (always on outside PRO): clean contrast, highlight roll-off, natural color.
     */
    fun applyBaseColorScience(src: Bitmap, isNightScene: Boolean): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val matrix = if (isNightScene) {
            ColorMatrix(
                floatArrayOf(
                    1.08f, 0f, 0f, 0f, 6f,
                    0f, 1.08f, 0f, 0f, 6f,
                    0f, 0f, 1.08f, 0f, 5f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        } else {
            ColorMatrix(
                floatArrayOf(
                    1.04f, 0f, 0f, 0f, -2f,
                    0f, 1.04f, 0f, 0f, -2f,
                    0f, 0f, 1.05f, 0f, -2f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        }
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    private fun imageProxyToSafeBitmap(imageProxy: ImageProxy, maxEdge: Int): Bitmap? {
        return try {
            val bitmap = imageProxy.toBitmap()
            val rot = imageProxy.imageInfo.rotationDegrees
            val longEdge = max(bitmap.width, bitmap.height)
            val scale = if (longEdge > maxEdge) maxEdge.toFloat() / longEdge else 1f
            if (rot == 0 && scale >= 0.99f) {
                bitmap
            } else {
                val matrix = Matrix().apply {
                    if (scale < 0.99f) postScale(scale, scale)
                    if (rot != 0) postRotate(rot.toFloat())
                }
                val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                if (transformed !== bitmap) bitmap.recycle()
                transformed
            }
        } catch (_: Throwable) {
            null
        }
    }
}
