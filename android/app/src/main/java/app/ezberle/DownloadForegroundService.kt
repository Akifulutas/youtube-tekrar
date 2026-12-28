package app.ezberle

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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeJob: Job? = null
    private var latestStartId: Int = 0
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_CANCEL -> {
                MediaEngine.cancelCurrent()
                activeJob?.cancel()
                activeJob = null
                mainHandler.removeCallbacksAndMessages(null)
                releaseWakeLock()
                _state.value = JobState.Idle
                stopForeground(STOP_FOREGROUND_REMOVE)
                cancelNotification()
                stopSelf(latestStartId)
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

                val sources = urls.indices.map { i ->
                    VideoSourceSpec(
                        url = urls[i],
                        isRange = isRanges.getOrElse(i) { false },
                        startSec = starts.getOrElse(i) { 0L },
                        endSec = ends.getOrElse(i) { 0L }
                    )
                }

                val repeats = intent.getIntExtra(EXTRA_REPEATS, 1)
                val format = intent.getStringExtra(EXTRA_FORMAT) ?: "mp3"

                val preparing = getString(R.string.step_preparing)
                startForegroundCompat(buildNotification(preparing, -1))
                acquireWakeLock()
                _state.value = JobState.Running(preparing, -1)

                lateinit var job: Job
                job = serviceScope.launch(start = CoroutineStart.LAZY) {
                    var terminalState: JobState? = null
                    try {
                        // Process-wide mutex keeps cancelled runs from overlapping with a new download
                        val result = engineMutex.withLock {
                            runInterruptible {
                                MediaEngine.downloadMergeAndRepeat(
                                    context = applicationContext,
                                    sources = sources,
                                    repeats = repeats,
                                    format = format,
                                    onProgress = { text, pct ->
                                        mainHandler.post {
                                            if (activeJob === job) {
                                                _state.value = JobState.Running(text, pct)
                                                updateNotification(text, pct)
                                            }
                                        }
                                    }
                                )
                            }
                        }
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
                        terminalState = JobState.Success(
                            uri = result.uri,
                            displayName = result.displayName,
                            mimeType = result.mimeType,
                            sizeBytes = result.sizeBytes,
                            libraryItem = libItem
                        )
                    } catch (err: Throwable) {
                        terminalState = if (err is CancellationException || err is MediaEngine.UserCanceledException) {
                            JobState.Idle
                        } else {
                            JobState.Error(
                                (err as? MediaEngine.FriendlyException)?.message ?: getString(R.string.error_generic)
                            )
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            if (activeJob === job) {
                                activeJob = null
                                mainHandler.removeCallbacksAndMessages(null)
                                terminalState?.let { _state.value = it }
                                releaseWakeLock()
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                stopSelf(latestStartId)
                            }
                        }
                    }
                }
                activeJob = job
                job.start()
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 limits background downloads to six hours a day and crashes apps that go on. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        MediaEngine.cancelCurrent()
        activeJob?.cancel()
        activeJob = null
        mainHandler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        _state.value = JobState.Error(getString(R.string.error_timeout))
        stopForeground(STOP_FOREGROUND_REMOVE)
        cancelNotification()
        stopSelf()
    }

    override fun onDestroy() {
        if (activeJob?.isActive == true) {
            MediaEngine.cancelCurrent()
            if (_state.value is JobState.Running) _state.value = JobState.Idle
        }
        activeJob = null
        mainHandler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ezberle::Download")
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
        val pendingOpen = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pendingCancel = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadForegroundService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_loop)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingOpen)
            .addAction(0, getString(R.string.btn_cancel), pendingCancel)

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

    private fun cancelNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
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

    companion object {
        private const val CHANNEL_ID = "downloads"
        private const val NOTIF_ID = 1042

        const val ACTION_START = "app.ezberle.ACTION_START"
        const val ACTION_CANCEL = "app.ezberle.ACTION_CANCEL"

        const val EXTRA_URLS = "extra_urls"
        const val EXTRA_IS_RANGES = "extra_is_ranges"
        const val EXTRA_STARTS = "extra_starts"
        const val EXTRA_ENDS = "extra_ends"
        const val EXTRA_REPEATS = "extra_repeats"
        const val EXTRA_FORMAT = "extra_format"

        private val engineMutex = Mutex()
        private val _state = MutableStateFlow<JobState>(JobState.Idle)
        val state: StateFlow<JobState> = _state

        fun clearTerminalState() {
            if (_state.value !is JobState.Running) {
                _state.value = JobState.Idle
            }
        }
    }
}
