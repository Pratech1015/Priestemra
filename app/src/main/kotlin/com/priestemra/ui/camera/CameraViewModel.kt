package com.priestemra.ui.camera

import android.content.ContentUris
import android.content.Context
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.priestemra.camera.*
import com.priestemra.intelligence.DeviceCapabilityProbe
import com.priestemra.processing.ColorFilterEngine
import com.priestemra.processing.FilterPreset
import com.priestemra.update.UpdateCheckResult
import com.priestemra.update.UpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.atan2

class CameraViewModel : ViewModel(), SensorEventListener {

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private var focusDismissJob: Job? = null
    private var timerJob: Job? = null
    private var nightCaptureJob: Job? = null
    private var toastDismissJob: Job? = null
    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var settingsRepository: SettingsRepository? = null

    var cameraManager: CameraManager? = null

    fun initializeSensors(context: Context) {
        if (settingsRepository == null) {
            val repo = SettingsRepository(context.applicationContext)
            settingsRepository = repo
            val savedSettings = repo.loadSettings()
            val savedRatio = repo.loadAspectRatio()
            val savedFlash = repo.loadFlashMode()
            val savedTimer = repo.loadTimerSeconds()
            val savedFilter = repo.loadFilter()
            val savedIntensity = repo.loadFilterIntensity()
            val savedBackCamId = repo.loadSelectedBackCameraId()
            _uiState.update {
                it.copy(
                    settings = savedSettings,
                    aspectRatio = savedRatio,
                    flashMode = savedFlash,
                    timerSeconds = savedTimer,
                    selectedFilter = savedFilter,
                    filterIntensity = savedIntensity,
                    selectedBackCameraId = savedBackCamId
                )
            }
        }
        refreshBackCameras()

        // Probe Device Intelligence asynchronously so cold start to live view stays < 1s
        viewModelScope.launch(Dispatchers.IO) {
            val repo = settingsRepository ?: SettingsRepository(context.applicationContext)
            val profile = DeviceCapabilityProbe.getOrProbe(context.applicationContext, repo)
            _uiState.update { it.copy(deviceProfile = profile) }
        }

        if (sensorManager == null) {
            sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            accelerometer?.let {
                sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
            }
        }
        loadLatestMedia(context)
    }

    fun refreshBackCameras() {
        val cameras = cameraManager?.getAvailableBackCameras().orEmpty()
        if (cameras.isNotEmpty()) {
            _uiState.update { state ->
                val validId = state.selectedBackCameraId?.takeIf { id -> cameras.any { it.id == id } }
                    ?: cameras.firstOrNull { it.label.startsWith("Main") }?.id
                    ?: cameras.first().id
                state.copy(
                    availableBackCameras = cameras,
                    selectedBackCameraId = validId
                )
            }
        }
        refreshCameraCapabilities()
    }

