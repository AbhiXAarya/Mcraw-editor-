package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.pipeline.PhotoExportFormat
import com.example.pipeline.PhotoExportSummary
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun PhotoDevelopCard(
    state: MainUiState,
    onExposureChange: (Float) -> Unit,
    onTempChange: (Float) -> Unit,
    onTintChange: (Float) -> Unit,
    onContrastChange: (Float) -> Unit,
    onHighlightsChange: (Float) -> Unit,
    onShadowsChange: (Float) -> Unit,
    onSaturationChange: (Float) -> Unit,
    onReset: () -> Unit,
    onCommit: () -> Unit,
) {
    val hasEdits = state.photoExposureEv != 0f ||
        state.wbTempOffset != 0f ||
        state.wbTintOffset != 0f ||
        state.photoContrast != 0f ||
        state.photoHighlights != 0f ||
        state.photoShadows != 0f ||
        state.photoSaturation != 0f

    StudioCard(
        title = stringResource(R.string.section_photo_develop),
        icon = Icons.Outlined.Tune,
        trailing = {
            TextButton(
                onClick = onReset,
                enabled = hasEdits && !state.isExporting,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("photo_develop_reset_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = " " + stringResource(R.string.action_reset_develop),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        },
    ) {
        DevelopSliderRow(
            label = stringResource(R.string.label_exposure_ev),
            valueText = String.format(Locale.US, "%+.2f EV", state.photoExposureEv),
            value = state.photoExposureEv,
            valueRange = -3.0f..3.0f,
            accentSecondary = false,
            enabled = !state.isExporting,
            testTag = "photo_exposure_slider",
            onValueChange = onExposureChange,
            onValueChangeFinished = onCommit,
        )
        DevelopSliderRow(
            label = stringResource(R.string.label_wb_temp),
            valueText = String.format(Locale.US, "%+d", (state.wbTempOffset * 100f).roundToInt()),
            value = state.wbTempOffset,
            valueRange = -1.0f..1.0f,
            accentSecondary = false,
            enabled = !state.isExporting,
            testTag = "photo_temp_slider",
            onValueChange = onTempChange,
            onValueChangeFinished = onCommit,
        )
        DevelopSliderRow(
            label = stringResource(R.string.label_wb_tint),
            valueText = String.format(Locale.US, "%+d", (state.wbTintOffset * 100f).roundToInt()),
            value = state.wbTintOffset,
            valueRange = -1.0f..1.0f,
            accentSecondary = true,
            enabled = !state.isExporting,
            testTag = "photo_tint_slider",
            onValueChange = onTintChange,
            onValueChangeFinished = onCommit,
        )
        DevelopSliderRow(
            label = stringResource(R.string.label_contrast),
            valueText = String.format(Locale.US, "%+d", (state.photoContrast * 100f).roundToInt()),
            value = state.photoContrast,
            valueRange = -1.0f..1.0f,
            accentSecondary = false,
            enabled = !state.isExporting,
            testTag = "photo_contrast_slider",
            onValueChange = onContrastChange,
            onValueChangeFinished = onCommit,
        )
        DevelopSliderRow(
            label = stringResource(R.string.label_highlights),
            valueText = String.format(Locale.US, "%+d", (state.photoHighlights * 100f).roundToInt()),
            value = state.photoHighlights,
            valueRange = -1.0f..1.0f,
            accentSecondary = true,
            enabled = !state.isExporting,
            testTag = "photo_highlights_slider",
            onValueChange = onHighlightsChange,
            onValueChangeFinished = onCommit,
        )
        DevelopSliderRow(
            label = stringResource(R.string.label_shadows),
            valueText = String.format(Locale.US, "%+d", (state.photoShadows * 100f).roundToInt()),
            value = state.photoShadows,
            valueRange = -1.0f..1.0f,
            accentSecondary = true,
            enabled = !state.isExporting,
            testTag = "photo_shadows_slider",
            onValueChange = onShadowsChange,
            onValueChangeFinished = onCommit,
        )
        DevelopSliderRow(
            label = stringResource(R.string.label_saturation),
            valueText = String.format(Locale.US, "%+d", (state.photoSaturation * 100f).roundToInt()),
            value = state.photoSaturation,
            valueRange = -1.0f..1.0f,
            accentSecondary = false,
            enabled = !state.isExporting,
            testTag = "photo_saturation_slider",
            onValueChange = onSaturationChange,
            onValueChangeFinished = onCommit,
        )
    }
}

@Composable
private fun DevelopSliderRow(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    accentSecondary: Boolean,
    enabled: Boolean,
    testTag: String,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    val activeColor = if (accentSecondary) {
        MaterialTheme.colorScheme.secondary
    } else {
        MaterialTheme.colorScheme.primary
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = activeColor,
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
            enabled = enabled,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag),
            colors = SliderDefaults.colors(
                thumbColor = activeColor,
                activeTrackColor = activeColor,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
        )
    }
}

@Composable
fun PhotoExportFormatCard(
    state: MainUiState,
    onSelectFormat: (PhotoExportFormat) -> Unit,
    onQualityChange: (Int) -> Unit,
) {
    StudioCard(
        title = stringResource(R.string.section_photo_export),
        icon = Icons.Outlined.PhotoCamera,
        trailing = {
            StatusPill(
                label = state.photoExportFormat.shortLabel,
                dotColor = if (state.photoExportFormat == PhotoExportFormat.HDR10) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.primary
                },
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            )
        },
    ) {
        SegmentedSelectorRow(
            items = PhotoExportFormat.entries,
            selectedItem = state.photoExportFormat,
            labelProvider = { it.shortLabel },
            testTagPrefix = "photo_format_chip",
            onSelect = onSelectFormat,
        )

        val description = when (state.photoExportFormat) {
            PhotoExportFormat.JPEG -> stringResource(R.string.desc_photo_export_jpeg)
            PhotoExportFormat.HDR10 -> stringResource(R.string.desc_photo_export_hdr10)
            PhotoExportFormat.DNG -> stringResource(R.string.desc_photo_export_dng)
        }
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state.photoExportFormat != PhotoExportFormat.DNG) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.label_jpeg_quality),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "${state.jpegQuality}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = state.jpegQuality.toFloat(),
                    onValueChange = { onQualityChange(it.roundToInt().coerceIn(70, 100)) },
                    valueRange = 70f..100f,
                    enabled = !state.isExporting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("photo_quality_slider"),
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
fun PhotoExportSummaryCard(summary: PhotoExportSummary) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("photo_export_summary_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f)),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Verified,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(24.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Exported ${summary.format.shortLabel} · ${summary.width}×${summary.height}",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "%s · %.1fs",
                        summary.detail,
                        summary.elapsedSec,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
