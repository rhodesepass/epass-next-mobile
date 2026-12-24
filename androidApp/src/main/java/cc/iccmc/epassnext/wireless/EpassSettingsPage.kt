package cc.iccmc.epassnext.wireless

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cc.iccmc.epassnext.clock.DeviceClock
import cc.iccmc.epassnext.clock.syncDeviceClock
import cc.iccmc.epassnext.manager.repository.syncWirelessClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

internal enum class MenuField(val id: Int, val range: IntRange) {
    Brightness(0, 1..9), Theme(1, 0..1), SkipIntro(2, 0..1), HideOverlay(3, 0..1),
    Mode(4, 0..2), Interval(5, 0..4), LowBattery(6, 0..1), Boot(7, 0..2)
}

internal class MenuSettings(private val values: ByteArray) {
    operator fun get(field: MenuField) = values[field.id].toInt() and 255
    init {
        require(values.size == 8 && MenuField.entries.all {
            this[it] in it.range || it == MenuField.Boot && this[it] == 255
        }) { "设备设置格式无效" }
    }
}

internal fun WirelessFiles.menuSettings(field: MenuField? = null, value: Int = 0): MenuSettings {
    if (field == null) return MenuSettings(settings())
    require(value in field.range)
    return MenuSettings(settings(byteArrayOf(field.id.toByte(), value.toByte()))).also {
        check(it[field] == value) { "通行证未确认设置，请刷新" }
    }
}

internal suspend fun deviceCommand(peer: JSONObject, request: String): String {
    currentCoroutineContext().ensureActive()
    check(NextWireless.identity === peer) { "设备已切换" }
    // 离开页面时先消费已发出的 ATT 回调，避免断开整条管理连接。
    val result = withContext(NonCancellable) { NextWireless.command(request) }
    check(NextWireless.identity === peer) { "设备已切换" }
    return result
}

@Composable
internal fun ConnectDevice(message: String) {
    var picker by remember { mutableStateOf(false) }
    if (picker) BlePicker { picker = false }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(message)
            Button(shape = MaterialTheme.shapes.small, enabled = !NextWireless.busy, onClick = { picker = true }) { Text("选择蓝牙设备") }
        }
    }
}

@Composable
private fun SettingLink(label: String, value: String = "", enabled: Boolean = true, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = action).heightIn(min = 50.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        if (value.isNotBlank()) Text(value, color = MaterialTheme.colorScheme.primary)
        Icon(Icons.Outlined.ChevronRight, null)
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, change, enabled = enabled)
    }
}

internal suspend fun refreshSettings(
    menu: suspend () -> Unit, clock: suspend () -> Unit,
): String {
    val errors = mutableListOf<String>()
    suspend fun attempt(label: String, read: suspend () -> Unit) {
        try {
            read()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            errors.add("${label}读取失败，请刷新核对")
        }
    }
    attempt("菜单设置", menu)
    attempt("时间设置", clock)
    return errors.joinToString("，")
}

