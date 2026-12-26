package com.yasemin.kurantekrar

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.min

data class VideoMeta(
    val title: String,
    val durationSec: Long?
)

data class VideoSourceSpec(
    val url: String,
    val isRange: Boolean,
    val startSec: Long,
    val endSec: Long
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

/** YouTube's answer for one link; [file] lets the download skip asking again. */
private class CachedInfo(val meta: VideoMeta, val file: File) {
    val createdMs = SystemClock.elapsedRealtime()
}

object MediaEngine {
    private const val PREFS = "kuran_tekrar_prefs"
    private const val KEY_BUNDLED_YTDLP_VER = "bundled_ytdlp_version"
    private const val BUNDLED_YTDLP_VERSION = "2026.12.12-pyc"

    private val initLock = Any()
    private val updateLock = Any()

    @Volatile
    private var engineReady = false
    @Volatile
    private var updatedOnErrorThisSession = false

    /** Give up on a yt-dlp run that prints nothing for this long, instead of waiting forever. */
    private const val YTDLP_STALL_MS = 90_000L

    /** YouTube links expire after about six hours. */
    private const val INFO_TTL_MS = 3L * 60L * 60L * 1000L

    private val infoCache = ConcurrentHashMap<String, CachedInfo>()
    private val infoLocks = ConcurrentHashMap<String, Any>()

    private val activeYtdlpProcessId = AtomicReference<String?>(null)
    private val activeYtdlpDir = AtomicReference<String?>(null)
    private val activeFfmpeg = ConcurrentHashMap.newKeySet<java.lang.Process>()
    private val canceled = AtomicBoolean(false)

    class UserCanceledException : Exception("İndirme iptal edildi.")

    fun resetCancel() {
        canceled.set(false)
    }

    fun cancelCurrent() {
        canceled.set(true)
        killActiveYtdlp()
        activeFfmpeg.forEach { it.destroy() }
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

    /** Removes leftovers of an interrupted run. Must not be called while a download is running. */
    fun cleanupStaleWorkDirs(context: Context) {
        val app = context.applicationContext
        File(app.externalCacheDir ?: app.cacheDir, "work").listFiles()?.forEach { it.deleteRecursively() }
        infoDir(app).listFiles()?.forEach { file ->
            if (infoCache.values.none { it.file == file }) file.delete()
        }
    }

    private fun infoDir(app: Context) = File(app.cacheDir, "info").apply { mkdirs() }

    private fun ytdlpCacheDir(app: Context) = File(app.cacheDir, "ytdlp-cache").apply { mkdirs() }

    /** Unpacks Python, yt-dlp and FFmpeg (no network) and replaces a yt-dlp left by an older APK. */
    fun warmUpBinariesOnly(context: Context) {
        if (engineReady) return
        val app = context.applicationContext
        synchronized(initLock) {
            if (engineReady) return
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val isNewBundle = prefs.getString(KEY_BUNDLED_YTDLP_VER, null) != BUNDLED_YTDLP_VERSION
            if (isNewBundle) {
                File(app.noBackupFilesDir, "${YoutubeDL.baseName}/${YoutubeDL.ytdlpDirName}/${YoutubeDL.ytdlpBin}").delete()
            }
            YoutubeDL.getInstance().init(app)
            FFmpeg.getInstance().init(app)
            prefs.edit().putString(KEY_BUNDLED_YTDLP_VER, BUNDLED_YTDLP_VERSION).apply()
            engineReady = true
            if (isNewBundle) {
                // First Python start compiles its standard library: do it now, not on the first link
                try {
                    YoutubeDL.getInstance().execute(YoutubeDLRequest(emptyList()).addOption("--version"), null, null)
                } catch (_: YoutubeDLException) {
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
            val ok = listOf(YoutubeDL.UpdateChannel.STABLE, YoutubeDL.UpdateChannel.NIGHTLY).any { channel ->
                try {
                    YoutubeDL.getInstance().updateYoutubeDL(appContext, channel) != null
                } catch (_: Throwable) {
                    false
                }
            }
            if (ok) updatedOnErrorThisSession = true
            return ok
        }
    }

    /**
     * Runs [block] as is, then with other YouTube clients, then once more after updating yt-dlp.
     * Throws the first error if nothing helps.
     */
    private fun <T> withFallbacks(
        app: Context,
        onStatus: (String) -> Unit = {},
        block: (useAltClient: Boolean) -> T
    ): T {
        val firstError = try {
            return block(false)
        } catch (e: Throwable) {
            if (e.isStop()) throw e
            e
        }
        onStatus("Yeniden deneniyor…")
        try {
            return block(true)
        } catch (e: Throwable) {
            if (e.isStop()) throw e
        }
        if (!updateYtdlpOnError(app, onStatus)) throw firstError
        return block(false)
    }

    private fun Throwable.isStop() = this is UserCanceledException || this is InterruptedException

    private fun YoutubeDLRequest.addCommonOptions(app: Context, useAltClient: Boolean) = apply {
        addOption("--no-playlist")
        addOption("--no-warnings")
        addOption("--force-ipv4")
        addOption("--cache-dir", ytdlpCacheDir(app).absolutePath)
        if (useAltClient) addOption("--extractor-args", "youtube:player_client=visionos,android_vr")
    }

    private fun freshInfo(url: String): CachedInfo? = infoCache[url]?.takeIf {
        SystemClock.elapsedRealtime() - it.createdMs < INFO_TTL_MS && it.file.exists()
    }

    /**
     * Title and length of a video. Asks YouTube once per link: a second caller waits for the first
     * answer, and the download reuses it. Interrupting the thread stops yt-dlp.
     */
    fun fetchInfo(context: Context, url: String): VideoMeta {
        // Child processes (yt-dlp, QuickJS, FFmpeg) inherit this; BACKGROUND would confine them to slow cores
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        val app = context.applicationContext
        synchronized(infoLocks.getOrPut(url) { Any() }) {
            freshInfo(url)?.let { return it.meta }
            ensureInitialized(app)
            val info = withFallbacks(app) { alt -> queryInfo(app, url, alt) }
            infoCache.put(url, info)?.file?.delete()
            return info.meta
        }
    }

    private fun queryInfo(app: Context, url: String, useAltClient: Boolean): CachedInfo {
        val base = File(infoDir(app), UUID.randomUUID().toString())
        val req = YoutubeDLRequest(url)
            .addCommonOptions(app, useAltClient)
            .addOption("--socket-timeout", "18")
            .addOption("--skip-download")
            .addOption("--no-simulate")
            .addOption("--write-info-json")
            .addOption("-o", "infojson:${base.absolutePath}")
            .addOption("--print", "%(.{title,duration})j")
        val out = YoutubeDL.getInstance().execute(req, null, null).out
        val json = JSONObject(out.substring(out.indexOf('{').coerceAtLeast(0)))
        return CachedInfo(
            meta = VideoMeta(
                title = json.optString("title").trim(),
                durationSec = json.optDouble("duration", 0.0).toLong().takeIf { it > 0L }
            ),
            file = File("${base.absolutePath}.info.json")
        )
    }

    /** Blocking; call from a worker thread. Stops on [cancelCurrent] or when the thread is interrupted. */
    fun downloadMergeAndRepeat(
        context: Context,
        sources: List<VideoSourceSpec>,
        repeats: Int,
        format: String,
        onProgress: (String, Int) -> Unit
    ): DownloadOutput {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        require(sources.isNotEmpty()) { "En az bir video seçmelisin." }

        val app = context.applicationContext
        resetCancel()
        ensureInitialized(app) { onProgress(it, -1) }

        val workDir = File(app.externalCacheDir ?: app.cacheDir, "work/${UUID.randomUUID()}")
        if (!workDir.mkdirs()) throw IOException("Geçici çalışma klasörü oluşturulamadı.")

        val isMulti = sources.size > 1
        fun label(idx: Int) = if (isMulti) "Video ${idx + 1}/${sources.size} · " else ""

        try {
            // 1) Title and length; instant when the link was already looked up in the form
            val metas = sources.mapIndexed { idx, src ->
                checkCanceled()
                onProgress("${label(idx)}YouTube'a bağlanılıyor…", -1)
                val meta = try {
                    fetchInfo(app, src.url)
                } catch (e: Throwable) {
                    throw if (e.isStop()) e else mapFriendlyError(e)
                }
                val dur = meta.durationSec
                if (src.isRange && dur != null && (src.endSec > dur || src.startSec !in 0L until src.endSec)) {
                    val what = if (isMulti) "Video ${idx + 1} aralığı" else "Dakika aralığı"
                    throw IllegalArgumentException("$what video süresini (${TimeUtils.formatClock(dur)}) aşamaz.")
                }
                meta
            }
            val plannedSec = sources.indices.sumOf { sources[it].clipSec(metas[it].durationSec ?: 0L) }
            val mp3 = Mp3Spec.forLength(plannedSec)

            // 2) Download; a link used in several cards is downloaded once
            val rawByUrl = HashMap<String, File>()
            sources.forEachIndexed { idx, src ->
                rawByUrl.getOrPut(src.url) {
                    downloadSource(
                        app = app,
                        url = src.url,
                        itemDir = File(workDir, "src_$idx").apply { mkdirs() },
                        selector = if (format == "mp3") mp3.selector else MP4_SELECTOR,
                        label = label(idx),
                        progressStart = 3 + idx * 67 / sources.size,
                        progressEnd = 3 + (idx + 1) * 67 / sources.size,
                        onProgress = onProgress
                    )
                }
            }
            val raws = sources.map { rawByUrl.getValue(it.url) }
            val clipSecs = sources.indices.map { i ->
                sources[i].clipSec(metas[i].durationSec ?: probeFileDurationSec(raws[i]))
            }

            // 3) Cut and convert
            val clips = prepareClips(app, workDir, sources, raws, clipSecs, format, mp3, repeats) { pct ->
                onProgress("Hazırlanıyor…", 70 + pct * 22 / 100)
            }

            // 4) Join and repeat without re-encoding
            val finalFile = if (clips.size == 1 && repeats == 1) {
                clips[0]
            } else {
                onProgress(if (repeats > 1) "Tekrarlanıyor (${repeats}x)…" else "Birleştiriliyor…", 92)
                // Written twice: here and into Downloads
                if (workDir.usableSpace < clips.sumOf { it.length() } * repeats * 2) {
                    throw IOException("Telefonda yeterli boş depolama alanı yok.")
                }
                File(workDir, "final.$format").also { concatClips(app, workDir, clips, it, repeats) }
            }
            checkCanceled()
            if (finalFile.length() <= 0L) throw IOException("Dosya oluşturulamadı.")

            // 5) Save
            onProgress("Kütüphaneye kaydediliyor…", 97)
            val firstTitle = metas.firstOrNull { it.title.isNotEmpty() }?.title ?: "Kuran kaydı"
            val title = if (isMulti) "$firstTitle + ${sources.size - 1} video" else firstTitle
            return saveToDownloads(
                appContext = app,
                srcFile = finalFile,
                title = title,
                displayName = TimeUtils.sanitizeFilename(title, repeats, format),
                mimeType = if (format == "mp3") "audio/mpeg" else "video/mp4",
                estimatedDurationSec = clipSecs.sum() * repeats,
                repeats = repeats
            )
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun VideoSourceSpec.clipSec(fullSec: Long): Long = if (isRange) endSec - startSec else fullSec

    // H.264 first: every phone decodes it in hardware, and equal streams can be joined without re-encoding
    private const val MP4_SELECTOR = "bestvideo[vcodec^=avc1][height<=720]+bestaudio[ext=m4a]/" +
        "bestvideo[ext=mp4][height<=720]+bestaudio[ext=m4a]/best[ext=mp4][height<=720]/best[height<=720]/best"

    private enum class Mp3Spec(val bitrate: String, val channels: String, val selector: String) {
        SHORT("128k", "2", "bestaudio[abr<=128]/bestaudio/best"),
        LONG("96k", "2", "bestaudio[abr<=128]/bestaudio/best"),
        VERY_LONG("64k", "1", "bestaudio[abr<=80]/bestaudio[abr<=128]/bestaudio/best");

        companion object {
            fun forLength(sec: Long) = when {
                sec > 3600L -> VERY_LONG
                sec > 900L -> LONG
                else -> SHORT
            }
        }
    }

    private fun downloadSource(
        app: Context,
        url: String,
        itemDir: File,
        selector: String,
        label: String,
        progressStart: Int,
        progressEnd: Int,
        onProgress: (String, Int) -> Unit
    ): File {
        fun run(info: CachedInfo?, useAltClient: Boolean): File {
            checkCanceled()
            itemDir.listFiles()?.forEach { it.delete() }
            // Ranges are downloaded whole and trimmed locally. --download-sections hands the transfer to
            // FFmpeg, which reports no percentage, has no timeout and skips yt-dlp's chunked requests.
            val req = (if (info != null) YoutubeDLRequest(emptyList()) else YoutubeDLRequest(url))
                .addCommonOptions(app, useAltClient)
                .addOption("--concurrent-fragments", "4")
                .addOption("--socket-timeout", "25")
                .addOption("--retries", "5")
                .addOption("--fragment-retries", "5")
                .addOption("--newline")
                .addOption("-f", selector)
                .addOption("--merge-output-format", "mp4")
                .addOption("-o", File(itemDir, "raw.%(ext)s").absolutePath)
            if (info != null) req.addOption("--load-info-json", info.file.absolutePath)
            onProgress("${label}İndiriliyor…", if (progressStart > 3) progressStart else -1)
            executeWatched(req, itemDir) { pct ->
                onProgress("${label}İndiriliyor…", progressStart + pct * (progressEnd - progressStart) / 100)
            }
            return itemDir.listFiles()
                ?.filter { it.extension !in listOf("part", "ytdl", "json") && it.length() > 0L }
                ?.maxByOrNull { it.length() }
                ?: throw IOException("İndirilen dosya bulunamadı.")
        }

        return try {
            withFallbacks(app, { onProgress("$label$it", -1) }) { alt ->
                val info = if (alt) null else freshInfo(url)
                try {
                    run(info, alt)
                } catch (e: Throwable) {
                    if (info == null || e.isStop()) throw e
                    // Links are tied to the network they were made on: ask again after e.g. Wi-Fi -> mobile
                    infoCache.remove(url)
                    run(null, false)
                }
            }
        } catch (e: Throwable) {
            throw if (e.isStop()) e else mapFriendlyError(e)
        }
    }

    /** Runs yt-dlp, reports whole percentages and kills it when it goes silent. */
    private fun executeWatched(req: YoutubeDLRequest, itemDir: File, onPercent: (Int) -> Unit) {
        val id = "kuran-${UUID.randomUUID()}"
        activeYtdlpDir.set(itemDir.absolutePath)
        activeYtdlpProcessId.set(id)
        val lastOutputMs = AtomicLong(SystemClock.elapsedRealtime())
        val merging = AtomicBoolean(false)
        val stalled = AtomicBoolean(false)
        val watchdog = thread(name = "ytdlp-watchdog", isDaemon = true) {
            try {
                while (merging.get() || SystemClock.elapsedRealtime() - lastOutputMs.get() <= YTDLP_STALL_MS) {
                    Thread.sleep(2_000L)
                }
                stalled.set(true)
                killActiveYtdlp()
            } catch (_: InterruptedException) {
            }
        }
        var lastPct = 0
        try {
            YoutubeDL.getInstance().execute(req, id) { progress, _, line ->
                lastOutputMs.set(SystemClock.elapsedRealtime())
                if (line.startsWith("[Merger]")) merging.set(true)
                val pct = progress.toInt().coerceIn(0, 100)
                if (pct > lastPct && !canceled.get()) {
                    lastPct = pct
                    onPercent(pct)
                }
            }
            checkCanceled()
        } catch (e: Throwable) {
            if (stalled.get()) throw IOException("yt-dlp timed out")
            if (canceled.get() || e is YoutubeDL.CanceledException) throw UserCanceledException()
            throw e
        } finally {
            watchdog.interrupt()
            activeYtdlpProcessId.compareAndSet(id, null)
            activeYtdlpDir.compareAndSet(itemDir.absolutePath, null)
        }
    }

    /** Returns one ready-to-join file per source. MP3 clips are encoded in parallel (LAME uses one core). */
    private fun prepareClips(
        app: Context,
        workDir: File,
        sources: List<VideoSourceSpec>,
        raws: List<File>,
        clipSecs: List<Long>,
        format: String,
        mp3: Mp3Spec,
        repeats: Int,
        onPercent: (Int) -> Unit
    ): List<File> {
        val isMulti = sources.size > 1
        val joinable = !isMulti || (format == "mp4" && sources.none { it.isRange } &&
            raws.map { streamSignature(app, it) }.distinct().let { it.size == 1 && it[0] != null })

        val percents = AtomicIntegerArray(sources.size)
        fun prepare(i: Int): File {
            val src = sources[i]
            val raw = raws[i]
            val clip = File(workDir, "clip_$i.$format")
            val report = { pct: Int ->
                percents.set(i, pct)
                onPercent(sources.indices.sumOf { percents.get(it) } / sources.size)
            }
            // Seeking before -i is fast; the re-encode makes the cut exact
            val input = if (src.isRange) {
                listOf("-ss", "${src.startSec}", "-i", raw.absolutePath, "-t", "${clipSecs[i]}")
            } else {
                listOf("-i", raw.absolutePath)
            }
            if (format == "mp3") {
                runFfmpeg(app, input + mp3Args(mp3) + clip.absolutePath, clipSecs[i], report)
                return clip
            }
            if (joinable && !src.isRange && raw.extension == "mp4") return raw
            // A copied cut keeps hidden frames from before the start. Players skip them, but joining
            // would bring them back in every repeat, so a repeated cut has to be re-encoded.
            if (joinable && (!src.isRange || repeats == 1)) {
                try {
                    runFfmpeg(app, input + MP4_COPY_ARGS + clip.absolutePath, clipSecs[i], report)
                    return clip
                } catch (_: IOException) {
                    checkCanceled()
                }
            }
            runFfmpeg(app, input + mp4Args(unified = isMulti) + clip.absolutePath, clipSecs[i], report)
            return clip
        }

        val threads = if (format == "mp3") min(sources.size, Runtime.getRuntime().availableProcessors() / 2) else 1
        if (threads <= 1) return sources.indices.map { prepare(it) }
        val pool = Executors.newFixedThreadPool(min(threads, 4))
        try {
            return pool.invokeAll(sources.indices.map { Callable { prepare(it) } }).map { it.get() }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            pool.shutdownNow()
        }
    }

    private fun mp3Args(spec: Mp3Spec) = listOf(
        "-vn", "-c:a", "libmp3lame", "-compression_level", "9",
        "-b:a", spec.bitrate, "-ar", "44100", "-ac", spec.channels
    )

    private val MP4_COPY_ARGS = listOf("-map", "0:v:0", "-map", "0:a:0?", "-c", "copy")

    private fun mp4Args(unified: Boolean) = listOf("-map", "0:v:0", "-map", "0:a:0?") +
        (if (unified) {
            listOf(
                "-vf", "scale=1280:720:force_original_aspect_ratio=decrease," +
                    "pad=1280:720:(ow-iw)/2:(oh-ih)/2,setsar=1,fps=30,format=yuv420p",
                "-video_track_timescale", "90000"
            )
        } else {
            listOf("-pix_fmt", "yuv420p")
        }) +
        listOf(
            "-c:v", "libx264", "-preset", "ultrafast", "-crf", "23",
            "-c:a", "aac", "-b:a", "128k", "-ar", "44100", "-ac", "2"
        )

    /** Files with equal signatures share codec setup byte for byte, so they can be joined as they are. */
    private fun streamSignature(app: Context, file: File): String? = try {
        val out = StringBuilder()
        val code = runNative(
            app, "libffprobe.so",
            listOf(
                "-v", "error", "-show_data_hash", "sha256", "-show_entries",
                "stream=codec_name,width,height,r_frame_rate,time_base,sample_rate,channels,extradata_hash",
                "-of", "compact=p=0:nk=1", file.absolutePath
            )
        ) { out.append(it).append('\n') }
        out.toString().takeIf { code == 0 && it.isNotBlank() }
    } catch (_: IOException) {
        checkCanceled()
        null
    }

    private fun concatClips(app: Context, workDir: File, clips: List<File>, outFile: File, repeats: Int) {
        val listFile = File(workDir, "list.txt")
        val once = clips.joinToString("") { "file '${it.absolutePath}'\n" }
        listFile.bufferedWriter().use { w -> repeat(repeats) { w.write(once) } }
        runFfmpeg(
            app,
            listOf("-f", "concat", "-safe", "0", "-i", listFile.absolutePath, "-c", "copy", outFile.absolutePath)
        )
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
        app: Context,
        args: List<String>,
        expectedDurationSec: Long = 0L,
        onPercent: ((Int) -> Unit)? = null
    ) {
        val errors = StringBuilder()
        var lastPct = -1
        val code = runNative(
            app, "libffmpeg.so",
            listOf("-hide_banner", "-loglevel", "error", "-nostats", "-progress", "pipe:1", "-y") + args
        ) { line ->
            if (line.startsWith("out_time_us=")) {
                val us = line.substringAfter('=').trim().toLongOrNull() ?: 0L
                if (expectedDurationSec > 0L) {
                    val pct = (us / (expectedDurationSec * 10_000L)).toInt().coerceIn(0, 99)
                    if (pct > lastPct) {
                        lastPct = pct
                        onPercent?.invoke(pct)
                    }
                }
            } else if ('=' !in line && errors.length < 2000) {
                errors.append(line).append('\n')
            }
        }
        if (code != 0) throw IOException("FFmpeg hatası ($code): ${errors.trim().take(240)}")
        onPercent?.invoke(100)
    }

    /** Runs a bundled binary, feeds its output to [onLine] and returns the exit code. */
    private fun runNative(app: Context, binary: String, args: List<String>, onLine: (String) -> Unit): Int {
        checkCanceled()
        val nativeDir = app.applicationInfo.nativeLibraryDir
        val packages = File(app.noBackupFilesDir, "${YoutubeDL.baseName}/packages").absolutePath
        val proc = ProcessBuilder(listOf("$nativeDir/$binary") + args)
            .redirectErrorStream(true)
            .apply {
                environment()["LD_LIBRARY_PATH"] = "$packages/ffmpeg/usr/lib:$packages/python/usr/lib:$nativeDir"
                environment()["TMPDIR"] = app.cacheDir.absolutePath
            }
            .start()
        activeFfmpeg.add(proc)
        try {
            if (canceled.get()) throw UserCanceledException()
            proc.inputStream.bufferedReader().useLines { lines -> lines.forEach(onLine) }
            val code = proc.waitFor()
            checkCanceled()
            return code
        } catch (e: IOException) {
            checkCanceled() // Killing the process closes the stream we were reading
            throw e
        } finally {
            activeFfmpeg.remove(proc)
            proc.destroy()
        }
    }

    /** Lets the kernel copy the data instead of passing it through a small buffer. */
    private fun copyTo(src: File, out: FileOutputStream) {
        FileInputStream(src).use { input ->
            out.use {
                val from = input.channel
                val to = out.channel
                val size = from.size()
                var pos = 0L
                while (pos < size) {
                    checkCanceled()
                    val n = from.transferTo(pos, 8L * 1024L * 1024L, to)
                    if (n <= 0L) throw IOException("Dosya yazılamadı.")
                    pos += n
                }
            }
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
                val fd = resolver.openFileDescriptor(uri, "w") ?: throw IOException("Dosya yazılamadı.")
                copyTo(srcFile, ParcelFileDescriptor.AutoCloseOutputStream(fd))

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

            copyTo(srcFile, FileOutputStream(destFile))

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
