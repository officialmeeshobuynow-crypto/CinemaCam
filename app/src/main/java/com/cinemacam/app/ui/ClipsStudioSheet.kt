package com.cinemacam.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cinemacam.app.offline.ExportOptions
import com.cinemacam.app.offline.ExportProgress
import com.cinemacam.app.storage.ClipRecord

@Composable
fun ClipsStudioOverlay(
    clips: List<ClipRecord>,
    exportProgress: ExportProgress,
    onExport: (ClipRecord, ExportOptions) -> Unit,
    onCancelExport: () -> Unit,
    onDelete: (ClipRecord) -> Unit,
    onClose: () -> Unit
) {
    var selectedClip by remember { mutableStateOf<ClipRecord?>(clips.firstOrNull { !it.metadata.isLiveBlurBaked } ?: clips.firstOrNull()) }
    var blurStrength by remember { mutableFloatStateOf(0.7f) }
    var useMulticlass by remember { mutableStateOf(true) }
    var applyGyroEis by remember { mutableStateOf(false) }
    var cropPercent by remember { mutableFloatStateOf(15f) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xF20B0E14))
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Clips & Re-Blur Studio", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                    Text("Original masters stay untouched in app storage", color = Color(0xFF9AA7B8), fontSize = 11.sp)
                }
                IconButton(onClick = onClose, enabled = !exportProgress.isRunning) {
                    Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                }
            }

            Spacer(Modifier.height(10.dp))

            if (clips.isEmpty()) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("No saved master clips yet.\nRecord a video first.", color = Color(0xFF99A3B3), fontSize = 14.sp)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(clips, key = { it.metadata.clipId }) { clip ->
                        val isSelected = selectedClip?.metadata?.clipId == clip.metadata.clipId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isSelected) Color(0xFF1F2937) else Color(0xFF141923))
                                .border(
                                    1.dp,
                                    if (isSelected) Color(0xFFFFD54F) else Color(0xFF283141),
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable(enabled = !exportProgress.isRunning) {
                                    selectedClip = clip
                                    applyGyroEis = clip.hasValidGyro
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(clip.metadata.clipId, color = Color.White, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                                Text(
                                    "${clip.metadata.lensFacing} • ${clip.metadata.width}x${clip.metadata.height}@${clip.metadata.requestedFps} • ${"%.1f".format(clip.fileSizeMb)} MB",
                                    color = Color(0xFFB5C0CE),
                                    fontSize = 11.sp
                                )
                                Text(
                                    buildString {
                                        append(if (clip.metadata.isLiveBlurBaked) "Live Blur baked" else "Clean Master (re-editable)")
                                        if (clip.hasValidGyro) append(" • Gyro EIS data")
                                    },
                                    color = if (clip.metadata.isLiveBlurBaked) Color(0xFFFCD34D) else Color(0xFF4ADE80),
                                    fontSize = 10.sp
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (selectedClip?.metadata?.clipId == clip.metadata.clipId) selectedClip = null
                                    onDelete(clip)
                                },
                                enabled = !exportProgress.isRunning
                            ) {
                                Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = Color(0xFFEF4444))
                            }
                        }
                    }
                }
            }

            // Re-blur & Gyro EIS Editor Controls
            selectedClip?.let { clip ->
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF141923))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Export Settings • ${clip.metadata.clipId}",
                        color = Color(0xFFFFD54F),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )

                    if (clip.metadata.isLiveBlurBaked) {
                        Text(
                            "Note: This clip was recorded in Live Blur mode (blur already baked in). Use Clean 4K/1080p mode for adjustable re-blur.",
                            color = Color(0xFFFBBF24),
                            fontSize = 11.sp
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Blur Strength: ${(blurStrength * 100).toInt()}%", color = Color.White, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            StudioPill("Fast FP16", !useMulticlass) { useMulticlass = false }
                            StudioPill("Cinema MC", useMulticlass) { useMulticlass = true }
                        }
                    }
                    Slider(
                        value = blurStrength,
                        onValueChange = { blurStrength = it },
                        enabled = !exportProgress.isRunning
                    )

                    if (clip.hasValidGyro) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Apply Offline Gyro EIS (${cropPercent.toInt()}% crop)", color = Color.White, fontSize = 12.sp)
                            Switch(
                                checked = applyGyroEis,
                                onCheckedChange = { applyGyroEis = it },
                                enabled = !exportProgress.isRunning
                            )
                        }
                        if (applyGyroEis) {
                            Slider(
                                value = cropPercent,
                                onValueChange = { cropPercent = it },
                                valueRange = 10f..20f,
                                enabled = !exportProgress.isRunning
                            )
                        }
                    } else {
                        Text("Gyro sidecar not available for this clip.", color = Color(0xFF8893A5), fontSize = 11.sp)
                    }

                    if (exportProgress.isRunning) {
                        LinearProgressIndicator(
                            progress = { exportProgress.progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${(exportProgress.progress * 100).toInt()}% • ${exportProgress.statusText}",
                                color = Color(0xFFD6E4F0),
                                fontSize = 11.sp
                            )
                            OutlinedButton(onClick = onCancelExport) { Text("Cancel") }
                        }
                    } else {
                        exportProgress.error?.let {
                            Text(it, color = Color(0xFFEF4444), fontSize = 11.sp)
                        }
                        exportProgress.resultUri?.let {
                            Text("Exported to Movies/CinemaCam!", color = Color(0xFF4ADE80), fontSize = 11.sp)
                        }
                        Button(
                            onClick = {
                                onExport(
                                    clip,
                                    ExportOptions(
                                        blurStrength = blurStrength,
                                        useMulticlassModel = useMulticlass,
                                        applyGyroEis = applyGyroEis && clip.hasValidGyro,
                                        cropFraction = cropPercent / 100f
                                    )
                                )
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFD54F), contentColor = Color.Black),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Export Edited Video to Gallery", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioPill(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Color(0xFFFFD54F) else Color(0xFF283141))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            color = if (selected) Color.Black else Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}
