package com.yasemin.kurantekrar

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

data class VideoMeta(
    val title: String,
    val durationSec: Long?
)

data class VideoSourceSpec(
    val url: String,
    val isRange: Boolean,
    val startSec: Long,
    val endSec: Long,
    val knownTitle: String? = null,
    val knownDurationSec: Long? = null
)

data class DownloadOutput(
    val uri: Uri,
    val title: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val estimatedDurationSec: Long,
    val repeats: Int
)

private data class DownloadedSource(
    val file: File,
    val title: String?,
    val durationSec: Long?,
    val needsLocalTrim: Boolean
)

object MediaEngine {
    private const val PREFS = "kuran_tekrar_prefs"
    private const val KEY_BUNDLED_YTDLP_VER = "bundled_ytdlp_version"
    private const val BUNDLED_YTDLP_VERSION = "2026.12.12"

    private val initLock = Any()
    private val updateLock = Any()

    @Volatile
    private var engineReady = false
    @Volatile
    private var updatedOnErrorThisSession = false

    /** Give up on a yt-dlp run that prints nothing for this long, instead of waiting forever. */
    private const val YTDLP_STALL_MS = 90_000L

    private val activeYtdlpProcessId = AtomicReference<String?>(null)
    private val activeYtdlpDir = AtomicReference<String?>(null)
    private val activeFfmpegProcess = AtomicReference<java.lang.Process?>(null)
    private val canceled = AtomicBoolean(false)

    class UserCanceledException : Exception("İndirme iptal edildi.")

    fun resetCancel() {
        canceled.set(false)
    }

