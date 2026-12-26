package com.yasemin.kurantekrar

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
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

data class DownloadOutput(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long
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
    private val activeFfmpegProcess = AtomicReference<Process?>(null)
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
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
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

    fun downloadAndRepeat(
        context: Context,
        url: String,
        isRange: Boolean,
        startSec: Long,
        endSec: Long,
        repeats: Int,
        format: String,
        knownTitle: String?,
        knownDurationSec: Long?,
        onProgress: (String, Int) -> Unit
    ): DownloadOutput {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        val appContext = context.applicationContext
        resetCancel()
        ensureInitialized(appContext) { msg -> onProgress(msg, -1) }
        checkCanceled()

        val rootCache = appContext.externalCacheDir ?: appContext.cacheDir
        val workDir = File(rootCache, "work/${UUID.randomUUID().toString().take(12)}")
        if (!workDir.mkdirs() && !workDir.exists()) {
            throw IOException("Geçici çalışma klasörü oluşturulamadı.")
        }

        try {
            // Fetch title & duration if user hit Download before metadata finished loading
            var title = knownTitle?.trim().orEmpty()
            var totalVideoDur = knownDurationSec
            if (title.isEmpty() || totalVideoDur == null) {
                onProgress("Video bilgisi alınıyor…", -1)
                try {
                    val meta = fetchInfo(appContext, url)
                    if (title.isEmpty()) title = meta.title
                    if (totalVideoDur == null) totalVideoDur = meta.durationSec
                } catch (_: Throwable) {
                    // Proceed even if metadata probe fails
                }
            }
            checkCanceled()

            if (isRange && totalVideoDur != null && totalVideoDur > 0L) {
                if (startSec < 0L || startSec >= totalVideoDur || endSec > totalVideoDur || endSec <= startSec) {
                    throw IllegalArgumentException(
                        "Dakika aralığı video süresini (${TimeUtils.formatClock(totalVideoDur)}) aşamaz."
                    )
                }
            }

            val clipDurationSec = if (isRange) {
                (endSec - startSec).coerceAtLeast(1L)
            } else {
                totalVideoDur ?: 0L
            }

            // Step 1: Download 1x media with yt-dlp
            var needsLocalTrim = false
            val rawFile = downloadSource(
                appContext = appContext,
                url = url,
                workDir = workDir,
                format = format,
                isRange = isRange,
                startSec = startSec,
                endSec = endSec,
                onNeedsLocalTrim = { needsLocalTrim = it },
                onProgress = onProgress
            )
            checkCanceled()

            // Step 2: Prepare clean single clip (trim if needed + optimize audio compression)
            val clipExt = if (format == "mp3") "mp3" else "mp4"
            val clipFile = File(workDir, "clip.$clipExt")
            prepareSingleClip(
                appContext = appContext,
                rawFile = rawFile,
                clipFile = clipFile,
                format = format,
                needsLocalTrim = needsLocalTrim,
                startSec = startSec,
                clipDurationSec = clipDurationSec,
                onProgress = onProgress
            )
            rawFile.delete()
            checkCanceled()

            if (!clipFile.exists() || clipFile.length() <= 0L) {
                throw IOException("Medya dosyası oluşturulamadı.")
            }

            // Step 3: Lossless native FFmpeg repeat (stream copy -> instant, tiny RAM even for 10h!)
            val finalTempFile = if (repeats > 1) {
                onProgress("Tekrarlanıyor (${repeats}x)…", -1)
                val outFile = File(workDir, "final.$clipExt")
                concatLossless(
                    appContext = appContext,
                    workDir = workDir,
                    clipFile = clipFile,
                    outFile = outFile,
                    repeats = repeats,
                    format = format
                )
                clipFile.delete()
                outFile
            } else {
                clipFile
            }
            checkCanceled()

            if (!finalTempFile.exists() || finalTempFile.length() <= 0L) {
                throw IOException("Tekrarlı dosya oluşturulamadı.")
            }

            // Step 4: Save to Android Downloads/Kuran Tekrar
            onProgress("İndirilenler'e kaydediliyor…", 98)
            val outName = TimeUtils.sanitizeFilename(title.ifEmpty { "kuran" }, repeats, clipExt)
            val mimeType = if (format == "mp3") "audio/mpeg" else "video/mp4"
            return saveToDownloads(appContext, finalTempFile, outName, mimeType)
        } finally {
            activeYtdlpProcessId.set(null)
            activeFfmpegProcess.set(null)
            workDir.deleteRecursively()
        }
    }

    private fun downloadSource(
        appContext: Context,
        url: String,
        workDir: File,
        format: String,
        isRange: Boolean,
        startSec: Long,
        endSec: Long,
        onNeedsLocalTrim: (Boolean) -> Unit,
        onProgress: (String, Int) -> Unit
    ): File {
        fun cleanWorkFiles() {
            workDir.listFiles()?.forEach { it.delete() }
        }

        fun runYtdlp(useSections: Boolean): File {
            cleanWorkFiles()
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

            req.addOption("-o", File(workDir, "raw.%(ext)s").absolutePath)

            val pid = "kuran-${UUID.randomUUID().toString().take(8)}"
            activeYtdlpProcessId.set(pid)
            try {
                onProgress("İndiriliyor…", 0)
                YoutubeDL.getInstance().execute(req, pid) { progress, _, _ ->
                    if (!canceled.get()) {
                        val pct = progress.toInt().coerceIn(0, 100)
                        if (pct > 0) {
                            onProgress("İndiriliyor %$pct…", pct)
                        }
                    }
                }
            } catch (e: YoutubeDL.CanceledException) {
                throw UserCanceledException()
            } finally {
                activeYtdlpProcessId.compareAndSet(pid, null)
            }

            checkCanceled()
            val downloaded = workDir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && it.length() > 0L }
                ?.maxByOrNull { it.length() }
                ?: throw IOException("İndirilen dosya bulunamadı.")
            return downloaded
        }

        // Attempt 1: try direct section download when range mode is active
        if (isRange) {
            try {
                onNeedsLocalTrim(false)
                return runYtdlp(useSections = true)
            } catch (e: UserCanceledException) {
                throw e
            } catch (_: Throwable) {
                // Fall back to full download + local FFmpeg trim
                checkCanceled()
            }
        }

        // Attempt 2: full download (with 1 automatic yt-dlp update retry if YouTube changed extractor)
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
        needsLocalTrim: Boolean,
        startSec: Long,
        clipDurationSec: Long,
        onProgress: (String, Int) -> Unit
    ) {
        if (format == "mp3") {
            val isVeryLong = clipDurationSec > 3600L || rawFile.length() > 60L * 1024L * 1024L
            val isMedium = clipDurationSec > 900L || rawFile.length() > 15L * 1024L * 1024L

            // Instant lossless copy when already mp3 and not needing trim/compression
            if (!needsLocalTrim && rawFile.extension.equals("mp3", ignoreCase = true) && !isVeryLong) {
                onProgress("Hazırlanıyor…", -1)
                if (rawFile.renameTo(clipFile)) return
            }

            onProgress(if (needsLocalTrim) "Kesiliyor ve sıkıştırılıyor…" else "MP3 hazırlanıyor…", -1)
            val bitrate = when {
                isVeryLong -> "64k"
                isMedium -> "96k"
                else -> "128k"
            }
            val channels = if (isVeryLong) "1" else "2"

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
            // MP4
            if (!needsLocalTrim && rawFile.extension.equals("mp4", ignoreCase = true)) {
                onProgress("Hazırlanıyor…", -1)
                if (rawFile.renameTo(clipFile)) return
            }

            onProgress(if (needsLocalTrim) "Video kesiliyor…" else "MP4 hazırlanıyor…", -1)
            val copyArgs = mutableListOf("-hide_banner", "-loglevel", "error", "-y")
            if (needsLocalTrim && clipDurationSec > 0L) {
                copyArgs.addAll(listOf("-ss", startSec.toString()))
            }
            copyArgs.addAll(listOf("-i", rawFile.absolutePath))
            if (needsLocalTrim && clipDurationSec > 0L) {
                copyArgs.addAll(listOf("-t", clipDurationSec.toString()))
            }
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

            // Fallback re-encode if container/codec wasn't directly MP4-copyable
            val transArgs = mutableListOf("-hide_banner", "-loglevel", "error", "-y")
            if (needsLocalTrim && clipDurationSec > 0L) {
                transArgs.addAll(listOf("-ss", startSec.toString()))
            }
            transArgs.addAll(listOf("-i", rawFile.absolutePath))
            if (needsLocalTrim && clipDurationSec > 0L) {
                transArgs.addAll(listOf("-t", clipDurationSec.toString()))
            }
            transArgs.addAll(
                listOf(
                    "-map", "0:v:0",
                    "-map", "0:a:0?",
                    "-c:v", "libx264",
                    "-preset", "ultrafast",
                    "-crf", "23",
                    "-pix_fmt", "yuv420p",
                    "-c:a", "aac",
                    "-b:a", "128k",
                    "-movflags", "+faststart",
                    clipFile.absolutePath
                )
            )
            runFfmpeg(appContext, transArgs, rawFile.parentFile!!)
        }
    }

    private fun concatLossless(
        appContext: Context,
        workDir: File,
        clipFile: File,
        outFile: File,
        repeats: Int,
        format: String
    ) {
        val listFile = File(workDir, "list.txt")
        listFile.bufferedWriter().use { w ->
            val safeName = clipFile.name.replace("'", "'\\''")
            repeat(repeats) {
                w.write("file '$safeName'\n")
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
        } catch (e: InterruptedException) {
            proc.destroy()
            throw UserCanceledException()
        } finally {
            activeFfmpegProcess.compareAndSet(proc, null)
        }
    }

    private fun saveToDownloads(
        appContext: Context,
        srcFile: File,
        displayName: String,
        mimeType: String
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
                return DownloadOutput(uri, displayName, mimeType, sizeBytes)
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
            return DownloadOutput(uri, destFile.name, mimeType, sizeBytes)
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
