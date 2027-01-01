package com.example.pipeline

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

sealed class DepthModelStatus {
    data object Missing : DepthModelStatus()
    data class Installed(
        val file: File,
        val sizeBytes: Long,
        val sourceLabel: String,
    ) : DepthModelStatus() {
        val sizeMb: Float get() = sizeBytes / (1024f * 1024f)
    }
}

/**
 * Manages the single flagship monocular depth model optimized for 8 GB ARM64 editing phones
 * (such as the Vivo T3 5G / Dimensity 7200):
 *
 *  - **Depth Anything V3 Mono Large (`DA3MONO-LARGE`, ViT-L/14, 0.35B)**
 *    from `Jens-Duttke/Depth-Anything-3-MONO-ONNX` (`q4f16`, Opset 21, **~336 MB**, **Apache-2.0**).
 *  - Features baked-in sky segmentation (skies snap cleanly to `0.0` far depth),
 *    single-tensor disparity output, and native `728×728` HD preset resolution.
 *
 * Users can also manually import a compatible `.onnx` depth model file if desired.
 */
object DepthAnythingModelStore {
    const val MODEL_FILE_NAME = "da_v3_mono_large_q4f16.onnx"
    const val MODEL_DISPLAY_NAME = "Depth Anything V3 Mono Large"
    const val MODEL_SIZE_LABEL = "~336 MB · 4-bit/FP16"
    const val MODEL_EXPECTED_BYTES = 336_000_000L
    const val MODEL_LICENSE_NOTE = "Apache-2.0 · Baked sky mask · 728px HD · Tuned for 8 GB RAM"

    private const val MODEL_DIR_NAME = "models"
    private const val META_FILE_NAME = "da_v3_mono_large_source.txt"
    private const val MIN_VALID_BYTES = 10L * 1024L * 1024L
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 90_000
    private const val MAX_REDIRECTS = 6

    private data class RemoteSource(
        val label: String,
        val url: String,
        val expectedBytesHint: Long,
    )

    private val REMOTE_SOURCES = listOf(
        RemoteSource(
            label = "DA3 Mono Large (q4f16 · 336 MB)",
            url = "https://huggingface.co/Jens-Duttke/Depth-Anything-3-MONO-ONNX/resolve/main/da-v3-mono-large_q4f16_opset21_optimized.onnx",
            expectedBytesHint = MODEL_EXPECTED_BYTES,
        ),
        RemoteSource(
            label = "DA3 Mono Large (FP16 · 656 MB fallback)",
            url = "https://huggingface.co/Jens-Duttke/Depth-Anything-3-MONO-ONNX/resolve/main/da-v3-mono-large_fp16_opset21_optimized.onnx",
            expectedBytesHint = 656_000_000L,
        ),
    )

    private fun modelDir(context: Context): File = File(context.filesDir, MODEL_DIR_NAME)

    fun modelFile(context: Context): File = File(modelDir(context), MODEL_FILE_NAME)

    private fun metaFile(context: Context): File = File(modelDir(context), META_FILE_NAME)

    /** Removes older multi-tier Depth Anything V2 files if present so only one best model stays on disk. */
    fun cleanupLegacyTierModels(context: Context) {
        val dir = modelDir(context)
        if (!dir.exists()) return
        listOf(
            "depth_anything_v2_small.onnx",
            "depth_anything_v2_small_source.txt",
            "depth_anything_v2_base.onnx",
            "depth_anything_v2_base_source.txt",
            "depth_anything_v2_large.onnx",
            "depth_anything_v2_large_source.txt",
        ).forEach { legacy ->
            val f = File(dir, legacy)
            if (f.exists()) runCatching { f.delete() }
        }
    }

