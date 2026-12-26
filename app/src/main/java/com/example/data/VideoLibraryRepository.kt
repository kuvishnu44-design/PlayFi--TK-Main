package com.example.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.VideoPlaylist
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists PlayFi Video Library state (recent access order, favorite video IDs,
 * ordered video playlists, and Storage Access Framework external folder URI).
 * Uses zero-permission Android APIs (SAF & Photo Picker) for Play compliance on Android 10+.
 */
class VideoLibraryRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadRecentOrder(): List<String> {
        val raw = prefs.getString(KEY_RECENT_ORDER, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.getString(it) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun saveRecentOrder(ids: List<String>) {
        val arr = JSONArray()
        ids.distinct().forEach { arr.put(it) }
        prefs.edit().putString(KEY_RECENT_ORDER, arr.toString()).apply()
    }

    fun loadFavoriteIds(): Set<String>? {
        val raw = prefs.getString(KEY_FAVORITE_IDS, null) ?: return null
        return try {
            val arr = JSONArray(raw)
            buildSet {
                for (i in 0 until arr.length()) add(arr.getString(i))
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun saveFavoriteIds(ids: Set<String>) {
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        prefs.edit().putString(KEY_FAVORITE_IDS, arr.toString()).apply()
    }

    fun loadDeletedIds(): Set<String> {
        val raw = prefs.getString(KEY_DELETED_IDS, null) ?: return emptySet()
        return try {
            val arr = JSONArray(raw)
            buildSet {
                for (i in 0 until arr.length()) add(arr.getString(i))
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    fun saveDeletedIds(ids: Set<String>) {
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        prefs.edit().putString(KEY_DELETED_IDS, arr.toString()).apply()
    }

    fun loadPlaylists(): List<VideoPlaylist> {
        val raw = prefs.getString(KEY_PLAYLISTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val idsJson = obj.optJSONArray("videoIds") ?: JSONArray()
                    val videoIds = List(idsJson.length()) { idx -> idsJson.getString(idx) }
                    add(
                        VideoPlaylist(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            videoIds = videoIds,
                        ),
                    )
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun savePlaylists(playlists: List<VideoPlaylist>) {
        val arr = JSONArray()
        playlists.forEach { playlist ->
            val obj = JSONObject()
            obj.put("id", playlist.id)
            obj.put("name", playlist.name)
            val idsJson = JSONArray()
            playlist.videoIds.forEach { idsJson.put(it) }
            obj.put("videoIds", idsJson)
            arr.put(obj)
        }
        prefs.edit().putString(KEY_PLAYLISTS, arr.toString()).apply()
    }

    fun loadExternalTreeUri(): Pair<String?, String?> {
        return prefs.getString(KEY_EXTERNAL_URI, null) to prefs.getString(KEY_EXTERNAL_LABEL, null)
    }

    fun saveExternalTreeUri(uriString: String?, label: String?) {
        prefs.edit()
            .putString(KEY_EXTERNAL_URI, uriString)
            .putString(KEY_EXTERNAL_LABEL, label)
            .apply()
    }

    /**
     * Checks whether Android reports a secondary/removable external storage volume (SD card or USB)
     * without requiring broad storage permissions.
     */
    fun hasRemovableExternalVolume(): Boolean =
        DeviceMediaScanner.detectRemovableVolumes(context).isNotEmpty()

    /**
     * Scans a user-granted Storage Access Framework directory tree (SD card / USB / external folder)
     * recursively up to 3 levels for playable video files. Returns empty if unmounted or inaccessible.
     */
    fun scanExternalSafFolder(treeUri: Uri, rootFolderLabel: String): List<MediaItem> {
        if (DeviceMediaScanner.isInternalPrimaryTreeUri(treeUri)) return emptyList()
        if (!DeviceMediaScanner.isSafTreeAccessible(context, treeUri)) return emptyList()
        val volumeId = DeviceMediaScanner.extractDocumentVolumeId(treeUri)?.lowercase() ?: "external"
        val results = mutableListOf<MediaItem>()
        try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            scanDirectory(treeUri, rootDocId, rootFolderLabel, volumeId, rootFolderLabel, 0, results)
        } catch (_: Throwable) {
            // Permission may have been revoked or URI unavailable
        }
        return DeviceMediaScanner.sortByRecentTimestamp(DeviceMediaScanner.deduplicateMedia(results))
    }

    private fun scanDirectory(
        treeUri: Uri,
        documentId: String,
        folderName: String,
        volumeId: String,
        volumeLabel: String,
        depth: Int,
        out: MutableList<MediaItem>,
    ) {
        if (depth > 3 || out.size >= 250) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            while (cursor.moveToNext() && out.size < 250) {
                val docId = if (idCol >= 0) cursor.getString(idCol) ?: continue else continue
                val name = if (nameCol >= 0) cursor.getString(nameCol) ?: "Video" else "Video"
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol) ?: "" else ""
                val sizeBytes = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val modified = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L

                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    scanDirectory(treeUri, docId, name, volumeId, volumeLabel, depth + 1, out)
                } else {
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    if (MediaMetadataHelper.isVideoCandidate(context, docUri, name, mime)) {
                        val item = MediaMetadataHelper.extractMediaItem(
                            context = context,
                            uri = docUri,
                            id = "ext_${docUri.hashCode().toUInt()}",
                            fallbackType = MediaType.VIDEO,
                            folderName = folderName,
                            isExternalStorage = true,
                            knownDisplayName = name,
                            knownMimeType = mime,
                            knownSizeBytes = sizeBytes,
                            knownLastModifiedMs = modified,
                        ).copy(
                            storageVolumeName = volumeId,
                            storageVolumeLabel = volumeLabel,
                        )
                        out.add(item)
                    }
                }
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "playfi_video_library_store"
        private const val KEY_RECENT_ORDER = "recent_video_order"
        private const val KEY_FAVORITE_IDS = "favorite_video_ids"
        private const val KEY_DELETED_IDS = "deleted_media_ids"
        private const val KEY_PLAYLISTS = "video_playlists"
        private const val KEY_EXTERNAL_URI = "external_tree_uri"
        private const val KEY_EXTERNAL_LABEL = "external_tree_label"
    }
}
