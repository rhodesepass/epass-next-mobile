package cc.iccmc.epassnext.wireless

import android.net.Uri
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import cc.iccmc.epassnext.manager.ui.components.ReleaseNotes
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cc.iccmc.epassnext.manager.ui.components.formatFileSize
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal data class FirmwareVersions(
    val versions: List<RepoVersion>, val current: RepoVersion?, val layoutPending: Boolean,
) {
    val latest = versions.firstOrNull()
    val history = versions.drop(1)
    fun installed(version: RepoVersion) = current == version && !layoutPending
}

internal fun PackageRepository.versionsFor(catalog: JSONObject, board: BmcBoard? = null,
                                             official: Boolean = false): FirmwareVersions {
    val device = catalog.packageDevice()
    val versions = firmware.filter {
        it.compatibility.mismatch(device) == null &&
            board?.route(it.bmcArtifact?.kind, official) != FirmwareRoute.BLOCKED
    }
    val fw = catalog.getJSONObject("firmware")
    val root = fw.optString("rootfs")
    val bmc = fw.optString("bmc_version")
    val current = versions.singleOrNull {
        it.rootfs == root && (it.bmc.isBlank() || it.bmc == bmc)
    }
    // A small new BMC can already be running on the old layout after USB flashing.
    val layoutPending = current != null && board?.route(current.bmcArtifact?.kind, official) == FirmwareRoute.MIGRATE
    return FirmwareVersions(versions, current, layoutPending)
}

private data class UpdateChoice(val title: String, val action: String, val online: RepoVersion? = null,
                                val local: Uri? = null, val warning: String = "")

@Composable
private fun MigrationNotice() {
    Text("请让通行证保持开机，等待擦身记录同步完成。升级期间请保持外部供电，不要退出手机管理器。")
    Text("管理器将按需安装过渡固件，升级 BMC 分区后自动重连并安装正式整包。")
    Text("改写分区表时断电可能导致无法启动。此时需要在电脑网页端「工具 → 首次刷机」恢复，数据会被清空。",
        color = MaterialTheme.colorScheme.error)
}

@Composable
private fun MigrationDialog(onCancel: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onCancel, title = { Text("继续系统更新？") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { MigrationNotice() } },
        confirmButton = { TextButton(onClick = onConfirm) { Text("继续系统更新") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } })
}

