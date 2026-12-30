package com.priestemra.processing

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Offline pre-processing intelligence.
 *
 * This stage performs lightweight on-device scene statistics before the existing
 * reconstruction engine. It does not upload pixels, load a cloud model, or alter
 * the existing Real-ESRGAN activation policy.
 *
 * The assessment is deliberately conservative: it provides scene diagnostics and
 * processing hints without applying a destructive global filter.
 */
object OfflinePreprocessingIntelligence {

    enum class SceneHint { LOW_LIGHT, HIGH_DYNAMIC_RANGE, LOW_CONTRAST, BALANCED }

    data class Assessment(
        val sceneHint: SceneHint,
        val meanLuma: Float,
        val shadowRatio: Float,
        val highlightRatio: Float,
        val estimatedContrast: Float,
        val suggestedExposureLift: Float,
        val suggestedDenoiseStrength: Float,
        val suggestedSharpenStrength: Float,
        val summary: String
    )

    /**
     * Samples a downscaled grid rather than allocating a second full-resolution
     * pixel buffer. Safe for large camera images and entirely on-device.
     */
    fun assess(bitmap: Bitmap): Assessment {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return fallback()

        val stepX = max(1, width / 96)
        val stepY = max(1, height / 96)
        var count = 0
        var lumaSum = 0.0
        var lumaSquaredSum = 0.0
        var shadows = 0
        var highlights = 0
        var saturationSum = 0.0

        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 16 and 0xFF) / 255.0
                val g = (pixel shr 8 and 0xFF) / 255.0
                val b = (pixel and 0xFF) / 255.0
                val luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
                val maximum = max(r, max(g, b))
                val minimum = min(r, min(g, b))

