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
import java.util.Locale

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
        // A file:// link could point at this app's own private files; strip multi-user "0@" prefix too
        return uris.filter {
            it.scheme.equals("content", ignoreCase = true) &&
                it.authority?.substringAfterLast('@')?.startsWith("app.ezberle", ignoreCase = true) != true
        }.distinct()
    }

    internal data class ResolvedMedia(val mime: String, val ext: String)

    private val AUDIO_EXT_TO_MIME = mapOf(
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "ogg" to "audio/ogg",
        "opus" to "audio/opus",
        "wav" to "audio/wav",
        "flac" to "audio/flac",
        "amr" to "audio/amr",
        "3gp" to "audio/3gpp",
        "webm" to "audio/webm"
    )

    private val VIDEO_EXT_TO_MIME = mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mkv" to "video/x-matroska",
        "webm" to "video/webm",
        "mov" to "video/quicktime",
        "3gp" to "video/3gpp"
    )

    private val MIME_TO_DEFAULT_EXT = mapOf(
        "audio/mpeg" to "mp3",
        "audio/mp4" to "m4a",
        "audio/x-m4a" to "m4a",
        "audio/aac" to "aac",
        "audio/ogg" to "ogg",
        "audio/opus" to "opus",
        "audio/wav" to "wav",
        "audio/x-wav" to "wav",
        "audio/flac" to "flac",
        "audio/amr" to "amr",
        "audio/3gpp" to "3gp",
        "audio/webm" to "webm",
        "video/mp4" to "mp4",
        "video/x-matroska" to "mkv",
        "video/webm" to "webm",
        "video/quicktime" to "mov",
        "video/3gpp" to "3gp"
    )

    private val CONCRETE_MIME = Regex("""^(?:audio|video)/[a-z0-9][a-z0-9.+-]*$""")

    /**
     * Validates MIME type and picks a safe media extension. The system [resolvedMime] wins over
     * untrusted [knownMime], wildcards/malformed MIMEs are normalized or rejected, and extensions
     * are constrained to known audio/video formats.
     */
    internal fun resolveMediaType(sourceName: String, resolvedMime: String?, knownMime: String?): ResolvedMedia? {
        val rawExt = sourceName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val rawSys = resolvedMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() && it != "*/*" && it != "application/octet-stream" }
        val sysWildcard = rawSys.takeIf { it == "audio/*" || it == "video/*" }
        val sysMime = when {
            rawSys == null || sysWildcard != null -> null
            CONCRETE_MIME.matches(rawSys) -> rawSys
            else -> return null
        }
        val hintMime = knownMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { CONCRETE_MIME.matches(it) }
            ?.takeIf { sysWildcard == null || it.startsWith(sysWildcard.removeSuffix("*")) }

        val effectiveMime = when {
            sysMime != null -> sysMime
            sysWildcard == "video/*" && rawExt in VIDEO_EXT_TO_MIME -> VIDEO_EXT_TO_MIME.getValue(rawExt)
            sysWildcard == "audio/*" && rawExt in AUDIO_EXT_TO_MIME -> AUDIO_EXT_TO_MIME.getValue(rawExt)
            sysWildcard == null && rawExt in VIDEO_EXT_TO_MIME && hintMime?.startsWith("audio/") != true ->
                VIDEO_EXT_TO_MIME.getValue(rawExt)
            sysWildcard == null && rawExt in AUDIO_EXT_TO_MIME -> AUDIO_EXT_TO_MIME.getValue(rawExt)
            hintMime != null -> hintMime
            sysWildcard == "video/*" -> "video/mp4"
            sysWildcard == "audio/*" -> "audio/mpeg"
            else -> return null
        }

        val isVideo = effectiveMime.startsWith("video/")
        val allowedExts = if (isVideo) VIDEO_EXT_TO_MIME else AUDIO_EXT_TO_MIME
        val ext = rawExt.takeIf { it in allowedExts }
            ?: MIME_TO_DEFAULT_EXT[effectiveMime]
            ?: if (isVideo) "mp4" else "mp3"
        return ResolvedMedia(effectiveMime, ext)
    }

    fun start(context: Context, uris: List<Uri>, libraryJson: String?): Boolean {
        if (_state.value is ImportState.Running || uris.isEmpty()) return false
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
        return true
    }

    fun clearResult() {
        if (_state.value is ImportState.Done) _state.value = ImportState.Idle
    }

    /** Returns false when the recording was already brought over earlier. */
    private fun importOne(app: Context, uri: Uri, known: LibraryItem?): Boolean {
        if (known != null && LibraryRepository.snapshot(app).any { it.isSameRecording(known) }) return false

        val queriedName = queryName(app, uri)
        val probeName = queriedName ?: known?.displayName ?: uri.lastPathSegment.orEmpty()
        val resolved = resolveMediaType(probeName, app.contentResolver.getType(uri), known?.mimeType)
            ?: throw IOException("not audio or video")
        val sourceName = known?.displayName ?: probeName
        val title = known?.title ?: LibraryRepository.cleanTitleFromFilename(sourceName)
        val repeats = known?.repeats ?: LibraryRepository.extractRepeatsFromFilename(sourceName)

        var size = 0L
        val saved = MediaEngine.saveToDownloads(app, TimeUtils.sanitizeFilename(title, repeats, resolved.ext), resolved.mime) { out ->
            val input = app.contentResolver.openInputStream(uri) ?: throw IOException("cannot read")
            size = input.use { it.copyTo(out, 1 shl 20) }
            if (size == 0L) throw IOException("empty file")
        }
        LibraryRepository.recordGeneratedItem(
            context = app,
            title = title,
            displayName = saved.displayName,
            uri = saved.uri,
            mimeType = resolved.mime,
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
