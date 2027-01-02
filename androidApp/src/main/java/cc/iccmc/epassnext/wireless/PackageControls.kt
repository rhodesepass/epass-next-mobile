package cc.iccmc.epassnext.wireless

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cc.iccmc.epassnext.manager.repository.LibraryDevice
import cc.iccmc.epassnext.manager.repository.WirelessLibraryDevice
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONObject

internal fun canPollPackage(owner: String?, device: String?) = !owner.isNullOrBlank() && owner == device

internal suspend fun refreshAfterPackage(
    invalidate: () -> Unit, read: suspend () -> InstallCatalog,
): InstallCatalog {
    // A committed operation invalidates the previous catalog before even a
    // timeout or a cancellation can interrupt the follow-up request.
    invalidate()
    return read()
}

internal interface PackageConnection {
    val deviceId: String
    suspend fun catalog(): InstallCatalog
    suspend fun readIcon(path: String, limit: Int): ByteArray
    suspend fun withWifi(action: suspend (LibraryDevice) -> Unit)
}

private const val BOOT_ID = "/proc/sys/kernel/random/boot_id"

// procfs reports size zero. Read the UUID and newline directly, before the
// catalog so a reboot in between cannot authorize the next boot's mount.
private suspend fun readInstallCatalog(readBoot: suspend () -> ByteArray,
                                       readCatalog: suspend () -> JSONObject): InstallCatalog {
    val boot = try { readBoot().decodeToString() }
    catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); null }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { null } // NAND operations do not require an SD identity.
    return InstallCatalog(readCatalog(), boot)
}

@Composable
internal fun rememberPackageConnection(): PackageConnection? {
    val context = LocalContext.current
    val peer = NextWireless.identity ?: return null
    return remember(context, peer) {
        object : PackageConnection {
            override val deviceId = peer.getString("device_id")
            override suspend fun catalog() = readInstallCatalog(
                { withBleFiles(peer) { it.readRange(BOOT_ID, 0, 37) } },
                { readBleCatalog(peer) },
            )

            override suspend fun readIcon(path: String, limit: Int) =
                withBleFiles(peer) { it.readFile(path, limit) }

            override suspend fun withWifi(action: suspend (LibraryDevice) -> Unit) {
                check(NextWireless.identity === peer) { "蓝牙设备已改变" }
                NextWireless.withManagementWifi(context) { http ->
                    action(WirelessLibraryDevice(http) { http.available && NextWireless.identity === peer })
                }
            }
        }
    }
}

private class ConfirmDowngrade(val result: JSONObject) : Exception()
private class CompletedJobError(message: String) : Exception(message)

internal class Packages(private val device: LibraryDevice, private val system: Boolean) {
    private suspend fun send(req: JSONObject): JSONObject {
        val reply = JSONObject(device.packageCommand(req.toString()))
        val err = reply.optInt("error")
        if (err != 0) {
            if (err == 114 && reply.optBoolean("downgrade")) throw ConfirmDowngrade(reply)
            val message = when (err) {
                16 -> "应用正在运行，请退出后重试"
                19 -> "存储卡已移除，请重新选择"
                116 -> "设备版本或存储卡已改变，请刷新后重试"
                28 -> if ((reply.optJSONObject("request") ?: req).optString("storage") == "sd")
                    "SD 卡空间不足，请为安装包和解包文件留出空间。" else "系统盘空间不足"
                74 -> "文件校验失败，请重新选择安装包"
                93 -> "软件包与设备的平台、架构或系统接口不兼容"
                95 -> when {
                    reply.optJSONObject("request")?.optString("storage") == "sd" -> "此软件包不能安装到 SD 卡"
                    system -> "请在「应用」中安装用户应用"
                    else -> "请在「系统更新」中安装系统包"
                }
                else -> "${reply.optString("message", "操作失败")}（$err）"
            }
            if (req.optString("action") == "poll" && !reply.optBoolean("pending")) throw CompletedJobError(message)
            error(message)
        }
        return reply
    }

    suspend fun catalog() = readInstallCatalog({
        val boot = ByteArrayOutputStream()
        device.readPackageFile(BOOT_ID, 37, boot::write)
        boot.toByteArray()
    }) {
        val path = send(JSONObject().put("action", "catalog")).getString("path")
        require(path == PACKAGE_CATALOG)
        JSONObject(device.downloadFileBytes(path).decodeToString()).also { it.packageDevice() }
    }

