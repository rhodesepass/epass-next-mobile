package cc.iccmc.epassnext.wireless

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import cc.iccmc.epassnext.manager.ui.components.ReleaseNotes
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONObject
import java.io.File

internal enum class InstallPhase { OPENING, CONFIRM, WORKING, DONE, FAILED }

// STATX_MNT_ID_UNIQUE is unique only within one Linux boot. Keep both values
// from the catalog the user saw, including across a second downgrade prompt.
internal data class PackageCard(val mount: Long, val boot: String)

internal fun JSONObject.packageMount(key: String): Long? = when (val id = opt(key)) {
    is Int -> id.toLong()
    is Long -> id
    else -> null
}?.takeIf { it > 0L }

internal class InstallCatalog(val data: JSONObject, boot: String?) {
    val card = data.packageMount("sdMount")?.let { mount ->
        boot?.takeIf { it.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\n")) }
            ?.let { PackageCard(mount, it) }
    }
}

internal data class InstallState(
    val phase: InstallPhase,
    val info: Eppk? = null,
    val file: File? = null,
    val removal: JSONObject? = null,
    val card: PackageCard? = null,
    val deviceVersion: String? = null,
    val owner: String? = null,
    val remote: RepoSelection? = null,
    val message: String = "",
    val percent: Int? = null,
) {
    val storage get() = removal?.getString("source") ?: if (card != null) "sd" else "nand"
    val running get() = phase == InstallPhase.OPENING || phase == InstallPhase.WORKING

    fun versionFor(device: String?) = deviceVersion?.takeIf { !device.isNullOrBlank() && owner == device }
    fun mayRemoveOn(device: String?) = removal == null || (!device.isNullOrBlank() && owner == device)
}

internal data class InstallTarget(val name: String, val current: String?, val downgrade: Boolean)

internal fun Eppk.target(catalog: JSONObject?, system: Boolean, storage: String, deviceVersion: String?): InstallTarget {
    val items = catalog?.getJSONArray("items")
    val rows = if (items == null) emptyList() else List(items.length()) { items.getJSONObject(it) }
    val builtin = rows.firstOrNull { it.optString("source") == "rom" && it.optString("id") == id }
    require(system || uuid != null && builtin == null) { "请在「系统更新」中安装系统包。" }
    if (catalog != null) {
        require(!system || builtin != null) { "此包不属于当前设备的系统组件。" }
        compatibility.mismatch(catalog.packageDevice())?.let { throw IllegalArgumentException("软件包与当前设备的$it。") }
        require(storage != "sd" || sd && catalog.packageMount("sdMount") != null) { "存储卡不可用，请重新选择。" }
        for (row in rows) {
            if (row.optString("source") !in setOf(storage, "rom")) continue
            val sameId = row.optString("id") == id
            val sameUuid = uuid != null && uuid.equals(row.optString("uuid"), ignoreCase = true)
            if (sameId || sameUuid || row.optString("package") == pkg) {
                require(sameId && row.optString("package") == pkg &&
                    (sameUuid || uuid == null && row.optString("uuid").isEmpty())) {
                    "应用标识与设备上已有的软件包冲突。"
                }
            }
        }
    }
    val prior = rows.firstOrNull { it.optString("source") == storage && it.optString("package") == pkg }
    val installed = if (builtin != null && prior?.optBoolean("selected") != true) builtin else prior
    val current = deviceVersion ?: installed?.optString("version")?.takeIf { it.isNotBlank() }
    val downgrade = current != null && runCatching { packageOrder(version, current) < 0 }.getOrDefault(false)
    val label = if (uuid == null) builtin?.optString("name")?.ifBlank { null } else null
    return InstallTarget(label ?: name, current, downgrade)
}

@Composable
private fun InstallLocation(sd: Boolean, select: (Boolean) -> Unit) {
    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        for (card in listOf(false, true)) {
            Row(Modifier.heightIn(min = 48.dp).selectable(sd == card, role = Role.RadioButton,
                onClick = { select(card) }), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RadioButton(selected = sd == card, onClick = null)
                Text(if (card) "SD 卡" else "系统盘", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun PackageInstaller(
    state: InstallState, system: Boolean, connection: PackageConnection?, target: InstallTarget?,
    canChooseStorage: Boolean, ready: Boolean, onStorage: (Boolean) -> Unit,
    onConnect: () -> Unit, onConfirm: () -> Unit, onClose: () -> Unit, onPoll: (() -> Unit)?,
) {
    val connected = connection != null
    val confirm = state.phase == InstallPhase.CONFIRM
    val removing = state.removal != null
    val opening = state.phase == InstallPhase.OPENING
    val name = target?.name ?: state.info?.name ?: state.removal?.getString("name") ?: state.remote?.release?.name
    val version = state.info?.displayVersion ?: state.removal?.displayVersion() ?: state.remote?.let {
        if (it.item?.uuid == null) it.release.version else it.release.version.substringBefore("-r")
    }
    val description = state.info?.description ?: state.removal?.optString("description")
    val downgrade = target?.downgrade == true
    val what = if (system) "系统组件" else "应用"
    val action = when {
        removing -> "移除"
        downgrade -> "降级"
        target?.current == null -> "安装"
        target.current == state.info?.version -> "重新安装"
        else -> "更新"
    }
    val title = when {
        state.phase == InstallPhase.OPENING -> "正在打开软件包…"
        state.phase == InstallPhase.FAILED -> "无法打开软件包"
        else -> "软件包安装程序"
    }
    val canClose = state.phase != InstallPhase.WORKING
    Dialog(onDismissRequest = { if (canClose) onClose() },
        properties = DialogProperties(dismissOnBackPress = canClose, dismissOnClickOutside = canClose)) {
        Surface(shape = MaterialTheme.shapes.small, shadowElevation = 12.dp, modifier = Modifier.fillMaxWidth()) {
            Column {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, top = 22.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (name != null) {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            PackageIcon(name, state.removal, connection, remote = state.remote?.release?.icon, embedded = state.info?.icon)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis)
                                Text("版本 $version", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    } else Text(title, style = MaterialTheme.typography.titleLarge)
                    if (name != null) HorizontalDivider()
                    if (confirm) {
                        state.remote?.release?.let { ReleaseNotes(it.version, it.changelog) }
                        if (!description.isNullOrBlank()) Text(description, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        when {
                            !connected -> Text("连接 ePass 后即可继续。")
                            removing -> Text(if (system) "要移除此更新并恢复内置版本吗？" else "要从 ePass 移除此应用吗？")
                            downgrade -> {
                                Text("要将此${what}降级到旧版吗？")
                                Text("${target?.current} → ${state.info?.version}\n旧版可能无法读取新版保存的数据。",
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                            else -> {
                                Text("要在 ePass 上${action}此${what}吗？")
                                val current = target?.current
                                if (current != null && state.info != null && current != state.info.version) {
                                    val from = current.substringBefore("-r")
                                    val showRevision = from == version || state.info.uuid == null
                                    val change = if (showRevision) "$current → ${state.info.version}" else "$from → $version"
                                    Text(change, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                        if (connected && canChooseStorage) InstallLocation(state.card != null, onStorage)
                        if (connected && system && !removing) Text("更新时连接可能短暂中断。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        if (state.message.isNotEmpty()) Text(state.message)
                        if (state.running) {
                            if (state.percent == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
                if (canClose) Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.End) {
                    if (opening) {
                        TextButton(onClick = onClose) { Text("取消") }
                    } else if (confirm) {
                        TextButton(onClick = onClose) { Text("取消") }
                        if (!connected) TextButton(onClick = onConnect) { Text("连接设备") }
                        else TextButton(enabled = ready, onClick = onConfirm) {
                            Text(if (downgrade) "确认降级" else action)
                        }
                    } else {
                        if (onPoll != null) TextButton(enabled = ready, onClick = onPoll) { Text("查询上次任务") }
                        TextButton(onClick = onClose) { Text(if (state.phase == InstallPhase.DONE) "完成" else "确定") }
                    }
                }
            }
        }
    }
}
