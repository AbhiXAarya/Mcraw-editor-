package com.example.pipeline

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.net.toUri
import java.io.File

data class FolderAssetItem(
    val uri: Uri,
    val displayName: String,
    val folderLabel: String = "",
    val isImportedCopy: Boolean = false,
) {
    /** Friendly chip label without the file extension. */
    val shortLabel: String
        get() = displayName.substringBeforeLast('.')
}

/**
 * Zero-permission Storage Access Framework folder library and multi-file importer for profile
 * assets (`.dcp` camera profiles and `.json` lens profiles for ISZ, aspect ratios, front/main cams).
 * Uses OpenDocumentTree / OpenMultipleDocuments + app-private filesDir with zero broad storage permissions.
 */
object ProfileLibraryStore {
    private const val PREFS_DCP = "rawcine_dcp_library"
    private const val PREFS_LENS = "rawcine_lens_library"
    private const val KEY_TREE_URI = "folder_tree_uri"
    private const val KEY_FOLDER_NAME = "folder_display_name"
    private const val DIR_IMPORTED_DCP = "imported_dcp"
    private const val DIR_IMPORTED_LENS = "imported_lens"
    private const val MAX_SCAN_DEPTH = 2
    private const val MAX_FILES = 200
    private const val MAX_IMPORT_BYTES = 16 * 1024 * 1024 // 16 MB safety guard per profile

    data class MultiImportResult(
        val imported: List<FolderAssetItem>,
        val failedNames: List<String>,
    )

    fun saveDcpFolder(context: Context, treeUri: Uri): String =
        saveFolder(context, PREFS_DCP, treeUri)

    fun loadDcpFolderUri(context: Context): Uri? =
        loadFolderUri(context, PREFS_DCP)

    fun loadDcpFolderName(context: Context): String? =
        loadFolderName(context, PREFS_DCP)

    fun clearDcpFolder(context: Context) =
        clearFolder(context, PREFS_DCP)

    fun scanDcpFiles(context: Context, treeUri: Uri): List<FolderAssetItem> =
        scanByExtension(context, treeUri, ".dcp")

    fun saveImportedDcpFiles(context: Context, uris: List<Uri>): MultiImportResult {
        val dir = ensureImportDir(context, DIR_IMPORTED_DCP)
        val imported = ArrayList<FolderAssetItem>()
        val failed = ArrayList<String>()

        for (uri in uris) {
            val rawName = querySingleDisplayName(context, uri) ?: "profile.dcp"
            val result = runCatching {
                val bytes = readLimitedBytes(context, uri, MAX_IMPORT_BYTES)
                // Validate binary DNG DCP structure before saving
                DcpProfileParser.parseBytes(bytes, rawName)
                val targetFile = writeUniqueFile(dir, rawName, ".dcp", bytes)
                FolderAssetItem(
                    uri = Uri.fromFile(targetFile),
                    displayName = targetFile.name,
                    folderLabel = "Imported",
                    isImportedCopy = true,
                )
            }
            result.onSuccess { imported.add(it) }
                .onFailure { failed.add(rawName) }
        }
        return MultiImportResult(imported = imported, failedNames = failed)
    }

    fun listImportedDcpFiles(context: Context): List<FolderAssetItem> =
        listImportedFiles(context, DIR_IMPORTED_DCP, ".dcp")

    fun removeImportedDcpFile(context: Context, uri: Uri): Boolean =
        removeImportedFile(context, DIR_IMPORTED_DCP, uri)

    fun saveLensFolder(context: Context, treeUri: Uri): String =
        saveFolder(context, PREFS_LENS, treeUri)

    fun loadLensFolderUri(context: Context): Uri? =
        loadFolderUri(context, PREFS_LENS)

    fun loadLensFolderName(context: Context): String? =
        loadFolderName(context, PREFS_LENS)

    fun clearLensFolder(context: Context) =
        clearFolder(context, PREFS_LENS)

    fun scanLensJsonFiles(context: Context, treeUri: Uri): List<FolderAssetItem> =
        scanByExtension(context, treeUri, ".json")

    fun saveImportedLensFiles(context: Context, uris: List<Uri>): MultiImportResult {
        val dir = ensureImportDir(context, DIR_IMPORTED_LENS)
        val imported = ArrayList<FolderAssetItem>()
        val failed = ArrayList<String>()

        for (uri in uris) {
            val rawName = querySingleDisplayName(context, uri) ?: "lens_profile.json"
            val result = runCatching {
                val bytes = readLimitedBytes(context, uri, MAX_IMPORT_BYTES)
                val jsonText = bytes.toString(Charsets.UTF_8)
                // Validate Gyroflow / OpenCV lens profile JSON before saving
                DeviceProfileStore.parseJsonString(jsonText, fallbackName = rawName.substringBeforeLast('.'))
                val targetFile = writeUniqueFile(dir, rawName, ".json", bytes)
                FolderAssetItem(
                    uri = Uri.fromFile(targetFile),
                    displayName = targetFile.name,
                    folderLabel = "Imported",
                    isImportedCopy = true,
                )
            }
            result.onSuccess { imported.add(it) }
                .onFailure { failed.add(rawName) }
        }
        return MultiImportResult(imported = imported, failedNames = failed)
    }

    fun listImportedLensFiles(context: Context): List<FolderAssetItem> =
        listImportedFiles(context, DIR_IMPORTED_LENS, ".json")

    fun removeImportedLensFile(context: Context, uri: Uri): Boolean =
        removeImportedFile(context, DIR_IMPORTED_LENS, uri)

