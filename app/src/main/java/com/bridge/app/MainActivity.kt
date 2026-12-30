package com.bridge.app

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.openrad.mobile.engine.EngineState
import com.openrad.mobile.engine.Ip
import com.openrad.mobile.engine.LinkState

private val Bg = Color(0xFF0B0F1A)
private val Card = Color(0xFF151B2C)
private val Violet = Color(0xFF6C5CE7)
private val Mint = Color(0xFF00B894)
private val Amber = Color(0xFFFDCB6E)
private val Muted = Color(0xFF8A93A8)

class MainActivity : ComponentActivity() {
    private val vm: BridgeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Violet, secondary = Mint, background = Bg, surface = Card)) {
                Screen(vm, onCopy = ::copy)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                vm.refreshPackages()
                while (true) {
                    vm.poll()
                    delay(if (vm.state.value.running) 1000L else 2000L)
                }
            }
        }
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("proxy", text))
    }
}

@Composable
private fun Screen(vm: BridgeViewModel, onCopy: (String) -> Unit) {
    val s by vm.state.collectAsStateWithLifecycle()
    var authKey by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF1A1440), Bg, Bg)))
            .verticalScroll(rememberScrollState()).systemBarsPadding().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Dimobox Bridge ${BuildConfig.VERSION_NAME}", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Text("Tailscale · ZeroTier · Radmin VPN", color = Muted)

        PowerButton(s, onClick = {
            when {
                s.waitingForVpn -> vm.cancelVpnWait()
                s.canDisconnect -> vm.disconnect()
                else -> vm.connect(authKey)
            }
        })

        Text(s.step, color = Color.White, modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            if (s.requireVpn || s.vpnUp) Chip("Системный VPN", s.vpnUp)
            if (s.mesh == Mesh.TAILSCALE) Chip("Tailscale", s.ts.state == "Running")
            if (s.mesh == Mesh.ZEROTIER) Chip("ZeroTier", s.meshOk)
            if (s.mesh == Mesh.RADMIN) Chip("Radmin VPN", s.meshOk)
        }
        s.error?.let { Warn(it) }
        if (!s.batteryOk && s.mesh != Mesh.NONE) {
            Warn("Система усыпляет мост в фоне, и RVNC теряет соединение. Разрешите работу без ограничений, а в HyperOS/MIUI ещё включите «Автозапуск» для Dimobox Bridge.")
            FilledTonalButton({ vm.requestBatteryExemption() }, Modifier.fillMaxWidth()) { Text("Разрешить работу в фоне") }
        }

        Section("Подключение") {
            VpnPicker(vm, s)
            HorizontalDivider(color = Bg)
            Text("Встроенная сеть", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            Segmented(s.mesh, vm::setMesh)
        }

        if (s.mesh == Mesh.TAILSCALE) TailscaleSection(vm, s, authKey) { authKey = it }
        if (s.mesh == Mesh.ZEROTIER) ZeroTierSection(vm, s, onCopy)
        if (s.mesh == Mesh.RADMIN) RadminSection(vm, s, onCopy)

        Section("Как это работает") {
            Text(
                "Мост использует сеть Android и не занимает слот VPN. Чтобы трафик шёл через VPN, " +
                    "включите режим VPN в клиенте и убедитесь, что Dimobox Bridge не в исключениях. " +
                    "Для доступа к устройству добавьте проброс порта. Например, в RVNC откройте 127.0.0.1:5900.",
                color = Muted, fontSize = 13.sp, lineHeight = 18.sp,
            )
        }

        var showLicenses by remember { mutableStateOf(false) }
        TextButton({ showLicenses = true }, Modifier.align(Alignment.CenterHorizontally)) {
            Text("Лицензии · версия ${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 13.sp)
        }
        if (showLicenses) LicensesDialog { showLicenses = false }
    }
}

