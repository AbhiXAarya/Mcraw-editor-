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
import com.example.pipeline.DepthAnythingEstimator
import com.example.pipeline.DepthAnythingModelStore
import com.example.pipeline.DepthMapData
import com.example.pipeline.DepthModelStatus
import com.example.pipeline.DeviceProfile
import com.example.pipeline.DeviceProfileStore
import com.example.pipeline.DngImage
import com.example.pipeline.DngParser
import com.example.pipeline.FolderAssetItem
import com.example.pipeline.GcsvGyroData
import com.example.pipeline.GcsvParser
import com.example.pipeline.LibraryClipItem
import com.example.pipeline.LogCurve
import com.example.pipeline.McrawLibraryStore
import com.example.pipeline.McrawPreviewRenderer
import com.example.pipeline.PhotoExportFormat
import com.example.pipeline.PhotoExportSummary
import com.example.pipeline.PhotoExporter
import com.example.pipeline.ProfileLibraryStore
import com.example.pipeline.ModelDownloadProgress
import com.example.pipeline.RawNindAccelMode
import com.example.pipeline.RawNindDenoiser
import com.example.pipeline.RawNindModelStatus
import com.example.pipeline.RawNindModelStore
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
    val isDng: Boolean = false,
    val dngImage: DngImage? = null,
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
    // RAW Photo Develop & Export (.dng -> JPEG / HDR10 / DNG)
    val photoExposureEv: Float = 0f,
    val wbTempOffset: Float = 0f,
    val wbTintOffset: Float = 0f,
    val photoContrast: Float = 0f,
    val photoHighlights: Float = 0f,
    val photoShadows: Float = 0f,
    val photoSaturation: Float = 0f,
    val photoExportFormat: PhotoExportFormat = PhotoExportFormat.JPEG,
    val jpegQuality: Int = 95,
    val lastPhotoSummary: PhotoExportSummary? = null,
    // Darktable RawNIND AI RAW Denoise (.dng Bayer pre-demosaic)
    val rawNindModelStatus: RawNindModelStatus = RawNindModelStatus.Missing,
    val rawNindDownloading: Boolean = false,
    val rawNindDownloadProgress: ModelDownloadProgress? = null,
    val rawNindAccelMode: RawNindAccelMode = RawNindAccelMode.XNNPACK_FAST,
    val rawNindIsRunning: Boolean = false,
    val rawNindProgressFraction: Float = 0f,
    val rawNindProgressText: String = "",
    val rawNindProviderUsed: String = "",
    val rawNindLastElapsedSec: Float = 0f,
    val rawNindError: String? = null,
    val denoisedDngImage: DngImage? = null,
    val useAiDenoisedResult: Boolean = false,
    // Depth Anything V3 Mono Large Optical Linear-RAW Bokeh (.dng photos)
    val depthModelStatus: DepthModelStatus = DepthModelStatus.Missing,
    val depthDownloading: Boolean = false,
    val depthDownloadProgress: ModelDownloadProgress? = null,
    val depthAccelMode: RawNindAccelMode = RawNindAccelMode.XNNPACK_FAST,
    val depthIsRunning: Boolean = false,
    val depthProgressText: String = "",
    val depthError: String? = null,
    val depthMapData: DepthMapData? = null,
    val bokehEnabled: Boolean = false,
    val bokehAperture: Float = 0.68f, // ~f/1.9 default
    val bokehFocusDepth: Float = 0.72f,
    val bokehHighlightBoost: Float = 0.65f,
    val bokehShowDepth: Boolean = false,
    val bokehFocusTapUv: Pair<Float, Float>? = null,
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
    val isDngActive: Boolean
        get() = selectedClip?.isDng == true

    val hasEmbeddedV6Gyro: Boolean
        get() = selectedClip?.info != null && selectedClip.info.gyroSampleCount > 0

    val isMissingEmbeddedGyro: Boolean
        get() = !isDngActive && selectedClip?.info != null && selectedClip.info.gyroSampleCount <= 0

    val hasRequiredGyroForExport: Boolean
        get() = isDngActive || !stabilizationEnabled || !isMissingEmbeddedGyro || externalGcsv != null

    val canExport: Boolean
        get() = selectedClip != null &&
            selectedClip.info != null &&
            hasRequiredGyroForExport &&
            !isExporting &&
            !rawNindIsRunning &&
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
    private var activeModelDownloadJob: Job? = null
    private var activeRawNindJob: Job? = null
    private var activeDepthDownloadJob: Job? = null
    private var activeDepthJob: Job? = null

    init {
        probeSystemCapabilities()
        DepthAnythingModelStore.cleanupLegacyTierModels(application)
        _uiState.update {
            it.copy(
                rawNindModelStatus = RawNindModelStore.getStatus(application),
                depthModelStatus = DepthAnythingModelStore.getStatus(application),
            )
        }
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

    fun exportToConfiguredFolderOrFallback(onNeedPicker: (filename: String, mimeType: String) -> Unit) {
        val snapshot = _uiState.value
        val filename = suggestedOutputFilename()
        val mimeType = if (snapshot.isDngActive) snapshot.photoExportFormat.mimeType else "video/mp4"
        if (snapshot.exportFolderUri == null) {
            onNeedPicker(filename, mimeType)
            return
        }
        val context = getApplication<Application>()
        viewModelScope.launch {
            val createdUri = withContext(Dispatchers.IO) {
                ProfileLibraryStore.createExportFileUri(context, filename, mimeType)
            }
            if (createdUri != null) {
                startExport(createdUri)
            } else {
                onNeedPicker(filename, mimeType)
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
        if (displayName.lowercase().endsWith(".dng")) {
            onDngSelected(uri, displayName)
            return
        }

        activePreviewJob?.cancel()
        activePreviewJob = null

        _uiState.update {
            it.copy(
                currentScreen = AppScreen.EDITOR,
                selectedClip = SelectedClip(uri = uri, displayName = displayName, info = null, isDng = false),
                isInspectingClip = true,
                previewBitmap = null,
                previewFrameIndex = 0,
                previewError = null,
                isRenderingPreview = false,
                externalGcsv = null,
                errorMessage = null,
                lastSummary = null,
                lastPhotoSummary = null,
                exportProgress = null,
                denoisedDngImage = null,
                useAiDenoisedResult = false,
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
                            isDng = false,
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
                            isDng = false,
                        ),
                        isInspectingClip = false,
                        previewError = message,
                        errorMessage = message,
                    )
                }
            }
        }
    }

    fun onDngSelected(uri: Uri, knownDisplayName: String? = null) {
        val context = getApplication<Application>()
        val displayName = knownDisplayName ?: queryDisplayName(context, uri) ?: "photo.dng"

        activePreviewJob?.cancel()
        activePreviewJob = null

        _uiState.update {
            it.copy(
                currentScreen = AppScreen.EDITOR,
                selectedClip = SelectedClip(uri = uri, displayName = displayName, info = null, isDng = true),
                isInspectingClip = true,
                previewBitmap = null,
                previewFrameIndex = 0,
                previewError = null,
                isRenderingPreview = false,
                externalGcsv = null,
                errorMessage = null,
                lastSummary = null,
                lastPhotoSummary = null,
                exportProgress = null,
                // Reset per-photo develop sliders cleanly when loading a new DNG
                photoExposureEv = 0f,
                wbTempOffset = 0f,
                wbTintOffset = 0f,
                photoContrast = 0f,
                photoHighlights = 0f,
                photoShadows = 0f,
                photoSaturation = 0f,
                denoisedDngImage = null,
                useAiDenoisedResult = false,
                rawNindProgressFraction = 0f,
                rawNindProgressText = "",
                rawNindError = null,
                depthIsRunning = false,
                depthProgressText = "",
                depthError = null,
                depthMapData = null,
                bokehEnabled = false,
                bokehShowDepth = false,
                bokehFocusTapUv = null,
            )
        }

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DngParser.parse(context.contentResolver, uri) }
            }
            result.onSuccess { dng ->
                _uiState.update {
                    it.copy(
                        selectedClip = SelectedClip(
                            uri = uri,
                            displayName = displayName,
                            info = dng.containerInfo,
                            isDng = true,
                            dngImage = dng,
                        ),
                        isInspectingClip = false,
                        errorMessage = null,
                    )
                }
                refreshPreview()
            }.onFailure { err ->
                val message = err.message ?: "Failed to decode .dng RAW image"
                _uiState.update {
                    it.copy(
                        selectedClip = SelectedClip(
                            uri = uri,
                            displayName = displayName,
                            info = null,
                            probeError = message,
                            isDng = true,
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
            denoiseEnabled = snapshot.denoiseEnabled,
            lumaDenoiseEnabled = snapshot.lumaDenoiseEnabled,
            lumaDenoiseStrength = snapshot.lumaDenoiseStrength,
            chromaDenoiseEnabled = snapshot.chromaDenoiseEnabled,
            chromaDenoiseStrength = snapshot.chromaDenoiseStrength,
            temporalDenoiseEnabled = if (clip.isDng) false else snapshot.temporalDenoiseEnabled,
            temporalDenoiseStrength = snapshot.temporalDenoiseStrength,
            temporalSharpness = snapshot.temporalSharpness,
            motionCompensationEnabled = snapshot.motionCompensationEnabled,
            exposureOffsetEv = if (clip.isDng) snapshot.photoExposureEv else 0f,
            dcpProfile = snapshot.dcpProfile,
            cubeLut = snapshot.cubeLut,
            lutIntensity = snapshot.lutIntensity,
            previewViewTransform = snapshot.previewRec709View,
            wbTempOffset = if (clip.isDng) snapshot.wbTempOffset else 0f,
            wbTintOffset = if (clip.isDng) snapshot.wbTintOffset else 0f,
            photoAdjustEnabled = clip.isDng,
            photoContrast = if (clip.isDng) snapshot.photoContrast else 0f,
            photoHighlights = if (clip.isDng) snapshot.photoHighlights else 0f,
            photoShadows = if (clip.isDng) snapshot.photoShadows else 0f,
            photoSaturation = if (clip.isDng) snapshot.photoSaturation else 0f,
            bokehEnabled = clip.isDng && snapshot.bokehEnabled && snapshot.depthMapData != null,
            depthMap = if (clip.isDng) snapshot.depthMapData else null,
            bokehFocusDepth = snapshot.bokehFocusDepth,
            bokehAperture = snapshot.bokehAperture,
            bokehHighlightBoost = snapshot.bokehHighlightBoost,
            bokehShowDepth = clip.isDng && snapshot.bokehShowDepth,
        )
        val safeIdx = snapshot.previewFrameIndex.coerceIn(0, (info.frameCount - 1).coerceAtLeast(0))

        _uiState.update { it.copy(isRenderingPreview = true, previewError = null) }
        activePreviewJob = viewModelScope.launch {
            try {
                val bitmap = withContext(glPreviewDispatcher) {
                    val activeDng = if (snapshot.useAiDenoisedResult && snapshot.denoisedDngImage != null) {
                        snapshot.denoisedDngImage
                    } else {
                        clip.dngImage
                    }
                    if (clip.isDng && activeDng != null) {
                        PhotoExporter.renderPreviewBitmap(
                            context = getApplication(),
                            dng = activeDng,
                            baseSettings = settings,
                            useDisplaySrgb = snapshot.previewRec709View,
                        )
                    } else {
                        McrawPreviewRenderer.renderFrameBitmap(
                            context = getApplication(),
                            clipUri = clip.uri,
                            frameIndex = safeIdx,
                            settings = settings,
                        )
                    }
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
    // RAW Photo Develop Controls (.dng)
    // -----------------------------------------------------------------------
    fun setPhotoExposureEv(ev: Float) {
        _uiState.update { it.copy(photoExposureEv = ev.coerceIn(-3f, 3f)) }
    }

    fun setWbTempOffset(value: Float) {
        _uiState.update { it.copy(wbTempOffset = value.coerceIn(-1f, 1f)) }
    }

    fun setWbTintOffset(value: Float) {
        _uiState.update { it.copy(wbTintOffset = value.coerceIn(-1f, 1f)) }
    }

    fun setPhotoContrast(value: Float) {
        _uiState.update { it.copy(photoContrast = value.coerceIn(-1f, 1f)) }
    }

    fun setPhotoHighlights(value: Float) {
        _uiState.update { it.copy(photoHighlights = value.coerceIn(-1f, 1f)) }
    }

    fun setPhotoShadows(value: Float) {
        _uiState.update { it.copy(photoShadows = value.coerceIn(-1f, 1f)) }
    }

    fun setPhotoSaturation(value: Float) {
        _uiState.update { it.copy(photoSaturation = value.coerceIn(-1f, 1f)) }
    }

    fun resetPhotoDevelop() {
        _uiState.update {
            it.copy(
                photoExposureEv = 0f,
                wbTempOffset = 0f,
                wbTintOffset = 0f,
                photoContrast = 0f,
                photoHighlights = 0f,
                photoShadows = 0f,
                photoSaturation = 0f,
            )
        }
        refreshPreview()
    }

    fun selectPhotoExportFormat(format: PhotoExportFormat) {
        _uiState.update { it.copy(photoExportFormat = format) }
    }

    fun setJpegQuality(quality: Int) {
        _uiState.update { it.copy(jpegQuality = quality.coerceIn(70, 100)) }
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
        if (snapshot.isDngActive) {
            val fmt = snapshot.photoExportFormat
            return when (fmt) {
                PhotoExportFormat.JPEG -> "${baseName}_edited.jpg"
                PhotoExportFormat.HDR10 -> "${baseName}_HDR10.jpg"
                PhotoExportFormat.DNG -> "${baseName}_${snapshot.targetGamut.shortLabel.replace(".", "")}_edited.dng"
            }
        }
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

        val activeDng = if (snapshot.useAiDenoisedResult && snapshot.denoisedDngImage != null) {
            snapshot.denoisedDngImage
        } else {
            clip.dngImage
        }
        if (clip.isDng && activeDng != null) {
            startPhotoExport(snapshot, clip.displayName, activeDng, outputUri)
            return
        }

        val request = ExportRequest(
            inputUri = clip.uri,
            outputUri = outputUri,
            targetGamut = snapshot.targetGamut,
            logCurve = snapshot.logCurve,
            highlightRecoveryEnabled = snapshot.highlightRecoveryEnabled,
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

    private fun startPhotoExport(
        snapshot: MainUiState,
        displayName: String,
        dng: DngImage,
        outputUri: Uri,
    ) {
        val settings = RenderSettings(
            targetGamut = snapshot.targetGamut,
            logCurve = snapshot.logCurve,
            highlightRecoveryEnabled = snapshot.highlightRecoveryEnabled,
            denoiseEnabled = snapshot.denoiseEnabled,
            lumaDenoiseEnabled = snapshot.lumaDenoiseEnabled,
            lumaDenoiseStrength = snapshot.lumaDenoiseStrength,
            chromaDenoiseEnabled = snapshot.chromaDenoiseEnabled,
            chromaDenoiseStrength = snapshot.chromaDenoiseStrength,
            temporalDenoiseEnabled = false,
            exposureOffsetEv = snapshot.photoExposureEv,
            dcpProfile = snapshot.dcpProfile,
            cubeLut = snapshot.cubeLut,
            lutIntensity = snapshot.lutIntensity,
            wbTempOffset = snapshot.wbTempOffset,
            wbTintOffset = snapshot.wbTintOffset,
            photoAdjustEnabled = true,
            photoContrast = snapshot.photoContrast,
            photoHighlights = snapshot.photoHighlights,
            photoShadows = snapshot.photoShadows,
            photoSaturation = snapshot.photoSaturation,
            bokehEnabled = snapshot.bokehEnabled && snapshot.depthMapData != null,
            depthMap = snapshot.depthMapData,
            bokehFocusDepth = snapshot.bokehFocusDepth,
            bokehAperture = snapshot.bokehAperture,
            bokehHighlightBoost = snapshot.bokehHighlightBoost,
            bokehShowDepth = false,
        )
        val format = snapshot.photoExportFormat
        val quality = snapshot.jpegQuality

        _uiState.update {
            it.copy(
                isExporting = true,
                isRenderingPreview = false,
                errorMessage = null,
                lastSummary = null,
                lastPhotoSummary = null,
                exportProgress = ExportProgress(phase = ExportPhase.ENCODING, currentFrame = 0, totalFrames = 1),
            )
        }

        activeExportJob = viewModelScope.launch {
            try {
                val summary = withContext(glExportDispatcher) {
                    PhotoExporter.exportPhoto(
                        context = getApplication(),
                        dng = dng,
                        outputUri = outputUri,
                        format = format,
                        baseSettings = settings,
                        jpegQuality = quality,
                        sourceDisplayName = displayName,
                    )
                }
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        exportProgress = null,
                        lastPhotoSummary = summary,
                        errorMessage = null,
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        exportProgress = null,
                        errorMessage = "Photo export cancelled.",
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        exportProgress = null,
                        errorMessage = t.message ?: "Photo export failed",
                    )
                }
            }
        }
    }

    fun cancelExport() {
        activeExportJob?.cancel()
        activeExportJob = null
    }

    // -----------------------------------------------------------------------
    // Darktable RawNIND AI RAW Denoiser (ONNX Runtime)
    // -----------------------------------------------------------------------
    fun setRawNindAccelMode(mode: RawNindAccelMode) {
        _uiState.update { it.copy(rawNindAccelMode = mode, rawNindError = null) }
    }

    fun dismissRawNindError() {
        _uiState.update { it.copy(rawNindError = null) }
    }

    fun downloadRawNindModel() {
        if (_uiState.value.rawNindDownloading) return
        val context = getApplication<Application>()
        _uiState.update {
            it.copy(
                rawNindDownloading = true,
                rawNindDownloadProgress = ModelDownloadProgress(0L, 31_056_425L, "Connecting..."),
                rawNindError = null,
                errorMessage = null,
            )
        }
        activeModelDownloadJob = viewModelScope.launch {
            try {
                val installed = RawNindModelStore.downloadOfficialModel(context) { progress ->
                    _uiState.update { it.copy(rawNindDownloadProgress = progress) }
                }
                _uiState.update {
                    it.copy(
                        rawNindModelStatus = installed,
                        rawNindDownloading = false,
                        rawNindDownloadProgress = null,
                        rawNindError = null,
                        errorMessage = null,
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        rawNindDownloading = false,
                        rawNindDownloadProgress = null,
                    )
                }
            } catch (t: Throwable) {
                val msg = t.message ?: "Failed to download RawNIND model"
                _uiState.update {
                    it.copy(
                        rawNindDownloading = false,
                        rawNindDownloadProgress = null,
                        rawNindError = msg,
                        errorMessage = msg,
                    )
                }
            }
        }
    }

    fun cancelRawNindDownload() {
        activeModelDownloadJob?.cancel()
        activeModelDownloadJob = null
    }

    fun importRawNindModelFromUri(uri: Uri) {
        val context = getApplication<Application>()
        val name = queryDisplayName(context, uri) ?: "model_bayer.onnx"
        _uiState.update {
            it.copy(
                rawNindDownloading = true,
                rawNindDownloadProgress = ModelDownloadProgress(0L, 1L, "Importing $name..."),
                rawNindError = null,
                errorMessage = null,
            )
        }
        activeModelDownloadJob = viewModelScope.launch {
            try {
                val installed = RawNindModelStore.importFromUri(
                    context = context,
                    resolver = context.contentResolver,
                    uri = uri,
                    displayName = name,
                )
                _uiState.update {
                    it.copy(
                        rawNindModelStatus = installed,
                        rawNindDownloading = false,
                        rawNindDownloadProgress = null,
                        rawNindError = null,
                        errorMessage = null,
                    )
                }
            } catch (t: Throwable) {
                val msg = t.message ?: "Failed to import ONNX model"
                _uiState.update {
                    it.copy(
                        rawNindDownloading = false,
                        rawNindDownloadProgress = null,
                        rawNindError = msg,
                        errorMessage = msg,
                    )
                }
            }
        }
    }

    fun deleteRawNindModel() {
        if (_uiState.value.rawNindIsRunning) return
        activeModelDownloadJob?.cancel()
        RawNindModelStore.deleteModel(getApplication())
        val wasUsing = _uiState.value.useAiDenoisedResult
        _uiState.update {
            it.copy(
                rawNindModelStatus = RawNindModelStatus.Missing,
                rawNindError = null,
                denoisedDngImage = null,
                useAiDenoisedResult = false,
            )
        }
        if (wasUsing) refreshPreview()
    }

    fun runRawNindDenoise() {
        val snapshot = _uiState.value
        val dng = snapshot.selectedClip?.dngImage ?: return
        val status = snapshot.rawNindModelStatus as? RawNindModelStatus.Installed ?: return
        if (snapshot.rawNindIsRunning || snapshot.isExporting) return

        activeRawNindJob?.cancel()
        _uiState.update {
            it.copy(
                rawNindIsRunning = true,
                rawNindProgressFraction = 0f,
                rawNindProgressText = "Preparing Bayer RAW tiles...",
                rawNindError = null,
                errorMessage = null,
            )
        }

        val accelMode = snapshot.rawNindAccelMode
        activeRawNindJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    RawNindDenoiser.denoiseDng(
                        dng = dng,
                        modelFile = status.file,
                        accelMode = accelMode,
                        onStatus = { statusText ->
                            _uiState.update { it.copy(rawNindProgressText = statusText) }
                        },
                    ) { progress ->
                        _uiState.update {
                            it.copy(
                                rawNindProgressFraction = progress.fraction,
                                rawNindProgressText = "Tile ${progress.completedTiles}/${progress.totalTiles} · ${progress.providerLabel}",
                            )
                        }
                    }
                }
                _uiState.update {
                    it.copy(
                        rawNindIsRunning = false,
                        rawNindProgressFraction = 1f,
                        rawNindProgressText = "",
                        rawNindProviderUsed = result.providerLabel,
                        rawNindLastElapsedSec = result.elapsedSec,
                        rawNindError = null,
                        denoisedDngImage = result.denoisedDng,
                        useAiDenoisedResult = true,
                        errorMessage = null,
                    )
                }
                refreshPreview()
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        rawNindIsRunning = false,
                        rawNindProgressFraction = 0f,
                        rawNindProgressText = "",
                        rawNindError = "AI RAW denoise cancelled.",
                    )
                }
            } catch (t: Throwable) {
                val msg = t.message ?: "RawNIND denoising failed (${t::class.java.simpleName})"
                _uiState.update {
                    it.copy(
                        rawNindIsRunning = false,
                        rawNindProgressFraction = 0f,
                        rawNindProgressText = "",
                        rawNindError = msg,
                        errorMessage = msg,
                    )
                }
            }
        }
    }

    fun cancelRawNindDenoise() {
        activeRawNindJob?.cancel()
        activeRawNindJob = null
    }

    fun toggleUseAiDenoisedResult(enabled: Boolean) {
        if (_uiState.value.denoisedDngImage == null && enabled) return
        _uiState.update { it.copy(useAiDenoisedResult = enabled) }
        refreshPreview()
    }

    // -----------------------------------------------------------------------
    // Depth Anything V3 Mono Large Optical Linear-RAW Bokeh (ONNX Runtime)
    // -----------------------------------------------------------------------
    fun setDepthAccelMode(mode: RawNindAccelMode) {
        _uiState.update { it.copy(depthAccelMode = mode, depthError = null) }
    }

    fun dismissDepthError() {
        _uiState.update { it.copy(depthError = null) }
    }

    fun downloadDepthModel() {
        if (_uiState.value.depthDownloading) return
        val context = getApplication<Application>()
        _uiState.update {
            it.copy(
                depthDownloading = true,
                depthDownloadProgress = ModelDownloadProgress(
                    0L,
                    DepthAnythingModelStore.MODEL_EXPECTED_BYTES,
                    "Connecting...",
                ),
                depthError = null,
                errorMessage = null,
            )
        }
        activeDepthDownloadJob = viewModelScope.launch {
            try {
                val installed = DepthAnythingModelStore.downloadOfficialModel(context) { progress ->
                    _uiState.update { it.copy(depthDownloadProgress = progress) }
                }
                _uiState.update {
                    it.copy(
                        depthModelStatus = installed,
                        depthDownloading = false,
                        depthDownloadProgress = null,
                        depthError = null,
                        errorMessage = null,
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        depthDownloading = false,
                        depthDownloadProgress = null,
                    )
                }
            } catch (t: Throwable) {
                val msg = t.message ?: "Failed to download DA3 Mono Large model"
                _uiState.update {
                    it.copy(
                        depthDownloading = false,
                        depthDownloadProgress = null,
                        depthError = msg,
                        errorMessage = msg,
                    )
                }
            }
        }
    }

    fun cancelDepthDownload() {
        activeDepthDownloadJob?.cancel()
        activeDepthDownloadJob = null
    }

    fun importDepthModelFromUri(uri: Uri) {
        val context = getApplication<Application>()
        val name = queryDisplayName(context, uri) ?: DepthAnythingModelStore.MODEL_FILE_NAME
        _uiState.update {
            it.copy(
                depthDownloading = true,
                depthDownloadProgress = ModelDownloadProgress(0L, 1L, "Importing $name..."),
                depthError = null,
                errorMessage = null,
            )
        }
        activeDepthDownloadJob = viewModelScope.launch {
            try {
                val installed = DepthAnythingModelStore.importFromUri(
                    context = context,
                    resolver = context.contentResolver,
                    uri = uri,
                    displayName = name,
                )
                _uiState.update {
                    it.copy(
                        depthModelStatus = installed,
                        depthDownloading = false,
                        depthDownloadProgress = null,
                        depthError = null,
                        errorMessage = null,
                    )
                }
            } catch (t: Throwable) {
                val msg = t.message ?: "Failed to import depth ONNX model"
                _uiState.update {
                    it.copy(
                        depthDownloading = false,
                        depthDownloadProgress = null,
                        depthError = msg,
                        errorMessage = msg,
                    )
                }
            }
        }
    }

    fun deleteDepthModel() {
        if (_uiState.value.depthIsRunning) return
        activeDepthDownloadJob?.cancel()
        DepthAnythingModelStore.deleteModel(getApplication())
        val wasActive = _uiState.value.bokehEnabled
        _uiState.update {
            it.copy(
                depthModelStatus = DepthModelStatus.Missing,
                depthError = null,
                depthMapData = null,
                bokehEnabled = false,
                bokehShowDepth = false,
                bokehFocusTapUv = null,
            )
        }
        if (wasActive) refreshPreview()
    }

    fun estimateDepthForBokeh() {
        val snapshot = _uiState.value
        val activeDng = if (snapshot.useAiDenoisedResult && snapshot.denoisedDngImage != null) {
            snapshot.denoisedDngImage
        } else {
            snapshot.selectedClip?.dngImage
        } ?: return
        val status = snapshot.depthModelStatus as? DepthModelStatus.Installed ?: return
        if (snapshot.depthIsRunning || snapshot.isExporting) return

        activeDepthJob?.cancel()
        _uiState.update {
            it.copy(
                depthIsRunning = true,
                depthProgressText = "Rendering 728px HD sRGB guide...",
                depthError = null,
                errorMessage = null,
            )
        }

        val guideSettings = RenderSettings(
            targetGamut = snapshot.targetGamut,
            logCurve = snapshot.logCurve,
            highlightRecoveryEnabled = snapshot.highlightRecoveryEnabled,
            denoiseEnabled = snapshot.denoiseEnabled,
            lumaDenoiseEnabled = snapshot.lumaDenoiseEnabled,
            lumaDenoiseStrength = snapshot.lumaDenoiseStrength,
            chromaDenoiseEnabled = snapshot.chromaDenoiseEnabled,
            chromaDenoiseStrength = snapshot.chromaDenoiseStrength,
            temporalDenoiseEnabled = false,
            exposureOffsetEv = snapshot.photoExposureEv,
            dcpProfile = snapshot.dcpProfile,
            cubeLut = null,
            wbTempOffset = snapshot.wbTempOffset,
            wbTintOffset = snapshot.wbTintOffset,
            photoAdjustEnabled = true,
            photoContrast = snapshot.photoContrast,
            photoHighlights = snapshot.photoHighlights,
            photoShadows = snapshot.photoShadows,
            photoSaturation = snapshot.photoSaturation,
            bokehEnabled = false,
        )
        val accelMode = snapshot.depthAccelMode
        val context = getApplication<Application>()

        activeDepthJob = viewModelScope.launch {
            var guideBitmap: Bitmap? = null
            try {
                // Step 1: Render upright tone-mapped 728px HD sRGB guide on dedicated GL preview thread
                val bmp = withContext(glPreviewDispatcher) {
                    PhotoExporter.renderPreviewBitmap(
                        context = context,
                        dng = activeDng,
                        baseSettings = guideSettings,
                        useDisplaySrgb = true,
                        maxLongEdge = DepthAnythingEstimator.PREFERRED_HD_LONG_EDGE,
                    )
                }
                guideBitmap = bmp

                // Step 2: Run DA3 Mono Large + two-stage joint bilateral edge refinement
                val depthData = withContext(Dispatchers.Default) {
                    DepthAnythingEstimator.estimateDepth(
                        orientedSrgbPreview = bmp,
                        exifOrientation = activeDng.metadata.orientation,
                        modelFile = status.file,
                        accelMode = accelMode,
                        onStatus = { statusText ->
                            _uiState.update { it.copy(depthProgressText = statusText) }
                        },
                    )
                }

                _uiState.update {
                    it.copy(
                        depthIsRunning = false,
                        depthProgressText = "",
                        depthError = null,
                        depthMapData = depthData,
                        bokehEnabled = true,
                        bokehFocusDepth = depthData.suggestedFocusDepth,
                        bokehShowDepth = false,
                        bokehFocusTapUv = null,
                        errorMessage = null,
                    )
                }
                refreshPreview()
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        depthIsRunning = false,
                        depthProgressText = "",
                        depthError = "Depth analysis cancelled.",
                    )
                }
            } catch (t: Throwable) {
                val msg = t.message ?: "Depth estimation failed (${t::class.java.simpleName})"
                _uiState.update {
                    it.copy(
                        depthIsRunning = false,
                        depthProgressText = "",
                        depthError = msg,
                        errorMessage = msg,
                    )
                }
            } finally {
                guideBitmap?.recycle()
            }
        }
    }

    fun cancelDepthEstimation() {
        activeDepthJob?.cancel()
        activeDepthJob = null
    }

    fun setBokehEnabled(enabled: Boolean) {
        if (enabled && _uiState.value.depthMapData == null) return
        _uiState.update {
            it.copy(
                bokehEnabled = enabled,
                bokehShowDepth = if (enabled) it.bokehShowDepth else false,
            )
        }
        refreshPreview()
    }

    fun setBokehAperture(value: Float) {
        _uiState.update { it.copy(bokehAperture = value.coerceIn(0f, 1f)) }
    }

    fun setBokehFocusDepth(value: Float) {
        _uiState.update { it.copy(bokehFocusDepth = value.coerceIn(0f, 1f), bokehFocusTapUv = null) }
    }

    fun setBokehHighlightBoost(value: Float) {
        _uiState.update { it.copy(bokehHighlightBoost = value.coerceIn(0f, 1f)) }
    }

    fun setBokehShowDepth(show: Boolean) {
        _uiState.update { it.copy(bokehShowDepth = show) }
        refreshPreview()
    }

    fun onPreviewTapToFocus(normX: Float, normY: Float) {
        val state = _uiState.value
        val depth = state.depthMapData ?: return
        if (!state.isDngActive || !state.bokehEnabled) return
        val sampledFocus = depth.sampleAtOrientedUv(normX, normY)
        _uiState.update {
            it.copy(
                bokehFocusDepth = sampledFocus,
                bokehFocusTapUv = normX.coerceIn(0f, 1f) to normY.coerceIn(0f, 1f),
            )
        }
        refreshPreview()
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
        activeModelDownloadJob?.cancel()
        activeRawNindJob?.cancel()
        activeDepthDownloadJob?.cancel()
        activeDepthJob?.cancel()
        McrawNativeReader.clearStagedCache(getApplication<Application>().cacheDir)
        glPreviewDispatcher.close()
        glPreviewExecutor.shutdown()
        glExportDispatcher.close()
        glExportExecutor.shutdown()
        super.onCleared()
    }
}