    suspend fun poll(job: String): JSONObject = withTimeout(90_000) {
        var result: JSONObject
        do {
            delay(350)
            result = send(JSONObject().put("action", "poll").put("job", job))
            check(result.getString("job") == job)
        } while (result.getBoolean("pending"))
        result
    }

    suspend fun submit(job: String, state: InstallState, target: InstallTarget?,
                       onSubmit: () -> Unit, progress: (Long, Long) -> Unit) {
        val req = JSONObject().put("storage", state.storage).put("job", job)
            .put("scope", if (system) "system" else "app")
        val card = if (state.storage == "sd") {
            requireNotNull(state.card) { "无法确认 SD 卡，请刷新后重新选择。" }
        } else null
        if (card != null) req.put("mount", card.mount).put("boot", card.boot)
        val prep = JSONObject(req.toString()).put("action", "prepare")
        if (state.removal == null) prep.put("bytes", requireNotNull(state.file).length())
        val preparedJob = send(prep)
        try {
            val dir = "/overlay/persist/packages/jobs/$job"
            if (card != null) {
                // Verify the persisted identity the worker will consume, even
                // with firmware that ignores a mount supplied to prepare.
                val prepared = try {
                    JSONObject(device.downloadFileBytes("$dir/request.json").decodeToString())
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { error("无法核对安装任务的 SD 卡，请刷新后重新选择。") }
                check(prepared.optString("job") == job && prepared.optString("action") == "prepare" &&
                    prepared.optString("scope") == req.getString("scope") && prepared.optString("storage") == "sd" &&
                    prepared.packageMount("mount") == card.mount && prepared.optString("boot") == card.boot) {
                    "设备已重启或 SD 卡已改变，请刷新后重新选择。"
                }
            }
            if (state.removal != null) {
                req.put("action", "remove").put("id", state.removal.getString("id"))
            } else {
                val info = requireNotNull(state.info)
                val root = if (card == null) dir else "/sd/.epass/packages/.jobs/$job"
                val stage = "$root/image.eppk"
                check(preparedJob.optString("stage") == stage) {
                    "设备返回的安装暂存位置不正确，请更新设备固件后重试。"
                }
                device.uploadStagedFile(requireNotNull(state.file), stage, state.storage, progress)
                req.put("action", "install").put("targetPackage", info.pkg).put("targetVersion", info.version)
                if (target?.downgrade == true) {
                    req.put("allowDowngrade", true).put("fromVersion", target.current)
                }
            }
            currentCoroutineContext().ensureActive()
        } catch (e: Exception) {
            // Never discard after submission: a lost reply can hide a live worker.
            withContext(NonCancellable) {
                runCatching { withTimeout(3_000) { send(req.put("action", "discard")) } }
            }
            throw e
        }
        onSubmit()
        send(req)
    }
}

private fun packageStorage(source: String) = when (source) {
    "rom" -> "内置"
    "sd" -> "SD 卡"
    "nand" -> "系统盘"
    "debug" -> "调试覆盖"
    "manual-sd" -> "SD 卡 · 手动"
    else -> "系统盘 · 手动"
}

@Composable
private fun PackageDescription(text: String) {
    if (text.isNotBlank()) Text(text, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun PackageControls(connection: PackageConnection? = rememberPackageConnection(), system: Boolean,
                             showProgress: () -> Unit = {},
                             source: RepositorySource = rememberRepositorySource(),
                             online: Boolean = false, command: String? = null, onCommandHandled: () -> Unit = {},
                             incoming: Uri? = null, onConsumed: () -> Unit = {},
                             onBusy: (Boolean) -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var listing by remember(connection) { mutableStateOf<InstallCatalog?>(null) }
    val data = listing?.data
    val card = listing?.card
    var status by remember(connection) { mutableStateOf("") }
    var reading by remember(connection) { mutableStateOf(false) }
    var job by rememberSaveable { mutableStateOf<String?>(null) }
    var jobOwner by rememberSaveable { mutableStateOf<String?>(null) }
    val deviceId = connection?.deviceId
    val originalDevice = canPollPackage(jobOwner, deviceId)
    val jobHint = if (originalDevice) "请先查询上次任务。" else "请重新连接原通行证，查询上次任务。"
    var dialog by remember { mutableStateOf<InstallState?>(null) }
    var opening by remember { mutableStateOf<Job?>(null) }
    var picker by remember { mutableStateOf(false) }
    var installed by rememberSaveable { mutableStateOf(false) }
    val connected = connection != null
    val busy = reading || dialog?.running == true
    val enabled = connected && !busy && !NextWireless.busy
    val file = dialog?.file
    DisposableEffect(file) { onDispose { file?.delete() } }
    LaunchedEffect(busy) { onBusy(busy) }

    fun readCatalog() {
        if (!enabled || reading) return
        reading = true
        status = ""
        if (system) showProgress()
        scope.launch {
            try {
                listing = requireNotNull(connection).catalog()
            } catch (e: TimeoutCancellationException) { status = "读取超时，请重试。" }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = e.message ?: "读取失败，请重试。" }
            finally { reading = false }
        }
    }

    fun openPackage(source: Uri? = null, remote: RepoSelection? = null) {
        if (dialog?.running == true) return
        val start = InstallState(InstallPhase.OPENING, remote = remote,
            message = if (remote == null) "" else "正在下载…")
        dialog = start
        opening = scope.launch {
            var temp: File? = null
            try {
                if (source != null) {
                    val name = withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                        }.getOrNull() ?: source.lastPathSegment.orEmpty()
                    }
                    require(name.endsWith(".eppk", true)) {
                        if (system) "请选择 .eppk 系统包。" else "请选择 .eppk 应用包。"
                    }
                }
                val snapshot = File.createTempFile("install-", ".eppk", context.cacheDir)
                temp = snapshot
                val item = withContext(Dispatchers.IO) {
                    if (remote != null) {
                        val task = currentCoroutineContext()
                        remote.release.artifact.downloadTo(snapshot) { percent ->
                            task.ensureActive()
                            dialog = start.copy(message = "正在下载… $percent%", percent = percent)
                        }
                    } else if (source != null) {
                        requireNotNull(context.contentResolver.openInputStream(source)) { "无法读取软件包。" }
                            .use { copyReleaseFile(it, snapshot) }
                    }
                    val info = readEppk(snapshot)
                    if (remote != null) {
                        val row = requireNotNull(remote.item)
                        require(row.id == info.id && row.pkg == info.pkg && row.uuid == info.uuid &&
                            remote.release.version == info.version && remote.release.compatibility == info.compatibility) {
                            "软件包与仓库清单不一致。"
                        }
                    }
                    when {
                        remote == null -> info
                        info.uuid == null -> info.copy(name = remote.release.name)
                        else -> info.copy(sd = info.sd && remote.release.sd)
                    }
                }
                dialog = InstallState(InstallPhase.CONFIRM, info = item, file = snapshot, remote = remote)
                temp = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ensureActive()
                dialog = InstallState(InstallPhase.FAILED, message =
                    when {
                        e is IllegalArgumentException || e is IllegalStateException -> e.message.orEmpty()
                        remote != null -> "下载失败，请检查网络后重试。"
                        else -> "无法读取软件包，请重新选择。"
                    })
            } finally {
                temp?.delete()
            }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { value ->
        if (value != null) openPackage(value)
    }
    LaunchedEffect(incoming, dialog?.running) {
        if (incoming != null && dialog?.running != true) {
            openPackage(incoming)
            onConsumed()
        }
    }
    LaunchedEffect(command) {
        if (!system && command != null) {
            onCommandHandled()
            if (command == "pick") pick.launch(arrayOf("*/*")) else readCatalog()
        }
    }
    LaunchedEffect(connection, NextWireless.busy, dialog?.phase) {
        if (enabled && data == null && status.isEmpty()) {
            readCatalog()
        }
    }

    fun runJob(state: InstallState, target: InstallTarget?, resume: String? = null) {
        if (!enabled || dialog?.running == true || deviceId.isNullOrBlank()) return
        if (resume != null && (!originalDevice || job != resume)) return
        if (resume == null && (job != null || listing == null || !state.mayRemoveOn(deviceId))) return
        val removing = state.removal != null
        val working = state.copy(phase = InstallPhase.WORKING,
            info = state.info?.let { it.copy(name = target?.name ?: it.name) })
        fun update(label: String, percent: Int? = null) {
            dialog = working.copy(message = label, percent = percent)
        }
        fun fail(message: String) {
            if (state.storage == "sd") {
                listing = null
                status = ""
            }
            dialog = working.copy(phase = InstallPhase.FAILED, file = null, message = message)
        }
        update(if (resume != null) "正在查询结果…" else if (removing) "正在移除…" else "正在准备安装…")
        scope.launch {
            suspend fun work(device: LibraryDevice) {
                val packages = Packages(device, system)
                val id = resume ?: UUID.randomUUID().toString().replace("-", "")
                if (resume == null) {
                    packages.submit(id, state, target, onSubmit = {
                        jobOwner = deviceId
                        job = id
                        update(if (removing) "正在移除…" else "正在安装…")
                    }) { pos, length ->
                        val percent = (pos * 100 / length.coerceAtLeast(1)).toInt().coerceIn(0, 100)
                        update("正在传输… $percent%", percent)
                    }
                }
                val result = packages.poll(id)
                job = null
                jobOwner = null
                val what = if (system) "系统组件" else "应用"
                val label = when {
                    result.getJSONObject("request").getString("action") == "remove" -> "已移除"
                    result.optBoolean("downgrade") -> "已降级"
                    target?.current != null -> "已更新"
                    else -> "已安装"
                }
                val message = if (state.info == null && state.removal == null)
                    "${result.optString("name", what)}$label。" else "$what$label。"
                try {
                    listing = refreshAfterPackage({ listing = null }, packages::catalog)
                    status = ""
                } catch (e: CancellationException) {
                    if (e !is TimeoutCancellationException) throw e
                    status = "读取列表超时，请刷新。"
                } catch (_: Exception) { status = "未能更新列表，请刷新。" }
                dialog = working.copy(phase = InstallPhase.DONE, file = null,
                    message = message + status.takeIf { listing == null }.orEmpty())
            }
            try {
                requireNotNull(connection).withWifi(::work)
            } catch (e: ConfirmDowngrade) {
                job = null
                if (state.file != null && state.info?.pkg == e.result.optString("package") &&
                    state.info.version == e.result.optString("version")) {
                    dialog = state.copy(phase = InstallPhase.CONFIRM, deviceVersion = e.result.getString("currentVersion"), owner = deviceId)
                } else fail("设备版本已改变，请重新选择软件包。")
            } catch (e: CompletedJobError) { job = null; fail(e.message.orEmpty()) }
            catch (e: TimeoutCancellationException) { fail(if (job == null) "连接超时，请重试。" else "设备未返回结果，请重新连接后查询任务。") }
            catch (e: CancellationException) { throw e }
            catch (e: java.net.SocketException) { fail(if (job == null) "设备网络已断开，请重试。" else "网络已断开，请重新连接后查询任务。") }
            catch (e: Exception) { fail(e.message ?: "连接失败，请重试。") }
        }
    }

    dialog?.let { state ->
        val check = remember(state, data, card, deviceId, job) {
            runCatching {
                if (state.phase != InstallPhase.CONFIRM) return@runCatching null
                check(job == null) { jobHint }
                check(!connected || state.mayRemoveOn(deviceId)) { "设备已改变，请重新选择要移除的应用。" }
                if (state.storage == "sd" && data != null) {
                    require(card != null && state.card == card) { "设备已重启或 SD 卡已改变，请刷新后重新选择。" }
                }
                state.info?.target(data, system, state.storage, state.versionFor(deviceId))
            }
        }
        val target = check.getOrNull()
        val failure = check.exceptionOrNull()?.message ?: status.takeIf {
            state.phase == InstallPhase.CONFIRM && connected && data == null && !reading && it.isNotBlank()
        }
        val display = when {
            failure != null -> InstallState(InstallPhase.FAILED, message = failure)
            job != null && !originalDevice && state.phase == InstallPhase.FAILED -> state.copy(message = jobHint)
            else -> state
        }
        val pending = job?.takeIf { originalDevice && state.phase == InstallPhase.FAILED && failure == null }
        PackageInstaller(display, system, connection, target,
            canChooseStorage = !system && state.info?.sd == true && card != null,
            ready = enabled && (state.phase != InstallPhase.CONFIRM || data != null),
            onStorage = { dialog = state.copy(card = if (it) card else null, deviceVersion = null) },
            onConnect = { picker = true }, onConfirm = { runJob(state, target) },
            onClose = { opening?.cancel(); dialog = null },
            onPoll = if (pending == null) null else ({ runJob(state, null, pending) }))
    }
    if (picker) BlePicker { picker = false }
    if (!busy && job != null && dialog == null) {
        Text(jobHint)
        TextButton(enabled = enabled && originalDevice, onClick = {
            runJob(InstallState(InstallPhase.WORKING), null, job)
        }) { Text("查询上次任务") }
    }
    if (system) {
        SystemUpdates(source, data, connected, busy, status, onConnect = { picker = true },
            refresh = { listing = null; readCatalog() }, onLocalPackage = { pick.launch(arrayOf("*/*")) },
            onPackage = { openPackage(remote = it) }, showProgress = showProgress)
        if (data == null) return
        TextButton(onClick = { installed = !installed }) {
            Text(if (installed) "收起设备详情" else "设备详情与已安装组件")
        }
        if (!installed) return
    }
    if (online && !system) {
        if (connected && data == null && status.isNotBlank()) {
            Text(status, color = MaterialTheme.colorScheme.error)
            TextButton(enabled = enabled, onClick = { readCatalog() }) { Text("重新读取设备") }
        }
        key(source.url) {
            RepositoryPanel(source, data, !busy && !NextWireless.busy && (!connected || data != null)) {
                openPackage(remote = it)
            }
        }
        return
    }
    if (!system && data == null && !reading && status.isBlank() && job == null) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodyMedium)
            if (data == null && status.isNotBlank()) {
                TextButton(enabled = enabled, onClick = { readCatalog() }) { Text("重新读取设备") }
            }
            data?.let { catalog ->
                if (system) {
                    val fw = catalog.getJSONObject("firmware")
                    val slot = fw.optString("bmc_slot").takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                    Text("系统 ${fw.optString("rootfs").take(12)} · Linux ${fw.optString("linux")}\n" +
                         "OpenSBI ${fw.optString("opensbi","未知").take(12)}\n" +
                         "BMC ${fw.optString("bmc_version", "未知")}$slot\n" +
                         "BMC 构建 ${fw.optString("bmc_build","未知")}\n" +
                         "srgnboot ${fw.optString("srgnboot_version","未知")}\n" +
                         "触控 ${fw.optString("touchVersion","未知")} · 目标 ${fw.optString("touchTarget","未知")}",
                         style = MaterialTheme.typography.bodyMedium)
                }
                val items = catalog.getJSONArray("items")
                val rows = (0 until items.length()).map { items.getJSONObject(it) }
                    .filter { it.optString("scope") == if (system) "system" else "app" }
                if (rows.isEmpty()) Text(if (system) "暂无系统包" else "尚未安装应用")
                for ((index, row) in rows.withIndex()) {
                    val src = row.getString("source")
                    val state = when(row.optString("state")) {
                        "active" -> if (row.optBoolean("running")) "运行中" else "已选用"
                        "conflict" -> "同名冲突"
                        "superseded" -> "未选用"
                        "incompatible" -> "不兼容"
                        else -> "待修复"
                    }
                    if (system || index > 0) HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (!system || row.optString("kind") == "app") {
                            PackageIcon(row.getString("name"), row, connection)
                        }
                        Column(Modifier.weight(1f)) {
                            Text("${row.getString("name")}  ${row.displayVersion()}")
                            PackageDescription(row.optString("description"))
                            Text("${packageStorage(src)} · $state", style = MaterialTheme.typography.bodySmall)
                        }
                        if (src == "nand" || src == "sd") TextButton(enabled = enabled && (src != "sd" || card != null),
                            onClick = { dialog = InstallState(InstallPhase.CONFIRM, removal = row, owner = deviceId,
                                card = if (src == "sd") card else null) }) { Text("移除") }
                    }
                }
            }
        }
    }
}
