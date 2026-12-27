package com.priestemra.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CaptureRequest
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.video.VideoCapture
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.priestemra.processing.ColorFilterEngine
import com.priestemra.processing.ComputationalPhotographyEngine
import com.priestemra.processing.FilterPreset
import com.priestemra.processing.RealAiSuperResolutionEngine
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class CameraManager(private val context: Context) {

    // Fast executor strictly for instant capture & immediate MediaStore save (~100-250ms)
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    // Dedicated sequential background executor for heavy Real-ESRGAN AI refinement & in-place replacement
    private val aiProcessingExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val shutterSound = MediaActionSound()
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var currentRecording: Recording? = null

    var onImageSaved: ((Uri) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    fun initialize(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        isFrontCamera: Boolean,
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

    fun bindCameraUseCases(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        isFrontCamera: Boolean,
        flashMode: FlashMode,
        zoomRatio: Float
    ) {
        val provider = cameraProvider ?: return

        val cameraSelector = if (isFrontCamera) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        // Preview
        preview = Preview.Builder()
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

        val resolutionSelector = androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
            .setResolutionStrategy(androidx.camera.core.resolutionselector.ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            .build()

        imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setFlashMode(captureFlashMode)
            .setResolutionSelector(resolutionSelector)
            .build()

        // VideoCapture
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.HIGHEST))
            .build()
        videoCapture = VideoCapture.withOutput(recorder)

        try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(
                lifecycleOwner,
                cameraSelector,
                preview,
                imageCapture,
                videoCapture
            )
            setZoomRatio(zoomRatio)
        } catch (e: Exception) {
            Log.e(TAG, "Use case binding failed", e)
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
        filter: FilterPreset,
        filterIntensity: Float,
        portraitBlurLevel: Int,
        portraitEffect: PortraitEffect = PortraitEffect.BLUR,
        activeMoreMode: MoreMode? = null,
        enableAiUpscaler: Boolean = true,
        enableWatermark: Boolean,
        enableShutterSound: Boolean = false,
        onInstantSaved: (uri: Uri, willEnhanceInBackground: Boolean) -> Unit,
        onEnhancementComplete: (uri: Uri) -> Unit
    ) {
        val capture = imageCapture ?: return

        if (enableShutterSound) {
            playShutterSound()
        }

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
                        val initialUri = saveInitialFileToMediaStore(rawTempFile, rotationDegrees)
                        if (initialUri == null) {
                            rawTempFile.delete()
                            ContextCompat.getMainExecutor(context).execute {
                                onError?.invoke("Failed to create gallery entry")
                            }
                            return
                        }

                        val needsAi = enableAiUpscaler && mode != CameraMode.PRO
                        val needsModeProcessing = mode == CameraMode.PORTRAIT ||
                                mode == CameraMode.NIGHT ||
                                activeMoreMode == MoreMode.FOOD
                        val needsFilter = filter != FilterPreset.ORIGINAL && filterIntensity > 0.01f
                        val willEnhance = mode != CameraMode.PRO &&
                                (needsAi || needsModeProcessing || needsFilter || enableWatermark)

                        // Notify UI immediately — zero wait for the user!
                        ContextCompat.getMainExecutor(context).execute {
                            onInstantSaved(initialUri, willEnhance)
                            onImageSaved?.invoke(initialUri)
                        }

                        if (!willEnhance) {
                            rawTempFile.delete()
                            return
                        }

                        // Enqueue heavy computational & Real-ESRGAN AI processing asynchronously
                        aiProcessingExecutor.execute {
                            processAndReplaceInPlace(
                                targetUri = initialUri,
                                rawFile = rawTempFile,
                                rotationDegrees = rotationDegrees,
                                mode = mode,
                                filter = filter,
                                filterIntensity = filterIntensity,
                                portraitBlurLevel = portraitBlurLevel,
                                portraitEffect = portraitEffect,
                                activeMoreMode = activeMoreMode,
                                enableAiUpscaler = enableAiUpscaler,
                                enableWatermark = enableWatermark,
                                onEnhancementComplete = onEnhancementComplete
                            )
                        }
                    } catch (e: Exception) {
                        rawTempFile.delete()
                        Log.e(TAG, "Error in instant capture save", e)
                        ContextCompat.getMainExecutor(context).execute {
                            this@CameraManager.onError?.invoke("Capture save error: ${e.localizedMessage}")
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

    private fun saveInitialFileToMediaStore(rawFile: File, rotationDegrees: Int): Uri? {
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
            if (rotationDegrees == 0) {
                // Ultra-fast raw byte copy (<10ms!)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    rawFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                }
            } else {
                // Rotate once so thumbnail & gallery are upright immediately
                val decoded = BitmapFactory.decodeFile(rawFile.absolutePath)
                if (decoded != null) {
                    val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                    val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        rotated.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    }
                    if (rotated != decoded) rotated.recycle()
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
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing initial photo to MediaStore", e)
            return null
        }
    }

    private fun processAndReplaceInPlace(
        targetUri: Uri,
        rawFile: File,
        rotationDegrees: Int,
        mode: CameraMode,
        filter: FilterPreset,
        filterIntensity: Float,
        portraitBlurLevel: Int,
        portraitEffect: PortraitEffect,
        activeMoreMode: MoreMode?,
        enableAiUpscaler: Boolean,
        enableWatermark: Boolean,
        onEnhancementComplete: (Uri) -> Unit
    ) {
        try {
            var bitmap = BitmapFactory.decodeFile(rawFile.absolutePath)
            rawFile.delete()

            if (bitmap == null) {
                ContextCompat.getMainExecutor(context).execute {
                    onEnhancementComplete(targetUri)
                }
                return
            }

            if (rotationDegrees != 0) {
                val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                if (rotated != bitmap) {
                    bitmap.recycle()
                    bitmap = rotated
                }
            }

            // 1. Mode-specific computational processing
            when {
                mode == CameraMode.PORTRAIT -> {
                    bitmap = ComputationalPhotographyEngine.applyPortraitBokeh(
                        src = bitmap,
                        blurLevel = portraitBlurLevel,
                        effect = portraitEffect.name
                    )
                }
                mode == CameraMode.NIGHT -> {
                    val frame1 = bitmap
                    val frame2 = bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, true)
                    val frame3 = bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, true)
                    bitmap = ComputationalPhotographyEngine.stackNightFrames(
                        frames = listOf(frame1, frame2, frame3),
                        shadowBoost = 1.45f
                    )
                }
                activeMoreMode == MoreMode.FOOD -> {
                    bitmap = ComputationalPhotographyEngine.applyFoodMode(bitmap)
                }
            }

            // 2. Real-AI Deep Neural Super-Resolution (Real-ESRGAN on-device CNN)
            // Active in all modes EXCEPT PRO mode
            if (enableAiUpscaler && mode != CameraMode.PRO) {
                bitmap = try {
                    val aiResolved = RealAiSuperResolutionEngine.superResolve(context, bitmap)
                    bitmap.recycle()
                    aiResolved
                } catch (e: Exception) {
                    Log.e(TAG, "Real-ESRGAN execution fallback: ${e.message}", e)
                    ComputationalPhotographyEngine.applyAiFlagshipSuperResolution(bitmap)
                }
            }

            // 3. Real-time Look-Up Table (LUT) / Film Color Science
            if (filter != FilterPreset.ORIGINAL && filterIntensity > 0.01f) {
                bitmap = ColorFilterEngine.applyFilterToBitmap(
                    bitmap,
                    filter,
                    filterIntensity
                )
            }

            // 4. Watermark burn-in if enabled
            if (enableWatermark) {
                bitmap = ComputationalPhotographyEngine.addWatermark(bitmap)
            }

            // 5. Replace the exact same MediaStore entry in-place ("wt" truncates & overwrites)
            replaceBitmapInMediaStore(targetUri, bitmap)
            bitmap.recycle()

            Log.i(TAG, "Async AI replacement complete for $targetUri")
            ContextCompat.getMainExecutor(context).execute {
                onEnhancementComplete(targetUri)
            }
        } catch (e: Exception) {
            rawFile.delete()
            Log.e(TAG, "Error in background AI replacement pipeline", e)
            ContextCompat.getMainExecutor(context).execute {
                onEnhancementComplete(targetUri)
            }
        }
    }

    private fun replaceBitmapInMediaStore(uri: Uri, bitmap: Bitmap) {
        try {
            // Write into a temporary buffer / stream with "wt" to replace file in place
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)
                out.flush()
            }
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
        } catch (e: Exception) {
            Log.e(TAG, "Failed replacing MediaStore image in-place: $uri", e)
        }
    }

    fun startVideoRecording(onVideoSaved: (Uri) -> Unit, onDurationUpdate: (Int) -> Unit) {
        val video = videoCapture ?: return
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

        val optionsBuilder = CaptureRequestOptions.Builder()

        // ISO
        if (state.iso > 0) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, state.iso)
        }

        // Exposure time / Shutter speed
        if (state.shutterSpeedIndex > 0) {
            val speedLabel = ProControlState.SHUTTER_SPEEDS.getOrNull(state.shutterSpeedIndex)
            val exposureNs = parseShutterSpeedToNanoseconds(speedLabel)
            if (exposureNs > 0) {
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                optionsBuilder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
            }
        } else {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        // EV Compensation
        control.setExposureCompensationIndex(state.exposureCompensation)

        // Manual Focus
        if (state.manualFocusDistance >= 0f) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            optionsBuilder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, state.manualFocusDistance)
        } else {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        // White Balance
        if (state.whiteBalanceKelvin > 0) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        } else {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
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
        aiProcessingExecutor.shutdown()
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
