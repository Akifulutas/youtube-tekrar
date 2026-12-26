package com.yasemin.kurantekrar

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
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
import java.util.concurrent.atomic.AtomicReference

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

object MediaEngine {
    private const val PREFS = "kuran_tekrar_prefs"
    private const val KEY_LAST_UPDATE_MS = "ytdlp_last_update_ms"
    private const val UPDATE_INTERVAL_MS = 3L * 24L * 60L * 60L * 1000L // 3 days

    private val initLock = Any()
    @Volatile
    private var engineReady = false
    @Volatile
    private var updatedThisSession = false

    private val activeYtdlpProcessId = AtomicReference<String?>(null)
    private val activeFfmpegProcess = AtomicReference<java.lang.Process?>(null)
    private val canceled = AtomicBoolean(false)

    class UserCanceledException : Exception("İndirme iptal edildi.")

    fun resetCancel() {
        canceled.set(false)
    }

    fun cancelCurrent() {
        canceled.set(true)
        activeYtdlpProcessId.getAndSet(null)?.let { pid ->
            try {
                YoutubeDL.getInstance().destroyProcessById(pid)
            } catch (_: Throwable) {
            }
        }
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

    /** Offline-only native binary extraction run after first frame is idle (0 network usage). */
    fun warmUpBinariesOnly(context: Context) {
        val appContext = context.applicationContext
        if (!engineReady) {
            synchronized(initLock) {
                if (!engineReady) {
                    YoutubeDL.getInstance().init(appContext)
                    FFmpeg.getInstance().init(appContext)
                    engineReady = true
                }
            }
        }
    }

    fun ensureInitialized(context: Context, onStatus: ((String) -> Unit)? = null) {
        val appContext = context.applicationContext
        if (!engineReady) {
            synchronized(initLock) {
                if (!engineReady) {
                    onStatus?.invoke("Motor hazırlanıyor…")
                    YoutubeDL.getInstance().init(appContext)
                    FFmpeg.getInstance().init(appContext)
                    engineReady = true
                }
            }
        }
        maybeAutoUpdateYtdlp(appContext, force = false, onStatus = onStatus)
    }

    private fun maybeAutoUpdateYtdlp(
        appContext: Context,
        force: Boolean,
        onStatus: ((String) -> Unit)? = null
    ): Boolean {
        if (updatedThisSession) return false
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_UPDATE_MS, 0L)
        val now = System.currentTimeMillis()
        if (!force && last > 0L && (now - last) < UPDATE_INTERVAL_MS) {
            return false
        }
        updatedThisSession = true
        return try {
            if (force) onStatus?.invoke("İndirici güncelleniyor…")
            val status = YoutubeDL.getInstance().updateYoutubeDL(
                appContext,
                YoutubeDL.UpdateChannel.STABLE
            )
            prefs.edit().putLong(KEY_LAST_UPDATE_MS, System.currentTimeMillis()).apply()
            status == YoutubeDL.UpdateStatus.DONE
        } catch (_: Throwable) {
            if (force) {
                try {
                    val status = YoutubeDL.getInstance().updateYoutubeDL(
                        appContext,
                        YoutubeDL.UpdateChannel.NIGHTLY
                    )
                    prefs.edit().putLong(KEY_LAST_UPDATE_MS, System.currentTimeMillis()).apply()
                    status == YoutubeDL.UpdateStatus.DONE
                } catch (_: Throwable) {
                    false
                }
            } else {
                false
            }
        }
    }

