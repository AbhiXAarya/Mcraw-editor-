package com.example.pipeline

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri

data class FolderAssetItem(
    val uri: Uri,
    val displayName: String,
    val folderLabel: String = "",
) {
    /** Friendly chip label without the file extension. */
    val shortLabel: String
        get() = displayName.substringBeforeLast('.')
}

/**
 * Zero-permission Storage Access Framework folder libraries for:
 *  - Export Output Folder (writable destination for rendered 10-bit HEVC MP4 files)
 *  - DCP Profiles Folder (`.dcp` files selectable per clip inside the editor)
 *  - Lens Profiles Folder (`.json` files for ISZ, aspect ratios, front/main cams)
 * Uses OpenDocumentTree + takePersistableUriPermission with zero broad storage permissions.
 */
object ProfileLibraryStore {
    private const val PREFS_DCP = "rawcine_dcp_library"
    private const val PREFS_LENS = "rawcine_lens_library"
    private const val PREFS_EXPORT = "rawcine_export_folder"
    private const val KEY_TREE_URI = "folder_tree_uri"
    private const val KEY_FOLDER_NAME = "folder_display_name"
    private const val MAX_SCAN_DEPTH = 2
    private const val MAX_FILES = 200

    // --- Export Output Folder (read + write) ---

    fun saveExportFolder(context: Context, treeUri: Uri): String =
        saveFolder(
            context = context,
            prefsName = PREFS_EXPORT,
            treeUri = treeUri,
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )

    fun loadExportFolderUri(context: Context): Uri? =
        loadFolderUri(context, PREFS_EXPORT)

    fun loadExportFolderName(context: Context): String? =
        loadFolderName(context, PREFS_EXPORT)

    fun clearExportFolder(context: Context) =
        clearFolder(
            context = context,
            prefsName = PREFS_EXPORT,
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )

    /**
     * Creates a new MP4 document directly inside the configured Export Output Folder.
     * Returns null if no folder is set, permission was revoked, or creation fails,
     * so callers can cleanly fall back to the SAF CreateDocument picker.
     */
    fun createExportFileUri(
        context: Context,
        displayName: String,
        mimeType: String = "video/mp4",
    ): Uri? {
        val treeUri = loadExportFolderUri(context) ?: return null
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val safeName = displayName
                .replace(Regex("[/\\\\:*?\"<>|]"), "_")
                .ifBlank { "rawcine_export_10bit.mp4" }
            DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                mimeType,
                safeName,
            )
        }.getOrNull()
    }

    // --- DCP Profiles Folder (read-only) ---

    fun saveDcpFolder(context: Context, treeUri: Uri): String =
        saveFolder(context, PREFS_DCP, treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun loadDcpFolderUri(context: Context): Uri? =
        loadFolderUri(context, PREFS_DCP)

    fun loadDcpFolderName(context: Context): String? =
        loadFolderName(context, PREFS_DCP)

    fun clearDcpFolder(context: Context) =
        clearFolder(context, PREFS_DCP, Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun scanDcpFiles(context: Context, treeUri: Uri): List<FolderAssetItem> =
        scanByExtension(context, treeUri, ".dcp")

    // --- Lens Profiles Folder (.json, read-only) ---

    fun saveLensFolder(context: Context, treeUri: Uri): String =
        saveFolder(context, PREFS_LENS, treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun loadLensFolderUri(context: Context): Uri? =
        loadFolderUri(context, PREFS_LENS)

    fun loadLensFolderName(context: Context): String? =
        loadFolderName(context, PREFS_LENS)

    fun clearLensFolder(context: Context) =
        clearFolder(context, PREFS_LENS, Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun scanLensJsonFiles(context: Context, treeUri: Uri): List<FolderAssetItem> =
        scanByExtension(context, treeUri, ".json")

    // --- Internal SAF Helpers ---

    private fun saveFolder(context: Context, prefsName: String, treeUri: Uri, flags: Int): String {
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

    private fun clearFolder(context: Context, prefsName: String, flags: Int) {
        val existing = loadFolderUri(context, prefsName)
        if (existing != null) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(existing, flags)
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
