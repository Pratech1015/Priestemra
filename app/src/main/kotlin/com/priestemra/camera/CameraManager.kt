package com.priestemra.camera

import com.priestemra.processing.BurstFusion

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager as AndroidCameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaActionSound
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.video.VideoCapture
import androidx.core.content.ContextCompat
import androidx.heifwriter.HeifWriter
import androidx.lifecycle.LifecycleOwner
import com.priestemra.intelligence.CapturePlan
import com.priestemra.intelligence.DeviceCapabilityProfile
import com.priestemra.intelligence.DeviceCapabilityProbe
import com.priestemra.intelligence.ImageIntelligencePlanner
import com.priestemra.intelligence.ZslSupportMode
import com.priestemra.lightstack.LightstackEngine
import com.priestemra.processing.ColorFilterEngine
import com.priestemra.processing.ComputationalPhotographyEngine
import com.priestemra.processing.FilterPreset
import com.priestemra.processing.RealAiSuperResolutionEngine
import com.priestemra.processing.OfflinePreprocessingIntelligence
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class CameraManager(private val context: Context) {
    private data class ExposureBracketFrame(val file: File, val evOffset: Float)

    // Fast executor strictly for instant capture & immediate MediaStore save (~100-250ms)
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    // Lightweight executor for viewfinder YUV scene and histogram analysis
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    // Dedicated sequential background executor for Lightstack merge & Real-ESRGAN replacement
    private val aiProcessingExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val shutterSound = MediaActionSound()
    private val heifEncodingSupported by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
            codec.isEncoder && codec.supportedTypes.any { type ->
                type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
            }
        }
    }
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var currentRecording: Recording? = null
    @Volatile
    private var hdrBracketInProgress = false

    var onImageSaved: ((Uri) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onHistogramUpdate: ((FloatArray) -> Unit)? = null

    /**
     * Enumerates ALL back-facing cameras on the device — supporting phones with 2, 3, 4, or more
     * rear lenses across BOTH standalone Camera2 IDs and logical multi-camera physicalCameraIds
     * (used by Samsung, Pixel, OnePlus, Xiaomi, etc.).
     */
    fun getAvailableBackCameras(): List<BackCameraOption> {
        return try {
            val sysCam = context.getSystemService(Context.CAMERA_SERVICE) as AndroidCameraManager
            data class RawLens(
                val id: String,
                val focalMm: Float,
                val parentLogicalId: String?
            )

            val discovered = linkedMapOf<String, RawLens>()

            for (id in sysCam.cameraIdList) {
                val chars = sysCam.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

                val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    chars.physicalCameraIds
                } else {
                    emptySet()
                }

                if (physicalIds.size >= 2) {
                    // Logical multi-camera wrapping 2, 3, 4+ physical lenses (e.g., UW + Main + Tele + Periscope)
                    for (physId in physicalIds) {
                        if (discovered.containsKey(physId)) continue
                        try {
                            val pChars = sysCam.getCameraCharacteristics(physId)
                            val pFacing = pChars.get(CameraCharacteristics.LENS_FACING)
                            if (pFacing == CameraCharacteristics.LENS_FACING_BACK || pFacing == null) {
                                val pFocal = pChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                                    ?.firstOrNull() ?: 0f
                                discovered[physId] = RawLens(
                                    id = physId,
                                    focalMm = pFocal,
                                    parentLogicalId = id
                                )
                            }
                        } catch (_: Throwable) {
                            // Some vendor HALs hide characteristics of restricted physical IDs
                            discovered[physId] = RawLens(id = physId, focalMm = 0f, parentLogicalId = id)
                        }
                    }
                } else {
                    // Standalone back camera ID
                    if (!discovered.containsKey(id)) {
                        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                            ?.firstOrNull() ?: 0f
                        discovered[id] = RawLens(id = id, focalMm = focal, parentLogicalId = null)
                    }
                }
            }

            if (discovered.isEmpty()) return emptyList()

            // Sort from widest (smallest focal length) to longest telephoto
            val sorted = discovered.values.sortedWith(
                compareBy<RawLens> { if (it.focalMm > 0f) it.focalMm else Float.MAX_VALUE }
                    .thenBy { it.id }
            )

            // Estimate primary "1x" lens focal length (typically ~4.3–6.9 mm on smartphones)
            val mainFocal = sorted.firstOrNull { it.focalMm in 3.8f..7.2f }?.focalMm
                ?: sorted.firstOrNull { it.focalMm > 0f }?.focalMm
                ?: 1f

            val usedLabels = mutableMapOf<String, Int>()
            sorted.mapIndexed { idx, raw ->
                val eqZoom = if (raw.focalMm > 0f && mainFocal > 0f) {
                    (raw.focalMm / mainFocal).coerceIn(0.4f, 10.0f)
                } else {
                    1.0f
                }

                val baseLabel = when {
                    sorted.size == 1 -> "Main Back"
                    raw.focalMm > 0f && eqZoom < 0.78f ->
                        String.format(Locale.US, "%.1f× UW", eqZoom)
                    raw.focalMm > 0f && eqZoom in 0.78f..1.25f -> "1× Main"
                    raw.focalMm > 0f && eqZoom > 1.25f -> {
                        val rounded = kotlin.math.round(eqZoom * 10f) / 10f
                        if (rounded == rounded.toInt().toFloat()) {
                            "${rounded.toInt()}× Tele"
                        } else {
                            String.format(Locale.US, "%.1f× Tele", rounded)
                        }
                    }
                    else -> "Back ${idx + 1}"
                }

                val count = (usedLabels[baseLabel] ?: 0) + 1
                usedLabels[baseLabel] = count
                val finalLabel = if (count > 1) "$baseLabel #$count" else baseLabel

                val kindTag = if (raw.parentLogicalId != null) "Physical · Parent ${raw.parentLogicalId}" else "Standalone"
                val detail = if (raw.focalMm > 0f) {
                    String.format(Locale.US, "ID %s · %.1f mm · %s", raw.id, raw.focalMm, kindTag)
                } else {
                    "ID ${raw.id} · $kindTag"
                }

                BackCameraOption(
                    id = raw.id,
                    label = finalLabel,
                    detail = detail,
                    focalLengthMm = raw.focalMm,
                    equivalentZoom = eqZoom,
                    parentLogicalId = raw.parentLogicalId
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed enumerating back cameras: ${t.message}")
            emptyList()
        }
    }

    fun initialize(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        isFrontCamera: Boolean,
        selectedBackCameraId: String? = null,
        aspectRatio: AspectRatioMode = AspectRatioMode.RATIO_3_4,
        flashMode: FlashMode,
        zoomRatio: Float,
        mode: CameraMode = CameraMode.PHOTO,
        onInitialized: () -> Unit
    ) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        // Pre-warm Real-ESRGAN on background AI thread so first enhancement starts immediately
        aiProcessingExecutor.execute {
            RealAiSuperResolutionEngine.initialize(context)
        }
        captureExecutor.execute {
            try {
                shutterSound.load(MediaActionSound.SHUTTER_CLICK)
            } catch (_: Exception) {
            }
        }
        cameraProviderFuture.addListener({
            try {
                cameraProvider = cameraProviderFuture.get()
                bindCameraUseCases(
                    lifecycleOwner = lifecycleOwner,
                    surfaceProvider = surfaceProvider,
                    isFrontCamera = isFrontCamera,
                    selectedBackCameraId = selectedBackCameraId,
                    aspectRatio = aspectRatio,
                    flashMode = flashMode,
                    zoomRatio = zoomRatio,
                    mode = mode
                )
                onInitialized()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize CameraProvider", e)
                onError?.invoke("Camera init failed: ${e.localizedMessage}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    fun bindCameraUseCases(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        isFrontCamera: Boolean,
        selectedBackCameraId: String? = null,
        aspectRatio: AspectRatioMode = AspectRatioMode.RATIO_3_4,
        flashMode: FlashMode,
        zoomRatio: Float,
        mode: CameraMode = CameraMode.PHOTO
    ) {
        val provider = cameraProvider ?: return

        val selectedOption = if (!isFrontCamera && !selectedBackCameraId.isNullOrEmpty()) {
            getAvailableBackCameras().firstOrNull { it.id == selectedBackCameraId }
        } else {
            null
        }
        // For physical sub-cameras inside a logical multi-camera, bind the parent logical ID
        // and switch zoom/optical lens via its equivalent zoom ratio so CameraX never crashes.
        val bindTargetCameraId = selectedOption?.parentLogicalId ?: selectedBackCameraId
        val targetZoom = if (selectedOption?.parentLogicalId != null) {
            selectedOption.equivalentZoom
        } else {
            zoomRatio
        }

        val cameraSelector = if (isFrontCamera) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else if (!bindTargetCameraId.isNullOrEmpty()) {
            CameraSelector.Builder()
                .addCameraFilter { cameraInfos ->
                    val matched = cameraInfos.filter { info ->
                        try {
                            Camera2CameraInfo.from(info).cameraId == bindTargetCameraId
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    matched.ifEmpty {
                        cameraInfos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                    }
                }
                .build()
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        val ratioStrategy = when (aspectRatio) {
            AspectRatioMode.RATIO_9_16, AspectRatioMode.RATIO_FULL ->
                AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
            AspectRatioMode.RATIO_3_4, AspectRatioMode.RATIO_1_1 ->
                AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        }

        val previewResolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(ratioStrategy)
            .build()

        // Preview
        preview = Preview.Builder()
            .setResolutionSelector(previewResolutionSelector)
            .build()
            .also {
                it.setSurfaceProvider(surfaceProvider)
            }

        // ImageCapture
        val captureFlashMode = when (flashMode) {
            FlashMode.ON -> ImageCapture.FLASH_MODE_ON
            FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
            FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF
        }

        val captureResolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(ratioStrategy)
            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            .build()

        imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setFlashMode(captureFlashMode)
            .setResolutionSelector(captureResolutionSelector)
            .build()

        videoCapture = if (mode == CameraMode.VIDEO) {
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HIGHEST))
                .build()
            VideoCapture.withOutput(recorder)
        } else {
            null
        }

        imageAnalysis = if (mode != CameraMode.VIDEO) {
            ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { analysis ->
                    var lastHistogramTimeMs = 0L
                    analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                        try {
                            LightstackEngine.ingestAnalysisFrame(imageProxy, storeInRingBuffer = false)
                            val now = System.currentTimeMillis()
                            if (now - lastHistogramTimeMs >= 180L) {
                                lastHistogramTimeMs = now
                                onHistogramUpdate?.invoke(calculateLumaHistogram(imageProxy))
                            }
                        } finally {
                            imageProxy.close()
                        }
                    }
                }
        } else {
            null
        }

        val useCases = mutableListOf<UseCase>()
        preview?.let(useCases::add)
        imageCapture?.let(useCases::add)
        if (mode == CameraMode.VIDEO) {
            videoCapture?.let(useCases::add)
        } else {
            imageAnalysis?.let(useCases::add)
        }

        try {
            provider.unbindAll()
            LightstackEngine.clearRingBuffer()
            camera = provider.bindToLifecycle(lifecycleOwner, cameraSelector, *useCases.toTypedArray())
            setZoomRatio(targetZoom)
        } catch (e: Exception) {
            Log.e(TAG, "Use case binding failed", e)
            // Safe fallback to default back camera if selected lens failed to bind
            if (!isFrontCamera && !selectedBackCameraId.isNullOrEmpty()) {
                try {
                    provider.unbindAll()
                    LightstackEngine.clearRingBuffer()
                    camera = provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        *useCases.toTypedArray()
                    )
                    setZoomRatio(targetZoom)
                    return
                } catch (_: Exception) {
                }
            }
            onError?.invoke("Failed to bind camera: ${e.localizedMessage}")
        }
    }

    fun setFlashMode(flashMode: FlashMode) {
        val captureFlashMode = when (flashMode) {
            FlashMode.ON -> ImageCapture.FLASH_MODE_ON
            FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
            FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF
        }
        imageCapture?.flashMode = captureFlashMode
    }

    fun setZoomRatio(ratio: Float) {
        camera?.cameraControl?.setZoomRatio(ratio)
    }

    /**
     * Adjusts hardware exposure compensation from a normalized slider value (-1.0f .. +1.0f).
     */
    fun setFocusExposureNormalized(normalizedEv: Float) {
        val cam = camera ?: return
        val exposureState = cam.cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return
        val range = exposureState.exposureCompensationRange
        val clamped = normalizedEv.coerceIn(-1f, 1f)
        val index = if (clamped >= 0f) {
            (clamped * range.upper).toInt()
        } else {
            (-clamped * range.lower).toInt()
        }.coerceIn(range.lower, range.upper)
        cam.cameraControl.setExposureCompensationIndex(index)
    }

    fun playShutterSound() {
        try {
            shutterSound.play(MediaActionSound.SHUTTER_CLICK)
        } catch (_: Exception) {
        }
    }

    fun getZoomState() = camera?.cameraInfo?.zoomState

    private fun calculateLumaHistogram(image: ImageProxy): FloatArray {
        val plane = image.planes.firstOrNull() ?: return FloatArray(32)
        val buffer = plane.buffer
        val bins = IntArray(32)
        val xStep = (image.width / 256).coerceAtLeast(1)
        val yStep = (image.height / 144).coerceAtLeast(1)
        val start = buffer.position()
        var maxBin = 0
        var y = 0
        while (y < image.height) {
            var x = 0
            while (x < image.width) {
                val offset = start + y * plane.rowStride + x * plane.pixelStride
                if (offset < buffer.limit()) {
                    val luma = buffer.get(offset).toInt() and 0xFF
                    val bin = luma ushr 3
                    bins[bin]++
                    maxBin = maxOf(maxBin, bins[bin])
                }
                x += xStep
            }
            y += yStep
        }
        if (maxBin == 0) return FloatArray(32)
        return FloatArray(32) { bins[it].toFloat() / maxBin }
    }

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    fun getCameraControlCapabilities(): CameraControlCapabilities {
        val cam = camera ?: return CameraControlCapabilities()
        val cameraInfo = cam.cameraInfo
        val exposureState = cameraInfo.exposureState
        val evRange = exposureState.exposureCompensationRange
        val evStep = exposureState.exposureCompensationStep.toFloat().takeIf { it > 0f } ?: (1f / 3f)
        val physicalId = try {
            val extInfo = androidx.camera.camera2.interop.Camera2CameraInfo.from(cameraInfo)
            extInfo.cameraId
        } catch (_: Throwable) {
            null
        } ?: return CameraControlCapabilities(
            supportsExposureCompensation = exposureState.isExposureCompensationSupported &&
                evRange.lower < evRange.upper,
            exposureCompensationRange = evRange.lower..evRange.upper,
            exposureCompensationStep = evStep
        )

        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as AndroidCameraManager
            val characteristics = cameraManager.getCameraCharacteristics(physicalId)
            val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?: IntArray(0)
            val sensitivityRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exposureTimeRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val supportsManualSensor =
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities &&
                    sensitivityRange != null && exposureTimeRange != null
            val minFocusDistance = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
            val awbModes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
            val maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            val awbPresets = listOf(
                2800 to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
                4000 to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
                5500 to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
                6500 to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
                7500 to CaptureRequest.CONTROL_AWB_MODE_SHADE
            )
            val availableWhiteBalanceKelvin = listOf(0) +
                awbPresets.map { (kelvin, mode) -> kelvin to mode }
                    .filter { (_, mode) -> mode in awbModes }
                    .map { (kelvin, _) -> kelvin }

            CameraControlCapabilities(
                supportsManualIso = supportsManualSensor,
                supportsManualShutter = supportsManualSensor,
                supportsExposureCompensation = exposureState.isExposureCompensationSupported &&
                    evRange.lower < evRange.upper,
                supportsManualFocus = (minFocusDistance ?: 0f) > 0f,
                supportsFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
                supportsWhiteBalance = availableWhiteBalanceKelvin.size > 1,
                supportsMetering = maxAeRegions > 0 &&
                    characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) != null,
                availableWhiteBalanceKelvin = availableWhiteBalanceKelvin,
                isoRange = sensitivityRange?.let { it.lower..it.upper },
                exposureTimeRangeNs = exposureTimeRange?.let { it.lower..it.upper },
                maxFocusDiopters = minFocusDistance ?: 0f,
                exposureCompensationRange = evRange.lower..evRange.upper,
                exposureCompensationStep = evStep
            )
        } catch (_: Throwable) {
            CameraControlCapabilities(
                supportsExposureCompensation = exposureState.isExposureCompensationSupported &&
                    evRange.lower < evRange.upper,
                exposureCompensationRange = evRange.lower..evRange.upper,
                exposureCompensationStep = evStep
            )
        }
    }

    fun supportsHeifEncoding(): Boolean = heifEncodingSupported

    fun focusOnPoint(x: Float, y: Float, previewWidth: Float, previewHeight: Float) {
        val cam = camera ?: return
        val factory = SurfaceOrientedMeteringPointFactory(previewWidth, previewHeight)
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    /**
     * Instant Async Photo Capture with In-Place Background AI Replacement:
     *
     * 1. Immediately rotates and writes the captured photo to MediaStore (~100-250ms) and
     *    notifies the UI so the photo appears in the gallery instantly with zero shutter wait.
     * 2. If enhancement is needed (AI super-resolution, Portrait bokeh, Night stacking, Food mode,
     *    LUT filter, or watermark), queues the raw frame on [aiProcessingExecutor].
     * 3. Once background processing completes, replaces the exact same MediaStore URI in-place
     *    (no duplicate photos) and notifies [onEnhancementComplete] to refresh the UI.
     */
    fun takePicture(
        mode: CameraMode,
        aspectRatio: AspectRatioMode = AspectRatioMode.RATIO_3_4,
        zoomRatio: Float = 1.0f,
        deviceProfile: DeviceCapabilityProfile? = null,
        filter: FilterPreset,
        filterIntensity: Float,
        portraitBlurLevel: Int,
        portraitEffect: PortraitEffect = PortraitEffect.BLUR,
        activeMoreMode: MoreMode? = null,
        enableAiUpscaler: Boolean = true,
        autoHdr: Boolean = false,
        highEfficiencyPictures: Boolean = false,
        enableWatermark: Boolean,
        enableShutterSound: Boolean = false,
        keepUnenhancedOriginals: Boolean = true,
        sceneAwareTone: Boolean = true,
        onInstantSaved: (uri: Uri, willEnhanceInBackground: Boolean, originalPath: String?, plan: CapturePlan?) -> Unit,
        onEnhancementComplete: (uri: Uri, wasAiReconstructed: Boolean, pipelineNote: String?) -> Unit
    ) {
        if (hdrBracketInProgress) {
            onError?.invoke("HDR capture is still completing")
            return
        }
        val capture = imageCapture ?: return
        val hdrRequested = autoHdr && mode == CameraMode.PHOTO &&
            capture.flashMode == ImageCapture.FLASH_MODE_OFF &&
            getCameraControlCapabilities().supportsExposureCompensation
        if (hdrRequested) hdrBracketInProgress = true

        if (enableShutterSound) {
            playShutterSound()
        }

        // Ask Priestemra Image Intelligence (PII) Planner for this shot's capture & merge plan
        val profile = deviceProfile ?: DeviceCapabilityProbe.getOrProbe(context, SettingsRepository(context))
        val plan = ImageIntelligencePlanner.planForShot(
            profile = profile,
            mode = mode,
            activeMoreMode = activeMoreMode,
            zoomRatio = zoomRatio,
            sceneLumaNormalized = LightstackEngine.latestSceneLuma,
            enableAiSetting = enableAiUpscaler,
            isThermalThrottled = DeviceCapabilityProbe.getCurrentThermalThrottled(context)
        )
        // Capture to a unique temporary cache file
        val timestamp = System.currentTimeMillis()
        val rawTempFile = File(context.cacheDir, "priestemra_raw_${timestamp}_${UUID.randomUUID()}.jpg")
        val outputOptions = ImageCapture.OutputFileOptions.Builder(rawTempFile).build()

        capture.takePicture(
            outputOptions,
            captureExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    try {
                        // Fast read of EXIF orientation
                        val rotationDegrees = readExifRotationDegrees(rawTempFile)

                        // Save an immediate viewable copy to MediaStore so the gallery shows it INSTANTLY
                        val initialUri = saveInitialFileToMediaStore(
                            rawTempFile,
                            rotationDegrees,
                            aspectRatio
                        )
                        if (initialUri == null) {
                            rawTempFile.delete()
                            hdrBracketInProgress = false
                            ContextCompat.getMainExecutor(context).execute {
                                onError?.invoke("Failed to create gallery entry")
                            }
                            return
                        }

                        val needsAi = plan.runAiReconstruction
                        val needsLightstack = plan.runLightstackMerge
                        val needsModeProcessing = mode == CameraMode.PORTRAIT ||
                                mode == CameraMode.NIGHT ||
                                activeMoreMode == MoreMode.FOOD
                        val needsFilter = filter != FilterPreset.ORIGINAL && filterIntensity > 0.01f
                        val needsHdr = hdrRequested
                        val willEnhance = (mode != CameraMode.PRO &&
                                (needsAi || needsLightstack || needsModeProcessing || needsFilter)) ||
                                highEfficiencyPictures ||
                                enableWatermark || needsHdr

                        // Trust rule: Keep an unenhanced original copy for instant Before/After Compare
                        val savedOriginalPath = if (willEnhance && keepUnenhancedOriginals) {
                            saveOriginalSnapshotCopy(rawTempFile, rotationDegrees, aspectRatio, timestamp)
                        } else {
                            null
                        }

                        // Notify UI immediately — zero wait for the user!
                        ContextCompat.getMainExecutor(context).execute {
                            onInstantSaved(initialUri, willEnhance, savedOriginalPath, plan)
                            onImageSaved?.invoke(initialUri)
                        }

                        if (!willEnhance) {
                            rawTempFile.delete()
                            return
                        }

                        val enqueueProcessing: (List<File>, List<ExposureBracketFrame>) -> Unit =
                            { burstFiles, bracketFrames ->
                                aiProcessingExecutor.execute {
                                    processAndReplaceInPlace(
                                        targetUri = initialUri,
                                        rawFile = rawTempFile,
                                        rotationDegrees = rotationDegrees,
                                        aspectRatio = aspectRatio,
                                        mode = mode,
                                        plan = plan,
                                        burstFiles = burstFiles,
                                        sceneAwareTone = sceneAwareTone,
                                        bracketFrames = bracketFrames,
                                        filter = filter,
                                        filterIntensity = filterIntensity,
                                        portraitBlurLevel = portraitBlurLevel,
                                        portraitEffect = portraitEffect,
                                        activeMoreMode = activeMoreMode,
                                        enableWatermark = enableWatermark,
                                        highEfficiencyPictures = highEfficiencyPictures,
                                        onEnhancementComplete = onEnhancementComplete
                                    )
                                }
                            }
                        val extraFrames = if (needsLightstack && capture.flashMode == ImageCapture.FLASH_MODE_OFF) {
                            (plan.burstFrameCount - 1).coerceAtLeast(0)
                        } else 0
                        captureBurst(capture, extraFrames, emptyList()) { burstFiles ->
                            if (needsHdr) {
                                captureExposureBracket(capture) { bracketFrames ->
                                    if (bracketFrames.isEmpty()) {
                                        onError?.invoke("HDR bracketing failed; standard photo was saved")
                                    }
                                    enqueueProcessing(burstFiles, bracketFrames)
                                }
                            } else {
                                enqueueProcessing(burstFiles, emptyList())
                            }
                        }
                    } catch (t: Throwable) {
                        rawTempFile.delete()
                        Log.e(TAG, "Error in instant capture save", t)
                        hdrBracketInProgress = false
                        ContextCompat.getMainExecutor(context).execute {
                            this@CameraManager.onError?.invoke("Capture save error: ${t.localizedMessage}")
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    rawTempFile.delete()
                    hdrBracketInProgress = false
                    Log.e(TAG, "Photo capture failed: ${exception.message}", exception)
                    ContextCompat.getMainExecutor(context).execute {
                        this@CameraManager.onError?.invoke("Capture failed: ${exception.localizedMessage}")
                    }
                }
            }
        )
    }

    private fun captureExposureBracket(
        capture: ImageCapture,
        onComplete: (List<ExposureBracketFrame>) -> Unit
    ) {
        hdrBracketInProgress = true
        fun complete(frames: List<ExposureBracketFrame>) {
            hdrBracketInProgress = false
            onComplete(frames)
        }
        val main = ContextCompat.getMainExecutor(context)
        main.execute {
            val activeCamera = camera
            val exposure = activeCamera?.cameraInfo?.exposureState
            if (activeCamera == null || exposure == null ||
                !exposure.isExposureCompensationSupported
            ) {
                complete(emptyList())
                return@execute
            }

            val originalIndex = exposure.exposureCompensationIndex
            val stepEv = exposure.exposureCompensationStep.toFloat()
            if (stepEv <= 0f) {
                complete(emptyList())
                return@execute
            }

            val range = exposure.exposureCompensationRange
            val requestedIndices = listOf(
                (originalIndex - (2f / stepEv).roundToInt()).coerceIn(range.lower, range.upper),
                (originalIndex + (1.3f / stepEv).roundToInt()).coerceIn(range.lower, range.upper)
            ).distinct().filter { it != originalIndex }

            fun restoreAndFinish(frames: List<ExposureBracketFrame>) {
                try {
                    val restore = activeCamera.cameraControl.setExposureCompensationIndex(originalIndex)
                    restore.addListener({ complete(frames) }, main)
                } catch (t: Throwable) {
                    Log.w(TAG, "Could not restore exposure after HDR bracket", t)
                    complete(frames)
                }
            }

            fun captureNext(position: Int, frames: List<ExposureBracketFrame>) {
                if (position >= requestedIndices.size) {
                    restoreAndFinish(frames)
                    return
                }

                val index = requestedIndices[position]
                val applyExposure = try {
                    activeCamera.cameraControl.setExposureCompensationIndex(index)
                } catch (t: Throwable) {
                    Log.w(TAG, "Could not set HDR bracket exposure", t)
                    captureNext(position + 1, frames)
                    return
                }

                applyExposure.addListener({
                    val applied = try {
                        applyExposure.get()
                        true
                    } catch (t: Throwable) {
                        Log.w(TAG, "HDR bracket exposure request failed", t)
                        false
                    }
                    if (!applied) {
                        captureNext(position + 1, frames)
                        return@addListener
                    }

                    val file = File(context.cacheDir, "priestemra_hdr_${UUID.randomUUID()}.jpg")
                    try {
                        capture.takePicture(
                            ImageCapture.OutputFileOptions.Builder(file).build(),
                            captureExecutor,
                            object : ImageCapture.OnImageSavedCallback {
                                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                                    val deltaEv = (index - originalIndex) * stepEv
                                    main.execute {
                                        captureNext(position + 1, frames + ExposureBracketFrame(file, deltaEv))
                                    }
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    file.delete()
                                    Log.w(TAG, "HDR bracket frame capture failed", exception)
                                    main.execute { captureNext(position + 1, frames) }
                                }
                            }
                        )
                    } catch (t: Throwable) {
                        file.delete()
                        Log.w(TAG, "HDR bracket capture could not start", t)
                        captureNext(position + 1, frames)
                    }
                }, main)
            }

            captureNext(0, emptyList())
        }
    }

    /** Takes extra full-res stills one after another; keeps whatever succeeded. */
    private fun captureBurst(capture: ImageCapture, remaining: Int, done: List<File>, onDone: (List<File>) -> Unit) {
        if (remaining <= 0) return onDone(done)
        val file = File(context.cacheDir, "priestemra_burst_${UUID.randomUUID()}.jpg")
        ContextCompat.getMainExecutor(context).execute {
            try {
                capture.takePicture(
                    ImageCapture.OutputFileOptions.Builder(file).build(),
                    captureExecutor,
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(results: ImageCapture.OutputFileResults) =
                            captureBurst(capture, remaining - 1, done + file, onDone)

                        override fun onError(exception: ImageCaptureException) {
                            file.delete()
                            Log.w(TAG, "Burst frame capture failed", exception)
                            onDone(done)
                        }
                    }
                )
            } catch (t: Throwable) {
                file.delete()
                Log.w(TAG, "Burst frame capture could not start", t)
                onDone(done)
            }
        }
    }

    private fun readExifRotationDegrees(file: File): Int {
        return try {
            val exif = android.media.ExifInterface(file.absolutePath)
            val orientation = exif.getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL
            )
            when (orientation) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not extract EXIF rotation: ${e.message}")
            0
        }
    }

    private fun decodeSafeBitmap(file: File, maxLongEdge: Int = 2560): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            val srcMax = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
            var sampleSize = 1
            while (srcMax / sampleSize > maxLongEdge * 2) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        } catch (t: Throwable) {
            Log.e(TAG, "Safe bitmap decode failed: ${t.message}")
            null
        }
    }

    private fun cropToAspectRatio(bitmap: Bitmap, aspectRatio: AspectRatioMode): Bitmap {
        val targetRatio = aspectRatio.ratio
        if (targetRatio <= 0f) return bitmap // FULL: keep sensor frame
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return bitmap
        val currentRatio = w.toFloat() / h.toFloat()
        // Already matches closely
        if (kotlin.math.abs(currentRatio - targetRatio) < 0.02f) return bitmap

        val cropW: Int
        val cropH: Int
        if (currentRatio > targetRatio) {
            cropH = h
            cropW = (h * targetRatio).toInt().coerceIn(1, w)
        } else {
            cropW = w
            cropH = (w / targetRatio).toInt().coerceIn(1, h)
        }
        val x = (w - cropW) / 2
        val y = (h - cropH) / 2
        return try {
            val cropped = Bitmap.createBitmap(bitmap, x, y, cropW, cropH)
            if (cropped !== bitmap) bitmap.recycle()
            cropped
        } catch (t: Throwable) {
            bitmap
        }
    }

    private fun saveInitialFileToMediaStore(
        rawFile: File,
        rotationDegrees: Int,
        aspectRatio: AspectRatioMode
    ): Uri? {
        val name = SimpleDateFormat(FILENAME_FORMAT, Locale.US).format(System.currentTimeMillis())
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Priestemra_$name.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Priestemra")
            }
        }

        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
            ?: return null

        try {
            val needsCrop = aspectRatio == AspectRatioMode.RATIO_1_1 ||
                    aspectRatio == AspectRatioMode.RATIO_9_16 ||
                    aspectRatio == AspectRatioMode.RATIO_3_4
            if (rotationDegrees == 0 && !needsCrop) {
                // Ultra-fast raw byte copy (<10ms!)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    rawFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                } ?: throw IllegalStateException("Could not open JPEG gallery output")
            } else {
                var decoded = decodeSafeBitmap(rawFile, maxLongEdge = 3200)
                if (decoded != null) {
                    try {
                        if (rotationDegrees != 0) {
                            val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                            if (rotated !== decoded) decoded.recycle()
                            decoded = rotated
                        }
                        decoded = cropToAspectRatio(decoded, aspectRatio)
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            if (!decoded.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                                throw IllegalStateException("JPEG compression failed")
                            }
                        } ?: throw IllegalStateException("Could not open JPEG gallery output")
                    } finally {
                        if (!decoded.isRecycled) decoded.recycle()
                    }
                } else {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            rawFile.inputStream().use { input -> input.copyTo(out) }
                        } ?: throw IllegalStateException("Could not open JPEG gallery output")
                }
            }
            return uri
        } catch (t: Throwable) {
            Log.e(TAG, "Failed writing initial photo to MediaStore", t)
            context.contentResolver.delete(uri, null, null)
            return null
        }
    }

    private fun writeHeif(bitmap: Bitmap, destination: File) {
        val writer = HeifWriter.Builder(
            destination.absolutePath,
            bitmap.width,
            bitmap.height,
            HeifWriter.INPUT_MODE_BITMAP
        ).setQuality(92).build()
        try {
            writer.start()
            writer.addBitmap(bitmap)
            writer.stop(10_000)
        } finally {
            writer.close()
        }
        if (!destination.isFile || destination.length() == 0L) {
            throw IllegalStateException("HEIF encoder produced no output")
        }
    }

    private fun saveOriginalSnapshotCopy(
        rawFile: File,
        rotationDegrees: Int,
        aspectRatio: AspectRatioMode,
        timestamp: Long
    ): String? {
        return try {
            val origDir = File(context.filesDir, "originals").apply { mkdirs() }
            // Keep originals bounded to latest 15 captures to respect device storage
            val existing = origDir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
            existing.drop(14).forEach { it.delete() }

            val outFile = File(origDir, "orig_$timestamp.jpg")
            var decoded = decodeSafeBitmap(rawFile, maxLongEdge = 2048) ?: return null
            if (rotationDegrees != 0) {
                val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                if (rotated !== decoded) decoded.recycle()
                decoded = rotated
            }
            decoded = cropToAspectRatio(decoded, aspectRatio)
            FileOutputStream(outFile).use { out ->
                decoded.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            decoded.recycle()
            outFile.absolutePath
        } catch (t: Throwable) {
            Log.w(TAG, "Could not save original snapshot: ${t.message}")
            null
        }
    }

    private fun processAndReplaceInPlace(
        sceneAwareTone: Boolean,
        targetUri: Uri,
        rawFile: File,
        rotationDegrees: Int,
        aspectRatio: AspectRatioMode,
        mode: CameraMode,
        plan: CapturePlan,
        burstFiles: List<File>,
        bracketFrames: List<ExposureBracketFrame>,
        filter: FilterPreset,
        filterIntensity: Float,
        portraitBlurLevel: Int,
        portraitEffect: PortraitEffect,
        activeMoreMode: MoreMode?,
        enableWatermark: Boolean,
        highEfficiencyPictures: Boolean,
        onEnhancementComplete: (uri: Uri, wasAiReconstructed: Boolean, pipelineNote: String?) -> Unit
    ) {
        try {
            var bitmap = decodeSafeBitmap(rawFile, maxLongEdge = 2560)
            var needsFinish = false

            if (bitmap == null) {
                rawFile.delete()
                burstFiles.forEach { it.delete() }
                bracketFrames.forEach { it.file.delete() }
                ContextCompat.getMainExecutor(context).execute {
                    onEnhancementComplete(
                        targetUri,
                        false,
                        if (highEfficiencyPictures) "HEIF export failed; JPEG capture retained" else plan.planSummary
                    )
                }
                return
            }

            if (rotationDegrees != 0) {
                val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                if (rotated !== bitmap) {
                    bitmap.recycle()
                    bitmap = rotated
                }
            }

            // Apply exact aspect ratio crop so saved image matches live viewfinder
            bitmap = cropToAspectRatio(bitmap, aspectRatio)

            var wasAiReconstructed = false
            var pipelineDetail = plan.planSummary

            // 1. Full-resolution burst fusion, then tone and detail finishing (skipped in PRO mode)
            if (mode != CameraMode.PRO) {
                var frames: List<Bitmap> = emptyList()
                try {
                    val night = mode == CameraMode.NIGHT
                    frames = burstFiles.mapNotNull { file ->
                        decodeSafeBitmap(file)?.let { raw ->
                            val oriented = if (rotationDegrees != 0) {
                                val m = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                                val turned = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                                if (turned !== raw) raw.recycle()
                                turned
                            } else {
                                raw
                            }
                            cropToAspectRatio(oriented, aspectRatio)
                        }
                    }
                    val (fused, used) = BurstFusion.fuse(bitmap, frames, night)
                    bitmap.recycle()
                    bitmap = fused
                    needsFinish = true
                    pipelineDetail = "Burst ${used}f · ${plan.deviceTier.label}"
                } catch (t: Throwable) {
                    Log.e(TAG, "Burst fusion skipped: ${t.message}", t)
                } finally {
                    frames.forEach { if (!it.isRecycled) it.recycle() }
                    burstFiles.forEach { it.delete() }
                }
            } else {
                burstFiles.forEach { it.delete() }
            }

            if (bracketFrames.isNotEmpty() && mode == CameraMode.PHOTO) {
                val decodedBrackets = mutableListOf<Pair<Bitmap, Float>>()
                try {
                    bracketFrames.forEach { bracket ->
                        var frame = decodeSafeBitmap(bracket.file, maxLongEdge = 1600) ?: return@forEach
                        if (rotationDegrees != 0) {
                            val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                            val rotated = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, matrix, true)
                            if (rotated !== frame) frame.recycle()
                            frame = rotated
                        }
                        frame = cropToAspectRatio(frame, aspectRatio)
                        decodedBrackets += frame to bracket.evOffset
                    }
                    if (decodedBrackets.isNotEmpty()) {
                        ComputationalPhotographyEngine.fuseExposureBracket(bitmap, decodedBrackets)
                        pipelineDetail = "$pipelineDetail · HDR exposure fusion"
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "HDR fusion skipped safely: ${t.message}", t)
                } finally {
                    decodedBrackets.forEach { (frame, _) -> if (!frame.isRecycled) frame.recycle() }
                    bracketFrames.forEach { it.file.delete() }
                }
            } else {
                bracketFrames.forEach { it.file.delete() }
            }

            // Finish once, after HDR, so every exposure is merged from unprocessed pixels
            if (needsFinish && sceneAwareTone) {
                try {
                    val finished = BurstFusion.finish(bitmap, mode == CameraMode.NIGHT)
                    bitmap.recycle()
                    bitmap = finished
                } catch (t: Throwable) {
                    Log.w(TAG, "Finishing skipped: ${t.message}", t)
                }
            }

            // 2. Mode-specific computational processing (safe against OOM on large phone sensors)
            try {
                when {
                    mode == CameraMode.PORTRAIT -> {
                        val processed = ComputationalPhotographyEngine.applyPortraitBokeh(
                            src = bitmap,
                            blurLevel = portraitBlurLevel,
                            effect = portraitEffect.name
                        )
                        if (processed !== bitmap) {
                            bitmap.recycle()
                            bitmap = processed
                        }
                    }
                    mode == CameraMode.NIGHT -> {
                        val processed = ComputationalPhotographyEngine.stackNightFrames(
                            frames = listOf(bitmap),
                            shadowBoost = 1.35f
                        )
                        if (processed !== bitmap) {
                            bitmap.recycle()
                            bitmap = processed
                        }
                    }
                    activeMoreMode == MoreMode.FOOD -> {
                        val processed = ComputationalPhotographyEngine.applyFoodMode(bitmap)
                        if (processed !== bitmap) {
                            bitmap.recycle()
                            bitmap = processed
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Mode processing skipped safely: ${t.message}", t)
            }

            // 3. Offline pre-processing intelligence. This assesses the fused/mode-processed
            // image before reconstruction and records conservative scene recommendations.
            // It never changes the existing Real-ESRGAN activation or reconstruction behavior.
            var preprocessingAssessment: OfflinePreprocessingIntelligence.Assessment? = null
            try {
                val assessment = OfflinePreprocessingIntelligence.assess(bitmap)
                preprocessingAssessment = assessment
                pipelineDetail = "$pipelineDetail · ${assessment.summary}"
                Log.i(
                    TAG,
                    "Preprocess assessment: scene=${assessment.sceneHint}, " +
                        "luma=${"%.3f".format(Locale.US, assessment.meanLuma)}, " +
                        "shadowRatio=${"%.3f".format(Locale.US, assessment.shadowRatio)}, " +
                        "highlightRatio=${"%.3f".format(Locale.US, assessment.highlightRatio)}, " +
                        "denoiseHint=${assessment.suggestedDenoiseStrength}, " +
                        "sharpenHint=${assessment.suggestedSharpenStrength}"
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Offline preprocessing assessment skipped: ${t.message}")
            }

            // Apply the assessment only when it identifies a genuinely low-light scene.
            // This pass is conservative, edge-aware, and leaves the source untouched.
            val adaptiveAssessment = preprocessingAssessment
            if (adaptiveAssessment != null) {
                try {
                    val enhanced = OfflinePreprocessingIntelligence.applyAdaptiveEnhancement(bitmap, adaptiveAssessment)
                    if (enhanced !== bitmap) {
                        bitmap.recycle()
                        bitmap = enhanced
                        pipelineDetail = "$pipelineDetail · Adaptive low-light"
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Adaptive low-light enhancement skipped safely: ${t.message}")
                }
            }

            // 4. Budgeted Real-ESRGAN AI Reconstruction (crops/compact sensors) + Flagship Detail
            if (plan.runAiReconstruction && mode != CameraMode.PRO) {
                try {
                    val (resolved, reconstructed) = RealAiSuperResolutionEngine.superResolveWithMeta(
                        context = context,
                        input = bitmap,
                        maxInputEdge = plan.aiMaxInputEdgePx,
                        timeBudgetMs = plan.aiTimeBudgetMs,
                        blendStrength = plan.aiBlendStrength
                    )
                    if (resolved !== bitmap) bitmap.recycle()
                    bitmap = resolved
                    wasAiReconstructed = reconstructed
                    if (wasAiReconstructed) {
                        pipelineDetail = "$pipelineDetail · AI Reconstructed"
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "AI detail stage fallback: ${t.message}", t)
                }
            }

            // 5. Looks 2.0 Color Science
            if (filter != FilterPreset.ORIGINAL && filterIntensity > 0.01f) {
                try {
                    val filtered = ColorFilterEngine.applyFilterToBitmap(bitmap, filter, filterIntensity)
                    if (filtered !== bitmap) bitmap.recycle()
                    bitmap = filtered
                } catch (t: Throwable) {
                    Log.e(TAG, "Look filter skipped safely: ${t.message}", t)
                }
            }

            // 6. Watermark burn-in if enabled
            if (enableWatermark) {
                try {
                    val watermarked = ComputationalPhotographyEngine.addWatermark(bitmap)
                    if (watermarked !== bitmap) bitmap.recycle()
                    bitmap = watermarked
                } catch (t: Throwable) {
                    Log.e(TAG, "Watermark skipped safely: ${t.message}", t)
                }
            }

            // 7. Replace the exact same MediaStore entry in-place ("wt") and mark AI Reconstructed EXIF if applicable
            val savedProcessedOutput = replaceBitmapInMediaStore(
                targetUri,
                bitmap,
                wasAiReconstructed,
                pipelineDetail,
                highEfficiencyPictures,
                exifSource = rawFile
            )
            rawFile.delete()
            bitmap.recycle()
            if (!savedProcessedOutput) {
                pipelineDetail = if (highEfficiencyPictures) {
                    "HEIF export failed; JPEG capture retained"
                } else {
                    "Processed image could not be saved; original capture retained"
                }
            }

            Log.i(TAG, "Async Lightstack replacement complete for $targetUri ($pipelineDetail)")
            ContextCompat.getMainExecutor(context).execute {
                onEnhancementComplete(targetUri, wasAiReconstructed, pipelineDetail)
            }
        } catch (t: Throwable) {
            rawFile.delete()
            burstFiles.forEach { it.delete() }
            bracketFrames.forEach { it.file.delete() }
            Log.e(TAG, "Error in background Lightstack pipeline", t)
            ContextCompat.getMainExecutor(context).execute {
                onEnhancementComplete(
                    targetUri,
                    false,
                    if (highEfficiencyPictures) "HEIF export failed; JPEG capture retained" else plan.planSummary
                )
            }
        }
    }

    /** Carries capture metadata over; location is copied only if the camera recorded it. */
    private fun copyExif(source: File, target: File) {
        try {
            val from = android.media.ExifInterface(source.absolutePath)
            val to = android.media.ExifInterface(target.absolutePath)
            listOf(
                "DateTime", "DateTimeOriginal", "DateTimeDigitized", "SubSecTimeOriginal",
                "OffsetTimeOriginal", "Make", "Model", "FocalLength", "FocalLengthIn35mmFilm",
                "FNumber", "ExposureTime", "ISOSpeedRatings", "ExposureBiasValue", "Flash",
                "WhiteBalance", "GPSLatitude", "GPSLatitudeRef", "GPSLongitude",
                "GPSLongitudeRef", "GPSAltitude", "GPSAltitudeRef", "GPSTimeStamp", "GPSDateStamp"
            ).forEach { tag -> from.getAttribute(tag)?.let { to.setAttribute(tag, it) } }
            // Pixels are already rotated upright
            to.setAttribute(android.media.ExifInterface.TAG_ORIENTATION, "1")
            to.saveAttributes()
        } catch (t: Throwable) {
            Log.w(TAG, "EXIF copy skipped: ${t.message}")
        }
    }

    private fun replaceBitmapInMediaStore(
        uri: Uri,
        bitmap: Bitmap,
        wasAiReconstructed: Boolean = false,
        pipelineDetail: String = "",
        highEfficiencyPictures: Boolean = false,
        exifSource: File? = null
    ): Boolean {
        var staged: File? = null
        try {
            val stagedFile = File(
                context.cacheDir,
                "priestemra_stage_${System.currentTimeMillis()}.${if (highEfficiencyPictures) "heic" else "jpg"}"
            )
            staged = stagedFile
            if (highEfficiencyPictures) {
                writeHeif(bitmap, stagedFile)
            } else {
                FileOutputStream(stagedFile).use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)) {
                        throw IllegalStateException("JPEG compression failed")
                    }
                    out.flush()
                }
            }
            if (!highEfficiencyPictures && exifSource?.exists() == true) copyExif(exifSource, stagedFile)
            if (!highEfficiencyPictures && (wasAiReconstructed || pipelineDetail.isNotEmpty())) {
                try {
                    val exif = android.media.ExifInterface(stagedFile.absolutePath)
                    val tagText = if (wasAiReconstructed) {
                        "Priestemra Lightstack · AI Reconstructed ($pipelineDetail)"
                    } else {
                        "Priestemra Lightstack ($pipelineDetail)"
                    }
                    exif.setAttribute(android.media.ExifInterface.TAG_USER_COMMENT, tagText)
                    exif.setAttribute(android.media.ExifInterface.TAG_IMAGE_DESCRIPTION, tagText)
                    exif.saveAttributes()
                } catch (_: Throwable) {
                }
            }
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                stagedFile.inputStream().use { input -> input.copyTo(out) }
                out.flush()
            } ?: throw IllegalStateException("Could not open processed image output")
            stagedFile.delete()

            // Update MediaStore metadata so gallery apps know dimensions/size changed
            val updateValues = ContentValues().apply {
                if (highEfficiencyPictures) {
                    val currentName = context.contentResolver.query(
                        uri,
                        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                        null,
                        null,
                        null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                        } else null
                    }
                    put(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        currentName?.substringBeforeLast('.')?.plus(".heic")
                            ?: "Priestemra_${System.currentTimeMillis()}.heic"
                    )
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/heic")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.WIDTH, bitmap.width)
                    put(MediaStore.MediaColumns.HEIGHT, bitmap.height)
                }
                put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
            }
            context.contentResolver.update(uri, updateValues, null, null)
            context.contentResolver.notifyChange(uri, null)
            return true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed replacing MediaStore image in-place: $uri", t)
            staged?.delete()
            return false
        }
    }

    fun startVideoRecording(
        enableShutterSound: Boolean = false,
        onVideoSaved: (Uri) -> Unit,
        onDurationUpdate: (Int) -> Unit
    ): Boolean {
        val video = videoCapture
        if (video == null) {
            onError?.invoke("Video recording is not available for the active camera")
            return false
        }
        if (enableShutterSound) playShutterSound()
        val name = SimpleDateFormat(FILENAME_FORMAT, Locale.US).format(System.currentTimeMillis())
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Priestemra_VID_$name.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Priestemra")
            }
        }

        val mediaStoreOutput = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(contentValues).build()

        var durationSec = 0
        currentRecording = video.output
            .prepareRecording(context, mediaStoreOutput)
            .start(ContextCompat.getMainExecutor(context)) { recordEvent ->
                when (recordEvent) {
                    is VideoRecordEvent.Status -> {
                        durationSec = (recordEvent.recordingStats.recordedDurationNanos / 1_000_000_000L).toInt()
                        onDurationUpdate(durationSec)
                    }
                    is VideoRecordEvent.Finalize -> {
                        if (!recordEvent.hasError()) {
                            val uri = recordEvent.outputResults.outputUri
                            onVideoSaved(uri)
                        } else {
                            currentRecording?.close()
                            currentRecording = null
                            onError?.invoke("Video recording error: ${recordEvent.error}")
                        }
                    }
                }
            }
        return true
    }

    fun pauseVideoRecording() {
        currentRecording?.pause()
    }

    fun resumeVideoRecording() {
        currentRecording?.resume()
    }

    fun stopVideoRecording() {
        currentRecording?.stop()
        currentRecording = null
    }

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    fun applyProSettings(state: ProControlState) {
        val activeCamera = camera ?: return
        val cameraInfo = activeCamera.cameraInfo
        val control = activeCamera.cameraControl
        val camera2Control = Camera2CameraControl.from(control)
        val capabilities = getCameraControlCapabilities()
        val cameraId = Camera2CameraInfo.from(cameraInfo).cameraId
        val characteristics = try {
            (context.getSystemService(Context.CAMERA_SERVICE) as AndroidCameraManager)
                .getCameraCharacteristics(cameraId)
        } catch (_: Throwable) {
            null
        }

        val optionsBuilder = CaptureRequestOptions.Builder()
        optionsBuilder.clearCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE)
        optionsBuilder.clearCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS)
        optionsBuilder.clearCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY)
        optionsBuilder.clearCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME)
        optionsBuilder.clearCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE)
        optionsBuilder.clearCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE)

        val manualIso = state.iso > 0 && capabilities.supportsManualIso
        val manualShutter = state.shutterSpeedIndex > 0 && capabilities.supportsManualShutter
        val manualExposure = manualIso || manualShutter

        if (manualExposure && capabilities.isoRange != null && capabilities.exposureTimeRangeNs != null) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val isoValue = (if (state.iso > 0) state.iso else capabilities.isoRange.first)
                .coerceIn(capabilities.isoRange.first, capabilities.isoRange.last)
            optionsBuilder.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, isoValue)
        } else {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        if (manualExposure && capabilities.exposureTimeRangeNs != null) {
            val speedLabel = ProControlState.SHUTTER_SPEEDS.getOrNull(state.shutterSpeedIndex)
            val exposureNs = parseShutterSpeedToNanoseconds(speedLabel).takeIf { it > 0L } ?: 16_666_667L
            val clampedExposureNs = exposureNs.coerceIn(
                capabilities.exposureTimeRangeNs.first,
                capabilities.exposureTimeRangeNs.last
            )
            optionsBuilder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExposureNs)
        }

        // EV Compensation
        if (capabilities.supportsExposureCompensation) {
            val exposureIndex = capabilities.exposureCompensationRange?.let {
                state.exposureCompensation.coerceIn(it.first, it.last)
            } ?: state.exposureCompensation
            control.setExposureCompensationIndex(exposureIndex)
        }

        // Manual Focus
        if (state.manualFocusDistance >= 0f && capabilities.supportsManualFocus) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            optionsBuilder.setCaptureRequestOption(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                state.manualFocusDistance.coerceIn(0f, capabilities.maxFocusDiopters)
            )
        } else if (capabilities.supportsManualFocus) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        if (capabilities.supportsWhiteBalance) {
            val requestedAwb = when (state.whiteBalanceKelvin) {
                0 -> CaptureRequest.CONTROL_AWB_MODE_AUTO
                in 1..3200 -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                in 3201..4500 -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                in 4501..5800 -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                in 5801..7000 -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                else -> CaptureRequest.CONTROL_AWB_MODE_SHADE
            }
            val availableModes = characteristics?.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
                ?: intArrayOf(CaptureRequest.CONTROL_AWB_MODE_AUTO)
            val selectedAwb = if (requestedAwb in availableModes) {
                requestedAwb
            } else {
                CaptureRequest.CONTROL_AWB_MODE_AUTO
            }
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, selectedAwb)
        }

        if (capabilities.supportsMetering && state.meteringMode != MeteringMode.MATRIX) {
            val activeArray = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (activeArray != null) {
                val share = if (state.meteringMode == MeteringMode.SPOT) 0.1f else 0.5f
                val width = (activeArray.width() * share).toInt().coerceAtLeast(1)
                val height = (activeArray.height() * share).toInt().coerceAtLeast(1)
                val region = android.hardware.camera2.params.MeteringRectangle(
                    (activeArray.width() - width) / 2,
                    (activeArray.height() - height) / 2,
                    width,
                    height,
                    android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX
                )
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            }
        }

        camera2Control.setCaptureRequestOptions(optionsBuilder.build())
    }

    private fun parseShutterSpeedToNanoseconds(speed: String?): Long {
        if (speed == null || speed == "AUTO") return 0L
        return try {
            if (speed.startsWith("1/")) {
                val denominator = speed.substring(2).toDouble()
                (1_000_000_000L / denominator).toLong()
            } else if (speed.endsWith("s")) {
                val seconds = speed.substring(0, speed.length - 1).toDouble()
                (seconds * 1_000_000_000L).toLong()
            } else {
                0L
            }
        } catch (e: Exception) {
            0L
        }
    }

    fun shutdown() {
        captureExecutor.shutdown()
        analysisExecutor.shutdown()
        aiProcessingExecutor.shutdown()
        LightstackEngine.clearRingBuffer()
        try {
            shutterSound.release()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "PriestemraCamera"
        private const val FILENAME_FORMAT = "yyyyMMdd_HHmmss_SSS"
    }
}
