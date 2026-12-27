package com.priestemra.ui.camera.components

import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.priestemra.camera.CameraMode
import com.priestemra.ui.theme.*

@Composable
fun BottomBar(
    mode: CameraMode,
    isRecording: Boolean,
    isVideoPaused: Boolean = false,
    isFrontCamera: Boolean,
    lastMediaUri: Uri?,
    mediaVersion: Int = 0,
    processingCount: Int = 0,
    enableHaptics: Boolean = true,
    onShutterClick: () -> Unit,
    onSwitchCameraClick: () -> Unit,
    onGalleryClick: () -> Unit,
    onPauseResumeVideo: () -> Unit = {},
    onVideoSnapshot: () -> Unit = {},
    onBurstStart: (() -> Unit)? = null,
    onBurstStop: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var cameraFlipRotation by remember { mutableStateOf(0f) }
    val animatedRotation by animateFloatAsState(
        targetValue = cameraFlipRotation,
        animationSpec = tween(durationMillis = 350),
        label = "cameraFlip"
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isRecording) {
            // Video Mode Active: Left is Pause / Resume
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(SamsungOverlay)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onPauseResumeVideo
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isVideoPaused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                    contentDescription = if (isVideoPaused) "Resume Video" else "Pause Video",
                    tint = SamsungWhite,
                    modifier = Modifier.size(26.dp)
                )
            }
        } else {
            // Left: Gallery Thumbnail (56dp circular) with Samsung AI refinement ring
            Box(
                modifier = Modifier.size(62.dp),
                contentAlignment = Alignment.Center
            ) {
                if (processingCount > 0) {
                    CircularProgressIndicator(
                        color = SamsungYellow,
                        trackColor = SamsungWhite20,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(62.dp)
                    )
                }

                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(SamsungOverlay)
                        .border(2.dp, if (processingCount > 0) Color.Transparent else SamsungWhite40, CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onGalleryClick
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (lastMediaUri != null) {
                        val imageRequest = remember(lastMediaUri, mediaVersion) {
                            ImageRequest.Builder(context)
                                .data(lastMediaUri)
                                .memoryCacheKey("${lastMediaUri}_$mediaVersion")
                                .diskCacheKey("${lastMediaUri}_$mediaVersion")
                                .crossfade(true)
                                .build()
                        }
                        AsyncImage(
                            model = imageRequest,
                            contentDescription = "Last captured photo",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.Image,
                            contentDescription = "Gallery",
                            tint = SamsungWhite,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }

                if (processingCount > 1) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(SamsungYellow),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "$processingCount",
                            color = SamsungBlack,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Center: Samsung-style Shutter Button
        ShutterButton(
            mode = mode,
            isRecording = isRecording,
            onShutterClick = {
                if (enableHaptics) {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                }
                onShutterClick()
            },
            onBurstStart = onBurstStart,
            onBurstStop = onBurstStop
        )

        if (isRecording) {
            // Video Mode Active: Right is Snapshot Still Capture Button
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(SamsungOverlay)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onVideoSnapshot
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.PhotoCamera,
                    contentDescription = "Take Snapshot",
                    tint = SamsungWhite,
                    modifier = Modifier.size(24.dp)
                )
            }
        } else {
            // Right: Camera switch / flip button (48dp with 3D rotation)
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(SamsungOverlay)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {
                            if (enableHaptics) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            cameraFlipRotation += 180f
                            onSwitchCameraClick()
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.FlipCameraAndroid,
                    contentDescription = "Switch Camera",
                    tint = SamsungWhite,
                    modifier = Modifier
                        .size(26.dp)
                        .graphicsLayer {
                            rotationY = animatedRotation
                        }
                )
            }
        }
    }
}
