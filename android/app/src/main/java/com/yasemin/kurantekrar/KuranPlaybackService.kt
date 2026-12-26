package com.yasemin.kurantekrar

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.util.concurrent.Executors

/**
 * Lightweight Media3 MediaSessionService powering background & lock-screen playback
 * for both MP3 audio and MP4 video (continues playing audio seamlessly when screen is off).
 */
class KuranPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    /** Keeps the resume point fresh, so hours of listening survive the system killing the app. */
    private val savePositionTask = object : Runnable {
        override fun run() {
            mediaSession?.player?.let { persistCurrentPosition(it) }
            handler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttrs, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekBackIncrementMs(15_000L)
            .setSeekForwardIncrementMs(15_000L)
            .build()

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(savePositionTask)
                if (isPlaying) {
                    handler.postDelayed(savePositionTask, SAVE_INTERVAL_MS)
                } else {
                    persistCurrentPosition(player)
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                // Moving to another recording: a finished one starts over, a skipped one keeps its place
                if (oldPosition.mediaItemIndex == newPosition.mediaItemIndex) return
                val finished = reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
                savePosition(oldPosition.mediaItem?.mediaId, if (finished) 0L else oldPosition.positionMs)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) savePosition(player.currentMediaItem?.mediaId, 0L)
            }
        })

        val openPlayerIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_PLAYER, true)
        }
        val sessionActivity = PendingIntent.getActivity(
            this, 1099, openPlayerIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivity)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(savePositionTask)
        mediaSession?.run {
            persistCurrentPosition(player)
            player.release()
            release()
        }
        mediaSession = null
        ioExecutor.shutdown()
        super.onDestroy()
    }

    private fun persistCurrentPosition(player: Player) {
        val pos = player.currentPosition
        val nearEnd = player.duration > 0L && player.duration - pos < 5_000L
        if (pos > 0L) savePosition(player.currentMediaItem?.mediaId, if (nearEnd) 0L else pos)
    }

    private fun savePosition(uri: String?, positionMs: Long) {
        if (uri == null || ioExecutor.isShutdown) return
        ioExecutor.execute { LibraryRepository.updateLastPosition(applicationContext, uri, positionMs) }
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "extra_open_player"
        private const val SAVE_INTERVAL_MS = 15_000L
    }
}
