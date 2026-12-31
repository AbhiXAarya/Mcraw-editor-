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
import java.util.zip.ZipInputStream

sealed class RawNindModelStatus {
    data object Missing : RawNindModelStatus()
    data class Installed(
        val file: File,
        val sizeBytes: Long,
        val sourceLabel: String,
    ) : RawNindModelStatus() {
        val sizeMb: Float get() = sizeBytes / (1024f * 1024f)
    }
}

data class ModelDownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val sourceLabel: String,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Manages local storage, official downloading, and manual `.onnx` / `.dtmodel` import
 * for Darktable's open-source RawNIND UtNet2 Bayer RAW denoiser (`model_bayer.onnx`, GPL-3.0).
 *
 * No weights are fabricated or stubbed: the user either downloads the real model weights
 * from Hugging Face / darktable-ai releases or imports their own local `.onnx` / `.dtmodel` file.
 */
object RawNindModelStore {
    private const val MODEL_DIR_NAME = "models"
    private const val MODEL_FILE_NAME = "rawnind_model_bayer.onnx"
    private const val META_FILE_NAME = "rawnind_model_source.txt"
    private const val MIN_VALID_BYTES = 1L * 1024L * 1024L // Sanity floor (real model is ~31.1 MB)
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 6

    private data class RemoteSource(
        val label: String,
        val url: String,
        val isZipDtModel: Boolean,
        val expectedBytesHint: Long,
    )

    private val REMOTE_SOURCES = listOf(
        RemoteSource(
            label = "RawNIND UtNet2 (Hugging Face mirror)",
            url = "https://huggingface.co/AyedaOk/rawlab-models/resolve/main/models/rawdenoise-nind/1.0/model_bayer.onnx",
            isZipDtModel = false,
            expectedBytesHint = 31_056_425L,
        ),
        RemoteSource(
            label = "darktable-ai denoise-nind.dtmodel",
            url = "https://github.com/darktable-org/darktable-ai/releases/latest/download/denoise-nind.dtmodel",
            isZipDtModel = true,
            expectedBytesHint = 52_500_000L,
        ),
    )

    fun modelFile(context: Context): File {
        val dir = File(context.filesDir, MODEL_DIR_NAME)
        return File(dir, MODEL_FILE_NAME)
    }

    private fun metaFile(context: Context): File {
        val dir = File(context.filesDir, MODEL_DIR_NAME)
        return File(dir, META_FILE_NAME)
    }

    fun getStatus(context: Context): RawNindModelStatus {
        val file = modelFile(context)
        if (!file.exists() || !file.isFile || file.length() < MIN_VALID_BYTES) {
            return RawNindModelStatus.Missing
        }
        val source = runCatching { metaFile(context).readText().trim() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "RawNIND UtNet2 (Bayer)"
        return RawNindModelStatus.Installed(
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

    /**
     * Downloads the official RawNIND `model_bayer.onnx` weights directly, falling back to
     * Darktable's official `denoise-nind.dtmodel` archive (and extracting `model_bayer.onnx`).
     */
    suspend fun downloadOfficialModel(
        context: Context,
        onProgress: (ModelDownloadProgress) -> Unit,
    ): RawNindModelStatus.Installed = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, MODEL_DIR_NAME).apply { mkdirs() }
        val target = modelFile(context)
        val tempDownload = File(dir, "$MODEL_FILE_NAME.download.part")
        val tempExtract = File(dir, "$MODEL_FILE_NAME.extract.part")
        var lastError: Throwable? = null

        for (source in REMOTE_SOURCES) {
            currentCoroutineContext().ensureActive()
            tempDownload.delete()
            tempExtract.delete()
            try {
                downloadUrlToFile(
                    urlString = source.url,
                    destFile = tempDownload,
                    sourceLabel = source.label,
                    expectedBytesHint = source.expectedBytesHint,
                    onProgress = onProgress,
                )
                currentCoroutineContext().ensureActive()

                val finalCandidate = if (source.isZipDtModel) {
                    extractBayerOnnxFromArchive(tempDownload, tempExtract)
                    tempDownload.delete()
                    tempExtract
                } else {
                    tempDownload
                }

                validateOnnxFile(finalCandidate)
                if (target.exists()) target.delete()
                check(finalCandidate.renameTo(target)) {
                    "Failed to save downloaded RawNIND model to app storage"
                }
                metaFile(context).writeText(source.label)
                return@withContext RawNindModelStatus.Installed(
                    file = target,
                    sizeBytes = target.length(),
                    sourceLabel = source.label,
                )
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                lastError = t
                tempDownload.delete()
                tempExtract.delete()
            }
        }

        throw IllegalStateException(
            "Unable to download RawNIND model (${lastError?.message ?: "network error"}). " +
                "You can also import model_bayer.onnx or denoise-nind.dtmodel manually.",
            lastError,
        )
    }

    /**
     * Imports a user-selected local `.onnx` file OR a Darktable `.dtmodel` (`.zip`) package.
     */
    suspend fun importFromUri(
        context: Context,
        resolver: ContentResolver,
        uri: Uri,
        displayName: String,
    ): RawNindModelStatus.Installed = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, MODEL_DIR_NAME).apply { mkdirs() }
        val target = modelFile(context)
        val tempRaw = File(dir, "$MODEL_FILE_NAME.import.part")
        val tempExtract = File(dir, "$MODEL_FILE_NAME.extract.part")
        tempRaw.delete()
        tempExtract.delete()