/** Тексты лицензий встроенных компонентов (assets/licenses.txt). */
@Composable
private fun LicensesDialog(onClose: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val lines = remember { ctx.assets.open("licenses.txt").bufferedReader().readLines() }
    androidx.compose.ui.window.Dialog(onClose, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Bg).systemBarsPadding().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Лицензии", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                IconButton(onClose) { Icon(Icons.Default.Close, null, tint = Muted) }
            }
            androidx.compose.foundation.lazy.LazyColumn(Modifier.weight(1f)) {
                items(lines.size) { i ->
                    Text(lines[i], color = Muted, fontSize = 11.sp, lineHeight = 14.sp,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun TailscaleSection(vm: BridgeViewModel, s: UiState, authKey: String, onKey: (String) -> Unit) {
    var picked by remember { mutableStateOf("") }
    Section("Tailscale") {
        val stateRu = when (s.ts.state) {
            "Running" -> "подключён · ${s.ts.ip}"
            "NeedsLogin" -> "нужен вход"
            "Stopped" -> "выключен"
            "Starting", "NoState" -> "запуск…"
            else -> s.ts.state
        }
        Text("Статус: $stateRu", color = Color.White, fontSize = 14.sp)
        var hostEdit by remember(s.tsHostname) { mutableStateOf(s.tsHostname) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(hostEdit, { hostEdit = TsService.sanitizeHostname(it) }, label = { Text("Имя устройства в tailnet") },
                singleLine = true, modifier = Modifier.weight(1f))
            if (hostEdit != s.tsHostname && hostEdit.isNotEmpty()) TextButton({
                vm.setHostname(hostEdit)
                if (s.ts.state != "Stopped") vm.restartTailscale()
            }) { Text("Сохранить") }
        }
        LogView()
        if (s.ts.state == "NeedsLogin" && s.ts.authUrl.isNotEmpty())
            Button({ vm.openUrl(s.ts.authUrl) }, Modifier.fillMaxWidth()) { Text("Войти в Tailscale") }
        if (s.ts.state == "Stopped") OutlinedTextField(authKey, onKey, label = { Text("Auth key (необязательно)") },
            singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())

        if (s.ts.peers.isNotEmpty()) {
            Text("Устройства — нажмите, чтобы выбрать", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
            s.ts.peers.forEach { p ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { picked = p.name }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (p.online) Mint else Color(0xFF555C70)))
                    Spacer(Modifier.width(10.dp))
                    Text(p.name, color = Color.White, modifier = Modifier.weight(1f))
                    Text(p.ip, color = Muted, fontSize = 12.sp)
                }
            }
        }
        ForwardsEditor(s.tsForwards, s.ts.activePorts, picked, "Устройство (имя или 100.x)",
            onAdd = { l, t -> vm.addForward(Mesh.TAILSCALE, l, t) }, onRemove = { vm.removeForward(Mesh.TAILSCALE, it) })
        SocksEditor(vm, s)
    }
}

/** Второй способ доступа: SOCKS5 для приложений с поддержкой прокси (адреса 100.x и имена устройств). */
@Composable
private fun SocksEditor(vm: BridgeViewModel, s: UiState) {
    val clip = androidx.compose.ui.platform.LocalClipboardManager.current
    var portText by remember(s.socksPort) { mutableStateOf(if (s.socksPort > 0) s.socksPort.toString() else "1080") }
    val on = s.socksPort > 0
    HorizontalDivider(color = Bg)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("SOCKS5-прокси", color = Color.White, fontSize = 14.sp)
            Text("доступ по 100.x и именам устройств", color = Muted, fontSize = 12.sp)
        }
        Switch(on, { enable -> vm.setSocks(if (enable) portText.toIntOrNull()?.takeIf { it in 1024..65535 } ?: 1080 else 0) })
    }
    if (on) {
        val listening = s.ts.socksActive == s.socksPort && portText.toIntOrNull() == s.socksPort
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (listening) Mint else Color(0xFF555C70)))
            Spacer(Modifier.width(10.dp))
            OutlinedTextField(portText, {
                portText = it.filter(Char::isDigit).take(5)
                portText.toIntOrNull()?.takeIf { p -> p in 1024..65535 && p != s.socksPort }?.let(vm::setSocks)
            }, label = { Text("Порт (127.0.0.1)") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton({ vm.addTelegramProxy(s.socksPort) }, Modifier.weight(1f), enabled = listening) { Text("В Telegram") }
            FilledTonalButton({ clip.setText(androidx.compose.ui.text.AnnotatedString("127.0.0.1:${s.socksPort}")) }, Modifier.weight(1f), enabled = listening) { Text("Копировать") }
        }
        Text(
            if (listening) "Укажите 127.0.0.1:${s.socksPort} как SOCKS5 в приложении. " +
                "Адреса и имена устройств Tailscale пойдут через мост, остальное — по маршрутам Android."
            else "Запустите Tailscale и выберите свободный порт от 1024 до 65535. У другой версии моста должен быть свой порт.",
            color = Muted, fontSize = 12.sp, lineHeight = 16.sp,
        )
    }
}

