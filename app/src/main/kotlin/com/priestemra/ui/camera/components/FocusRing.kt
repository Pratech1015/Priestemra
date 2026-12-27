package com.priestemra.ui.camera.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.priestemra.ui.theme.SamsungWhite40
import com.priestemra.ui.theme.SamsungYellow
import kotlin.math.roundToInt

/**
 * Samsung One UI-style Focus Ring with interactive vertical Exposure (EV) Sun Slider.
 */
@Composable
fun FocusRing(
    position: Offset,
    exposureEv: Float = 0f, // -1.0f .. +1.0f
    onExposureChanged: (Float) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val infiniteTransition = rememberInfiniteTransition(label = "focusPulse")
    val scale by infiniteTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "focusRingScale"
    )

    val ringSize = 72.dp
    val sliderHeight = 110.dp
    val totalWidth = 116.dp
    val ringOffsetX = with(density) { (ringSize / 2f).toPx() }
    val sliderOffsetY = with(density) { (sliderHeight / 2f).toPx() }

    Row(
        modifier = modifier
            .offset {
                IntOffset(
                    (position.x - ringOffsetX).roundToInt(),
                    (position.y - sliderOffsetY).roundToInt()
                )
            }
            .width(totalWidth)
            .height(sliderHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Main focus ring
        Canvas(modifier = Modifier.size(ringSize)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = (size.width / 2f - 4.dp.toPx()) * scale

            // Main focus circle
            drawCircle(
                color = SamsungYellow,
                radius = radius,
                center = center,
                style = Stroke(width = 2.dp.toPx())
            )

            // Center dot
            drawCircle(
                color = SamsungYellow,
                radius = 3.dp.toPx(),
                center = center
            )

            // 4 outer corner ticks (Samsung style)
            val tickLength = 6.dp.toPx()
            drawLine(
                color = SamsungYellow,
                start = Offset(center.x, center.y - radius - tickLength),
                end = Offset(center.x, center.y - radius),
                strokeWidth = 2.dp.toPx()
            )
            drawLine(
                color = SamsungYellow,
                start = Offset(center.x, center.y + radius),
                end = Offset(center.x, center.y + radius + tickLength),
                strokeWidth = 2.dp.toPx()
            )
            drawLine(
                color = SamsungYellow,
                start = Offset(center.x - radius - tickLength, center.y),
                end = Offset(center.x - radius, center.y),
                strokeWidth = 2.dp.toPx()
            )
            drawLine(
                color = SamsungYellow,
                start = Offset(center.x + radius, center.y),
                end = Offset(center.x + radius + tickLength, center.y),
                strokeWidth = 2.dp.toPx()
            )
        }

        // One UI Vertical Exposure (EV) Sun Slider
        Box(
            modifier = Modifier
                .width(32.dp)
                .height(sliderHeight)
                .pointerInput(exposureEv) {
                    detectVerticalDragGestures { change, dragAmount ->
                        change.consume()
                        val delta = -dragAmount / (size.height * 0.7f)
                        onExposureChanged((exposureEv + delta).coerceIn(-1f, 1f))
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            // Vertical track line
            Canvas(modifier = Modifier.fillMaxHeight().width(2.dp)) {
                drawLine(
                    color = SamsungWhite40,
                    start = Offset(size.width / 2f, 8.dp.toPx()),
                    end = Offset(size.width / 2f, size.height - 8.dp.toPx()),
                    strokeWidth = 1.5.dp.toPx()
                )
            }

            // Sun thumb indicator positioned by EV (-1 = bottom, +1 = top)
            val maxTravelPx = with(density) { (sliderHeight / 2f - 14.dp).toPx() }
            Icon(
                imageVector = Icons.Outlined.WbSunny,
                contentDescription = "Exposure",
                tint = SamsungYellow,
                modifier = Modifier
                    .size(20.dp)
                    .offset {
                        IntOffset(0, (-exposureEv * maxTravelPx).roundToInt())
                    }
            )
        }
    }
}
