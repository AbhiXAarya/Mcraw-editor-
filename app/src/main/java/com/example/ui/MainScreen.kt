package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ColorLens
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Gradient
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.MovieCreation
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.encoder.ExportProgress
import com.example.encoder.ExportSummary
import com.example.pipeline.FolderAssetItem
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
    val pickFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.onLibraryFolderSelected(treeUri)
        }
    }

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

    val pickDcpFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.onDcpFolderSelected(treeUri)
        }
    }

    val pickLensFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.onLensFolderSelected(treeUri)
        }
    }

    val pickMultipleDcpLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.onImportMultipleDcp(uris)
        }
    }

    val pickMultipleLensLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.onImportMultipleLens(uris)
        }
    }

    BackHandler(enabled = state.currentScreen == AppScreen.EDITOR && !state.isSettingsOpen) {
        viewModel.backToLibrary()
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = {
            if (state.currentScreen == AppScreen.EDITOR) {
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
            }
        },
    ) { innerPadding ->
        Crossfade(
            targetState = state.currentScreen,
            label = "screen_transition",
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) { screen ->
            when (screen) {
                AppScreen.LIBRARY -> {
                    HomeLibraryScreen(
                        state = state,
                        onOpenSettings = viewModel::openSettings,
                        onImportFolder = { pickFolderLauncher.launch(null) },
                        onRefreshLibrary = viewModel::refreshLibrary,
                        onPickSingleClip = { pickMcrawLauncher.launch(arrayOf("*/*")) },
                        onClipClick = { clip ->
                            viewModel.onClipSelected(clip.uri, clip.displayName)
                        },
                    )
                }

                AppScreen.EDITOR -> {
                    EditorScreen(
                        state = state,
                        onBack = viewModel::backToLibrary,
                        onOpenSettings = viewModel::openSettings,
                        onDismissError = viewModel::dismissError,
                        onFrameIndexChange = viewModel::setPreviewFrameIndex,
                        onScrubFinished = viewModel::refreshPreview,
                        onToggleViewMode = viewModel::togglePreviewViewMode,
                        onRefreshPreview = viewModel::refreshPreview,
                        onStabilizationToggle = viewModel::setStabilizationEnabled,
                        onSmoothness = viewModel::setSmoothness,
                        onPickGcsv = { pickGcsvLauncher.launch(arrayOf("*/*")) },
                        onClearGcsv = viewModel::clearGcsv,
                        onPickLensJson = { pickDeviceJsonLauncher.launch(arrayOf("*/*")) },
                        onSelectLensFromFolder = viewModel::selectLensFromLibrary,
                        onClearLensJson = viewModel::clearDeviceProfile,
                        onDenoiseMasterToggle = viewModel::setDenoiseEnabled,
                        onLumaToggle = viewModel::setLumaDenoiseEnabled,
                        onLumaStrength = viewModel::setLumaDenoiseStrength,
                        onChromaToggle = viewModel::setChromaDenoiseEnabled,
                        onChromaStrength = viewModel::setChromaDenoiseStrength,
                        onTemporalToggle = viewModel::setTemporalDenoiseEnabled,
                        onTemporalStrength = viewModel::setTemporalDenoiseStrength,
                        onTemporalSharpness = viewModel::setTemporalSharpness,
                        onMotionCompensationToggle = viewModel::setMotionCompensationEnabled,
                        onSelectGamut = viewModel::selectGamut,
                        onSelectCurve = viewModel::selectLogCurve,
                        onHighlightToggle = viewModel::setHighlightRecoveryEnabled,
                        onHighlightStrength = viewModel::setHighlightRecoveryStrength,
                        onPickDcp = { pickDcpLauncher.launch(arrayOf("*/*")) },
                        onSelectDcpFromFolder = viewModel::selectDcpFromLibrary,
                        onClearDcp = viewModel::clearDcp,
                        onUseDefaultDcp = viewModel::applyDefaultDcp,
                        onPickCubeLut = { pickCubeLutLauncher.launch(arrayOf("*/*")) },
                        onClearCubeLut = viewModel::clearCubeLut,
                        onLutIntensityChange = viewModel::setLutIntensity,
                        onBitrateChange = viewModel::setExportBitrateMbps,
                    )
                }
            }
        }
    }

    if (state.isSettingsOpen) {
        SettingsBottomSheet(
            state = state,
            onDismiss = viewModel::closeSettings,
            onPickLibraryFolder = { pickFolderLauncher.launch(null) },
            onClearLibraryFolder = viewModel::clearLibraryFolder,
            onPickDefaultDcp = { pickDefaultDcpLauncher.launch(arrayOf("*/*")) },
            onClearDefaultDcp = viewModel::clearDefaultDcp,
            onImportMultipleDcp = { pickMultipleDcpLauncher.launch(arrayOf("*/*")) },
            onRemoveImportedDcp = viewModel::removeImportedDcp,
            onPickDcpFolder = { pickDcpFolderLauncher.launch(null) },
            onClearDcpFolder = viewModel::clearDcpFolder,
            onPickDeviceJson = { pickDeviceJsonLauncher.launch(arrayOf("*/*")) },
            onClearDeviceJson = viewModel::clearDeviceProfile,
            onImportMultipleLens = { pickMultipleLensLauncher.launch(arrayOf("*/*")) },
            onRemoveImportedLens = viewModel::removeImportedLens,
            onPickLensFolder = { pickLensFolderLauncher.launch(null) },
            onClearLensFolder = viewModel::clearLensFolder,
        )
    }
}

