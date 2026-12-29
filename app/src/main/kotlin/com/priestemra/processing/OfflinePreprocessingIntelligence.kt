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
