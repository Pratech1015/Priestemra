package com.priestemra.ui.camera.components

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.priestemra.camera.CameraMode
import com.priestemra.ui.theme.SamsungWhite
import com.priestemra.ui.theme.SamsungWhite60
import com.priestemra.ui.theme.SamsungYellow
import kotlinx.coroutines.launch

@Composable
fun ModeCarousel(
    currentMode: CameraMode,
    onModeSelected: (CameraMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val modes = remember { CameraMode.values().toList() }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    // Scroll to center selected mode
    LaunchedEffect(currentMode) {
        val index = modes.indexOf(currentMode)
        if (index >= 0) {
            coroutineScope.launch {
                if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) {
                    listState.animateScrollToItem(index)
                }
                val layout = listState.layoutInfo
                layout.visibleItemsInfo.firstOrNull { it.index == index }?.let { item ->
                    val middle = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
                    listState.animateScrollBy((item.offset + item.size / 2 - middle).toFloat())
                }
            }
        }
    }

    LazyRow(
        state = listState,
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
        contentPadding = PaddingValues(horizontal = 160.dp)
    ) {
        items(modes) { mode ->
            val isSelected = mode == currentMode
            val dot by animateDpAsState(if (isSelected) 5.dp else 0.dp, spring(dampingRatio = 0.6f), label = "modeDot")
            val textColor by animateColorAsState(
                targetValue = if (isSelected) SamsungWhite else SamsungWhite60,
                label = "modeTextColor"
            )

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onModeSelected(mode) }
                    )
                    .padding(horizontal = 13.dp, vertical = 6.dp)
            ) {
                Text(
                    text = mode.displayName.lowercase().replaceFirstChar { it.uppercase() },
                    color = textColor,
                    fontSize = 15.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                )
                Box(Modifier.padding(top = 3.dp).height(5.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(dot).clip(CircleShape).background(SamsungYellow))
                }
            }
        }
    }
}
