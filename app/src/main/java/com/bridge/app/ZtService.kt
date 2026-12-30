package com.bridge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.zerotier.sockets.ZeroTierNative as Zt
import com.zerotier.sockets.ZeroTierNode
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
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
 * Встроенный ZeroTier (libzt) использует системную маршрутизацию Android,
 * в том числе активный VPN, если он обслуживает приложение.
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
        val session = ++generation
        val freshStart = !active
        active = true
        thread {
            runCatching {
                val requested = java.lang.Long.parseUnsignedLong(nwid, 16)
                synchronized(lock) {
                    if (generation != session) return@thread
                    if (node == null) {
                        val n = ZeroTierNode()
                        n.initFromStorage(filesDir.resolve("zerotier").apply { mkdirs() }.absolutePath)
                        n.start()
                        node = n
                    }
                    if (network != 0L && (freshStart || network != requested)) {
                        clearForwards()
                        node?.leave(network)
                    }
                    network = requested
                }
                // Ждём выхода в сеть, затем вступаем в сеть.
                var tries = 0
                while (generation == session && !node!!.isOnline && tries++ < 120) Thread.sleep(500)
                synchronized(lock) {
                    if (generation != session) return@thread
                    node!!.join(requested)
                    applyForwards(this)
                }
            }.onFailure { if (generation == session) lastError = "ZeroTier: ${it.message}" }
        }
        return START_STICKY
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("zt", "ZeroTier", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "zt")
            .setContentTitle("Dimobox Bridge ${BuildConfig.VERSION_NAME}")
            .setContentText("Работает мост ZeroTier")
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
        // Only the main thread advances the generation. Old startup jobs must
        // not join a network or reopen its local ports after a stop/restart.
        @Volatile private var generation = 0L
        private val listeners = mutableMapOf<Int, Forward>()

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)

        fun start(ctx: Context, networkId: String) {
            lastError = null
            prefs(ctx).edit().putString("ztNetwork", networkId).apply()
            ctx.startForegroundService(Intent(ctx, ZtService::class.java).putExtra("network", networkId))
        }

        fun stop(ctx: Context) = ctx.startService(Intent(ctx, ZtService::class.java).setAction(ACTION_STOP))

        private fun shutdown() {
            if (!active) return
            active = false
            val session = ++generation
            thread {
                synchronized(lock) {
                    if (generation != session) return@thread
                    clearForwards()
                    if (network != 0L) runCatching { node?.leave(network) }
                    network = 0L
                }
            }
        }

        fun state(): ZtState {
            val n = node ?: return ZtState()
            if (!active) return ZtState()
            val ready = runCatching { n.isNetworkTransportReady(network) }.getOrDefault(false)
            val ip = if (ready) runCatching { n.getIPv4Address(network)?.hostAddress }.getOrNull().orEmpty() else ""
            return ZtState(true, n.isOnline, java.lang.Long.toHexString(n.id).padStart(10, '0'), ready, ip,
                synchronized(lock) { listeners.keys.toSet() })
        }

        private fun clearForwards() {
            listeners.values.forEach { it.close() }
            listeners.clear()
        }

        fun applyForwards(ctx: Context) = synchronized(lock) {
            if (!active || network == 0L) return@synchronized
            val configured = Forwards.load(ctx, Forwards.ZT).associate { it.local to it.target }
            for ((port, old) in listeners.toMap()) {
                if (old.target == configured[port] && !old.server.isClosed) continue
                listeners.remove(port)
                old.close()
            }
            val errors = mutableListOf<String>()
            for ((port, target) in configured) {
                if (port in listeners) continue
                runCatching {
                    val forward = Forward(port, target)
                    runCatching { forward.listen() }.onFailure { forward.close() }.getOrThrow()
                    listeners[port] = forward
                }.onFailure { errors.add("Порт $port: ${it.message}") }
            }
            lastError = errors.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }

        private class Forward(local: Int, val target: String) {
            private val host = target.substringBeforeLast(':')
            private val port = target.substringAfterLast(':').toInt().also { require(it in 1..65535) }
            private val clients = ConcurrentHashMap.newKeySet<Socket>()
            val server = ServerSocket(local, 32, InetAddress.getByName("127.0.0.1"))

            fun listen() = thread(isDaemon = true, name = "zt-listen") {
                try {
                    while (!server.isClosed) {
                        val client = runCatching { server.accept() }.getOrNull() ?: break
                        clients.add(client)
                        thread(isDaemon = true, name = "zt-forward") {
                            try {
                                client.use { if (!server.isClosed) pipe(it, host, port) }
                            } catch (_: IOException) {
                                // The local client or remote endpoint disconnected.
                            } finally {
                                clients.remove(client)
                            }
                        }
                    }
                } finally {
                    close()
                }
            }

            fun close() {
                runCatching { server.close() }
                clients.forEach { runCatching { it.close() } }
            }
        }

        private fun pipe(client: Socket, host: String, port: Int) {
            client.tcpNoDelay = true
            val address = InetAddress.getByName(host)
            val family = if (address is Inet6Address) Zt.ZTS_AF_INET6 else Zt.ZTS_AF_INET
            if (client.isClosed) return
            val fd = Zt.zts_bsd_socket(family, Zt.ZTS_SOCK_STREAM, 0)
            if (fd < 0) return
            try {
                if (Zt.zts_connect(fd, address.hostAddress, port, 20_000) < 0 || client.isClosed) return
                Zt.zts_set_no_delay(fd, 1)
                // Periodically check for cancellation without closing a descriptor
                // while another thread is blocked in a native socket operation.
                if (Zt.zts_set_recv_timeout(fd, 2, 0) < 0 || Zt.zts_set_send_timeout(fd, 2, 0) < 0) return
                relayZeroTier(
                    client, -Zt.ZTS_EAGAIN,
                    send = { data, length -> Zt.zts_bsd_write_offset(fd, data, 0, length) },
                    finishSending = {
                        if (Zt.zts_bsd_shutdown(fd, Zt.ZTS_SHUT_WR) < 0) throw IOException("ZeroTier shutdown")
                    },
                    receive = { Zt.zts_bsd_read_offset(fd, it, 0, it.size) },
                )
            } finally {
                Zt.zts_bsd_close(fd)
            }
        }
    }
}
