package com.bridge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.openrad.mobile.engine.CommandResult
import com.openrad.mobile.engine.Engine
import com.openrad.mobile.engine.EngineConfig
import com.openrad.mobile.engine.EngineListener
import com.openrad.mobile.engine.EngineState
import com.openrad.mobile.engine.Ip
import com.openrad.mobile.engine.NetworkOperation
import com.openrad.mobile.vpn.WifiNetworkPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tsbridge.RadminStack
import tsbridge.Tsbridge
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

data class RadState(
    val running: Boolean = false,
    val engine: EngineState = EngineState(),
    val ready: Boolean = false,
    val activePorts: Set<Int> = emptySet(),
    val joining: Boolean = false,
    val joinMessage: String? = null,
    val forwardError: String? = null,
) {
    val error get() = engine.error ?: forwardError
}

/** Keeps the Kotlin OpenRad engine and its userspace TCP stack alive together. */
class RadService : Service() {
    @Volatile private var stack: RadminStack? = null
    private var engine: Engine? = null
    private var policy: WifiNetworkPolicy? = null
    private var stackVip: Int? = null
    private val requestedVip = AtomicReference<Int?>()
    private val activeForwards = mutableMapOf<Int, String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notification())
        if (current === this) return START_STICKY
        current = this
        mutableState.value = RadState(running = true)
        worker.execute { if (current === this) startEngine() }
        return START_STICKY
    }

    private fun startEngine() {
        try {
            val wifi = WifiNetworkPolicy(this)
            // Without socket protection, ordinary transport sockets follow Android's default
            // network (including Happ). When Happ is selected, use Radmin's relay path.
            val useHapp = getSharedPreferences("bridge", MODE_PRIVATE).getBoolean("useHapp", true)
            val config = EngineConfig(nodeName = "dimobox-bridge", forceRelay = useHapp, outgoingBroadcasts = false)
            val session = Engine(config, RadIdentityStore(applicationContext), object : EngineListener {
                override fun onState(state: EngineState) {
                    publish { copy(engine = state) }
                    val vip = state.vip.takeIf { state.phase == EngineState.Phase.ONLINE }
                    if (requestedVip.getAndSet(vip) != vip) {
                        worker.execute { if (current === this@RadService) refreshStack() }
                    }
                    if (state.phase == EngineState.Phase.ERROR) {
                        mainExecutorCompat { if (current === this@RadService) stopSelf() }
                    }
                }

                override fun onPacket(packet: ByteArray) {
                    stack?.injectPacket(packet)
                }
            }, networkPolicy = wifi)
            policy = wifi
            engine = session
            wifi.start(session::networkChanged)
            session.tunAttached = true
            session.start()
        } catch (e: Exception) {
            publish { copy(engine = EngineState(EngineState.Phase.ERROR, e.message ?: "Ошибка запуска Radmin VPN")) }
            mainExecutorCompat { if (current === this) stopSelf() }
        }
    }

    private fun refreshStack() {
        val vip = requestedVip.get()
        if (vip != stackVip) {
            closeStack()
            val session = engine
            if (vip != null && session != null) {
                try {
                    stack = Tsbridge.newRadminStack(Ip.format(vip)) { data ->
                        if (current === this && requestedVip.get() == vip) session.sendIp(data, data.size)
                    }
                    stackVip = vip
                } catch (e: Exception) {
                    publish { copy(ready = false, forwardError = e.message ?: "Не удалось создать TCP-интерфейс") }
                    return
                }
            }
        }
        val tcp = stack
        if (tcp == null) {
            publish { copy(ready = false, activePorts = emptySet(), forwardError = null) }
            return
        }
        val configured = Forwards.load(this, Forwards.RAD).associate { it.local to it.target }
        for (port in activeForwards.keys.toList()) {
            if (activeForwards[port] == configured[port]) continue
            tcp.removeForward(port.toLong())
            activeForwards.remove(port)
        }
        val errors = mutableListOf<String>()
        for ((port, target) in configured) {
            if (activeForwards.containsKey(port)) continue
            try {
                tcp.addForward(port.toLong(), target)
                activeForwards[port] = target
            } catch (e: Exception) {
                errors.add("Порт $port: ${e.message.orEmpty()}")
            }
        }
        publish {
            copy(ready = true, activePorts = activeForwards.keys.toSet(),
                forwardError = errors.takeIf { it.isNotEmpty() }?.joinToString("\n"))
        }
    }

    private fun closeStack() {
        val stale = stack
        stack = null
        stackVip = null
        activeForwards.clear()
        stale?.close()
    }

    private fun joinNetwork(name: String, password: CharArray?) {
        val session = engine
        if (current !== this || session == null || state.value.joining || !state.value.ready) {
            password?.fill('\u0000')
            return
        }
        publish { copy(joining = true, joinMessage = null) }
        session.join(name, password) { result ->
            val message = when (result) {
                is CommandResult.Failed -> result.message
                is CommandResult.Network -> when (val outcome = result.outcome) {
                    is NetworkOperation.Outcome.Joined -> if (outcome.pendingApproval) {
                        "Ожидает подтверждения владельца сети"
                    } else {
                        "Вы в сети «${outcome.network.name}»"
                    }
                    else -> "Операция завершена"
                }
                else -> "Операция завершена"
            }
            publish { copy(joining = false, joinMessage = message) }
        }
    }

    override fun onDestroy() {
        if (current === this) {
            current = null
            val fatal = state.value.engine.takeIf { it.phase == EngineState.Phase.ERROR }
            mutableState.value = RadState(engine = fatal ?: EngineState())
        }
        worker.execute {
            closeStack()
            policy?.stop()
            engine?.stop()
        }
        super.onDestroy()
    }

    private fun publish(update: RadState.() -> RadState) {
        mutableState.update { if (current === this) it.update() else it }
    }

    private fun mainExecutorCompat(action: () -> Unit) {
        android.os.Handler(mainLooper).post { action() }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Radmin VPN", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(this, NOTIFICATION_ID,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, NOTIFICATION_ID,
            Intent(this, RadService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Dimobox Bridge")
            .setContentText("Работает мост Radmin VPN")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Отключить", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val ACTION_STOP = "com.dimobox.bridge.STOP_RADMIN"
        private const val CHANNEL = "radmin"
        private const val NOTIFICATION_ID = 3
        private val worker = Executors.newSingleThreadExecutor()
        @Volatile private var current: RadService? = null
        private val mutableState = MutableStateFlow(RadState())
        val state = mutableState.asStateFlow()

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, RadService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, RadService::class.java))
        }

        fun applyForwards() {
            val service = current ?: return
            worker.execute { if (current === service) service.refreshStack() }
        }

        fun join(name: String, password: CharArray?) {
            val service = current
            if (service == null) password?.fill('\u0000')
            else worker.execute { service.joinNetwork(name, password) }
        }
    }
}