@Composable
private fun LogView() {
    var show by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    val clip = androidx.compose.ui.platform.LocalClipboardManager.current
    Row {
        TextButton({ show = !show }) { Text(if (show) "Скрыть журнал" else "Журнал") }
        if (show) TextButton({ clip.setText(androidx.compose.ui.text.AnnotatedString(tsbridge.Tsbridge.logs(300L))) }) { Text("Копировать") }
    }
    if (show) {
        LaunchedEffect(Unit) {
            while (true) {
                text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { tsbridge.Tsbridge.logs(40L) }
                kotlinx.coroutines.delay(2000)
            }
        }
        Text(text.ifEmpty { "пусто" }, color = Muted, fontSize = 11.sp, lineHeight = 14.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    }
}

@Composable
private fun ZeroTierSection(vm: BridgeViewModel, s: UiState, onCopy: (String) -> Unit) {
    Section("ZeroTier") {
        OutlinedTextField(s.ztNetwork, vm::setZtNetwork, label = { Text("Network ID (16 символов)") }, singleLine = true,
            isError = s.ztNetwork.isNotEmpty() && !s.ztNetworkValid, enabled = !s.zt.running, modifier = Modifier.fillMaxWidth())
        val stateRu = when {
            !s.zt.running -> "выключен"
            !s.zt.online -> "выход в сеть…"
            !s.zt.ready -> "ждёт авторизации в панели сети"
            s.zt.ip.isEmpty() -> "ждёт IP-адрес"
            else -> "подключён · ${s.zt.ip}"
        }
        Text("Статус: $stateRu", color = Color.White, fontSize = 14.sp)
        if (s.zt.nodeId.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ID узла: ${s.zt.nodeId}", color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
            TextButton({ onCopy(s.zt.nodeId) }) { Text("Копировать") }
        }
        ForwardsEditor(s.ztForwards, s.zt.activePorts, "", "IP устройства в сети ZeroTier",
            onAdd = { l, t -> vm.addForward(Mesh.ZEROTIER, l, t) }, onRemove = { vm.removeForward(Mesh.ZEROTIER, it) })
    }
}

@Composable
private fun RadminSection(vm: BridgeViewModel, s: UiState, onCopy: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf("") }
    val rad = s.rad
    val vip = rad.engine.vip
    Section("Radmin VPN") {
        val status = when (rad.engine.phase) {
            EngineState.Phase.STOPPED -> if (rad.running) "запуск…" else "выключен"
            EngineState.Phase.PROVISIONING -> "регистрация устройства…"
            EngineState.Phase.CONNECTING -> "подключение…"
            EngineState.Phase.RECONNECTING -> "переподключение…"
            EngineState.Phase.ONLINE -> "подключён"
            EngineState.Phase.ERROR -> "ошибка подключения"
        }
        Text("Статус: $status", color = Color.White, fontSize = 14.sp)
        if (vip != null) {
            val address = Ip.format(vip)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Ваш IP: $address", color = Muted, modifier = Modifier.weight(1f))
                TextButton({ onCopy(address) }) { Text("Копировать") }
            }
        }
        OutlinedTextField(s.radNetwork, vm::setRadNetwork, label = { Text("Название сети") },
            singleLine = true, enabled = !rad.joining, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it.take(256) }, label = { Text("Пароль частной сети") },
            singleLine = true, enabled = !rad.joining, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
        FilledTonalButton(
            { if (vm.joinRadmin(password)) password = "" },
            Modifier.fillMaxWidth(),
            enabled = s.meshOk && !rad.joining && s.radNetwork.isNotBlank(),
        ) { Text(if (rad.joining) "Вступаем…" else "Вступить в сеть") }
        rad.joinMessage?.let { Text(it, color = Muted, fontSize = 13.sp) }
        rad.engine.networks.forEach { network ->
            val role = if (network.ownRole == 0L) " · ждёт подтверждения" else ""
            Text(network.name + role, color = Color.White, fontSize = 14.sp)
        }
        rad.engine.peers.filter { it.vip != 0 && it.link == LinkState.CONNECTED }.forEach { peer ->
            val address = Ip.format(peer.vip)
            TextButton({ picked = address }) { Text("${peer.name} · $address") }
        }
        ForwardsEditor(s.radForwards, rad.activePorts, picked, "IP устройства (26.x.x.x)",
            onAdd = { l, t -> vm.addForward(Mesh.RADMIN, l, t) }, onRemove = { vm.removeForward(Mesh.RADMIN, it) })
    }
}

