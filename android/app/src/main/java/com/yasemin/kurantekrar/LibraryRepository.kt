package com.yasemin.kurantekrar

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class LibraryItem(
    val id: String,
    val title: String,
    val displayName: String,
    val uriString: String,
    val mimeType: String,
    val durationSec: Long,
    val sizeBytes: Long,
    val repeats: Int,
    val createdAtMs: Long,
    val lastPositionMs: Long = 0L
) {
    val isVideo: Boolean
        get() = mimeType.startsWith("video/", ignoreCase = true) ||
            displayName.endsWith(".mp4", ignoreCase = true)
}

object LibraryRepository {

    private const val STORE_FILENAME = "kuran_library.json"
    private val lock = Any()

    private val _items = MutableStateFlow<List<LibraryItem>>(emptyList())
    val items: StateFlow<List<LibraryItem>> = _items

    fun loadFast(context: Context): List<LibraryItem> {
        val appContext = context.applicationContext
        val loaded = synchronized(lock) {
            readStoreLocked(appContext).sortedByDescending { it.createdAtMs }
        }
        _items.value = loaded
        return loaded
    }

    fun syncWithDeviceStorage(context: Context): List<LibraryItem> {
        val appContext = context.applicationContext
        val existing = synchronized(lock) { readStoreLocked(appContext) }
        val byUri = LinkedHashMap<String, LibraryItem>()

        // Keep existing items whose files still exist on device
        for (item in existing) {
            if (isUriAccessible(appContext, item.uriString)) {
                val fixedDur = if (item.durationSec > 0L) {
                    item.durationSec
                } else {
                    probeDurationSec(appContext, Uri.parse(item.uriString))
                }
                byUri[item.uriString] = if (fixedDur != item.durationSec) {
                    item.copy(durationSec = fixedDur)
                } else {
                    item
                }
            }
        }

        // Auto-discover any previously generated files in Downloads/Kuran Tekrar
        val discovered = scanDownloadsFolder(appContext)
        for (cand in discovered) {
            if (!byUri.containsKey(cand.uriString)) {
                val dur = probeDurationSec(appContext, Uri.parse(cand.uriString))
                byUri[cand.uriString] = cand.copy(durationSec = dur)
            }
        }

        val sorted = byUri.values.sortedByDescending { it.createdAtMs }
        val merged = synchronized(lock) {
            // The scan above is slow: keep names and positions the user changed in the meantime
            val latest = readStoreLocked(appContext).associateBy { it.uriString }
            sorted.map { item ->
                latest[item.uriString]?.let {
                    item.copy(
                        title = it.title,
                        displayName = it.displayName,
                        lastPositionMs = it.lastPositionMs
                    )
                } ?: item
            }.also { writeStoreLocked(appContext, it) }
        }
        _items.value = merged
        return merged
    }

    fun recordGeneratedItem(
        context: Context,
        title: String,
        displayName: String,
        uri: Uri,
        mimeType: String,
        estimatedDurationSec: Long,
        sizeBytes: Long,
        repeats: Int
    ): LibraryItem {
        val appContext = context.applicationContext
        val probed = probeDurationSec(appContext, uri)
        val finalDur = if (probed > 0L) probed else estimatedDurationSec.coerceAtLeast(0L)
        val cleanTitle = title.trim().ifEmpty { cleanTitleFromFilename(displayName) }

        val newItem = LibraryItem(
            id = UUID.randomUUID().toString(),
            title = cleanTitle,
            displayName = displayName,
            uriString = uri.toString(),
            mimeType = mimeType,
            durationSec = finalDur,
            sizeBytes = sizeBytes,
            repeats = repeats.coerceAtLeast(1),
            createdAtMs = System.currentTimeMillis(),
            lastPositionMs = 0L
        )

        val updated = synchronized(lock) {
            val current = readStoreLocked(appContext).filterNot { it.uriString == newItem.uriString }
            val next = (listOf(newItem) + current).sortedByDescending { it.createdAtMs }
            writeStoreLocked(appContext, next)
            next
        }
        _items.value = updated
        return newItem
    }

