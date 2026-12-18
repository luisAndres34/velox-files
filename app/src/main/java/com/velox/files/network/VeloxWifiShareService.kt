package com.velox.files.network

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
import com.velox.files.WifiShareActivity
import com.velox.files.nativecore.VeloxNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

data class WifiShareState(
    val running: Boolean = false,
    val serverId: Long = 0L,
    val url: String = "",
    val ip: String = "",
    val port: Int = 8080,
    val rootPath: String = "",
    val readOnly: Boolean = false,
    val pin: String = "",
    val requests: Long = 0L,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L
)

object WifiShareController {
    private val _state = MutableStateFlow(WifiShareState())
    val state: StateFlow<WifiShareState> = _state.asStateFlow()

    fun detectLocalIpv4(): String {
        return try {
            var fallback: String? = null
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                val addrs = ni.inetAddresses.toList()
                for (a in addrs) {
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val host = a.hostAddress ?: continue
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("eth")) {
                            return host
                        }
                        if (a.isSiteLocalAddress && fallback == null) {
                            fallback = host
                        }
                    }
                }
            }
            fallback ?: "127.0.0.1"
        } catch (_: Throwable) {
            "127.0.0.1"
        }
    }

    fun startServer(context: Context, rootPath: String, readOnly: Boolean, pin: String): Boolean {
        stopServer(context)
        val res = VeloxNative.startWifiServer(rootPath, 8080, readOnly, pin) ?: return false
        if (res.size < 2 || res[0] <= 0L) return false
        val id = res[0]
        val port = res[1].toInt()
        val ip = detectLocalIpv4()
        val url = "http://$ip:$port"
        _state.value = WifiShareState(
            running = true,
            serverId = id,
            url = url,
            ip = ip,
            port = port,
            rootPath = rootPath,
            readOnly = readOnly,
            pin = pin
        )
        VeloxWifiShareService.start(context.applicationContext)
        return true
    }

    fun stopServer(context: Context) {
        val cur = _state.value
        if (cur.serverId != 0L) {
            VeloxNative.stopWifiServer(cur.serverId)
        }
        _state.value = WifiShareState(
            running = false,
            rootPath = cur.rootPath,
            readOnly = cur.readOnly,
            pin = cur.pin
        )
        VeloxWifiShareService.stop(context.applicationContext)
    }

    internal fun pollStats() {
        val cur = _state.value
        if (!cur.running || cur.serverId == 0L) return
        val expectedId = cur.serverId
        val stats = VeloxNative.getWifiServerStats(expectedId) ?: return
        if (stats.size >= 4) {
            val latest = _state.value
            if (latest.serverId == expectedId && latest.running) {
                _state.value = latest.copy(
                    requests = stats[0],
                    bytesSent = stats[1],
                    bytesReceived = stats[2],
                    running = stats[3] == 1L
                )
            }
        }
    }
}

class VeloxWifiShareService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            WifiShareController.stopServer(this)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification(WifiShareController.state.value)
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
        }

        if (pollJob == null) {
            pollJob = scope.launch {
                while (isActive) {
                    WifiShareController.pollStats()
                    if (!WifiShareController.state.value.running) {
                        ServiceCompat.stopForeground(this@VeloxWifiShareService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        break
                    }
                    delay(1000L)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        pollJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Compartir por Wi-Fi",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Servidor HTTP local para transferir archivos por Wi-Fi"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(st: WifiShareState): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            21,
            Intent(this, WifiShareActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this,
            22,
            Intent(this, VeloxWifiShareService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val body = if (st.pin.isNotEmpty()) "${st.url}  •  PIN: ${st.pin}" else st.url.ifEmpty { "Servidor activo" }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Compartiendo por Wi-Fi")
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Detener", stopPi)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "velox_wifi_share"
        private const val NOTIF_ID = 4092
        private const val ACTION_STOP = "com.velox.files.action.STOP_WIFI_SHARE"

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, VeloxWifiShareService::class.java))
            } catch (_: Throwable) {
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, VeloxWifiShareService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