    fun cancelCurrent() {
        canceled.set(true)
        killActiveYtdlp()
        activeFfmpegProcess.getAndSet(null)?.let { proc ->
            try {
                proc.destroy()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && proc.isAlive) {
                    proc.destroyForcibly()
                }
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Kills yt-dlp together with the helpers it spawned (FFmpeg, QuickJS). The library only stops
     * the parent; a surviving child keeps the output pipe open and execute() would never return.
     */
    private fun killActiveYtdlp() {
        val pids = activeYtdlpDir.get()?.let { findProcessTree(it) }.orEmpty()
        activeYtdlpProcessId.getAndSet(null)?.let { id ->
            try {
                YoutubeDL.getInstance().destroyProcessById(id)
            } catch (_: Throwable) {
            }
        }
        pids.forEach { Process.killProcess(it) }
    }

    /** Own processes whose command line mentions [token], plus all of their descendants. */
    private fun findProcessTree(token: String): Set<Int> {
        val myPid = Process.myPid()
        val parents = HashMap<Int, Int>()
        val found = LinkedHashSet<Int>()
        File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            if (pid == myPid) return@forEach
            try {
                // "pid (comm) state ppid ..." - comm may itself contain spaces or parentheses
                parents[pid] = File(dir, "stat").readText()
                    .substringAfterLast(')').trim().split(' ')[1].toInt()
                if (File(dir, "cmdline").readText().contains(token)) found.add(pid)
            } catch (_: Throwable) {
            }
        }
        do {
            val children = parents.filter { (pid, ppid) -> ppid in found && pid !in found }.keys
            found.addAll(children)
        } while (children.isNotEmpty())
        return found
    }

    private fun checkCanceled() {
        if (canceled.get() || Thread.currentThread().isInterrupted) {
            throw UserCanceledException()
        }
    }

    fun cleanupStaleWorkDirs(context: Context) {
        val appContext = context.applicationContext
        val workRoot = File(appContext.externalCacheDir ?: appContext.cacheDir, "work")
        if (workRoot.exists() && workRoot.isDirectory) {
            val cutoff = System.currentTimeMillis() - 30L * 60L * 1000L
            workRoot.listFiles()?.forEach { dir ->
                if (dir.lastModified() < cutoff) {
                    dir.deleteRecursively()
                }
            }
        }
    }

    private fun ytdlpCacheDir(appContext: Context): File {
        return File(appContext.cacheDir, "ytdlp-cache").apply {
            if (!exists()) mkdirs()
        }
    }

    /**
     * Offline-only binary extraction run after first frame is idle (0 network wait).
     * Automatically replaces stale pre-2026.12.12 yt-dlp binaries from earlier APK versions.
     */
    fun warmUpBinariesOnly(context: Context) {
        val appContext = context.applicationContext
        if (!engineReady) {
            synchronized(initLock) {
                if (!engineReady) {
                    val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    if (prefs.getString(KEY_BUNDLED_YTDLP_VER, null) != BUNDLED_YTDLP_VERSION) {
                        val oldBin = File(
                            File(appContext.noBackupFilesDir, YoutubeDL.baseName),
                            "yt-dlp/yt-dlp"
                        )
                        if (oldBin.exists()) {
                            oldBin.delete()
                        }
                    }
                    YoutubeDL.getInstance().init(appContext)
                    FFmpeg.getInstance().init(appContext)
                    prefs.edit().putString(KEY_BUNDLED_YTDLP_VER, BUNDLED_YTDLP_VERSION).apply()
                    engineReady = true
                }
            }
        }
    }

    fun ensureInitialized(context: Context, onStatus: ((String) -> Unit)? = null) {
        val appContext = context.applicationContext
        if (!engineReady) {
            onStatus?.invoke("Motor hazırlanıyor…")
            warmUpBinariesOnly(appContext)
        }
    }

    /**
     * Serialized fallback updater — runs ONLY when a YouTube request actually fails,
     * never racing with an active download or stalling the first run.
     */
    private fun updateYtdlpOnError(
        appContext: Context,
        onStatus: ((String) -> Unit)? = null
    ): Boolean {
        synchronized(updateLock) {
            if (updatedOnErrorThisSession) return false
            onStatus?.invoke("İndirici güncelleniyor…")
            val ok = try {
                val st = YoutubeDL.getInstance().updateYoutubeDL(
                    appContext,
                    YoutubeDL.UpdateChannel.STABLE
                )
                st == YoutubeDL.UpdateStatus.DONE || st == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE
            } catch (_: Throwable) {
                try {
                    val st = YoutubeDL.getInstance().updateYoutubeDL(
                        appContext,
                        YoutubeDL.UpdateChannel.NIGHTLY
                    )
                    st == YoutubeDL.UpdateStatus.DONE || st == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE
                } catch (_: Throwable) {
                    false
                }
            }
            if (ok) updatedOnErrorThisSession = true
            return ok
        }
    }

    fun fetchInfo(context: Context, url: String): VideoMeta {
        // Child processes (yt-dlp, QuickJS, FFmpeg) inherit this; BACKGROUND would confine them to slow cores
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        val appContext = context.applicationContext
        ensureInitialized(appContext)

        fun queryOnce(useAltClient: Boolean): VideoMeta {
            val req = YoutubeDLRequest(url)
            req.addOption("--no-playlist")
            req.addOption("--force-ipv4")
            req.addOption("--socket-timeout", "18")
            req.addOption("--no-warnings")
            req.addOption("--cache-dir", ytdlpCacheDir(appContext).absolutePath)
            if (useAltClient) {
                req.addOption("--extractor-args", "youtube:player_client=visionos,android_vr")
            }
            val info = YoutubeDL.getInstance().getInfo(req)
            val title = info.title?.trim().orEmpty()
            val dur = info.duration.toLong().takeIf { it > 0L }
            return VideoMeta(title = title, durationSec = dur)
        }

        return try {
            queryOnce(useAltClient = false)
        } catch (firstErr: Throwable) {
            try {
                queryOnce(useAltClient = true)
            } catch (_: Throwable) {
                if (updateYtdlpOnError(appContext)) {
                    queryOnce(useAltClient = false)
                } else {
                    throw firstErr
                }
            }
        }
    }

    fun downloadMergeAndRepeat(
        context: Context,
        sources: List<VideoSourceSpec>,
        repeats: Int,
        format: String,
        onProgress: (String, Int) -> Unit
    ): DownloadOutput {
        // Child processes (yt-dlp, QuickJS, FFmpeg) inherit this; BACKGROUND would confine them to slow cores
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        if (sources.isEmpty()) throw IllegalArgumentException("En az bir video seçmelisin.")

        val appContext = context.applicationContext
        resetCancel()
        onProgress("Hazırlanıyor…", 2)
        ensureInitialized(appContext) { msg -> onProgress(msg, 3) }
        checkCanceled()

        val rootCache = appContext.externalCacheDir ?: appContext.cacheDir
        val workDir = File(rootCache, "work/${UUID.randomUUID().toString().take(12)}")
        if (!workDir.mkdirs() && !workDir.exists()) {
            throw IOException("Geçici çalışma klasörü oluşturulamadı.")
        }

        val isMulti = sources.size > 1
        val clipExt = if (format == "mp3") "mp3" else "mp4"

        try {
            // Only fetch metadata before download when a range needs bounds validation and duration isn't cached yet
            val resolvedTitles = MutableList(sources.size) { sources[it].knownTitle?.trim().orEmpty() }
            val resolvedDurs = MutableList(sources.size) { sources[it].knownDurationSec }

            sources.forEachIndexed { idx, src ->
                checkCanceled()
                if (src.isRange && resolvedDurs[idx] == null) {
                    val prefix = if (isMulti) "Video ${idx + 1}/${sources.size}: " else ""
                    onProgress("${prefix}Süre kontrol ediliyor…", 4)
                    try {
                        val meta = fetchInfo(appContext, src.url)
                        if (resolvedTitles[idx].isEmpty()) resolvedTitles[idx] = meta.title
                        if (resolvedDurs[idx] == null) resolvedDurs[idx] = meta.durationSec
                    } catch (_: Throwable) {
                    }
                }
                val dur = resolvedDurs[idx]
                if (src.isRange && dur != null && dur > 0L) {
                    if (src.startSec < 0L || src.startSec >= dur || src.endSec > dur || src.endSec <= src.startSec) {
                        val label = if (isMulti) "Video ${idx + 1} aralığı" else "Dakika aralığı"
                        throw IllegalArgumentException("$label video süresini (${TimeUtils.formatClock(dur)}) aşamaz.")
                    }
                }
            }

            // Estimate unified MP3 spec for multi-video concat compatibility
            val estOnePassSec = sources.indices.sumOf { idx ->
                val src = sources[idx]
                if (src.isRange) (src.endSec - src.startSec).coerceAtLeast(1L) else (resolvedDurs[idx] ?: 0L)
            }
            val unifiedMp3Bitrate = when {
                estOnePassSec > 3600L -> "64k"
                estOnePassSec > 900L -> "96k"
                else -> "128k"
            }
            val unifiedMp3Channels = if (estOnePassSec > 3600L) "1" else "2"

            val clipFiles = mutableListOf<File>()
            var totalActualOnePassSec = 0L

            sources.forEachIndexed { idx, src ->
                checkCanceled()
                val prefix = if (isMulti) "Video ${idx + 1}/${sources.size} " else ""
                val itemDir = File(workDir, "src_$idx").apply { mkdirs() }

                // Each video owns slice [sliceStart..sliceEnd] within 5..90% of total progress
                val sliceStart = 5 + (idx * 85) / sources.size
                val sliceEnd = 5 + ((idx + 1) * 85) / sources.size
                val dlEnd = sliceStart + ((sliceEnd - sliceStart) * 70) / 100

                val downloaded = downloadSource(
                    appContext = appContext,
                    url = src.url,
                    itemDir = itemDir,
                    format = format,
                    isRange = src.isRange,
                    labelPrefix = prefix,
                    progressStart = sliceStart,
                    progressEnd = dlEnd,
                    onProgress = onProgress
                )
                checkCanceled()

                if (resolvedTitles[idx].isEmpty() && !downloaded.title.isNullOrBlank()) {
                    resolvedTitles[idx] = downloaded.title
                }
                if (resolvedDurs[idx] == null && downloaded.durationSec != null && downloaded.durationSec > 0L) {
                    resolvedDurs[idx] = downloaded.durationSec
                }

                val rawDurationSec = downloaded.durationSec
                    ?: resolvedDurs[idx]
                    ?: probeFileDurationSec(downloaded.file)
                val clipDurSec = if (src.isRange) {
                    (src.endSec - src.startSec).coerceAtLeast(1L)
                } else {
                    rawDurationSec
                }
                totalActualOnePassSec += clipDurSec.coerceAtLeast(0L)

                val clipFile = File(workDir, "clip_$idx.$clipExt")
                prepareSingleClip(
                    appContext = appContext,
                    rawFile = downloaded.file,
                    clipFile = clipFile,
                    format = format,
                    forceUnifiedSpec = isMulti,
                    unifiedMp3Bitrate = unifiedMp3Bitrate,
                    unifiedMp3Channels = unifiedMp3Channels,
                    needsLocalTrim = downloaded.needsLocalTrim,
                    startSec = src.startSec,
                    clipDurationSec = clipDurSec,
                    labelPrefix = prefix,
                    progressStart = dlEnd,
                    progressEnd = sliceEnd,
                    onProgress = onProgress
                )
                itemDir.deleteRecursively()
                checkCanceled()

                if (!clipFile.exists() || clipFile.length() <= 0L) {
                    throw IOException("${prefix}hazırlanamadı.")
                }
                clipFiles.add(clipFile)
            }

            // Merge all clips + repeat N times in a single lossless concat pass
            val finalTempFile = if (clipFiles.size == 1 && repeats == 1) {
                clipFiles[0]
            } else {
                val stageText = when {
                    isMulti && repeats > 1 -> "Birleştiriliyor ve tekrarlanıyor (${repeats}x)…"
                    isMulti -> "Videolar birleştiriliyor…"
                    else -> "Tekrarlanıyor (${repeats}x)…"
                }
                onProgress(stageText, 92)
                val outFile = File(workDir, "final.$clipExt")
                concatClipsLossless(
                    appContext = appContext,
                    workDir = workDir,
                    clipFiles = clipFiles,
                    outFile = outFile,
                    repeats = repeats,
                    format = format
                )
                clipFiles.forEach { it.delete() }
                outFile
            }
            checkCanceled()

            if (!finalTempFile.exists() || finalTempFile.length() <= 0L) {
                throw IOException("Birleşik dosya oluşturulamadı.")
            }

            onProgress("Kütüphaneye kaydediliyor…", 97)
            val firstTitle = resolvedTitles.firstOrNull { it.isNotBlank() } ?: "Kuran kaydı"
            val combinedTitle = if (isMulti) "$firstTitle + ${sources.size - 1} video" else firstTitle
            val outName = TimeUtils.sanitizeFilename(combinedTitle, repeats, clipExt)
            val mimeType = if (format == "mp3") "audio/mpeg" else "video/mp4"
            val estimatedTotalSec = totalActualOnePassSec * repeats.coerceAtLeast(1)
            val saved = saveToDownloads(
                appContext = appContext,
                srcFile = finalTempFile,
                title = combinedTitle,
                displayName = outName,
                mimeType = mimeType,
                estimatedDurationSec = estimatedTotalSec,
                repeats = repeats
            )
            onProgress("Tamamlandı", 100)
            return saved
        } finally {
            activeYtdlpProcessId.set(null)
            activeFfmpegProcess.set(null)
            workDir.deleteRecursively()
        }
    }

    private fun downloadSource(
        appContext: Context,
        url: String,
        itemDir: File,
        format: String,
        isRange: Boolean,
        labelPrefix: String,
        progressStart: Int,
        progressEnd: Int,
        onProgress: (String, Int) -> Unit
    ): DownloadedSource {
        val span = (progressEnd - progressStart).coerceAtLeast(1)

        fun cleanDir() {
            itemDir.listFiles()?.forEach { it.delete() }
        }

        fun runYtdlp(useAltClient: Boolean): DownloadedSource {
            cleanDir()
            val req = YoutubeDLRequest(url)
            req.addOption("--no-playlist")
            req.addOption("--no-warnings")
            req.addOption("--force-ipv4")
            req.addOption("--continue")
            req.addOption("--concurrent-fragments", "4")
            req.addOption("--socket-timeout", "25")
            req.addOption("--retries", "5")
            req.addOption("--fragment-retries", "5")
            req.addOption("--cache-dir", ytdlpCacheDir(appContext).absolutePath)
            req.addOption("--newline")
            req.addOption("--write-info-json")

            if (useAltClient) {
                req.addOption("--extractor-args", "youtube:player_client=visionos,android_vr")
            }

            if (format == "mp3") {
                req.addOption("-f", "bestaudio[abr<=128]/bestaudio/best")
            } else {
                req.addOption(
                    "-f",
                    "bestvideo[ext=mp4][height<=720]+bestaudio[ext=m4a]/best[ext=mp4][height<=720]/best[height<=720]/best"
                )
                req.addOption("--merge-output-format", "mp4")
            }

            req.addOption("-o", File(itemDir, "raw.%(ext)s").absolutePath)

            val pid = "kuran-${UUID.randomUUID().toString().take(8)}"
            activeYtdlpDir.set(itemDir.absolutePath)
            activeYtdlpProcessId.set(pid)
            var lastReported = progressStart
            val lastOutputMs = AtomicLong(SystemClock.elapsedRealtime())
            val finished = AtomicBoolean(false)
            val merging = AtomicBoolean(false)
            val stalled = AtomicBoolean(false)
            val watchdog = thread(name = "ytdlp-watchdog", isDaemon = true) {
                try {
                    while (!finished.get()) {
                        Thread.sleep(2_000L)
                        val idleMs = SystemClock.elapsedRealtime() - lastOutputMs.get()
                        if (!finished.get() && !merging.get() && idleMs > YTDLP_STALL_MS) {
                            stalled.set(true)
                            killActiveYtdlp()
                            break
                        }
                    }
                } catch (_: InterruptedException) {
                }
            }
            try {
                // No percentage exists until YouTube answers: show a moving bar, not a frozen one
                onProgress("${labelPrefix}YouTube'a bağlanılıyor…", -1)
                YoutubeDL.getInstance().execute(req, pid) { progress, _, line ->
                    lastOutputMs.set(SystemClock.elapsedRealtime())
                    if (line.startsWith("[Merger]")) merging.set(true)
                    if (!canceled.get() && progress >= 0f) {
                        val p = progress.toInt().coerceIn(0, 100)
                        val mapped = (progressStart + (p * span) / 100).coerceIn(progressStart, progressEnd)
                        if (mapped > lastReported || p > 0) {
                            lastReported = mapped
                            onProgress("${labelPrefix}indiriliyor %$p…", mapped)
                        }
                    }
                }
            } catch (e: Throwable) {
                if (canceled.get()) throw UserCanceledException()
                if (stalled.get()) throw IOException("yt-dlp timed out")
                if (e is YoutubeDL.CanceledException) throw UserCanceledException()
                throw e
            } finally {
                finished.set(true)
                watchdog.interrupt()
                activeYtdlpProcessId.compareAndSet(pid, null)
                activeYtdlpDir.compareAndSet(itemDir.absolutePath, null)
            }

            checkCanceled()
            val mediaFile = itemDir.listFiles()
                ?.filter {
                    it.isFile &&
                        it.name.startsWith("raw.") &&
                        !it.name.endsWith(".part") &&
                        !it.name.endsWith(".ytdl") &&
                        !it.name.endsWith(".json") &&
                        it.length() > 0L
                }
                ?.maxByOrNull { it.length() }
                ?: throw IOException("${labelPrefix}indirilen dosya bulunamadı.")

            var title: String? = null
            var dur: Long? = null
            val infoFile = itemDir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".info.json") }
            if (infoFile != null) {
                try {
                    val obj = org.json.JSONObject(infoFile.readText(Charsets.UTF_8))
                    title = obj.optString("title", "").trim().takeIf { it.isNotBlank() }
                    val d = obj.optDouble("duration", -1.0)
                    if (d > 0.0) dur = d.toLong()
                } catch (_: Throwable) {
                }
            }

            return DownloadedSource(
                file = mediaFile,
                title = title,
                durationSec = dur,
                needsLocalTrim = isRange
            )
        }