    fun updateLastPosition(context: Context, uriString: String, positionMs: Long) {
        if (uriString.isBlank()) return
        val appContext = context.applicationContext
        val safePos = positionMs.coerceAtLeast(0L)
        val updated = synchronized(lock) {
            val current = readStoreLocked(appContext)
            var changed = false
            val next = current.map { item ->
                if (item.uriString == uriString && item.lastPositionMs != safePos) {
                    changed = true
                    item.copy(lastPositionMs = safePos)
                } else {
                    item
                }
            }
            if (changed) writeStoreLocked(appContext, next)
            if (changed) next else null
        }
        if (updated != null) {
            _items.value = updated
        }
    }

    /** Renames the library entry and, where Android allows it, the shared file itself. */
    fun renameItem(context: Context, item: LibraryItem, newTitle: String) {
        val title = newTitle.trim()
        if (title.isEmpty()) return
        val appContext = context.applicationContext
        val newFileName = renameMediaStoreFile(appContext, item, title)
        val updated = synchronized(lock) {
            val next = readStoreLocked(appContext).map {
                if (it.uriString == item.uriString) {
                    it.copy(title = title, displayName = newFileName ?: it.displayName)
                } else {
                    it
                }
            }
            writeStoreLocked(appContext, next)
            next
        }
        _items.value = updated
    }

