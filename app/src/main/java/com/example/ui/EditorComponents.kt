package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.pipeline.FolderAssetItem
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun FolderProfileChipRow(
    items: List<FolderAssetItem>,
    selectedUri: android.net.Uri?,
    noneLabel: String?,
    onSelectNone: (() -> Unit)?,
    onSelectItem: (FolderAssetItem) -> Unit,
    testTagPrefix: String,
    accentSecondary: Boolean = false,
) {
    val activeContainer = if (accentSecondary) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val activeLabel = if (accentSecondary) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (noneLabel != null && onSelectNone != null) {
            FilterChip(
                selected = selectedUri == null,
                onClick = onSelectNone,
                label = {
                    Text(
                        text = noneLabel,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = activeContainer,
                    selectedLabelColor = activeLabel,
                ),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("${testTagPrefix}_none"),
            )
        }
        items.forEachIndexed { idx, item ->
            val label = if (item.folderLabel.isNotBlank()) {
                "${item.folderLabel}/${item.shortLabel}"
            } else {
                item.shortLabel
            }
            FilterChip(
                selected = selectedUri == item.uri,
                onClick = { onSelectItem(item) },
                label = {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = activeContainer,
                    selectedLabelColor = activeLabel,
                ),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("${testTagPrefix}_$idx"),
            )
        }
    }
}

