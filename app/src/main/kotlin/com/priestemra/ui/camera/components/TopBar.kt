package com.priestemra.ui.camera.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.priestemra.camera.AspectRatioMode
import com.priestemra.camera.FlashMode
import com.priestemra.ui.theme.SamsungWhite
import com.priestemra.ui.theme.SamsungWhite20
import com.priestemra.ui.theme.SamsungWhite85
import com.priestemra.ui.theme.SamsungYellow

@Composable
fun TopBar(
    flashMode: FlashMode,
    timerSeconds: Int,
    aspectRatio: AspectRatioMode,
    isFilterActive: Boolean,
    onFlashClick: () -> Unit,
    onTimerClick: () -> Unit,
    onAspectRatioClick: () -> Unit,
    onFilterClick: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pillBrush = remember {
        Brush.verticalGradient(
            listOf(Color(0x991C1C1E), Color(0x88101012))
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(pillBrush)
                .border(0.75.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(28.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Flash Button
            TopBarIconButton(
                isHighlighted = flashMode != FlashMode.OFF,
                onClick = onFlashClick
            ) {
                AnimatedContent(
                    targetState = flashMode,
                    transitionSpec = {
                        (fadeIn(spring(stiffness = Spring.StiffnessMedium)) + scaleIn(initialScale = 0.78f))
                            .togetherWith(fadeOut() + scaleOut(targetScale = 0.78f))
                    },
                    label = "flashIcon"
                ) { mode ->
                    val (icon, tint) = when (mode) {
                        FlashMode.OFF -> Icons.Outlined.FlashOff to SamsungWhite85
                        FlashMode.AUTO -> Icons.Outlined.FlashAuto to SamsungYellow
                        FlashMode.ON -> Icons.Outlined.FlashOn to SamsungYellow
                    }
                    Icon(
                        imageVector = icon,
                        contentDescription = "Flash",
                        tint = tint,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // Timer Button
            TopBarIconButton(
                isHighlighted = timerSeconds > 0,
                onClick = onTimerClick
            ) {
                AnimatedContent(
                    targetState = timerSeconds,
                    transitionSpec = {
                        (fadeIn(spring(stiffness = Spring.StiffnessMedium)) + scaleIn(initialScale = 0.75f))
                            .togetherWith(fadeOut() + scaleOut(targetScale = 0.75f))
                    },
                    label = "timerState"
                ) { secs ->
                    if (secs > 0) {
                        Text(
                            text = "${secs}s",
                            color = SamsungYellow,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.Timer,
                            contentDescription = "Timer",
                            tint = SamsungWhite85,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            // Aspect Ratio Pill
            TopBarIconButton(
                isHighlighted = aspectRatio != AspectRatioMode.RATIO_3_4,
                onClick = onAspectRatioClick
            ) {
                AnimatedContent(
                    targetState = aspectRatio.label,
                    transitionSpec = {
                        (fadeIn(spring(stiffness = Spring.StiffnessMedium)) + scaleIn(initialScale = 0.8f))
                            .togetherWith(fadeOut() + scaleOut(targetScale = 0.8f))
                    },
                    label = "ratioLabel"
                ) { label ->
                    Text(
                        text = label,
                        color = if (aspectRatio != AspectRatioMode.RATIO_3_4) SamsungYellow else SamsungWhite,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
            }

            // Looks / Filters Wand Button
            TopBarIconButton(
                isHighlighted = isFilterActive,
                onClick = onFilterClick
            ) {
                val tint by animateColorAsState(
                    targetValue = if (isFilterActive) SamsungYellow else SamsungWhite85,
                    label = "filterTint"
                )
                Icon(
                    imageVector = Icons.Outlined.AutoFixHigh,
                    contentDescription = "Looks & Filters",
                    tint = tint,
                    modifier = Modifier.size(22.dp)
                )
            }

            // Settings Button
            TopBarIconButton(onClick = onSettingsClick) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = "Settings",
                    tint = SamsungWhite85,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

@Composable
private fun TopBarIconButton(
    isHighlighted: Boolean = false,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.84f else 1.0f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow),
        label = "topBarPress"
    )
    val bgColor by animateColorAsState(
        targetValue = if (isHighlighted) SamsungYellow.copy(alpha = 0.16f) else Color.Transparent,
        label = "topBarHighlight"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isHighlighted) SamsungYellow.copy(alpha = 0.35f) else Color.Transparent,
        label = "topBarBorder"
    )

    Box(
        modifier = Modifier
            .size(42.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(CircleShape)
            .background(bgColor)
            .border(0.75.dp, borderColor, CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}
