package cc.iccmc.epassnext.wireless

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import cc.iccmc.epassnext.manager.repository.safeName
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import cc.iccmc.epassnext.manager.ui.theme.LocalDataFont
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal fun fileTransferFraction(done: Long, total: Long): Float? =
    if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null

internal fun needsFileWifi(size: Long): Boolean {
    require(size >= 0)
    return size > 64 * 1024
}

private suspend fun <T> transferFile(context: Context, peer: JSONObject, size: Long, action: (WirelessFiles) -> T): T {
    if (!needsFileWifi(size)) return withBleFiles(peer, action)
    check(NextWireless.identity === peer) { "设备已切换" }
    return NextWireless.withManagementWifi(context) { http ->
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            action(http.fileService {
                job.ensureActive()
                check(NextWireless.identity === peer && http.available) { "设备连接已改变" }
            })
        }
    }
}

@Composable
fun DeviceFilesPage() {
    val peer = NextWireless.identity
    if (peer == null) {
        ConnectDevice("通过蓝牙连接通行证后即可浏览文件。")
        return
    }
    key(peer) { FilesBrowser(peer) }
}

internal fun validDevicePath(value: String) = value == "/" ||
    (value.startsWith("/") && value.drop(1).split('/').all(::safeName))

internal fun deviceChildPath(parent: String, name: String) = parent.trimEnd('/') + "/" + name

internal fun folderNameError(parent: String, name: String): String? = when {
    name.isBlank() -> "请输入文件夹名称"
    name == "." || name == ".." -> "不能使用「.」或「..」作为文件夹名称"
    !safeName(name) || name.any { it.isISOControl() } -> "名称不能包含斜杠、反斜杠或控制字符"
    name.length > 255 -> "文件夹名称过长"
    // EFS1 单帧 1948 字节，扣除 32 字节头部。
    deviceChildPath(parent, name).encodeToByteArray().size > 1916 -> "设备路径过长"
    else -> null
}