    fun getStatus(context: Context): DepthModelStatus {
        val file = modelFile(context)
        if (!file.exists() || !file.isFile || file.length() < MIN_VALID_BYTES) {
            return DepthModelStatus.Missing
        }
        val source = runCatching { metaFile(context).readText().trim() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: MODEL_DISPLAY_NAME
        return DepthModelStatus.Installed(
            file = file,
            sizeBytes = file.length(),
            sourceLabel = source,
        )
    }

    fun deleteModel(context: Context): Boolean {
        val f = modelFile(context)
        val m = metaFile(context)
        if (m.exists()) m.delete()
        return !f.exists() || f.delete()
    }

    suspend fun downloadOfficialModel(
        context: Context,
        onProgress: (ModelDownloadProgress) -> Unit,
    ): DepthModelStatus.Installed = withContext(Dispatchers.IO) {
        cleanupLegacyTierModels(context)
        val dir = modelDir(context).apply { mkdirs() }
        val target = modelFile(context)
        val tempDownload = File(dir, "$MODEL_FILE_NAME.download.part")
        var lastError: Throwable? = null

        for (source in REMOTE_SOURCES) {
            currentCoroutineContext().ensureActive()
            tempDownload.delete()
            try {
                downloadUrlToFile(
                    urlString = source.url,
                    destFile = tempDownload,
                    sourceLabel = source.label,
                    expectedBytesHint = source.expectedBytesHint,
                    onProgress = onProgress,
                )
                currentCoroutineContext().ensureActive()
                validateOnnxFile(tempDownload)
                if (target.exists()) target.delete()
                check(tempDownload.renameTo(target)) {
                    "Failed to save downloaded $MODEL_DISPLAY_NAME model to app storage"
                }
                metaFile(context).writeText(source.label)
                return@withContext DepthModelStatus.Installed(
                    file = target,
                    sizeBytes = target.length(),
                    sourceLabel = source.label,
                )
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                lastError = t
                tempDownload.delete()
            }
        }

        throw IllegalStateException(
            "Unable to download $MODEL_DISPLAY_NAME (${lastError?.message ?: "network error"}). " +
                "You can also import the .onnx file manually.",
            lastError,
        )
    }

    suspend fun importFromUri(
        context: Context,
        resolver: ContentResolver,
        uri: Uri,
        displayName: String,
    ): DepthModelStatus.Installed = withContext(Dispatchers.IO) {
        cleanupLegacyTierModels(context)
        val dir = modelDir(context).apply { mkdirs() }
        val target = modelFile(context)
        val tempRaw = File(dir, "$MODEL_FILE_NAME.import.part")
        tempRaw.delete()

        try {
            resolver.openInputStream(uri)?.use { input ->
                copyStream(input, tempRaw)
            } ?: error("Unable to open selected ONNX depth model")

            validateOnnxFile(tempRaw)
            if (target.exists()) target.delete()
            check(tempRaw.renameTo(target)) { "Failed to store imported depth ONNX model" }
            val label = displayName.ifBlank { "Imported $MODEL_DISPLAY_NAME" }
            metaFile(context).writeText(label)

            DepthModelStatus.Installed(
                file = target,
                sizeBytes = target.length(),
                sourceLabel = label,
            )
        } finally {
            if (tempRaw.exists() && tempRaw != target) tempRaw.delete()
        }
    }

    private suspend fun downloadUrlToFile(
        urlString: String,
        destFile: File,
        sourceLabel: String,
        expectedBytesHint: Long,
        onProgress: (ModelDownloadProgress) -> Unit,
    ) {
        var currentUrl = urlString
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "RawCine-Android/1.0")
                }
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")
                        ?: error("Redirect missing Location header")
                    conn.disconnect()
                    redirects++
                    require(redirects <= MAX_REDIRECTS) { "Too many HTTP redirects" }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                require(code in 200..299) { "HTTP $code from $sourceLabel" }
                break
            }

            val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedBytesHint
            var downloaded = 0L
            var lastReportedAt = 0L
            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReportedAt >= 80L || downloaded >= total) {
                            lastReportedAt = now
                            onProgress(
                                ModelDownloadProgress(
                                    downloadedBytes = downloaded,
                                    totalBytes = maxOf(total, downloaded),
                                    sourceLabel = sourceLabel,
                                ),
                            )
                        }
                    }
                    output.flush()
                }
            }
            onProgress(
                ModelDownloadProgress(
                    downloadedBytes = downloaded,
                    totalBytes = downloaded,
                    sourceLabel = sourceLabel,
                ),
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun copyStream(input: InputStream, dest: File) {
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                out.write(buf, 0, read)
            }
            out.flush()
        }
    }

    private fun validateOnnxFile(file: File) {
        require(file.exists() && file.length() >= MIN_VALID_BYTES) {
            "Model file is too small (${file.length() / 1024} KB). Expected the $MODEL_DISPLAY_NAME ONNX file."
        }
        val header = ByteArray(4)
        file.inputStream().use { it.read(header) }
        val isZip = header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
        require(!isZip) { "Expected an extracted .onnx model file, not a zip archive." }
    }
}
