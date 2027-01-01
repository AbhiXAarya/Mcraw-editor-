package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.pipeline.DepthAnythingModelStore
import com.example.pipeline.DepthModelStatus
import com.example.pipeline.RawNindAccelMode
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Optical Linear-RAW Bokeh card powered by the single flagship
 * **Depth Anything V3 Mono Large (`DA3MONO-LARGE`, q4f16, ~336 MB, Apache-2.0)** model.
 * Depth runs at `728×728` HD with baked-in sky separation, two-stage edge refinement,
 * and a 96-sample golden-angle optical bokeh pass in linear HDR RAW light.
 */
@Composable
fun BokehCard(
    state: MainUiState,
    onDownloadModel: () -> Unit,
    onCancelDownload: () -> Unit,
    onImportModel: () -> Unit,
    onDeleteModel: () -> Unit,
    onSelectAccelMode: (RawNindAccelMode) -> Unit,
    onDismissError: () -> Unit,
    onEstimateDepth: () -> Unit,
    onCancelEstimate: () -> Unit,
    onToggleBokeh: (Boolean) -> Unit,
    onApertureChange: (Float) -> Unit,
    onFocusDepthChange: (Float) -> Unit,
    onHighlightBoostChange: (Float) -> Unit,
    onToggleShowDepth: (Boolean) -> Unit,
    onCommit: () -> Unit,
) {
    val status = state.depthModelStatus
    val isInstalled = status is DepthModelStatus.Installed
    val hasDepth = state.depthMapData != null

    val badgeLabel = when {
        state.depthIsRunning -> "ANALYZING"
        state.depthDownloading -> "DOWNLOADING"
        hasDepth && state.bokehEnabled -> formatFStop(state.bokehAperture).uppercase(Locale.US)
        hasDepth -> "READY (OFF)"
        state.depthError != null -> "ERROR"
        isInstalled -> "DA3 READY"
        else -> "NOT INSTALLED"
    }
    val badgeColor = when {
        state.depthIsRunning || state.depthDownloading -> MaterialTheme.colorScheme.primary
        hasDepth && state.bokehEnabled -> MaterialTheme.colorScheme.secondary
        state.depthError != null -> MaterialTheme.colorScheme.error
        isInstalled -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    StudioCard(
        title = stringResource(R.string.section_bokeh),
        icon = Icons.Outlined.BlurOn,
        trailing = {
            StatusPill(
                label = badgeLabel,
                dotColor = badgeColor,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            )
        },
    ) {
        Text(
            text = stringResource(R.string.desc_bokeh_intro),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text(
            text = DepthAnythingModelStore.MODEL_LICENSE_NOTE,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
        )

        // Inline error box directly inside card
        AnimatedVisibility(
            visible = state.depthError != null,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            state.depthError?.let { msg ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("bokeh_error_banner"),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.testTag("bokeh_dismiss_error_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.cd_dismiss_error),
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }

        if (state.depthDownloading) {
            val dl = state.depthDownloadProgress
            val animProgress by animateFloatAsState(
                targetValue = dl?.fraction ?: 0f,
                animationSpec = spring(stiffness = 220f),
                label = "depth_dl_progress",
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = dl?.sourceLabel ?: "Downloading DA3 Mono Large...",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Text(
                            text = "${(animProgress * 100f).toInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { animProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .testTag("bokeh_download_progress"),
                        strokeCap = StrokeCap.Round,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val mbDone = (dl?.downloadedBytes ?: 0L) / (1024f * 1024f)
                        val mbTotal = (dl?.totalBytes ?: 0L) / (1024f * 1024f)
                        Text(
                            text = String.format(Locale.US, "%.1f / %.1f MB", mbDone, mbTotal),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = onCancelDownload,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("bokeh_cancel_download_button"),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.action_cancel),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
        } else if (!isInstalled) {
            Button(
                onClick = onDownloadModel,
                enabled = !state.isExporting,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("bokeh_download_button"),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.CloudDownload,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Download DA3 Mono Large (${DepthAnythingModelStore.MODEL_SIZE_LABEL})",
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = onImportModel,
                enabled = !state.isExporting,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("bokeh_import_button"),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.FolderOpen,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.action_import_depth_model),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            val installed = status
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Memory,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp),
                        )
                        Column {
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "%s · %.1f MB",
                                    DepthAnythingModelStore.MODEL_FILE_NAME,
                                    installed.sizeMb,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = installed.sourceLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    IconButton(
                        onClick = onDeleteModel,
                        enabled = !state.depthIsRunning && !state.isExporting,
                        modifier = Modifier.testTag("bokeh_delete_model_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = stringResource(R.string.cd_delete_depth_model),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            // Acceleration mode selector
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.label_rawnind_accel),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RawNindAccelMode.entries.forEach { mode ->
                        val selected = state.depthAccelMode == mode
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectAccelMode(mode) },
                            enabled = !state.depthIsRunning && !state.isExporting,
                            label = {
                                Text(
                                    text = mode.shortLabel,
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
                                .testTag("bokeh_accel_${mode.name.lowercase()}_chip"),
                        )
                    }
                }
            }

            // Live depth analysis progress
            AnimatedVisibility(
                visible = state.depthIsRunning,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = state.depthProgressText.ifBlank { "Analyzing scene depth..." },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .testTag("bokeh_run_progress"),
                        strokeCap = StrokeCap.Round,
                    )
                }
            }

            // Live Bokeh controls once depth map is computed
            AnimatedVisibility(
                visible = hasDepth && !state.depthIsRunning,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                val depthData = state.depthMapData
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(
                                    text = stringResource(R.string.label_enable_bokeh),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = if (depthData != null) {
                                        val resSuffix = if (depthData.resolutionLabel.isNotBlank()) {
                                            " · ${depthData.resolutionLabel}"
                                        } else {
                                            ""
                                        }
                                        String.format(
                                            Locale.US,
                                            "%s · %.1fs%s · Linear HDR",
                                            depthData.providerLabel,
                                            depthData.elapsedSec,
                                            resSuffix,
                                        )
                                    } else {
                                        "Linear HDR optical blur"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Switch(
                                checked = state.bokehEnabled,
                                onCheckedChange = onToggleBokeh,
                                enabled = !state.isExporting,
                                modifier = Modifier.testTag("bokeh_enabled_switch"),
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                                    checkedTrackColor = MaterialTheme.colorScheme.secondary,
                                ),
                            )
                        }
                    }

                    if (state.bokehEnabled) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CenterFocusStrong,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = stringResource(R.string.hint_tap_to_focus),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        BokehSliderRow(
                            label = stringResource(R.string.label_bokeh_aperture),
                            valueLabel = formatFStop(state.bokehAperture),
                            value = state.bokehAperture,
                            onValueChange = onApertureChange,
                            onValueChangeFinished = onCommit,
                            testTag = "bokeh_aperture_slider",
                        )

                        BokehSliderRow(
                            label = stringResource(R.string.label_bokeh_focus),
                            valueLabel = "${(state.bokehFocusDepth * 100f).roundToInt()}%",
                            value = state.bokehFocusDepth,
                            onValueChange = onFocusDepthChange,
                            onValueChangeFinished = onCommit,
                            testTag = "bokeh_focus_slider",
                        )

                        BokehSliderRow(
                            label = stringResource(R.string.label_bokeh_highlights),
                            valueLabel = "${(state.bokehHighlightBoost * 100f).roundToInt()}%",
                            value = state.bokehHighlightBoost,
                            onValueChange = onHighlightBoostChange,
                            onValueChangeFinished = onCommit,
                            testTag = "bokeh_highlights_slider",
                        )

                        FilterChip(
                            selected = state.bokehShowDepth,
                            onClick = { onToggleShowDepth(!state.bokehShowDepth) },
                            enabled = !state.isExporting,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Layers,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = stringResource(R.string.label_bokeh_show_depth),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("bokeh_show_depth_chip"),
                        )
                    }
                }
            }

            if (state.depthIsRunning) {
                OutlinedButton(
                    onClick = onCancelEstimate,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("bokeh_cancel_run_button"),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.action_cancel),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            } else {
                Button(
                    onClick = onEstimateDepth,
                    enabled = !state.isExporting && state.selectedClip?.dngImage != null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("bokeh_estimate_button"),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.BlurOn,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (hasDepth) {
                            stringResource(R.string.action_recompute_depth)
                        } else {
                            stringResource(R.string.action_compute_depth_bokeh)
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun BokehSliderRow(
    label: String,
    valueLabel: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    testTag: String,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label.uppercase(Locale.US),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = 0f..1f,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag),
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
        )
    }
}

private fun formatFStop(apertureNorm: Float): String {
    val fStop = 8.0 * (1.0 / 8.0).pow(apertureNorm.coerceIn(0f, 1f).toDouble())
    return String.format(Locale.US, "f/%.1f", fStop.coerceIn(1.0, 8.0))
}
