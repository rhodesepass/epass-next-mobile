package cc.iccmc.epassnext.wireless

import cc.iccmc.epassnext.manager.repository.DeviceNameIndex
import cc.iccmc.epassnext.manager.repository.deviceNameError
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal const val MAX_DEVICE_FILE_BYTES = 0xffff_ffffL

internal fun devicePathError(value: String): String? {
    if (value == "/") return null
    if (!value.startsWith('/')) return "请输入有效的绝对路径"
    if (value.encodeToByteArray().size > WirelessFiles.MAX_PATH_BYTES) return "设备路径过长"
    for (name in value.drop(1).split('/')) {
        if (name.isEmpty()) return "路径不能包含空名称"
        deviceNameError(name)?.let { return it }
    }
    return null
}

internal fun validDevicePath(value: String) = devicePathError(value) == null

internal fun deviceChildPath(parent: String, name: String) = parent.trimEnd('/') + "/" + name

internal fun folderNameError(parent: String, name: String): String? =
    if (name.isBlank()) "请输入文件夹名称"
    else deviceNameError(name) ?: devicePathError(deviceChildPath(parent, name))

internal fun uploadPathError(path: String): String? {
    if (path.endsWith('/')) return "请输入完整的目标文件名"
    devicePathError(path)?.let { return it }
    if (path.substringAfterLast('/').matches(Regex("[.]epass-upload-[0-9a-f]{1,16}")))
        return "该名称用于上传暂存，请换一个名称"
    if (!WirelessFiles.fitsAtomicPath(path))
        return "上传路径过长，目标路径和临时路径合计不能超过 ${WirelessFiles.MAX_PATH_BYTES} 字节"
    return null
}

// Use the real listing, not the UI's partially loaded pages. On VFAT, stat also
// resolves generated short names that never appear in readdir.
private fun WirelessFiles.hasEntry(parent: String, name: String, writing: Boolean, onPage: () -> Unit): Boolean {
    val candidate = if (writing) DeviceNameIndex().apply { add(name) } else null
    val seen = mutableSetOf<String>()
    var cursor = 0L
    var lastName: String? = null
    var conflict: String? = null
    do {
        val page = listPageAfter(parent, cursor, lastName, onPage)
        onPage()
        for (other in page.accept(seen)) {
            if (other == name) return true
            if (conflict == null && candidate?.conflict(other) != null) conflict = other
        }
        cursor = page.next ?: break
        lastName = page.names.last()
    } while (true)
    check(conflict == null) { "「$name」与已有的「$conflict」大小写或短文件名冲突，请使用原名或换一个名称" }
    return false
}

/** Returns the status of an exact, replaceable regular file, or null for a new name. */
internal fun WirelessFiles.checkDeviceTarget(
    path: String, folder: Boolean = false, onPage: () -> Unit = {},
): WirelessFiles.Stat? {
    val invalid = if (folder) devicePathError(path) else uploadPathError(path)
    require(invalid == null && path != "/") { invalid ?: "请选择目标名称" }
    var parent = "/"
    for (part in path.drop(1).split('/').dropLast(1)) {
        check(hasEntry(parent, part, writing = false, onPage)) { "找不到目录「$part」，请按列表中的完整名称填写" }
        parent = deviceChildPath(parent, part)
        check(stat(parent).directory) { "「$parent」不是目录" }
    }
    val name = path.substringAfterLast('/')
    val exact = hasEntry(parent, name, writing = true, onPage)
    val entry = try {
        stat(path)
    } catch (e: WirelessFiles.FileError) {
        if (e.errno != 2L) throw e
        check(!exact) { "目录内容已变化，请刷新后重试" }
        return null
    }
    check(exact) { "「$name」指向已有条目的别名，请使用列表中的完整名称" }
    check(!folder) { "已存在同名文件或文件夹，请换个名称" }
    check(entry.regular) { "目标是目录、链接或特殊文件，无法覆盖" }
    return entry
}

internal fun WirelessFiles.createDeviceFolder(path: String) {
    checkDeviceTarget(path, folder = true)
    mkdir(path)
}

private val UPLOAD_REFRESH_INTERVAL = 45.seconds

internal class UploadRenewal(
    private val owner: CoroutineScope,
    private val intervalMillis: Long = UPLOAD_REFRESH_INTERVAL.inWholeMilliseconds,
    private val refresh: suspend (String) -> Unit,
) {
    private var task: Job? = null

    fun start(temporary: String) {
        check(task == null)
        task = owner.launch(Dispatchers.IO) {
            while (true) {
                delay(intervalMillis)
                refresh(temporary)
            }
        }
    }

    fun stop() {
        val active = task ?: return
        // EFS callbacks are synchronous on IO. An ATT request already in flight
        // consumes its reply even after cancellation, including during rollback.
        runBlocking { active.cancelAndJoin() }
        task = null
    }

    fun beforeCommit() {
        stop()
        // The owner may have been cancelled while we drained the last request.
        owner.ensureActive()
    }
}

internal class DeviceUpload(
    val handle: WirelessFiles.Upload, val original: WirelessFiles.Stat?, val renewal: UploadRenewal? = null,
)