                lumaSum += luma
                lumaSquaredSum += luma * luma
                saturationSum += if (maximum <= 0.0001) 0.0 else (maximum - minimum) / maximum
                if (luma < 0.12) shadows++
                if (luma > 0.92) highlights++
                count++
                x += stepX
            }
            y += stepY
        }

        if (count == 0) return fallback()
        val mean = (lumaSum / count).toFloat()
        val variance = max(0.0, lumaSquaredSum / count - (lumaSum / count) * (lumaSum / count))
        val contrast = kotlin.math.sqrt(variance).toFloat()
        val shadowRatio = shadows.toFloat() / count
        val highlightRatio = highlights.toFloat() / count
        val meanSaturation = (saturationSum / count).toFloat()

        val hint = when {
            mean < 0.24f || shadowRatio > 0.42f -> SceneHint.LOW_LIGHT
            shadowRatio > 0.12f && highlightRatio > 0.10f -> SceneHint.HIGH_DYNAMIC_RANGE
            contrast < 0.16f -> SceneHint.LOW_CONTRAST
            else -> SceneHint.BALANCED
        }

        // Recommendations only. Actual pixel processing remains owned by the
        // existing image pipeline so this stage cannot unexpectedly change colour.
        val exposureLift = when (hint) {
            SceneHint.LOW_LIGHT -> ((0.34f - mean) * 0.55f).coerceIn(0.04f, 0.16f)
            else -> 0f
        }
        val denoise = when {
            hint == SceneHint.LOW_LIGHT -> 0.65f
            meanSaturation < 0.08f && contrast < 0.20f -> 0.35f
            else -> 0.15f
        }
        val sharpen = when {
            contrast < 0.12f -> 0.25f
            hint == SceneHint.LOW_LIGHT -> 0.18f
            else -> 0.12f
        }

        return Assessment(
            sceneHint = hint,
            meanLuma = mean,
            shadowRatio = shadowRatio,
            highlightRatio = highlightRatio,
            estimatedContrast = contrast,
            suggestedExposureLift = exposureLift,
            suggestedDenoiseStrength = denoise,
            suggestedSharpenStrength = sharpen,
            summary = "Offline pre-analysis: ${hint.name.lowercase().replace('_', ' ')}"
        )
    }


    /**
     * Applies a restrained, scene-adaptive low-light pass.
     *
     * Shadow lift is smoothly gated so highlights and midtones remain stable.
     * Chroma noise is reduced using a small edge-aware cross-neighbour average;
     * luminance detail is retained to avoid the waxy look of blanket blur.
     * The original bitmap is never modified.
     */
    fun applyAdaptiveEnhancement(bitmap: Bitmap, assessment: Assessment): Bitmap {
        if (assessment.sceneHint != SceneHint.LOW_LIGHT ||
            assessment.suggestedExposureLift <= 0f
        ) return bitmap

        val width = bitmap.width
        val height = bitmap.height
        if (width < 3 || height < 3) return bitmap

        val lift = assessment.suggestedExposureLift.coerceIn(0f, 0.16f)
        val denoise = assessment.suggestedDenoiseStrength.coerceIn(0f, 0.65f)
        val sharpenStrength = assessment.suggestedSharpenStrength.coerceIn(0f, 0.3f)
        val lumaHistogram = IntArray(256)
        var histogramSamples = 0

        fun luma(pixel: Int): Float {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            return (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
        }

        for (y in 0 until height step 8) {
            for (x in 0 until width step 8) {
                lumaHistogram[(luma(bitmap.getPixel(x, y)) * 255f).toInt().coerceIn(0, 255)]++
                histogramSamples++
            }
        }
        val percentileTarget = histogramSamples / 100
        var blackPoint = 0
        var blackPointSamples = lumaHistogram[0]
        while (blackPoint < 18 && blackPointSamples <= percentileTarget) {
            blackPoint++
            blackPointSamples += lumaHistogram[blackPoint]
        }
        val contrastStretch = 255f / (255 - blackPoint)
        val outputBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var previousRow = IntArray(width)
        var currentRow = IntArray(width)
        var nextRow = IntArray(width)
        bitmap.getPixels(previousRow, 0, width, 0, 0, width, 1)
        bitmap.getPixels(currentRow, 0, width, 0, 1, width, 1)
        bitmap.getPixels(nextRow, 0, width, 0, 2, width, 1)
        outputBitmap.setPixels(previousRow, 0, width, 0, 0, width, 1)

        for (y in 1 until height - 1) {
            val outputRow = currentRow.copyOf()
            for (x in 1 until width - 1) {
                val pixel = currentRow[x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                val currentLuma = luma(pixel)

                // Smoothly lift only darker tones; highlights receive effectively no gain.
                val shadowGate = ((0.78f - currentLuma) / 0.78f).coerceIn(0f, 1f)
                val liftAmount = lift * shadowGate * shadowGate
                val gain = 1f + liftAmount

                // Estimate local chroma noise from four neighbours, rejecting edges.
                var sumChromaR = 0f
                var sumChromaG = 0f
                var sumChromaB = 0f
                var weightSum = 0f
                for (direction in 0..3) {
                    val neighbour = when (direction) {
                        0 -> currentRow[x - 1]
                        1 -> currentRow[x + 1]
                        2 -> previousRow[x]
                        else -> nextRow[x]
                    }
                    val neighbourLuma = luma(neighbour)
                    val difference = kotlin.math.abs(neighbourLuma - currentLuma) * 255f
                    val weight = (1f - difference / 52f).coerceIn(0f, 1f)
                    // Average chroma residuals, not RGB values, so local luminance detail survives.
                    sumChromaR += (((neighbour shr 16) and 0xFF) - neighbourLuma * 255f) * weight
                    sumChromaG += (((neighbour shr 8) and 0xFF) - neighbourLuma * 255f) * weight
                    sumChromaB += ((neighbour and 0xFF) - neighbourLuma * 255f) * weight
                    weightSum += weight
                }

                val chromaBlend = denoise * shadowGate * 0.22f
                val baseLuma = currentLuma * 255f
                val nr = if (weightSum > 0f) {
                    (baseLuma + (r - baseLuma) * (1f - chromaBlend) +
                        (sumChromaR / weightSum) * chromaBlend).coerceIn(0f, 255f)
                } else r.toFloat()
                val ng = if (weightSum > 0f) {
                    (baseLuma + (g - baseLuma) * (1f - chromaBlend) +
                        (sumChromaG / weightSum) * chromaBlend).coerceIn(0f, 255f)
                } else g.toFloat()
                val nb = if (weightSum > 0f) {
                    (baseLuma + (b - baseLuma) * (1f - chromaBlend) +
                        (sumChromaB / weightSum) * chromaBlend).coerceIn(0f, 255f)
                } else b.toFloat()

                val localLuma = (
                    luma(previousRow[x]) +
                        luma(nextRow[x]) +
                        luma(currentRow[x - 1]) +
                        luma(currentRow[x + 1])
                    ) * 63.75f
                val edge = baseLuma - localLuma
                val sharpen = if (abs(edge) > 3f) {
                    (edge * sharpenStrength).coerceIn(-20f, 20f)
                } else {
                    0f
                }
                fun finishChannel(value: Float) =
                    ((value - blackPoint) * contrastStretch * gain + sharpen).toInt().coerceIn(0, 255)
                val outR = finishChannel(nr)
                val outG = finishChannel(ng)
                val outB = finishChannel(nb)
                outputRow[x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
            outputBitmap.setPixels(outputRow, 0, width, 0, y, width, 1)
            if (y < height - 2) {
                val recycledRow = previousRow
                previousRow = currentRow
                currentRow = nextRow
                nextRow = recycledRow
                bitmap.getPixels(nextRow, 0, width, 0, y + 2, width, 1)
            }
        }
        outputBitmap.setPixels(nextRow, 0, width, 0, height - 1, width, 1)
        return outputBitmap
    }

    private fun fallback() = Assessment(
        sceneHint = SceneHint.BALANCED,
        meanLuma = 0.5f,
        shadowRatio = 0f,
        highlightRatio = 0f,
        estimatedContrast = 0.2f,
        suggestedExposureLift = 0f,
        suggestedDenoiseStrength = 0.15f,
        suggestedSharpenStrength = 0.12f,
        summary = "Offline pre-analysis unavailable"
    )
}
