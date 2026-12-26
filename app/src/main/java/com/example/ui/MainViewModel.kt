package com.example.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.encoder.EncoderCapability
import com.example.encoder.ExportPhase
import com.example.encoder.ExportProgress
import com.example.encoder.ExportRequest
import com.example.encoder.ExportSummary
import com.example.encoder.HevcVideoEncoder
import com.example.nativebridge.GyroflowNativeEngine
import com.example.nativebridge.McrawContainerInfo
import com.example.nativebridge.McrawException
import com.example.nativebridge.McrawNativeReader
import com.example.nativebridge.NativeEngineLoader
import com.example.pipeline.CubeLut3D
import com.example.pipeline.CubeLutParser
import com.example.pipeline.DcpProfile
import com.example.pipeline.DcpProfileParser
import com.example.pipeline.DeviceProfile
import com.example.pipeline.DeviceProfileStore
import com.example.pipeline.FolderAssetItem
import com.example.pipeline.GcsvGyroData
import com.example.pipeline.GcsvParser
import com.example.pipeline.LibraryClipItem
import com.example.pipeline.LogCurve
import com.example.pipeline.McrawLibraryStore
import com.example.pipeline.McrawPreviewRenderer
import com.example.pipeline.ProfileLibraryStore
import com.example.pipeline.RenderSettings
import com.example.pipeline.TargetGamut
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

enum class AppScreen {
    LIBRARY,
    EDITOR,
}

data class SelectedClip(
    val uri: Uri,
    val displayName: String,
    val info: McrawContainerInfo?,
    val probeError: String? = null,
)

