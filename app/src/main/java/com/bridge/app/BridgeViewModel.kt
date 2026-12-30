package com.bridge.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.openrad.mobile.engine.EngineState
import com.openrad.mobile.engine.Ip
import com.openrad.mobile.engine.Protocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.concurrent.thread

/** Mesh-движки встроены и используют обычные сокеты. */
enum class Mesh { NONE, TAILSCALE, ZEROTIER, RADMIN }

data class Peer(val name: String, val ip: String, val os: String, val online: Boolean)

data class TsState(
    val state: String = "Stopped",
    val authUrl: String = "",
    val ip: String = "",
    val peers: List<Peer> = emptyList(),
    val activePorts: Set<Int> = emptySet(),
    /** Порт, на котором сейчас реально слушает SOCKS5 (0 — не запущен). */
    val socksActive: Int = 0,
)

data class UiState(
    val requireVpn: Boolean = true,
    val mesh: Mesh = Mesh.TAILSCALE,
    val client: VpnClient = VpnClient.HAPP,
    val installed: Set<VpnClient> = emptySet(),
    val vpnUp: Boolean = false,
    val ts: TsState = TsState(),
    val zt: ZtState = ZtState(),
    val rad: RadState = RadState(),
    val ztNetwork: String = "",
    val radNetwork: String = "",
    val tsHostname: String = TsService.DEFAULT_HOST,
    /** Настроенный порт SOCKS5-прокси Tailscale, 0 — выключен. */
    val socksPort: Int = 0,
    /** Приложение исключено из экономии батареи — иначе система усыпляет мост в фоне. */
    val batteryOk: Boolean = true,
    val tsForwards: List<Fwd> = emptyList(),
    val ztForwards: List<Fwd> = emptyList(),
    val radForwards: List<Fwd> = emptyList(),
    val running: Boolean = false,
    val waitingForVpn: Boolean = false,
    val error: String? = null,
    val step: String = "Выберите комбинацию и нажмите «Подключить»",
) {
    val vpnOk get() = !requireVpn || vpnUp
    val meshOk get() = when (mesh) {
        Mesh.TAILSCALE -> ts.state == "Running"
        Mesh.ZEROTIER -> zt.ready && zt.ip.isNotEmpty()
        Mesh.RADMIN -> rad.ready && rad.engine.phase == EngineState.Phase.ONLINE
        Mesh.NONE -> true
    }
    val connected get() = (requireVpn || mesh != Mesh.NONE) && vpnOk && meshOk
    val connectedStep get() = if (mesh == Mesh.NONE) "Системный VPN активен" else "Мост активен"
    val buttonText get() = when {
        waitingForVpn -> "Отменить"
        mesh == Mesh.NONE && connected -> "Настройки VPN"
        canDisconnect -> "Отключить"
        running -> "Далее"
        else -> "Подключить"
    }
    val canDisconnect get() = connected || when (mesh) {
        Mesh.TAILSCALE -> ts.state != "Stopped"
        Mesh.ZEROTIER -> zt.running
        Mesh.RADMIN -> rad.running
        Mesh.NONE -> false
    }
    val ztNetworkValid get() = ztNetwork.length == 16 && ztNetwork.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
}

class BridgeViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    private val prefs = app.getSharedPreferences("bridge", Context.MODE_PRIVATE)
    private var openedAuthUrl = ""
    private var waitTimeout: Job? = null
    private var pendingAuthKey = ""

    val state = MutableStateFlow(
        UiState(
            requireVpn = prefs.requiresVpn(),
            client = VpnClient.fromPackage(prefs.getString("vpnClient", null)),
            mesh = Mesh.valueOf(prefs.getString("mesh", Mesh.TAILSCALE.name)!!),
            ztNetwork = prefs.getString("ztNetwork", "")!!,
            rad = RadService.state.value,
            radNetwork = prefs.getString("radNetwork", "").orEmpty(),
            tsHostname = TsService.hostname(app),
            socksPort = TsService.socksPort(app),
            tsForwards = Forwards.load(app, Forwards.TS),
            ztForwards = Forwards.load(app, Forwards.ZT),
            radForwards = Forwards.load(app, Forwards.RAD),
        )
    )

    init {
        viewModelScope.launch {
            RadService.state.collect { rad ->
                state.update { s ->
                    if (s.mesh != Mesh.RADMIN) return@update s.copy(rad = rad)
                    when {
                        rad.engine.phase == EngineState.Phase.ERROR ->
                            s.copy(rad = rad, running = false, step = "Не удалось подключить Radmin VPN", error = rad.error)
                        s.running && rad.ready && s.vpnOk ->
                            s.copy(rad = rad, running = false, step = "Мост активен", error = rad.error)
                        else -> s.copy(rad = rad, error = rad.error)
                    }
                }
            }
        }
    }

    fun setRequireVpn(enabled: Boolean) {
        cancelWait()
        save { copy(requireVpn = enabled, running = false, step = "Настройки VPN сохранены") }
    }

    fun selectClient(value: VpnClient) {
        if (state.value.client == value) return
        cancelWait()
        save { copy(client = value, running = false,
            step = if (vpnUp) "Системный VPN уже активен. Для смены откройте ${value.title}"
                   else "Выбран клиент ${value.title}") }
    }

    private fun cancelWait() {
        waitTimeout?.cancel()
        waitTimeout = null
        pendingAuthKey = ""
        state.update { it.copy(waitingForVpn = false) }
    }

    fun cancelVpnWait() {
        cancelWait()
        state.update { it.copy(running = false, step = "Ожидание VPN отменено") }
    }

    fun setMesh(m: Mesh) {
        if (state.value.mesh == m) return
        cancelWait()
        if (state.value.mesh == Mesh.RADMIN) RadService.stop(ctx)
        save { copy(mesh = m, running = false, step = "Выберите комбинацию и нажмите «Подключить»", error = null) }
    }
    fun setZtNetwork(v: String) = save { copy(ztNetwork = v.trim().lowercase().take(16)) }
    fun setRadNetwork(v: String) = save { copy(radNetwork = v.take(255)) }

    fun joinRadmin(password: String): Boolean {
        val name = state.value.radNetwork.trim()
        val validName = runCatching { Protocol.validateNetworkName(name) }.isSuccess
        if (!validName || password.isNotEmpty() && password.length !in 6..256) {
            state.update { it.copy(step = "Укажите название сети и пароль от 6 до 256 символов для частной сети") }
            return false
        }
        RadService.join(name, password.takeIf { it.isNotEmpty() }?.toCharArray())
        return true
    }

    /** Новое имя применяется при следующем запуске Tailscale (если узел не переименован вручную в админке). */
    fun setHostname(v: String) {
        val h = TsService.sanitizeHostname(v)
        prefs.edit().putString("tsHostname", h).apply()
        state.update { it.copy(tsHostname = h) }
    }

    /** 0 — выключить SOCKS5. Если Tailscale уже работает, применяется сразу. */
    fun setSocks(port: Int) {
        prefs.edit().putInt("tsSocks", port).apply()
        state.update { it.copy(socksPort = port) }
        if (state.value.ts.state != "Stopped") TsService.refreshPorts(ctx)
    }

    fun addTelegramProxy(port: Int) = runCatching {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("tg://socks?server=127.0.0.1&port=$port")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure { state.update { it.copy(step = "Telegram не найден") } }

    /** Перезапуск узла, чтобы новое имя ушло на сервер Tailscale. */
    fun restartTailscale() {
        TsService.stop(ctx)
        viewModelScope.launch {
            delay(1500)
            TsService.start(ctx, "")
        }
    }

    fun requestBatteryExemption() = runCatching {
        ctx.startActivity(
            Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun save(f: UiState.() -> UiState) {
        state.update(f)
        val s = state.value
        prefs.edit().putBoolean("requireVpn", s.requireVpn).putString("vpnClient", s.client.packageId)
            .putString("mesh", s.mesh.name)
            .putString("ztNetwork", s.ztNetwork).putString("radNetwork", s.radNetwork).apply()
    }

    fun addForward(mesh: Mesh, local: Int, target: String) {
        if (mesh == Mesh.RADMIN) {
            val ip = runCatching { Ip.parse(target.substringBeforeLast(':')) }.getOrNull()
            if (ip == null || (ip ushr 24) != 26 || ip == state.value.rad.engine.vip) {
                state.update { it.copy(step = "Укажите IP другого устройства в сети Radmin VPN (26.x.x.x)") }
                return
            }
        }
        setForwards(mesh, forwardsOf(mesh).filter { it.local != local } + Fwd(local, target))
    }

    fun removeForward(mesh: Mesh, local: Int) = setForwards(mesh, forwardsOf(mesh).filter { it.local != local })

    private fun forwardsOf(mesh: Mesh) = when (mesh) {
        Mesh.RADMIN -> state.value.radForwards
        Mesh.ZEROTIER -> state.value.ztForwards
        Mesh.TAILSCALE -> state.value.tsForwards
        Mesh.NONE -> emptyList()
    }

    private fun setForwards(mesh: Mesh, list: List<Fwd>) {
        when (mesh) {
            Mesh.RADMIN -> {
                Forwards.save(ctx, Forwards.RAD, list)
                state.update { it.copy(radForwards = list) }
                RadService.applyForwards()
            }
            Mesh.ZEROTIER -> {
                Forwards.save(ctx, Forwards.ZT, list)
                state.update { it.copy(ztForwards = list) }
                if (state.value.zt.running) thread { ZtService.applyForwards(ctx) }
            }
            Mesh.TAILSCALE -> {
                Forwards.save(ctx, Forwards.TS, list)
                state.update { it.copy(tsForwards = list) }
                if (state.value.ts.state != "Stopped") TsService.refreshPorts(ctx)
            }
            Mesh.NONE -> Unit
        }
    }

    fun refreshPackages() {
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
        val installed = VpnClient.entries.filterTo(mutableSetOf()) {
            ctx.packageManager.getLaunchIntentForPackage(it.packageId) != null
        }
        state.update { it.copy(installed = installed, batteryOk = pm.isIgnoringBatteryOptimizations(ctx.packageName)) }
    }

    private fun defaultNetworkIsVpn(): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    /** Вызывается только при открытом экране. Возврат из VPN-клиента не открывает его повторно. */
    suspend fun poll() {
        val mesh = state.value.mesh
        val ts = if (mesh == Mesh.TAILSCALE) withContext(Dispatchers.IO) {
            runCatching { parseTs(tsbridge.Tsbridge.status()) }.getOrDefault(TsState())
        } else null
        val zt = if (mesh == Mesh.ZEROTIER) withContext(Dispatchers.IO) {
            runCatching { ZtService.state() }.getOrDefault(ZtState())
        } else null
        val vpn = defaultNetworkIsVpn()
        state.update {
            val error = when (it.mesh) {
                Mesh.RADMIN -> it.rad.error
                Mesh.TAILSCALE -> TsService.lastError
                Mesh.ZEROTIER -> ZtService.lastError
                Mesh.NONE -> null
            }
            val next = it.copy(vpnUp = vpn, ts = ts ?: it.ts, zt = zt ?: it.zt, error = error)
            when {
                it.vpnOk && !next.vpnOk && (it.connected || it.running) ->
                    next.copy(step = "VPN недоступен для моста. Проверьте подключение и список исключений")
                !it.vpnOk && next.connected -> next.copy(step = next.connectedStep)
                else -> next
            }
        }
        if (state.value.waitingForVpn && vpn) {
            val key = pendingAuthKey
            cancelWait()
            startMesh(key)
            return
        }
        val s = state.value
        if (!s.vpnOk) return
        if (s.running && s.connected) state.update { it.copy(running = false, step = it.connectedStep) }
        else if (s.running && s.mesh == Mesh.ZEROTIER && s.zt.running) state.update {
            it.copy(step = when {
                !s.zt.online -> "ZeroTier выходит в сеть…"
                !s.zt.ready -> "Разрешите узел ${s.zt.nodeId} в панели вашей сети ZeroTier (галочка Auth)"
                else -> "Ждём IP-адрес в сети ZeroTier…"
            })
        }
        // Ссылку входа открываем один раз, дальше — кнопкой.
        if (s.running && s.mesh == Mesh.TAILSCALE && s.ts.state == "NeedsLogin" && s.ts.authUrl.isNotEmpty() && s.ts.authUrl != openedAuthUrl) {
            openedAuthUrl = s.ts.authUrl
            state.update { it.copy(step = "Войдите в Tailscale в браузере и вернитесь") }
            openUrl(s.ts.authUrl)
        }
    }

    private fun parseTs(json: String): TsState {
        val o = JSONObject(json)
        val peers = o.optJSONArray("peers")?.let { a ->
            (0 until a.length()).map { i -> a.getJSONObject(i).let { Peer(it.optString("name"), it.optString("ip"), it.optString("os"), it.optBoolean("online")) } }
        }.orEmpty().sortedWith(compareBy({ !it.online }, { it.name }))
        val ports = o.optJSONArray("forwards")?.let { a -> (0 until a.length()).map { a.getInt(it) }.toSet() }.orEmpty()
        return TsState(o.optString("state"), o.optString("authURL"), o.optString("ip"), peers, ports, o.optInt("socks"))
    }

    fun connect(authKey: String = "") {
        cancelWait()
        val vpn = defaultNetworkIsVpn()
        state.update { it.copy(running = true, vpnUp = vpn) }
        val s = state.value
        if (!s.vpnOk) {
            pendingAuthKey = if (s.mesh == Mesh.TAILSCALE) authKey else ""
            state.update { it.copy(waitingForVpn = true, step = "Включите VPN в ${it.client.title} и вернитесь сюда") }
            waitTimeout = viewModelScope.launch {
                delay(120_000L)
                cancelWait()
                state.update { it.copy(running = false, step = "Время ожидания VPN истекло. Нажмите «Подключить» ещё раз") }
            }
            openClient()
            return
        }
        startMesh(authKey)
    }

    private fun startMesh(authKey: String) {
        val s = state.value
        when {
            s.mesh == Mesh.NONE && !s.requireVpn ->
                state.update { it.copy(running = false, step = "Выберите сеть или включите VPN") }
            s.mesh == Mesh.TAILSCALE && !s.meshOk -> {
                if (s.ts.state == "Stopped") TsService.start(ctx, authKey)
                state.update { it.copy(step = "Подключаем Tailscale…") }
            }
            s.mesh == Mesh.ZEROTIER && !s.meshOk -> when {
                !s.ztNetworkValid -> state.update { it.copy(running = false, step = "Укажите Network ID ZeroTier (16 символов)") }
                !s.zt.running -> {
                    ZtService.start(ctx, s.ztNetwork)
                    state.update { it.copy(step = "Запускаем ZeroTier…") }
                }
            }
            s.mesh == Mesh.RADMIN && !s.meshOk -> {
                if (!s.rad.running) RadService.start(ctx)
                state.update { it.copy(step = "Подключаем Radmin VPN…") }
            }
            else -> state.update { it.copy(running = false, step = it.connectedStep) }
        }
    }

    fun disconnect() {
        val s = state.value
        cancelWait()
        state.update { it.copy(running = false, step = when {
            s.mesh == Mesh.NONE -> "Отключите VPN в приложении, где он запущен"
            s.vpnUp -> "Мост отключён. Системный VPN продолжает работать"
            else -> "Мост отключён"
        }) }
        when (s.mesh) {
            Mesh.TAILSCALE -> TsService.stop(ctx)
            Mesh.ZEROTIER -> ZtService.stop(ctx)
            Mesh.RADMIN -> RadService.stop(ctx)
            Mesh.NONE -> runCatching {
                ctx.startActivity(Intent(android.provider.Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { openClient() }
        }
    }

    fun logout() = thread { runCatching { tsbridge.Tsbridge.logout() } }

    fun openClient() {
        val client = state.value.client
        val intent = ctx.packageManager.getLaunchIntentForPackage(client.packageId)
        if (intent == null || runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure) {
            cancelWait()
            state.update { it.copy(running = false, step = "Не удалось открыть ${client.title}. Установите приложение или выберите другой клиент") }
        }
    }

    fun openUrl(url: String) = runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
