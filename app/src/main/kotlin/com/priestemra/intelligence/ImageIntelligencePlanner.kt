package com.priestemra.intelligence

import com.priestemra.camera.CameraMode
import com.priestemra.camera.MoreMode

enum class IngestionPipeline {
    RAW_PIPELINE,
    YUV_PIPELINE,
    JPEG_PIPELINE
}

data class CapturePlan(
    val deviceTier: DeviceTier,
    val zslMode: ZslSupportMode,
    val ingestion: IngestionPipeline,
    val burstFrameCount: Int,
    val shouldShowHoldStillRing: Boolean,
    val runLightstackMerge: Boolean,
    val runAiReconstruction: Boolean,
    val aiMaxInputEdgePx: Int,
    val aiTimeBudgetMs: Long,
    val aiBlendStrength: Float,
    val baseColorScienceOn: Boolean,
    val isThermalThrottled: Boolean,
    val planSummary: String
)

/**
 * Priestemra Image Intelligence (PII) Capture & Processing Planner:
 * Inspects device tier, scene brightness, zoom ratio, and thermal headroom to produce
 * one deterministic execution plan (frames, Lightstack merge, AI crop budget, color science).
 *
 * Notice:
 * - PRO mode bypasses computational enhancement & AI (raw sensor look).
 * - Burst frame counts dynamically adapt (1, 2, 3, 4, 6, or 8 only when justified on Ultra).
 * - Real-ESRGAN is reserved for zoomed crops, compact sensors, or low-res inputs within a time/RAM budget.
 */
object ImageIntelligencePlanner {

    fun planForShot(
        profile: DeviceCapabilityProfile,
        mode: CameraMode,
        activeMoreMode: MoreMode?,
        zoomRatio: Float,
        sceneLumaNormalized: Float, // 0.0 (pitch dark) .. 1.0 (bright daylight)
        enableAiSetting: Boolean,
        isThermalThrottled: Boolean
    ): CapturePlan {
        if (mode == CameraMode.PRO) {
            return CapturePlan(
                deviceTier = profile.tier,
                zslMode = profile.zslMode,
                ingestion = if (profile.supportsRawCapture) IngestionPipeline.RAW_PIPELINE else IngestionPipeline.JPEG_PIPELINE,
                burstFrameCount = 1,
                shouldShowHoldStillRing = false,
                runLightstackMerge = false,
                runAiReconstruction = false,
                aiMaxInputEdgePx = 0,
                aiTimeBudgetMs = 0L,
                aiBlendStrength = 0f,
                baseColorScienceOn = false,
                isThermalThrottled = isThermalThrottled,
                planSummary = "PRO Raw Pipeline (unprocessed)"
            )
        }

        val isDarkScene = mode == CameraMode.NIGHT || sceneLumaNormalized < 0.28f
        val isZoomedCrop = zoomRatio >= 1.85f

        // Lightstack retains at most four frames total (the captured reference plus up to
        // three rolling-buffer frames). Keep the planner within that hard pipeline limit.
        val burstFrames = when {
            isThermalThrottled -> if (isDarkScene) 2 else 1
            mode == CameraMode.NIGHT -> when (profile.tier) {
                DeviceTier.ULTRA -> 4
                DeviceTier.PLUS -> 4
                DeviceTier.ESSENTIAL -> 3
            }
            isDarkScene -> when (profile.tier) {
                DeviceTier.ULTRA -> 4
                DeviceTier.PLUS -> 3
                DeviceTier.ESSENTIAL -> 2
            }
            else -> when (profile.tier) {
                DeviceTier.ULTRA, DeviceTier.PLUS -> 3
                DeviceTier.ESSENTIAL -> 2
            }
        }

        // Reserve Real-ESRGAN AI reconstruction for zoomed crops or low-res sensors within budget
        val allowAi = enableAiSetting && !isThermalThrottled
        val aiMaxEdge = when (profile.tier) {
            DeviceTier.ULTRA -> 720
            DeviceTier.PLUS -> 640
            DeviceTier.ESSENTIAL -> 480
        }
        val aiBudgetMs = if (isThermalThrottled) 1200L else profile.tier.aiTimeBudgetMs

        // Keep blend gentle (avoid plastic invented faces/text on slight zoom)
        val aiBlend = when {
            isZoomedCrop -> 0.85f
            mode == CameraMode.PORTRAIT -> 0.60f
            else -> 0.72f
        }

        val ingestion = when {
            profile.zslMode == ZslSupportMode.APP_RING_BUFFER -> IngestionPipeline.YUV_PIPELINE
            else -> IngestionPipeline.JPEG_PIPELINE
        }

        val summary = buildString {
            append(profile.tier.label)
            append(" · Lightstack ")
            append(burstFrames)
            append("f")
            if (isZoomedCrop && allowAi) append(" + AI Zoom")
            if (activeMoreMode == MoreMode.FOOD) append(" · Food")
            if (isThermalThrottled) append(" (Thermal-safe)")
        }

        return CapturePlan(
            deviceTier = profile.tier,
            zslMode = profile.zslMode,
            ingestion = ingestion,
            burstFrameCount = burstFrames,
            shouldShowHoldStillRing = isDarkScene && burstFrames >= 4,
            runLightstackMerge = burstFrames >= 2,
            runAiReconstruction = allowAi,
            aiMaxInputEdgePx = aiMaxEdge,
            aiTimeBudgetMs = aiBudgetMs,
            aiBlendStrength = aiBlend,
            baseColorScienceOn = true,
            isThermalThrottled = isThermalThrottled,
            planSummary = summary
        )
    }
}
