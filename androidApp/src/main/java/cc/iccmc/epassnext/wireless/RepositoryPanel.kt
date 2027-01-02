package cc.iccmc.epassnext.wireless

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cc.iccmc.epassnext.manager.ui.components.ReleaseNotes
import kotlinx.coroutines.*
import org.json.JSONObject

internal data class RepoSelection(val item: RepoItem?, val release: RepoVersion)

internal fun List<RepoVersion>.between(installed: String?, target: RepoVersion): List<Pair<String, String>> {
    if (installed == null || none { it.version == installed }) return emptyList()
    return filter { it.changelog.isNotBlank() && packageOrder(it.version, installed) > 0 &&
        packageOrder(it.version, target.version) < 0 }.map { it.version to it.changelog }
}

@Composable
internal fun RepositoryPanel(source: RepositorySource, catalog: JSONObject?, enabled: Boolean,
                             onPackage: (RepoSelection) -> Unit) {
    var repo by remember { mutableStateOf<PackageRepository?>(null) }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    var task by remember { mutableStateOf<Job?>(null) }
    fun start(message: String, block: suspend () -> Unit) {
        if (loading.isNotEmpty()) return
        error = ""
        loading = message
        task = scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "读取仓库失败" }
            finally { loading = "" }
        }
    }
    fun refresh() = start("正在读取软件源…") { repo = source.load() }
    LaunchedEffect(Unit) { refresh() }
    val ready = enabled && loading.isEmpty()
    if (ready) DisposableEffect(source) {
        source.refreshAction = ::refresh
        onDispose { source.refreshAction = null }
    }
    if (loading.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(loading,Modifier.weight(1f))
        TextButton(onClick = { task?.cancel() }) { Text("取消") }
    }
    if (error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
    if (repo == null && loading.isEmpty()) TextButton(onClick = ::refresh) { Text("重试") }
    val current = repo ?: return
    RepositoryPackages(current, false, catalog, ready, onPackage)
}

@Composable
internal fun RepositoryPackages(current: PackageRepository, system: Boolean, catalog: JSONObject?,
                                ready: Boolean, onPackage: (RepoSelection) -> Unit) {
    val device = catalog?.packageDevice()
    val active = catalog?.getJSONArray("items")?.let { array ->
        List(array.length()) { array.getJSONObject(it) }.filter { it.optBoolean("selected") }
    }.orEmpty()
    val items = current.packages.filter { it.scope == if (system) "system" else "app" }
    val target = device?.platform ?: "全部平台"
    Text("${current.channel} · $target · ${items.size} 个软件包", style = MaterialTheme.typography.bodySmall)
    items.forEach { item ->
        key(item.pkg) {
            val installed = active.firstOrNull { it.optString("package")==item.pkg }
            val missing = system && catalog != null && catalog.getJSONArray("items").let { rows ->
                (0 until rows.length()).none { i ->
                    val row = rows.getJSONObject(i)
                    row.optString("source") == "rom" && row.optString("package") == item.pkg
                }
            }
            val conflict = installed != null && item.uuid != null && installed.optString("uuid") != item.uuid
            VersionPicker(item,item.releases,installed?.optString("version"),device,ready && !missing && !conflict,onPackage)
            if (missing) Text("当前系统没有此内置组件")
            else if (conflict) Text("同名应用的 UUID 不匹配")
        }
    }
}

@Composable
private fun VersionPicker(item: RepoItem, versions: List<RepoVersion>, installed: String?, device: PackageDevice?,
                          enabled: Boolean, pick: (RepoSelection) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun reason(v: RepoVersion) = device?.let { v.compatibility.mismatch(it) }
    var selected by remember(versions,device) {
        mutableStateOf(versions.latestFor(device) ?: versions.first())
    }
    val release = selected
    val down = installed != null && runCatching { packageOrder(release.version,installed)<0 }.getOrDefault(false)
    val mismatch = reason(release)
    HorizontalDivider()
    Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (item.uuid != null) PackageIcon(release.name, remote=release.icon)
        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(release.name,style=MaterialTheme.typography.titleSmall)
            if (release.description.isNotBlank()) Text(release.description,style=MaterialTheme.typography.bodySmall)
            if (installed != null) Text("已选用 " + installed,
                style=MaterialTheme.typography.bodySmall)
            if (mismatch != null) Text(mismatch, style = MaterialTheme.typography.bodySmall)
            ReleaseNotes(release.version, release.changelog, earlier =
                if (device != null && mismatch == null) versions.filter { reason(it) == null }.between(installed, release)
                else emptyList())
            Box {
                TextButton(enabled=enabled,onClick={open=true},contentPadding=PaddingValues(0.dp)) {
                    Text("${release.version}  ▾")
                }
                DropdownMenu(expanded=open,onDismissRequest={open=false}) {
                    versions.forEach { v ->
                        val problem = reason(v)
                        val spec = v.compatibility
                        val suffix = when {
                            problem != null -> problem
                            device != null -> ""
                            else -> listOf(spec.platforms.joinToString("/"), spec.arch,
                                spec.abi.joinToString("/").let { if (it.isBlank()) "" else "ABI $it" })
                                .filter { it.isNotBlank() }.joinToString(" · ")
                        }
                        DropdownMenuItem(text={ Text(listOf(v.version, suffix).filter { it.isNotEmpty() }.joinToString(" · ")) },
                            enabled=problem == null, onClick={selected=v;open=false})
                    }
                }
            }
        }
        TextButton(enabled = enabled && mismatch == null, onClick = { pick(RepoSelection(item,release)) }) {
            Text(when { mismatch != null -> "不兼容"; down -> "选用旧版"; installed == null -> "安装"; release.version == installed -> "重装"; else -> "更新" })
        }
    }
}