@Composable
private fun EditorScreen(
    state: MainUiState,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismissError: () -> Unit,
    onFrameIndexChange: (Int) -> Unit,
    onScrubFinished: () -> Unit,
    onToggleViewMode: () -> Unit,
    onRefreshPreview: () -> Unit,
    onStabilizationToggle: (Boolean) -> Unit,
    onSmoothness: (Float) -> Unit,
    onPickGcsv: () -> Unit,
    onClearGcsv: () -> Unit,
    onPickLensJson: () -> Unit,
    onSelectLensFromFolder: (FolderAssetItem) -> Unit,
    onClearLensJson: () -> Unit,
    onDenoiseMasterToggle: (Boolean) -> Unit,
    onLumaToggle: (Boolean) -> Unit,
    onLumaStrength: (Float) -> Unit,
    onChromaToggle: (Boolean) -> Unit,
    onChromaStrength: (Float) -> Unit,
    onTemporalToggle: (Boolean) -> Unit,
    onTemporalStrength: (Float) -> Unit,
    onTemporalSharpness: (Float) -> Unit,
    onMotionCompensationToggle: (Boolean) -> Unit,
    onSelectGamut: (TargetGamut) -> Unit,
    onSelectCurve: (LogCurve) -> Unit,
    onHighlightToggle: (Boolean) -> Unit,
    onHighlightStrength: (Float) -> Unit,
    onPickDcp: () -> Unit,
    onSelectDcpFromFolder: (FolderAssetItem) -> Unit,
    onClearDcp: () -> Unit,
    onUseDefaultDcp: () -> Unit,
    onPickCubeLut: () -> Unit,
    onClearCubeLut: () -> Unit,
    onLutIntensityChange: (Float) -> Unit,
    onBitrateChange: (Int?) -> Unit,
) {
    val clip = state.selectedClip
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 600.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Compact Editor Top Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("back_to_library_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back_to_library),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = clip?.displayName ?: "Clip Editor",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    clip?.info?.let { info ->
                        Text(
                            text = String.format(
                                Locale.US,
                                "%dx%d · %.2f fps · %s RAW · %d frames",
                                info.width,
                                info.height,
                                info.nominalFps,
                                info.bayerPattern.name,
                                info.frameCount,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.testTag("editor_settings_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = stringResource(R.string.cd_open_settings),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            AnimatedVisibility(
                visible = state.errorMessage != null,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                state.errorMessage?.let { msg ->
                    ErrorBanner(message = msg, onDismiss = onDismissError)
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

            // 1. Live GPU Frame Preview
            FramePreviewCard(
                state = state,
                onFrameIndexChange = onFrameIndexChange,
                onScrubFinished = onScrubFinished,
                onToggleViewMode = onToggleViewMode,
                onRefreshPreview = onRefreshPreview,
            )

            // 2. Gyro Stabilization (with nested .gcsv + Lens Profile .json)
            GyroSectionCard(
                state = state,
                onStabilizationToggle = onStabilizationToggle,
                onSmoothness = onSmoothness,
                onPickGcsv = onPickGcsv,
                onClearGcsv = onClearGcsv,
                onPickLensJson = onPickLensJson,
                onSelectLensFromFolder = onSelectLensFromFolder,
                onClearLensJson = onClearLensJson,
            )

            // 3. Advanced Noise Reduction (Luma / Chroma / Temporal + Sharpness)
            AdvancedDenoiseCard(
                state = state,
                onMasterToggle = onDenoiseMasterToggle,
                onLumaToggle = onLumaToggle,
                onLumaStrength = onLumaStrength,
                onChromaToggle = onChromaToggle,
                onChromaStrength = onChromaStrength,
                onTemporalToggle = onTemporalToggle,
                onTemporalStrength = onTemporalStrength,
                onTemporalSharpness = onTemporalSharpness,
                onMotionCompensationToggle = onMotionCompensationToggle,
                onSliderCommit = onRefreshPreview,
            )

            // 4. Color Pipeline
            ColorPipelineCard(
                selectedGamut = state.targetGamut,
                selectedCurve = state.logCurve,
                onSelectGamut = onSelectGamut,
                onSelectCurve = onSelectCurve,
            )

            // 5. DCP Profile & .cube 3D LUT
            ProfilesAndLutsCard(
                state = state,
                onPickDcp = onPickDcp,
                onSelectDcpFromFolder = onSelectDcpFromFolder,
                onClearDcp = onClearDcp,
                onUseDefaultDcp = onUseDefaultDcp,
                onPickCubeLut = onPickCubeLut,
                onClearCubeLut = onClearCubeLut,
                onLutIntensityChange = onLutIntensityChange,
                onLutIntensityCommit = onRefreshPreview,
            )

            // 6. Highlight Recovery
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
                    onValueChangeFinished = onRefreshPreview,
                    sliderLabel = "RECOVERY STRENGTH",
                    switchTestTag = "highlight_recovery_switch",
                    sliderTestTag = "highlight_recovery_slider",
                )
            }

            // 7. Export Settings (Bitrate)
            ExportBitrateCard(
                state = state,
                onBitrateChange = onBitrateChange,
            )

            Spacer(modifier = Modifier.height(12.dp))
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
    onSelectDcpFromFolder: (FolderAssetItem) -> Unit,
    onClearDcp: () -> Unit,
    onUseDefaultDcp: () -> Unit,
    onPickCubeLut: () -> Unit,
    onClearCubeLut: () -> Unit,
    onLutIntensityChange: (Float) -> Unit,
    onLutIntensityCommit: () -> Unit,
) {
    StudioCard(
        title = stringResource(R.string.section_profiles_luts),
        icon = Icons.Outlined.Gradient,
    ) {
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
                if (state.allDcpOptions.isNotEmpty()) {
                    Text(
                        text = "Available DCP profiles (${state.allDcpOptions.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FolderProfileChipRow(
                        items = state.allDcpOptions,
                        selectedUri = state.activeDcpUri,
                        noneLabel = if (state.defaultDcpProfile != null) "Default" else "Embedded",
                        onSelectNone = if (state.defaultDcpProfile != null) onUseDefaultDcp else onClearDcp,
                        onSelectItem = onSelectDcpFromFolder,
                        testTagPrefix = "dcp_folder_chip",
                        accentSecondary = false,
                    )
                }
            }
        }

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
                            onValueChangeFinished = onLutIntensityCommit,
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
                        text = "${state.targetGamut.shortLabel} · ${state.logCurve.shortLabel} · 10-bit · ${state.effectiveBitrateMbps} Mbps",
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
