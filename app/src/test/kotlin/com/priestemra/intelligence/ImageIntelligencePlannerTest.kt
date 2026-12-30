package com.priestemra.intelligence

import com.priestemra.camera.CameraMode
import com.priestemra.update.UpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageIntelligencePlannerTest {

    private fun makeProfile(tier: DeviceTier) = DeviceCapabilityProfile(
        tier = tier,
        totalRamMb = when (tier) {
            DeviceTier.ESSENTIAL -> 2048L
            DeviceTier.PLUS -> 6144L
            DeviceTier.ULTRA -> 12288L
        },
        cpuCores = 8,
        apiLevel = 35,
        supportsRawCapture = tier == DeviceTier.ULTRA,
        supportsUltraHdrDisplay = true,
        zslMode = ZslSupportMode.APP_RING_BUFFER,
        backCameraCount = 3,
        maxSensorMegapixels = 50f,
        benchmarkScoreMs = 8L,
        acceleratorLabel = "LiteRT XNNPACK"
    )

    @Test
    fun proModeBypassesLightstackAndAi() {
        val plan = ImageIntelligencePlanner.planForShot(
            profile = makeProfile(DeviceTier.ULTRA),
            mode = CameraMode.PRO,
            activeMoreMode = null,
            zoomRatio = 3.0f,
            sceneLumaNormalized = 0.1f,
            enableAiSetting = true,
            isThermalThrottled = false
        )
        assertEquals(1, plan.burstFrameCount)
        assertFalse(plan.runLightstackMerge)
        assertFalse(plan.runAiReconstruction)
        assertFalse(plan.baseColorScienceOn)
        assertEquals(IngestionPipeline.JPEG_PIPELINE, plan.ingestion)
        assertTrue(plan.planSummary.contains("JPEG"))
    }

    @Test
    fun burstFramesScaleByTierAndThermalState() {
        val nightUltra = ImageIntelligencePlanner.planForShot(
            profile = makeProfile(DeviceTier.ULTRA),
            mode = CameraMode.NIGHT,
            activeMoreMode = null,
            zoomRatio = 1.0f,
            sceneLumaNormalized = 0.10f,
            enableAiSetting = true,
            isThermalThrottled = false
        )
        assertEquals(4, nightUltra.burstFrameCount)
        assertTrue(nightUltra.shouldShowHoldStillRing)

        val nightEssential = ImageIntelligencePlanner.planForShot(
            profile = makeProfile(DeviceTier.ESSENTIAL),
            mode = CameraMode.NIGHT,
            activeMoreMode = null,
            zoomRatio = 1.0f,
            sceneLumaNormalized = 0.10f,
            enableAiSetting = true,
            isThermalThrottled = false
        )
        assertEquals(3, nightEssential.burstFrameCount)
        assertFalse(nightEssential.shouldShowHoldStillRing)

        val throttled = ImageIntelligencePlanner.planForShot(
            profile = makeProfile(DeviceTier.ULTRA),
            mode = CameraMode.PHOTO,
            activeMoreMode = null,
            zoomRatio = 2.0f,
            sceneLumaNormalized = 0.6f,
            enableAiSetting = true,
            isThermalThrottled = true
        )
        assertEquals(1, throttled.burstFrameCount)
        assertFalse(throttled.runAiReconstruction)
    }

    @Test
    fun burstPlanNeverExceedsLightstackRingCapacity() {
        val tiers = listOf(DeviceTier.ESSENTIAL, DeviceTier.PLUS, DeviceTier.ULTRA)
        for (tier in tiers) {
            val plan = ImageIntelligencePlanner.planForShot(
                profile = makeProfile(tier),
                mode = CameraMode.NIGHT,
                activeMoreMode = null,
                zoomRatio = 1.0f,
                sceneLumaNormalized = 0.05f,
                enableAiSetting = true,
                isThermalThrottled = false
            )
            assertTrue("Burst exceeded four-frame Lightstack capacity for $tier", plan.burstFrameCount <= 4)
            assertTrue(plan.burstFrameCount >= 1)
        }
    }

    @Test
    fun aiSettingBehaviorRemainsUnchangedForNonThermalPhoto() {
        val plan = ImageIntelligencePlanner.planForShot(
            profile = makeProfile(DeviceTier.PLUS),
            mode = CameraMode.PHOTO,
            activeMoreMode = null,
            zoomRatio = 1.0f,
            sceneLumaNormalized = 0.6f,
            enableAiSetting = true,
            isThermalThrottled = false
        )
        assertTrue(plan.runAiReconstruction)
    }

    @Test
    fun updateManagerSemverCheckWorks() {
        assertTrue(UpdateManager.isNewerVersion("v2.2.0", "2.1.0"))
        assertTrue(UpdateManager.isNewerVersion("v2.2.1", "2.2.0"))
        assertFalse(UpdateManager.isNewerVersion("v2.2.0", "2.2.0"))
        assertFalse(UpdateManager.isNewerVersion("v2.1.0", "2.2.0"))
    }
}