@Composable
private fun FilesBrowser(peer: JSONObject) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var path by rememberSaveable { mutableStateOf("/root") }
    var retry by remember { mutableIntStateOf(0) }
    var cursor by remember(path, retry) { mutableLongStateOf(0) }
    var next by remember(path, retry) { mutableStateOf<Long?>(null) }
    var stat by remember(path, retry) { mutableStateOf<WirelessFiles.Stat?>(null) }
    val names = remember(path, retry) { mutableStateListOf<String>() }
    val seen = remember(path, retry) { hashSetOf<String>() }
    var readAttempt by remember(path, retry, cursor) { mutableIntStateOf(0) }
    var bytes by remember(path, retry, cursor) { mutableStateOf(byteArrayOf()) }
    var previewText by remember(path, retry, cursor) { mutableStateOf("") }
    var hex by remember(path) { mutableStateOf<Boolean?>(null) }
    var loading by remember(path, retry, cursor) { mutableStateOf(true) }
    var transferring by remember { mutableStateOf(false) }
    var fraction by remember { mutableStateOf<Float?>(null) }
    val busy = loading || transferring || NextWireless.busy
    var error by remember(path, retry, cursor) { mutableStateOf("") }
    var status by remember(path) { mutableStateOf("") }
    var upload by rememberSaveable { mutableStateOf<Uri?>(null) }
    var destination by rememberSaveable { mutableStateOf("") }
    var jump by rememberSaveable { mutableStateOf<String?>(null) }
    var newFolder by rememberSaveable(path) { mutableStateOf(false) }
    var readError by remember(path, retry, cursor) { mutableStateOf("") }
    if (newFolder && stat?.directory == true) {
        NewFolderDialog(path, busy, onDismiss = { newFolder = false }) { target ->
            status = ""
            error = ""
            withBleFiles(peer) { it.mkdir(target) }
            status = "已创建文件夹 $target"
            retry++
        }
    }
    jump?.let { input ->
        val target = input.trimEnd('/').ifEmpty { "/" }
        AlertDialog(onDismissRequest = { jump = null }, title = { Text("打开设备路径") },
            text = {
                OutlinedTextField(input, { jump = it }, label = { Text("文件或目录的绝对路径") },
                    singleLine = true, isError = !validDevicePath(target))
            },
            dismissButton = { TextButton(onClick = { jump = null }) { Text("取消") } },
            confirmButton = { TextButton(enabled = input.isNotEmpty() && validDevicePath(target), onClick = {
                path = target
                jump = null
            }) { Text("打开") } })
    }
    fun transfer(action: suspend () -> String) {
        if (transferring) return
        transferring = true
        status = ""
        error = ""
        scope.launch {
            try { status = action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "文件传输失败"; status = "" }
            finally {
                fraction = null
                transferring = false
            }
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) transfer {
            val name = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull()?.takeIf(::safeName)
            }
            destination = if (stat?.regular == true) path else deviceChildPath(path, name.orEmpty())
            upload = uri
            ""
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) transfer {
            val source = path
            val size = withBleFiles(peer) { it.stat(source) }.also { require(it.regular) }.size
            val link = if (needsFileWifi(size)) "Wi-Fi" else "蓝牙"
            status = "正在通过 $link 下载…"
            transferFile(context, peer, size) { files ->
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { stream ->
                    var done = 0L
                    files.readTo(source, size) {
                        stream.write(it)
                        done += it.size
                        fraction = fileTransferFraction(done, size)
                        status = "$link · 已下载 $done / $size B"
                    }
                }
            }
            "已下载 $size B"
        }
    }
    upload?.let { uri ->
        val target = destination
        val valid = target != "/" && validDevicePath(target)
        AlertDialog(onDismissRequest = { upload = null }, title = { Text("上传文件") },
            text = {
                Column {
                    OutlinedTextField(destination, { destination = it }, label = { Text("设备目标路径") },
                        singleLine = true, isError = !valid)
                    Text("同名文件将在回读校验通过后被替换。")
                }
            },
            dismissButton = { TextButton(onClick = { upload = null }) { Text("取消") } },
            confirmButton = { TextButton(enabled = valid && !busy, onClick = {
                upload = null
                transfer {
                    status = "正在准备文件…"
                    val temp = File.createTempFile("upload-", ".tmp", context.cacheDir)
                    try {
                        val size = withContext(Dispatchers.IO) {
                            requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                                temp.outputStream().use { input.copyTo(it) }
                            }
                        }
                        val link = if (needsFileWifi(size)) "Wi-Fi" else "蓝牙"
                        status = "正在通过 $link 上传…"
                        transferFile(context, peer, size) { files ->
                            RandomAccessFile(temp, "r").use { source ->
                                files.writeAtomicFrom(target, size, { offset, count ->
                                    source.seek(offset)
                                    ByteArray(count).also { source.readFully(it) }
                                }) { done, total ->
                                    fraction = fileTransferFraction(done, total)
                                    status = if (done == total) "正在回读校验…" else "$link · 已上传 $done / $total B"
                                }
                            }
                        }
                        retry++
                        "已上传并校验 $target"
                    } finally { temp.delete() }
                }
            }) { Text("确认上传") } })
    }
    fun up() { path = path.substringBeforeLast('/').ifEmpty { "/" } }
    BackHandler(enabled = path != "/" && !transferring) { up() }
    LaunchedEffect(path, cursor, retry, readAttempt) {
        loading = true
        readError = ""
        val source = path
        val offset = cursor
        try {
            val meta = stat ?: withBleFiles(peer) { it.stat(source) }.also { stat = it }
            when {
                meta.directory -> {
                    val page = withBleFiles(peer) { it.listPage(source, offset) }
                    names.addAll(page.names.filter(seen::add))
                    next = page.next
                }
                meta.regular -> {
                    val window = withBleFiles(peer) { it.readRange(source, offset, 1539) }
                    bytes = window.copyOf(minOf(window.size, 1536))
                    previewText = blePreviewText(window, bytes.size, offset > 0)
                    if (hex == null) hex = bytes.contains(0) || '\uFFFD' in previewText
                    next = (offset + bytes.size).takeIf { bytes.size == 1536 && (meta.size == 0L || it < meta.size) }
                }
                else -> error = "此条目是符号链接或特殊文件。"
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { readError = e.localizedMessage ?: "读取失败" }
        finally { loading = false }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("文件管理", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            IconButton(enabled = !busy, onClick = { retry++ }) { Icon(Icons.Default.Refresh, "刷新") }
            if (stat?.directory == true) IconButton(enabled = !busy, onClick = { newFolder = true }) {
                Icon(Icons.Default.CreateNewFolder, "新建文件夹")
            }
            IconButton(enabled = !busy && (stat?.regular == true || stat?.directory == true),
                onClick = { importer.launch(arrayOf("*/*")) }) { Icon(Icons.Default.Upload, "上传") }
            if (stat?.regular == true) IconButton(enabled = !busy, onClick = {
                exporter.launch(path.substringAfterLast('/'))
            }) { Icon(Icons.Default.Download, "下载") }
        }
        PathBar(path, !transferring, { path = it }, { jump = path })
        HorizontalDivider()
        val progress = fraction
        if (progress != null) {
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        } else if (loading || transferring) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        if (readError.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(readError, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
            TextButton(enabled = !busy, onClick = { readAttempt++ }) { Text("重试") }
        }
        if (stat?.directory == true) key(path, retry) {
            DirectoryList(peer, path, names, next, busy || readError.isNotEmpty() || jump != null || upload != null || newFolder,
                enabled = !transferring, onNext = { cursor = it }, onOpen = { path = it })
        } else if (stat?.regular == true) {
            if (stat!!.size in 1..8388608L && path.substringAfterLast('.').lowercase() in listOf("png", "jpg", "jpeg", "webp", "gif")) {
                var preview by remember(path, retry) { mutableStateOf(false) }
                var image by remember(path, retry) { mutableStateOf<android.graphics.Bitmap?>(null) }
                if (preview) LaunchedEffect(path, retry) {
                    try {
                        image = transferFile(context, peer, requireNotNull(stat).size) { fs ->
                            val data = fs.readFile(path, 8 shl 20)
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                            val side = maxOf(bounds.outWidth, bounds.outHeight)
                            require(side > 0) { "无法识别图片" }
                            var step = 1
                            while (side / step > 768) step *= 2
                            bounds.inJustDecodeBounds = false
                            bounds.inSampleSize = step
                            requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, bounds))
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.localizedMessage ?: "读取图片失败"; preview = false }
                }
                if (!preview) OutlinedButton(shape = MaterialTheme.shapes.small, enabled = !busy, onClick = { preview = true }) { Text("预览图片") }
                else image?.let { Image(it.asImageBitmap(), "文件图片预览", Modifier.fillMaxWidth().heightIn(max = 200.dp)) }
                    ?: LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            key(path, retry) {
                FilePreview(bytes, previewText, stat!!.size, cursor, next, busy, hex == true,
                    onToggle = { hex = hex != true }, onSeek = {
                        if (cursor != it) {
                            next = null
                            cursor = it
                        }
                    })
            }
        }
    }
}

@Composable
internal fun NewFolderDialog(
    parent: String, busy: Boolean, onDismiss: () -> Unit, create: suspend (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    var name by rememberSaveable(parent) { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var failure by remember(name) { mutableStateOf<String?>(null) }
    val invalid = folderNameError(parent, name)
    val message = failure ?: invalid?.takeIf { name.isNotEmpty() }
    fun submit() {
        if (busy || creating || folderNameError(parent, name) != null) return
        val target = deviceChildPath(parent, name)
        creating = true
        failure = null
        scope.launch {
            try {
                create(target)
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: WirelessFiles.FileError) {
                failure = when (e.errno) {
                    17L -> "已存在同名文件或文件夹，请换个名称"
                    1L, 13L -> "没有权限在此目录创建文件夹"
                    28L -> "设备存储空间不足"
                    30L -> "此目录只读"
                    36L -> "文件夹名称或路径过长"
                    else -> e.message
                }
            } catch (e: Exception) {
                failure = e.localizedMessage ?: "创建文件夹失败"
            } finally {
                creating = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!creating) onDismiss() },
        title = { Text("新建文件夹") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(parent, maxLines = 1, overflow = TextOverflow.StartEllipsis)
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().focusRequester(focus),
                    label = { Text("文件夹名称") }, singleLine = true, enabled = !creating,
                    isError = message != null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }))
                if (message != null) Text(message, color = MaterialTheme.colorScheme.error)
                if (creating) LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("通过蓝牙在当前目录创建。", style = MaterialTheme.typography.bodySmall)
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && !creating && invalid == null, onClick = ::submit) {
                Text(if (creating) "创建中…" else "创建")
            }
        },
        dismissButton = { TextButton(enabled = !creating, onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun PathBar(path: String, enabled: Boolean, open: (String) -> Unit, edit: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(enabled = enabled && path != "/", onClick = {
            open(path.substringBeforeLast('/').ifEmpty { "/" })
        }) { Icon(Icons.Default.ArrowUpward, "上一级") }
        val scroll = rememberScrollState()
        LaunchedEffect(path, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
        Row(Modifier.weight(1f).horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = enabled, onClick = { open("/") }) { Text("/") }
            val parts = path.split('/').filter(String::isNotEmpty)
            parts.forEachIndexed { index, name ->
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp))
                if (index == parts.lastIndex) {
                    SelectionContainer { Text(name, Modifier.padding(horizontal = 8.dp), maxLines = 1) }
                } else {
                    TextButton(enabled = enabled, onClick = { open("/" + parts.take(index + 1).joinToString("/")) }) {
                        Text(name)
                    }
                }
            }
        }
        IconButton(enabled = enabled, onClick = edit) { Icon(Icons.Default.Edit, "打开路径") }
    }
}

internal fun shouldLoadDirectory(count: Int, lastVisible: Int, next: Long?, paused: Boolean) =
    !paused && next != null && lastVisible >= 0 && lastVisible >= count - 5

@Composable
private fun DirectoryList(
    peer: JSONObject, path: String, names: List<String>, next: Long?, paused: Boolean,
    enabled: Boolean, onNext: (Long) -> Unit, onOpen: (String) -> Unit
) {
    val state = rememberLazyListState()
    val metadata = remember { mutableStateMapOf<String, WirelessFiles.Stat?>() }
    val nearEnd by remember(names.size, next, paused) {
        derivedStateOf {
            shouldLoadDirectory(names.size, state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1, next, paused)
        }
    }
    LaunchedEffect(nearEnd, next) {
        if (nearEnd && next != null) onNext(next)
    }
    // 目录帧只有名称。滑动停止后串行补齐可见条目，给翻页和打开文件让路。
    LaunchedEffect(paused, nearEnd) {
        if (paused || nearEnd) return@LaunchedEffect
        snapshotFlow { state.layoutInfo.visibleItemsInfo.mapNotNull { names.getOrNull(it.index) } }
            .collectLatest { visible ->
                delay(150)
                for (name in visible) {
                    if (metadata.containsKey(name)) continue
                    metadata[name] = try { withBleFiles(peer) { it.stat(deviceChildPath(path, name)) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
            }
    }
    val context = LocalContext.current
    LazyColumn(Modifier.fillMaxSize(), state = state) {
        items(names, key = { it }) { name ->
            val info = metadata[name]
            val folder = info?.directory == true
            Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { onOpen(deviceChildPath(path, name)) }
                .heightIn(min = 56.dp).padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(when {
                    folder -> Icons.Default.Folder
                    info?.regular == true -> Icons.AutoMirrored.Filled.InsertDriveFile
                    info != null -> Icons.Default.Link
                    else -> Icons.AutoMirrored.Filled.Article
                }, if (folder) "文件夹" else null, Modifier.size(26.dp),
                    tint = if (folder) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (info?.regular == true) Text(Formatter.formatShortFileSize(context, info.size),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (folder) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp))
            }
            HorizontalDivider(Modifier.padding(start = 38.dp))
        }
        if (!paused && names.isEmpty() && next == null) item {
            Text("目录为空", Modifier.padding(vertical = 24.dp))
        }
    }
}

internal fun parseFileOffset(input: String, size: Long): Long? {
    val value = input.trim()
    val offset = if (value.startsWith("0x", ignoreCase = true)) value.drop(2).toLongOrNull(16)
        else value.toLongOrNull()
    return offset?.takeIf { it in 0 until size }
}

internal fun hexRow(bytes: ByteArray, start: Int, columns: Int, offset: Long, digits: Int): String {
    val end = minOf(bytes.size, start + columns)
    val address = (offset + start).toString(16).padStart(digits, '0')
    val data = (start until end).joinToString(" ") { (bytes[it].toInt() and 255).toString(16).padStart(2, '0') }
    val ascii = buildString {
        for (i in start until end) append(bytes[i].toInt().let { if (it in 32..126) it.toChar() else '.' })
    }
    return "$address  " + data.padEnd(columns * 3 - 1) + "  $ascii"
}

@Composable
private fun FilePreview(
    bytes: ByteArray, text: String, size: Long, offset: Long, next: Long?, busy: Boolean,
    hex: Boolean, onToggle: () -> Unit, onSeek: (Long) -> Unit
) {
    var jump by remember { mutableStateOf<String?>(null) }
    jump?.let { input ->
        val target = parseFileOffset(input, size)
        AlertDialog(onDismissRequest = { jump = null }, title = { Text("跳转到偏移位置") },
            text = {
                OutlinedTextField(input, { jump = it }, singleLine = true, isError = input.isNotEmpty() && target == null,
                    label = { Text("字节偏移量") }, supportingText = { Text("输入十进制数或以 0x 开头的十六进制数") })
            }, confirmButton = {
                TextButton(enabled = target != null && !busy, onClick = {
                    target?.let(onSeek)
                    jump = null
                }) { Text("跳转") }
            }, dismissButton = { TextButton(onClick = { jump = null }) { Text("取消") } })
    }
    Text("$size B · 偏移 $offset B · 已读 ${bytes.size} B", Modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { onSeek((offset - 1536).coerceAtLeast(0)) }, enabled = !busy && offset > 0) { Text("上一段") }
        TextButton(onClick = { next?.let(onSeek) }, enabled = !busy && next != null) { Text("下一段") }
        TextButton(onClick = { jump = "" }, enabled = !busy && size > 0) { Text("跳转") }
        TextButton(onClick = onToggle) { Text(if (hex) "显示文本" else "十六进制") }
    }
    key(offset, hex) {
        if (hex) HexPreview(bytes, offset)
        else {
            val lines = remember(text) { text.lines() }
            SelectionContainer {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(lines) { Text(it, fontFamily = LocalDataFont.current, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

@Composable
private fun HexPreview(bytes: ByteArray, offset: Long) {
    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace,
        fontSize = 12.sp, lineHeight = 19.sp, letterSpacing = 0.sp)
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val digits = maxOf(8, (offset + bytes.size).toString(16).length)
        val columns = listOf(16, 8, 4).firstOrNull {
            measurer.measure("0".repeat(digits + 4 * it + 3), style).size.width <= constraints.maxWidth
        } ?: 2
        val width = maxOf(maxWidth, with(androidx.compose.ui.platform.LocalDensity.current) {
            measurer.measure("0".repeat(digits + 4 * columns + 3), style).size.width.toDp()
        })
        SelectionContainer {
            Box(Modifier.horizontalScroll(rememberScrollState())) {
                LazyColumn(Modifier.width(width).fillMaxHeight()) {
                    items((bytes.size + columns - 1) / columns) { index ->
                        Text(hexRow(bytes, index * columns, columns, offset, digits), style = style, softWrap = false)
                    }
                }
            }
        }
    }
}

internal fun blePreviewText(window: ByteArray, count: Int, skipCarried: Boolean): String {
    var first = 0
    var last = count
    fun continuation(i: Int) = window[i].toInt() and 0xc0 == 0x80
    if (skipCarried) while (first < count && continuation(first)) first++
    while (last < window.size && continuation(last)) last++
    return window.decodeToString(first, last)
}
