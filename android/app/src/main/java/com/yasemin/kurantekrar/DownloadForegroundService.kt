package com.yasemin.kurantekrar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed class JobState {
    object Idle : JobState()
    data class Running(val statusText: String, val progressPct: Int) : JobState()
    data class Success(
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val libraryItem: LibraryItem? = null
    ) : JobState()
    data class Error(val message: String) : JobState()
}

class DownloadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                MediaEngine.cancelCurrent()
                activeJob?.cancel()
                _state.value = JobState.Idle
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                if (activeJob?.isActive == true) {
                    return START_NOT_STICKY
                }
                val urls = intent.getStringArrayExtra(EXTRA_URLS) ?: return START_NOT_STICKY
                if (urls.isEmpty()) return START_NOT_STICKY
                val isRanges = intent.getBooleanArrayExtra(EXTRA_IS_RANGES) ?: BooleanArray(urls.size)
                val starts = intent.getLongArrayExtra(EXTRA_STARTS) ?: LongArray(urls.size)
                val ends = intent.getLongArrayExtra(EXTRA_ENDS) ?: LongArray(urls.size)
                val titles = intent.getStringArrayExtra(EXTRA_TITLES) ?: Array(urls.size) { "" }
                val durations = intent.getLongArrayExtra(EXTRA_DURATIONS) ?: LongArray(urls.size) { -1L }

                val sources = urls.indices.map { i ->
                    VideoSourceSpec(
                        url = urls[i],
                        isRange = isRanges.getOrElse(i) { false },
                        startSec = starts.getOrElse(i) { 0L },
                        endSec = ends.getOrElse(i) { 0L },
                        knownTitle = titles.getOrNull(i)?.ifBlank { null },
                        knownDurationSec = durations.getOrElse(i) { -1L }.takeIf { it > 0L }
                    )
                }

                val repeats = intent.getIntExtra(EXTRA_REPEATS, 1)
                val format = intent.getStringExtra(EXTRA_FORMAT) ?: "mp3"

                startForegroundCompat(buildNotification("Hazırlanıyor…", -1))
                acquireWakeLock()
                _state.value = JobState.Running("Hazırlanıyor…", -1)

                activeJob = serviceScope.launch {
                    try {
                        val result = MediaEngine.downloadMergeAndRepeat(
                            context = applicationContext,
                            sources = sources,
                            repeats = repeats,
                            format = format,
                            onProgress = { text, pct ->
                                _state.value = JobState.Running(text, pct)
                                updateNotification(text, pct)
                            }
                        )
                        val libItem = LibraryRepository.recordGeneratedItem(
                            context = applicationContext,
                            title = result.title,
                            displayName = result.displayName,
                            uri = result.uri,
                            mimeType = result.mimeType,
                            estimatedDurationSec = result.estimatedDurationSec,
                            sizeBytes = result.sizeBytes,
                            repeats = result.repeats
                        )
                        _state.value = JobState.Success(
                            uri = result.uri,
                            displayName = result.displayName,
                            mimeType = result.mimeType,
                            sizeBytes = result.sizeBytes,
                            libraryItem = libItem
                        )
                    } catch (_: MediaEngine.UserCanceledException) {
                        _state.value = JobState.Idle
                    } catch (err: Throwable) {
                        val msg = err.message ?: "İşlem tamamlanamadı. Lütfen tekrar dene."
                        _state.value = JobState.Error(msg)
                    } finally {
                        releaseWakeLock()
                        stopForegroundCompat()
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KuranTekrar::DownloadWakeLock")
                .apply {
                    setReferenceCounted(false)
                    acquire(120L * 60L * 1000L)
                }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private var lastNotifTimeMs = 0L

    private fun buildNotification(text: String, progressPct: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingOpen = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_loop)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSubText("Arka planda iniyor")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingOpen)

        if (progressPct in 0..100) {
            builder.setProgress(100, progressPct, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun updateNotification(text: String, progressPct: Int) {
        val now = System.currentTimeMillis()
        if (progressPct in 1..99 && now - lastNotifTimeMs < 600L) return
        lastNotifTimeMs = now
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text, progressPct))
        } catch (_: Throwable) {
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    companion object {
        private const val CHANNEL_ID = "kuran_tekrar_download"
        private const val NOTIF_ID = 1042

        const val ACTION_START = "com.yasemin.kurantekrar.ACTION_START"
        const val ACTION_CANCEL = "com.yasemin.kurantekrar.ACTION_CANCEL"

        const val EXTRA_URLS = "extra_urls"
        const val EXTRA_IS_RANGES = "extra_is_ranges"
        const val EXTRA_STARTS = "extra_starts"
        const val EXTRA_ENDS = "extra_ends"
        const val EXTRA_TITLES = "extra_titles"
        const val EXTRA_DURATIONS = "extra_durations"
        const val EXTRA_REPEATS = "extra_repeats"
        const val EXTRA_FORMAT = "extra_format"

        private val _state = MutableStateFlow<JobState>(JobState.Idle)
        val state: StateFlow<JobState> = _state

        fun clearTerminalState() {
            if (_state.value !is JobState.Running) {
                _state.value = JobState.Idle
            }
        }
    }
}
