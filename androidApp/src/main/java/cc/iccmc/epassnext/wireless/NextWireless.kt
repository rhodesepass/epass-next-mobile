package cc.iccmc.epassnext.wireless

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import cc.iccmc.epassnext.manager.repository.automaticClockMessage
import cc.iccmc.epassnext.manager.repository.syncWirelessClock
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.lang.ref.WeakReference
import cc.iccmc.epass.cast.CastLauncher
import cc.iccmc.epass.cast.PairCode

internal fun ownedApCommand(frequencyMHz: Int): String {
    // A phone maintaining two 2.4 GHz connections can lose most airtime switching channels.
    return if (frequencyMHz in 2412..2462 && (frequencyMHz - 2412) % 5 == 0)
        "wifi-ap-owned ${1 + (frequencyMHz - 2412) / 5}" else "wifi-ap-owned"
}

internal suspend fun ensureCastReceiver(command: suspend (String) -> String) {
    if (command("display-start") == "ready") return
    repeat(24) {
        delay(250)
        if (command("display-status") == "ready") return
    }
    error("无线副屏未就绪，请检查设备是否已回到主界面")
}

internal fun readLocal(context: Context, uri: Uri, limit: Int): ByteArray {
    val input = requireNotNull(context.contentResolver.openInputStream(uri)) { "无法打开所选文件" }
    return input.use {
        val result = ByteArrayOutputStream()
        val block = ByteArray(32768)
        while (true) {
            val n = it.read(block)
            if (n < 0) break
            require(result.size() + n <= limit) { "所选文件超过大小上限" }
            result.write(block, 0, n)
        }
        result.toByteArray()
    }
}

object NextWireless {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ble: NextBle? = null
    private var disconnectJob: Job? = null
    private var disconnecting: NextBle? = null
    private var opening: Job? = null
    private var openingPeer: NextBle? = null
    private data class Radio(val peer: NextBle, val id: String, val mode: String = "ap",
                             val bound: Boolean = false, var token: String? = null, var borrowed: Boolean = false)
    private var ownedRadio: Radio? = null
    private val unfinishedStops = mutableMapOf<String, Pair<String, String>>()
    private var castJob: Job? = null
    private var castPeer: NextBle? = null
    private var castEstablished = false
    private val leases = HotspotLeases<NextBle, ManagementHttp>({ it.available }, { ble === it && identity != null }) { peer, http ->
        if (current === http) clearWifi() else http.close()
        stopOperationHotspot(peer)
    }
    private var hotspotOwner: NextBle? = null
    var current by mutableStateOf<ManagementHttp?>(null)
        private set
    internal var nearby by mutableStateOf(emptyList<NearbyBmc>())
        private set
    internal var identity by mutableStateOf<JSONObject?>(null)
        private set
    internal var battery by mutableStateOf("")
        private set
    internal var automaticClock by mutableStateOf("")
        private set
    internal var linkName by mutableStateOf("")
        private set
    internal var deviceAlias by mutableStateOf("")
        private set
    internal var pairingPrompt by mutableStateOf<String?>(null)
        private set
    internal val pairing = OperationStatus()
    internal val deviceStatus = OperationStatus()
    internal val debugStatus = OperationStatus()
    internal val firmware = OperationStatus()
    internal var castMessage by mutableStateOf("")
        private set
    internal var networkMessage by mutableStateOf("")
        private set
    private var working by mutableStateOf(false)
    private var terminalConnection: NextBle? = null
    internal val busy get() = working || BootCapture.active
    internal var progress by mutableStateOf<OtaProgress?>(null)
        private set
    private val boots = FirmwareBoots()
    private var migrationOwner by mutableStateOf<String?>(null)
    internal val migrationPending get() = migrationOwner != null && identity?.optString("device_id") == migrationOwner
    internal val reboot get() = boots.command(identity?.optString("device_id"))
    internal val firmwarePending get() = boots.waiting(identity?.optString("device_id"))
    internal val connected get() = identity != null

    internal suspend fun <T> withMaterialTransfer(http: ManagementHttp, action: suspend () -> T): T {
        check(!busy && current === http) { "Wi-Fi 管理连接已改变或正在执行其他操作" }
        working = true
        try { return action() } finally { working = false }
    }

    private fun perform(status: OperationStatus, label: String, action: suspend () -> String) {
        if (busy) return
        working = true
        scope.launch {
            try { status.run(label, action) }
            finally {
                if (status === firmware) progress = null
                working = false
            }
        }
    }

    internal fun performDebug(label: String, action: suspend () -> String) =
        perform(debugStatus, label, action)

    internal fun scan(context: Context) = perform(pairing, "正在扫描附近的 Next…") {
        nearby = emptyList()
        nearby = scanBmcs(context.applicationContext)
        when {
            nearby.isEmpty() -> "没有找到广播中的 ePass Next"
            nearby.none { it.selectable } -> "暂无可连接的设备"
            else -> "请选择要管理的设备"
        }
    }

    internal fun connect(context: Context, target: NearbyBmc, qrTicket: ByteArray? = null) = perform(pairing, "正在建立加密蓝牙会话…") {
        connectInternal(context, target, qrTicket)
    }

