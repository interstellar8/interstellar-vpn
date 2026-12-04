package com.novavpn.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import androidx.core.app.NotificationCompat
import com.novavpn.app.MainActivity
import com.novavpn.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import novacore.Novacore

enum class VpnState {
    DISCONNECTED, CONNECTING, CONNECTED
}

class NovaVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        const val ACTION_CONNECT = "com.novavpn.app.CONNECT"
        const val ACTION_DISCONNECT = "com.novavpn.app.DISCONNECT"
        const val EXTRA_SERVER_NAME = "server_name"
        const val EXTRA_SERVER_CONFIG = "server_config"

        private const val CHANNEL_ID = "novavpn_channel"
        private const val NOTIFICATION_ID = 1001

        private val _vpnState = MutableStateFlow(VpnState.DISCONNECTED)
        val vpnState: StateFlow<VpnState> = _vpnState

        private val _connectedServerName = MutableStateFlow("")
        val connectedServerName: StateFlow<String> = _connectedServerName

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopVpn()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val serverName = intent.getStringExtra(EXTRA_SERVER_NAME) ?: "Server"
                val serverConfig = intent.getStringExtra(EXTRA_SERVER_CONFIG) ?: ""
                startVpn(serverName, serverConfig)
            }
        }
        return START_STICKY
    }

    private fun startVpn(serverName: String, serverConfig: String) {
        _vpnState.value = VpnState.CONNECTING
        _connectedServerName.value = serverName
        _lastError.value = null

        createNotificationChannel()
        val notification = buildNotification("در حال اتصال به $serverName...")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        serviceScope.launch {
            try {
                // Stop any existing core instance cleanly first
                runCatching { Novacore.stop() }

                val xrayJson = ConfigParser.toXrayJson(serverConfig)

                val builder = Builder()
                    .setSession("NovaVPN - $serverName")
                    .setMtu(1400) // Optimal MTU for LTE/5G to avoid fragmentation & save battery
                    .addAddress("10.0.0.2", 32)
                    .addDnsServer("1.1.1.1")
                    .addDnsServer("8.8.8.8")
                    .addRoute("0.0.0.0", 0)
                    .addDisallowedApplication(packageName) // Prevents VPN routing loop natively

                val vpnInterface = builder.establish()
                    ?: throw IllegalStateException("ساخت تونل VPN ممکن نشد")

                // Transfer FD ownership to tun2socks inside Go core
                val tunFd = vpnInterface.detachFd()
                Novacore.start(tunFd.toLong(), xrayJson)

                _vpnState.value = VpnState.CONNECTED
                updateNotification("متصل به $serverName")
            } catch (e: Exception) {
                e.printStackTrace()
                _lastError.value = "خطا در اتصال: ${e.message ?: "کانفیگ نامعتبر"}"
                stopVpn()
            }
        }
    }

    private fun stopVpn() {
        serviceScope.launch {
            runCatching { Novacore.stop() }
        }
        _vpnState.value = VpnState.DISCONNECTED
        _connectedServerName.value = ""
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        runCatching { Novacore.stop() }
        serviceScope.cancel()
        _vpnState.value = VpnState.DISCONNECTED
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NovaVPN Connection",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(statusText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, NovaVpnService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("NovaVPN")
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "قطع اتصال", disconnectIntent)
            .build()
    }
}
