package cc.iccmc.epassnext.manager.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.iccmc.epassnext.wireless.WirelessFiles

data class FileFailure(val operation: String, val path: String, val reason: String)

private fun committed(operation: String) = operation == "上传后处理" || operation == "删除后重扫"

internal fun fileErrorSummary(operation: String, reason: String): String {
    if (committed(operation)) return reason
    val errno = Regex("""errno=(\d+)""").find(reason)?.groupValues?.get(1)
    return when (errno) {
        "1", "13" -> "没有操作权限"
        "2" -> "文件或目录不存在"
        "17" -> "已有同名文件或目录"
        "20", "21" -> "文件与目录类型不符"
        "22" -> "设备拒绝了名称或参数"
        "28" -> if (operation == "上传扩列图") "设备空间不足，上传后需留出 5 MiB" else "设备存储空间不足"
        "30" -> "目标存储只读"
        "36" -> "名称或路径过长"
        "74" -> "素材清单校验失败"
        else -> when {
            "冲突" in reason || "别名" in reason -> "名称与其他文件或目录冲突"
            "过长" in reason || "255 个" in reason -> "名称或路径过长"
            "不能包含" in reason -> "名称包含不支持的字符"
            "结尾" in reason -> "名称不能以句点或空格结尾"
            "空间不足" in reason -> "存储空间不足"
            reason.isNotBlank() && reason.length <= 22 && '\n' !in reason -> reason
            else -> "${operation}失败"
        }
    }
}

@Composable
internal fun FileOperationError(
    operation: String, path: String, reason: String, modifier: Modifier = Modifier,
) {
    var details by rememberSaveable(operation, path, reason) { mutableStateOf(false) }
    val color = if (LocalContentColor.current == MaterialTheme.colorScheme.inverseOnSurface)
        LocalContentColor.current else MaterialTheme.colorScheme.error
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { details = true }) {
            Icon(Icons.Outlined.Info, "查看文件错误详情", tint = color)
        }
        Text(fileErrorSummary(operation, reason), style = MaterialTheme.typography.bodySmall,
            color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (details) {
        AlertDialog(
            onDismissRequest = { details = false },
            title = { Text(if (committed(operation)) operation else "文件操作失败") },
            text = {
                SelectionContainer {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("操作", style = MaterialTheme.typography.titleSmall)
                        Text(operation)
                        Text("文件或路径", style = MaterialTheme.typography.titleSmall)
                        Text(path.ifBlank { "未选择文件" })
                        Text(if (committed(operation)) "提示" else "失败原因", style = MaterialTheme.typography.titleSmall)
                        Text(reason)
                        if (committed(operation)) return@Column
                        Text("文件规范", style = MaterialTheme.typography.titleSmall)
                        Text("系统盘和数据盘使用相同规则。文件和每一级目录名最多 255 个 UTF-8 字节，常用汉字通常占 3 字节。")
                        Text("名称不能为空或只含空白，不能使用「.」或「..」，也不能以半角空格或英文句点结尾。")
                        Text("禁止控制字符和 / \\ : * ? \" < > |。斜杠仅用于分隔目录。")
                        Text("同目录下避免仅大小写不同的名称和 8.3 短名冲突，例如 Photoalbum.txt 与 PHOTOA~1.TXT。上传覆盖时请使用列表中的完整原名。")
                        Text("设备路径从 / 开始，最多 ${WirelessFiles.MAX_PATH_BYTES} 个 UTF-8 字节。上传时，目标路径和同目录的临时路径合计也不能超过这个长度。路径过长时可减少目录层级。")
                        Text("新建和上传时，父目录必须已存在。只能覆盖同名普通文件，单个文件须小于 4 GiB。")
                        Text("素材包必须包含 epconfig.json。包内文件使用相对路径，最多 1,849 个 UTF-8 字节。路径不能有空层级、重复文件或同名文件夹。ZIP 中每个文件解压后最多 200 MiB。")
                        Text("配置中引用的图片、视频和 Spine 资源也要符合这些规则，大小写须与包内名称一致。循环文件、已启用的入场文件和 Spine 素材的资源文件必须存在且不能为空。")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { details = false }) { Text("知道了") } },
        )
    }
}