@Composable
internal fun SystemUpdates(source: RepositorySource, catalog: JSONObject?, connected: Boolean, busy: Boolean,
                           status: String, onConnect: () -> Unit, refresh: () -> Unit,
                           onLocalPackage: () -> Unit, onPackage: (RepoSelection) -> Unit, showProgress: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val session = NextWireless
    val peer = session.identity
    val board = remember(peer) { peer?.let(BmcBoard::read) }
    val official = source.url == DEFAULT_REPOSITORY
    var attempt by remember { mutableIntStateOf(0) }
    var repo by remember(source.url, attempt) { mutableStateOf<PackageRepository?>(null) }
    var failure by remember(source.url, attempt) { mutableStateOf(false) }
    var choice by remember(peer, source.url, attempt) { mutableStateOf<UpdateChoice?>(null) }
    var history by remember(peer, source.url) { mutableStateOf(false) }
    var rescue by remember(peer) { mutableStateOf(false) }
    var expand by remember { mutableStateOf(false) }
    val ready = !busy && !session.busy
    val canInstall = ready && catalog != null && !session.migrationPending
    val canUpdateFirmware = canInstall && !session.firmwarePending
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: uri.lastPathSegment.orEmpty()
            choice = UpdateChoice(name, "全部安装", local = uri,
                warning = "外部 ZIP 可能包含旧版固件。请确认文件来源可信。")
        }
    }
    LaunchedEffect(source.url, attempt) {
        try { repo = source.load() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure = true }
    }
    fun checkAgain() {
        attempt++
        if (connected) refresh()
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("系统更新", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
        RepositoryMenu(source, ready) { close ->
            DropdownMenuItem(text = { Text("安装本地 ZIP") }, enabled = canUpdateFirmware,
                onClick = { close(); pick.launch(arrayOf("*/*")) })
            DropdownMenuItem(text = { Text("安装系统组件 .eppk") }, enabled = !session.migrationPending,
                onClick = { close(); onLocalPackage() })
            DropdownMenuItem(text = { Text("重新检查更新") }, onClick = { close(); checkAgain() })
            DropdownMenuItem(text = { Text(if (rescue) "收起单镜像救援" else "单镜像救援") },
                enabled = connected && !session.migrationPending, onClick = { close(); rescue = !rescue })
        }
    }
    val message = session.firmware.message
    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodyMedium)
    if (session.firmware.running) {
        val p = session.progress
        if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            LinearProgressIndicator(progress = { p.received.toFloat() / p.total }, modifier = Modifier.fillMaxWidth())
            Text("已传输 ${p.received * 100L / p.total}% · 已回读 ${formatFileSize(p.durable.toLong())}")
        }
    }
    if (session.migrationPending && peer != null) {
        if (!session.firmware.running) {
            Text("上次系统更新尚未完成，请保持通行证接入外部电源。")
            if (!official) Text(MIGRATION_SOURCE)
            OutlinedButton(enabled = ready && official, onClick = {
                choice = UpdateChoice("继续系统更新", "继续系统更新")
            }) { Text("继续系统更新") }
        }
    } else if (rescue && connected) OtaControls()
    else if (connected && session.reboot != null) {
        OutlinedButton(onClick = { session.bootUpdated() }, enabled = ready) { Text("启动新固件") }
    }
    if (connected && session.firmwarePending && !session.migrationPending && session.reboot == null && !session.firmware.running) {
        OutlinedButton(onClick = { session.recheckFirmware() }, enabled = ready) { Text("重新核对提交状态") }
    }
    if (session.firmware.running) return
    if (session.migrationPending && peer != null) {
        if (choice != null) MigrationDialog(onCancel = { choice = null }, onConfirm = {
            choice = null
            if (ready && official) {
                showProgress()
                session.resumeMigration(context, peer)
            }
        })
        return
    }
    if (!connected) {
        Text("连接通行证后自动检查更新")
        Button(shape = MaterialTheme.shapes.small, onClick = onConnect, enabled = ready) { Text("连接 ePass") }
    } else if (catalog == null) {
        if (status.isBlank()) Text("正在读取 ePass 版本…")
        else {
            Text(status, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = refresh, enabled = ready) { Text("重新读取设备") }
        }
    }
    val currentRepo = repo
    if (currentRepo == null) {
        if (failure) {
            Text("无法获取更新清单，请检查网络或软件源。")
            TextButton(onClick = { attempt++ }, enabled = ready) { Text("重试") }
        } else Text("正在获取更新清单…")
    }
    val firmware = catalog?.getJSONObject("firmware")
    val versions = if (catalog != null) currentRepo?.versionsFor(catalog, board, official) else null
    val current = versions?.current
    val latest = versions?.latest
    if (board?.layout == BmcLayout.UNKNOWN) Text(LAYOUT_ERROR, color = MaterialTheme.colorScheme.error)
    if (!official && board != null && board.layout != BmcLayout.NEW &&
        currentRepo?.firmware?.any { it.bmcArtifact?.kind == BmcImageKind.NEW } == true) Text(MIGRATION_SOURCE)
    if (firmware != null && versions != null) {
        val root = firmware.optString("rootfs").take(12)
        val label = when {
            latest == null -> "暂无兼容固件"
            current == null -> "可安装线上版本"
            versions.installed(latest) -> "已是最新系统版本"
            current == latest -> "升级 BMC 分区"
            else -> "发现系统更新"
        }
        Section(label) {
            Text("当前版本  ${current?.version ?: root} · Linux ${firmware.optString("linux", "未知")}")
            Text("BMC ${firmware.optString("bmc_version", "未知")}", style = MaterialTheme.typography.bodySmall)
            if (latest != null && !versions.installed(latest)) {
                Text("${latest.version} · ${formatFileSize(latest.artifact.bytes)}", style = MaterialTheme.typography.titleLarge)
                Text(latest.description)
                ReleaseNotes(latest.version, latest.changelog, expanded = true,
                    earlier = versions.versions.between(current?.version, latest))
                if (current == null) Text("当前系统未匹配到唯一发布版本，安装可能降级。")
                val action = when (current) {
                    latest -> "升级 BMC 分区"
                    null -> "安装线上版本"
                    else -> "一键升级"
                }
                Button(shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth(), enabled = canUpdateFirmware, onClick = {
                    choice = UpdateChoice(latest.version, action, online = latest,
                        warning = if (current == null) "无法判断版本先后，可能降级。" else "")
                }) { Text(action) }
            }
            if (latest != null && versions.installed(latest)) ReleaseNotes(latest.version, latest.changelog)
            if (versions.history.isNotEmpty()) {
                TextButton(onClick = { history = !history }, enabled = canInstall) {
                    Text(if (history) "收起历史版本" else "历史版本")
                }
                if (history) for (version in versions.history) {
                    val down = current != null && packageOrder(version.version, current.version) < 0
                    val action = when {
                        versions.installed(version) -> "当前版本"
                        current == version -> "升级 BMC 分区"
                        current == null -> "安装"
                        down -> "降级"
                        else -> "升级"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(version.version, Modifier.weight(1f))
                        OutlinedButton(shape = MaterialTheme.shapes.small, enabled = canUpdateFirmware && !versions.installed(version), onClick = {
                            choice = UpdateChoice(version.version, action, online = version,
                                warning = if (down || current == null) "旧版系统可能无法读取新版数据，请先备份重要文件。" else "")
                        }) { Text(action) }
                    }
                    ReleaseNotes(version.version, version.changelog,
                        earlier = versions.versions.between(current?.version, version))
                }
            }
        }
    }
    choice?.let { selected ->
        val migrate = selected.online != null && board?.route(selected.online.bmcArtifact?.kind, official) == FirmwareRoute.MIGRATE
        AlertDialog(onDismissRequest = { choice = null },
            title = { Text(if (migrate) "升级 BMC 分区并安装系统更新？" else "${selected.action}？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(session.deviceAlias.ifBlank { "ePass Next" })
                    Text(listOfNotNull(current?.version, selected.title).joinToString(" → "))
                    if (selected.warning.isNotEmpty()) Text(selected.warning, color = MaterialTheme.colorScheme.error)
                    if (migrate) MigrationNotice() else {
                        val targets = selected.online?.targets?.joinToString("、") ?: "包内全部 OTA 固件（包括可选项）"
                        Text("通过 Wi-Fi 安装 $targets，完成后自动重启。上次未提交的 BMC 暂存将被清除。请保持供电，写入中断可能需要救援。")
                    }
                    selected.online?.let { ReleaseNotes(it.version, it.changelog) }
                }
            },
            confirmButton = { TextButton(enabled = canUpdateFirmware && peer != null, onClick = {
                choice = null
                showProgress()
                session.installRelease(context, requireNotNull(peer), selected.online, selected.local, migrate, source.url)
            }) { Text(if (migrate) "确认升级 BMC 分区" else if (selected.action == "一键升级") "开始升级" else "确认${selected.action}") } },
            dismissButton = { TextButton(onClick = { choice = null }) { Text("取消") } })
    }
    if (catalog == null || currentRepo == null) return
    val rows = catalog.getJSONArray("items")
    val active = List(rows.length()) { rows.getJSONObject(it) }.filter { it.optBoolean("selected") }
        .associateBy { it.optString("package") }
    val device = catalog.packageDevice()
    val updates = currentRepo.packages.filter { item ->
        val installed = active[item.pkg]?.optString("version")
        val candidate = item.releases.latestFor(device)
        item.scope == "system" && installed != null && candidate != null &&
            runCatching { packageOrder(candidate.version, installed) > 0 }.getOrDefault(false)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("系统组件 · ${updates.size} 项可更新", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = { expand = !expand }) { Text(if (expand) "只看更新" else "全部版本") }
    }
    if (expand || updates.isNotEmpty()) {
        RepositoryPackages(if (expand) currentRepo else currentRepo.copy(packages = updates),
            true, catalog, canInstall, onPackage)
    }
}