    /** The content URI stays valid after this. Returns the resulting file name, null if unchanged. */
    private fun renameMediaStoreFile(context: Context, item: LibraryItem, title: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val uri = Uri.parse(item.uriString)
        if (uri.authority != MediaStore.AUTHORITY) return null
        return try {
            val ext = item.displayName.substringAfterLast('.', if (item.isVideo) "mp4" else "mp3")
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, TimeUtils.sanitizeFilename(title, item.repeats, ext))
            }
            if (context.contentResolver.update(uri, values, null, null) <= 0) return null
            context.contentResolver.query(
                uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Throwable) {
            null
        }
    }

    fun deleteItem(context: Context, item: LibraryItem): Boolean {
        val appContext = context.applicationContext
        try {
            val uri = Uri.parse(item.uriString)
            if (uri.scheme == "content") {
                appContext.contentResolver.delete(uri, null, null)
            } else if (uri.scheme == "file" && uri.path != null) {
                File(uri.path!!).delete()
            }
        } catch (_: Throwable) {
            // Also try legacy Downloads/Kuran Tekrar fallback
            try {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "Kuran Tekrar"
                )
                File(dir, item.displayName).delete()
            } catch (_: Throwable) {
            }
        }

        val updated = synchronized(lock) {
            val next = readStoreLocked(appContext).filterNot {
                it.id == item.id || it.uriString == item.uriString
            }
            writeStoreLocked(appContext, next)
            next
        }
        _items.value = updated
        return true
    }

    private fun isUriAccessible(context: Context, uriString: String): Boolean {
        return try {
            val uri = Uri.parse(uriString)
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                afd.length != 0L
            } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun probeDurationSec(context: Context, uri: Uri): Long {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            (ms / 1000L).coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        } finally {
            try {
                mmr.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun scanDownloadsFolder(context: Context): List<LibraryItem> {
        val out = mutableListOf<LibraryItem>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_ADDED,
                MediaStore.Downloads.RELATIVE_PATH
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("%Kuran Tekrar%")
            val sortOrder = "${MediaStore.Downloads.DATE_ADDED} DESC"

            try {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.MIME_TYPE)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_ADDED)

                    while (cursor.moveToNext()) {
                        val rowId = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: continue
                        val mime = cursor.getString(mimeCol) ?: guessMime(name)
                        val size = cursor.getLong(sizeCol)
                        val addedSec = cursor.getLong(dateCol)
                        if (size <= 0L) continue
                        if (!isSupportedMedia(name, mime)) continue

                        val contentUri = ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            rowId
                        )
                        out.add(
                            LibraryItem(
                                id = "ms_$rowId",
                                title = cleanTitleFromFilename(name),
                                displayName = name,
                                uriString = contentUri.toString(),
                                mimeType = mime,
                                durationSec = 0L,
                                sizeBytes = size,
                                repeats = extractRepeatsFromFilename(name),
                                createdAtMs = if (addedSec > 0L) addedSec * 1000L else System.currentTimeMillis()
                            )
                        )
                    }
                }
            } catch (_: Throwable) {
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "Kuran Tekrar"
                )
                dir.listFiles()?.forEach { f ->
                    if (!f.isFile || f.length() <= 0L) return@forEach
                    val mime = guessMime(f.name)
                    if (!isSupportedMedia(f.name, mime)) return@forEach
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                    out.add(
                        LibraryItem(
                            id = "file_${f.name.hashCode()}",
                            title = cleanTitleFromFilename(f.name),
                            displayName = f.name,
                            uriString = uri.toString(),
                            mimeType = mime,
                            durationSec = 0L,
                            sizeBytes = f.length(),
                            repeats = extractRepeatsFromFilename(f.name),
                            createdAtMs = f.lastModified()
                        )
                    )
                }
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun isSupportedMedia(name: String, mime: String): Boolean {
        val lower = name.lowercase()
        return mime.startsWith("audio/", true) ||
            mime.startsWith("video/", true) ||
            lower.endsWith(".mp3") ||
            lower.endsWith(".mp4") ||
            lower.endsWith(".m4a")
    }

    private fun guessMime(name: String): String {
        return if (name.endsWith(".mp4", ignoreCase = true)) "video/mp4" else "audio/mpeg"
    }

    internal fun cleanTitleFromFilename(filename: String): String {
        val noExt = filename.substringBeforeLast('.')
        val noRepeat = noExt.replace(Regex("""-\d+x$"""), "")
        return noRepeat.replace('-', ' ').trim().ifEmpty { "Kuran kaydı" }
    }

    internal fun extractRepeatsFromFilename(filename: String): Int {
        val noExt = filename.substringBeforeLast('.')
        val match = Regex("""-(\d+)x$""").find(noExt) ?: return 1
        return match.groupValues[1].toIntOrNull()?.coerceIn(1, 500) ?: 1
    }

    internal fun serializeItems(list: List<LibraryItem>): String {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("displayName", item.displayName)
                    put("uriString", item.uriString)
                    put("mimeType", item.mimeType)
                    put("durationSec", item.durationSec)
                    put("sizeBytes", item.sizeBytes)
                    put("repeats", item.repeats)
                    put("createdAtMs", item.createdAtMs)
                    put("lastPositionMs", item.lastPositionMs)
                }
            )
        }
        return arr.toString()
    }

    internal fun parseItems(raw: String): List<LibraryItem> {
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = ArrayList<LibraryItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val uri = o.optString("uriString", "")
                if (uri.isBlank()) continue
                result.add(
                    LibraryItem(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        title = o.optString("title", "Kuran kaydı"),
                        displayName = o.optString("displayName", "kuran.mp3"),
                        uriString = uri,
                        mimeType = o.optString("mimeType", "audio/mpeg"),
                        durationSec = o.optLong("durationSec", 0L),
                        sizeBytes = o.optLong("sizeBytes", 0L),
                        repeats = o.optInt("repeats", 1).coerceAtLeast(1),
                        createdAtMs = o.optLong("createdAtMs", 0L),
                        lastPositionMs = o.optLong("lastPositionMs", 0L).coerceAtLeast(0L)
                    )
                )
            }
            result
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun readStoreLocked(context: Context): List<LibraryItem> {
        val file = File(context.filesDir, STORE_FILENAME)
        if (!file.exists()) return emptyList()
        return try {
            parseItems(file.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeStoreLocked(context: Context, list: List<LibraryItem>) {
        try {
            val file = File(context.filesDir, STORE_FILENAME)
            val tmp = File(context.filesDir, "$STORE_FILENAME.tmp")
            tmp.writeText(serializeItems(list), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(serializeItems(list), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
