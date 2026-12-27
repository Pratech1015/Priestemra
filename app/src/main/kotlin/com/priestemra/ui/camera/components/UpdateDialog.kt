package com.priestemra.ui.camera.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.priestemra.ui.theme.*
import com.priestemra.update.ReleaseInfo

@Composable
fun UpdateDialog(
    release: ReleaseInfo,
    isDownloading: Boolean,
    downloadProgress: Float,
    errorText: String?,
    onUpdateClick: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = { if (!isDownloading) onDismiss() }) {
        Surface(
            color = Color(0xFF1C1C1E),
            shape = RoundedCornerShape(26.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(SamsungYellow.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.SystemUpdate,
                            contentDescription = "Update available",
                            tint = SamsungYellow,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Column {
                        Text(
                            text = "Software update",
                            color = SamsungWhite,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Priestemra ${release.versionTag} available",
                            color = SamsungYellow,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                HorizontalDivider(color = Color(0xFF2C2C2E))

                Text(
                    text = release.releaseNotes.take(400),
                    color = SamsungWhite85,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )

                if (errorText != null) {
                    Text(
                        text = errorText,
                        color = SamsungRed,
                        fontSize = 12.sp
                    )
                }

                if (isDownloading) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            progress = { downloadProgress.coerceIn(0f, 1f) },
                            color = SamsungYellow,
                            trackColor = Color(0xFF2C2C2E),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                        Text(
                            text = "Downloading update… ${(downloadProgress * 100).toInt()}%",
                            color = SamsungWhite60,
                            fontSize = 12.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !isDownloading,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Later",
                            color = SamsungWhite60,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Button(
                        onClick = onUpdateClick,
                        enabled = !isDownloading,
                        colors = ButtonDefaults.buttonColors(containerColor = SamsungYellow),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.weight(1.4f)
                    ) {
                        Text(
                            text = if (isDownloading) "Updating…" else "Update now",
                            color = SamsungBlack,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