    private fun ensureImportDir(context: Context, dirName: String): File =
        File(context.filesDir, dirName).apply { if (!exists()) mkdirs() }

    private fun listImportedFiles(context: Context, dirName: String, extension: String): List<FolderAssetItem> {
        val dir = File(context.filesDir, dirName)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val lowerExt = extension.lowercase()
        return dir.listFiles()
            ?.filter { it.isFile && it.name.lowercase().endsWith(lowerExt) }
            ?.sortedBy { it.name.lowercase() }
            ?.map { file ->
                FolderAssetItem(
                    uri = Uri.fromFile(file),
                    displayName = file.name,
                    folderLabel = "Imported",
                    isImportedCopy = true,
                )
            }
            ?: emptyList()
    }

    private fun removeImportedFile(context: Context, dirName: String, uri: Uri): Boolean {
        if (uri.scheme != "file") return false
        val path = uri.path ?: return false
        val dir = File(context.filesDir, dirName).canonicalFile
        val target = File(path).canonicalFile
        // Strict containment check so only files inside the app-private import folder can be deleted
        if (target.parentFile != dir) return false
        return target.exists() && target.delete()
    }

    private fun readLimitedBytes(context: Context, uri: Uri, maxBytes: Int): ByteArray {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val bytes = input.readBytes()
            require(bytes.isNotEmpty()) { "Empty file" }
            require(bytes.size <= maxBytes) { "File exceeds maximum size of ${maxBytes / (1024 * 1024)} MB" }
            return bytes
        } ?: throw IllegalStateException("Cannot open selected file")
    }

    private fun writeUniqueFile(dir: File, rawName: String, requiredExt: String, bytes: ByteArray): File {
        val sanitizedBase = rawName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .let { if (it.lowercase().endsWith(requiredExt)) it.dropLast(requiredExt.length) else it }
            .replace(Regex("[^A-Za-z0-9._()\\- ]"), "_")
            .trim()
            .trim('.')
            .ifBlank { "profile" }
            .take(80)

        var candidate = File(dir, "$sanitizedBase$requiredExt")
        var suffix = 2
        while (candidate.exists()) {
            // If exact duplicate content exists, reuse it instead of cluttering the list
            val existingBytes = runCatching { candidate.readBytes() }.getOrNull()
            if (existingBytes != null && existingBytes.contentEquals(bytes)) {
                return candidate
            }
            candidate = File(dir, "${sanitizedBase}_$suffix$requiredExt")
            suffix++
        }
        candidate.writeBytes(bytes)
        return candidate
    }

    private fun querySingleDisplayName(context: Context, uri: Uri): String? =
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    private fun saveFolder(context: Context, prefsName: String, treeUri: Uri): String {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
        }
        val label = queryFolderDisplayName(context, treeUri)
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TREE_URI, treeUri.toString())
            .putString(KEY_FOLDER_NAME, label)
            .apply()
        return label
    }

    private fun loadFolderUri(context: Context, prefsName: String): Uri? {
        val raw = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null)
            ?: return null
        return runCatching { raw.toUri() }.getOrNull()
    }

    private fun loadFolderName(context: Context, prefsName: String): String? =
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString(KEY_FOLDER_NAME, null)

    private fun clearFolder(context: Context, prefsName: String) {
        val existing = loadFolderUri(context, prefsName)
        if (existing != null) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    existing,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_TREE_URI)
            .remove(KEY_FOLDER_NAME)
            .apply()
    }

    private fun scanByExtension(
        context: Context,
        treeUri: Uri,
        extension: String,
    ): List<FolderAssetItem> {
        val rootDocId = runCatching {
            DocumentsContract.getTreeDocumentId(treeUri)
        }.getOrNull() ?: return emptyList()

        val results = ArrayList<FolderAssetItem>()
        scanDirectory(
            context = context,
            treeUri = treeUri,
            parentDocId = rootDocId,
            relativeFolder = "",
            depth = 0,
            extension = extension.lowercase(),
            out = results,
        )
        results.sortBy { it.displayName.lowercase() }
        return results
    }

    private fun scanDirectory(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        relativeFolder: String,
        depth: Int,
        extension: String,
        out: MutableList<FolderAssetItem>,
    ) {
        if (depth > MAX_SCAN_DEPTH || out.size >= MAX_FILES) return

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )

        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)

                while (cursor.moveToNext() && out.size < MAX_FILES) {
                    val docId = cursor.getString(idIdx) ?: continue
                    val name = cursor.getString(nameIdx) ?: continue
                    if (name.startsWith(".")) continue
                    val mime = cursor.getString(mimeIdx) ?: ""

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val nextFolder = if (relativeFolder.isEmpty()) name else "$relativeFolder/$name"
                        scanDirectory(
                            context = context,
                            treeUri = treeUri,
                            parentDocId = docId,
                            relativeFolder = nextFolder,
                            depth = depth + 1,
                            extension = extension,
                            out = out,
                        )
                    } else if (name.lowercase().endsWith(extension)) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        out.add(
                            FolderAssetItem(
                                uri = docUri,
                                displayName = name,
                                folderLabel = relativeFolder,
                            )
                        )
                    }
                }
            }
        }
    }

    private fun queryFolderDisplayName(context: Context, treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (docId != null) {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val queried = runCatching {
                context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
                }
            }.getOrNull()
            if (!queried.isNullOrBlank()) return queried

            val tail = docId.substringAfterLast(':').substringAfterLast('/')
            if (tail.isNotBlank()) return tail
        }
        return treeUri.lastPathSegment?.substringAfterLast('/') ?: "Selected Folder"
    }
}
