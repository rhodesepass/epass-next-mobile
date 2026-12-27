package cc.iccmc.epassnext.wireless

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

internal const val WIFI_PROFILE = "/root/.epass/wifi.conf"

private enum class NetworkForm { Station, Manual }

@Composable
internal fun NetworkToolsPage(back: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("网络配置", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = back) { Text("返回") }
        }
        val peer = NextWireless.identity
        if (peer == null) ConnectDevice("连接通行证后可配置和保存无线网络。")
        if (NextWireless.networkMessage.isNotBlank()) Text(NextWireless.networkMessage)
        key(peer) { NetworkToolsContent() }
    }
}

@Composable
private fun NetworkToolsContent() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val connected = NextWireless.connected
    var pending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    var form by remember { mutableStateOf<NetworkForm?>(null) }
    var formPeer by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var name by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var confirmForget by remember { mutableStateOf(false) }
    fun run(label: String, action: suspend () -> String) {
        if (pending) return
        pending = true
        result = label
        scope.launch {
            try { result = action() }
            catch (_: TimeoutCancellationException) { result = "连接超时，请检查网络后重试" }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { result = e.localizedMessage ?: "网络操作失败" }
            finally { pending = false }
        }
    }
    fun edit(mode: NetworkForm) {
        formPeer = NextWireless.identity
        name = if (mode == NetworkForm.Manual) "192.168.4.1" else ""
        secret = ""
        form = mode
    }
    val selected = form
    if (selected != null) {
        val manual = selected == NetworkForm.Manual
        AlertDialog(onDismissRequest = { form = null; secret = "" },
            title = { Text(if (manual) "手动验证当前网络" else "配置设备局域网") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (manual) "验证可达的设备地址和管理令牌，沿用手机的系统路由。"
                        else "填写手机所在的 2.4 GHz WLAN。验证成功后将替换通行证已保存的网络。")
                    OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(if (manual) "设备地址" else "Wi-Fi 名称") })
                    OutlinedTextField(secret, { secret = it }, singleLine = true,
                        label = { Text(if (manual) "管理令牌" else "Wi-Fi 密码") },
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                }
            }, confirmButton = {
                TextButton(enabled = name.isNotBlank() && (!manual || secret.isNotBlank()), onClick = {
                    val address = name
                    val credential = secret
                    form = null
                    secret = ""
                    run("正在验证设备网络…") {
                        if (manual) {
                            NextWireless.testManualWifi(context, address, credential.trim())
                            "已通过系统当前网络验证管理会话"
                        } else {
                            check(formPeer === NextWireless.identity && formPeer != null) { "蓝牙设备已改变，请重新填写配网信息" }
                            NextWireless.configureStation(context, address, credential)
                            "已验证并保存网络 $address"
                        }
                    }
                }) { Text(if (manual) "验证并连接" else "验证并保存") }
            }, dismissButton = { TextButton(onClick = { form = null; secret = "" }) { Text("取消") } })
    }
    val enabled = !pending && !NextWireless.busy
    if (confirmForget) AlertDialog(onDismissRequest = { confirmForget = false },
        title = { Text("忘记已保存网络？") },
        text = { Text("通行证上的应用将无法再连接这个网络，直到重新配网。") },
        dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("取消") } },
        confirmButton = { TextButton(enabled = enabled && connected, onClick = {
            confirmForget = false
            val peer = requireNotNull(NextWireless.identity)
            run("正在删除网络配置…") {
                try { withBleFiles(peer) { it.remove(WIFI_PROFILE) } }
                catch (e: WirelessFiles.FileError) { if (e.errno != 2L) throw e }
                "已忘记通行证保存的网络"
            }
        }) { Text("忘记网络") } })
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(shape = MaterialTheme.shapes.small, enabled = enabled && connected, onClick = {
            run("正在创建并验证设备热点…") { NextWireless.withManagementWifi(context, dedicated = true) { "设备直连热点验证成功" } }
        }) { Text("创建直连热点") }
        OutlinedButton(shape = MaterialTheme.shapes.small, enabled = enabled && connected, onClick = { edit(NetworkForm.Station) }) { Text("配置局域网") }
        OutlinedButton(shape = MaterialTheme.shapes.small, enabled = enabled && connected, onClick = { confirmForget = true }) { Text("忘记已保存网络") }
        OutlinedButton(shape = MaterialTheme.shapes.small, enabled = enabled && connected, onClick = {
            run("正在验证设备 Wi-Fi…") { NextWireless.testExistingWifi(context, false); "设备当前 Wi-Fi 验证成功" }
        }) { Text("使用设备当前 Wi-Fi") }
        OutlinedButton(shape = MaterialTheme.shapes.small, enabled = enabled && connected, onClick = {
            run("正在验证系统路由…") { NextWireless.testExistingWifi(context, true); "系统当前网络已验证这台通行证" }
        }) { Text("通过系统当前网络连接") }
        OutlinedButton(shape = MaterialTheme.shapes.small, enabled = enabled, onClick = { edit(NetworkForm.Manual) }) { Text("手动连接 · 地址和令牌") }
        OutlinedButton(shape = MaterialTheme.shapes.small, enabled = enabled && connected, onClick = {
            run("正在关闭设备 Wi-Fi…") { NextWireless.stopWifiFromTools(); "设备已确认关闭 Wi-Fi" }
        }) { Text("关闭设备 Wi-Fi") }
        if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (result.isNotBlank()) Text(result)
    }
}
