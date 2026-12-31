package com.example.pipeline

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri

data class LibraryClipItem(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val folderLabel: String = "",
    val isDng: Boolean = false,
)

/**
 * Zero-permission Storage Access Framework folder library backed by SharedPreferences.
 * Persists a single user-selected tree URI (via OpenDocumentTree + takePersistableUriPermission)
 * and enumerates all `.mcraw` clips inside it without requesting broad storage permissions.
 */
object McrawLibraryStore {
    private const val PREFS_NAME = "rawcine_library"
    private const val KEY_TREE_URI = "library_tree_uri"
    private const val KEY_FOLDER_NAME = "library_folder_name"
    private const val MAX_SCAN_DEPTH = 2
    private const val MAX_CLIPS = 500

    fun saveFolderUri(context: Context, treeUri: Uri): String {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
        }
        val label = queryFolderDisplayName(context, treeUri)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TREE_URI, treeUri.toString())
            .putString(KEY_FOLDER_NAME, label)
            .apply()
        return label
    }

    fun loadFolderUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null)
            ?: return null
        return runCatching { raw.toUri() }.getOrNull()
    }

    fun loadFolderName(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_FOLDER_NAME, null)

    fun clearFolder(context: Context) {
        val existing = loadFolderUri(context)
        if (existing != null) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    existing,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_TREE_URI)
            .remove(KEY_FOLDER_NAME)
            .apply()
    }

    fun scanMcrawClips(context: Context, treeUri: Uri): List<LibraryClipItem> {
        val rootDocId = runCatching {
            DocumentsContract.getTreeDocumentId(treeUri)
        }.getOrNull() ?: return emptyList()

        val results = ArrayList<LibraryClipItem>()
        scanDirectory(
            context = context,
            treeUri = treeUri,
            parentDocId = rootDocId,
            relativeFolder = "",
            depth = 0,
            out = results,
        )
        results.sortByDescending { it.lastModifiedMs }
        return results
    }

    private fun scanDirectory(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        relativeFolder: String,
        depth: Int,
        out: MutableList<LibraryClipItem>,
    ) {
        if (depth > MAX_SCAN_DEPTH || out.size >= MAX_CLIPS) return

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext() && out.size < MAX_CLIPS) {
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
                            out = out,
                        )
                    } else {
                        val lower = name.lowercase()
                        val isMcraw = lower.endsWith(".mcraw")
                        val isDng = lower.endsWith(".dng")
                        if (isMcraw || isDng) {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else -1L
                            val mod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                            out.add(
                                LibraryClipItem(
                                    uri = docUri,
                                    displayName = name,
                                    sizeBytes = size,
                                    lastModifiedMs = mod,
                                    folderLabel = relativeFolder,
                                    isDng = isDng,
                                )
                            )
                        }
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
