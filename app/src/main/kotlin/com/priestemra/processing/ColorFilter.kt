package com.priestemra.processing

import android.graphics.*
import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min

/**
 * Priestemra Looks 2.0:
 * Signature one-swipe photographic styles designed around steady skin, protected skies,
 * and clean shadows — plus Version 2 headline feature: building a custom Look from any reference photo!
 */
enum class FilterPreset(
    val id: String,
    val title: String,
    val description: String,
    val previewColor: Color,
    val grainAmount: Float = 0f,
    val vignetteAmount: Float = 0f
) {
    ORIGINAL("true", "True", "What your eyes saw — balanced, honest color", Color(0xFFEEEEEE)),
    GLOW("glow", "Glow", "Warm, soft highlights, kind to every skin tone", Color(0xFFFFCC80), vignetteAmount = 0.08f),
    PUNCH("punch", "Punch", "Vivid but controlled, built for food and travel", Color(0xFF66BB6A)),
    SLATE("slate", "Slate", "Cool and crisp architectural contrast", Color(0xFF64B5F6)),
    CINE("cine", "Cine", "Lifted shadows, muted cinema color", Color(0xFF26A69A), vignetteAmount = 0.16f),
    FILM("film", "Film", "Gentle analog grain and faded blacks", Color(0xFFFF8A65), grainAmount = 0.035f, vignetteAmount = 0.14f),
    MONO("mono", "Mono", "Deep, rich black and white", Color(0xFF424242), grainAmount = 0.02f, vignetteAmount = 0.12f),
    CUSTOM_MATCH("custom_match", "From Photo", "Custom Look matched from your reference image", Color(0xFFFFD600))
}

data class CustomLookProfile(
    val matrix: FloatArray,
    val name: String = "My Look"
)

object ColorFilterEngine {

    @Volatile
    var customLookMatrix: FloatArray? = null

    /**
     * Generates a 4x5 ColorMatrix for real-time viewfinder & bitmap rendering.
     */
    fun getColorMatrix(preset: FilterPreset, intensity: Float = 1.0f): ColorMatrix {
        val targetMatrix = when (preset) {
            FilterPreset.ORIGINAL -> ColorMatrix()

            FilterPreset.GLOW -> {
                // Warm highlights, soft lift, preserves natural skin warmth without artificial lightening
                ColorMatrix(floatArrayOf(
                    1.08f, 0.03f, 0.00f, 0f, 8f,
                    0.02f, 1.04f, 0.01f, 0f, 4f,
                    -0.02f, 0.00f, 0.94f, 0f, -6f,
                    0f, 0f, 0f, 1f, 0f
                ))
            }

            FilterPreset.PUNCH -> {
                // Vivid yet controlled micro-contrast and crisp greens/blues
                ColorMatrix(floatArrayOf(
                    1.18f, -0.05f, -0.04f, 0f, -4f,
                    -0.04f, 1.18f, -0.04f, 0f, -2f,
                    -0.04f, -0.04f, 1.22f, 0f, 2f,
                    0f, 0f, 0f, 1f, 0f
                ))
            }

            FilterPreset.SLATE -> {
                // Cool, clean, crisp tonal separation
                ColorMatrix(floatArrayOf(
                    1.06f, -0.02f, 0.02f, 0f, -8f,
                    0.00f, 1.09f, 0.03f, 0f, -6f,
                    0.02f, 0.04f, 1.20f, 0f, 6f,
                    0f, 0f, 0f, 1f, 0f
                ))
            }

            FilterPreset.CINE -> {
                // Lifted shadows, subtle teal/amber split, controlled contrast
                ColorMatrix(floatArrayOf(
                    1.08f, -0.04f, -0.06f, 0f, 12f,
                    -0.02f, 1.04f, 0.02f, 0f, 8f,
                    -0.06f, 0.04f, 1.14f, 0f, 14f,
                    0f, 0f, 0f, 1f, 0f
                ))
            }

            FilterPreset.FILM -> {
                // Faded blacks, warm midtones, nostalgic analog feel
                ColorMatrix(floatArrayOf(
                    1.06f, 0.04f, -0.02f, 0f, 14f,
                    0.02f, 1.03f, 0.01f, 0f, 12f,
                    -0.04f, 0.00f, 0.92f, 0f, 10f,
                    0f, 0f, 0f, 1f, 0f
                ))
            }

            FilterPreset.MONO -> {
                // Deep monochrome with sculptural contrast
                val mono = ColorMatrix().apply { setSaturation(0f) }
                val contrast = ColorMatrix(floatArrayOf(
                    1.32f, 0f, 0f, 0f, -22f,
                    0f, 1.32f, 0f, 0f, -22f,
                    0f, 0f, 1.32f, 0f, -22f,
                    0f, 0f, 0f, 1f, 0f
                ))
                contrast.preConcat(mono)
                contrast
            }

            FilterPreset.CUSTOM_MATCH -> {
                val arr = customLookMatrix
                if (arr != null && arr.size == 20) {
                    ColorMatrix(arr)
                } else {
                    ColorMatrix()
                }
            }
        }

        if (intensity >= 0.99f) return targetMatrix

        val identityArr = ColorMatrix().array
        val targetArr = targetMatrix.array
        val resultArr = FloatArray(20)
        val t = intensity.coerceIn(0f, 1f)
        for (i in 0 until 20) {
            resultArr[i] = identityArr[i] + (targetArr[i] - identityArr[i]) * t
        }
        return ColorMatrix(resultArr)
    }

