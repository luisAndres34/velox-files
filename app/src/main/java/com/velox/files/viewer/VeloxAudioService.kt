package com.velox.files.viewer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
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
 * - Calls `startForeground()` immediately on `ACTION_PLAY_PATH` before async preparation (Android 12+ safe)
 * - Uses `prepareAsync()` to avoid Main Thread ANRs
 * - Manages `AudioFocusRequest` and `ACTION_AUDIO_BECOMING_NOISY` (headphone unplug)
 */
class VeloxAudioService : Service() {

    companion object {
        private const val CHANNEL_ID = "velox_audio_playback"
        private const val NOTIF_ID = 4109
        const val ACTION_PLAY_PATH = "com.velox.files.AUDIO_PLAY_PATH"
        const val ACTION_TOGGLE = "com.velox.files.AUDIO_TOGGLE"
        const val ACTION_SYNC_NOTIF = "com.velox.files.AUDIO_SYNC_NOTIF"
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

        fun syncNotification(context: Context) {
            val intent = Intent(context, VeloxAudioService::class.java).apply { action = ACTION_SYNC_NOTIF }
            runCatching { context.startService(intent) }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, VeloxAudioService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(intent) }
        }
    }

    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var noisyRegistered: Boolean = false

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        val mp = activePlayer ?: return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                if (mp.isPlaying) {
                    mp.pause()
                    postNotification(false)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (mp.isPlaying) {
                    mp.pause()
                    postNotification(false)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                runCatching { mp.setVolume(0.25f, 0.25f) }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                runCatching { mp.setVolume(1.0f, 1.0f) }
            }
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                activePlayer?.let { mp ->
                    if (mp.isPlaying) {
                        mp.pause()
                        postNotification(false)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel()
        when (intent.action) {
            ACTION_STOP -> {
                releasePlayer()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                activePlayer?.let { mp ->
                    if (mp.isPlaying) {
                        mp.pause()
                    } else {
                        requestFocus()
                        mp.start()
                    }
                    postNotification(mp.isPlaying)
                }
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOTIF -> {
                activePlayer?.let { mp -> postNotification(runCatching { mp.isPlaying }.getOrDefault(false)) }
                return START_NOT_STICKY
            }
            ACTION_PLAY_PATH -> {
                val path = intent.getStringExtra(EXTRA_PATH)
                val uriStr = intent.getStringExtra(EXTRA_URI)
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifEmpty {
                    path?.let { File(it).name } ?: "Audio"
                }
                val seekMs = intent.getIntExtra(EXTRA_SEEK_MS, 0)
                val speed = intent.getFloatExtra(EXTRA_SPEED, 1.0f)
                currentTitle = title
                currentPath = path
                currentSpeed = speed
                // Mandatory Android 12+ foreground promotion BEFORE any async or fallible work
                startFg(buildNotification(false))
                startPlaybackAsync(path, uriStr, seekMs, speed)
            }
        }
        return START_NOT_STICKY
    }

    private fun requestFocus() {
        val am = audioManager ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
        focusRequest = req
        am.requestAudioFocus(req)
    }

    private fun abandonFocus() {
        val am = audioManager ?: return
        focusRequest?.let { am.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun registerNoisy() {
        if (!noisyRegistered) {
            ContextCompat.registerReceiver(
                this,
                becomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyRegistered = true
        }
    }

    private fun unregisterNoisy() {
        if (noisyRegistered) {
            runCatching { unregisterReceiver(becomingNoisyReceiver) }
            noisyRegistered = false
        }
    }

    private fun startPlaybackAsync(path: String?, uriStr: String?, seekMs: Int, speed: Float) {
        releasePlayer()
        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            isLooping = isLoopingAudio
            setOnPreparedListener { ready ->
                if (activePlayer !== ready) {
                    runCatching { ready.release() }
                    return@setOnPreparedListener
                }
                if (seekMs > 0 && seekMs < ready.duration) ready.seekTo(seekMs)
                runCatching { ready.playbackParams = PlaybackParams().setSpeed(speed) }
                requestFocus()
                registerNoisy()
                ready.start()
                postNotification(true)
            }
            setOnCompletionListener {
                if (!isLooping) {
                    postNotification(false)
                }
            }
            setOnErrorListener { _, _, _ ->
                releasePlayer()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                true
            }
        }
        try {
            if (!path.isNullOrEmpty() && File(path).exists()) {
                mp.setDataSource(path)
            } else if (!uriStr.isNullOrEmpty()) {
                mp.setDataSource(this, Uri.parse(uriStr))
            } else {
                mp.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
            activePlayer = mp
            mp.prepareAsync()
        } catch (_: Throwable) {
            runCatching { mp.release() }
            activePlayer = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun releasePlayer() {
        unregisterNoisy()
        abandonFocus()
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
            .setSmallIcon(if (isPlaying) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause)
            .setContentTitle(currentTitle.ifEmpty { "Velox Audio" })
            .setContentText(if (isPlaying) "Reproduciendo en segundo plano (${currentSpeed}×)" else "En pausa")
            .setOngoing(isPlaying)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .setDeleteIntent(stopPi)
            .addAction(0, if (isPlaying) "Pausar" else "Reanudar", togglePi)
            .addAction(0, "Detener", stopPi)
            .build()
    }
}
