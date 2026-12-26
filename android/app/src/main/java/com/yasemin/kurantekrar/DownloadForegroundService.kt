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
        val sizeBytes: Long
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
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                val isRange = intent.getBooleanExtra(EXTRA_IS_RANGE, false)
                val startSec = intent.getLongExtra(EXTRA_START_SEC, 0L)
                val endSec = intent.getLongExtra(EXTRA_END_SEC, 0L)
                val repeats = intent.getIntExtra(EXTRA_REPEATS, 1)
                val format = intent.getStringExtra(EXTRA_FORMAT) ?: "mp3"
                val title = intent.getStringExtra(EXTRA_TITLE)
                val durationSec = intent.getLongExtra(EXTRA_DURATION_SEC, -1L).takeIf { it > 0L }

                startForegroundCompat(buildNotification("Hazırlanıyor…", -1))
                acquireWakeLock()
                _state.value = JobState.Running("Hazırlanıyor…", -1)

                activeJob = serviceScope.launch {
                    try {
                        val result = MediaEngine.downloadAndRepeat(
                            context = applicationContext,
                            url = url,
                            isRange = isRange,
                            startSec = startSec,
                            endSec = endSec,
                            repeats = repeats,
                            format = format,
                            knownTitle = title,
                            knownDurationSec = durationSec,
                            onProgress = { text, pct ->
                                _state.value = JobState.Running(text, pct)
                                updateNotification(text, pct)
                            }
                        )
                        _state.value = JobState.Success(
                            uri = result.uri,
                            displayName = result.displayName,
                            mimeType = result.mimeType,
                            sizeBytes = result.sizeBytes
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
                    acquire(120L * 60L * 1000L) // max 2 hours safety cap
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

        const val EXTRA_URL = "extra_url"
        const val EXTRA_IS_RANGE = "extra_is_range"
        const val EXTRA_START_SEC = "extra_start_sec"
        const val EXTRA_END_SEC = "extra_end_sec"
        const val EXTRA_REPEATS = "extra_repeats"
        const val EXTRA_FORMAT = "extra_format"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_DURATION_SEC = "extra_duration_sec"

        private val _state = MutableStateFlow<JobState>(JobState.Idle)
        val state: StateFlow<JobState> = _state

        fun clearTerminalState() {
            if (_state.value !is JobState.Running) {
                _state.value = JobState.Idle
            }
        }
    }
}