internal class CheckedUpload(val upload: DeviceUpload, val digest: ByteArray?)

private const val TARGET_CHANGED = "上传目标已变化，请刷新后重新确认"

internal fun WirelessFiles.beginDeviceUpload(
    path: String, renewal: UploadRenewal? = null, reservedUpload: (WirelessFiles.Upload) -> Unit = {},
): DeviceUpload {
    uploadPathError(path)?.let { throw IllegalArgumentException(it) }
    // Bind the inode (or absence) and mount in the first device request.
    // A slower directory scan or transport change must not retarget this upload.
    val reserved = try {
        beginUpload(path, guarded = true) { renewal?.stop() }
    } catch (e: WirelessFiles.FileError) {
        if (e.errno != 38L && e.errno != 22L) throw e
        throw IllegalStateException("设备不支持安全上传，请更新 BMC 和文件服务", e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw IllegalStateException("无法绑定上传目标，请检查连接和 BMC、文件服务版本。${e.message.orEmpty()}", e)
    }
    try {
        reservedUpload(reserved)
        renewal?.start(reserved.temporary)
        val original = checkDeviceTarget(path, onPage = keepUploadAlive(reserved.temporary, TimeSource.Monotonic))
        check(original == reserved.original) { TARGET_CHANGED }
        return DeviceUpload(reserved, original, renewal)
    } catch (failure: Exception) {
        runCatching { reserved.discard() }
        throw failure
    }
}

internal fun WirelessFiles.refreshUpload(temporary: String) {
    val message = "上传临时文件已失效，请重新上传"
    try {
        check(stat(temporary).regular) { message }
    } catch (e: WirelessFiles.FileError) {
        if (e.errno != 2L) throw e
        throw IllegalStateException(message, e)
    }
}

private fun WirelessFiles.keepUploadAlive(temporary: String, clock: TimeSource): () -> Unit {
    var touched = clock.markNow()
    return {
        if (touched.elapsedNow() >= UPLOAD_REFRESH_INTERVAL) {
            refreshUpload(temporary)
            touched = clock.markNow()
        }
    }
}

// EFS mtime has second resolution. Even an equal-length replacement can have
// identical stat fields, so compare the entire contents without buffering them.
private fun WirelessFiles.targetDigest(upload: DeviceUpload, touch: () -> Unit): ByteArray? {
    val original = upload.original ?: return null
    val digest = MessageDigest.getInstance("SHA-256")
    readTo(upload.handle.path, original.size) {
        digest.update(it)
        touch()
    }
    check(stat(upload.handle.path) == original) { TARGET_CHANGED }
    return digest.digest()
}

internal fun WirelessFiles.confirmDeviceUpload(upload: DeviceUpload): CheckedUpload {
    val touch = keepUploadAlive(upload.handle.temporary, TimeSource.Monotonic)
    // Hotspot approval can separate the first stat from the start of this read.
    if (upload.original != null) check(stat(upload.handle.path) == upload.original) { TARGET_CHANGED }
    return CheckedUpload(upload, targetDigest(upload, touch))
}

internal fun WirelessFiles.recheckUploadTarget(target: CheckedUpload, clock: TimeSource = TimeSource.Monotonic) {
    val upload = target.upload
    val touch = keepUploadAlive(upload.handle.temporary, clock)
    check(checkDeviceTarget(upload.handle.path, onPage = touch) == upload.original) { TARGET_CHANGED }
    check(target.digest.contentEquals(targetDigest(upload, touch))) { TARGET_CHANGED }
}

internal fun WirelessFiles.uploadDeviceFile(
    target: CheckedUpload, size: Long, verifier: WirelessFiles = this,
    source: (Long, Int) -> ByteArray, progress: (Long, Long) -> Unit,
) {
    val handle = target.upload.handle
    try {
        require(size in 0..MAX_DEVICE_FILE_BYTES) { "单个文件不能超过 4 GiB 减 1 字节" }
        // A retry after a lost connection must not replace an already matching file.
        if (target.upload.original?.size == size) {
            val touch = keepUploadAlive(handle.temporary, TimeSource.Monotonic)
            val local = MessageDigest.getInstance("SHA-256")
            var offset = 0L
            while (offset < size) {
                val count = minOf(65536L, size - offset).toInt()
                local.update(source(offset, count).also { check(it.size == count) })
                offset += count
                touch()
            }
            if (local.digest().contentEquals(target.digest)) {
                verifier.recheckUploadTarget(target)
                return
            }
        }
        writeAtomicFrom(handle, size, source, beforeRename = {
            verifier.recheckUploadTarget(target)
            target.upload.renewal?.beforeCommit()
        }, progress = progress)
    } catch (e: WirelessFiles.FileError) {
        if (e.errno == 116L || e.errno == 17L) throw IllegalStateException(TARGET_CHANGED, e)
        if (e.errno == 117L) throw IllegalStateException(
            "目标再次发生冲突，原文件已保留在挂载点 .epass-upload/save-${handle.temporary.substringAfterLast('-')}", e)
        throw e
    } finally {
        runCatching { handle.discard() }
    }
}
