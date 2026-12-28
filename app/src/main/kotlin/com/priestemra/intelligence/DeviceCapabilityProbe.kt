package com.priestemra.intelligence

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager as AndroidCameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.priestemra.camera.SettingsRepository
import kotlin.math.max
import kotlin.system.measureNanoTime

enum class DeviceTier(val label: String, val maxBurstFrames: Int, val aiTimeBudgetMs: Long) {
    ESSENTIAL("Essential", maxBurstFrames = 3, aiTimeBudgetMs = 2500L),
    PLUS("Plus", maxBurstFrames = 6, aiTimeBudgetMs = 4500L),
    ULTRA("Ultra", maxBurstFrames = 8, aiTimeBudgetMs = 7000L)
}

enum class ZslSupportMode(val label: String) {
    HARDWARE_ZSL("Camera ZSL"),
    APP_RING_BUFFER("App Ring Buffer"),
    FAST_BURST_FALLBACK("Fast Burst")
}

data class DeviceCapabilityProfile(
    val tier: DeviceTier,
    val totalRamMb: Long,
    val cpuCores: Int,
    val apiLevel: Int,
    val supportsRawCapture: Boolean,
    val supportsUltraHdrDisplay: Boolean,
    val zslMode: ZslSupportMode,
    val backCameraCount: Int,
    val maxSensorMegapixels: Float,
    val benchmarkScoreMs: Long,
    val acceleratorLabel: String
)

/**
 * Device Intelligence:
 * Probes camera hardware, memory ceiling, Android API capabilities, and runs a quick
 * compute micro-benchmark on first run (cached across restarts and Android OS updates).
 */
object DeviceCapabilityProbe {
    private const val TAG = "PriestemraDeviceProbe"

    @Volatile
    private var cachedProfile: DeviceCapabilityProfile? = null

    fun getOrProbe(context: Context, settingsRepo: SettingsRepository): DeviceCapabilityProfile {
        cachedProfile?.let { return it }

        // Check cached probe matching current Android OS fingerprint
        settingsRepo.loadCachedDeviceProfile()?.let { cached ->
            cachedProfile = cached
            return cached
        }

        val profile = runProbe(context)
        cachedProfile = profile
        settingsRepo.saveCachedDeviceProfile(profile)
        return profile
    }

    fun getCurrentThermalThrottled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        } catch (_: Throwable) {
            false
        }
    }

    private fun runProbe(context: Context): DeviceCapabilityProfile {
        val totalRamMb = readTotalRamMb(context)
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val apiLevel = Build.VERSION.SDK_INT
        val supportsUltraHdr = apiLevel >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE // Android 14+

        var supportsRaw = false
        var supportsReprocessing = false
        var hardwareLevel = CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED
        var backCount = 0
        var maxMp = 0f

        try {
            val camMgr = context.getSystemService(Context.CAMERA_SERVICE) as? AndroidCameraManager
            if (camMgr != null) {
                for (id in camMgr.cameraIdList) {
                    val chars = camMgr.getCameraCharacteristics(id)
                    val facing = chars.get(CameraCharacteristics.LENS_FACING)
                    if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                        backCount++
                        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                            ?: IntArray(0)
                        if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                            supportsRaw = true
                        }
                        if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING) ||
                            caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING)
                        ) {
                            supportsReprocessing = true
                        }
                        val level = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                            ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
                        if (level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 ||
                            level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL
                        ) {
                            hardwareLevel = level
                        }
                        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)
                        jpegSizes?.forEach { size ->
                            val mp = (size.width.toLong() * size.height.toLong()) / 1_000_000f
                            maxMp = max(maxMp, mp)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Camera2 probe partial failure: ${t.message}")
        }

        // Quick 64x64 synthetic pixel-merge micro-benchmark to gauge sustained throughput
        val benchMs = runMicroBenchmarkMs()

        val zslMode = when {
            supportsReprocessing && !isKnownZslFaultyDevice() -> ZslSupportMode.HARDWARE_ZSL
            totalRamMb >= 2800L -> ZslSupportMode.APP_RING_BUFFER
            else -> ZslSupportMode.FAST_BURST_FALLBACK
        }

        // Tiers follow measured capability + RAM headroom, never hardcoding device models,
        // and never blocking <3GB RAM phones from Essential tier.
        val tier = when {
            totalRamMb >= 7000L && benchMs <= 14L &&
                (supportsRaw || hardwareLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3) -> DeviceTier.ULTRA
            totalRamMb >= 3200L && benchMs <= 30L -> DeviceTier.PLUS
            else -> DeviceTier.ESSENTIAL
        }

        val accelerator = "LiteRT / TFLite XNNPACK ($cpuCores threads)"

        val profile = DeviceCapabilityProfile(
            tier = tier,
            totalRamMb = totalRamMb,
            cpuCores = cpuCores,
            apiLevel = apiLevel,
            supportsRawCapture = supportsRaw,
            supportsUltraHdrDisplay = supportsUltraHdr,
            zslMode = zslMode,
            backCameraCount = backCount,
            maxSensorMegapixels = maxMp,
            benchmarkScoreMs = benchMs,
            acceleratorLabel = accelerator
        )
        Log.i(TAG, "Device Intelligence Probe: $profile")
        return profile
    }

    private fun readTotalRamMb(context: Context): Long {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem / (1024L * 1024L)
        } catch (_: Throwable) {
            4096L
        }
    }

    private fun runMicroBenchmarkMs(): Long {
        return try {
            val size = 128 * 128
            val a = IntArray(size) { it * 17 }
            val b = IntArray(size) { it * 31 }
            var acc = 0L
            val ns = measureNanoTime {
                for (iter in 0 until 4) {
                    for (i in 0 until size) {
                        val p1 = a[i]
                        val p2 = b[i]
                        acc += ((p1 and 0xFF) + (p2 and 0xFF)) shr 1
                    }
                }
            }
            if (acc == -1L) Log.v(TAG, "")
            max(1L, ns / 1_000_000L)
        } catch (_: Throwable) {
            25L
        }
    }

    private fun isKnownZslFaultyDevice(): Boolean {
        // Per-device disable list hook for broken vendor ZSL implementations
        val model = Build.MODEL.lowercase()
        return model.contains("sdk_gphone") || model.contains("emulator")
    }
}
