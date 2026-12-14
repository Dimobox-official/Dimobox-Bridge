package com.bridge.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.openrad.mobile.engine.EngineState
import com.openrad.mobile.engine.Ip
import com.openrad.mobile.engine.Protocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.concurrent.thread

/** Mesh-движки встроены и используют обычные сокеты. */
enum class Mesh { NONE, TAILSCALE, ZEROTIER, RADMIN }

/** Внешнее приложение: известные package name + подсказка для поиска по названию. */
data class AppSpec(val title: String, val packages: List<String>, val labelHint: String)

val HAPP = AppSpec("Happ", listOf("com.happproxy"), "happ")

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
    val useHapp: Boolean = true,
    val mesh: Mesh = Mesh.TAILSCALE,
    val happPkg: String? = null,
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
    val error: String? = null,
    val step: String = "Выберите комбинацию и нажмите «Подключить»",
) {
    val happOk get() = !useHapp || vpnUp
    val meshOk get() = when (mesh) {
        Mesh.TAILSCALE -> ts.state == "Running"
        Mesh.ZEROTIER -> zt.ready && zt.ip.isNotEmpty()
        Mesh.RADMIN -> rad.ready && rad.engine.phase == EngineState.Phase.ONLINE
        Mesh.NONE -> true
    }
    val connected get() = (useHapp || mesh != Mesh.NONE) && happOk && meshOk
    val canDisconnect get() = connected || mesh == Mesh.RADMIN && rad.running
    val ztNetworkValid get() = ztNetwork.length == 16 && ztNetwork.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
}

class BridgeViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    private val prefs = app.getSharedPreferences("bridge", Context.MODE_PRIVATE)
    private var openedAuthUrl = ""

    val state = MutableStateFlow(
        UiState(
            useHapp = prefs.getBoolean("useHapp", true),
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
        refreshPackages()
        viewModelScope.launch { while (true) { poll(); delay(2000) } }
        viewModelScope.launch {
            RadService.state.collect { rad ->
                state.update { s ->
                    if (s.mesh != Mesh.RADMIN) return@update s.copy(rad = rad)
                    when {
                        rad.engine.phase == EngineState.Phase.ERROR ->
                            s.copy(rad = rad, running = false, step = "Не удалось подключить Radmin VPN", error = rad.error)
                        s.running && rad.ready && s.happOk ->
                            s.copy(rad = rad, running = false, step = "Мост активен", error = rad.error)
                        else -> s.copy(rad = rad, error = rad.error)
                    }
                }
            }
        }
    }

    fun setUseHapp(v: Boolean) = save { copy(useHapp = v) }
    fun setMesh(m: Mesh) {
        if (state.value.mesh == m) return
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
        if (state.value.ts.state != "Stopped") thread { TsService.applyForwards(ctx) }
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
        prefs.edit().putBoolean("useHapp", s.useHapp).putString("mesh", s.mesh.name)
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
                if (state.value.ts.state != "Stopped") thread { TsService.applyForwards(ctx) }
            }
            Mesh.NONE -> Unit
        }
    }

    fun refreshPackages() = state.update {
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
        it.copy(happPkg = resolve(HAPP), batteryOk = pm.isIgnoringBatteryOptimizations(ctx.packageName))
    }

    /** Ищем по известным package name, иначе — по названию среди лаунчер-приложений. */
    private fun resolve(spec: AppSpec): String? {
        val pm = ctx.packageManager
        spec.packages.firstOrNull { pm.getLaunchIntentForPackage(it) != null }?.let { return it }
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(main, PackageManager.MATCH_ALL)
            .firstOrNull { it.loadLabel(pm).toString().lowercase().contains(spec.labelHint) && it.activityInfo.packageName != ctx.packageName }
            ?.activityInfo?.packageName
    }

    private suspend fun poll() {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val vpn = cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        val ts = withContext(Dispatchers.IO) { runCatching { parseTs(tsbridge.Tsbridge.status()) }.getOrDefault(TsState()) }
        val zt = withContext(Dispatchers.IO) { runCatching { ZtService.state() }.getOrDefault(ZtState()) }
        state.update {
            val error = if (it.mesh == Mesh.RADMIN) it.rad.error else TsService.lastError ?: ZtService.lastError
            it.copy(vpnUp = vpn, ts = ts, zt = zt, error = error)
        }
        val s = state.value
        if (s.running && s.connected) state.update { it.copy(running = false, step = "Мост активен") }
        else if (s.running && s.mesh == Mesh.ZEROTIER && s.zt.running) state.update {
            it.copy(step = when {
                !s.zt.online -> "ZeroTier выходит в сеть через Happ…"
                !s.zt.ready -> "Разрешите узел ${s.zt.nodeId} в панели вашей сети ZeroTier (галочка Auth)"
                else -> "Ждём IP-адрес в сети ZeroTier…"
            })
        }
        // Ссылку входа открываем один раз, дальше — кнопкой.
        if (s.running && s.ts.state == "NeedsLogin" && s.ts.authUrl.isNotEmpty() && s.ts.authUrl != openedAuthUrl) {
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
        state.update { it.copy(running = true) }
        advance(authKey)
    }

    /** Пошаговый запуск: сначала Happ (VPN), затем встроенный mesh. Вызывается и при возврате в приложение. */
    fun advance(authKey: String = "") = viewModelScope.launch {
        poll()
        val s = state.value
        if (!s.running) return@launch
        when {
            !s.happOk -> {
                state.update { it.copy(step = "Включите Happ (режим VPN) и вернитесь сюда") }
                open(s.happPkg)
            }
            s.mesh == Mesh.TAILSCALE && !s.meshOk -> {
                if (s.ts.state == "Stopped") TsService.start(ctx, authKey)
                state.update { it.copy(step = "Подключаем Tailscale через Happ…") }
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
            else -> state.update { it.copy(running = false, step = "Мост активен") }
        }
    }

    fun disconnect() {
        val s = state.value
        state.update { it.copy(running = false, step = "Отключено. Happ выключите вручную, если он больше не нужен") }
        when (s.mesh) {
            Mesh.TAILSCALE -> TsService.stop(ctx)
            Mesh.ZEROTIER -> ZtService.stop(ctx)
            Mesh.RADMIN -> RadService.stop(ctx)
            Mesh.NONE -> open(s.happPkg)
        }
    }

    fun logout() = thread { runCatching { tsbridge.Tsbridge.logout() } }

    fun open(pkg: String?) {
        if (pkg == null) {
            state.update { it.copy(step = "Приложение не установлено") }
            return
        }
        ctx.packageManager.getLaunchIntentForPackage(pkg)?.let {
            ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun openUrl(url: String) = runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
