package com.priestemra.ui.camera.components

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import com.priestemra.ui.theme.SamsungBlack
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.priestemra.ui.theme.SamsungOverlay
import com.priestemra.ui.theme.SamsungWhite
import com.priestemra.ui.theme.SamsungYellow

import java.util.Locale

@Composable
fun ZoomControls(
    currentZoom: Float,
    availableZoomLevels: List<Float>,
    onZoomSelected: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val isCustomZoom = availableZoomLevels.none { kotlin.math.abs(currentZoom - it) < 0.15f }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (isCustomZoom) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(SamsungOverlay)
                    .padding(horizontal = 10.dp, vertical = 3.dp)
            ) {
                Text(
                    text = String.format(Locale.US, "%.1f×", currentZoom),
                    color = SamsungYellow,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(24.dp))
                .background(SamsungOverlay)
                .padding(horizontal = 6.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                availableZoomLevels.forEach { level ->
                    val isSelected = kotlin.math.abs(currentZoom - level) < 0.15f
                    val textColor by animateColorAsState(
                        targetValue = if (isSelected) SamsungBlack else SamsungWhite,
                        label = "zoomTextColor"
                    )
                    val bgColor by animateColorAsState(
                        targetValue = if (isSelected) SamsungWhite else Color.Transparent,
                        label = "zoomBgColor"
                    )

                    val diameter by animateDpAsState(
                        if (isSelected) 40.dp else 32.dp, spring(dampingRatio = 0.6f), label = "zoomSize"
                    )
                    Box(
                        modifier = Modifier
                            .size(diameter)
                            .clip(CircleShape)
                            .background(bgColor)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { onZoomSelected(level) }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        val label = if (level == level.toInt().toFloat()) {
                            "${level.toInt()}"
                        } else {
                            "$level"
                        }
                        Text(
                            text = (if (level < 1.0f) ".5" else label) + if (isSelected) "×" else "",
                            color = textColor,
                            fontSize = 13.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}