    /**
     * Master Plan 2.0 Signature Feature:
     * Extracts color balance, contrast spread, and shadow/highlight lift from ANY reference
     * photo so Priestemra can synthesize a matching Look immediately!
     */
    fun extractLookFromBitmap(reference: Bitmap): FloatArray {
        val scaled = Bitmap.createScaledBitmap(reference, 64, 64, true)
        val pixels = IntArray(64 * 64)
        scaled.getPixels(pixels, 0, 64, 0, 0, 64, 64)
        if (scaled !== reference) scaled.recycle()

        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0
        var minL = 255f; var maxL = 0f
        var sumSat = 0.0

        for (p in pixels) {
            val r = ((p shr 16) and 0xFF).toFloat()
            val g = ((p shr 8) and 0xFF).toFloat()
            val b = (p and 0xFF).toFloat()
            sumR += r; sumG += g; sumB += b
            val l = 0.299f * r + 0.587f * g + 0.114f * b
            if (l < minL) minL = l
            if (l > maxL) maxL = l
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            if (mx > 1f) sumSat += (mx - mn) / mx
        }

        val count = pixels.size.toFloat()
        val avgR = (sumR / count).toFloat()
        val avgG = (sumG / count).toFloat()
        val avgB = (sumB / count).toFloat()
        val avgGray = max(1f, (avgR + avgG + avgB) / 3f)

        // Subtle tint ratios clamped so extracted Looks stay natural and wearable
        val rGain = (avgR / avgGray).coerceIn(0.88f, 1.18f)
        val gGain = (avgG / avgGray).coerceIn(0.90f, 1.14f)
        val bGain = (avgB / avgGray).coerceIn(0.85f, 1.18f)

        val lumaSpan = (maxL - minL).coerceIn(90f, 255f)
        val contrastScale = (210f / lumaSpan).coerceIn(0.95f, 1.25f)
        val blackLift = (minL * 0.35f).coerceIn(-16f, 20f)

        val matrix = ColorMatrix(
            floatArrayOf(
                rGain * contrastScale, 0f, 0f, 0f, blackLift,
                0f, gGain * contrastScale, 0f, 0f, blackLift,
                0f, 0f, bGain * contrastScale, 0f, blackLift,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val avgSat = (sumSat / count).toFloat()
        val satTarget = (avgSat * 2.2f).coerceIn(0.75f, 1.32f)
        val satMat = ColorMatrix().apply { setSaturation(satTarget) }
        matrix.preConcat(satMat)

        val outArr = matrix.array.copyOf()
        customLookMatrix = outArr
        return outArr
    }

    /**
     * Applies Look matrix + optional subtle vignette / analog grain onto a Bitmap.
     */
    fun applyFilterToBitmap(src: Bitmap, preset: FilterPreset, intensity: Float = 1.0f): Bitmap {
        if (preset == FilterPreset.ORIGINAL || intensity <= 0.01f) {
            return src
        }

        val output = Bitmap.createBitmap(src.width, src.height, src.config ?: Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(getColorMatrix(preset, intensity))
        }
        canvas.drawBitmap(src, 0f, 0f, paint)

        // Optional Look vignette (gentle optical darkening at corners)
        val vig = preset.vignetteAmount * intensity
        if (vig > 0.01f) {
            val cx = output.width / 2f
            val cy = output.height / 2f
            val radius = max(cx, cy) * 1.15f
            val vigPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    cx, cy, radius,
                    intArrayOf(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.argb((vig * 255).toInt().coerceIn(0, 140), 0, 0, 0)
                    ),
                    floatArrayOf(0.55f, 1.0f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, output.width.toFloat(), output.height.toFloat(), vigPaint)
        }
        return output
    }
}