    fun refreshCameraCapabilities() {
        val capabilities = cameraManager?.getCameraControlCapabilities() ?: CameraControlCapabilities()
        val supportsHeifEncoding = cameraManager?.supportsHeifEncoding() == true
        _uiState.update {
            val pro = it.proState
            val iso = if (pro.iso == 0 || capabilities.isoRange?.contains(pro.iso) == true) pro.iso else 0
            val shutterIndex = pro.shutterSpeedIndex.takeIf { index ->
                index == 0 || (index in ProControlState.SHUTTER_SPEEDS.indices &&
                    capabilities.exposureTimeRangeNs?.contains(
                        shutterSpeedNanos(ProControlState.SHUTTER_SPEEDS[index])
                    ) == true)
            } ?: 0
            val ev = capabilities.exposureCompensationRange?.let {
                pro.exposureCompensation.coerceIn(it.first, it.last)
            } ?: 0
            val focus = if (capabilities.supportsManualFocus && pro.manualFocusDistance >= 0f) {
                pro.manualFocusDistance.coerceIn(0f, capabilities.maxFocusDiopters)
            } else {
                -1f
            }
            val selectedSupported = when (pro.selectedControl) {
                ProControl.ISO -> capabilities.supportsManualIso
                ProControl.SPEED -> capabilities.supportsManualShutter
                ProControl.EV -> capabilities.supportsExposureCompensation &&
                    iso == 0 && shutterIndex == 0
                ProControl.FOCUS -> capabilities.supportsManualFocus
                ProControl.WB -> capabilities.supportsWhiteBalance
                ProControl.METERING -> capabilities.supportsMetering
                null -> true
            }
            val whiteBalance = pro.whiteBalanceKelvin.takeIf {
                it in capabilities.availableWhiteBalanceKelvin
            } ?: 0
            it.copy(
                cameraCapabilities = capabilities,
                supportsHeifEncoding = supportsHeifEncoding,
                proState = pro.copy(
                    selectedControl = pro.selectedControl.takeIf { selectedSupported },
                    iso = iso,
                    shutterSpeedIndex = shutterIndex,
                    exposureCompensation = ev,
                    manualFocusDistance = focus,
                    whiteBalanceKelvin = whiteBalance
                )
            )
        }
    }

    fun onHistogramUpdate(data: FloatArray) {
        _uiState.update { it.copy(histogramData = data.copyOf()) }
    }

    fun onCameraUseCasesBound() {
        refreshCameraCapabilities()
        if (_uiState.value.mode == CameraMode.PRO) {
            cameraManager?.applyProSettings(_uiState.value.proState)
        }
    }

    fun onBackCameraSelected(cameraId: String) {
        val option = _uiState.value.availableBackCameras.firstOrNull { it.id == cameraId }
        val newZoom = if (option?.parentLogicalId != null) {
            option.equivalentZoom
        } else {
            1.0f
        }
        _uiState.update {
            it.copy(
                selectedBackCameraId = cameraId,
                isFrontCamera = false,
                zoomRatio = newZoom.coerceIn(it.minZoomRatio, it.maxZoomRatio)
            )
        }
        if (option?.parentLogicalId != null) {
            cameraManager?.setZoomRatio(newZoom)
        }
        refreshCameraCapabilities()
        settingsRepository?.saveSelectedBackCameraId(cameraId)
        val label = option?.label ?: "Camera $cameraId"
        showToast("Back lens: $label", 1400L)
    }

