package app.ezberle

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.IOException

sealed class ImportState {
    object Idle : ImportState()
    data class Running(val index: Int, val total: Int) : ImportState()
    data class Done(val added: Int, val failed: Int) : ImportState()
}

/**
 * Copies audio and video shared by another app into the library. An app that kept its library in the
 * same JSON format may add it as [EXTRA_LIBRARY]; names, repeats and resume points then come along.
 */
object LibraryImporter {

    const val EXTRA_LIBRARY = "app.ezberle.extra.LIBRARY"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<ImportState>(ImportState.Idle)
    val state: StateFlow<ImportState> = _state

    /** The shared files, or an empty list when [intent] is not about media. */
    fun sharedMedia(intent: Intent): List<Uri> {
        val type = intent.type.orEmpty()
        if (!type.startsWith("audio/") && !type.startsWith("video/") && type != "*/*") return emptyList()
        val uris = when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        // A file:// link could point at this app's own private files
        return uris.filter { it.scheme == "content" && it.authority?.startsWith("app.ezberle") != true }.distinct()
    }

    fun start(context: Context, uris: List<Uri>, libraryJson: String?) {
        if (_state.value is ImportState.Running || uris.isEmpty()) return
        val app = context.applicationContext
        _state.value = ImportState.Running(1, uris.size)
        scope.launch {
            val known = LibraryRepository.parseItems(libraryJson.orEmpty()).associateBy { it.uriString }
            var added = 0
            var failed = 0
            uris.forEachIndexed { index, uri ->
                _state.value = ImportState.Running(index + 1, uris.size)
                try {
                    if (importOne(app, uri, known[uri.toString()])) added++
                } catch (_: Exception) {
                    failed++
                }
            }
            _state.value = ImportState.Done(added, failed)
        }
    }

    fun clearResult() {
        if (_state.value is ImportState.Done) _state.value = ImportState.Idle
    }

    /** Returns false when the recording was already brought over earlier. */
    private fun importOne(app: Context, uri: Uri, known: LibraryItem?): Boolean {
        if (known != null && LibraryRepository.snapshot(app).any { it.isSameRecording(known) }) return false

        val sourceName = known?.displayName ?: queryName(app, uri) ?: uri.lastPathSegment.orEmpty()
        val mime = (known?.mimeType ?: app.contentResolver.getType(uri)).orEmpty()
        val isVideo = mime.startsWith("video/") || sourceName.endsWith(".mp4", ignoreCase = true)
        if (!isVideo && !mime.startsWith("audio/")) throw IOException("not audio or video")
        val ext = sourceName.substringAfterLast('.', "").lowercase().takeIf { it.length in 2..4 }
            ?: if (isVideo) "mp4" else "mp3"
        val title = known?.title ?: LibraryRepository.cleanTitleFromFilename(sourceName)
        val repeats = known?.repeats ?: LibraryRepository.extractRepeatsFromFilename(sourceName)

        var size = 0L
        val saved = MediaEngine.saveToDownloads(app, TimeUtils.sanitizeFilename(title, repeats, ext), mime) { out ->
            val input = app.contentResolver.openInputStream(uri) ?: throw IOException("cannot read")
            size = input.use { it.copyTo(out, 1 shl 20) }
            if (size == 0L) throw IOException("empty file")
        }
        LibraryRepository.recordGeneratedItem(
            context = app,
            title = title,
            displayName = saved.displayName,
            uri = saved.uri,
            mimeType = mime,
            estimatedDurationSec = known?.durationSec ?: 0L,
            sizeBytes = size,
            repeats = repeats,
            createdAtMs = known?.createdAtMs?.takeIf { it > 0L } ?: System.currentTimeMillis(),
            lastPositionMs = known?.lastPositionMs ?: 0L
        )
        return true
    }

    internal fun LibraryItem.isSameRecording(other: LibraryItem) =
        createdAtMs == other.createdAtMs && createdAtMs > 0L && sizeBytes == other.sizeBytes && repeats == other.repeats

    private fun queryName(app: Context, uri: Uri): String? =
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
}
