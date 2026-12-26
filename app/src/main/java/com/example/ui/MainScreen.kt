package com.example.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ColorLens
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Gradient
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MovieCreation
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.R
import com.example.encoder.ExportProgress
import com.example.encoder.ExportSummary
import com.example.pipeline.LogCurve
import com.example.pipeline.TargetGamut
import java.util.Locale

@Composable
fun MainScreen(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // Zero-permission Storage Access Framework pickers
    val pickMcrawLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.onClipSelected(uri)
        }
    }

    val createMp4Launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("video/mp4"),
    ) { uri ->
        if (uri != null) {
            viewModel.startExport(uri)
        }
    }

    val pickDcpLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.onDcpSelected(uri)
        }
    }

    val pickDefaultDcpLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.onDefaultDcpSelected(uri)
        }
    }

    val pickCubeLutLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.onCubeLutSelected(uri)
        }
    }

    val pickGcsvLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.onGcsvSelected(uri)
        }
    }

    val pickDeviceJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.onDeviceProfileSelected(uri)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = {
            ExportActionBar(
                state = state,
                onExportClick = {
                    createMp4Launcher.launch(viewModel.suggestedOutputFilename())
                },
                onPickMcrawClick = {
                    pickMcrawLauncher.launch(arrayOf("*/*"))
                },
                onPickGcsvClick = {
                    pickGcsvLauncher.launch(arrayOf("*/*"))
                },
                onCancelClick = viewModel::cancelExport,
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                HeroHeaderCard(
                    state = state,
                    onOpenSettings = viewModel::openSettings,
                )

                ClipSourceCard(
                    state = state,
                    onPickClick = {
                        pickMcrawLauncher.launch(arrayOf("*/*"))
                    },
                )

                // Shown whenever embedded MotionCam v6 gyro is absent (before picking a clip or when v6 gyro is missing).
                // Automatically hidden when a clip with embedded v6 gyro is loaded so the v6 workflow stays untouched.
                AnimatedVisibility(
                    visible = !state.hasEmbeddedV6Gyro,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    ExternalGyroFallbackCard(
                        state = state,
                        onPickGcsv = { pickGcsvLauncher.launch(arrayOf("*/*")) },
                        onPickDeviceJson = { pickDeviceJsonLauncher.launch(arrayOf("*/*")) },
                        onClearDeviceJson = viewModel::clearDeviceProfile,
                    )
                }

                AnimatedVisibility(
                    visible = state.errorMessage != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    state.errorMessage?.let { msg ->
                        ErrorBanner(message = msg, onDismiss = viewModel::dismissError)
                    }
                }

                AnimatedVisibility(
                    visible = state.isExporting && state.exportProgress != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    state.exportProgress?.let { progress ->
                        ExportProgressCard(progress = progress)
                    }
                }

                AnimatedVisibility(
                    visible = state.lastSummary != null && !state.isExporting,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    state.lastSummary?.let { summary ->
                        ExportSummaryCard(summary = summary)
                    }
                }

                ColorPipelineCard(
                    selectedGamut = state.targetGamut,
                    selectedCurve = state.logCurve,
                    onSelectGamut = viewModel::selectGamut,
                    onSelectCurve = viewModel::selectLogCurve,
                )

                ProfilesAndLutsCard(
                    state = state,
                    onPickDcp = { pickDcpLauncher.launch(arrayOf("*/*")) },
                    onClearDcp = viewModel::clearDcp,
                    onUseDefaultDcp = viewModel::applyDefaultDcp,
                    onPickCubeLut = { pickCubeLutLauncher.launch(arrayOf("*/*")) },
                    onClearCubeLut = viewModel::clearCubeLut,
                    onLutIntensityChange = viewModel::setLutIntensity,
                )

                ProcessingCard(
                    state = state,
                    onHighlightToggle = viewModel::setHighlightRecoveryEnabled,
                    onHighlightStrength = viewModel::setHighlightRecoveryStrength,
                    onDenoiseToggle = viewModel::setDenoiseEnabled,
                    onDenoiseStrength = viewModel::setDenoiseStrength,
                    onStabilizationToggle = viewModel::setStabilizationEnabled,
                    onSmoothness = viewModel::setSmoothness,
                )

                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    if (state.isSettingsOpen) {
        SettingsBottomSheet(
            state = state,
            onDismiss = viewModel::closeSettings,
            onPickDefaultDcp = { pickDefaultDcpLauncher.launch(arrayOf("*/*")) },
            onClearDefaultDcp = viewModel::clearDefaultDcp,
            onPickDeviceJson = { pickDeviceJsonLauncher.launch(arrayOf("*/*")) },
            onClearDeviceJson = viewModel::clearDeviceProfile,
        )
    }
}

@Composable
private fun HeroHeaderCard(
    state: MainUiState,
    onOpenSettings: () -> Unit,
) {
    val previewPainter = if (LocalInspectionMode.current) {
        painterResource(R.drawable.img_cinema_hero_1798249905514)
    } else {
        null
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 7.8f)
            .clip(MaterialTheme.shapes.large),
    ) {
        AsyncImage(
            model = R.drawable.img_cinema_hero_1798249905514,
            contentDescription = stringResource(R.string.cd_hero_lens),
            placeholder = previewPainter,
            error = previewPainter,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Black.copy(alpha = 0.25f),
                            Color.Black.copy(alpha = 0.55f),
                            MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                        ),
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val is10Bit = state.encoderCapability?.supportsMain10 == true
                    StatusPill(
                        label = if (is10Bit) "HEVC MAIN10" else "HEVC READY",
                        dotColor = if (is10Bit) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        containerColor = Color.Black.copy(alpha = 0.62f),
                    )
                    StatusPill(
                        label = if (state.gyroBackendName == "gyroflow_core") {
                            "GYROFLOW"
                        } else {
                            "SO(3) GYRO"
                        },
                        dotColor = MaterialTheme.colorScheme.primary,
                        containerColor = Color.Black.copy(alpha = 0.62f),
                    )
                }

                IconButton(
                    onClick = onOpenSettings,
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = Color.Black.copy(alpha = 0.62f),
                        contentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                    modifier = Modifier.testTag("open_settings_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = stringResource(R.string.cd_open_settings),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = stringResource(R.string.hero_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ClipSourceCard(
    state: MainUiState,
    onPickClick: () -> Unit,
) {
    val clip = state.selectedClip
    StudioCard(
        title = stringResource(R.string.section_source_clip),
        icon = Icons.Outlined.Movie,
        trailing = {
            StatusPill(
                label = if (state.isDecoderLinked) "DECODER ON" else "LINK PENDING",
                dotColor = if (state.isDecoderLinked) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.primary
                },
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            )
        },
    ) {
        if (clip == null) {
            OutlinedButton(
                onClick = onPickClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .testTag("import_mcraw_button"),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)),
            ) {
                Icon(
                    imageVector = Icons.Rounded.FolderOpen,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.action_import_mcraw),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 10.dp),
                ) {
                    Text(
                        text = clip.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.isInspectingClip) {
                        Text(
                            text = "Reading .mcraw headers & gyro...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (clip.info != null) {
                        Text(
                            text = "${clip.info.bayerPattern.name} RAW · ${clip.info.frameCount} frames",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                }
                if (state.isInspectingClip) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    OutlinedButton(
                        onClick = onPickClick,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("replace_mcraw_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = stringResource(R.string.cd_replace_clip),
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Change", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            clip.info?.let { info ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SpecMetricChip(
                        label = "Res",
                        value = "${info.width}×${info.height}",
                        modifier = Modifier.weight(1f),
                    )
                    SpecMetricChip(
                        label = "FPS",
                        value = String.format(Locale.US, "%.2f", info.nominalFps),
                        modifier = Modifier.weight(0.7f),
                    )
                    SpecMetricChip(
                        label = "Gyro",
                        value = if (info.gyroSampleCount > 0) "v6: ${info.gyroSampleCount}" else "No v6",
                        modifier = Modifier.weight(0.8f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ExternalGyroFallbackCard(
    state: MainUiState,
    onPickGcsv: () -> Unit,
    onPickDeviceJson: () -> Unit,
    onClearDeviceJson: () -> Unit,
) {
    val gcsv = state.externalGcsv
    val profile = state.deviceProfile
    StudioCard(
        title = stringResource(R.string.section_external_gyro),
        icon = Icons.Outlined.Tune,
        trailing = {
            StatusPill(
                label = when {
                    gcsv != null -> "AUTO SYNC"
                    state.isMissingEmbeddedGyro -> "GYRO NEEDED"
                    else -> "OPTIONAL"
                },
                dotColor = when {
                    gcsv != null -> MaterialTheme.colorScheme.secondary
                    state.isMissingEmbeddedGyro -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            )
        },
    ) {
        Text(
            text = if (state.isMissingEmbeddedGyro) {
                stringResource(R.string.desc_external_gyro_missing)
            } else {
                stringResource(R.string.desc_external_gyro_ready)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Button 1: Select .gcsv File (Required)
        OutlinedButton(
            onClick = onPickGcsv,
            enabled = !state.isLoadingGcsv && !state.isExporting,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .testTag("select_gcsv_button"),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(
                1.dp,
                if (gcsv != null) {
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.65f)
                } else {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
                },
            ),
        ) {
            if (state.isLoadingGcsv) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.FolderOpen,
                    contentDescription = null,
                    tint = if (gcsv != null) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = gcsv?.let { "${it.displayName} (${it.sampleCount} samples)" }
                    ?: stringResource(R.string.action_select_gcsv),
                style = MaterialTheme.typography.labelLarge,
                color = if (gcsv != null) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.primary
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Button 2: Select Device .json (Optional)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onPickDeviceJson,
                enabled = !state.isLoadingDeviceProfile && !state.isExporting,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("select_device_json_button"),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                if (state.isLoadingDeviceProfile) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Outlined.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = profile?.let {
                        String.format(
                            Locale.US,
                            "%s (%.1f° · %.1fms)",
                            it.deviceName,
                            it.horizontalFovDeg,
                            it.frameReadoutTimeMs,
                        )
                    } ?: stringResource(R.string.action_select_device_json),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (profile != null) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (profile != null) {
                IconButton(
                    onClick = onClearDeviceJson,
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
    }
}

@Composable
private fun ColorPipelineCard(
    selectedGamut: TargetGamut,
    selectedCurve: LogCurve,
    onSelectGamut: (TargetGamut) -> Unit,
    onSelectCurve: (LogCurve) -> Unit,
) {
    StudioCard(
        title = stringResource(R.string.section_color_pipeline),
        icon = Icons.Outlined.ColorLens,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.label_wide_gamut),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = selectedGamut.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            SegmentedSelectorRow(
                items = TargetGamut.entries,
                selectedItem = selectedGamut,
                labelProvider = { it.shortLabel },
                testTagPrefix = "gamut_chip",
                onSelect = onSelectGamut,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.label_log_curve),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = selectedCurve.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
            SegmentedSelectorRow(
                items = LogCurve.entries,
                selectedItem = selectedCurve,
                labelProvider = { it.shortLabel },
                testTagPrefix = "curve_chip",
                onSelect = onSelectCurve,
            )
        }
    }
}

@Composable
private fun ProfilesAndLutsCard(
    state: MainUiState,
    onPickDcp: () -> Unit,
    onClearDcp: () -> Unit,
    onUseDefaultDcp: () -> Unit,
    onPickCubeLut: () -> Unit,
    onClearCubeLut: () -> Unit,
    onLutIntensityChange: (Float) -> Unit,
) {
    StudioCard(
        title = stringResource(R.string.section_profiles_luts),
        icon = Icons.Outlined.Gradient,
    ) {
        // DCP Camera Profile row
        val dcp = state.dcpProfile
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(
                1.dp,
                if (dcp != null) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant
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
                        text = stringResource(R.string.label_dcp_profile),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (dcp != null) {
                        Text(
                            text = dcp.profileName,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val detail = buildString {
                            if (dcp.hasMatrices) append("Matrices")
                            if (dcp.hasMatrices && dcp.hasHsvTable) append(" + ")
                            if (dcp.hasHsvTable) append("3D HSV Look")
                        }.ifEmpty { "Loaded" }
                        Text(
                            text = if (state.isUsingDefaultDcp) "Default · $detail" else detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.hint_dcp_default),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (state.isLoadingDcp) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else if (dcp != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = onClearDcp,
                            modifier = Modifier.testTag("clear_dcp_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.cd_clear_dcp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (state.defaultDcpProfile != null) {
                            TextButton(
                                onClick = onUseDefaultDcp,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("use_default_dcp_button"),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.action_use_default_dcp),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = onPickDcp,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("import_dcp_button"),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Tune,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_load_dcp), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        // .cube 3D LUT row
        val lut = state.cubeLut
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(
                1.dp,
                if (lut != null) {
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
                            text = stringResource(R.string.label_cube_lut),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (lut != null) {
                            Text(
                                text = lut.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${lut.size}×${lut.size}×${lut.size} 3D LUT · Post-Log",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.hint_cube_optional),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (state.isLoadingLut) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    } else if (lut != null) {
                        IconButton(
                            onClick = onClearCubeLut,
                            modifier = Modifier.testTag("clear_lut_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.cd_clear_lut),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = onPickCubeLut,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("import_cube_lut_button"),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Gradient,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_load_cube), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                AnimatedVisibility(visible = lut != null) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "LUT INTENSITY",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "${(state.lutIntensity * 100f).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        Slider(
                            value = state.lutIntensity,
                            onValueChange = onLutIntensityChange,
                            valueRange = 0f..1f,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("lut_intensity_slider"),
                            colors = SliderDefaults.colors(
                                thumbColor = MaterialTheme.colorScheme.secondary,
                                activeTrackColor = MaterialTheme.colorScheme.secondary,
                                inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProcessingCard(
    state: MainUiState,
    onHighlightToggle: (Boolean) -> Unit,
    onHighlightStrength: (Float) -> Unit,
    onDenoiseToggle: (Boolean) -> Unit,
    onDenoiseStrength: (Float) -> Unit,
    onStabilizationToggle: (Boolean) -> Unit,
    onSmoothness: (Float) -> Unit,
) {
    StudioCard(
        title = stringResource(R.string.section_processing),
        icon = Icons.Outlined.AutoAwesome,
    ) {
        ToggleSliderControl(
            title = stringResource(R.string.label_highlight_recovery),
            subtitle = stringResource(R.string.desc_highlight_recovery),
            checked = state.highlightRecoveryEnabled,
            onCheckedChange = onHighlightToggle,
            sliderValue = state.highlightRecoveryStrength,
            onSliderChange = onHighlightStrength,
            sliderLabel = "RECOVERY STRENGTH",
            switchTestTag = "highlight_recovery_switch",
            sliderTestTag = "highlight_recovery_slider",
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        ToggleSliderControl(
            title = stringResource(R.string.label_denoise),
            subtitle = stringResource(R.string.desc_denoise),
            checked = state.denoiseEnabled,
            onCheckedChange = onDenoiseToggle,
            sliderValue = state.denoiseStrength,
            onSliderChange = onDenoiseStrength,
            sliderLabel = "DENOISE STRENGTH",
            switchTestTag = "denoise_switch",
            sliderTestTag = "denoise_slider",
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        ToggleSliderControl(
            title = stringResource(R.string.label_gyro_stabilization),
            subtitle = stringResource(R.string.desc_gyro_stabilization),
            checked = state.stabilizationEnabled,
            onCheckedChange = onStabilizationToggle,
            sliderValue = state.smoothness,
            onSliderChange = onSmoothness,
            sliderLabel = "SMOOTHNESS",
            switchTestTag = "stabilization_switch",
            sliderTestTag = "smoothness_slider",
        )
    }
}

@Composable
private fun ExportProgressCard(progress: ExportProgress) {
    val animatedProgress by animateFloatAsState(
        targetValue = progress.fraction,
        animationSpec = spring(stiffness = 220f),
        label = "export_progress_anim",
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("export_progress_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = progress.phase.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "${(animatedProgress * 100f).toInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .testTag("export_progress_bar"),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                strokeCap = StrokeCap.Round,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (progress.totalFrames > 0) {
                        "Frame ${progress.currentFrame}/${progress.totalFrames}"
                    } else {
                        "Preparing..."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val speedText = if (progress.processingFps > 0.1f) {
                    String.format(Locale.US, "%.1f fps · %.1fs", progress.processingFps, progress.elapsedSeconds)
                } else {
                    String.format(Locale.US, "%.1fs", progress.elapsedSeconds)
                }
                Text(
                    text = speedText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }
    }
}

@Composable
private fun ExportSummaryCard(summary: ExportSummary) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("export_summary_card"),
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
                    text = "Exported ${summary.width}×${summary.height} · ${if (summary.is10BitMain10) "10-bit HEVC" else "HEVC"}",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "%d frames in %.1fs · Audio: %s",
                        summary.frameCount,
                        summary.elapsedSec,
                        if (summary.hasAudioTrack) "Synced AAC" else "None",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ErrorBanner(
    message: String,
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("error_banner"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("dismiss_error_button"),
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

@Composable
private fun ExportActionBar(
    state: MainUiState,
    onExportClick: () -> Unit,
    onPickMcrawClick: () -> Unit,
    onPickGcsvClick: () -> Unit,
    onCancelClick: () -> Unit,
) {
    val needsGcsv = state.isMissingEmbeddedGyro && state.stabilizationEnabled && state.externalGcsv == null
    val needsClip = state.selectedClip == null && !state.isInspectingClip
    val buttonEnabled = state.canExport || needsClip || needsGcsv

    val gyroStatus = when {
        !state.stabilizationEnabled -> "Gyro Off"
        state.hasEmbeddedV6Gyro -> "Embedded v6"
        state.externalGcsv != null -> ".gcsv Auto"
        else -> "No Gyro"
    }

    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        tonalElevation = 6.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${state.targetGamut.shortLabel} · ${state.logCurve.shortLabel} · 10-bit HEVC",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = gyroStatus,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.hasEmbeddedV6Gyro || state.externalGcsv != null) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }

                if (state.isExporting) {
                    Button(
                        onClick = onCancelClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .testTag("cancel_export_button"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Stop,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.action_cancel_export),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                } else {
                    Button(
                        onClick = {
                            when {
                                state.canExport -> onExportClick()
                                needsGcsv -> onPickGcsvClick()
                                needsClip -> onPickMcrawClick()
                            }
                        },
                        enabled = buttonEnabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .testTag("export_hevc_button"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (state.canExport) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.primaryContainer
                            },
                            contentColor = if (state.canExport) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    ) {
                        Icon(
                            imageVector = if (state.canExport) {
                                Icons.Rounded.Bolt
                            } else {
                                Icons.Rounded.MovieCreation
                            },
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        val label = when {
                            state.canExport ->
                                "Export ${state.targetGamut.shortLabel} · ${state.logCurve.shortLabel} 10-bit"
                            needsGcsv ->
                                stringResource(R.string.action_export_needs_gcsv)
                            needsClip ->
                                stringResource(R.string.action_import_to_export)
                            else ->
                                stringResource(R.string.action_export_disabled)
                        }
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsBottomSheet(
    state: MainUiState,
    onDismiss: () -> Unit,
    onPickDefaultDcp: () -> Unit,
    onClearDefaultDcp: () -> Unit,
    onPickDeviceJson: () -> Unit,
    onClearDeviceJson: () -> Unit,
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
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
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

            // Default DCP Profile Section
            val defaultDcp = state.defaultDcpProfile
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(
                    1.dp,
                    if (defaultDcp != null) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
                ),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.label_default_dcp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.desc_default_dcp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (defaultDcp != null) {
                        val detail = buildString {
                            if (defaultDcp.hasMatrices) append("Matrices")
                            if (defaultDcp.hasMatrices && defaultDcp.hasHsvTable) append(" + ")
                            if (defaultDcp.hasHsvTable) append("3D HSV Look")
                        }.ifEmpty { "Loaded" }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = defaultDcp.profileName,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    } else {
                        Text(
                            text = stringResource(R.string.hint_default_dcp_none),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = onPickDefaultDcp,
                            enabled = !state.isLoadingDefaultDcp && !state.isExporting,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("settings_pick_default_dcp_button"),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            if (state.isLoadingDefaultDcp) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(
                                    if (defaultDcp != null) {
                                        R.string.action_change_default_dcp
                                    } else {
                                        R.string.action_select_default_dcp
                                    },
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (defaultDcp != null) {
                            OutlinedButton(
                                onClick = onClearDefaultDcp,
                                enabled = !state.isLoadingDefaultDcp && !state.isExporting,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("settings_clear_default_dcp_button"),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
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

            // Saved Device Profile (.json) convenience row
            val deviceProfile = state.deviceProfile
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.label_default_device_json),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = deviceProfile?.let {
                            String.format(
                                Locale.US,
                                "%s (%.1f° · %.1fms)",
                                it.deviceName,
                                it.horizontalFovDeg,
                                it.frameReadoutTimeMs,
                            )
                        } ?: "Smartphone default (68.0° · 12.0ms)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = onPickDeviceJson,
                            enabled = !state.isLoadingDeviceProfile && !state.isExporting,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("settings_pick_device_json_button"),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                text = if (deviceProfile != null) "Change .json" else "Select .json",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        if (deviceProfile != null) {
                            OutlinedButton(
                                onClick = onClearDeviceJson,
                                enabled = !state.isLoadingDeviceProfile && !state.isExporting,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("settings_clear_device_json_button"),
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
    }
}