    fun loadLatestMedia(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val projection = arrayOf(MediaStore.Images.Media._ID)
                val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    sortOrder
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        _uiState.update { it.copy(lastCapturedMediaUri = uri) }
                    }
                }
            } catch (e: Exception) {
                // Ignore query error if storage not indexed
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_ACCELEROMETER) {
            val x = event.values[0]
            val y = event.values[1]
            // Calculate tilt angle in degrees
            val angle = Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
            // Normalize around portrait (0 deg when upright)
            val tilt = when {
                angle in -45f..45f -> -angle
                angle > 45f && angle <= 135f -> -(angle - 90f)
                angle < -45f && angle >= -135f -> -(angle + 90f)
                else -> 0f
            }
            _uiState.update { it.copy(horizonTiltDegrees = tilt) }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun onModeSelected(newMode: CameraMode) {
        if (newMode == _uiState.value.mode) return

        if (_uiState.value.isRecordingVideo) {
            stopVideoRecording()
        }

        _uiState.update { it.copy(mode = newMode) }

        if (newMode == CameraMode.PRO) {
            cameraManager?.applyProSettings(_uiState.value.proState)
        } else {
            cameraManager?.applyProSettings(ProControlState())
        }
        refreshCameraCapabilities()
    }

    fun onFlashToggle() {
        val nextFlash = when (_uiState.value.flashMode) {
            FlashMode.OFF -> FlashMode.AUTO
            FlashMode.AUTO -> FlashMode.ON
            FlashMode.ON -> FlashMode.OFF
        }
        _uiState.update { it.copy(flashMode = nextFlash) }
        settingsRepository?.saveFlashMode(nextFlash)
        cameraManager?.setFlashMode(nextFlash)
    }

    fun onTimerToggle() {
        val nextTimer = when (_uiState.value.timerSeconds) {
            0 -> 2
            2 -> 5
            5 -> 10
            else -> 0
        }
        _uiState.update { it.copy(timerSeconds = nextTimer) }
        settingsRepository?.saveTimerSeconds(nextTimer)
    }

    fun onAspectRatioToggle() {
        _uiState.update {
            it.copy(
                isAspectRatioTrayOpen = !it.isAspectRatioTrayOpen,
                isFilterTrayOpen = false
            )
        }
    }

    fun onAspectRatioSelected(mode: AspectRatioMode) {
        _uiState.update {
            it.copy(
                aspectRatio = mode,
                isAspectRatioTrayOpen = false
            )
        }
        settingsRepository?.saveAspectRatio(mode)
        showToast("Ratio: ${mode.label}", 1000L)
    }

    fun onZoomSelected(ratio: Float) {
        val clamped = ratio.coerceIn(_uiState.value.minZoomRatio, _uiState.value.maxZoomRatio)
        _uiState.update { it.copy(zoomRatio = clamped) }
        cameraManager?.setZoomRatio(clamped)
    }

    fun onZoomPinchDelta(scaleFactor: Float) {
        val current = _uiState.value.zoomRatio
        val target = (current * scaleFactor).coerceIn(_uiState.value.minZoomRatio, _uiState.value.maxZoomRatio)
        _uiState.update { it.copy(zoomRatio = target) }
        cameraManager?.setZoomRatio(target)
    }

    fun onSwitchCamera() {
        val nextIsFront = !_uiState.value.isFrontCamera
        _uiState.update { it.copy(isFrontCamera = nextIsFront) }
        viewModelScope.launch {
            delay(350)
            refreshCameraCapabilities()
        }
    }

    fun showToast(message: String, durationMs: Long = 1800L) {
        toastDismissJob?.cancel()
        _uiState.update { it.copy(statusToast = message) }
        toastDismissJob = viewModelScope.launch {
            delay(durationMs)
            _uiState.update { it.copy(statusToast = null) }
        }
    }

    fun resetRecordingState() {
        _uiState.update {
            it.copy(
                isRecordingVideo = false,
                isVideoPaused = false,
                recordingDurationSeconds = 0
            )
        }
    }

    fun checkForUpdates(context: Context, userInitiated: Boolean = false) {
        if (_uiState.value.isCheckingUpdate) return
        _uiState.update { it.copy(isCheckingUpdate = true, updateError = null) }

        viewModelScope.launch {
            when (val result = UpdateManager.checkForUpdates(context)) {
                is UpdateCheckResult.UpdateAvailable -> {
                    _uiState.update {
                        it.copy(
                            isCheckingUpdate = false,
                            availableUpdate = result.release,
                            updateError = null
                        )
                    }
                }
                is UpdateCheckResult.UpToDate -> {
                    _uiState.update { it.copy(isCheckingUpdate = false) }
                    if (userInitiated) {
                        showToast("You're on the latest version (v${result.currentVersion})", 2200L)
                    }
                }
                is UpdateCheckResult.Error -> {
                    _uiState.update { it.copy(isCheckingUpdate = false) }
                    if (userInitiated) {
                        showToast("Update check failed: ${result.message}", 2500L)
                    }
                }
            }
        }
    }

    fun downloadAndInstallUpdate(context: Context) {
        val release = _uiState.value.availableUpdate ?: return
        if (_uiState.value.isDownloadingUpdate) return

        _uiState.update {
            it.copy(
                isDownloadingUpdate = true,
                updateDownloadProgress = 0f,
                updateError = null
            )
        }

        viewModelScope.launch {
            val apkFile = UpdateManager.downloadApk(context, release) { progress ->
                _uiState.update { it.copy(updateDownloadProgress = progress) }
            }

            if (apkFile != null) {
                _uiState.update { it.copy(isDownloadingUpdate = false) }
                val started = UpdateManager.installApk(context, apkFile)
                if (!started) {
                    _uiState.update {
                        it.copy(updateError = "Allow 'Install unknown apps' for Priestemra, then tap Update now again.")
                    }
                } else {
                    _uiState.update { it.copy(availableUpdate = null) }
                }
            } else {
                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = false,
                        updateError = "Download failed. Please check your connection and try again."
                    )
                }
            }
        }
    }

    fun dismissUpdateDialog() {
        if (!_uiState.value.isDownloadingUpdate) {
            _uiState.update { it.copy(availableUpdate = null, updateError = null) }
        }
    }

    fun onToggleAiMode() {
        val current = _uiState.value.settings
        val next = !current.enableAiFlagshipUpscaler
        val updated = current.copy(enableAiFlagshipUpscaler = next)
        _uiState.update {
            it.copy(settings = updated)
        }
        settingsRepository?.saveSettings(updated)
        showToast(if (next) "AI Optimizer ON" else "AI Optimizer OFF", 1200L)
    }

    fun onTapToFocus(offset: Offset, previewWidth: Float, previewHeight: Float) {
        _uiState.update { it.copy(focusRingPosition = offset, focusExposureEv = 0f) }
        cameraManager?.focusOnPoint(offset.x, offset.y, previewWidth, previewHeight)
        cameraManager?.setFocusExposureNormalized(0f)

        scheduleFocusDismiss()
    }

    fun onFocusExposureChanged(ev: Float) {
        val clamped = ev.coerceIn(-1f, 1f)
        _uiState.update { it.copy(focusExposureEv = clamped) }
        cameraManager?.setFocusExposureNormalized(clamped)
        scheduleFocusDismiss()
    }

    private fun scheduleFocusDismiss() {
        focusDismissJob?.cancel()
        focusDismissJob = viewModelScope.launch {
            delay(3200)
            _uiState.update { it.copy(focusRingPosition = null) }
        }
    }

    // Filter controls
    fun toggleFilterTray() {
        _uiState.update {
            it.copy(
                isFilterTrayOpen = !it.isFilterTrayOpen,
                isAspectRatioTrayOpen = false
            )
        }
    }

    fun onFilterSelected(preset: FilterPreset) {
        _uiState.update { it.copy(selectedFilter = preset) }
        settingsRepository?.saveFilter(preset)
    }

    fun onFilterIntensityChanged(intensity: Float) {
        _uiState.update { it.copy(filterIntensity = intensity) }
        settingsRepository?.saveFilterIntensity(intensity)
    }

    /**
     * Master Plan 2.0 Signature Feature: Build a custom Look from any user-chosen photo.
     */
    fun onExtractCustomLookFromUri(context: Context, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeStream(stream, null, opts)
                } ?: return@launch
                val matrix = ColorFilterEngine.extractLookFromBitmap(bitmap)
                bitmap.recycle()
                settingsRepository?.saveCustomLookMatrix(matrix)
                settingsRepository?.saveFilter(FilterPreset.CUSTOM_MATCH)
                _uiState.update {
                    it.copy(
                        selectedFilter = FilterPreset.CUSTOM_MATCH,
                        customLookVersion = it.customLookVersion + 1
                    )
                }
                showToast("Custom Look extracted!", 1800L)
            } catch (_: Throwable) {
                showToast("Couldn't read Look from photo", 1800L)
            }
        }
    }

    private var burstJob: Job? = null

    fun openGalleryViewer() {
        if (_uiState.value.lastCapturedMediaUri != null) {
            _uiState.update { it.copy(isGalleryViewerOpen = true) }
        }
    }

    fun closeGalleryViewer() {
        _uiState.update { it.copy(isGalleryViewerOpen = false) }
    }

    fun onDeleteMedia(uri: Uri, context: Context) {
        try {
            context.contentResolver.delete(uri, null, null)
            _uiState.update {
                it.copy(
                    lastCapturedMediaUri = null,
                    isGalleryViewerOpen = false
                )
            }
        } catch (e: Exception) {
            _uiState.update { it.copy(isGalleryViewerOpen = false) }
        }
    }

    fun onMoreModeSelected(moreMode: MoreMode) {
        when (moreMode) {
            MoreMode.FOOD -> {
                _uiState.update { it.copy(activeMoreMode = MoreMode.FOOD, mode = CameraMode.PHOTO) }
            }
            else -> {
                showToast("${moreMode.title} is not available on this camera", 2200L)
            }
        }
    }

    fun clearActiveMoreMode() {
        _uiState.update { it.copy(activeMoreMode = null) }
    }

    fun startBurstCapture() {
        if (_uiState.value.isBurstCapturing || _uiState.value.isRecordingVideo) return

        burstJob?.cancel()
        burstJob = viewModelScope.launch {
            _uiState.update { it.copy(isBurstCapturing = true, burstCount = 0) }
            var count = 0
            while (count < 15) { // Burst up to 15 shots
                count++
                _uiState.update { it.copy(burstCount = count) }
                executeStillCapture()
                delay(280)
            }
            stopBurstCapture()
        }
    }

    fun stopBurstCapture() {
        burstJob?.cancel()
        burstJob = null
        _uiState.update { it.copy(isBurstCapturing = false, burstCount = 0) }
    }

    fun onPauseResumeVideo() {
        if (_uiState.value.isVideoPaused) {
            cameraManager?.resumeVideoRecording()
            _uiState.update { it.copy(isVideoPaused = false) }
        } else {
            cameraManager?.pauseVideoRecording()
            _uiState.update { it.copy(isVideoPaused = true) }
        }
    }

    fun onCaptureSnapshotDuringVideo() {
        executeStillCapture()
    }

    fun toggleSettings() {
        _uiState.update { it.copy(isSettingsOpen = !it.isSettingsOpen) }
    }

    fun onSettingsChanged(settings: CameraSettings) {
        val sanitized = settings
        _uiState.update { it.copy(settings = sanitized) }
        settingsRepository?.saveSettings(sanitized)
    }

    fun onShutterPressed() {
        val currentState = _uiState.value

        when (currentState.mode) {
            CameraMode.VIDEO -> {
                if (currentState.isRecordingVideo) {
                    stopVideoRecording()
                } else {
                    startVideoRecording()
                }
            }
            CameraMode.NIGHT -> {
                startNightModeCapture()
            }
            else -> {
                // PHOTO, PORTRAIT, PRO
                if (currentState.timerSeconds > 0) {
                    startTimerCountdown {
                        executeStillCapture()
                    }
                } else {
                    executeStillCapture()
                }
            }
        }
    }

    private fun startTimerCountdown(onFinished: () -> Unit) {
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            var remaining = _uiState.value.timerSeconds
            while (remaining > 0) {
                _uiState.update { it.copy(timerCountdownRemaining = remaining) }
                delay(1000)
                remaining--
            }
            _uiState.update { it.copy(timerCountdownRemaining = 0) }
            onFinished()
        }
    }

    private fun executeStillCapture() {
        val state = _uiState.value
        val useScreenFlash = state.isFrontCamera && state.flashMode == FlashMode.ON

        // Trigger white shutter flash (or longer warm screen fill-light flash for front selfies)
        viewModelScope.launch {
            if (useScreenFlash) {
                _uiState.update { it.copy(isScreenFlashActive = true) }
                delay(280)
                _uiState.update { it.copy(isScreenFlashActive = false) }
            } else {
                _uiState.update { it.copy(isShutterFlashing = true) }
                delay(90)
                _uiState.update { it.copy(isShutterFlashing = false) }
            }
        }

        cameraManager?.takePicture(
            mode = state.mode,
            aspectRatio = state.aspectRatio,
            zoomRatio = state.zoomRatio,
            deviceProfile = state.deviceProfile,
            filter = state.selectedFilter,
            filterIntensity = state.filterIntensity,
            portraitBlurLevel = state.portraitState.blurLevel,
            portraitEffect = state.portraitState.effect,
            activeMoreMode = state.activeMoreMode,
            enableAiUpscaler = state.settings.enableAiFlagshipUpscaler,
            autoHdr = state.settings.autoHdr,
            highEfficiencyPictures = state.settings.highEfficiencyPictures,
            enableWatermark = state.settings.enableWatermark,
            enableShutterSound = state.settings.shutterSound,
            keepUnenhancedOriginals = state.settings.keepUnenhancedOriginals,
            sceneAwareTone = state.settings.sceneAwareTone,
            onInstantSaved = { savedUri, willEnhanceInBackground, originalPath, plan ->
                _uiState.update { current ->
                    val updatedOrigs = if (originalPath != null) {
                        current.originalPathByUri + (savedUri to originalPath)
                    } else {
                        current.originalPathByUri
                    }
                    current.copy(
                        lastCapturedMediaUri = savedUri,
                        mediaVersion = current.mediaVersion + 1,
                        processingUris = if (willEnhanceInBackground) current.processingUris + savedUri else current.processingUris,
                        originalPathByUri = updatedOrigs,
                        isHoldStillActive = plan?.shouldShowHoldStillRing == true,
                        lastPipelineNote = plan?.planSummary
                    )
                }
            },
            onEnhancementComplete = { enhancedUri, wasAiReconstructed, pipelineNote ->
                _uiState.update { current ->
                    current.copy(
                        processingUris = current.processingUris - enhancedUri,
                        enhancedUris = current.enhancedUris + enhancedUri,
                        aiReconstructedUris = if (wasAiReconstructed) current.aiReconstructedUris + enhancedUri else current.aiReconstructedUris,
                        mediaVersion = current.mediaVersion + 1,
                        isHoldStillActive = false,
                        lastPipelineNote = pipelineNote ?: current.lastPipelineNote
                    )
                }
                val saveFailure = pipelineNote?.takeIf {
                    it.contains("export failed", ignoreCase = true) ||
                        it.contains("could not be saved", ignoreCase = true)
                }
                showToast(
                    saveFailure ?: if (wasAiReconstructed) {
                        "Lightstack + AI Reconstructed"
                    } else {
                        "Lightstack complete"
                    },
                    1800L
                )
            }
        )
    }

    private fun startNightModeCapture() {
        if (_uiState.value.nightState.isCapturingMultiFrame) return

        val durationSec = _uiState.value.nightState.estimatedDurationSec
        nightCaptureJob?.cancel()
        nightCaptureJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    nightState = it.nightState.copy(
                        isCapturingMultiFrame = true,
                        captureProgress = 0f
                    )
                )
            }

            val steps = 30
            val delayPerStep = (durationSec * 1000L) / steps
            for (step in 1..steps) {
                delay(delayPerStep)
                _uiState.update {
                    it.copy(
                        nightState = it.nightState.copy(
                            captureProgress = step.toFloat() / steps
                        )
                    )
                }
            }

            executeStillCapture()

            delay(300)
            _uiState.update {
                it.copy(
                    nightState = it.nightState.copy(
                        isCapturingMultiFrame = false,
                        captureProgress = 0f
                    )
                )
            }
        }
    }

    private fun startVideoRecording() {
        val started = cameraManager?.startVideoRecording(
            enableShutterSound = _uiState.value.settings.shutterSound,
            onVideoSaved = { uri ->
                _uiState.update {
                    it.copy(
                        isRecordingVideo = false,
                        lastCapturedMediaUri = uri,
                        recordingDurationSeconds = 0
                    )
                }
            },
            onDurationUpdate = { seconds ->
                _uiState.update { it.copy(recordingDurationSeconds = seconds) }
            }
        ) ?: false
        _uiState.update {
            it.copy(
                isRecordingVideo = started,
                recordingDurationSeconds = if (started) 0 else it.recordingDurationSeconds
            )
        }
    }

    private fun stopVideoRecording() {
        cameraManager?.stopVideoRecording()
        _uiState.update { it.copy(isRecordingVideo = false) }
    }

    // Pro Mode Adjustments
    fun onProControlSelected(control: ProControl?) {
        _uiState.update {
            it.copy(proState = it.proState.copy(selectedControl = control))
        }
    }

    fun onIsoChanged(iso: Int) {
        val state = _uiState.value
        val range = state.cameraCapabilities.exposureTimeRangeNs
        val shutterIndex = when {
            iso == 0 -> 0
            state.proState.shutterSpeedIndex > 0 -> state.proState.shutterSpeedIndex
            else -> ProControlState.SHUTTER_SPEEDS.indexOfFirst { speed ->
                speed != "AUTO" && range?.contains(shutterSpeedNanos(speed)) == true &&
                    speed == "1/60"
            }.takeIf { it > 0 } ?: ProControlState.SHUTTER_SPEEDS.indexOfFirst { speed ->
                speed != "AUTO" && range?.contains(shutterSpeedNanos(speed)) == true
            }.coerceAtLeast(1)
        }
        val updatedIso = if (iso == 0 || state.cameraCapabilities.isoRange?.contains(iso) == true) iso else 0
        _uiState.update { it.copy(proState = it.proState.copy(iso = updatedIso, shutterSpeedIndex = shutterIndex)) }
        cameraManager?.applyProSettings(_uiState.value.proState)
    }

    fun onShutterSpeedChanged(index: Int) {
        val state = _uiState.value
        val iso = when {
            index == 0 -> 0
            state.proState.iso > 0 -> state.proState.iso
            else -> state.cameraCapabilities.isoRange?.let { range ->
                if (100 in range) 100 else range.first
            } ?: 0
        }
        _uiState.update { it.copy(proState = it.proState.copy(iso = iso, shutterSpeedIndex = index)) }
        cameraManager?.applyProSettings(_uiState.value.proState)
    }

    fun onEvChanged(step: Int) {
        _uiState.update {
            it.copy(proState = it.proState.copy(exposureCompensation = step))
        }
        cameraManager?.applyProSettings(_uiState.value.proState)
    }

    fun onFocusChanged(distance: Float) {
        _uiState.update {
            it.copy(proState = it.proState.copy(manualFocusDistance = distance))
        }
        cameraManager?.applyProSettings(_uiState.value.proState)
    }

    fun onWbChanged(kelvin: Int) {
        _uiState.update {
            it.copy(proState = it.proState.copy(whiteBalanceKelvin = kelvin))
        }
        cameraManager?.applyProSettings(_uiState.value.proState)
    }

    fun onMeteringChanged(mode: MeteringMode) {
        _uiState.update {
            it.copy(proState = it.proState.copy(meteringMode = mode))
        }
        cameraManager?.applyProSettings(_uiState.value.proState)
    }

    // Portrait Adjustments
    fun onPortraitBlurChanged(level: Int) {
        _uiState.update {
            it.copy(portraitState = it.portraitState.copy(blurLevel = level))
        }
    }

    fun onPortraitEffectSelected(effect: PortraitEffect) {
        _uiState.update {
            it.copy(portraitState = it.portraitState.copy(effect = effect))
        }
    }

    override fun onCleared() {
        super.onCleared()
        sensorManager?.unregisterListener(this)
    }

    private fun shutterSpeedNanos(speed: String): Long {
        return try {
            when {
                speed.startsWith("1/") -> 1_000_000_000L / speed.substring(2).toLong()
                speed.endsWith("s") -> speed.dropLast(1).toDouble().let { (it * 1_000_000_000L).toLong() }
                else -> 0L
            }
        } catch (_: NumberFormatException) {
            0L
        }
    }
}