data class MainUiState(
    val currentScreen: AppScreen = AppScreen.LIBRARY,
    // Clip library folder
    val libraryFolderUri: Uri? = null,
    val libraryFolderName: String? = null,
    val libraryClips: List<LibraryClipItem> = emptyList(),
    val isScanningLibrary: Boolean = false,
    // Export output folder
    val exportFolderUri: Uri? = null,
    val exportFolderName: String? = null,
    // Active clip & preview
    val selectedClip: SelectedClip? = null,
    val isInspectingClip: Boolean = false,
    val previewBitmap: Bitmap? = null,
    val previewFrameIndex: Int = 0,
    val previewRec709View: Boolean = true,
    val isRenderingPreview: Boolean = false,
    val previewError: String? = null,
    // Color & look pipeline
    val targetGamut: TargetGamut = TargetGamut.ARRI_WIDE_GAMUT_3,
    val logCurve: LogCurve = LogCurve.ARRI_LOG_C3,
    val highlightRecoveryEnabled: Boolean = true,
    val highlightRecoveryStrength: Float = 0.85f,
    // Advanced Noise Reduction Engine
    val denoiseEnabled: Boolean = true,
    val lumaDenoiseEnabled: Boolean = true,
    val lumaDenoiseStrength: Float = 0.40f,
    val chromaDenoiseEnabled: Boolean = true,
    val chromaDenoiseStrength: Float = 0.65f,
    val temporalDenoiseEnabled: Boolean = false,
    val temporalDenoiseStrength: Float = 0.55f,
    val temporalSharpness: Float = 0.35f,
    val motionCompensationEnabled: Boolean = true,
    // Gyroflow stabilization controls
    val stabilizationEnabled: Boolean = true,
    val smoothness: Float = 0.55f,
    val maxZoomPercent: Float = 125f,
    val lowPassHz: Float = 0f,
    val horizonLockEnabled: Boolean = false,
    val horizonLockAmount: Float = 1.0f,
    val syncOffsetMs: Float = 0f,
    val imuOrientation: String = "XYZ",
    val externalGcsv: GcsvGyroData? = null,
    val isLoadingGcsv: Boolean = false,
    val deviceProfile: DeviceProfile? = null,
    val isLoadingDeviceProfile: Boolean = false,
    val activeLensJsonUri: Uri? = null,
    // Lens profile (.json) folder library
    val lensFolderUri: Uri? = null,
    val lensFolderName: String? = null,
    val lensFolderItems: List<FolderAssetItem> = emptyList(),
    val isScanningLensFolder: Boolean = false,
    // DCP folder library & active selection
    val dcpProfile: DcpProfile? = null,
    val activeDcpUri: Uri? = null,
    val isLoadingDcp: Boolean = false,
    val dcpFolderUri: Uri? = null,
    val dcpFolderName: String? = null,
    val dcpFolderItems: List<FolderAssetItem> = emptyList(),
    val isScanningDcpFolder: Boolean = false,
    // UI modals & 3D LUT
    val isSettingsOpen: Boolean = false,
    val cubeLut: CubeLut3D? = null,
    val isLoadingLut: Boolean = false,
    val lutIntensity: Float = 1.0f,
    // Export & capabilities
    /** Null = Auto bitrate recommended for clip resolution & FPS; otherwise manual Mbps (15..250). */
    val exportBitrateMbps: Int? = null,
    val isExporting: Boolean = false,
    val exportProgress: ExportProgress? = null,
    val lastSummary: ExportSummary? = null,
    val errorMessage: String? = null,
    val encoderCapability: EncoderCapability? = null,
    val isDecoderLinked: Boolean = false,
    val gyroBackendName: String = "unavailable",
    val nativeLoadError: String? = null,
) {
    val hasEmbeddedV6Gyro: Boolean
        get() = selectedClip?.info != null && selectedClip.info.gyroSampleCount > 0

    val isMissingEmbeddedGyro: Boolean
        get() = selectedClip?.info != null && selectedClip.info.gyroSampleCount <= 0

    val hasRequiredGyroForExport: Boolean
        get() = !stabilizationEnabled || !isMissingEmbeddedGyro || externalGcsv != null

    val canExport: Boolean
        get() = selectedClip != null &&
            selectedClip.info != null &&
            hasRequiredGyroForExport &&
            !isExporting &&
            !isInspectingClip &&
            !isLoadingGcsv

    val activeTemporalFrameWindow: Int
        get() = RenderSettings.temporalPrevFramesForSharpness(temporalSharpness) + 1

    val isGyroflowCoreActive: Boolean
        get() = gyroBackendName == "gyroflow_core"

    val recommendedBitrateMbps: Int
        get() {
            val info = selectedClip?.info ?: return 80
            return (HevcVideoEncoder.recommendBitrateBps(info.width, info.height, info.nominalFps) / 1_000_000)
                .coerceIn(15, 250)
        }

    val effectiveBitrateMbps: Int
        get() = exportBitrateMbps ?: recommendedBitrateMbps
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    // Dedicated single-threaded dispatchers so EGLContexts stay pinned to one OS thread each.
    private val glExportExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RawCineGlExport").apply { isDaemon = true }
    }
    private val glExportDispatcher = glExportExecutor.asCoroutineDispatcher()

    private val glPreviewExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RawCineGlPreview").apply { isDaemon = true }
    }
    private val glPreviewDispatcher = glPreviewExecutor.asCoroutineDispatcher()

    private var activeExportJob: Job? = null
    private var activePreviewJob: Job? = null

    init {
        probeSystemCapabilities()
        val savedProfile = DeviceProfileStore.loadLastProfile(application)
        if (savedProfile != null) {
            _uiState.update { it.copy(deviceProfile = savedProfile) }
        }
        val savedExportUri = ProfileLibraryStore.loadExportFolderUri(application)
        val savedExportName = ProfileLibraryStore.loadExportFolderName(application)
        if (savedExportUri != null) {
            _uiState.update {
                it.copy(
                    exportFolderUri = savedExportUri,
                    exportFolderName = savedExportName,
                )
            }
        }
        val savedFolderUri = McrawLibraryStore.loadFolderUri(application)
        val savedFolderName = McrawLibraryStore.loadFolderName(application)
        if (savedFolderUri != null) {
            _uiState.update {
                it.copy(
                    libraryFolderUri = savedFolderUri,
                    libraryFolderName = savedFolderName,
                )
            }
            refreshLibrary()
        }
        val savedDcpFolderUri = ProfileLibraryStore.loadDcpFolderUri(application)
        val savedDcpFolderName = ProfileLibraryStore.loadDcpFolderName(application)
        if (savedDcpFolderUri != null) {
            _uiState.update {
                it.copy(
                    dcpFolderUri = savedDcpFolderUri,
                    dcpFolderName = savedDcpFolderName,
                )
            }
            refreshDcpFolder()
        }
        val savedLensFolderUri = ProfileLibraryStore.loadLensFolderUri(application)
        val savedLensFolderName = ProfileLibraryStore.loadLensFolderName(application)
        if (savedLensFolderUri != null) {
            _uiState.update {
                it.copy(
                    lensFolderUri = savedLensFolderUri,
                    lensFolderName = savedLensFolderName,
                )
            }
            refreshLensFolder()
        }
    }

    private fun probeSystemCapabilities() {
        viewModelScope.launch(Dispatchers.IO) {
            val capability = runCatching { HevcVideoEncoder.queryBestHevcEncoder() }.getOrNull()
            val engineLoaded = NativeEngineLoader.ensureLoaded(getApplication())
            val decoderLinked = if (engineLoaded) {
                runCatching { McrawNativeReader().use { it.isDecoderLinked } }.getOrDefault(false)
            } else {
                false
            }
            val gyroBackend = if (engineLoaded) {
                runCatching { GyroflowNativeEngine().use { it.backendName } }.getOrDefault("unavailable")
            } else {
                "unavailable"
            }

            _uiState.update {
                it.copy(
                    encoderCapability = capability,
                    isDecoderLinked = decoderLinked,
                    gyroBackendName = gyroBackend,
                    nativeLoadError = NativeEngineLoader.loadError,
                    stabilizationEnabled = if (gyroBackend == "gyroflow_core") it.stabilizationEnabled else false,
                )
            }
        }
    }

    // -----------------------------------------------------------------------
    // Folder Libraries (MCRAW, Export, DCP, Lens .json) & Navigation
    // -----------------------------------------------------------------------
    fun onLibraryFolderSelected(treeUri: Uri) {
        val context = getApplication<Application>()
        val name = McrawLibraryStore.saveFolderUri(context, treeUri)
        _uiState.update {
            it.copy(
                libraryFolderUri = treeUri,
                libraryFolderName = name,
                errorMessage = null,
            )
        }
        refreshLibrary()
    }

    fun clearLibraryFolder() {
        McrawLibraryStore.clearFolder(getApplication())
        _uiState.update {
            it.copy(
                libraryFolderUri = null,
                libraryFolderName = null,
                libraryClips = emptyList(),
            )
        }
    }

    fun refreshLibrary() {
        val folderUri = _uiState.value.libraryFolderUri ?: return
        val context = getApplication<Application>()
        _uiState.update { it.copy(isScanningLibrary = true) }
        viewModelScope.launch {
            val clips = withContext(Dispatchers.IO) {
                McrawLibraryStore.scanMcrawClips(context, folderUri)
            }
            _uiState.update {
                it.copy(
                    libraryClips = clips,
                    isScanningLibrary = false,
                )
            }
        }
    }

    fun onExportFolderSelected(treeUri: Uri) {
        val context = getApplication<Application>()
        val name = ProfileLibraryStore.saveExportFolder(context, treeUri)
        _uiState.update {
            it.copy(
                exportFolderUri = treeUri,
                exportFolderName = name,
                errorMessage = null,
            )
        }
    }

    fun clearExportFolder() {
        ProfileLibraryStore.clearExportFolder(getApplication())
        _uiState.update {
            it.copy(
                exportFolderUri = null,
                exportFolderName = null,
            )
        }
    }

    fun exportToConfiguredFolderOrFallback(onNeedPicker: (String) -> Unit) {
        val filename = suggestedOutputFilename()
        if (_uiState.value.exportFolderUri == null) {
            onNeedPicker(filename)
            return
        }
        val context = getApplication<Application>()
        viewModelScope.launch {
            val createdUri = withContext(Dispatchers.IO) {
                ProfileLibraryStore.createExportFileUri(context, filename)
            }
            if (createdUri != null) {
                startExport(createdUri)
            } else {
                onNeedPicker(filename)
            }
        }
    }

    fun backToLibrary() {
        if (_uiState.value.isExporting) {
            _uiState.update { it.copy(errorMessage = "Cancel the active export before returning to the library.") }
            return
        }
        activePreviewJob?.cancel()
        activePreviewJob = null
        _uiState.update {
            it.copy(
                currentScreen = AppScreen.LIBRARY,
                errorMessage = null,
                previewError = null,
                isRenderingPreview = false,
            )
        }
    }

    fun onClipSelected(uri: Uri, knownDisplayName: String? = null) {
        val context = getApplication<Application>()
        val displayName = knownDisplayName ?: queryDisplayName(context, uri) ?: "clip.mcraw"

        activePreviewJob?.cancel()
        activePreviewJob = null

        _uiState.update {
            it.copy(
                currentScreen = AppScreen.EDITOR,
                selectedClip = SelectedClip(uri = uri, displayName = displayName, info = null),
                isInspectingClip = true,
                previewBitmap = null,
                previewFrameIndex = 0,
                previewError = null,
                isRenderingPreview = false,
                externalGcsv = null,
                errorMessage = null,
                lastSummary = null,
                exportProgress = null,
            )
        }

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    McrawNativeReader().use { reader ->
                        reader.open(context.contentResolver, uri, context.cacheDir)
                    }
                }
            }

            result.onSuccess { info ->
                _uiState.update {
                    it.copy(
                        selectedClip = SelectedClip(
                            uri = uri,
                            displayName = displayName,
                            info = info,
                        ),
                        isInspectingClip = false,
                        errorMessage = null,
                    )
                }
                refreshPreview()
            }.onFailure { err ->
                val message = when (err) {
                    is McrawException -> err.message ?: "Failed to open .mcraw container"
                    else -> err.message ?: "Unexpected error reading .mcraw file"
                }
                _uiState.update {
                    it.copy(
                        selectedClip = SelectedClip(
                            uri = uri,
                            displayName = displayName,
                            info = null,
                            probeError = message,
                        ),
                        isInspectingClip = false,
                        previewError = message,
                        errorMessage = message,
                    )
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Live GPU Frame Preview
    // -----------------------------------------------------------------------
    fun setPreviewFrameIndex(index: Int) {
        val maxIdx = ((_uiState.value.selectedClip?.info?.frameCount ?: 1) - 1).coerceAtLeast(0)
        _uiState.update { it.copy(previewFrameIndex = index.coerceIn(0, maxIdx)) }
    }

    fun togglePreviewViewMode() {
        _uiState.update { it.copy(previewRec709View = !it.previewRec709View) }
        refreshPreview()
    }

    fun refreshPreview() {
        val snapshot = _uiState.value
        val clip = snapshot.selectedClip ?: return
        val info = clip.info ?: return
        if (snapshot.isExporting) return

        activePreviewJob?.cancel()
        val settings = RenderSettings(
            targetGamut = snapshot.targetGamut,
            logCurve = snapshot.logCurve,
            highlightRecoveryEnabled = snapshot.highlightRecoveryEnabled,
            highlightRecoveryStrength = snapshot.highlightRecoveryStrength,
            denoiseEnabled = snapshot.denoiseEnabled,
            lumaDenoiseEnabled = snapshot.lumaDenoiseEnabled,
            lumaDenoiseStrength = snapshot.lumaDenoiseStrength,
            chromaDenoiseEnabled = snapshot.chromaDenoiseEnabled,
            chromaDenoiseStrength = snapshot.chromaDenoiseStrength,
            temporalDenoiseEnabled = snapshot.temporalDenoiseEnabled,
            temporalDenoiseStrength = snapshot.temporalDenoiseStrength,
            temporalSharpness = snapshot.temporalSharpness,
            motionCompensationEnabled = snapshot.motionCompensationEnabled,
            dcpProfile = snapshot.dcpProfile,
            cubeLut = snapshot.cubeLut,
            lutIntensity = snapshot.lutIntensity,
            previewViewTransform = snapshot.previewRec709View,
        )
        val safeIdx = snapshot.previewFrameIndex.coerceIn(0, (info.frameCount - 1).coerceAtLeast(0))

        _uiState.update { it.copy(isRenderingPreview = true, previewError = null) }
        activePreviewJob = viewModelScope.launch {
            try {
                val bitmap = withContext(glPreviewDispatcher) {
                    McrawPreviewRenderer.renderFrameBitmap(
                        context = getApplication(),
                        clipUri = clip.uri,
                        frameIndex = safeIdx,
                        settings = settings,
                    )
                }
                _uiState.update {
                    it.copy(
                        previewBitmap = bitmap,
                        isRenderingPreview = false,
                        previewError = null,
                    )
                }
            } catch (_: CancellationException) {
                // Superseded by a newer preview request.
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isRenderingPreview = false,
                        previewError = t.message ?: "Preview render failed",
                    )
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Color & Highlight Controls
    // -----------------------------------------------------------------------
    fun selectGamut(gamut: TargetGamut) {
        _uiState.update { it.copy(targetGamut = gamut, errorMessage = null) }
        refreshPreview()
    }

    fun selectLogCurve(curve: LogCurve) {
        _uiState.update { it.copy(logCurve = curve, errorMessage = null) }
        refreshPreview()
    }

    fun setHighlightRecoveryEnabled(enabled: Boolean) {
        _uiState.update { it.copy(highlightRecoveryEnabled = enabled) }
        refreshPreview()
    }

    fun setHighlightRecoveryStrength(strength: Float) {
        _uiState.update { it.copy(highlightRecoveryStrength = strength.coerceIn(0f, 1f)) }
    }

    // -----------------------------------------------------------------------
    // Advanced Noise Reduction Controls (Luminance / Chroma / Temporal + Sharpness)
    // -----------------------------------------------------------------------
    fun setDenoiseEnabled(enabled: Boolean) {
        _uiState.update { it.copy(denoiseEnabled = enabled) }
        refreshPreview()
    }

    fun setLumaDenoiseEnabled(enabled: Boolean) {
        _uiState.update { it.copy(lumaDenoiseEnabled = enabled) }
        refreshPreview()
    }

    fun setLumaDenoiseStrength(value: Float) {
        _uiState.update { it.copy(lumaDenoiseStrength = value.coerceIn(0f, 1f)) }
    }

    fun setChromaDenoiseEnabled(enabled: Boolean) {
        _uiState.update { it.copy(chromaDenoiseEnabled = enabled) }
        refreshPreview()
    }

    fun setChromaDenoiseStrength(value: Float) {
        _uiState.update { it.copy(chromaDenoiseStrength = value.coerceIn(0f, 1f)) }
    }

    fun setTemporalDenoiseEnabled(enabled: Boolean) {
        _uiState.update { it.copy(temporalDenoiseEnabled = enabled) }
        refreshPreview()
    }

    fun setTemporalDenoiseStrength(value: Float) {
        _uiState.update { it.copy(temporalDenoiseStrength = value.coerceIn(0f, 1f)) }
    }

    fun setTemporalSharpness(value: Float) {
        _uiState.update { it.copy(temporalSharpness = value.coerceIn(0f, 1f)) }
    }

    fun setMotionCompensationEnabled(enabled: Boolean) {
        _uiState.update { it.copy(motionCompensationEnabled = enabled) }
        refreshPreview()
    }

    // -----------------------------------------------------------------------
    // Gyroflow Stabilization & Folder Lens Profiles
    // -----------------------------------------------------------------------
    fun setStabilizationEnabled(enabled: Boolean) {
        _uiState.update { it.copy(stabilizationEnabled = enabled) }
    }

    fun setSmoothness(value: Float) {
        _uiState.update { it.copy(smoothness = value.coerceIn(0f, 1f)) }
    }

    fun setMaxZoomPercent(percent: Float) {
        _uiState.update { it.copy(maxZoomPercent = percent.coerceIn(100f, 160f)) }
    }

    fun setLowPassHz(hz: Float) {
        _uiState.update { it.copy(lowPassHz = hz.coerceIn(0f, 200f)) }
    }

    fun setHorizonLockEnabled(enabled: Boolean) {
        _uiState.update { it.copy(horizonLockEnabled = enabled) }
    }

    fun setHorizonLockAmount(amount: Float) {
        _uiState.update { it.copy(horizonLockAmount = amount.coerceIn(0f, 1f)) }
    }

    fun setSyncOffsetMs(offsetMs: Float) {
        _uiState.update { it.copy(syncOffsetMs = offsetMs.coerceIn(-500f, 500f)) }
    }

    fun setImuOrientation(orientation: String) {
        if (orientation.length == 3) {
            _uiState.update { it.copy(imuOrientation = orientation) }
        }
    }

    fun onGcsvSelected(uri: Uri) {
        val context = getApplication<Application>()
        _uiState.update { it.copy(isLoadingGcsv = true, errorMessage = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { GcsvParser.parse(context.contentResolver, uri) }
            }
            result.onSuccess { gcsv ->
                _uiState.update {
                    it.copy(externalGcsv = gcsv, isLoadingGcsv = false, errorMessage = null)
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoadingGcsv = false,
                        errorMessage = err.message ?: "Failed to parse .gcsv gyro log",
                    )
                }
            }
        }
    }

    fun clearGcsv() {
        _uiState.update { it.copy(externalGcsv = null) }
    }

    fun selectLensFromLibrary(item: FolderAssetItem) {
        val context = getApplication<Application>()
        _uiState.update { it.copy(isLoadingDeviceProfile = true, errorMessage = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val profile = DeviceProfileStore.parse(context.contentResolver, item.uri)
                    DeviceProfileStore.saveLastProfile(context, profile)
                    profile
                }
            }
            result.onSuccess { profile ->
                _uiState.update {
                    it.copy(
                        deviceProfile = profile,
                        activeLensJsonUri = item.uri,
                        isLoadingDeviceProfile = false,
                        errorMessage = null,
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoadingDeviceProfile = false,
                        errorMessage = err.message ?: "Failed to parse lens profile .json",
                    )
                }
            }
        }
    }

    fun clearDeviceProfile() {
        DeviceProfileStore.clearLastProfile(getApplication())
        _uiState.update { it.copy(deviceProfile = null, activeLensJsonUri = null) }
    }

    fun onLensFolderSelected(treeUri: Uri) {
        val context = getApplication<Application>()
        val name = ProfileLibraryStore.saveLensFolder(context, treeUri)
        _uiState.update {
            it.copy(
                lensFolderUri = treeUri,
                lensFolderName = name,
                errorMessage = null,
            )
        }
        refreshLensFolder()
    }

    fun clearLensFolder() {
        ProfileLibraryStore.clearLensFolder(getApplication())
        _uiState.update {
            it.copy(
                lensFolderUri = null,
                lensFolderName = null,
                lensFolderItems = emptyList(),
                activeLensJsonUri = null,
            )
        }
    }

    fun refreshLensFolder() {
        val folderUri = _uiState.value.lensFolderUri ?: return
        val context = getApplication<Application>()
        _uiState.update { it.copy(isScanningLensFolder = true) }
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                ProfileLibraryStore.scanLensJsonFiles(context, folderUri)
            }
            _uiState.update {
                it.copy(
                    lensFolderItems = items,
                    isScanningLensFolder = false,
                )
            }
        }
    }

    // -----------------------------------------------------------------------
    // DCP Profile Folder & Settings
    // -----------------------------------------------------------------------
    fun selectDcpFromLibrary(item: FolderAssetItem) {
        val context = getApplication<Application>()
        _uiState.update { it.copy(isLoadingDcp = true, errorMessage = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DcpProfileParser.parse(context.contentResolver, item.uri) }
            }
            result.onSuccess { profile ->
                _uiState.update {
                    it.copy(
                        dcpProfile = profile,
                        activeDcpUri = item.uri,
                        isLoadingDcp = false,
                        errorMessage = null,
                    )
                }
                refreshPreview()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoadingDcp = false,
                        errorMessage = err.message ?: "Failed to parse .dcp camera profile",
                    )
                }
            }
        }
    }

    fun clearDcp() {
        _uiState.update { it.copy(dcpProfile = null, activeDcpUri = null) }
        refreshPreview()
    }

    fun onDcpFolderSelected(treeUri: Uri) {
        val context = getApplication<Application>()
        val name = ProfileLibraryStore.saveDcpFolder(context, treeUri)
        _uiState.update {
            it.copy(
                dcpFolderUri = treeUri,
                dcpFolderName = name,
                errorMessage = null,
            )
        }
        refreshDcpFolder()
    }

    fun clearDcpFolder() {
        ProfileLibraryStore.clearDcpFolder(getApplication())
        _uiState.update {
            it.copy(
                dcpFolderUri = null,
                dcpFolderName = null,
                dcpFolderItems = emptyList(),
                activeDcpUri = null,
                dcpProfile = null,
            )
        }
        if (_uiState.value.currentScreen == AppScreen.EDITOR) {
            refreshPreview()
        }
    }

    fun refreshDcpFolder() {
        val folderUri = _uiState.value.dcpFolderUri ?: return
        val context = getApplication<Application>()
        _uiState.update { it.copy(isScanningDcpFolder = true) }
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                ProfileLibraryStore.scanDcpFiles(context, folderUri)
            }
            _uiState.update {
                it.copy(
                    dcpFolderItems = items,
                    isScanningDcpFolder = false,
                )
            }
        }
    }

    fun openSettings() {
        _uiState.update { it.copy(isSettingsOpen = true) }
    }

    fun closeSettings() {
        _uiState.update { it.copy(isSettingsOpen = false) }
    }

    // -----------------------------------------------------------------------
    // 3D .cube LUT
    // -----------------------------------------------------------------------
    fun onCubeLutSelected(uri: Uri) {
        val context = getApplication<Application>()
        _uiState.update { it.copy(isLoadingLut = true, errorMessage = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { CubeLutParser.parse(context.contentResolver, uri) }
            }
            result.onSuccess { lut ->
                _uiState.update {
                    it.copy(cubeLut = lut, isLoadingLut = false, errorMessage = null)
                }
                refreshPreview()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoadingLut = false,
                        errorMessage = err.message ?: "Failed to parse .cube 3D LUT",
                    )
                }
            }
        }
    }

    fun clearCubeLut() {
        _uiState.update { it.copy(cubeLut = null) }
        refreshPreview()
    }

    fun setLutIntensity(value: Float) {
        _uiState.update { it.copy(lutIntensity = value.coerceIn(0f, 1f)) }
    }

    // -----------------------------------------------------------------------
    // Export
    // -----------------------------------------------------------------------
    fun suggestedOutputFilename(): String {
        val snapshot = _uiState.value
        val baseName = snapshot.selectedClip?.displayName
            ?.substringBeforeLast('.')
            ?.replace(Regex("[^A-Za-z0-9_-]"), "_")
            ?.ifBlank { "rawcine" }
            ?: "rawcine"
        val gamutTag = snapshot.targetGamut.shortLabel.replace(".", "")
        val curveTag = snapshot.logCurve.shortLabel.replace("-", "")
        return "${baseName}_${gamutTag}_${curveTag}_10bit.mp4"
    }

    fun setExportBitrateMbps(mbps: Int?) {
        val normalized = mbps?.coerceIn(15, 250)
        _uiState.update { it.copy(exportBitrateMbps = normalized) }
    }

    fun startExport(outputUri: Uri) {
        val snapshot = _uiState.value
        val clip = snapshot.selectedClip ?: return
        if (snapshot.isExporting) return

        activePreviewJob?.cancel()
        activePreviewJob = null

        val request = ExportRequest(
            inputUri = clip.uri,
            outputUri = outputUri,
            targetGamut = snapshot.targetGamut,
            logCurve = snapshot.logCurve,
            highlightRecoveryEnabled = snapshot.highlightRecoveryEnabled,
            highlightRecoveryStrength = snapshot.highlightRecoveryStrength,
            denoiseEnabled = snapshot.denoiseEnabled,
            lumaDenoiseEnabled = snapshot.lumaDenoiseEnabled,
            lumaDenoiseStrength = snapshot.lumaDenoiseStrength,
            chromaDenoiseEnabled = snapshot.chromaDenoiseEnabled,
            chromaDenoiseStrength = snapshot.chromaDenoiseStrength,
            temporalDenoiseEnabled = snapshot.temporalDenoiseEnabled,
            temporalDenoiseStrength = snapshot.temporalDenoiseStrength,
            temporalSharpness = snapshot.temporalSharpness,
            motionCompensationEnabled = snapshot.motionCompensationEnabled,
            stabilizationEnabled = snapshot.stabilizationEnabled,
            smoothness = snapshot.smoothness,
            maxZoomPercent = snapshot.maxZoomPercent,
            lowPassHz = snapshot.lowPassHz,
            horizonLockAmount = if (snapshot.horizonLockEnabled) snapshot.horizonLockAmount else 0f,
            syncOffsetMs = snapshot.syncOffsetMs,
            imuOrientation = snapshot.imuOrientation,
            dcpProfile = snapshot.dcpProfile,
            cubeLut = snapshot.cubeLut,
            lutIntensity = snapshot.lutIntensity,
            externalGyroData = snapshot.externalGcsv,
            deviceProfile = snapshot.deviceProfile,
            bitrateBpsOverride = snapshot.exportBitrateMbps?.times(1_000_000),
        )

        _uiState.update {
            it.copy(
                isExporting = true,
                isRenderingPreview = false,
                errorMessage = null,
                lastSummary = null,
                exportProgress = ExportProgress(phase = ExportPhase.OPENING),
            )
        }

        activeExportJob = viewModelScope.launch {
            try {
                val summary = withContext(glExportDispatcher) {
                    HevcVideoEncoder.exportMcrawToHevc(
                        context = getApplication(),
                        request = request,
                        onProgress = { progress ->
                            _uiState.update { it.copy(exportProgress = progress) }
                        },
                    )
                }
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        exportProgress = null,
                        lastSummary = summary,
                        errorMessage = null,
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        exportProgress = null,
                        errorMessage = "Export cancelled.",
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        exportProgress = null,
                        errorMessage = t.message ?: "10-bit HEVC export failed",
                    )
                }
            }
        }
    }

    fun cancelExport() {
        activeExportJob?.cancel()
        activeExportJob = null
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()

    override fun onCleared() {
        activeExportJob?.cancel()
        activePreviewJob?.cancel()
        McrawNativeReader.clearStagedCache(getApplication<Application>().cacheDir)
        glPreviewDispatcher.close()
        glPreviewExecutor.shutdown()
        glExportDispatcher.close()
        glExportExecutor.shutdown()
        super.onCleared()
    }
}
