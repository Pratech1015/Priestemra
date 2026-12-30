package com.priestemra.ui.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.priestemra.MainActivity
import com.priestemra.camera.AspectRatioMode
import com.priestemra.camera.CameraManager
import com.priestemra.camera.CameraMode
import com.priestemra.processing.ColorFilterEngine
import com.priestemra.processing.FilterPreset
import com.priestemra.ui.camera.components.*
import com.priestemra.ui.theme.*
import kotlin.math.roundToInt

@Composable
fun CameraScreen(
    viewModel: CameraViewModel = viewModel()
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsState()

    val activity = context as? MainActivity
    LaunchedEffect(uiState.settings.volumeKeyShutter) {
        activity?.volumeKeyShutterEnabled = uiState.settings.volumeKeyShutter
    }
    LaunchedEffect(activity) {
        activity?.volumeShutterEvents?.collect {
            if (uiState.settings.hapticFeedback) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            }
            viewModel.onShutterPressed()
        }
    }

    var floatingOffsetX by remember { mutableStateOf(80f) }
    var floatingOffsetY by remember { mutableStateOf(1100f) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        hasCameraPermission = permissions[Manifest.permission.CAMERA] == true
    }

    LaunchedEffect(Unit) {
        viewModel.initializeSensors(context)
        if (viewModel.uiState.value.settings.autoCheckUpdates) {
            viewModel.checkForUpdates(context, userInitiated = false)
        }
        if (!hasCameraPermission) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO
                )
            )
        }
    }

    val cameraManager = remember {
        CameraManager(context).also {
            viewModel.cameraManager = it
            it.onError = { message ->
                viewModel.showToast(message, 2600L)
                if (message.contains("video", ignoreCase = true)) {
                    viewModel.resetRecordingState()
                }
            }
            it.onHistogramUpdate = viewModel::onHistogramUpdate
        }
    }

    LaunchedEffect(cameraManager) {
        viewModel.refreshBackCameras()
    }

    DisposableEffect(Unit) {
        onDispose {
            cameraManager.shutdown()
        }
    }

    var previewWidth by remember { mutableStateOf(1f) }
    var previewHeight by remember { mutableStateOf(1f) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }

    LaunchedEffect(uiState.isFrontCamera, uiState.selectedBackCameraId, uiState.aspectRatio, uiState.mode) {
        previewView?.surfaceProvider?.let { surfaceProvider ->
            cameraManager.bindCameraUseCases(
                lifecycleOwner = lifecycleOwner,
                surfaceProvider = surfaceProvider,
                isFrontCamera = uiState.isFrontCamera,
                selectedBackCameraId = uiState.selectedBackCameraId,
                aspectRatio = uiState.aspectRatio,
                flashMode = uiState.flashMode,
                zoomRatio = uiState.zoomRatio,
                mode = uiState.mode
            )
            viewModel.onCameraUseCasesBound()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SamsungBlack)
    ) {
        if (hasCameraPermission) {
            val containerW = maxWidth
            val containerH = maxHeight
            val targetRatio = uiState.aspectRatio.ratio
            val (targetW, targetH) = if (targetRatio > 0f) {
                val widthByHeight = containerH * targetRatio
                if (widthByHeight <= containerW) {
                    widthByHeight to containerH
                } else {
                    containerW to (containerW / targetRatio)
                }
            } else {
                containerW to containerH
            }
            val animatedW by animateDpAsState(
                targetValue = targetW,
                animationSpec = tween(durationMillis = 220),
                label = "ratioW"
            )
            val animatedH by animateDpAsState(
                targetValue = targetH,
                animationSpec = tween(durationMillis = 220),
                label = "ratioH"
            )

            // Viewfinder Container with true dynamic Aspect Ratio framing
            Box(
                modifier = Modifier
                    .width(animatedW)
                    .height(animatedH)
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(if (uiState.aspectRatio == AspectRatioMode.RATIO_FULL) 0.dp else 12.dp))
            ) {
                // Viewfinder PreviewView with GPU-accelerated live Look/Filter RenderEffect
                AndroidView(
                    factory = { ctx ->
                        PreviewView(ctx).apply {
                            // COMPATIBLE uses TextureView so Android 12+ RenderEffect applies live color filters at 60fps
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                            previewView = this
                            cameraManager.initialize(
                                lifecycleOwner = lifecycleOwner,
                                surfaceProvider = this.surfaceProvider,
                                isFrontCamera = uiState.isFrontCamera,
                                selectedBackCameraId = uiState.selectedBackCameraId,
                                aspectRatio = uiState.aspectRatio,
                                flashMode = uiState.flashMode,
                                zoomRatio = uiState.zoomRatio,
                                mode = uiState.mode,
                                onInitialized = { viewModel.onCameraUseCasesBound() }
                            )
                        }
                    },
                    update = { view ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            val activeLook = uiState.selectedFilter
                            val intensity = uiState.filterIntensity
                            // Touch customLookVersion so Compose recomposes when user extracts a new Look from photo
                            @Suppress("UNUSED_VARIABLE")
                            val lookVer = uiState.customLookVersion
                            if (activeLook != FilterPreset.ORIGINAL && intensity > 0.01f && uiState.mode != CameraMode.PRO) {
                                val cm = ColorFilterEngine.getColorMatrix(activeLook, intensity)
                                view.setRenderEffect(
                                    RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(cm))
                                )
                            } else {
                                view.setRenderEffect(null)
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { coordinates ->
                            previewWidth = coordinates.size.width.toFloat()
                            previewHeight = coordinates.size.height.toFloat()
                        }
                        .pointerInput(Unit) {
                            detectTransformGestures { _, _, zoom, _ ->
                                if (zoom != 1f) {
                                    viewModel.onZoomPinchDelta(zoom)
                                }
                            }
                        }
                        .pointerInput(uiState.settings.swipeToFlipCamera, uiState.settings.hapticFeedback) {
                            var totalDrag = 0f
                            detectVerticalDragGestures(
                                onDragStart = { totalDrag = 0f },
                                onDragEnd = {
                                    if (uiState.settings.swipeToFlipCamera && kotlin.math.abs(totalDrag) > 140f) {
                                        if (uiState.settings.hapticFeedback) {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                        viewModel.onSwitchCamera()
                                    }
                                    totalDrag = 0f
                                },
                                onVerticalDrag = { _, dragAmount ->
                                    totalDrag += dragAmount
                                }
                            )
                        }
                        .pointerInput(uiState.zoomRatio, uiState.settings.hapticFeedback) {
                            detectTapGestures(
                                onTap = { offset ->
                                    viewModel.onTapToFocus(offset, previewWidth, previewHeight)
                                },
                                onDoubleTap = {
                                    if (uiState.settings.hapticFeedback) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                    val target = if (uiState.zoomRatio < 1.5f) 2.0f else 1.0f
                                    viewModel.onZoomSelected(target)
                                }
                            )
                        }
                )

                // Live subtle vignette overlay matching active Look
                val vigAmount = if (uiState.mode != CameraMode.PRO) {
                    uiState.selectedFilter.vignetteAmount * uiState.filterIntensity
                } else {
                    0f
                }
                if (vigAmount > 0.01f) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val radius = maxOf(size.width, size.height) * 0.72f
                        drawRect(
                            brush = Brush.radialGradient(
                                0.55f to Color.Transparent,
                                1.0f to Color.Black.copy(alpha = (vigAmount * 1.15f).coerceIn(0f, 0.55f)),
                                center = Offset(size.width / 2f, size.height / 2f),
                                radius = radius
                            )
                        )
                    }
                }

                // Grid Lines & Horizon Level Overlay
                GridAndLevelOverlay(
                    showGrid = uiState.settings.showGridLines,
                    showLevel = uiState.settings.showLevelIndicator,
                    tiltDegrees = uiState.horizonTiltDegrees
                )

                // One UI Focus Ring with interactive vertical EV Sun Slider
                uiState.focusRingPosition?.let { pos ->
                    FocusRing(
                        position = pos,
                        exposureEv = uiState.focusExposureEv,
                        onExposureChanged = { viewModel.onFocusExposureChanged(it) }
                    )
                }

                // Shutter Flash Animation Overlay
                AnimatedVisibility(
                    visible = uiState.isShutterFlashing,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.White.copy(alpha = 0.85f))
                    )
                }

                // Front Camera Warm Screen Fill-Light Flash Overlay
                AnimatedVisibility(
                    visible = uiState.isScreenFlashActive,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFFFFF8E8))
                    )
                }
            }

            // Top Status Bar (Hide when in MORE mode)
            if (uiState.mode != CameraMode.MORE) {
                Column(
                    modifier = Modifier.align(Alignment.TopCenter),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    TopBar(
                        flashMode = uiState.flashMode,
                        timerSeconds = uiState.timerSeconds,
                        aspectRatio = uiState.aspectRatio,
                        isFilterActive = uiState.selectedFilter != FilterPreset.ORIGINAL,
                        onFlashClick = { viewModel.onFlashToggle() },
                        onTimerClick = { viewModel.onTimerToggle() },
                        onAspectRatioClick = { viewModel.onAspectRatioToggle() },
                        onFilterClick = { viewModel.toggleFilterTray() },
                        onSettingsClick = { viewModel.toggleSettings() }
                    )

                    // Inline One UI Aspect Ratio Selector Strip
                    AnimatedVisibility(
                        visible = uiState.isAspectRatioTrayOpen,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Surface(
                            color = SamsungOverlay,
                            shape = RoundedCornerShape(24.dp),
                            modifier = Modifier.padding(top = 6.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AspectRatioMode.values().forEach { mode ->
                                    val selected = mode == uiState.aspectRatio
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(if (selected) SamsungYellow else Color.Transparent)
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = null,
                                                onClick = {
                                                    if (uiState.settings.hapticFeedback) {
                                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    }
                                                    viewModel.onAspectRatioSelected(mode)
                                                }
                                            )
                                            .padding(horizontal = 14.dp, vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = mode.label,
                                            color = if (selected) SamsungBlack else SamsungWhite,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Pro Mode Live Histogram
            if (uiState.mode == CameraMode.PRO && uiState.settings.showHistogram) {
                HistogramView(
                    data = uiState.histogramData,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 90.dp, end = 16.dp)
                )
            }

            // Hold Still Dark-Scene Multi-Frame Indicator
            AnimatedVisibility(
                visible = uiState.isHoldStillActive,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Surface(
                    color = SamsungOverlay,
                    shape = RoundedCornerShape(28.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            color = SamsungYellow,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Hold still…",
                            color = SamsungWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Active Timer Countdown Overlay
            if (uiState.timerCountdownRemaining > 0) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "${uiState.timerCountdownRemaining}",
                        color = SamsungYellow,
                        fontSize = 80.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            // Video Recording Duration Banner
            if (uiState.isRecordingVideo) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 110.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(SamsungOverlay)
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    val minutes = uiState.recordingDurationSeconds / 60
                    val seconds = uiState.recordingDurationSeconds % 60
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(SamsungRed)
                        )
                        Text(
                            text = String.format("%02d:%02d", minutes, seconds),
                            color = SamsungWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // Active Burst Count Overlay
            if (uiState.isBurstCapturing) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(80.dp)
                        .clip(RoundedCornerShape(40.dp))
                        .background(SamsungYellow),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "${uiState.burstCount}",
                        color = SamsungBlack,
                        fontSize = 36.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            // Active More Submode Indicator
            if (uiState.mode != CameraMode.MORE) {
                uiState.activeMoreMode?.let { moreMode ->
                    Surface(
                        color = SamsungOverlay,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 110.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = moreMode.title.uppercase(),
                                color = SamsungYellow,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.sp
                            )
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Exit mode",
                                tint = SamsungWhite85,
                                modifier = Modifier
                                    .size(16.dp)
                                    .pointerInput(Unit) {
                                        detectTapGestures {
                                            viewModel.clearActiveMoreMode()
                                        }
                                    }
                            )
                        }
                    }
                }
            }

            // Samsung Scene Optimizer AI Active Badge (Interactive bottom-right sparkle toggle)
            if (uiState.mode != CameraMode.PRO && uiState.mode != CameraMode.MORE) {
                val aiActive = uiState.settings.enableAiFlagshipUpscaler
                Surface(
                    color = if (aiActive) SamsungOverlay else SamsungOverlay.copy(alpha = 0.5f),
                    shape = CircleShape,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(bottom = 220.dp, end = 20.dp)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                if (uiState.settings.hapticFeedback) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                viewModel.onToggleAiMode()
                            }
                        )
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .padding(6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AutoAwesome,
                            contentDescription = "Toggle AI Mode",
                            tint = if (aiActive) SamsungYellow else SamsungWhite40,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // One UI Floating Movable Shutter Button
            if (uiState.settings.floatingShutterButton && uiState.mode != CameraMode.MORE && !uiState.isSettingsOpen) {
                Box(
                    modifier = Modifier
                        .offset { IntOffset(floatingOffsetX.roundToInt(), floatingOffsetY.roundToInt()) }
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(SamsungWhite.copy(alpha = 0.85f))
                        .border(2.dp, SamsungBlack.copy(alpha = 0.25f), CircleShape)
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                floatingOffsetX = (floatingOffsetX + dragAmount.x).coerceAtLeast(0f)
                                floatingOffsetY = (floatingOffsetY + dragAmount.y).coerceAtLeast(100f)
                            }
                        }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                if (uiState.settings.hapticFeedback) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                viewModel.onShutterPressed()
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .border(1.5.dp, SamsungBlack.copy(alpha = 0.15f), CircleShape)
                    )
                }
            }

            // Subtle Samsung-style Status Toast Pill (e.g. "AI enhancement ready")
            AnimatedVisibility(
                visible = uiState.statusToast != null,
                enter = fadeIn() + slideInVertically(initialOffsetY = { -it / 2 }),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 112.dp)
            ) {
                uiState.statusToast?.let { msg ->
                    Surface(
                        color = SamsungOverlay,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AutoAwesome,
                                contentDescription = null,
                                tint = SamsungYellow,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = msg,
                                color = SamsungWhite,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }

            // Bottom Cluster (Filter tray, Overlays, Zoom, Controls, Modes, Shutter)
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Real-Time Filter / Looks Tray with Intensity & Photo Match
                AnimatedVisibility(
                    visible = uiState.isFilterTrayOpen,
                    enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(),
                    exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut()
                ) {
                    FilterTray(
                        selectedFilter = uiState.selectedFilter,
                        intensity = uiState.filterIntensity,
                        onFilterSelected = { viewModel.onFilterSelected(it) },
                        onIntensityChanged = { viewModel.onFilterIntensityChanged(it) },
                        onPickPhotoForLook = { uri -> viewModel.onExtractCustomLookFromUri(context, uri) }
                    )
                }

                // Mode-specific overlays above zoom
                when (uiState.mode) {
                    CameraMode.PRO -> {
                        ProControls(
                            state = uiState.proState,
                            capabilities = uiState.cameraCapabilities,
                            onControlSelected = { viewModel.onProControlSelected(it) },
                            onIsoChanged = { viewModel.onIsoChanged(it) },
                            onShutterSpeedChanged = { viewModel.onShutterSpeedChanged(it) },
                            onEvChanged = { viewModel.onEvChanged(it) },
                            onFocusChanged = { viewModel.onFocusChanged(it) },
                            onWbChanged = { viewModel.onWbChanged(it) },
                            onMeteringChanged = { viewModel.onMeteringChanged(it) }
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                    CameraMode.NIGHT -> {
                        NightControls(state = uiState.nightState)
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                    CameraMode.PORTRAIT -> {
                        PortraitControls(
                            state = uiState.portraitState,
                            onBlurLevelChanged = { viewModel.onPortraitBlurChanged(it) },
                            onEffectSelected = { viewModel.onPortraitEffectSelected(it) }
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                    else -> {}
                }

                // Filters/Looks ONLY appear when the user explicitly clicks the Filters wand button in TopBar
                // Active non-default Look shows a tiny dismissible badge near the top right if tray is closed

                // Quick Back Camera Lens Selector Strip (supports 2, 3, 4+ rear cameras)
                if (!uiState.isFrontCamera && uiState.availableBackCameras.size > 1 && uiState.mode != CameraMode.MORE) {
                    Surface(
                        color = SamsungOverlay,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 8.dp)
                    ) {
                        LazyRow(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            items(uiState.availableBackCameras, key = { it.id }) { lens ->
                                val isSelected = lens.id == uiState.selectedBackCameraId
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (isSelected) SamsungYellow else Color.Transparent)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            onClick = {
                                                if (uiState.settings.hapticFeedback) {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                }
                                                viewModel.onBackCameraSelected(lens.id)
                                            }
                                        )
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = lens.label,
                                        color = if (isSelected) SamsungBlack else SamsungWhite85,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }

                // Zoom Pills with live zoom badge and crisp haptic feedback
                ZoomControls(
                    currentZoom = uiState.zoomRatio,
                    availableZoomLevels = uiState.availableZoomLevels,
                    onZoomSelected = {
                        if (uiState.settings.hapticFeedback) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        viewModel.onZoomSelected(it)
                    }
                )

                Spacer(modifier = Modifier.height(12.dp))

                // Bottom Action Bar (Gallery, Shutter, Flip, Video Controls)
                BottomBar(
                    mode = uiState.mode,
                    isRecording = uiState.isRecordingVideo,
                    isVideoPaused = uiState.isVideoPaused,
                    isFrontCamera = uiState.isFrontCamera,
                    lastMediaUri = uiState.lastCapturedMediaUri,
                    mediaVersion = uiState.mediaVersion,
                    processingCount = uiState.processingUris.size,
                    enableHaptics = uiState.settings.hapticFeedback,
                    onShutterClick = { viewModel.onShutterPressed() },
                    onSwitchCameraClick = { viewModel.onSwitchCamera() },
                    onGalleryClick = { viewModel.openGalleryViewer() },
                    onPauseResumeVideo = { viewModel.onPauseResumeVideo() },
                    onVideoSnapshot = { viewModel.onCaptureSnapshotDuringVideo() },
                    onBurstStart = { viewModel.startBurstCapture() },
                    onBurstStop = { viewModel.stopBurstCapture() }
                )

                // Mode Carousel
                ModeCarousel(
                    currentMode = uiState.mode,
                    onModeSelected = { viewModel.onModeSelected(it) }
                )

                Spacer(modifier = Modifier.height(8.dp))
            }

            // More Modes Fullscreen Overlay
            if (uiState.mode == CameraMode.MORE) {
                MoreModesOverlay(
                    activeMoreMode = uiState.activeMoreMode,
                    onSelectMoreMode = { viewModel.onMoreModeSelected(it) },
                    onClose = { viewModel.onModeSelected(CameraMode.PHOTO) }
                )
            }

            // Samsung One UI Full-Page Settings Screen
            AnimatedVisibility(
                visible = uiState.isSettingsOpen,
                enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
                exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
            ) {
                SettingsScreen(
                    settings = uiState.settings,
                    deviceProfile = uiState.deviceProfile,
                    availableBackCameras = uiState.availableBackCameras,
                    selectedBackCameraId = uiState.selectedBackCameraId,
                    supportsHdrCapture = uiState.cameraCapabilities.supportsExposureCompensation,
                    supportsHeifEncoding = uiState.supportsHeifEncoding,
                    onBackCameraSelected = { viewModel.onBackCameraSelected(it) },
                    isCheckingUpdate = uiState.isCheckingUpdate,
                    onCheckForUpdates = { viewModel.checkForUpdates(context, userInitiated = true) },
                    onSettingsChanged = { viewModel.onSettingsChanged(it) },
                    onDismiss = { viewModel.toggleSettings() }
                )
            }

            // Automatic GitHub Update Dialog
            uiState.availableUpdate?.let { release ->
                UpdateDialog(
                    release = release,
                    isDownloading = uiState.isDownloadingUpdate,
                    downloadProgress = uiState.updateDownloadProgress,
                    errorText = uiState.updateError,
                    onUpdateClick = { viewModel.downloadAndInstallUpdate(context) },
                    onDismiss = { viewModel.dismissUpdateDialog() }
                )
            }

            // Fullscreen Gallery / Photo Viewer Dialog with Hold-to-Compare Before/After
            if (uiState.isGalleryViewerOpen && uiState.lastCapturedMediaUri != null) {
                val activeUri = uiState.lastCapturedMediaUri!!
                GalleryViewerDialog(
                    mediaUri = activeUri,
                    mediaVersion = uiState.mediaVersion,
                    isEnhancing = activeUri in uiState.processingUris,
                    isAiEnhanced = activeUri in uiState.enhancedUris,
                    isAiReconstructed = activeUri in uiState.aiReconstructedUris,
                    originalPath = uiState.originalPathByUri[activeUri],
                    pipelineNote = uiState.lastPipelineNote,
                    activeFilter = uiState.selectedFilter,
                    onClose = { viewModel.closeGalleryViewer() },
                    onDelete = { viewModel.onDeleteMedia(activeUri, context) }
                )
            }
        } else {
            // Permission request screen
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = "Priestemra",
                    color = SamsungYellow,
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Camera and microphone permissions are required to provide flagship image processing and capture.",
                    color = SamsungWhite85,
                    fontSize = 15.sp
                )
                Spacer(modifier = Modifier.height(24.dp))
                Button(
                    onClick = {
                        permissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.CAMERA,
                                Manifest.permission.RECORD_AUDIO
                            )
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = SamsungYellow)
                ) {
                    Text(
                        text = "Grant Permissions",
                        color = SamsungBlack,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}
