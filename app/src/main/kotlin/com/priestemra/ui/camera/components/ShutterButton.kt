package com.priestemra.ui.camera.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.priestemra.camera.CameraMode
import com.priestemra.ui.theme.SamsungRed
import com.priestemra.ui.theme.SamsungWhite
import com.priestemra.ui.theme.SamsungWhite85

@Composable
fun ShutterButton(
    mode: CameraMode,
    isRecording: Boolean,
    onShutterClick: () -> Unit,
    onBurstStart: (() -> Unit)? = null,
    onBurstStop: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var isPressed by remember { mutableStateOf(false) }
    var isBursting by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    // The gesture block outlives recompositions, so read the latest values through these
    val click by rememberUpdatedState(onShutterClick)
    val burstStart by rememberUpdatedState(onBurstStart)
    val burstStop by rememberUpdatedState(onBurstStop)
    val canBurst by rememberUpdatedState(mode != CameraMode.VIDEO && !isRecording)

    val bouncy = spring<Dp>(dampingRatio = 0.65f, stiffness = Spring.StiffnessMediumLow)
    val innerSize by animateDpAsState(
        when {
            isRecording -> 30.dp
            isPressed -> 58.dp
            else -> 68.dp
        }, bouncy, label = "shutterSize"
    )
    val corner by animateDpAsState(if (isRecording) 7.dp else 34.dp, bouncy, label = "shutterCorner")
    val fill by animateColorAsState(
        if (isRecording || mode == CameraMode.VIDEO) SamsungRed else SamsungWhite,
        tween(220), label = "shutterFill"
    )

    Box(
        modifier = modifier
            .size(88.dp)
            .semantics {
                contentDescription = if (isRecording) "Stop recording" else "Shutter"
                role = Role.Button
                onClick { click(); true }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        isPressed = true
                        val released = tryAwaitRelease()
                        isPressed = false
                        if (isBursting) {
                            isBursting = false
                            burstStop?.invoke()
                        } else if (released) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            click()
                        }
                    },
                    onLongPress = {
                        val start = burstStart
                        if (canBurst && start != null) {
                            isBursting = true
                            start()
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(88.dp)) {
            drawCircle(color = SamsungWhite, radius = 40.dp.toPx(), style = Stroke(width = 3.dp.toPx()))
            val side = innerSize.toPx()
            drawRoundRect(
                color = fill,
                topLeft = Offset((this.size.width - side) / 2f, (this.size.height - side) / 2f),
                size = Size(side, side),
                cornerRadius = CornerRadius(corner.toPx())
            )
        }
    }
}
