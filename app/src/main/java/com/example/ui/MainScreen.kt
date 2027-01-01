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
import com.example.pipeline.PhotoExportFormat
import com.example.pipeline.RawNindAccelMode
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

    val pickDngLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.onDngSelected(uri)
        }
    }

    val createMp4Launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("video/mp4"),
    ) { uri ->
        if (uri != null) {
            viewModel.startExport(uri)
        }
    }

    val createJpegLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("image/jpeg"),
    ) { uri ->
        if (uri != null) {
            viewModel.startExport(uri)
        }
    }

    val createDngLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("image/x-adobe-dng"),
    ) { uri ->
        if (uri != null) {
            viewModel.startExport(uri)
        }
    }

    val pickExportFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.onExportFolderSelected(treeUri)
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

    val pickRawNindModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importRawNindModelFromUri(uri)
        }
    }

    val pickDepthModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importDepthModelFromUri(uri)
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
                        viewModel.exportToConfiguredFolderOrFallback { filename, mimeType ->
                            when (mimeType) {
                                "image/jpeg" -> createJpegLauncher.launch(filename)
                                "image/x-adobe-dng" -> createDngLauncher.launch(filename)
                                else -> createMp4Launcher.launch(filename)
                            }
                        }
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
                        onPickSingleDng = { pickDngLauncher.launch(arrayOf("image/x-adobe-dng", "*/*")) },
                        onClipClick = { clip ->
                            if (clip.isDng) {
                                viewModel.onDngSelected(clip.uri, clip.displayName)
                            } else {
                                viewModel.onClipSelected(clip.uri, clip.displayName)
                            }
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
                        onMaxZoomChange = viewModel::setMaxZoomPercent,
                        onLowPassChange = viewModel::setLowPassHz,
                        onHorizonLockToggle = viewModel::setHorizonLockEnabled,
                        onHorizonLockAmountChange = viewModel::setHorizonLockAmount,
                        onSyncOffsetChange = viewModel::setSyncOffsetMs,
                        onImuOrientationChange = viewModel::setImuOrientation,
                        onPickGcsv = { pickGcsvLauncher.launch(arrayOf("*/*")) },
                        onClearGcsv = viewModel::clearGcsv,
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
                        onSelectDcpFromFolder = viewModel::selectDcpFromLibrary,
                        onClearDcp = viewModel::clearDcp,
                        onPickCubeLut = { pickCubeLutLauncher.launch(arrayOf("*/*")) },
                        onClearCubeLut = viewModel::clearCubeLut,
                        onLutIntensityChange = viewModel::setLutIntensity,
                        onBitrateChange = viewModel::setExportBitrateMbps,
                        onPhotoExposureChange = viewModel::setPhotoExposureEv,
                        onWbTempChange = viewModel::setWbTempOffset,
                        onWbTintChange = viewModel::setWbTintOffset,
                        onPhotoContrastChange = viewModel::setPhotoContrast,
                        onPhotoHighlightsChange = viewModel::setPhotoHighlights,
                        onPhotoShadowsChange = viewModel::setPhotoShadows,
                        onPhotoSaturationChange = viewModel::setPhotoSaturation,
                        onResetPhotoDevelop = viewModel::resetPhotoDevelop,
                        onSelectPhotoExportFormat = viewModel::selectPhotoExportFormat,
                        onJpegQualityChange = viewModel::setJpegQuality,
                        onDownloadRawNind = viewModel::downloadRawNindModel,
                        onCancelRawNindDownload = viewModel::cancelRawNindDownload,
                        onImportRawNindModel = { pickRawNindModelLauncher.launch(arrayOf("*/*")) },
                        onDeleteRawNindModel = viewModel::deleteRawNindModel,
                        onSelectRawNindAccelMode = viewModel::setRawNindAccelMode,
                        onDismissRawNindError = viewModel::dismissRawNindError,
                        onRunRawNind = viewModel::runRawNindDenoise,
                        onCancelRawNind = viewModel::cancelRawNindDenoise,
                        onToggleUseAiDenoised = viewModel::toggleUseAiDenoisedResult,
                        onDownloadDepthModel = viewModel::downloadDepthModel,
                        onCancelDepthDownload = viewModel::cancelDepthDownload,
                        onImportDepthModel = { pickDepthModelLauncher.launch(arrayOf("*/*")) },
                        onDeleteDepthModel = viewModel::deleteDepthModel,
                        onSelectDepthAccelMode = viewModel::setDepthAccelMode,
                        onDismissDepthError = viewModel::dismissDepthError,
                        onEstimateDepth = viewModel::estimateDepthForBokeh,
                        onCancelDepthEstimate = viewModel::cancelDepthEstimation,
                        onToggleBokeh = viewModel::setBokehEnabled,
                        onBokehApertureChange = viewModel::setBokehAperture,
                        onBokehFocusDepthChange = viewModel::setBokehFocusDepth,
                        onBokehHighlightBoostChange = viewModel::setBokehHighlightBoost,
                        onToggleBokehShowDepth = viewModel::setBokehShowDepth,
                        onTapToFocus = viewModel::onPreviewTapToFocus,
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
            onPickExportFolder = { pickExportFolderLauncher.launch(null) },
            onClearExportFolder = viewModel::clearExportFolder,
            onPickDcpFolder = { pickDcpFolderLauncher.launch(null) },
            onClearDcpFolder = viewModel::clearDcpFolder,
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
    onSelectDcpFromFolder: (FolderAssetItem) -> Unit,
    onClearDcp: () -> Unit,
    onPickCubeLut: () -> Unit,
    onClearCubeLut: () -> Unit,
    onLutIntensityChange: (Float) -> Unit,
    onBitrateChange: (Int?) -> Unit,
    onPhotoExposureChange: (Float) -> Unit,
    onWbTempChange: (Float) -> Unit,
    onWbTintChange: (Float) -> Unit,
    onPhotoContrastChange: (Float) -> Unit,
    onPhotoHighlightsChange: (Float) -> Unit,
    onPhotoShadowsChange: (Float) -> Unit,
    onPhotoSaturationChange: (Float) -> Unit,
    onResetPhotoDevelop: () -> Unit,
    onSelectPhotoExportFormat: (PhotoExportFormat) -> Unit,
    onJpegQualityChange: (Int) -> Unit,
    onDownloadRawNind: () -> Unit,
    onCancelRawNindDownload: () -> Unit,
    onImportRawNindModel: () -> Unit,
    onDeleteRawNindModel: () -> Unit,
    onSelectRawNindAccelMode: (RawNindAccelMode) -> Unit,
    onDismissRawNindError: () -> Unit,
    onRunRawNind: () -> Unit,
    onCancelRawNind: () -> Unit,
    onToggleUseAiDenoised: (Boolean) -> Unit,
    onDownloadDepthModel: () -> Unit,
    onCancelDepthDownload: () -> Unit,
    onImportDepthModel: () -> Unit,
    onDeleteDepthModel: () -> Unit,
    onSelectDepthAccelMode: (RawNindAccelMode) -> Unit,
    onDismissDepthError: () -> Unit,
    onEstimateDepth: () -> Unit,
    onCancelDepthEstimate: () -> Unit,
    onToggleBokeh: (Boolean) -> Unit,
    onBokehApertureChange: (Float) -> Unit,
    onBokehFocusDepthChange: (Float) -> Unit,
    onBokehHighlightBoostChange: (Float) -> Unit,
    onToggleBokehShowDepth: (Boolean) -> Unit,
    onTapToFocus: (Float, Float) -> Unit,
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
                        val subtitleText = if (clip.isDng) {
                            val meta = clip.dngImage?.metadata
                            buildString {
                                append("${info.width}×${info.height} · ")
                                append(if (meta?.isLinearRgb == true) "Linear DNG" else "${info.bayerPattern.name} DNG")
                                if (meta != null && meta.iso > 0) append(" · ISO ${meta.iso}")
                            }
                        } else {
                            String.format(
                                Locale.US,
                                "%dx%d · %.2f fps · %s RAW · %d frames",
                                info.width,
                                info.height,
                                info.nominalFps,
                                info.bayerPattern.name,
                                info.frameCount,
                            )
                        }
                        Text(
                            text = subtitleText,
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

            AnimatedVisibility(
                visible = state.lastPhotoSummary != null && !state.isExporting,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                state.lastPhotoSummary?.let { summary ->
                    PhotoExportSummaryCard(summary = summary)
                }
            }

            // 1. Live GPU Frame Preview
            FramePreviewCard(
                state = state,
                onFrameIndexChange = onFrameIndexChange,
                onScrubFinished = onScrubFinished,
                onToggleViewMode = onToggleViewMode,
                onRefreshPreview = onRefreshPreview,
                onTapToFocus = onTapToFocus,
            )

            // 2. RAW Photo Develop (DNG) OR Gyroflow Stabilization (.mcraw)
            if (state.isDngActive) {
                PhotoDevelopCard(
                    state = state,
                    onExposureChange = onPhotoExposureChange,
                    onTempChange = onWbTempChange,
                    onTintChange = onWbTintChange,
                    onContrastChange = onPhotoContrastChange,
                    onHighlightsChange = onPhotoHighlightsChange,
                    onShadowsChange = onPhotoShadowsChange,
                    onSaturationChange = onPhotoSaturationChange,
                    onReset = onResetPhotoDevelop,
                    onCommit = onRefreshPreview,
                )
            } else {
                GyroSectionCard(
                    state = state,
                    onStabilizationToggle = onStabilizationToggle,
                    onSmoothness = onSmoothness,
                    onMaxZoomChange = onMaxZoomChange,
                    onLowPassChange = onLowPassChange,
                    onHorizonLockToggle = onHorizonLockToggle,
                    onHorizonLockAmountChange = onHorizonLockAmountChange,
                    onSyncOffsetChange = onSyncOffsetChange,
                    onImuOrientationChange = onImuOrientationChange,
                    onPickGcsv = onPickGcsv,
                    onClearGcsv = onClearGcsv,
                    onSelectLensFromFolder = onSelectLensFromFolder,
                    onClearLensJson = onClearLensJson,
                    onOpenSettings = onOpenSettings,
                )
            }

            // 2b. Darktable RawNIND AI RAW Denoise & Depth Anything V2 Optical Bokeh (for .dng photos)
            if (state.isDngActive) {
                RawNindDenoiseCard(
                    state = state,
                    onDownloadModel = onDownloadRawNind,
                    onCancelDownload = onCancelRawNindDownload,
                    onImportModel = onImportRawNindModel,
                    onDeleteModel = onDeleteRawNindModel,
                    onSelectAccelMode = onSelectRawNindAccelMode,
                    onDismissError = onDismissRawNindError,
                    onRunDenoise = onRunRawNind,
                    onCancelDenoise = onCancelRawNind,
                    onToggleUseResult = onToggleUseAiDenoised,
                )
                BokehCard(
                    state = state,
                    onDownloadModel = onDownloadDepthModel,
                    onCancelDownload = onCancelDepthDownload,
                    onImportModel = onImportDepthModel,
                    onDeleteModel = onDeleteDepthModel,
                    onSelectAccelMode = onSelectDepthAccelMode,
                    onDismissError = onDismissDepthError,
                    onEstimateDepth = onEstimateDepth,
                    onCancelEstimate = onCancelDepthEstimate,
                    onToggleBokeh = onToggleBokeh,
                    onApertureChange = onBokehApertureChange,
                    onFocusDepthChange = onBokehFocusDepthChange,
                    onHighlightBoostChange = onBokehHighlightBoostChange,
                    onToggleShowDepth = onToggleBokehShowDepth,
                    onCommit = onRefreshPreview,
                )
            }

            // 3. Advanced Noise Reduction (Luma / Chroma; plus Temporal + Sharpness for video)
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

            // 5. DCP Profile Folder & .cube 3D LUT
            ProfilesAndLutsCard(
                state = state,
                onSelectDcpFromFolder = onSelectDcpFromFolder,
                onClearDcp = onClearDcp,
                onOpenSettings = onOpenSettings,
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
                ToggleControl(
                    title = stringResource(R.string.label_highlight_recovery),
                    subtitle = stringResource(R.string.desc_highlight_recovery),
                    checked = state.highlightRecoveryEnabled,
                    onCheckedChange = onHighlightToggle,
                    switchTestTag = "highlight_recovery_switch",
                )
            }

            // 7. Export Settings (JPEG / HDR10 / DNG for photos; HEVC Bitrate for video)
            if (state.isDngActive) {
                PhotoExportFormatCard(
                    state = state,
                    onSelectFormat = onSelectPhotoExportFormat,
                    onQualityChange = onJpegQualityChange,
                )
            } else {
                ExportBitrateCard(
                    state = state,
                    onBitrateChange = onBitrateChange,
                )
            }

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
    onSelectDcpFromFolder: (FolderAssetItem) -> Unit,
    onClearDcp: () -> Unit,
    onOpenSettings: () -> Unit,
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
                                text = detail,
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
                    }
                }
                if (state.dcpFolderItems.isNotEmpty()) {
                    Text(
                        text = "From ${state.dcpFolderName ?: "DCP folder"} (${state.dcpFolderItems.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FolderProfileChipRow(
                        items = state.dcpFolderItems,
                        selectedUri = state.activeDcpUri,
                        noneLabel = "Embedded",
                        onSelectNone = onClearDcp,
                        onSelectItem = onSelectDcpFromFolder,
                        testTagPrefix = "dcp_folder_chip",
                        accentSecondary = false,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.hint_dcp_set_folder),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = onOpenSettings,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("dcp_open_settings_button"),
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
                    if (state.isDngActive) {
                        Text(
                            text = "${state.targetGamut.shortLabel} · ${state.photoExportFormat.label}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (state.photoExportFormat == PhotoExportFormat.DNG) {
                                "16-bit Linear"
                            } else {
                                "Q${state.jpegQuality}%"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    } else {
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
                            state.canExport && state.isDngActive ->
                                "Export ${state.photoExportFormat.shortLabel} (${state.targetGamut.shortLabel})"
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