        // Ranges are downloaded whole and trimmed locally. --download-sections hands the transfer to
        // FFmpeg, which reports no percentage, has no timeout and skips yt-dlp's chunked requests.
        return try {
            runYtdlp(useAltClient = false)
        } catch (e: UserCanceledException) {
            throw e
        } catch (firstErr: Throwable) {
            checkCanceled()
            // Retry 1: alternative YouTube client (fast, avoids JS/SABR issues)
            try {
                onProgress("${labelPrefix}yeniden deneniyor…", -1)
                return runYtdlp(useAltClient = true)
            } catch (e: UserCanceledException) {
                throw e
            } catch (_: Throwable) {
                checkCanceled()
            }

            // Retry 2: synchronized yt-dlp update if still failing
            val updated = updateYtdlpOnError(appContext) { msg -> onProgress(msg, progressStart) }
            if (updated) {
                try {
                    runYtdlp(useAltClient = false)
                } catch (e: UserCanceledException) {
                    throw e
                } catch (secondErr: Throwable) {
                    throw mapFriendlyError(secondErr)
                }
            } else {
                throw mapFriendlyError(firstErr)
            }
        }
    }

    private fun prepareSingleClip(
        appContext: Context,
        rawFile: File,
        clipFile: File,
        format: String,
        forceUnifiedSpec: Boolean,
        unifiedMp3Bitrate: String,
        unifiedMp3Channels: String,
        needsLocalTrim: Boolean,
        startSec: Long,
        clipDurationSec: Long,
        labelPrefix: String,
        progressStart: Int,
        progressEnd: Int,
        onProgress: (String, Int) -> Unit
    ) {
        val span = (progressEnd - progressStart).coerceAtLeast(1)
        val emitEncodeProgress: (Int) -> Unit = { encPct ->
            val mapped = (progressStart + (encPct.coerceIn(0, 100) * span) / 100)
                .coerceIn(progressStart, progressEnd)
            val verb = if (needsLocalTrim) "kesiliyor" else if (format == "mp3") "MP3 hazırlanıyor" else "video hazırlanıyor"
            onProgress("${labelPrefix}$verb %$encPct…", mapped)
        }

        if (format == "mp3") {
            val isVeryLong = clipDurationSec > 3600L || rawFile.length() > 60L * 1024L * 1024L
            val bitrate = if (forceUnifiedSpec) unifiedMp3Bitrate else when {
                isVeryLong -> "64k"
                clipDurationSec > 900L || rawFile.length() > 15L * 1024L * 1024L -> "96k"
                else -> "128k"
            }
            val channels = if (forceUnifiedSpec) unifiedMp3Channels else if (isVeryLong) "1" else "2"

            if (!forceUnifiedSpec && !needsLocalTrim && rawFile.extension.equals("mp3", ignoreCase = true) && !isVeryLong) {
                onProgress("${labelPrefix}hazırlanıyor…", progressEnd)
                if (rawFile.renameTo(clipFile)) return
            }

            onProgress(if (needsLocalTrim) "${labelPrefix}kesiliyor…" else "${labelPrefix}MP3 hazırlanıyor…", progressStart)
            val args = mutableListOf("-hide_banner", "-loglevel", "error", "-y", "-threads", "0")
            if (needsLocalTrim && clipDurationSec > 0L) {
                args.addAll(listOf("-ss", startSec.toString()))
            }
            args.addAll(listOf("-i", rawFile.absolutePath))
            if (needsLocalTrim && clipDurationSec > 0L) {
                args.addAll(listOf("-t", clipDurationSec.toString()))
            }
            args.addAll(
                listOf(
                    "-vn",
                    "-c:a", "libmp3lame",
                    "-compression_level", "9",
                    "-b:a", bitrate,
                    "-ar", "44100",
                    "-ac", channels,
                    clipFile.absolutePath
                )
            )
            runFfmpeg(
                appContext = appContext,
                args = args,
                cwd = rawFile.parentFile!!,
                expectedDurationSec = clipDurationSec,
                onEncodeProgress = emitEncodeProgress
            )
        } else {
            if (!forceUnifiedSpec) {
                if (!needsLocalTrim && rawFile.extension.equals("mp4", ignoreCase = true)) {
                    onProgress("${labelPrefix}hazırlanıyor…", progressEnd)
                    if (rawFile.renameTo(clipFile)) return
                }

                onProgress(if (needsLocalTrim) "${labelPrefix}kesiliyor…" else "${labelPrefix}MP4 hazırlanıyor…", progressStart)
                val copyArgs = mutableListOf("-hide_banner", "-loglevel", "error", "-y", "-threads", "0")
                if (needsLocalTrim && clipDurationSec > 0L) copyArgs.addAll(listOf("-ss", startSec.toString()))
                copyArgs.addAll(listOf("-i", rawFile.absolutePath))
                if (needsLocalTrim && clipDurationSec > 0L) copyArgs.addAll(listOf("-t", clipDurationSec.toString()))
                copyArgs.addAll(
                    listOf(
                        "-map", "0:v:0",
                        "-map", "0:a:0?",
                        "-c", "copy",
                        "-movflags", "+faststart",
                        clipFile.absolutePath
                    )
                )
                try {
                    runFfmpeg(appContext, copyArgs, rawFile.parentFile!!, clipDurationSec, emitEncodeProgress)
                    if (clipFile.exists() && clipFile.length() > 0L) return
                } catch (e: UserCanceledException) {
                    throw e
                } catch (_: Throwable) {
                    clipFile.delete()
                }
            }

            onProgress("${labelPrefix}video hazırlanıyor…", progressStart)
            val transArgs = mutableListOf("-hide_banner", "-loglevel", "error", "-y", "-threads", "0")
            if (needsLocalTrim && clipDurationSec > 0L) transArgs.addAll(listOf("-ss", startSec.toString()))
            transArgs.addAll(listOf("-i", rawFile.absolutePath))
            if (needsLocalTrim && clipDurationSec > 0L) transArgs.addAll(listOf("-t", clipDurationSec.toString()))
            transArgs.addAll(listOf("-map", "0:v:0", "-map", "0:a:0?"))
            if (forceUnifiedSpec) {
                transArgs.addAll(
                    listOf(
                        "-vf", "scale=1280:720:force_original_aspect_ratio=decrease,pad=1280:720:(ow-iw)/2:(oh-ih)/2,fps=30,format=yuv420p",
                        "-video_track_timescale", "90000"
                    )
                )
            } else {
                transArgs.addAll(listOf("-pix_fmt", "yuv420p"))
            }
            transArgs.addAll(
                listOf(
                    "-c:v", "libx264",
                    "-preset", "ultrafast",
                    "-crf", "23",
                    "-c:a", "aac",
                    "-b:a", "128k",
                    "-ar", "44100",
                    "-ac", "2",
                    "-movflags", "+faststart",
                    clipFile.absolutePath
                )
            )
            runFfmpeg(
                appContext = appContext,
                args = transArgs,
                cwd = rawFile.parentFile!!,
                expectedDurationSec = clipDurationSec,
                onEncodeProgress = emitEncodeProgress
            )
        }
    }

    private fun concatClipsLossless(
        appContext: Context,
        workDir: File,
        clipFiles: List<File>,
        outFile: File,
        repeats: Int,
        format: String
    ) {
        val listFile = File(workDir, "list.txt")
        listFile.bufferedWriter().use { w ->
            repeat(repeats) {
                for (clip in clipFiles) {
                    val safeName = clip.name.replace("'", "'\\''")
                    w.write("file '$safeName'\n")
                }
            }
        }

        val args = mutableListOf(
            "-hide_banner",
            "-loglevel", "error",
            "-y",
            "-f", "concat",
            "-safe", "0",
            "-i", listFile.absolutePath,
            "-c", "copy"
        )
        if (format == "mp4") {
            args.addAll(listOf("-movflags", "+faststart"))
        }
        args.add(outFile.absolutePath)

        runFfmpeg(appContext, args, workDir)
    }

    private fun probeFileDurationSec(file: File): Long {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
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

    private fun runFfmpeg(
        appContext: Context,
        args: List<String>,
        cwd: File,
        expectedDurationSec: Long = 0L,
        onEncodeProgress: ((Int) -> Unit)? = null
    ) {
        checkCanceled()
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
        val ffmpegBin = File(nativeDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) {
            throw IOException("FFmpeg bileşeni bulunamadı.")
        }

        val baseDir = File(appContext.noBackupFilesDir, YoutubeDL.baseName)
        val ffmpegLibDir = File(baseDir, "packages/ffmpeg/usr/lib")
        val pythonLibDir = File(baseDir, "packages/python/usr/lib")

        val fullArgs = if (expectedDurationSec > 0L && onEncodeProgress != null) {
            listOf(ffmpegBin.absolutePath, "-nostats", "-progress", "pipe:1") + args
        } else {
            listOf(ffmpegBin.absolutePath) + args
        }

        val pb = ProcessBuilder(fullArgs)
            .directory(cwd)
            .redirectErrorStream(true)

        pb.environment().apply {
            this["LD_LIBRARY_PATH"] = "${ffmpegLibDir.absolutePath}:${pythonLibDir.absolutePath}:${nativeDir.absolutePath}"
            this["TMPDIR"] = appContext.cacheDir.absolutePath
        }

        val proc = pb.start()
        activeFfmpegProcess.set(proc)
        val output = StringBuilder()
        var lastPct = -1
        val totalUs = expectedDurationSec * 1_000_000L

        try {
            proc.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (totalUs > 0L && onEncodeProgress != null && line.startsWith("out_time_us=")) {
                        val us = line.substringAfter("out_time_us=").trim().toLongOrNull()
                        if (us != null && us >= 0L) {
                            val pct = ((us * 100L) / totalUs).toInt().coerceIn(0, 99)
                            if (pct > lastPct) {
                                lastPct = pct
                                onEncodeProgress(pct)
                            }
                        }
                    } else if (!line.contains('=') && output.length < 2000) {
                        output.append(line).append('\n')
                    }
                }
            }
            val code = proc.waitFor()
            if (canceled.get()) throw UserCanceledException()
            if (code != 0) {
                throw IOException("FFmpeg hatası ($code): ${output.toString().trim().take(240)}")
            }
            onEncodeProgress?.invoke(100)
        } catch (_: InterruptedException) {
            proc.destroy()
            throw UserCanceledException()
        } finally {
            activeFfmpegProcess.compareAndSet(proc, null)
        }
    }

    private fun saveToDownloads(
        appContext: Context,
        srcFile: File,
        title: String,
        displayName: String,
        mimeType: String,
        estimatedDurationSec: Long,
        repeats: Int
    ): DownloadOutput {
        val sizeBytes = srcFile.length()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Kuran Tekrar")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("İndirilenler klasörüne kayıt başlatılamadı.")

            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(srcFile).use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            checkCanceled()
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                } ?: throw IOException("Dosya yazılamadı.")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                return DownloadOutput(
                    uri = uri,
                    title = title,
                    displayName = displayName,
                    mimeType = mimeType,
                    sizeBytes = sizeBytes,
                    estimatedDurationSec = estimatedDurationSec,
                    repeats = repeats
                )
            } catch (err: Throwable) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Throwable) {
                }
                throw err
            }
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Kuran Tekrar"
            )
            if (!downloadsDir.exists()) downloadsDir.mkdirs()

            var destFile = File(downloadsDir, displayName)
            var idx = 2
            while (destFile.exists()) {
                val stem = displayName.substringBeforeLast('.')
                val ext = displayName.substringAfterLast('.')
                destFile = File(downloadsDir, "$stem-$idx.$ext")
                idx++
            }

            FileInputStream(srcFile).use { input ->
                FileOutputStream(destFile).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        checkCanceled()
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }

            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(destFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                destFile
            )
            return DownloadOutput(
                uri = uri,
                title = title,
                displayName = destFile.name,
                mimeType = mimeType,
                sizeBytes = sizeBytes,
                estimatedDurationSec = estimatedDurationSec,
                repeats = repeats
            )
        }
    }

    private fun mapFriendlyError(err: Throwable): Exception {
        val raw = (err.message ?: "").lowercase()
        val msg = when {
            err is UserCanceledException -> "İndirme iptal edildi."
            raw.contains("unable to resolve") || raw.contains("network") || raw.contains("timed out") ->
                "İnternet bağlantısı kurulamadı. Bağlantını kontrol edip tekrar dene."
            raw.contains("private video") || raw.contains("video unavailable") || raw.contains("members-only") ->
                "Bu video herkese açık değil veya kaldırılmış."
            raw.contains("no space left") || raw.contains("enospc") ->
                "Telefonda yeterli boş depolama alanı yok."
            raw.contains("sign in to confirm") ->
                "YouTube geçici doğrulama istedi. Biraz bekleyip veya Wi-Fi/mobil veri değiştirip tekrar dene."
            err is YoutubeDLException ->
                "Video indirilemedi. Linkin doğru olduğundan emin olup tekrar dene."
            else -> err.message?.take(160) ?: "İşlem tamamlanamadı. Lütfen tekrar dene."
        }
        return Exception(msg, err)
    }
}
