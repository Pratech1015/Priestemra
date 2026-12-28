package com.priestemra.camera

import android.content.Context
import android.os.Build
import com.priestemra.intelligence.DeviceCapabilityProfile
import com.priestemra.intelligence.DeviceTier
import com.priestemra.intelligence.ZslSupportMode
import com.priestemra.processing.ColorFilterEngine
import com.priestemra.processing.FilterPreset

/**
 * Persists all Priestemra user settings and camera preferences across app restarts
 * using SharedPreferences (synchronous, zero-overhead startup load).
 */
class SettingsRepository(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadSettings(): CameraSettings {
        return CameraSettings(
            enableAiFlagshipUpscaler = prefs.getBoolean(KEY_AI_UPSCALER, true),
            showGridLines = prefs.getBoolean(KEY_GRID_LINES, true),
            showLevelIndicator = prefs.getBoolean(KEY_LEVEL_INDICATOR, true),
            showHistogram = prefs.getBoolean(KEY_HISTOGRAM, false),
            enableWatermark = prefs.getBoolean(KEY_WATERMARK, true),
            enableRawDngCopies = prefs.getBoolean(KEY_RAW_DNG, false),
            shutterSound = prefs.getBoolean(KEY_SHUTTER_SOUND, false),
            autoHdr = prefs.getBoolean(KEY_AUTO_HDR, true),
            highEfficiencyPictures = prefs.getBoolean(KEY_HIGH_EFFICIENCY, false),
            floatingShutterButton = prefs.getBoolean(KEY_FLOATING_SHUTTER, false),
            volumeKeyShutter = prefs.getBoolean(KEY_VOLUME_SHUTTER, true),
            swipeToFlipCamera = prefs.getBoolean(KEY_SWIPE_FLIP, true),
            hapticFeedback = prefs.getBoolean(KEY_HAPTIC_FEEDBACK, true),
            autoCheckUpdates = prefs.getBoolean(KEY_AUTO_UPDATE, true),
            keepUnenhancedOriginals = prefs.getBoolean(KEY_KEEP_ORIGINALS, true)
        )
    }

    fun saveSettings(settings: CameraSettings) {
        prefs.edit()
            .putBoolean(KEY_AI_UPSCALER, settings.enableAiFlagshipUpscaler)
            .putBoolean(KEY_GRID_LINES, settings.showGridLines)
            .putBoolean(KEY_LEVEL_INDICATOR, settings.showLevelIndicator)
            .putBoolean(KEY_HISTOGRAM, settings.showHistogram)
            .putBoolean(KEY_WATERMARK, settings.enableWatermark)
            .putBoolean(KEY_RAW_DNG, settings.enableRawDngCopies)
            .putBoolean(KEY_SHUTTER_SOUND, settings.shutterSound)
            .putBoolean(KEY_AUTO_HDR, settings.autoHdr)
            .putBoolean(KEY_HIGH_EFFICIENCY, settings.highEfficiencyPictures)
            .putBoolean(KEY_FLOATING_SHUTTER, settings.floatingShutterButton)
            .putBoolean(KEY_VOLUME_SHUTTER, settings.volumeKeyShutter)
            .putBoolean(KEY_SWIPE_FLIP, settings.swipeToFlipCamera)
            .putBoolean(KEY_HAPTIC_FEEDBACK, settings.hapticFeedback)
            .putBoolean(KEY_AUTO_UPDATE, settings.autoCheckUpdates)
            .putBoolean(KEY_KEEP_ORIGINALS, settings.keepUnenhancedOriginals)
            .apply()
    }

    fun loadAspectRatio(): AspectRatioMode {
        val name = prefs.getString(KEY_ASPECT_RATIO, AspectRatioMode.RATIO_3_4.name)
        return AspectRatioMode.values().firstOrNull { it.name == name } ?: AspectRatioMode.RATIO_3_4
    }

    fun saveAspectRatio(mode: AspectRatioMode) {
        prefs.edit().putString(KEY_ASPECT_RATIO, mode.name).apply()
    }

    fun loadFlashMode(): FlashMode {
        val name = prefs.getString(KEY_FLASH_MODE, FlashMode.OFF.name)
        return FlashMode.values().firstOrNull { it.name == name } ?: FlashMode.OFF
    }

    fun saveFlashMode(mode: FlashMode) {
        prefs.edit().putString(KEY_FLASH_MODE, mode.name).apply()
    }

    fun loadTimerSeconds(): Int = prefs.getInt(KEY_TIMER_SECONDS, 0)

    fun saveTimerSeconds(seconds: Int) {
        prefs.edit().putInt(KEY_TIMER_SECONDS, seconds).apply()
    }

    fun loadFilter(): FilterPreset {
        // Restore custom Look matrix if saved
        loadCustomLookMatrix()?.let { ColorFilterEngine.customLookMatrix = it }
        val name = prefs.getString(KEY_FILTER, FilterPreset.ORIGINAL.name)
        return FilterPreset.values().firstOrNull { it.name == name } ?: FilterPreset.ORIGINAL
    }

    fun saveFilter(preset: FilterPreset) {
        prefs.edit().putString(KEY_FILTER, preset.name).apply()
    }

    fun saveCustomLookMatrix(matrix: FloatArray) {
        prefs.edit().putString(KEY_CUSTOM_LOOK_MATRIX, matrix.joinToString(",")).apply()
    }

    fun loadCustomLookMatrix(): FloatArray? {
        val raw = prefs.getString(KEY_CUSTOM_LOOK_MATRIX, null) ?: return null
        val floats = raw.split(",").mapNotNull { it.toFloatOrNull() }
        return if (floats.size == 20) floats.toFloatArray() else null
    }

    fun loadCachedDeviceProfile(): DeviceCapabilityProfile? {
        val fp = prefs.getString(KEY_PROBE_FINGERPRINT, null) ?: return null
        if (fp != Build.FINGERPRINT) return null
        return try {
            val tier = DeviceTier.valueOf(prefs.getString(KEY_PROBE_TIER, DeviceTier.PLUS.name)!!)
            val zsl = ZslSupportMode.valueOf(prefs.getString(KEY_PROBE_ZSL, ZslSupportMode.APP_RING_BUFFER.name)!!)
            DeviceCapabilityProfile(
                tier = tier,
                totalRamMb = prefs.getLong(KEY_PROBE_RAM, 4096L),
                cpuCores = prefs.getInt(KEY_PROBE_CORES, 4),
                apiLevel = prefs.getInt(KEY_PROBE_API, Build.VERSION.SDK_INT),
                supportsRawCapture = prefs.getBoolean(KEY_PROBE_RAW, false),
                supportsUltraHdrDisplay = prefs.getBoolean(KEY_PROBE_UHDR, false),
                zslMode = zsl,
                backCameraCount = prefs.getInt(KEY_PROBE_BACK_COUNT, 1),
                maxSensorMegapixels = prefs.getFloat(KEY_PROBE_MAX_MP, 12f),
                benchmarkScoreMs = prefs.getLong(KEY_PROBE_BENCH_MS, 15L),
                acceleratorLabel = prefs.getString(KEY_PROBE_ACCEL, "LiteRT XNNPACK") ?: "LiteRT XNNPACK"
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun saveCachedDeviceProfile(profile: DeviceCapabilityProfile) {
        prefs.edit()
            .putString(KEY_PROBE_FINGERPRINT, Build.FINGERPRINT)
            .putString(KEY_PROBE_TIER, profile.tier.name)
            .putString(KEY_PROBE_ZSL, profile.zslMode.name)
            .putLong(KEY_PROBE_RAM, profile.totalRamMb)
            .putInt(KEY_PROBE_CORES, profile.cpuCores)
            .putInt(KEY_PROBE_API, profile.apiLevel)
            .putBoolean(KEY_PROBE_RAW, profile.supportsRawCapture)
            .putBoolean(KEY_PROBE_UHDR, profile.supportsUltraHdrDisplay)
            .putInt(KEY_PROBE_BACK_COUNT, profile.backCameraCount)
            .putFloat(KEY_PROBE_MAX_MP, profile.maxSensorMegapixels)
            .putLong(KEY_PROBE_BENCH_MS, profile.benchmarkScoreMs)
            .putString(KEY_PROBE_ACCEL, profile.acceleratorLabel)
            .apply()
    }

    fun loadFilterIntensity(): Float = prefs.getFloat(KEY_FILTER_INTENSITY, 1.0f)

    fun saveFilterIntensity(intensity: Float) {
        prefs.edit().putFloat(KEY_FILTER_INTENSITY, intensity).apply()
    }

    fun loadSelectedBackCameraId(): String? = prefs.getString(KEY_BACK_CAMERA_ID, null)

    fun saveSelectedBackCameraId(cameraId: String?) {
        prefs.edit().apply {
            if (cameraId == null) remove(KEY_BACK_CAMERA_ID) else putString(KEY_BACK_CAMERA_ID, cameraId)
        }.apply()
    }

    companion object {
        private const val PREFS_NAME = "priestemra_prefs"
        private const val KEY_AI_UPSCALER = "enable_ai_upscaler"
        private const val KEY_GRID_LINES = "show_grid_lines"
        private const val KEY_LEVEL_INDICATOR = "show_level_indicator"
        private const val KEY_HISTOGRAM = "show_histogram"
        private const val KEY_WATERMARK = "enable_watermark"
        private const val KEY_RAW_DNG = "enable_raw_dng"
        private const val KEY_SHUTTER_SOUND = "shutter_sound"
        private const val KEY_AUTO_HDR = "auto_hdr"
        private const val KEY_HIGH_EFFICIENCY = "high_efficiency"
        private const val KEY_FLOATING_SHUTTER = "floating_shutter"
        private const val KEY_VOLUME_SHUTTER = "volume_shutter"
        private const val KEY_SWIPE_FLIP = "swipe_flip"
        private const val KEY_HAPTIC_FEEDBACK = "haptic_feedback"
        private const val KEY_AUTO_UPDATE = "auto_check_updates"
        private const val KEY_KEEP_ORIGINALS = "keep_unenhanced_originals"
        private const val KEY_CUSTOM_LOOK_MATRIX = "custom_look_matrix"
        private const val KEY_PROBE_FINGERPRINT = "probe_fingerprint"
        private const val KEY_PROBE_TIER = "probe_tier"
        private const val KEY_PROBE_ZSL = "probe_zsl"
        private const val KEY_PROBE_RAM = "probe_ram_mb"
        private const val KEY_PROBE_CORES = "probe_cpu_cores"
        private const val KEY_PROBE_API = "probe_api_level"
        private const val KEY_PROBE_RAW = "probe_supports_raw"
        private const val KEY_PROBE_UHDR = "probe_supports_uhdr"
        private const val KEY_PROBE_BACK_COUNT = "probe_back_count"
        private const val KEY_PROBE_MAX_MP = "probe_max_mp"
        private const val KEY_PROBE_BENCH_MS = "probe_bench_ms"
        private const val KEY_PROBE_ACCEL = "probe_accel"
        private const val KEY_ASPECT_RATIO = "aspect_ratio"
        private const val KEY_FLASH_MODE = "flash_mode"
        private const val KEY_TIMER_SECONDS = "timer_seconds"
        private const val KEY_FILTER = "selected_filter"
        private const val KEY_FILTER_INTENSITY = "filter_intensity"
        private const val KEY_BACK_CAMERA_ID = "selected_back_camera_id"
    }
}