@Composable
private fun ForwardsEditor(
    list: List<Fwd>, active: Set<Int>, picked: String, hostLabel: String,
    onAdd: (Int, String) -> Unit, onRemove: (Int) -> Unit,
) {
    var host by remember(picked) { mutableStateOf(picked) }
    var rport by remember { mutableStateOf("5900") }
    var lport by remember { mutableStateOf("5900") }
    HorizontalDivider(color = Bg)
    Text("Проброс портов", color = Muted, fontSize = 13.sp)
    list.forEach { f ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (f.local in active) Mint else Color(0xFF555C70)))
            Spacer(Modifier.width(10.dp))
            Text("127.0.0.1:${f.local} → ${f.target}", color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
            IconButton({ onRemove(f.local) }) { Icon(Icons.Default.Close, null, tint = Muted) }
        }
    }
    OutlinedTextField(host, { host = it.trim() }, label = { Text(hostLabel) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val num = KeyboardOptions(keyboardType = KeyboardType.Number)
        OutlinedTextField(rport, { rport = it.filter(Char::isDigit).take(5) }, label = { Text("Порт там") }, singleLine = true, keyboardOptions = num, modifier = Modifier.weight(1f))
        OutlinedTextField(lport, { lport = it.filter(Char::isDigit).take(5) }, label = { Text("Порт тут") }, singleLine = true, keyboardOptions = num, modifier = Modifier.weight(1f))
    }
    FilledTonalButton(
        { onAdd(lport.toInt(), "$host:$rport"); host = "" },
        Modifier.fillMaxWidth(),
        enabled = host.isNotEmpty() && rport.toIntOrNull() in 1..65535 && lport.toIntOrNull() in 1024..65535,
    ) { Text("Добавить проброс") }
}

@Composable
private fun PowerButton(s: UiState, onClick: () -> Unit) {
    val color by animateColorAsState(if (s.connected) Mint else if (s.running) Amber else Violet, label = "c")
    val pulse = rememberInfiniteTransition(label = "p")
    val k by pulse.animateFloat(1f, if (s.running) 1.12f else 1.04f,
        infiniteRepeatable(tween(1100, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "k")
    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(190.dp).scale(k).clip(CircleShape).background(color.copy(alpha = 0.15f)))
        Box(
            Modifier.size(150.dp).clip(CircleShape)
                .background(Brush.linearGradient(listOf(color, color.copy(alpha = 0.6f))))
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(if (s.connected) Icons.Default.Check else Icons.Default.PlayArrow, null, tint = Color.White, modifier = Modifier.size(48.dp))
                Text(s.buttonText, color = Color.White, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun Chip(text: String, on: Boolean) {
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(Card).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (on) Mint else Color(0xFFE17055)))
        Spacer(Modifier.width(6.dp))
        Text(text, color = Color.White, fontSize = 13.sp)
    }
}

@Composable
private fun Warn(text: String) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Amber.copy(alpha = 0.15f)).padding(12.dp)) {
        Icon(Icons.Default.Warning, null, tint = Amber)
        Spacer(Modifier.width(8.dp))
        Text(text, color = Amber, fontSize = 13.sp)
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Card).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        content()
    }
}

@Composable
private fun VpnPicker(vm: BridgeViewModel, s: UiState) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Ждать VPN перед запуском", color = Color.White, fontWeight = FontWeight.Medium)
            Text(if (s.requireVpn) "Клиент для открытия" else "Запуск без проверки VPN",
                color = Muted, fontSize = 12.sp)
        }
        Switch(s.requireVpn, vm::setRequireVpn)
    }
    if (!s.requireVpn) return
    for (pair in VpnClient.entries.chunked(2)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pair.forEach { client ->
                val selected = s.client == client
                FilterChip(
                    selected = selected,
                    onClick = { vm.selectClient(client) },
                    label = { Text(client.title, fontWeight = FontWeight.Medium) },
                    leadingIcon = if (selected) {
                        { Icon(Icons.Default.Check, null, Modifier.size(18.dp)) }
                    } else null,
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Violet, selectedLabelColor = Color.White,
                        selectedLeadingIconColor = Color.White, labelColor = Color.White,
                    ),
                )
            }
        }
    }
    if (s.client in s.installed) {
        FilledTonalButton(vm::openClient, Modifier.fillMaxWidth()) { Text("Открыть ${s.client.title}") }
    } else {
        Text("${s.client.title} не найден на устройстве", color = Amber, fontSize = 13.sp)
        OutlinedButton({ vm.openUrl("https://play.google.com/store/apps/details?id=${s.client.packageId}") },
            Modifier.fillMaxWidth()) { Text("${s.client.title} в Google Play", color = Color.White) }
    }
    if (s.vpnUp) Text("VPN уже активен. Выбор клиента не переключает текущее соединение.",
        color = Muted, fontSize = 12.sp, lineHeight = 16.sp)
}

@Composable
private fun Segmented(value: Mesh, onChange: (Mesh) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Bg).padding(4.dp)) {
        listOf(Mesh.NONE to "Нет", Mesh.TAILSCALE to "Tailscale", Mesh.ZEROTIER to "ZeroTier", Mesh.RADMIN to "Radmin").forEach { (m, label) ->
            val sel = m == value
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (sel) Violet else Color.Transparent)
                    .clickable { onChange(m) }.padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) { Text(label, color = if (sel) Color.White else Muted, fontSize = 14.sp) }
        }
    }
}
