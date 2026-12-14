package com.bridge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.zerotier.sockets.ZeroTierNode
import com.zerotier.sockets.ZeroTierSocket
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

data class ZtState(
    val running: Boolean = false,
    val online: Boolean = false,
    val nodeId: String = "",
    val ready: Boolean = false,
    val ip: String = "",
    val activePorts: Set<Int> = emptySet(),
)

/**
 * Встроенный ZeroTier (libzt). VPN не занимает: UDP-трафик узла идёт обычными сокетами,
 * то есть через VPN Happ, а устройства сети доступны через локальные порты.
 */
class ZtService : Service() {
    private var wake: android.os.PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseWake()
            shutdown()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(2, notification())
        if (wake == null) wake = getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "dimobox:zt").apply { acquire() }
        val nwid = intent?.getStringExtra("network") ?: prefs(this).getString("ztNetwork", "")!!
        thread {
            runCatching {
                synchronized(lock) {
                    if (node == null) {
                        val n = ZeroTierNode()
                        n.initFromStorage(filesDir.resolve("zerotier").apply { mkdirs() }.absolutePath)
                        n.start()
                        node = n
                    }
                    network = java.lang.Long.parseUnsignedLong(nwid, 16)
                }
                // Ждём выхода в сеть, затем вступаем в сеть.
                var tries = 0
                while (!node!!.isOnline && tries++ < 120) Thread.sleep(500)
                node!!.join(network)
                applyForwards(this)
            }.onFailure { lastError = "ZeroTier: ${it.message}" }
        }
        return START_STICKY
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("zt", "ZeroTier", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "zt")
            .setContentTitle("Dimobox Bridge")
            .setContentText("ZeroTier работает через Happ")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun releaseWake() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
    }

    override fun onDestroy() {
        releaseWake()
        shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "stop"
        @Volatile var lastError: String? = null
        private val lock = Any()
        // libzt — синглтон на процесс: после stop() узел заново не стартует, поэтому держим его до конца процесса.
        @Volatile private var node: ZeroTierNode? = null
        @Volatile private var network = 0L
        @Volatile private var active = false
        private val listeners = mutableMapOf<Int, ServerSocket>()

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)

        fun start(ctx: Context, networkId: String) {
            lastError = null
            active = true
            prefs(ctx).edit().putString("ztNetwork", networkId).apply()
            ctx.startForegroundService(Intent(ctx, ZtService::class.java).putExtra("network", networkId))
        }

        fun stop(ctx: Context) = ctx.startService(Intent(ctx, ZtService::class.java).setAction(ACTION_STOP))

        private fun shutdown() {
            active = false
            thread {
                clearForwards()
                runCatching { node?.leave(network) }
            }
        }

        fun state(): ZtState {
            val n = node ?: return ZtState()
            if (!active) return ZtState()
            val ready = runCatching { n.isNetworkTransportReady(network) }.getOrDefault(false)
            val ip = if (ready) runCatching { n.getIPv4Address(network)?.hostAddress }.getOrNull().orEmpty() else ""
            return ZtState(true, n.isOnline, java.lang.Long.toHexString(n.id).padStart(10, '0'), ready, ip,
                synchronized(listeners) { listeners.keys.toSet() })
        }

        private fun clearForwards() = synchronized(listeners) {
            listeners.values.forEach { runCatching { it.close() } }
            listeners.clear()
        }

        fun applyForwards(ctx: Context) {
            clearForwards()
            Forwards.load(ctx, Forwards.ZT).forEach { f ->
                runCatching {
                    val (host, port) = f.target.substringBeforeLast(':') to f.target.substringAfterLast(':').toInt()
                    val ss = ServerSocket(f.local, 16, InetAddress.getByName("127.0.0.1"))
                    synchronized(listeners) { listeners[f.local] = ss }
                    thread(isDaemon = true) {
                        while (!ss.isClosed) {
                            val c = runCatching { ss.accept() }.getOrNull() ?: break
                            thread(isDaemon = true) { pipe(c, host, port) }
                        }
                    }
                }.onFailure { lastError = "Порт ${f.local}: ${it.message}" }
            }
        }

        private fun pipe(c: Socket, host: String, port: Int) {
            val r = runCatching { ZeroTierSocket(host, port) }.getOrElse { c.close(); return }
            fun copy(i: InputStream, o: OutputStream) = thread(isDaemon = true) {
                runCatching { i.copyTo(o, 16 * 1024) }
                runCatching { c.close() }; runCatching { r.close() }
            }
            copy(c.getInputStream(), r.outputStream)
            copy(r.inputStream, c.getOutputStream())
        }
    }
}