    fun fetchInfo(context: Context, url: String): VideoMeta {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val appContext = context.applicationContext
        ensureInitialized(appContext)

        fun queryOnce(): VideoMeta {
            val req = YoutubeDLRequest(url)
            req.addOption("--no-playlist")
            req.addOption("--socket-timeout", "20")
            req.addOption("--no-warnings")
            val info = YoutubeDL.getInstance().getInfo(req)
            val title = info.title?.trim().orEmpty()
            val dur = info.duration.toLong().takeIf { it > 0L }
            return VideoMeta(title = title, durationSec = dur)
        }

        return try {
            queryOnce()
        } catch (firstErr: Throwable) {
            if (maybeAutoUpdateYtdlp(appContext, force = true)) {
                queryOnce()
            } else {
                throw firstErr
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
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        if (sources.isEmpty()) throw IllegalArgumentException("En az bir video seçmelisin.")

        val appContext = context.applicationContext
        resetCancel()
        ensureInitialized(appContext) { msg -> onProgress(msg, -1) }
        checkCanceled()

        val rootCache = appContext.externalCacheDir ?: appContext.cacheDir
        val workDir = File(rootCache, "work/${UUID.randomUUID().toString().take(12)}")
        if (!workDir.mkdirs() && !workDir.exists()) {
            throw IOException("Geçici çalışma klasörü oluşturulamadı.")
        }

        val isMulti = sources.size > 1
        val clipExt = if (format == "mp3") "mp3" else "mp4"

        try {
            // Estimate combined one-pass duration up front so multi-video MP3 uses unified bitrate & channels
            val resolvedMeta = sources.mapIndexed { idx, src ->
                checkCanceled()
                var title = src.knownTitle?.trim().orEmpty()
                var dur = src.knownDurationSec
                if (title.isEmpty() || dur == null) {
                    val prefix = if (isMulti) "Video ${idx + 1}/${sources.size}: " else ""
                    onProgress("${prefix}Bilgi alınıyor…", -1)
                    try {
                        val meta = fetchInfo(appContext, src.url)
                        if (title.isEmpty()) title = meta.title
                        if (dur == null) dur = meta.durationSec
                    } catch (_: Throwable) {
                    }
                }
                if (src.isRange && dur != null && dur > 0L) {
                    if (src.startSec < 0L || src.startSec >= dur || src.endSec > dur || src.endSec <= src.startSec) {
                        val label = if (isMulti) "Video ${idx + 1} aralığı" else "Dakika aralığı"
                        throw IllegalArgumentException("$label video süresini (${TimeUtils.formatClock(dur)}) aşamaz.")
                    }
                }
                val clipDur = if (src.isRange) (src.endSec - src.startSec).coerceAtLeast(1L) else (dur ?: 0L)
                Triple(title, dur, clipDur)
            }

            val totalOnePassSec = resolvedMeta.sumOf { it.third }
            val unifiedMp3Bitrate = when {
                totalOnePassSec > 3600L -> "64k"
                totalOnePassSec > 900L -> "96k"
                else -> "128k"
            }
            val unifiedMp3Channels = if (totalOnePassSec > 3600L) "1" else "2"

            val clipFiles = mutableListOf<File>()

            sources.forEachIndexed { idx, src ->
                checkCanceled()
                val prefix = if (isMulti) "Video ${idx + 1}/${sources.size} " else ""
                val itemDir = File(workDir, "src_$idx").apply { mkdirs() }
                val clipDurSec = resolvedMeta[idx].third

                var needsLocalTrim = false
                val rawFile = downloadSource(
                    appContext = appContext,
                    url = src.url,
                    itemDir = itemDir,
                    format = format,
                    isRange = src.isRange,
                    startSec = src.startSec,
                    endSec = src.endSec,
                    labelPrefix = prefix,
                    onNeedsLocalTrim = { needsLocalTrim = it },
                    onProgress = onProgress
                )
                checkCanceled()

                val clipFile = File(workDir, "clip_$idx.$clipExt")
                prepareSingleClip(
                    appContext = appContext,
                    rawFile = rawFile,
                    clipFile = clipFile,
                    format = format,
                    forceUnifiedSpec = isMulti,
                    unifiedMp3Bitrate = unifiedMp3Bitrate,
                    unifiedMp3Channels = unifiedMp3Channels,
                    needsLocalTrim = needsLocalTrim,
                    startSec = src.startSec,
                    clipDurationSec = clipDurSec,
                    labelPrefix = prefix,
                    onProgress = onProgress
                )
                itemDir.deleteRecursively()
                checkCanceled()

                if (!clipFile.exists() || clipFile.length() <= 0L) {
                    throw IOException("${prefix}hazırlanamadı.")
                }
                clipFiles.add(clipFile)
            }

            // Merge all clips + repeat N times in a single lossless concat pass!
            val finalTempFile = if (clipFiles.size == 1 && repeats == 1) {
                clipFiles[0]
            } else {
                val stageText = when {
                    isMulti && repeats > 1 -> "Birleştiriliyor ve tekrarlanıyor (${repeats}x)…"
                    isMulti -> "Videolar birleştiriliyor…"
                    else -> "Tekrarlanıyor (${repeats}x)…"
                }
                onProgress(stageText, -1)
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

            onProgress("Kütüphaneye kaydediliyor…", 98)
            val firstTitle = resolvedMeta.firstOrNull()?.first.orEmpty().ifEmpty { "Kuran kaydı" }
            val combinedTitle = if (isMulti) "$firstTitle + ${sources.size - 1} video" else firstTitle
            val outName = TimeUtils.sanitizeFilename(combinedTitle, repeats, clipExt)
            val mimeType = if (format == "mp3") "audio/mpeg" else "video/mp4"
            val estimatedTotalSec = totalOnePassSec * repeats.coerceAtLeast(1)
            return saveToDownloads(
                appContext = appContext,
                srcFile = finalTempFile,
                title = combinedTitle,
                displayName = outName,
                mimeType = mimeType,
                estimatedDurationSec = estimatedTotalSec,
                repeats = repeats
            )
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
        startSec: Long,
        endSec: Long,
        labelPrefix: String,
        onNeedsLocalTrim: (Boolean) -> Unit,
        onProgress: (String, Int) -> Unit
    ): File {
        fun cleanDir() {
            itemDir.listFiles()?.forEach { it.delete() }
        }

        fun runYtdlp(useSections: Boolean): File {
            cleanDir()
            val req = YoutubeDLRequest(url)
            req.addOption("--no-playlist")
            req.addOption("--no-warnings")
            req.addOption("--socket-timeout", "30")
            req.addOption("--retries", "5")
            req.addOption("--fragment-retries", "5")
            req.addOption("--newline")

            if (format == "mp3") {
                req.addOption("-f", "bestaudio/best")
            } else {
                req.addOption(
                    "-f",
                    "bestvideo[ext=mp4][height<=720]+bestaudio[ext=m4a]/best[ext=mp4][height<=720]/best[height<=720]/best"
                )
                req.addOption("--merge-output-format", "mp4")
            }

            if (useSections) {
                req.addOption("--download-sections", "*${startSec}-${endSec}")
            }

            req.addOption("-o", File(itemDir, "raw.%(ext)s").absolutePath)

            val pid = "kuran-${UUID.randomUUID().toString().take(8)}"
            activeYtdlpProcessId.set(pid)
            try {
                onProgress("${labelPrefix}indiriliyor…", 0)
                YoutubeDL.getInstance().execute(req, pid) { progress, _, _ ->
                    if (!canceled.get()) {
                        val pct = progress.toInt().coerceIn(0, 100)
                        if (pct > 0) {
                            onProgress("${labelPrefix}indiriliyor %$pct…", pct)
                        }
                    }
                }
            } catch (_: YoutubeDL.CanceledException) {
                throw UserCanceledException()
            } finally {
                activeYtdlpProcessId.compareAndSet(pid, null)
            }

            checkCanceled()
            return itemDir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && it.length() > 0L }
                ?.maxByOrNull { it.length() }
                ?: throw IOException("${labelPrefix}indirilen dosya bulunamadı.")
        }

        if (isRange) {
            try {
                onNeedsLocalTrim(false)
                return runYtdlp(useSections = true)
            } catch (e: UserCanceledException) {
                throw e
            } catch (_: Throwable) {
                checkCanceled()
            }
        }

        onNeedsLocalTrim(isRange)
        return try {
            runYtdlp(useSections = false)
        } catch (e: UserCanceledException) {
            throw e
        } catch (firstErr: Throwable) {
            checkCanceled()
            val updated = maybeAutoUpdateYtdlp(appContext, force = true) { msg -> onProgress(msg, -1) }
            if (updated) {
                runYtdlp(useSections = false)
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
        onProgress: (String, Int) -> Unit
    ) {
        if (format == "mp3") {
            val isVeryLong = clipDurationSec > 3600L || rawFile.length() > 60L * 1024L * 1024L
            val bitrate = if (forceUnifiedSpec) unifiedMp3Bitrate else when {
                isVeryLong -> "64k"
                clipDurationSec > 900L || rawFile.length() > 15L * 1024L * 1024L -> "96k"
                else -> "128k"
            }
            val channels = if (forceUnifiedSpec) unifiedMp3Channels else if (isVeryLong) "1" else "2"

            if (!forceUnifiedSpec && !needsLocalTrim && rawFile.extension.equals("mp3", ignoreCase = true) && !isVeryLong) {
                onProgress("${labelPrefix}hazırlanıyor…", -1)
                if (rawFile.renameTo(clipFile)) return
            }

            onProgress(if (needsLocalTrim) "${labelPrefix}kesiliyor…" else "${labelPrefix}MP3 hazırlanıyor…", -1)
            val args = mutableListOf("-hide_banner", "-loglevel", "error", "-y")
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
                    "-compression_level", "7",
                    "-b:a", bitrate,
                    "-ar", "44100",
                    "-ac", channels,
                    clipFile.absolutePath
                )
            )
            runFfmpeg(appContext, args, rawFile.parentFile!!)
        } else {
            // Single-video MP4 keeps lossless fast path; multi-video MP4 normalizes to unified H.264/AAC spec
            if (!forceUnifiedSpec) {
                if (!needsLocalTrim && rawFile.extension.equals("mp4", ignoreCase = true)) {
                    onProgress("${labelPrefix}hazırlanıyor…", -1)
                    if (rawFile.renameTo(clipFile)) return
                }

                onProgress(if (needsLocalTrim) "${labelPrefix}kesiliyor…" else "${labelPrefix}MP4 hazırlanıyor…", -1)
                val copyArgs = mutableListOf("-hide_banner", "-loglevel", "error", "-y")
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
                    runFfmpeg(appContext, copyArgs, rawFile.parentFile!!)
                    if (clipFile.exists() && clipFile.length() > 0L) return
                } catch (e: UserCanceledException) {
                    throw e
                } catch (_: Throwable) {
                    clipFile.delete()
                }
            }

            onProgress("${labelPrefix}video hazırlanıyor…", -1)
            val transArgs = mutableListOf("-hide_banner", "-loglevel", "error", "-y")
            if (needsLocalTrim && clipDurationSec > 0L) transArgs.addAll(listOf("-ss", startSec.toString()))
            transArgs.addAll(listOf("-i", rawFile.absolutePath))
            if (needsLocalTrim && clipDurationSec > 0L) transArgs.addAll(listOf("-t", clipDurationSec.toString()))
            transArgs.addAll(listOf("-map", "0:v:0", "-map", "0:a:0?"))
            if (forceUnifiedSpec) {
                // Identical geometry, framerate, timescale, and audio params so multi-video concat is 100% glitch-free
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
            runFfmpeg(appContext, transArgs, rawFile.parentFile!!)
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

    private fun runFfmpeg(appContext: Context, args: List<String>, cwd: File) {
        checkCanceled()
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
        val ffmpegBin = File(nativeDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) {
            throw IOException("FFmpeg bileşeni bulunamadı.")
        }

        val baseDir = File(appContext.noBackupFilesDir, YoutubeDL.baseName)
        val ffmpegLibDir = File(baseDir, "packages/ffmpeg/usr/lib")
        val pythonLibDir = File(baseDir, "packages/python/usr/lib")

        val pb = ProcessBuilder(listOf(ffmpegBin.absolutePath) + args)
            .directory(cwd)
            .redirectErrorStream(true)

        pb.environment().apply {
            this["LD_LIBRARY_PATH"] = "${ffmpegLibDir.absolutePath}:${pythonLibDir.absolutePath}:${nativeDir.absolutePath}"
            this["TMPDIR"] = appContext.cacheDir.absolutePath
        }

        val proc = pb.start()
        activeFfmpegProcess.set(proc)
        val output = StringBuilder()
        try {
            proc.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (output.length < 2000) output.append(line).append('\n')
                }
            }
            val code = proc.waitFor()
            if (canceled.get()) throw UserCanceledException()
            if (code != 0) {
                throw IOException("FFmpeg hatası ($code): ${output.toString().trim().take(240)}")
            }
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