    internal fun pairFromLink(context: Context, link: String) = perform(pairing, "正在解析蓝牙配对二维码并扫描设备…") {
        val parsed = try {
            PairCode.parse(link)
        } catch (e: IllegalArgumentException) {
            error("无效的配对二维码链接")
        }
        check(parsed.mode == "ble") { "请扫描通行证上的蓝牙配对二维码" }
        val ticket = BleCrypto.decodeBase64UrlTicket(parsed.ticket)
        val scanned = scanBmcs(context.applicationContext)
        nearby = scanned
        val tail = parsed.id.takeLast(4)
        val candidates = scanned.filter { it.idTail?.equals(tail, ignoreCase = true) == true }
        val target = candidates.firstOrNull { it.pairable } ?: candidates.firstOrNull()
            ?: error("未在附近扫描到设备 ${parsed.id}，请确认设备处于配对界面")
        connectInternal(context, target, ticket, expectedDeviceId = parsed.id)
    }

    internal fun renameDevice(context: Context, alias: String) = perform(deviceStatus, "正在更新蓝牙别名…") {
        val trimmed = alias.trim()
        require(trimmed.encodeToByteArray().size <= 32) { "蓝牙别名不能超过 32 字节 UTF-8" }
        val peer = requireNotNull(ble) { "请先连接蓝牙设备" }
        val id = identity?.optString("device_id").orEmpty()
        peer.command(if (trimmed.isEmpty()) "ble-name-set" else "ble-name-set $trimmed")
        deviceAlias = trimmed.ifBlank { peer.hello?.defaultName ?: id }
        try {
            withContext(Dispatchers.IO) {
                val store = AndroidKeyStoreBleBondStore(context.applicationContext)
                store.get(id)?.let { store.put(it.copy(alias = trimmed)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException("通行证已更新蓝牙名称，手机未能保存，请检查存储空间后重新连接", e)
        }
        if (trimmed.isEmpty()) "已恢复默认蓝牙名称" else "蓝牙别名已更新为「$trimmed」"
    }

    internal fun forgetLocalBond(context: Context) {
        val id = identity?.optString("device_id")?.takeIf { it.isNotBlank() } ?: return
        AndroidKeyStoreBleBondStore(context.applicationContext).delete(id)
        disconnect()
        deviceStatus.message = "已清除本机保存的绑定，下次连接需重新配对"
    }

    private suspend fun connectInternal(
        context: Context,
        target: NearbyBmc,
        qrTicket: ByteArray?,
        expectedDeviceId: String? = null,
        resumeOnly: Boolean = false,
    ): String {
        disconnectJob?.join()
        disconnectSelected()
        pairingPrompt = null
        val connection = NextBle { lost ->
            scope.launch {
                if (ble === lost) {
                    ble = null; identity = null; battery = ""; boots.disconnect(); deviceAlias = ""; pairingPrompt = null
                    if (openingPeer === lost) opening?.cancel()
                    if (castPeer === lost) castJob?.cancel()
                    if (hotspotOwner === lost) clearWifi()
                    leases.revoke(lost)
                    if (!busy && ble == null) deviceStatus.message = "蓝牙已断开"
                }
            }
        }
        ble = connection
        try {
            connection.connect(
                context = context.applicationContext,
                device = target.device,
                qrTicket = qrTicket,
                expectedDeviceId = expectedDeviceId,
                resumeOnly = resumeOnly,
                onNcCode = { code ->
                    pairingPrompt = "请核对设备屏幕上的 6 位配对码：${code.substring(0, 3)} ${code.substring(3)}\n一致后，用通行证侧键选择「确认配对」"
                },
                onRescueWait = {
                    pairingPrompt = "通行证已进入齿轮救援\n请在 15 秒内短按一次设备电源键确认配对"
                },
            )
            pairingPrompt = null
            val device = JSONObject(connection.command("device-info"))
            val id = device.optString("device_id")
            check(id.isNotBlank()) { "设备没有返回标识" }
            if (expectedDeviceId != null) check(id.equals(expectedDeviceId, true)) { DEVICE_CHANGED }
            var cleanup = ""
            unfinishedStops[id]?.let { (mode, token) ->
                try {
                    val info = JSONObject(connection.command("wifi-status"))
                    if (info.optString("mode") == mode && info.optString("state") != "off" && info.optString("token") == token)
                        connection.command("wifi-stop")
                    unfinishedStops.remove(id)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { cleanup = "上次热点尚未确认关闭" }
            }
            deviceStatus.message = ""
            debugStatus.message = ""
            if (!firmware.running) firmware.message = ""
            castMessage = ""
            networkMessage = cleanup
            migrationOwner = id.takeIf { deviceIdPattern.matches(it) && MigrationStore(context.noBackupFilesDir, it).active }
            identity = device
            deviceAlias = connection.hello?.displayName ?: target.label
            nearby = emptyList()
            battery = describePower(connection.command("power-status"))
            automaticClock = automaticClockMessage { syncWirelessClock(false, connection::command) }
            if (boots.waiting(id)) {
                firmware.message = try {
                    refreshBoot(connection, id)
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    "无法确认上次提交，请重连核对设备状态"
                }
                check(ble === connection) { "蓝牙已断开，请重新连接" }
            }
            return "蓝牙管理已连接"
        } catch (failure: Throwable) {
            pairingPrompt = null
            connection.close()
            ble = null; identity = null; boots.disconnect(); deviceAlias = ""
            if (target.known && failure !is CancellationException) nearby = nearby.withKnownDevices(context)
            throw failure
        }
    }

    private fun describePower(raw: String): String {
        val fields = raw.split(' ').mapNotNull { pair ->
            val i = pair.indexOf('=')
            if (i > 0) pair.substring(0, i) to pair.substring(i + 1) else null
        }.toMap()
        return buildList {
            if (fields["bat_valid"] == "1") {
                fields["bat_soc"]?.toIntOrNull()?.takeIf { it in 0..100 }?.let { add("电量 $it%") }
                fields["bat_mv"]?.let { add("${it} mV") }
            }
            fields["mainsys"]?.let { add(if (it == "1") "主电源已开" else "主电源已关") }
        }.joinToString(" · ").ifEmpty { raw }
    }

    internal suspend fun command(value: String): String {
        val response = requireNotNull(ble) { "请先连接蓝牙" }.command(value)
        if (value == "power-status") battery = describePower(response)
        return response
    }

    internal suspend fun <T> withManagementWifi(context: Context, dedicated: Boolean = false,
                                                action: suspend (ManagementHttp) -> T): T {
        val caller = currentCoroutineContext().minusKey(Job)
        return withContext(Dispatchers.Main.immediate) {
            val selected = requireNotNull(ble) { "请先在「设备」页点「无线连接」" }
            leases.use(selected, { openOperationHotspot(context.applicationContext, selected, dedicated) }) { http ->
                check(!dedicated || ownedRadio?.borrowed != true) { "请先结束当前的 Wi-Fi 管理操作" }
                check(ble === selected && http.available) { "设备或管理连接已改变" }
                withContext(caller) { action(http) }
            }
        }
    }

    private suspend fun openOperationHotspot(context: Context, selected: NextBle, dedicated: Boolean): ManagementHttp {
        fun checkDevice() = check(ble === selected && identity != null) { "已选择其他蓝牙设备" }
        checkDevice()
        check(!BootCapture.active) { "正在进行启动诊断采集" }
        val device = requireNotNull(identity)
        val bound = device.optJSONObject("capabilities")?.optBoolean("wifi_ap_owned") == true
        val radio = Radio(selected, device.getString("device_id"), bound = bound)
        opening = currentCoroutineContext()[Job]
        openingPeer = selected
        suspend fun command(value: String): String {
            currentCoroutineContext().ensureActive()
            checkDevice()
            // 先消费在途 ATT 回执，取消后才可在同一个 GATT 上发 wifi-stop。
            return withContext(NonCancellable) { selected.command(value) }
        }
        try {
            var info: JSONObject
            val existing = if (bound && device.optJSONObject("capabilities")?.optBoolean("wifi_share") == true)
                JSONObject(command("wifi-status")).takeIf { it.optBoolean("local") } else null
            if (existing != null) {
                check(existing.optString("state") == "ready") { NETWORK_CHANGED }
                val key = existing.getString("token")
                require(key.matches(Regex("[0-9a-f]{32}"))) { NETWORK_CHANGED }
                if (!dedicated) {
                    radio.borrowed = true
                    ownedRadio = radio
                    val held = JSONObject(command("wifi-use $key"))
                    check(held.optBoolean("local") && held.optString("token") == key) { NETWORK_CHANGED }
                    val origin = managementOrigin(held.getString("url"))
                    val ip = held.getString("ip")
                    check(origin.host == ip) { NETWORK_CHANGED }
                    val name = held.getString("ssid")
                    if (held.getString("mode") == "ap") {
                        try {
                            return joinDeviceHotspot(context, name, held.getString("ap_password"), ip,
                                origin.toString(), key, ::checkDevice) { route ->
                                attach(origin.toString(), key, route, name, selected)
                            }
                        } catch (_: IOException) {
                            checkDevice()
                        }
                    } else {
                        val route = existingStationRoute(context, ip, origin.toString(), key, ::checkDevice)
                        if (route != null) {
                            try { return attach(origin.toString(), key, route, name, selected) }
                            catch (_: IOException) { checkDevice() }
                        }
                    }
                }
                check(NetworkSwitch.confirm()) { "已保留通行证当前的网络连接" }
                checkDevice()
                ownedRadio = radio
                try {
                    info = JSONObject(command("wifi-ap-take $key"))
                    radio.borrowed = false
                } catch (e: Throwable) {
                    if (radio.borrowed) withContext(NonCancellable) {
                        runCatching { selected.command("wifi-return") }
                        radio.borrowed = false
                    }
                    throw e
                }
            } else if (bound) {
                // 该命令在同一 BLE 上认领已就绪热点，已有会话继续沿用原令牌。
                ownedRadio = radio
                @Suppress("DEPRECATION")
                val frequency = if (device.optJSONObject("capabilities")?.optBoolean("wifi_ap_channel") == true)
                    context.getSystemService(android.net.wifi.WifiManager::class.java)?.connectionInfo?.frequency ?: 0
                else 0
                info = JSONObject(command(ownedApCommand(frequency)))
            } else {
                info = JSONObject(command("wifi-status"))
                if (info.optString("mode") != "ap" || info.optString("state") != "ready") {
                    if (info.optString("state") != "off") command("wifi-stop")
                    ownedRadio = radio
                    info = JSONObject(command("wifi-ap"))
                } else ownedRadio = radio
            }
            info = withTimeout(40000) {
                var status = info
                while (status.optString("state") != "ready") {
                    checkDevice()
                    check(status.optString("state") != "error" && status.optInt("error") == 0) { "设备热点启动失败" }
                    delay(350)
                    status = JSONObject(command("wifi-status"))
                }
                status
            }
            checkDevice()
            val origin = managementOrigin(info.getString("url"))
            val token = info.getString("token")
            radio.token = token
            val ip = info.getString("ip")
            check(origin.host == ip && info.getString("mode") == "ap") { "设备返回的热点地址不一致" }
            return joinDeviceHotspot(context, info.getString("ssid"), info.getString("ap_password"),
                ip, origin.toString(), token, ::checkDevice) { route ->
                checkDevice()
                attach(origin.toString(), token, route, info.getString("ssid"), selected)
            }
        } catch (error: Throwable) {
            if (ownedRadio === radio) withContext(NonCancellable) { stopOperationHotspot(selected) }
            throw error
        } finally {
            opening = null
            openingPeer = null
        }
    }

    private suspend fun stopOperationHotspot(peer: NextBle) {
        val radio = ownedRadio?.takeIf { it.peer === peer } ?: return
        ownedRadio = null
        if (ble !== peer && disconnecting !== peer) {
            if (!radio.bound) radio.token?.let { unfinishedStops[radio.id] = radio.mode to it }
            return
        }
        try { peer.command(releaseRadioCommand(radio.borrowed, radio.bound)); unfinishedStops.remove(radio.id) }
        catch (e: Exception) {
            if (!radio.bound) radio.token?.let { unfinishedStops[radio.id] = radio.mode to it }
            if (ble === peer || disconnecting === peer)
                networkMessage = "设备未确认关闭热点：${e.localizedMessage ?: "蓝牙已断开"}"
        }
    }

    private suspend fun <T> withUnusedDeviceWifi(action: suspend (NextBle) -> T): T {
        val peer = requireNotNull(ble) { "请先连接蓝牙设备" }
        return leases.whileUnused {
            check(ble === peer && identity != null) { "蓝牙设备已改变" }
            action(peer)
        }
    }

    internal suspend fun configureStation(context: Context, ssid: String, password: String) = withUnusedDeviceWifi { peer ->
        val selected = requireNotNull(identity)
        val id = selected.getString("device_id")
        check(ssid.encodeToByteArray().size in 1..32 && '\u0000' !in ssid &&
            (password.isEmpty() || password.encodeToByteArray().size in 8..63) && '\u0000' !in password) { "SSID 或密码长度无效" }
        fun hex(text: String) = text.encodeToByteArray().joinToString("") { "%02x".format(it.toInt() and 255) }
        val profile = "${hex(ssid)} ${hex(password).ifEmpty { "-" }}"
        check(!JSONObject(peer.command("wifi-status")).optBoolean("local")) {
            "请先结束当前的 Wi-Fi 管理操作"
        }
        val radio = Radio(peer, id, "sta")
        ownedRadio = radio
        try {
            withContext(NonCancellable) { peer.command("wifi-sta $profile") }
            val info = withTimeout(65000) {
                suspend fun read(): JSONObject {
                    check(ble === peer) { "蓝牙设备已改变" }
                    return withContext(NonCancellable) { JSONObject(peer.command("wifi-status")) }
                }
                var status = read()
                while (status.optString("state") != "ready") {
                    check(status.optString("state") !in setOf("error", "off")) { "设备无法加入局域网" }
                    delay(400)
                    status = read()
                }
                status
            }
            check(info.getString("mode") == "sta" && info.getString("ssid") == ssid) { "设备已切换到其它网络" }
            radio.token = info.getString("token")
            probeExistingNetwork(context, peer, info, false)
        } finally { withContext(NonCancellable) { stopOperationHotspot(peer) } }
        withBleFiles(selected) { it.writeAtomic(WIFI_PROFILE, "net-sta $profile".encodeToByteArray()) }
    }

    internal suspend fun testExistingWifi(context: Context, system: Boolean) = withUnusedDeviceWifi { peer ->
        val info = withContext(NonCancellable) { JSONObject(peer.command("wifi-status")) }
        check(info.optString("state") == "ready") { "设备当前没有已就绪的 Wi-Fi" }
        probeExistingNetwork(context, peer, info, system)
    }

    private suspend fun probeExistingNetwork(context: Context, peer: NextBle, info: JSONObject, system: Boolean) {
        val origin = managementOrigin(info.getString("url"))
        val ip = info.getString("ip")
        require(origin.host == ip)
        val token = info.getString("token")
        fun checkPeer() = check(ble === peer && identity != null) { "蓝牙设备已改变" }
        checkPeer()
        suspend fun confirm(route: WifiRoute) {
            route.use {
                checkPeer()
                check(ManagementHttp(origin.toString(), token, it).use { client -> client.confirmAccess(::checkPeer).optInt("protocol") } == 1)
                checkPeer()
            }
        }
        suspend fun systemProbe() = confirm(requireNotNull(provenSystemRoute(context, origin.toString(), token, ::checkPeer)) {
            "当前系统网络未能验证这台设备"
        })
        if (system) systemProbe()
        else if (info.getString("mode") == "ap") joinDeviceHotspot(context, info.getString("ssid"),
            info.getString("ap_password"), ip, origin.toString(), token, ::checkPeer, ::confirm)
        else probeHotspotRoutes(false, true, ::checkPeer,
            { confirm(routeToDevice(context, "sta", "", "", ip)) }, ::systemProbe)
    }

    internal suspend fun testManualWifi(context: Context, address: String, token: String) = leases.whileUnused {
        val origin = managementOrigin(address).toString()
        val route = requireNotNull(provenSystemRoute(context, origin, token, {})) { "此地址及令牌未能通过设备身份验证" }
        route.use { check(ManagementHttp(origin, token, it).use { client -> client.confirmAccess().optInt("protocol") } == 1) }
    }

    internal suspend fun stopWifiFromTools() = withUnusedDeviceWifi { it.command("wifi-stop") }

    internal fun launchManagedCast(activity: Activity, useInput: Boolean) {
        val selected = ble ?: return
        if (castJob?.isActive == true) {
            if (castPeer === selected && castEstablished) CastLauncher.open(activity)
            return
        }
        val app = activity.applicationContext
        val host = WeakReference(activity)
        castMessage = ""
        castPeer = selected
        castJob = scope.launch {
            try {
                check(app.getSystemService(android.net.wifi.WifiManager::class.java).isWifiEnabled) {
                    "请先打开手机 Wi-Fi，再启动投屏"
                }
                withManagementWifi(app, dedicated = true) { http ->
                    castMessage = "正在启动设备端无线副屏…"
                    try {
                        ensureCastReceiver { request ->
                            currentCoroutineContext().ensureActive()
                            check(ble === selected && http.available) { "投屏连接已改变" }
                            withContext(NonCancellable) { selected.command(request) }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        error("请让设备回到主界面并确认固件已更新。\n${e.message}")
                    } finally {
                        castMessage = ""
                    }
                    val session = CastSession()
                    try {
                        val window = host.get()?.takeUnless { it.isFinishing || it.isDestroyed } ?: error("投屏页面已关闭")
                        http.launchManagedCast(window, session)
                        castEstablished = true
                        session.awaitEnd(useInput) {
                            try {
                                check(!busy && terminalConnection == null) { "蓝牙正在执行其他操作" }
                                selected.castInput(app) { CastLauncher.showInputStatus(app, session, it) }
                            } catch (e: Exception) {
                                currentCoroutineContext().ensureActive()
                                CastLauncher.showInputStatus(app, session, "投屏键鼠不可用，画面继续共享。\n${e.message.orEmpty()}")
                            }
                        }
                    } finally {
                        castEstablished = false
                        CastLauncher.revokeManaged(app, session)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { castMessage = e.message ?: "投屏连接失败" }
            finally { castPeer = null }
        }
    }

    internal fun powerAction(command: String) = performDebug("正在发送设备指令…") {
        require(command in setOf("app-poweroff", "reset", "boot"))
        val peer = requireNotNull(ble) { "请先连接蓝牙" }
        if (castPeer === peer) castJob?.cancelAndJoin()
        leases.revoke(peer)
        check(ble === peer) { "设备已改变" }
        val reply = peer.command(command)
        "设备已接受指令 · $reply"
    }

    internal suspend fun materialCapacity(): MaterialCapacity {
        check(!busy && terminalConnection == null) { "设备正在执行其他操作，请稍后查询容量" }
        val selected = requireNotNull(ble) { "请先连接蓝牙以查询通行证的可用空间" }
        val id = requireNotNull(identity?.optString("device_id")?.takeIf { it.isNotBlank() })
        val reply = selected.command("material-capacity")
        check(ble === selected && identity?.optString("device_id") == id) { "蓝牙设备已改变，请重新预检" }
        return MaterialCapacity.parse(id, reply)
    }

    internal suspend fun monitorDiagnostics(onLoss: (Long) -> Unit, consume: (Boolean, ByteArray) -> Unit) {
        check(!busy) { "请等待当前设备操作结束" }
        requireNotNull(ble) { "蓝牙未连接" }.monitor(onLoss, consume)
    }

    internal suspend fun readBleFileFrame(peer: JSONObject, request: ByteArray): ByteArray {
        check(!BootCapture.active && terminalConnection == null) { "蓝牙诊断正在使用此连接" }
        val selected = requireNotNull(ble) { "请先连接蓝牙设备" }
        check(identity === peer) { "蓝牙设备已改变" }
        check(connected) { "设备身份尚未确认" }
        val reply = selected.readFiles(request)
        check(ble === selected) { "蓝牙设备已改变，读取已停止" }
        return reply
    }

    internal suspend fun monitorTerminal(ready: () -> Unit, onOverrun: (Long) -> Unit, consume: (ByteArray) -> Unit) {
        check(!busy && terminalConnection == null) { "请先完成当前设备操作" }
        val selected = requireNotNull(ble) { "蓝牙未连接" }
        terminalConnection = selected
        try {
            selected.monitorUart(ready, onOverrun, consume)
        } finally {
            if (terminalConnection === selected) terminalConnection = null
        }
    }

    internal suspend fun writeTerminal(bytes: ByteArray) {
        val selected = requireNotNull(terminalConnection) { "终端未连接" }
        check(selected === ble && !BootCapture.active) { "串口会话已结束" }
        selected.writeUart(bytes)
    }

    internal fun startBootCapture(context: Context) {
        if (busy || terminalConnection != null) return
        val selected = ble ?: return
        val id = identity?.optString("device_id") ?: return
        BootCapture.start(context.applicationContext, selected, id)
    }

    internal fun syncClock() = performDebug("正在强制校时…") {
        val activeBle = ble
        val wifi = current
        val result = requireNotNull(syncWirelessClock(true) { request ->
            if (activeBle != null) activeBle.command(request)
            else requireNotNull(wifi) { "请先连接设备" }.clockCommand(request)
        })
        "已强制校时，设备自动校时保持${if (result.automatic) "开启" else "关闭"}"
    }

    private suspend fun attach(origin: String, token: String, route: WifiRoute, label: String, peer: NextBle): ManagementHttp {
        try {
            val http = ManagementHttp(origin, token, route)
            val caps = http.confirmAccess {
                check(ble === peer && identity != null) { "蓝牙设备已改变" }
                check(http.available) { "连接过程中手机网络已改变" }
            }
            check(caps.optInt("protocol") == 1) { "目标没有提供 Next 管理协议" }
            check(!route.lost.isCompleted) { "连接过程中手机网络已改变" }
            check(ble === peer && identity != null) { "蓝牙设备已改变" }
            clearWifi()
            networkMessage = ""
            current = http
            hotspotOwner = peer
            linkName = label
            route.lost.invokeOnCompletion {
                scope.launch {
                    if (current === http) {
                        if (castPeer === peer) castJob?.cancel()
                        clearWifi()
                        leases.revoke(peer, http)
                        if (!busy && current == null && ble === peer) networkMessage = "设备管理网络已断开"
                    }
                }
            }
            check(current === http && http.available) { "管理网络已断开" }
            return http
        } catch (t: Throwable) { route.close(); throw t }
    }

    private fun clearWifi() {
        val previous = current
        hotspotOwner = null
        current = null
        linkName = ""
        previous?.close()
    }

    internal fun disconnect() {
        if (disconnectJob?.isActive != true) disconnectJob = scope.launch { disconnectSelected() }
    }

    private suspend fun disconnectSelected() {
        val old = ble
        disconnecting = old
        ble = null
        clearWifi()
        castMessage = ""
        networkMessage = ""
        deviceStatus.message = ""
        identity = null; battery = ""; automaticClock = ""; boots.disconnect(); deviceAlias = ""; pairingPrompt = null
        try {
            if (old != null) {
                if (openingPeer === old) opening?.cancel()
                if (castPeer === old) castJob?.cancelAndJoin()
                leases.revoke(old)
            }
        } finally {
            old?.close()
            if (disconnecting === old) disconnecting = null
        }
    }

    internal fun ota(context: Context, target: OtaTarget, uri: Uri, preferWifi: Boolean) =
        perform(firmware, "正在校验升级文件…") {
            check(!migrationPending) { MIGRATION_RECONNECT }
            suspend fun load(t: OtaTarget, file: Uri) = withContext(Dispatchers.IO) {
                val bytes = readLocal(context, file, t.limit)
                OtaImage(t, bytes, MessageDigest.getInstance("SHA-256").digest(bytes))
            }
            val peer = requireNotNull(ble)
            boots.requireWritable(requireNotNull(identity).getString("device_id"))
            val image = load(target, uri)
            uploadFirmware(context, peer, listOf(image), preferWifi, false)
        }

    internal fun installRelease(context: Context, device: JSONObject, remote: RepoVersion?, local: Uri?,
                                migrate: Boolean, source: String) =
        perform(firmware, "正在准备系统更新…") {
            val peer = requireNotNull(ble)
            check(identity === device) { "设备已改变，请重新检查更新" }
            check(!migrationPending) { MIGRATION_RECONNECT }
            boots.requireWritable(device.getString("device_id"))
            val catalog = readBleCatalog(device)
            if (migrate) {
                check(source == DEFAULT_REPOSITORY && local == null && remote != null) { MIGRATION_SOURCE }
                val board = currentBoard(peer)
                check(board.route(remote.bmcArtifact?.kind, true) == FirmwareRoute.MIGRATE) { DEVICE_CHANGED }
                if (!board.bridge) checkMigrationConditions(peer::command)
                val store = MigrationStore(context.noBackupFilesDir, board.id)
                firmware.message = "正在校验升级文件…"
                withContext(Dispatchers.IO) {
                    val manifest = try { fetchManifestText(migrationManifest) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { throw IOException(MIGRATION_UNAVAILABLE, e) }
                    store.prepare(board, remote, catalog, manifest) {
                        firmware.message = "正在下载系统 ${remote.version} · $it%"
                    }
                }
                migrationOwner = board.id
                return@perform migrateFirmware(context, peer, store)
            }
            val images = withContext(Dispatchers.IO) {
                val tmp = File.createTempFile("firmware-", ".zip", context.cacheDir)
                try {
                    if (remote != null) {
                        remote.artifact.downloadTo(tmp) { firmware.message = "正在下载系统 ${remote.version} · $it%" }
                    } else {
                        requireNotNull(context.contentResolver.openInputStream(requireNotNull(local))) { "无法打开 ZIP" }
                            .use { copyReleaseFile(it, tmp) }
                    }
                    firmware.message = "正在校验全部固件…"
                    ReleaseBundle(tmp, catalog).allFirmware(remote)
                } finally { tmp.delete() }
            }
            firmware.message = "正在连接设备 Wi-Fi…"
            uploadFirmware(context, peer, images, true, true)
        }

    private suspend fun currentBoard(peer: NextBle): BmcBoard {
        val expected = BmcBoard.read(requireNotNull(identity))
        check(ble === peer) { DEVICE_CHANGED }
        val actual = BmcBoard.read(JSONObject(peer.command("device-info")))
        check(ble === peer && expected == actual) { DEVICE_CHANGED }
        check(actual.layout != BmcLayout.UNKNOWN) { LAYOUT_ERROR }
        return actual
    }

    private suspend fun uploadFirmware(context: Context, peer: NextBle, images: List<OtaImage>,
                                       preferWifi: Boolean, autoBoot: Boolean,
                                       migration: MigrationStep? = null,
                                       checkpoint: ((PendingBoot) -> Unit)? = null): String {
        check(ble === peer) { "设备已改变，请重新选择" }
        val owner = requireNotNull(identity).getString("device_id")
        boots.requireWritable(owner)
        val board = currentBoard(peer)
        val bmc = images.firstOrNull { it.target == OtaTarget.BMC }
        val kind = bmc?.let { bmcImageKind(it.data) }
        val allowed = when (migration) {
            null -> board.route(kind, false) == FirmwareRoute.DIRECT
            MigrationStep.BRIDGE -> kind == BmcImageKind.BRIDGE && !board.bridge && board.layout != BmcLayout.NEW && images.size == 1
            MigrationStep.INSTALL -> kind == BmcImageKind.NEW && board.bridge && board.layout == BmcLayout.NEW
            else -> false
        }
        check(allowed) { INCOMPATIBLE_BMC }
        val cmd = if (images.any { it.target == OtaTarget.BMC }) "ota-reboot" else "boot"
        var lastAck: OtaAck? = null
        var lastReport = 0L
        var stage: OtaStage? = null
        suspend fun upload(wifi: ManagementHttp?) {
            check(ble === peer) { "设备已改变" }
            if (wifi != null && bmc != null) {
                board.checkWifi(withContext(Dispatchers.IO) {
                    JSONObject(wifi.request("GET", "/v1/bmc/firmware").decodeToString())
                })
                check(ble === peer && wifi.available) { DEVICE_CHANGED }
            }
            if (migration == MigrationStep.BRIDGE) checkMigrationConditions(peer::command)
            installImages(AndroidOtaLink(wifi, peer, board.layout.capacity), images, stage = {
                stage = it
                if (it == OtaStage.Commit) checkpoint?.invoke(PendingBoot(owner, checkNotNull(lastAck), cmd))
                // Record before hotspot cleanup. The BLE connection may already be gone.
                if (it == OtaStage.Committed)
                    boots.committed(PendingBoot(owner, checkNotNull(lastAck), cmd), ble === peer)
                progress = null
                firmware.message = it.message
            }) { update ->
                lastAck = update.ack
                val now = SystemClock.elapsedRealtime()
                if (now - lastReport >= 250 || update.received == update.total || update.received == 0) {
                    progress = update
                    lastReport = now
                }
            }
        }
        try {
            if (preferWifi) withManagementWifi(context) { upload(it) } else upload(null)
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            val message = stage?.interrupted ?: throw e
            throw IllegalStateException("$message\n${e.message.orEmpty()}", e)
        }
        check(ble === peer) { "固件已提交，连接已断开，请重连检查版本" }
        if (!autoBoot) return "设备已确认完整镜像并提交，可启动新固件"
        firmware.message = "固件已提交，正在重启…"
        return if (boots.start(owner, { ble === peer }, peer::command))
            "固件已提交，已请求重启。启动后请重新连接检查版本。"
        else "固件已提交，未收到重启确认。请重新连接检查版本。"
    }

    internal fun resumeMigration(context: Context, device: JSONObject) =
        perform(firmware, "正在核对上次更新…") {
            check(identity === device && migrationPending) { DEVICE_CHANGED }
            val peer = requireNotNull(ble)
            val store = MigrationStore(context.noBackupFilesDir, device.getString("device_id"))
            migrateFirmware(context, peer, store, manuallyConfirmed = true)
        }

    private suspend fun reconnectMigration(context: Context, target: NearbyBmc, owner: String): NextBle {
        firmware.message = "正在重新连接原通行证…"
        disconnectSelected()
        delay(3500)
        repeat(4) {
            try {
                withTimeout(18000) { connectInternal(context, target, null, owner, resumeOnly = true) }
                return checkNotNull(ble) { MIGRATION_RECONNECT }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                if (e.message == DEVICE_CHANGED) throw e
                delay(1500)
            }
        }
        error(MIGRATION_RECONNECT)
    }

    private suspend fun migrateFirmware(context: Context, initial: NextBle, store: MigrationStore,
                                        manuallyConfirmed: Boolean = false): String {
        val target = NearbyBmc(initial.managementDevice, deviceAlias, null, connectable = true, known = true)
        var peer = initial
        var retriedRestart = false
        repeat(6) { pass ->
            val board = currentBoard(peer)
            val state = store.state()
            when (val step = state.next(board)) {
                MigrationStep.BRIDGE, MigrationStep.INSTALL -> {
                    val bridge = step == MigrationStep.BRIDGE
                    val images = withContext(Dispatchers.IO) {
                        if (bridge) listOf(store.bridgeImage(board)) else store.images()
                    }
                    firmware.message = if (bridge) "正在安装过渡固件…" else "正在安装系统更新…"
                    val phase = if (bridge) MigrationPhase.BRIDGE_COMMIT else MigrationPhase.FINAL_COMMIT
                    uploadFirmware(context, peer, images, true, true, step) {
                        store.checkpoint(state.copy(phase = phase, boot = it))
                    }
                }
                MigrationStep.RESTART -> {
                    check(!retriedRestart) { MIGRATION_RECONNECT }
                    retriedRestart = true
                    val boot = checkNotNull(state.boot) { MIGRATION_RECONNECT }
                    check(boot.confirmed(board.id, peer.command("ota-status")) && ble === peer) { MIGRATION_RECONNECT }
                    boots.committed(boot, true)
                    boots.start(board.id, { ble === peer }, peer::command)
                }
                MigrationStep.SWITCH, MigrationStep.CHECK_SWITCH -> {
                    waitForAppReady(peer)
                    withContext(Dispatchers.IO) { store.verifyTarget() }
                    checkMigrationConditions(peer::command)
                    check(currentBoard(peer) == board) { DEVICE_CHANGED }
                    check(ble === peer && !boots.waiting(board.id)) { MIGRATION_RECONNECT }
                    val send: suspend (String) -> String = { command ->
                        check(ble === peer) { DEVICE_CHANGED }
                        if (command.startsWith("layout-migrate ")) firmware.message = "正在升级 BMC 分区…"
                        peer.command(command)
                    }
                    if (step == MigrationStep.CHECK_SWITCH) {
                        retryIdleSwitch(state, board, manuallyConfirmed && pass == 0, store::checkpoint, send)
                    } else switchLayout(state, store::checkpoint, send)
                }
                MigrationStep.VERIFY -> {
                    waitForAppReady(peer)
                    firmware.message = "正在核对系统版本…"
                    repeat(30) {
                        check(ble === peer) { MIGRATION_RECONNECT }
                        val catalog = try { readBleCatalog(requireNotNull(identity)) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        if (catalog != null) {
                            check(ble === peer) { MIGRATION_RECONNECT }
                            store.complete(catalog)
                            migrationOwner = null
                            return "系统更新完成，已核对 BMC 和系统版本"
                        }
                        delay(1000)
                    }
                    error("请等待通行证正常启动后再核对系统版本")
                }
            }
            peer = reconnectMigration(context, target, board.id)
        }
        error(MIGRATION_RECONNECT)
    }

    private suspend fun waitForAppReady(peer: NextBle) {
        firmware.message = "正在等待通行证启动…"
        withTimeoutOrNull(45000) {
            while (!readyForMigration(peer.command("power-status"))) {
                check(ble === peer) { DEVICE_CHANGED }
                delay(750)
            }
            true
        } ?: error("请等待通行证正常启动后再核对系统版本")
    }

    private suspend fun refreshBoot(peer: NextBle, owner: String): String =
        if (boots.refresh(owner, { ble === peer }, peer::command)) "上次提交已确认，可启动新固件"
        else "上次提交状态已改变，请检查固件版本"

    internal fun recheckFirmware() = perform(firmware, "正在核对上次提交…") {
        refreshBoot(requireNotNull(ble) { "请先连接完成更新的设备" }, requireNotNull(identity).getString("device_id"))
    }

    internal fun bootUpdated() = perform(firmware, "正在启动新固件…") {
        val peer = requireNotNull(ble) { "请先连接完成更新的设备" }
        val owner = requireNotNull(identity).getString("device_id")
        if (boots.start(owner, { ble === peer }, peer::command)) "已发送启动命令"
        else "固件已提交，未收到重启确认。请重新连接检查版本。"
    }
}