@Composable
fun FramePreviewCard(
    state: MainUiState,
    onFrameIndexChange: (Int) -> Unit,
    onScrubFinished: () -> Unit,
    onToggleViewMode: () -> Unit,
    onRefreshPreview: () -> Unit,
    onTapToFocus: ((Float, Float) -> Unit)? = null,
) {
    val info = state.selectedClip?.info
    val bmp = state.previewBitmap
    val aspectRatio = when {
        bmp != null && bmp.width > 0 && bmp.height > 0 ->
            (bmp.width.toFloat() / bmp.height.toFloat()).coerceIn(0.65f, 2.2f)
        info != null && info.width > 0 && info.height > 0 ->
            (info.width.toFloat() / info.height.toFloat()).coerceIn(0.65f, 2.2f)
        else -> 16f / 9f
    }
    val tapFocusActive = state.isDngActive && state.bokehEnabled && state.depthMapData != null && onTapToFocus != null

    StudioCard(
        title = stringResource(R.string.section_preview),
        icon = Icons.Outlined.Movie,
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                TextButton(
                    onClick = onToggleViewMode,
                    enabled = info != null && !state.isExporting,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("toggle_preview_view_button"),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(
                            when {
                                state.isDngActive && state.previewRec709View -> R.string.label_preview_srgb
                                state.isDngActive -> R.string.label_preview_raw_log
                                state.previewRec709View -> R.string.label_preview_view
                                else -> R.string.label_preview_log
                            },
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.previewRec709View) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
                IconButton(
                    onClick = onRefreshPreview,
                    enabled = info != null && !state.isRenderingPreview && !state.isExporting,
                    modifier = Modifier.testTag("refresh_preview_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = stringResource(R.string.action_refresh_preview),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black)
                .then(
                    if (tapFocusActive && bmp != null) {
                        Modifier.pointerInput(bmp.width, bmp.height, state.depthMapData) {
                            detectTapGestures { tapOffset ->
                                val boxW = size.width.toFloat().coerceAtLeast(1f)
                                val boxH = size.height.toFloat().coerceAtLeast(1f)
                                val imgAspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
                                val boxAspect = boxW / boxH
                                val drawW: Float
                                val drawH: Float
                                if (imgAspect > boxAspect) {
                                    drawW = boxW
                                    drawH = boxW / imgAspect
                                } else {
                                    drawH = boxH
                                    drawW = boxH * imgAspect
                                }
                                val left = (boxW - drawW) * 0.5f
                                val top = (boxH - drawH) * 0.5f
                                val nx = ((tapOffset.x - left) / drawW).coerceIn(0f, 1f)
                                val ny = ((tapOffset.y - top) / drawH).coerceIn(0f, 1f)
                                onTapToFocus?.invoke(nx, ny)
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = stringResource(R.string.cd_preview_image),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
                val reticleUv = state.bokehFocusTapUv
                if (tapFocusActive && reticleUv != null) {
                    val reticleColor = MaterialTheme.colorScheme.primary
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val imgAspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
                        val boxAspect = size.width / size.height.coerceAtLeast(1f)
                        val drawW: Float
                        val drawH: Float
                        if (imgAspect > boxAspect) {
                            drawW = size.width
                            drawH = size.width / imgAspect
                        } else {
                            drawH = size.height
                            drawW = size.height * imgAspect
                        }
                        val left = (size.width - drawW) * 0.5f
                        val top = (size.height - drawH) * 0.5f
                        val cx = left + reticleUv.first * drawW
                        val cy = top + reticleUv.second * drawH
                        val r = 20.dp.toPx()
                        drawCircle(
                            color = Color.Black.copy(alpha = 0.55f),
                            radius = r + 1.5.dp.toPx(),
                            center = Offset(cx, cy),
                            style = Stroke(width = 3.5.dp.toPx()),
                        )
                        drawCircle(
                            color = reticleColor,
                            radius = r,
                            center = Offset(cx, cy),
                            style = Stroke(width = 2.dp.toPx()),
                        )
                        drawCircle(
                            color = reticleColor,
                            radius = 3.dp.toPx(),
                            center = Offset(cx, cy),
                        )
                    }
                }
            } else if (state.isInspectingClip) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 2.5.dp,
                    )
                    Text(
                        text = if (state.isDngActive) {
                            "Decoding .dng RAW image..."
                        } else {
                            "Reading .mcraw headers & gyro..."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if ((state.previewError ?: state.selectedClip?.probeError) != null) {
                Text(
                    text = state.previewError ?: state.selectedClip?.probeError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                Text(
                    text = "Preview unavailable",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (state.isRenderingPreview) {
                Surface(
                    shape = RoundedCornerShape(100.dp),
                    color = Color.Black.copy(alpha = 0.72f),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "Rendering GPU...",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                        )
                    }
                }
            }
        }

        if (info != null && info.frameCount > 1) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "FRAME ${state.previewFrameIndex + 1} / ${info.frameCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val nrBadge = if (state.denoiseEnabled && state.temporalDenoiseEnabled) {
                        "TNR ${state.activeTemporalFrameWindow}f"
                    } else {
                        "Spatial"
                    }
                    Text(
                        text = "${state.targetGamut.shortLabel} · ${state.logCurve.shortLabel} · $nrBadge",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                Slider(
                    value = state.previewFrameIndex.toFloat(),
                    onValueChange = { onFrameIndexChange(it.roundToInt()) },
                    onValueChangeFinished = onScrubFinished,
                    valueRange = 0f..(info.frameCount - 1).toFloat(),
                    enabled = !state.isExporting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("preview_frame_slider"),
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                )
            }
        }
    }
}

@Composable
fun GyroSectionCard(
    state: MainUiState,
    onStabilizationToggle: (Boolean) -> Unit,
    onSmoothness: (Float) -> Unit,
    onMaxZoomChange: (Float) -> Unit,
    onLowPassChange: (Float) -> Unit,
    onHorizonLockToggle: (Boolean) -> Unit,
    onHorizonLockAmountChange: (Float) -> Unit,
    onSyncOffsetChange: (Float) -> Unit,
    onImuOrientationChange: (String) -> Unit,
    onPickGcsv: () -> Unit,
    onClearGcsv: () -> Unit,
    onSelectLensFromFolder: (FolderAssetItem) -> Unit,
    onClearLensJson: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val gcsv = state.externalGcsv
    val profile = state.deviceProfile
    val orientationPresets = listOf("XYZ", "xYz", "YXZ", "YxZ", "XZY", "ZXY", "zyx", "xyz")
    val engineBadge = if (state.isGyroflowCoreActive) "GYROFLOW CORE" else "ENGINE MISSING"

    StudioCard(
        title = stringResource(R.string.section_gyro),
        icon = Icons.Outlined.Tune,
        trailing = {
            StatusPill(
                label = when {
                    !state.isGyroflowCoreActive -> engineBadge
                    !state.stabilizationEnabled -> "OFF"
                    state.isMissingEmbeddedGyro && gcsv == null -> "GYRO NEEDED"
                    else -> engineBadge
                },
                dotColor = when {
                    !state.isGyroflowCoreActive -> MaterialTheme.colorScheme.error
                    !state.stabilizationEnabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    state.isMissingEmbeddedGyro && gcsv == null -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.secondary
                },
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            )
        },
    ) {
        if (!state.isGyroflowCoreActive) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
            ) {
                Text(
                    text = state.nativeLoadError ?: stringResource(R.string.desc_gyroflow_core_missing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }

        ToggleSliderControl(
            title = stringResource(R.string.label_gyro_stabilization),
            subtitle = stringResource(R.string.desc_gyro_stabilization),
            checked = state.stabilizationEnabled && state.isGyroflowCoreActive,
            onCheckedChange = { enabled ->
                if (state.isGyroflowCoreActive || !enabled) {
                    onStabilizationToggle(enabled)
                }
            },
            sliderValue = state.smoothness,
            onSliderChange = onSmoothness,
            sliderLabel = "SMOOTHNESS",
            switchTestTag = "stabilization_switch",
            sliderTestTag = "smoothness_slider",
        )

        // Gyroflow Core Controls (Max Zoom, Low-Pass, Horizon Lock, Sync Offset, IMU Axes)
        AnimatedVisibility(
            visible = state.stabilizationEnabled && state.isGyroflowCoreActive,
            enter = fadeIn() + expandVertically(spring(stiffness = Spring.StiffnessMediumLow)),
            exit = fadeOut() + shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Max Zoom Limit (100%..160%)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.label_gyro_max_zoom),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "${state.maxZoomPercent.roundToInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                    Slider(
                        value = state.maxZoomPercent,
                        onValueChange = { onMaxZoomChange(it.roundToInt().toFloat()) },
                        valueRange = 100f..160f,
                        enabled = !state.isExporting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("gyro_max_zoom_slider"),
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.secondary,
                            activeTrackColor = MaterialTheme.colorScheme.secondary,
                            inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ),
                    )
                }

                // Low-Pass Filter (0 = off, else 5..120 Hz)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.label_gyro_lowpass),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = if (state.lowPassHz < 1f) "OFF" else "${state.lowPassHz.roundToInt()} Hz",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (state.lowPassHz < 1f) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                    Slider(
                        value = state.lowPassHz,
                        onValueChange = { raw ->
                            val snapped = if (raw < 4f) 0f else raw.roundToInt().toFloat()
                            onLowPassChange(snapped)
                        },
                        valueRange = 0f..120f,
                        enabled = !state.isExporting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("gyro_lowpass_slider"),
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.primary,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ),
                    )
                }

                // Horizon Lock toggle + amount slider
                ToggleSliderControl(
                    title = stringResource(R.string.label_gyro_horizon_lock),
                    subtitle = stringResource(R.string.desc_gyro_horizon_lock),
                    checked = state.horizonLockEnabled,
                    onCheckedChange = onHorizonLockToggle,
                    sliderValue = state.horizonLockAmount,
                    onSliderChange = onHorizonLockAmountChange,
                    sliderLabel = "LOCK AMOUNT",
                    switchTestTag = "gyro_horizon_lock_switch",
                    sliderTestTag = "gyro_horizon_lock_slider",
                )

                // Manual Gyro Sync Offset (-250ms .. +250ms)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.label_gyro_sync_offset),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = String.format(Locale.US, "%+.0f ms", state.syncOffsetMs),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (kotlin.math.abs(state.syncOffsetMs) < 0.5f) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                            if (kotlin.math.abs(state.syncOffsetMs) >= 0.5f) {
                                TextButton(
                                    onClick = { onSyncOffsetChange(0f) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("gyro_sync_reset_button"),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text("Reset", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                    Slider(
                        value = state.syncOffsetMs,
                        onValueChange = { onSyncOffsetChange(it.roundToInt().toFloat()) },
                        valueRange = -250f..250f,
                        enabled = !state.isExporting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("gyro_sync_offset_slider"),
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.primary,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ),
                    )
                }

                // IMU Axis Orientation override chips
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.label_gyro_imu_orientation),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.desc_gyro_imu_orientation),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        orientationPresets.forEach { orient ->
                            FilterChip(
                                selected = state.imuOrientation == orient,
                                onClick = { onImuOrientationChange(orient) },
                                enabled = !state.isExporting,
                                label = {
                                    Text(
                                        text = orient,
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                ),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("imu_orient_chip_$orient"),
                            )
                        }
                    }
                }
            }
        }

        // External .gcsv + Folder-based Lens Profile (.json) when embedded v6 gyro is missing
        AnimatedVisibility(
            visible = state.stabilizationEnabled && !state.hasEmbeddedV6Gyro,
            enter = fadeIn() + expandVertically(spring(stiffness = Spring.StiffnessMediumLow)),
            exit = fadeOut() + shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Text(
                    text = if (state.isMissingEmbeddedGyro) {
                        stringResource(R.string.desc_external_gyro_missing)
                    } else {
                        stringResource(R.string.desc_external_gyro_ready)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Sub-option 1: .gcsv File
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(
                        1.dp,
                        if (gcsv != null) {
                            MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                        },
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.label_gyro_gcsv),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = gcsv?.let { "${it.displayName} (${it.sampleCount} samples)" }
                                    ?: "Required for clips without v6 gyro",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (gcsv != null) {
                                    MaterialTheme.colorScheme.secondary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (state.isLoadingGcsv) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        } else if (gcsv != null) {
                            IconButton(
                                onClick = onClearGcsv,
                                modifier = Modifier.testTag("clear_gcsv_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = stringResource(R.string.action_remove),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else {
                            OutlinedButton(
                                onClick = onPickGcsv,
                                enabled = !state.isExporting,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("select_gcsv_button"),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Add .gcsv", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }

                // Sub-option 2: Lens Profile (.json) — folder-only selection
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(
                        1.dp,
                        if (profile != null) {
                            MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.label_lens_profile_json),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = profile?.let {
                                        String.format(
                                            Locale.US,
                                            "%s (%.1f° · %.1fms)",
                                            it.deviceName,
                                            it.horizontalFovDeg,
                                            it.frameReadoutTimeMs,
                                        )
                                    } ?: "Default (68.0° · 12.0ms)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (profile != null) {
                                        MaterialTheme.colorScheme.secondary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (state.isLoadingDeviceProfile) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                            } else if (profile != null) {
                                IconButton(
                                    onClick = onClearLensJson,
                                    modifier = Modifier.testTag("clear_device_json_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Close,
                                        contentDescription = stringResource(R.string.cd_clear_device_json),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }

                        if (state.lensFolderItems.isNotEmpty()) {
                            Text(
                                text = "From ${state.lensFolderName ?: "Lens folder"} (${state.lensFolderItems.size})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FolderProfileChipRow(
                                items = state.lensFolderItems,
                                selectedUri = state.activeLensJsonUri,
                                noneLabel = "Default",
                                onSelectNone = onClearLensJson,
                                onSelectItem = onSelectLensFromFolder,
                                testTagPrefix = "lens_folder_chip",
                                accentSecondary = true,
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(R.string.hint_lens_set_folder),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = onOpenSettings,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("gyro_open_settings_button"),
                                ) {
                                    Text(
                                        text = stringResource(R.string.action_open_settings),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AdvancedDenoiseCard(
    state: MainUiState,
    onMasterToggle: (Boolean) -> Unit,
    onLumaToggle: (Boolean) -> Unit,
    onLumaStrength: (Float) -> Unit,
    onChromaToggle: (Boolean) -> Unit,
    onChromaStrength: (Float) -> Unit,
    onTemporalToggle: (Boolean) -> Unit,
    onTemporalStrength: (Float) -> Unit,
    onTemporalSharpness: (Float) -> Unit,
    onMotionCompensationToggle: (Boolean) -> Unit,
    onSliderCommit: () -> Unit,
) {
    StudioCard(
        title = stringResource(R.string.section_denoise),
        icon = Icons.Outlined.AutoAwesome,
        trailing = {
            Switch(
                checked = state.denoiseEnabled,
                onCheckedChange = onMasterToggle,
                modifier = Modifier.testTag("denoise_master_switch"),
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                ),
            )
        },
    ) {
        Text(
            text = stringResource(R.string.desc_master_denoise),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        AnimatedVisibility(
            visible = state.denoiseEnabled,
            enter = fadeIn() + expandVertically(spring(stiffness = Spring.StiffnessMediumLow)),
            exit = fadeOut() + shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Independent Luminance NR
                ToggleSliderControl(
                    title = stringResource(R.string.label_luma_nr),
                    subtitle = stringResource(R.string.desc_luma_nr),
                    checked = state.lumaDenoiseEnabled,
                    onCheckedChange = onLumaToggle,
                    sliderValue = state.lumaDenoiseStrength,
                    onSliderChange = onLumaStrength,
                    onValueChangeFinished = onSliderCommit,
                    sliderLabel = "LUMINANCE STRENGTH",
                    switchTestTag = "luma_nr_switch",
                    sliderTestTag = "luma_nr_slider",
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Independent Chroma NR
                ToggleSliderControl(
                    title = stringResource(R.string.label_chroma_nr),
                    subtitle = stringResource(R.string.desc_chroma_nr),
                    checked = state.chromaDenoiseEnabled,
                    onCheckedChange = onChromaToggle,
                    sliderValue = state.chromaDenoiseStrength,
                    onSliderChange = onChromaStrength,
                    onValueChangeFinished = onSliderCommit,
                    sliderLabel = "CHROMA STRENGTH",
                    switchTestTag = "chroma_nr_switch",
                    sliderTestTag = "chroma_nr_slider",
                )

                if (!state.isDngActive) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    // Multi-Frame Temporal NR + Sharpness trade-off (fewer frames = sharper, more noise)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ToggleSliderControl(
                            title = stringResource(R.string.label_temporal_nr),
                            subtitle = stringResource(R.string.desc_temporal_nr),
                            checked = state.temporalDenoiseEnabled,
                            onCheckedChange = onTemporalToggle,
                            sliderValue = state.temporalDenoiseStrength,
                            onSliderChange = onTemporalStrength,
                            onValueChangeFinished = onSliderCommit,
                            sliderLabel = "TEMPORAL BLEND",
                            switchTestTag = "temporal_nr_switch",
                            sliderTestTag = "temporal_nr_slider",
                        )

                        AnimatedVisibility(
                            visible = state.temporalDenoiseEnabled,
                            enter = fadeIn() + expandVertically(spring(stiffness = Spring.StiffnessMediumLow)),
                            exit = fadeOut() + shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)),
                        ) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f)),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stringResource(R.string.label_temporal_sharpness),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    val frames = state.activeTemporalFrameWindow
                                    val tag = when (frames) {
                                        8 -> "8 frames · Max Clean"
                                        6 -> "6 frames · Clean"
                                        4 -> "4 frames · Balanced"
                                        else -> "2 frames · Sharpest"
                                    }
                                    Text(
                                        text = tag,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.desc_temporal_sharpness),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "SHARPNESS",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "${(state.temporalSharpness * 100f).roundToInt()}%",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                }
                                Slider(
                                    value = state.temporalSharpness,
                                    onValueChange = onTemporalSharpness,
                                    onValueChangeFinished = onSliderCommit,
                                    valueRange = 0f..1f,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("temporal_sharpness_slider"),
                                    colors = SliderDefaults.colors(
                                        thumbColor = MaterialTheme.colorScheme.secondary,
                                        activeTrackColor = MaterialTheme.colorScheme.secondary,
                                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    ),
                                )
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    modifier = Modifier.padding(vertical = 4.dp),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.label_motion_compensation),
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = stringResource(R.string.desc_motion_compensation),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = state.motionCompensationEnabled,
                                        onCheckedChange = onMotionCompensationToggle,
                                        modifier = Modifier.testTag("motion_compensation_switch"),
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                                            checkedTrackColor = MaterialTheme.colorScheme.secondary,
                                            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
                }
            }
        }
    }
}

@Composable
fun ExportBitrateCard(
    state: MainUiState,
    onBitrateChange: (Int?) -> Unit,
) {
    val presets = listOf(25, 50, 80, 120, 160, 200)
    val isAuto = state.exportBitrateMbps == null
    val effectiveMbps = state.effectiveBitrateMbps

    StudioCard(
        title = stringResource(R.string.section_export_settings),
        icon = Icons.Outlined.Movie,
        trailing = {
            StatusPill(
                label = if (isAuto) "AUTO · $effectiveMbps Mbps" else "$effectiveMbps Mbps",
                dotColor = MaterialTheme.colorScheme.secondary,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.label_export_bitrate),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (isAuto) {
                        "Recommended: $effectiveMbps Mbps"
                    } else {
                        "Manual: $effectiveMbps Mbps"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = stringResource(R.string.desc_export_bitrate),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = isAuto,
                    onClick = { onBitrateChange(null) },
                    enabled = !state.isExporting,
                    label = {
                        Text(
                            text = "${stringResource(R.string.label_bitrate_auto)} (${state.recommendedBitrateMbps})",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("bitrate_chip_auto"),
                )
                presets.forEach { preset ->
                    FilterChip(
                        selected = state.exportBitrateMbps == preset,
                        onClick = { onBitrateChange(preset) },
                        enabled = !state.isExporting,
                        label = {
                            Text(
                                text = "$preset Mbps",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("bitrate_chip_$preset"),
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "FINE BITRATE",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "$effectiveMbps Mbps (15–250)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
            Slider(
                value = effectiveMbps.toFloat(),
                onValueChange = { onBitrateChange(it.roundToInt().coerceIn(15, 250)) },
                valueRange = 15f..250f,
                enabled = !state.isExporting,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("export_bitrate_slider"),
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            )
        }
    }
}

@Composable
private fun SettingsFolderCard(
    title: String,
    description: String,
    valueText: String,
    isConfigured: Boolean,
    accentSecondary: Boolean,
    chooseLabel: String,
    changeLabel: String,
    enabled: Boolean,
    usePrimaryButton: Boolean = false,
    onChoose: () -> Unit,
    onClear: () -> Unit,
    chooseTestTag: String,
    clearTestTag: String,
) {
    val activeAccent = if (accentSecondary) {
        MaterialTheme.colorScheme.secondary
    } else {
        MaterialTheme.colorScheme.primary
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(
            1.dp,
            if (isConfigured) activeAccent.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.titleSmall,
                color = if (isConfigured) activeAccent else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (usePrimaryButton) {
                    Button(
                        onClick = onChoose,
                        enabled = enabled,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag(chooseTestTag),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isConfigured) changeLabel else chooseLabel,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onChoose,
                        enabled = enabled,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag(chooseTestTag),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isConfigured) changeLabel else chooseLabel,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (isConfigured) {
                    OutlinedButton(
                        onClick = onClear,
                        enabled = enabled,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag(clearTestTag),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.action_remove),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsBottomSheet(
    state: MainUiState,
    onDismiss: () -> Unit,
    onPickLibraryFolder: () -> Unit,
    onClearLibraryFolder: () -> Unit,
    onPickExportFolder: () -> Unit,
    onClearExportFolder: () -> Unit,
    onPickDcpFolder: () -> Unit,
    onClearDcpFolder: () -> Unit,
    onPickLensFolder: () -> Unit,
    onClearLensFolder: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.testTag("settings_bottom_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = stringResource(R.string.title_settings),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("close_settings_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.cd_dismiss_error),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (state.errorMessage != null) {
                Text(
                    text = state.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // 1. Clip Library Folder (.mcraw)
            SettingsFolderCard(
                title = stringResource(R.string.label_library_folder),
                description = stringResource(R.string.desc_library_folder),
                valueText = state.libraryFolderName?.let {
                    "$it (${state.libraryClips.size} RAW/DNG files)"
                } ?: stringResource(R.string.hint_library_folder_none),
                isConfigured = state.libraryFolderUri != null,
                accentSecondary = true,
                chooseLabel = stringResource(R.string.action_import_folder),
                changeLabel = stringResource(R.string.action_change_folder),
                enabled = !state.isExporting,
                usePrimaryButton = true,
                onChoose = onPickLibraryFolder,
                onClear = onClearLibraryFolder,
                chooseTestTag = "settings_pick_folder_button",
                clearTestTag = "settings_clear_folder_button",
            )

            // 2. Export Output Folder (.mp4 destination)
            SettingsFolderCard(
                title = stringResource(R.string.label_export_folder),
                description = stringResource(R.string.desc_export_folder),
                valueText = state.exportFolderName ?: stringResource(R.string.hint_export_folder_none),
                isConfigured = state.exportFolderUri != null,
                accentSecondary = false,
                chooseLabel = stringResource(R.string.action_select_export_folder),
                changeLabel = stringResource(R.string.action_change_folder),
                enabled = !state.isExporting,
                onChoose = onPickExportFolder,
                onClear = onClearExportFolder,
                chooseTestTag = "settings_pick_export_folder_button",
                clearTestTag = "settings_clear_export_folder_button",
            )

            // 3. DCP Profiles Folder (.dcp files selectable in Editor)
            SettingsFolderCard(
                title = stringResource(R.string.label_dcp_folder),
                description = stringResource(R.string.desc_dcp_folder),
                valueText = state.dcpFolderName?.let {
                    "$it (${state.dcpFolderItems.size} .dcp files)"
                } ?: stringResource(R.string.hint_dcp_folder_none),
                isConfigured = state.dcpFolderUri != null,
                accentSecondary = false,
                chooseLabel = stringResource(R.string.action_select_dcp_folder),
                changeLabel = stringResource(R.string.action_change_folder),
                enabled = !state.isExporting,
                onChoose = onPickDcpFolder,
                onClear = onClearDcpFolder,
                chooseTestTag = "settings_pick_dcp_folder_button",
                clearTestTag = "settings_clear_dcp_folder_button",
            )

            // 4. Lens Profiles Folder (.json files selectable in Editor)
            SettingsFolderCard(
                title = stringResource(R.string.label_lens_folder),
                description = stringResource(R.string.desc_lens_folder),
                valueText = state.lensFolderName?.let {
                    "$it (${state.lensFolderItems.size} .json files)"
                } ?: stringResource(R.string.hint_lens_folder_none),
                isConfigured = state.lensFolderUri != null,
                accentSecondary = true,
                chooseLabel = stringResource(R.string.action_select_lens_folder),
                changeLabel = stringResource(R.string.action_change_folder),
                enabled = !state.isExporting,
                onChoose = onPickLensFolder,
                onClear = onClearLensFolder,
                chooseTestTag = "settings_pick_lens_folder_button",
                clearTestTag = "settings_clear_lens_folder_button",
            )
        }
    }
}
