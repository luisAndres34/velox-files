package com.velox.files.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.velox.files.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * `dataSync` ForegroundService that keeps long copy/move/compress/extract transfers alive
 * when the user switches apps and shows live progress, MB/s, ETA, and a Cancel action.
 */
class VeloxTransferService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var lastNotifyMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_ACTIVE) {
            TransferManager.cancelActive()
            return START_NOT_STICKY
        }

        val initial = TransferManager.state.value
        val notif = buildNotification(initial)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
            // Fallback gracefully if system restricts FGS transition
        }

        if (observerJob == null) {
            observerJob = serviceScope.launch {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                TransferManager.state.collect { snap ->
                    if (snap == null) {
                        ServiceCompat.stopForeground(this@VeloxTransferService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return@collect
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastNotifyMs >= 350L || snap.isCancelling || snap.percent >= 100) {
                        lastNotifyMs = now
                        nm.notify(NOTIF_ID, buildNotification(snap))
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        observerJob?.cancel()
        observerJob = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Transferencias de archivos",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Progreso de copia, movimiento, compresión y extracción"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(snap: TransferSnapshot?): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, VeloxTransferService::class.java).apply {
            action = ACTION_CANCEL_ACTIVE
        }
        val cancelPi = PendingIntent.getService(
            this,
            11,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = snap?.title ?: "Preparando transferencia…"
        val text = snap?.subtitle ?: "Iniciando…"
        val indeterminate = snap == null || snap.percent < 0
        val pct = snap?.percent?.coerceIn(0, 100) ?: 0

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(if (!indeterminate) "$title ($pct%)" else title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(contentPi)
            .setProgress(100, pct, indeterminate)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (snap == null || !snap.isCancelling) {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Cancelar",
                cancelPi
            )
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "velox_transfers"
        private const val NOTIF_ID = 4091
        private const val ACTION_CANCEL_ACTIVE = "com.velox.files.action.CANCEL_TRANSFER"

        fun start(context: Context) {
            val intent = Intent(context, VeloxTransferService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Throwable) {
                // Even if FGS launch is denied in rare background state, TransferManager still executes
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, VeloxTransferService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