        try {
            resolver.openInputStream(uri)?.use { input ->
                copyStream(input, tempRaw)
            } ?: error("Unable to open selected model file")

            val looksLikeZip = isZipHeader(tempRaw) ||
                displayName.lowercase().endsWith(".dtmodel") ||
                displayName.lowercase().endsWith(".zip")

            val candidate = if (looksLikeZip) {
                extractBayerOnnxFromArchive(tempRaw, tempExtract)
                tempRaw.delete()
                tempExtract
            } else {
                tempRaw
            }

            validateOnnxFile(candidate)
            if (target.exists()) target.delete()
            check(candidate.renameTo(target)) { "Failed to store imported ONNX model" }
            val label = displayName.ifBlank { "Imported ONNX" }
            metaFile(context).writeText(label)

            RawNindModelStatus.Installed(
                file = target,
                sizeBytes = target.length(),
                sourceLabel = label,
            )
        } finally {
            if (tempRaw.exists() && tempRaw != target) tempRaw.delete()
            if (tempExtract.exists() && tempExtract != target) tempExtract.delete()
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
                    val buf = ByteArray(64 * 1024)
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

    private fun extractBayerOnnxFromArchive(archiveFile: File, destOnnx: File) {
        var found = false
        ZipInputStream(archiveFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name.lowercase()
                if (!entry.isDirectory && name.endsWith(".onnx") &&
                    (name.contains("bayer") || !name.contains("linear"))
                ) {
                    copyStream(zis, destOnnx)
                    found = true
                    if (name.contains("model_bayer.onnx")) break
                }
                zis.closeEntry()
            }
        }
        check(found && destOnnx.exists() && destOnnx.length() >= MIN_VALID_BYTES) {
            "No Bayer ONNX model (model_bayer.onnx) found inside the selected archive"
        }
    }

    private fun copyStream(input: InputStream, dest: File) {
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                out.write(buf, 0, read)
            }
            out.flush()
        }
    }

    private fun isZipHeader(file: File): Boolean {
        if (file.length() < 4) return false
        val header = ByteArray(4)
        file.inputStream().use { it.read(header) }
        return header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (header[2] == 0x03.toByte() || header[2] == 0x05.toByte())
    }

    private fun validateOnnxFile(file: File) {
        require(file.exists() && file.length() >= MIN_VALID_BYTES) {
            "Model file is too small (${file.length() / 1024} KB). Expected RawNIND model_bayer.onnx (~31 MB)."
        }
        require(!isZipHeader(file)) {
            "Expected an extracted .onnx model, not a zip archive."
        }
    }
}
