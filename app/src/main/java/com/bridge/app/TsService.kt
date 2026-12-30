package com.bridge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.net.NetworkInterface
import java.util.concurrent.Executors

/** Проброс: 127.0.0.1:local → target ("host:port" в tailnet). */
data class Fwd(val local: Int, val target: String)

object Forwards {
    const val TS = "forwards"
    const val ZT = "forwards_zt"
    const val RAD = "forwards_radmin"

    fun load(ctx: Context, key: String): List<Fwd> =
        ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE).getString(key, "")!!
            .split(";").mapNotNull { e -> e.split("=").takeIf { it.size == 2 }?.let { Fwd(it[0].toIntOrNull() ?: return@mapNotNull null, it[1]) } }

    fun save(ctx: Context, key: String, list: List<Fwd>) =
        ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit()
            .putString(key, list.joinToString(";") { "${it.local}=${it.target}" }).apply()
}

/** Держит встроенный Tailscale живым, пока пользователь сидит в RVNC и других приложениях. */
class TsService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var stopRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            release()
            requestStop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        stopRequested = false
        startForeground(1, notification())
        // Без wake lock HyperOS/MIUI усыпляет процесс, пока открыт RVNC или погашен экран.
        if (wake == null) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dimobox:ts").apply { acquire() }
        // При смене сети или переподключении VPN передаём обновлённые интерфейсы.
        if (netCallback == null) netCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                runCatching { tsbridge.Tsbridge.setInterfaces(interfaces()) }
            }
        }.also { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(it) }
        val key = intent?.getStringExtra("authKey").orEmpty()
        val host = hostname(this)
        worker.execute {
            runCatching {
                tsbridge.Tsbridge.setInterfaces(interfaces())
                tsbridge.Tsbridge.start(filesDir.resolve("tailscale").apply { mkdirs() }.absolutePath, host, key)
                applyForwards(this)
            }.onFailure { lastError = it.message }
        }
        return START_STICKY
    }

    private fun release() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        netCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        netCallback = null
    }

    private fun requestStop() {
        if (stopRequested) return
        stopRequested = true
        worker.execute { tsbridge.Tsbridge.stop() }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ts", "Tailscale", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "ts")
            .setContentTitle("Dimobox Bridge ${BuildConfig.VERSION_NAME}")
            .setContentText("Работает мост Tailscale")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        release()
        requestStop()
        super.onDestroy()
    }

    companion object {
        // A stop must complete before a later start, even across service instances.
        private val worker = Executors.newSingleThreadExecutor()
        const val ACTION_STOP = "stop"
        const val DEFAULT_HOST = "dimobox-bridge"
        @Volatile var lastError: String? = null

        fun hostname(ctx: Context): String =
            ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE).getString("tsHostname", DEFAULT_HOST)!!.ifBlank { DEFAULT_HOST }

        /** Имя узла в tailnet: строчные латинские буквы, цифры и дефис. */
        fun sanitizeHostname(s: String) = s.lowercase().filter { it in 'a'..'z' || it.isDigit() || it == '-' }.take(63)

        fun start(ctx: Context, authKey: String) {
            lastError = null
            ctx.startForegroundService(Intent(ctx, TsService::class.java).putExtra("authKey", authKey))
        }

        fun stop(ctx: Context) = ctx.startService(Intent(ctx, TsService::class.java).setAction(ACTION_STOP))

        /** Порт SOCKS5-прокси Tailscale, 0 — выключен. */
        fun socksPort(ctx: Context) = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE).getInt("tsSocks", 0)

        fun refreshPorts(ctx: Context) = worker.execute { applyForwards(ctx) }

        /** Применяет оба способа доступа: пробросы портов и SOCKS5-прокси. */
        private fun applyForwards(ctx: Context) {
            val targets = JSONObject()
            Forwards.load(ctx, Forwards.TS).forEach { targets.put(it.local.toString(), it.target) }
            lastError = runCatching {
                tsbridge.Tsbridge.configurePorts(targets.toString(), socksPort(ctx).toLong())
            }.exceptionOrNull()?.message
        }

        /** Формат для tsbridge.SetInterfaces: name|index|mtu|up|loopback|addr/prefix,... */
        fun interfaces(): String = NetworkInterface.getNetworkInterfaces().toList().joinToString("\n") { ni ->
            val addrs = ni.interfaceAddresses.joinToString(",") {
                val host = it.address.hostAddress!!.substringBefore('%')
                "$host/${it.networkPrefixLength}"
            }
            "${ni.name}|${ni.index}|${ni.mtu}|${if (ni.isUp) 1 else 0}|${if (ni.isLoopback) 1 else 0}|$addrs"
        }
    }
}
