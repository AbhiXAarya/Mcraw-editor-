package com.example.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.encoder.EncoderCapability
import com.example.encoder.ExportProgress
import com.example.encoder.ExportRequest
import com.example.encoder.ExportSummary
import com.example.encoder.HevcVideoEncoder
import com.example.nativebridge.GyroflowNativeEngine
import com.example.nativebridge.McrawContainerInfo
import com.example.nativebridge.McrawException
import com.example.nativebridge.McrawNativeReader
import com.example.pipeline.CubeLut3D
import com.example.pipeline.CubeLutParser
import com.example.pipeline.DcpProfile
import com.example.pipeline.DcpProfileParser
import com.example.pipeline.DefaultDcpStore
import com.example.pipeline.DeviceProfile
import com.example.pipeline.DeviceProfileStore
import com.example.pipeline.GcsvGyroData
import com.example.pipeline.GcsvParser
import com.example.pipeline.LogCurve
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

data class SelectedClip(
    val uri: Uri,
    val displayName: String,
    val info: McrawContainerInfo?,
    val probeError: String? = null,
)

data class MainUiState(
    val selectedClip: SelectedClip? = null,
    val isInspectingClip: Boolean = false,
    val targetGamut: TargetGamut = TargetGamut.ARRI_WIDE_GAMUT_3,
    val logCurve: LogCurve = LogCurve.ARRI_LOG_C3,
    val highlightRecoveryEnabled: Boolean = true,
    val highlightRecoveryStrength: Float = 0.85f,
    val denoiseEnabled: Boolean = true,
    val denoiseStrength: Float = 0.45f,
    val stabilizationEnabled: Boolean = true,
    val smoothness: Float = 0.55f,
    val dcpProfile: DcpProfile? = null,
    val defaultDcpProfile: DcpProfile? = null,
    val isLoadingDcp: Boolean = false,
    val isLoadingDefaultDcp: Boolean = false,
    val isSettingsOpen: Boolean = false,
    val cubeLut: CubeLut3D? = null,
    val isLoadingLut: Boolean = false,
    val lutIntensity: Float = 1.0f,
    val externalGcsv: GcsvGyroData? = null,
    val isLoadingGcsv: Boolean = false,
    val deviceProfile: DeviceProfile? = null,
    val isLoadingDeviceProfile: Boolean = false,
    val isExporting: Boolean = false,
    val exportProgress: ExportProgress? = null,
    val lastSummary: ExportSummary? = null,
    val errorMessage: String? = null,
    val encoderCapability: EncoderCapability? = null,
    val isDecoderLinked: Boolean = false,
    val gyroBackendName: String = "native_so3",
) {
    /** True when the active DCP profile matches the saved default profile from Settings. */
    val isUsingDefaultDcp: Boolean
        get() = dcpProfile != null && defaultDcpProfile != null && dcpProfile === defaultDcpProfile

    /** True when a loaded clip contains embedded MotionCam v6 gyro metadata. */
    val hasEmbeddedV6Gyro: Boolean
        get() = selectedClip?.info != null && selectedClip.info.gyroSampleCount > 0

    /** True only when a clip has loaded and contains no embedded MotionCam v6 gyro samples. */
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
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    // Dedicated single-threaded dispatcher so EGLContext remains pinned to one OS thread
    private val glExportExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RawCineGlExport").apply { isDaemon = true }
    }
    private val glExportDispatcher = glExportExecutor.asCoroutineDispatcher()

    private var activeExportJob: Job? = null

    init {
        probeSystemCapabilities()
        val savedProfile = DeviceProfileStore.loadLastProfile(application)
        if (savedProfile != null) {
            _uiState.update { it.copy(deviceProfile = savedProfile) }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val savedDcp = DefaultDcpStore.loadDefault(application)
            if (savedDcp != null) {
                _uiState.update { current ->
                    current.copy(
                        defaultDcpProfile = savedDcp,
                        dcpProfile = current.dcpProfile ?: savedDcp,
                    )
                }
            }
        }
    }

    private fun probeSystemCapabilities() {
        viewModelScope.launch(Dispatchers.Default) {
            val encoderCap = runCatching { HevcVideoEncoder.queryBestHevcEncoder() }.getOrNull()
            val decoderLinked = runCatching {
                McrawNativeReader().use { it.isDecoderLinked }
            }.getOrDefault(false)
            val gyroBackend = runCatching {
                GyroflowNativeEngine().use { it.backendName }
            }.getOrDefault("native_so3")

            _uiState.update {
                it.copy(
                    encoderCapability = encoderCap,
                    isDecoderLinked = decoderLinked,
                    gyroBackendName = gyroBackend,
                )
            }
        }
    }

    fun onClipSelected(uri: Uri) {
        val context = getApplication<Application>()
        val displayName = queryDisplayName(context, uri) ?: "clip.mcraw"

        _uiState.update {
            it.copy(
                selectedClip = SelectedClip(uri = uri, displayName = displayName, info = null),
                isInspectingClip = true,
                dcpProfile = it.defaultDcpProfile,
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
                        reader.open(context.contentResolver, uri)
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
                        errorMessage = message,
                    )
                }
            }
        }
    }

    fun selectGamut(gamut: TargetGamut) {
        _uiState.update { it.copy(targetGamut = gamut, errorMessage = null) }
    }

    fun selectLogCurve(curve: LogCurve) {
        _uiState.update { it.copy(logCurve = curve, errorMessage = null) }
    }

    fun setHighlightRecoveryEnabled(enabled: Boolean) {
        _uiState.update { it.copy(highlightRecoveryEnabled = enabled) }
    }

    fun setHighlightRecoveryStrength(strength: Float) {
        _uiState.update { it.copy(highlightRecoveryStrength = strength.coerceIn(0f, 1f)) }
    }

    fun setDenoiseEnabled(enabled: Boolean) {
        _uiState.update { it.copy(denoiseEnabled = enabled) }
    }

    fun setDenoiseStrength(strength: Float) {
        _uiState.update { it.copy(denoiseStrength = strength.coerceIn(0f, 1f)) }
    }

    fun setStabilizationEnabled(enabled: Boolean) {
        _uiState.update { it.copy(stabilizationEnabled = enabled) }
    }

    fun setSmoothness(value: Float) {
        _uiState.update { it.copy(smoothness = value.coerceIn(0f, 1f)) }
    }

    fun onDcpSelected(uri: Uri) {
        val context = getApplication<Application>()
        _uiState.update { it.copy(isLoadingDcp = true, errorMessage = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DcpProfileParser.parse(context.contentResolver, uri) }
            }
            result.onSuccess { profile ->
                _uiState.update {
                    it.copy(dcpProfile = profile, isLoadingDcp = false, errorMessage = null)
                }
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
        _uiState.update { it.copy(dcpProfile = null) }
    }

    fun applyDefaultDcp() {
        _uiState.update { it.copy(dcpProfile = it.defaultDcpProfile) }
    }

    fun openSettings() {
        _uiState.update { it.copy(isSettingsOpen = true) }
    }

    fun closeSettings() {
        _uiState.update { it.copy(isSettingsOpen = false) }
    }

    fun onDefaultDcpSelected(uri: Uri) {
        val context = getApplication<Application>()
        _uiState.update { it.copy(isLoadingDefaultDcp = true, errorMessage = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    DefaultDcpStore.saveDefault(context, context.contentResolver, uri)
                }
            }
            result.onSuccess { profile ->
                _uiState.update {
                    it.copy(
                        defaultDcpProfile = profile,
                        dcpProfile = profile,
                        isLoadingDefaultDcp = false,
                        errorMessage = null,
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoadingDefaultDcp = false,
                        errorMessage = err.message ?: "Failed to save default .dcp profile",
                    )
                }
            }
        }
    }

    fun clearDefaultDcp() {
        DefaultDcpStore.clearDefault(getApplication())
        _uiState.update { current ->
            current.copy(
                defaultDcpProfile = null,
                dcpProfile = if (current.dcpProfile === current.defaultDcpProfile) null else current.dcpProfile,
            )
        }
    }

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
    }

    fun setLutIntensity(value: Float) {
        _uiState.update { it.copy(lutIntensity = value.coerceIn(0f, 1f)) }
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
                        errorMessage = err.message ?: "Failed to parse .gcsv gyro file",
                    )
                }
            }
        }
    }

    fun onDeviceProfileSelected(uri: Uri) {
        val context = getApplication<Application>()
        _uiState.update { it.copy(isLoadingDeviceProfile = true, errorMessage = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val profile = DeviceProfileStore.parse(context.contentResolver, uri)
                    DeviceProfileStore.saveLastProfile(context, profile)
                    profile
                }
            }
            result.onSuccess { profile ->
                _uiState.update {
                    it.copy(
                        deviceProfile = profile,
                        isLoadingDeviceProfile = false,
                        errorMessage = null,
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoadingDeviceProfile = false,
                        errorMessage = err.message ?: "Failed to parse device .json profile",
                    )
                }
            }
        }
    }

    fun clearDeviceProfile() {
        DeviceProfileStore.clearLastProfile(getApplication())
        _uiState.update { it.copy(deviceProfile = null) }
    }

    fun suggestedOutputFilename(): String {
        val state = _uiState.value
        val base = state.selectedClip?.displayName
            ?.substringBeforeLast('.')
            ?.replace(Regex("[^A-Za-z0-9_-]"), "_")
            ?: "rawcine_export"
        return "${base}_${state.targetGamut.shortLabel}_${state.logCurve.shortLabel}_10bit.mp4"
    }

    fun startExport(outputUri: Uri) {
        val state = _uiState.value
        val clip = state.selectedClip ?: return
        if (clip.info == null || state.isExporting) return

        val request = ExportRequest(
            inputUri = clip.uri,
            outputUri = outputUri,
            targetGamut = state.targetGamut,
            logCurve = state.logCurve,
            highlightRecoveryEnabled = state.highlightRecoveryEnabled,
            highlightRecoveryStrength = state.highlightRecoveryStrength,
            denoiseEnabled = state.denoiseEnabled,
            denoiseStrength = state.denoiseStrength,
            stabilizationEnabled = state.stabilizationEnabled,
            smoothness = state.smoothness,
            dcpProfile = state.dcpProfile,
            cubeLut = state.cubeLut,
            lutIntensity = state.lutIntensity,
            externalGyroData = if (state.isMissingEmbeddedGyro) state.externalGcsv else null,
            deviceProfile = if (state.isMissingEmbeddedGyro) state.deviceProfile else null,
        )

        _uiState.update {
            it.copy(
                isExporting = true,
                lastSummary = null,
                errorMessage = null,
                exportProgress = null,
            )
        }

        activeExportJob = viewModelScope.launch {
            try {
                val summary = withContext(glExportDispatcher) {
                    HevcVideoEncoder.exportMcrawToHevc(
                        context = getApplication(),
                        request = request,
                        onProgress = { progress ->
                            _uiState.update { current ->
                                current.copy(exportProgress = progress)
                            }
                        },
                    )
                }
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        lastSummary = summary,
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
        glExportDispatcher.close()
        glExportExecutor.shutdown()
        super.onCleared()
    }
}
