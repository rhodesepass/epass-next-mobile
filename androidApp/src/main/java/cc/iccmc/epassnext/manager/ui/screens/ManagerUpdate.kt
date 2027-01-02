package cc.iccmc.epassnext.manager.ui.screens

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cc.iccmc.epassnext.manager.repository.ManagerUpdates
import cc.iccmc.epassnext.manager.ui.components.formatFileSize
import cc.iccmc.epassnext.manager.ui.components.ReleaseNotes
import java.security.MessageDigest

@Composable
internal fun ManagerUpdateRow(updates: ManagerUpdates, tile: Modifier?, allowReminder: Boolean) {
    val context = LocalContext.current
    val installed = remember(context) {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    }
    val hint = if (updates.badge) "有新版本" else "检查新版本"
    ToolRow(Icons.Outlined.SystemUpdate, "管理器更新", "Android · ${installed.versionName}  $hint", updates.badge, tile) {
        updates.check(manual = true)
    }
    if (!updates.visible || !allowReminder) return

    val latest = updates.release
    var browserError by remember(latest) { mutableStateOf<String?>(null) }
    val problem = updates.problem ?: browserError
    val newer = latest?.newerThan(installed.longVersionCode) == true
    val signed = remember(latest) {
        latest != null && installed.signingInfo?.apkContentsSigners?.any {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray())
                .joinToString("") { b -> "%02x".format(b) } == latest.certificate
        } == true
    }
    AlertDialog(
        onDismissRequest = { updates.dismiss() },
        title = { Text("管理器更新") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("当前版本  ${installed.versionName}")
                if (latest != null) {
                    Text(when {
                        newer -> "发现新版本  ${latest.version} · ${formatFileSize(latest.bytes)}"
                        installed.longVersionCode == latest.code -> "已是最新版本"
                        else -> "当前版本高于线上版本 ${latest.version}"
                    }, style = MaterialTheme.typography.titleMedium)
                    ReleaseNotes(latest.version, latest.changelog, expanded = true,
                        earlier = latest.between(installed.longVersionCode))
                    if (!signed) Text("当前安装包与发布版签名不同，无法覆盖安装。请先导出本机素材。",
                        color = MaterialTheme.colorScheme.error)
                } else if (problem == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (problem != null && latest == null) TextButton(onClick = { updates.check(manual = true) }) { Text("重新检查") }
            if (latest != null && newer && signed) TextButton(onClick = {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(latest.apkUrl)))
                    updates.dismiss()
                } catch (_: android.content.ActivityNotFoundException) {
                    browserError = "无法打开浏览器，请访问 epnext.iccmc.cc/app 下载"
                }
            }) { Text("立即更新") }
        },
        dismissButton = {
            if (newer) {
                TextButton(onClick = { updates.dismiss(skip = true) }) { Text("跳过此版本") }
                TextButton(onClick = { updates.dismiss() }) { Text("稍后提醒") }
            } else TextButton(onClick = { updates.dismiss() }) { Text("关闭") }
        }
    )
}