@Composable
internal fun EpassSettingsPage(onBack: () -> Unit, open: (String) -> Unit) {
    val peer = NextWireless.identity
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var settings by remember(peer) { mutableStateOf<MenuSettings?>(null) }
    var clock by remember(peer) { mutableStateOf<DeviceClock?>(null) }
    var pending by remember(peer) { mutableStateOf(false) }
    var message by remember(peer) { mutableStateOf("") }
    val enabled = peer != null && !pending && !NextWireless.busy
    fun request(action: suspend (JSONObject) -> Unit) {
        if (!enabled || peer == null) return
        pending = true
        message = ""
        scope.launch {
            try { action(peer) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "操作失败，请刷新后重试" }
            finally { pending = false }
        }
    }
    fun refresh() = request { selected ->
        settings = null
        clock = null
        message = refreshSettings(
            menu = { settings = withBleFiles(selected) { it.menuSettings() } },
            clock = { clock = DeviceClock.parse(deviceCommand(selected, "time-status")) },
        )
    }
    fun set(field: MenuField, value: Int) = request { selected ->
        settings = null
        try {
            settings = withBleFiles(selected) { it.menuSettings(field, value) }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("设置写入未确认，当前值未知，请刷新核对", e)
        }
        if (field == MenuField.Boot) message = "启动选项已保存，关机再开机生效。"
    }
    LaunchedEffect(peer, NextWireless.busy) { if (settings == null) refresh() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ePass 设置", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            if (peer != null) TextButton(enabled = enabled, onClick = ::refresh) { Text("刷新") }
            TextButton(onClick = onBack) { Text("返回") }
        }
        if (peer == null) ConnectDevice("连接通行证后，可调整亮度、主题、干员播放和系统时间。")
        if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
        if (peer != null && settings == null && !pending) {
            Text("未读到主界面设置。请确认通行证已回到主界面，且已更新 BMC、文件服务和主界面。")
        }
        settings?.let { data ->
            @Composable fun choice(label: String, field: MenuField, choices: List<String>) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    SettingLink(label, choices.getOrNull(data[field]) ?: "未知", enabled) { expanded = true }
                    DropdownMenu(expanded, { expanded = false }) {
                        choices.forEachIndexed { index, name ->
                            DropdownMenuItem(text = { Text(name) }, onClick = {
                                expanded = false
                                if (index != data[field]) set(field, index)
                            })
                        }
                    }
                }
            }
            @Composable fun toggle(label: String, field: MenuField) {
                SettingSwitch(label, data[field] == 1, enabled) { set(field, if (it) 1 else 0) }
            }
            Section("显示与外观") {
                var draft by remember(data, pending) { mutableIntStateOf(data[MenuField.Brightness]) }
                Text("屏幕亮度   $draft / 9")
                Slider(draft.toFloat(), { draft = it.roundToInt() }, valueRange = 1f..9f, steps = 7,
                    enabled = enabled, onValueChangeFinished = {
                        if (draft != data[MenuField.Brightness]) set(MenuField.Brightness, draft)
                    })
                choice("主题", MenuField.Theme, listOf("Sable Ops", "孤星 Lone Trail"))
                choice("启动选项", MenuField.Boot, listOf("仅显示 Logo", "标准信息", "滚动日志"))
                SettingLink("开机 Logo") { open("logo") }
            }
            Section("干员播放") {
                toggle("跳过入场动画", MenuField.SkipIntro)
                toggle("不显示信息层", MenuField.HideOverlay)
                choice("切换模式", MenuField.Mode, listOf("顺序播放", "随机播放", "手动切换"))
                if (data[MenuField.Mode] != 2)
                    choice("自动切换间隔", MenuField.Interval, listOf("1 分钟", "3 分钟", "5 分钟", "10 分钟", "30 分钟"))
            }
        }
        if (clock != null || settings != null) Section("系统设置") {
            settings?.let { data ->
                SettingSwitch("低电量自动关机", data[MenuField.LowBattery] == 1, enabled) {
                    set(MenuField.LowBattery, if (it) 1 else 0)
                }
            }
            clock?.let { time ->
                val offset = ZoneOffset.ofTotalSeconds(time.offsetMinutes * 60)
                val date = (if (time.valid) Instant.ofEpochSecond(time.epoch) else Instant.now()).atOffset(offset)
                Text(if (time.valid) date.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm XXX")) else "设备时间未设置")
                SettingSwitch("连接时自动校时", time.automatic, enabled) { automatic ->
                    request { selected ->
                        clock = null
                        deviceCommand(selected, "time-policy " + if (automatic) "1" else "0")
                        clock = DeviceClock.parse(deviceCommand(selected, "time-status"))
                        check(clock?.automatic == automatic) { "设备未确认校时设置" }
                    }
                }
                Row {
                    TextButton(enabled = enabled, onClick = {
                        request { selected ->
                            clock = null
                            clock = syncWirelessClock(true) { deviceCommand(selected, it) }
                        }
                    }) { Text("同步手机时间") }
                    TextButton(enabled = enabled, onClick = {
                        DatePickerDialog(context, { _, year, month, day ->
                            TimePickerDialog(context, { _, hour, minute ->
                                request { selected ->
                                    val target = OffsetDateTime.of(year, month + 1, day, hour, minute, 0, 0, offset)
                                    clock = null
                                    clock = syncDeviceClock(true, target.toEpochSecond(), time.offsetMinutes) {
                                        deviceCommand(selected, it)
                                    }
                                }
                            }, date.hour, date.minute, true).show()
                        }, date.year, date.monthValue - 1, date.dayOfMonth).show()
                    }) { Text("设置日期和时间") }
                }
            }
        }
        Section("连接与设备") {
            SettingLink("无线网络") { open("network") }
            SettingLink("擦身通信") { open("streetpass") }
        }
        Section("系统维护") {
            SettingLink("系统更新") { open("ota") }
            SettingLink("调试工具") { open("debug-tools") }
        }
    }
}
