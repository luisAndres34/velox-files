package com.velox.files.viewer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.velox.files.R
import java.io.File

/**
 * Lightweight background audio playback ForegroundService (`mediaPlayback`) for Velox Media Player.
 * Keeps audio playing when the user switches apps or locks the screen, with Play/Pause & Stop actions.
 */
class VeloxAudioService : Service() {

    companion object {
        private const val CHANNEL_ID = "velox_audio_playback"
        private const val NOTIF_ID = 4109
        const val ACTION_PLAY_PATH = "com.velox.files.AUDIO_PLAY_PATH"
        const val ACTION_TOGGLE = "com.velox.files.AUDIO_TOGGLE"
        const val ACTION_STOP = "com.velox.files.AUDIO_STOP"
        const val EXTRA_PATH = "extra_audio_path"
        const val EXTRA_URI = "extra_audio_uri"
        const val EXTRA_TITLE = "extra_audio_title"
        const val EXTRA_SEEK_MS = "extra_audio_seek_ms"
        const val EXTRA_SPEED = "extra_audio_speed"

        @Volatile var activePlayer: MediaPlayer? = null
            private set
        @Volatile var currentTitle: String = ""
            private set
        @Volatile var currentPath: String? = null
            private set
        @Volatile var currentSpeed: Float = 1.0f
            private set
        @Volatile var isLoopingAudio: Boolean = false

        fun startBackgroundAudio(
            context: Context,
            path: String?,
            uriStr: String?,
            title: String,
            seekMs: Int,
            speed: Float
        ) {
            val intent = Intent(context, VeloxAudioService::class.java).apply {
                action = ACTION_PLAY_PATH
                putExtra(EXTRA_PATH, path)
                putExtra(EXTRA_URI, uriStr)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SEEK_MS, seekMs)
                putExtra(EXTRA_SPEED, speed)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, VeloxAudioService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(intent) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        when (intent?.action) {
            ACTION_STOP -> {
                releasePlayer()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                activePlayer?.let { mp ->
                    if (mp.isPlaying) mp.pause() else mp.start()
                    postNotification(mp.isPlaying)
                }
                return START_STICKY
            }
            ACTION_PLAY_PATH -> {
                val path = intent.getStringExtra(EXTRA_PATH)
                val uriStr = intent.getStringExtra(EXTRA_URI)
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifEmpty {
                    path?.let { File(it).name } ?: "Audio"
                }
                val seekMs = intent.getIntExtra(EXTRA_SEEK_MS, 0)
                val speed = intent.getFloatExtra(EXTRA_SPEED, 1.0f)
                startPlayback(path, uriStr, title, seekMs, speed)
            }
        }
        return START_STICKY
    }

    private fun startPlayback(path: String?, uriStr: String?, title: String, seekMs: Int, speed: Float) {
        releasePlayer()
        currentTitle = title
        currentPath = path
        currentSpeed = speed

        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            isLooping = isLoopingAudio
            setOnCompletionListener {
                if (!isLooping) {
                    postNotification(false)
                }
            }
        }
        try {
            if (!path.isNullOrEmpty() && File(path).exists()) {
                mp.setDataSource(path)
            } else if (!uriStr.isNullOrEmpty()) {
                mp.setDataSource(this, Uri.parse(uriStr))
            } else {
                mp.release()
                stopSelf()
                return
            }
            mp.prepare()
            if (seekMs > 0 && seekMs < mp.duration) mp.seekTo(seekMs)
            runCatching {
                mp.playbackParams = PlaybackParams().setSpeed(speed)
            }
            mp.start()
            activePlayer = mp
            startFg(buildNotification(true))
        } catch (_: Throwable) {
            runCatching { mp.release() }
            stopSelf()
        }
    }

    private fun releasePlayer() {
        val mp = activePlayer
        activePlayer = null
        if (mp != null) {
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
    }

    override fun onDestroy() {
        releasePlayer()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Reproducción de audio Velox",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun startFg(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun postNotification(isPlaying: Boolean) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(isPlaying))
    }

    private fun buildNotification(isPlaying: Boolean): Notification {
        val openIntent = Intent(this, MediaPlayerActivity::class.java).apply {
            putExtra(MediaPlayerActivity.EXTRA_PATH, currentPath)
            putExtra(MediaPlayerActivity.EXTRA_IS_AUDIO, true)
            putExtra(MediaPlayerActivity.EXTRA_ATTACH_BACKGROUND, true)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val togglePi = PendingIntent.getService(
            this, 1,
            Intent(this, VeloxAudioService::class.java).apply { action = ACTION_TOGGLE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 2,
            Intent(this, VeloxAudioService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(currentTitle.ifEmpty { "Velox Audio" })
            .setContentText(if (isPlaying) "Reproduciendo en segundo plano (${currentSpeed}×)" else "En pausa")
            .setOngoing(isPlaying)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .addAction(0, if (isPlaying) "Pausar" else "Reanudar", togglePi)
            .addAction(0, "Detener", stopPi)
            .build()
    }
}
