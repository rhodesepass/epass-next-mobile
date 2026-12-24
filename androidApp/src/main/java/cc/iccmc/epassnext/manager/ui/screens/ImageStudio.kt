package cc.iccmc.epassnext.manager.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cc.iccmc.epassnext.image.BootLogo
import cc.iccmc.epassnext.manager.image.*
import cc.iccmc.epassnext.manager.ui.components.LogoCropDialog
import cc.iccmc.epassnext.manager.ui.theme.LocalDataFont
import cc.iccmc.epassnext.wireless.NextWireless
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ImageStudio() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val deviceId = NextWireless.identity?.optString("device_id")
    var sourceUri by rememberSaveable { mutableStateOf<String?>(null) }
    var cropCandidate by rememberSaveable { mutableStateOf<String?>(null) }
    var logoRect by rememberSaveable { mutableStateOf<Rect?>(null) }
    var logoRotation by rememberSaveable { mutableIntStateOf(0) }
    var photo by remember(sourceUri, logoRect, logoRotation) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(sourceUri, logoRect, logoRotation) { mutableStateOf(sourceUri != null) }
    var fill by rememberSaveable { mutableStateOf(false) }
    var colors by rememberSaveable { mutableIntStateOf(256) }
    var busy by remember { mutableStateOf(false) }
    var message by remember(deviceId) { mutableStateOf("") }
    var status by remember(deviceId) { mutableStateOf<LogoStatus?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    val capacity = status?.capacity ?: BootLogo.LIMIT
    val art = remember(photo, fill) { StudioArtwork(photo, fill) }
    var converted by remember(art, colors) { mutableStateOf<StudioLogo?>(null) }
    var preview by remember(photo, converted) { mutableStateOf<Bitmap?>(null) }
    val hasContent = photo != null
    val canEdit = !busy && !loading

    fun runJob(label: String, action: suspend () -> String) {
        if (busy) return
        busy = true
        message = label
        scope.launch {
            try { message = action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.localizedMessage ?: "操作失败" }
            finally { busy = false }
        }
    }

    LaunchedEffect(sourceUri, logoRect, logoRotation) {
        val uri = sourceUri ?: return@LaunchedEffect
        try {
            photo = withContext(Dispatchers.IO) {
                StudioArtwork.loadLogo(context, Uri.parse(uri), logoRect, logoRotation)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = "图片读取失败：${e.localizedMessage ?: "请选择另一张图片"}" }
        finally { loading = false }
    }
    LaunchedEffect(art, converted, hasContent) {
        if (!hasContent) { preview = null; return@LaunchedEffect }
        val result = converted
        try {
            preview = withContext(Dispatchers.Default) {
                if (result == null) art.render(270)
                else Bitmap.createBitmap(result.pixels, BootLogo.WIDTH, BootLogo.HEIGHT, Bitmap.Config.ARGB_8888)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { preview = null; message = e.localizedMessage ?: "生成预览失败" }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            cropCandidate = uri.toString()
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
        if (uri != null) runJob("正在导出…") {
            val bytes = withContext(Dispatchers.Default) {
                (converted?.takeIf { it.gzip.size <= capacity } ?: art.encodeLogo(colors, capacity)).gzip
            }
            withContext(Dispatchers.IO) {
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "无法打开所选文件" }
                    .use { it.write(bytes) }
            }
            "已导出 ${bytes.size} 字节"
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("开机 Logo", style = MaterialTheme.typography.headlineMedium)
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.medium)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium).padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(126.dp).aspectRatio(1f).background(androidx.compose.ui.graphics.Color.Black),
                contentAlignment = Alignment.Center) {
                preview?.let { Image(it.asImageBitmap(), "设备画面预览", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
                if (loading) CircularProgressIndicator()
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("480 × 480", fontFamily = LocalDataFont.current, style = MaterialTheme.typography.titleMedium)
                Text("C8 · gzip", fontFamily = LocalDataFont.current, style = MaterialTheme.typography.labelLarge)
                converted?.let {
                    Text("${it.colors} 色 · ${it.gzip.size} B" + if (it.block > 1) "\n${it.block} × ${it.block} 像素采样" else "",
                        style = MaterialTheme.typography.bodySmall)
                }
                Button(shape = MaterialTheme.shapes.small, onClick = { pick.launch(arrayOf("image/*")) }, enabled = canEdit) { Text(if (photo == null) "导入图片" else "更换图片") }
                if (photo != null) TextButton(onClick = { cropCandidate = sourceUri }, enabled = canEdit) {
                    Text("重新裁剪")
                }
            }
        }
        Text("调色板", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(16, 64, 256).forEach { count ->
                FilterChip(colors == count, { colors = count }, { Text("最多 ${count} 色") }, enabled = canEdit)
            }
        }
        status?.let {
            Text("设备当前使用${if (it.source == "custom") "自定义" else "默认"} Logo · 容量 ${it.capacity} B",
                style = MaterialTheme.typography.bodySmall)
        }
        if (deviceId != null && status == null) TextButton(onClick = {
            runJob("正在读取设备 Logo 状态…") {
                status = NextWireless.withManagementWifi(context) { device ->
                    withContext(Dispatchers.IO) { LogoStatus.parse(device.getLogo()) }
                }
                ""
            }
        }, enabled = canEdit) { Text("查看设备 Logo 状态") }
        OutlinedButton(shape = MaterialTheme.shapes.small, onClick = {
            runJob("正在量化颜色并压缩…") {
                converted = withContext(Dispatchers.Default) { art.encodeLogo(colors, capacity) }
                "预览已更新为设备实际使用的索引图"
            }
        }, enabled = canEdit && hasContent && capacity > 0, modifier = Modifier.fillMaxWidth()) { Text("生成开机画面预览") }
        OutlinedButton(shape = MaterialTheme.shapes.small, onClick = { save.launch("boot-logo.c8.gz") },
            enabled = canEdit && hasContent, modifier = Modifier.fillMaxWidth()) { Text("导出 C8 gzip") }
        Button(shape = MaterialTheme.shapes.small, onClick = {
            val asset = converted ?: return@Button
            runJob("正在写入并核对 Logo…") {
                NextWireless.withManagementWifi(context) { device ->
                    val latest = withContext(Dispatchers.IO) { LogoStatus.parse(device.getLogo()) }
                    status = latest
                    if (!latest.acceptsPreview(asset)) {
                        converted = withContext(Dispatchers.Default) { art.encodeLogo(colors, latest.capacity) }
                        return@withManagementWifi "设备容量已变化，尚未写入。请检查新预览后再次点写入"
                    }
                    val written = withContext(Dispatchers.IO) { LogoStatus.parse(device.putLogo(asset.gzip)) }
                    written.verify(asset)
                    status = written
                    "设备已确认长度与 CRC32，下次开机使用此 Logo"
                }
            }
        }, enabled = canEdit && converted != null && preview != null && deviceId != null, modifier = Modifier.fillMaxWidth()) { Text("写入开机 Logo") }
        TextButton({ confirmReset = true }, enabled = canEdit && deviceId != null) { Text("恢复设备默认 Logo") }
        if (deviceId == null) Text("连接蓝牙设备后即可写入或恢复开机 Logo。", style = MaterialTheme.typography.bodySmall)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodyMedium)
    }
    cropCandidate?.let { uri ->
        LogoCropDialog(
            uri = Uri.parse(uri),
            initialRect = logoRect.takeIf { uri == sourceUri },
            initialRotation = if (uri == sourceUri) logoRotation else 0,
            onCancel = { cropCandidate = null },
            onApply = { rect, rotation ->
                sourceUri = uri
                logoRect = rect
                logoRotation = rotation
                fill = rect != null
                cropCandidate = null
                message = ""
            }
        )
    }
    if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false },
        title = { Text("恢复默认开机 Logo？") }, text = { Text("下次开机将显示固件内置的图案。") },
        dismissButton = { TextButton({ confirmReset = false }) { Text("取消") } },
        confirmButton = { TextButton({
            confirmReset = false
            runJob("正在恢复默认 Logo…") {
                NextWireless.withManagementWifi(context) { device ->
                    val reset = withContext(Dispatchers.IO) { LogoStatus.parse(device.resetLogo()) }
                    check(reset.source == "default") { "设备未确认恢复默认 Logo" }
                    status = reset
                }
                "设备已恢复默认开机 Logo"
            }
        }) { Text("恢复默认") } })
}
