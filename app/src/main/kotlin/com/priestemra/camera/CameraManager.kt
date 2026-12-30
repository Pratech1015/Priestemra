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

class CameraManager(private val context: Context) {

    // Fast executor strictly for instant capture & immediate MediaStore save (~100-250ms)
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    // Lightweight executor for viewfinder YUV scene analysis & Lightstack rolling ring buffer
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    // Dedicated sequential background executor for Lightstack merge & Real-ESRGAN replacement
    private val aiProcessingExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val shutterSound = MediaActionSound()
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var currentRecording: Recording? = null

    var onImageSaved: ((Uri) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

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
                    zoomRatio = zoomRatio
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
        zoomRatio: Float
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

        // VideoCapture
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.HIGHEST))
            .build()
        videoCapture = VideoCapture.withOutput(recorder)

        // Lightweight ImageAnalysis for live scene luma + ZSL rolling ring buffer
        imageAnalysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { analysis ->
                analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    try {
                        LightstackEngine.ingestAnalysisFrame(imageProxy, storeInRingBuffer = false)
                    } finally {
                        imageProxy.close()
                    }
                }
            }

        try {
            provider.unbindAll()
            try {
                // Prefer binding all 4 use cases on capable FULL / LEVEL_3 cameras
                camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    preview,
                    imageCapture,
                    videoCapture,
                    imageAnalysis
                )
            } catch (_: Exception) {
                // Fallback to 3 use cases on LIMITED cameras that reject 4 concurrent streams
                camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    preview,
                    imageCapture,
                    videoCapture
                )
            }
            setZoomRatio(targetZoom)
        } catch (e: Exception) {
            Log.e(TAG, "Use case binding failed", e)
            // Safe fallback to default back camera if selected lens failed to bind
            if (!isFrontCamera && !selectedBackCameraId.isNullOrEmpty()) {
                try {
                    provider.unbindAll()
                    camera = provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        imageCapture,
                        videoCapture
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

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    fun getCameraControlCapabilities(): CameraControlCapabilities {
        val cam = camera ?: return CameraControlCapabilities()
        val cameraInfo = cam.cameraInfo
        val exposureState = cameraInfo.exposureState
        val physicalId = try {
            val extInfo = androidx.camera.camera2.interop.Camera2CameraInfo.from(cameraInfo)
            extInfo.cameraId
        } catch (_: Throwable) {
            null
        } ?: return CameraControlCapabilities(
            supportsExposureCompensation = exposureState.isExposureCompensationSupported
        )

        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as AndroidCameraManager
            val characteristics = cameraManager.getCameraCharacteristics(physicalId)
            val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?: IntArray(0)
            val sensitivityRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exposureTimeRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val minFocusDistance = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)

            CameraControlCapabilities(
                supportsManualIso = sensitivityRange != null,
                supportsManualShutter = exposureTimeRange != null,
                supportsExposureCompensation = exposureState.isExposureCompensationSupported,
                supportsManualFocus = (minFocusDistance ?: 0f) > 0f,
                supportsRawCapture = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW),
                supportsFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            )
        } catch (_: Throwable) {
            CameraControlCapabilities(
                supportsExposureCompensation = exposureState.isExposureCompensationSupported
            )
        }
    }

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
        enableWatermark: Boolean,
        enableShutterSound: Boolean = false,
        keepUnenhancedOriginals: Boolean = true,
        onInstantSaved: (uri: Uri, willEnhanceInBackground: Boolean, originalPath: String?, plan: CapturePlan?) -> Unit,
        onEnhancementComplete: (uri: Uri, wasAiReconstructed: Boolean, pipelineNote: String?) -> Unit
    ) {
        val capture = imageCapture ?: return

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
                        val initialUri = saveInitialFileToMediaStore(rawTempFile, rotationDegrees, aspectRatio)
                        if (initialUri == null) {
                            rawTempFile.delete()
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
                        val willEnhance = mode != CameraMode.PRO &&
                                (needsAi || needsLightstack || needsModeProcessing || needsFilter || enableWatermark)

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

                        // Enqueue heavy Lightstack merge & Real-ESRGAN AI processing asynchronously
                        val extraFrames = if (needsLightstack && capture.flashMode == ImageCapture.FLASH_MODE_OFF) {
                            plan.burstFrameCount - 1
                        } else 0
                        captureBurst(capture, extraFrames, emptyList()) { burst ->
                          aiProcessingExecutor.execute {
                            processAndReplaceInPlace(
                                targetUri = initialUri,
                                rawFile = rawTempFile,
                                rotationDegrees = rotationDegrees,
                                aspectRatio = aspectRatio,
                                mode = mode,
                                plan = plan,
                                burstFiles = burst,
                                filter = filter,
                                filterIntensity = filterIntensity,
                                portraitBlurLevel = portraitBlurLevel,
                                portraitEffect = portraitEffect,
                                activeMoreMode = activeMoreMode,
                                enableWatermark = enableWatermark,
                                onEnhancementComplete = onEnhancementComplete
                            )
                          }
                        }
                    } catch (t: Throwable) {
                        rawTempFile.delete()
                        Log.e(TAG, "Error in instant capture save", t)
                        ContextCompat.getMainExecutor(context).execute {
                            this@CameraManager.onError?.invoke("Capture save error: ${t.localizedMessage}")
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    rawTempFile.delete()
                    Log.e(TAG, "Photo capture failed: ${exception.message}", exception)
                    ContextCompat.getMainExecutor(context).execute {
                        this@CameraManager.onError?.invoke("Capture failed: ${exception.localizedMessage}")
                    }
                }
            }
        )
    }

    /** Takes extra full-res stills one after another; keeps whatever succeeded. */
    private fun captureBurst(capture: ImageCapture, remaining: Int, done: List<File>, onDone: (List<File>) -> Unit) {
        if (remaining <= 0) return onDone(done)
        val file = File(context.cacheDir, "priestemra_burst_${UUID.randomUUID()}.jpg")
        ContextCompat.getMainExecutor(context).execute {
            capture.takePicture(
                ImageCapture.OutputFileOptions.Builder(file).build(),
                captureExecutor,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(results: ImageCapture.OutputFileResults) =
                        captureBurst(capture, remaining - 1, done + file, onDone)

                    override fun onError(exception: ImageCaptureException) {
                        file.delete()
                        onDone(done)
                    }
                }
            )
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
                }
            } else {
                var decoded = decodeSafeBitmap(rawFile, maxLongEdge = 3200)
                if (decoded != null) {
                    if (rotationDegrees != 0) {
                        val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                        if (rotated !== decoded) decoded.recycle()
                        decoded = rotated
                    }
                    decoded = cropToAspectRatio(decoded, aspectRatio)
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        decoded.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    }
                    decoded.recycle()
                } else {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        rawFile.inputStream().use { input ->
                            input.copyTo(out)
                        }
                    }
                }
            }
            return uri
        } catch (t: Throwable) {
            Log.e(TAG, "Failed writing initial photo to MediaStore", t)
            return null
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
        targetUri: Uri,
        rawFile: File,
        rotationDegrees: Int,
        aspectRatio: AspectRatioMode,
        mode: CameraMode,
        plan: CapturePlan,
        burstFiles: List<File>,
        filter: FilterPreset,
        filterIntensity: Float,
        portraitBlurLevel: Int,
        portraitEffect: PortraitEffect,
        activeMoreMode: MoreMode?,
        enableWatermark: Boolean,
        onEnhancementComplete: (uri: Uri, wasAiReconstructed: Boolean, pipelineNote: String?) -> Unit
    ) {
        try {
            var bitmap = decodeSafeBitmap(rawFile, maxLongEdge = 2560)
            rawFile.delete()

            if (bitmap == null) {
                ContextCompat.getMainExecutor(context).execute {
                    onEnhancementComplete(targetUri, false, plan.planSummary)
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
                    val finished = BurstFusion.finish(fused, night)
                    fused.recycle()
                    bitmap.recycle()
                    bitmap = finished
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
            replaceBitmapInMediaStore(targetUri, bitmap, wasAiReconstructed, pipelineDetail)
            bitmap.recycle()

            Log.i(TAG, "Async Lightstack replacement complete for $targetUri ($pipelineDetail)")
            ContextCompat.getMainExecutor(context).execute {
                onEnhancementComplete(targetUri, wasAiReconstructed, pipelineDetail)
            }
        } catch (t: Throwable) {
            rawFile.delete()
            Log.e(TAG, "Error in background Lightstack pipeline", t)
            ContextCompat.getMainExecutor(context).execute {
                onEnhancementComplete(targetUri, false, plan.planSummary)
            }
        }
    }

    private fun replaceBitmapInMediaStore(
        uri: Uri,
        bitmap: Bitmap,
        wasAiReconstructed: Boolean = false,
        pipelineDetail: String = ""
    ) {
        try {
            // Write into a cache JPEG first so we can stamp EXIF metadata cleanly before copying in-place
            val staged = File(context.cacheDir, "priestemra_stage_${System.currentTimeMillis()}.jpg")
            FileOutputStream(staged).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)
                out.flush()
            }
            if (wasAiReconstructed || pipelineDetail.isNotEmpty()) {
                try {
                    val exif = android.media.ExifInterface(staged.absolutePath)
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
                staged.inputStream().use { input -> input.copyTo(out) }
                out.flush()
            }
            staged.delete()

            // Update MediaStore metadata so gallery apps know dimensions/size changed
            val updateValues = ContentValues().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.WIDTH, bitmap.width)
                    put(MediaStore.MediaColumns.HEIGHT, bitmap.height)
                }
                put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
            }
            context.contentResolver.update(uri, updateValues, null, null)
            context.contentResolver.notifyChange(uri, null)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed replacing MediaStore image in-place: $uri", t)
        }
    }

    fun startVideoRecording(onVideoSaved: (Uri) -> Unit, onDurationUpdate: (Int) -> Unit): Boolean {
        val video = videoCapture
        if (video == null) {
            onError?.invoke("Video recording is not available for the active camera")
            return false
        }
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
        val control = camera?.cameraControl ?: return
        val camera2Control = Camera2CameraControl.from(control)
        val capabilities = getCameraControlCapabilities()

        val optionsBuilder = CaptureRequestOptions.Builder()

        val manualIso = state.iso > 0 && capabilities.supportsManualIso
        val manualShutter = state.shutterSpeedIndex > 0 && capabilities.supportsManualShutter

        if (manualIso) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            optionsBuilder.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, state.iso)
        } else if (manualShutter) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        } else {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        if (manualShutter) {
            val speedLabel = ProControlState.SHUTTER_SPEEDS.getOrNull(state.shutterSpeedIndex)
            val exposureNs = parseShutterSpeedToNanoseconds(speedLabel)
            if (exposureNs > 0) {
                optionsBuilder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
            }
        }

        // EV Compensation
        if (capabilities.supportsExposureCompensation) {
            control.setExposureCompensationIndex(state.exposureCompensation)
        }

        // Manual Focus
        if (state.manualFocusDistance >= 0f && capabilities.supportsManualFocus) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            optionsBuilder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, state.manualFocusDistance)
        } else if (capabilities.supportsManualFocus) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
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
