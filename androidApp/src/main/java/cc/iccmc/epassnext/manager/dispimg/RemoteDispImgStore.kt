package cc.iccmc.epassnext.manager.dispimg

import android.content.Context
import cc.iccmc.epassnext.manager.model.DispImgInfo
import cc.iccmc.epassnext.manager.repository.safeName
import cc.iccmc.epassnext.operators.OperatorQuery
import cc.iccmc.epassnext.wireless.MaterialCapacity
import cc.iccmc.epassnext.wireless.NextWireless
import cc.iccmc.epassnext.wireless.WirelessFiles
import cc.iccmc.epassnext.wireless.needsFileWifi
import cc.iccmc.epassnext.wireless.withBleFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

class RemoteDispImgStore internal constructor(
    cacheRoot: File,
    private val transport: Transport,
    private val deviceId: String = "",
) {
    internal interface Transport {
        suspend fun <T> control(action: (WirelessFiles) -> T): T
        suspend fun <T> bulk(action: (WirelessFiles) -> T): T
    }

    data class CardMeta(
        val sizeBytes: Long,
        val digest: String? = null,
        val thumbFile: File? = null,
        val unsupportedThumb: Boolean = false,
        val warning: String? = null,
    )

    constructor(context: Context, peer: JSONObject, cacheRoot: File) : this(
        cacheRoot = cacheRoot,
        deviceId = peer.getString("device_id"),
        transport = object : Transport {
            override suspend fun <T> control(action: (WirelessFiles) -> T): T {
                val activeWifi = NextWireless.current
                if (activeWifi != null && NextWireless.identity === peer && activeWifi.available) {
                    return withContext(Dispatchers.IO) {
                        action(activeWifi.fileService(currentCoroutineContext()) {
                            check(NextWireless.identity === peer && activeWifi.available) { "设备连接已改变" }
                        })
                    }
                }
                return withBleFiles(peer, action)
            }

            override suspend fun <T> bulk(action: (WirelessFiles) -> T): T {
                check(NextWireless.identity === peer) { "蓝牙设备已改变" }
                return NextWireless.withManagementWifi(context.applicationContext) { http ->
                    withContext(Dispatchers.IO) {
                        action(http.fileService(currentCoroutineContext()) {
                            check(NextWireless.identity === peer && http.available) { "设备连接已改变" }
                        })
                    }
                }
            }
        },
    )

    private val thumbDir = File(cacheRoot, "dispimg-thumbs-v1")
    private val fullDir = File(cacheRoot, "dispimg-full-v1")
    // Do not let an in-flight thumbnail write repopulate the cache after deletion.
    private val metaLoads = Semaphore(1)
    private val index = File(cacheRoot, "dispimg-refs-v1")

    private fun reference(name: String) =
        File(index, sha256Hex("$deviceId/$name".encodeToByteArray()))

    private fun rememberPreview(name: String, digest: String) {
        // Devices without a thumbnail decoder (e.g. GIF) cannot return a
        // content address when we later delete the image after a restart.
        writeAtomically(index, reference(name).name, digest.encodeToByteArray(), 64 * 4096L)
    }

    suspend fun list(): List<DispImgInfo> {
        val names = try {
            transport.control { files -> files.list("/dispimg") }
        } catch (e: WirelessFiles.FileError) {
            if (e.errno == ERRNO_ENOENT) return emptyList()
            throw e
        }
        return names
            .filter(::isValidDispImgName)
            .sorted()
            .map { DispImgInfo(it) }
    }

    suspend fun loadCardMeta(name: String): CardMeta = metaLoads.withPermit {
        require(isValidDispImgName(name)) { "无效的扩列图文件名" }
        val remotePath = "/dispimg/$name"
        val size = transport.control { files ->
            val st = files.stat(remotePath)
            require(st.regular) { "不是普通文件" }
            st.size
        }
        val artifactPath = try {
            transport.control { files -> files.operatorArtifact(OperatorQuery.Thumbnail, remotePath) }
        } catch (e: WirelessFiles.FileError) {
            if (e.errno == ERRNO_ENOTSUP) {
                return@withPermit CardMeta(sizeBytes = size, unsupportedThumb = true)
            }
            throw e
        }
        val digest = THUMB_PATH.matchEntire(artifactPath)?.groupValues?.get(1)
            ?: error("设备返回了无效的扩列图缩略图路径")
        cachedThumb(digest)?.let { cached ->
            return@withPermit CardMeta(sizeBytes = size, digest = digest, thumbFile = cached)
        }
        val thumbBytes = transport.control { files -> files.readFile(artifactPath, MAX_THUMB_BYTES) }
        check(isValidJpegThumbnail(thumbBytes, MAX_THUMB_SIDE)) { "设备扩列图缩略图无效" }
        val saved = writeAtomically(thumbDir, "$digest.jpg", thumbBytes, THUMB_CACHE_LIMIT)
        CardMeta(sizeBytes = size, digest = digest, thumbFile = saved)
    }

    suspend fun upload(
        name: String,
        bytes: ByteArray,
        localThumbJpeg: ByteArray? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): CardMeta {
        require(isValidDispImgName(name)) { "无效的扩列图文件名" }
        val remotePath = "/dispimg/$name"
        // /dispimg and /assets share the persistent NAND volume. Check before
        // starting a hotspot. The device rechecks while staging and publishing.
        val disk = transport.control { MaterialCapacity.parse(null, it.materialCapacity()).nand }
        val budget = disk.availableBytes - NAND_RESERVE_BYTES
        if (budget < 0 || bytes.size > budget - budget % disk.blockBytes) {
            throw WirelessFiles.FileError(ERRNO_ENOSPC)
        }
        val digest = sha256Hex(bytes)
        fun publish(files: WirelessFiles) {
            val upload = try {
                files.beginUpload(remotePath, guarded = true)
            } catch (e: WirelessFiles.FileError) {
                if (e.errno == 38L || e.errno == 22L)
                    throw IllegalStateException("设备不支持安全上传，请更新 BMC 和文件服务", e)
                throw e
            }
            try {
                check(upload.original == null) { "设备已有同名图片，请刷新后重新添加" }
                files.writeAtomicFrom(upload, bytes.size.toLong(), { offset, count ->
                    bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
                }, {}, onProgress)
            } catch (e: WirelessFiles.FileError) {
                if (e.errno == 116L || e.errno == 17L)
                    throw IllegalStateException("新增图片时名称冲突，原图已保留，请刷新后重试", e)
                throw e
            } finally {
                runCatching { upload.discard() }
            }
        }
        val sent = if (!needsFileWifi(bytes.size.toLong())) {
            try {
                transport.control(::publish)
                true
            } catch (e: WirelessFiles.FileError) {
                if (e.errno != ERRNO_ENOENT) throw e
                false
            }
        } else false
        if (!sent) {
            transport.bulk { files ->
                if (!runCatching { files.isDirectory("/dispimg") }.getOrDefault(false)) {
                    runCatching { files.mkdir("/dispimg") }
                }
                publish(files)
            }
        }
        // Publication has succeeded. Never retry it for a rescan or cache failure.
        val warnings = mutableListOf<String>()
        rescan()?.let(warnings::add)
        val ext = name.substringAfterLast('.', "jpg").lowercase()
        if (bytes.size <= MAX_CACHED_FULL_FILE) {
            try {
                rememberPreview(name, digest)
                writeAtomically(fullDir, "$digest.$ext", bytes, FULL_CACHE_LIMIT)
            } catch (_: Exception) {
                warnings.add("手机原图未缓存")
            }
        }
        val thumbFile = try {
            if (localThumbJpeg != null && isValidJpegThumbnail(localThumbJpeg, MAX_THUMB_SIDE)) {
                writeAtomically(thumbDir, "$digest.jpg", localThumbJpeg, THUMB_CACHE_LIMIT)
            } else cachedThumb(digest)
        } catch (_: Exception) {
            warnings.add("手机缩略图未缓存")
            null
        }
        val warning = warnings.takeIf { it.isNotEmpty() }?.joinToString("，", "已上传，", "。无需重新上传")
        return CardMeta(bytes.size.toLong(), digest, thumbFile, warning = warning)
    }

    suspend fun rescan(): String? = try {
        transport.control { it.refreshAssets() }
        null
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        "设备重扫未确认，请刷新重试"
    }

    suspend fun delete(name: String, knownDigest: String? = null): String? = metaLoads.withPermit {
        require(isValidDispImgName(name)) { "无效的扩列图文件名" }
        val remote = "/dispimg/$name"
        val cachedDigest = runCatching { reference(name).readText() }.getOrNull()
        val actual = transport.control { files ->
            val digest = try {
                THUMB_PATH.matchEntire(files.operatorArtifact(OperatorQuery.Thumbnail, remote))?.groupValues?.get(1)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) { null }
            files.remove(remote)
            digest
        }
        val warnings = mutableListOf<String>()
        try {
            val digests = setOfNotNull(actual, knownDigest, cachedDigest).filter { it.matches(Regex("[0-9a-f]{64}")) }
            val cached = digests.flatMap { digest ->
                FORMATS.map { File(fullDir, "$digest.$it") } + File(thumbDir, "$digest.jpg")
            } + reference(name)
            if (cached.map { !it.exists() || it.delete() }.any { !it }) warnings.add("手机缓存未清理完整")
        } catch (_: Exception) {
            warnings.add("手机缓存未清理完整")
        }
        rescan()?.let(warnings::add)
        warnings.takeIf { it.isNotEmpty() }?.joinToString("，", "已删除，")
    }

    suspend fun fetchFullFile(
        name: String,
        knownDigest: String? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File {
        require(isValidDispImgName(name)) { "无效的扩列图文件名" }
        val ext = name.substringAfterLast('.', "jpg").lowercase()
        if (knownDigest != null) {
            cachedFull(knownDigest, ext)?.let { return it }
        }
        val remotePath = "/dispimg/$name"
        val (size, resolvedDigest) = transport.control { files ->
            val st = files.stat(remotePath)
            require(st.regular && st.size in 1..MAX_PREVIEW_BYTES) { "图片大小超出预览范围" }
            val digest = knownDigest ?: runCatching {
                val p = files.operatorArtifact(OperatorQuery.Thumbnail, remotePath)
                THUMB_PATH.matchEntire(p)?.groupValues?.get(1)
            }.getOrNull()
            st.size to digest
        }
        if (resolvedDigest != null) {
            cachedFull(resolvedDigest, ext)?.let { return it }
        }
        val out = ByteArrayOutputStream(size.toInt())
        val download: (WirelessFiles) -> Unit = { files ->
            var done = 0L
            onProgress(0L, size)
            files.readTo(remotePath, size) { chunk ->
                out.write(chunk)
                done += chunk.size
                onProgress(done, size)
            }
        }
        if (needsFileWifi(size)) {
            transport.bulk(download)
        } else {
            transport.control(download)
        }
        val bytes = out.toByteArray()
        check(bytes.size.toLong() == size) { "扩列图下载不完整" }
        val actualDigest = sha256Hex(bytes)
        if (resolvedDigest != null) {
            check(actualDigest == resolvedDigest) { "扩列图在下载期间已变更，请重试" }
        }
        rememberPreview(name, actualDigest)
        return writeAtomically(fullDir, "$actualDigest.$ext", bytes, FULL_CACHE_LIMIT)
    }

    private fun cachedThumb(digest: String): File? =
        File(thumbDir, "$digest.jpg").takeIf { it.isFile && it.length() > 0L }?.also {
            it.setLastModified(System.currentTimeMillis())
        }

    private fun cachedFull(digest: String, ext: String): File? =
        File(fullDir, "$digest.$ext").takeIf { it.isFile && it.length() > 0L }?.also {
            it.setLastModified(System.currentTimeMillis())
        }

    private fun writeAtomically(dir: File, fileName: String, bytes: ByteArray, limitBytes: Long): File {
        check(dir.isDirectory || dir.mkdirs() || dir.isDirectory) { "无法创建缓存目录" }
        val dest = File(dir, fileName)
        val temp = File.createTempFile("stage-", ".part", dir)
        try {
            temp.writeBytes(bytes)
            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        val cached = dir.listFiles { f -> f.isFile && !f.name.endsWith(".part") }.orEmpty().sortedBy { it.lastModified() }
        var total = cached.sumOf { it.length() }
        for (old in cached) {
            if (total <= limitBytes) break
            val len = old.length()
            if (old != dest && old.delete()) total -= len
        }
        return dest
    }

    internal companion object {
        private const val ERRNO_ENOENT = 2L
        private const val ERRNO_ENOSPC = 28L
        private const val NAND_RESERVE_BYTES = 5L * 1024 * 1024
        private const val ERRNO_ENOTSUP = 95L
        private const val MAX_THUMB_BYTES = 64 * 1024
        internal const val MAX_THUMB_SIDE = 240
        private const val MAX_CACHED_FULL_FILE = 8 * 1024 * 1024
        private const val MAX_PREVIEW_BYTES = 16L * 1024 * 1024
        private const val THUMB_CACHE_LIMIT = 8L * 1024 * 1024
        private const val FULL_CACHE_LIMIT = 24L * 1024 * 1024
        private val FORMATS = setOf("jpeg", "jpg", "png", "bmp", "gif")
        private val THUMB_PATH = Regex("/run/epass-operators/dispimg-v1-([0-9a-f]{64})\\.jpg")

        internal fun isValidDispImgName(name: String): Boolean =
            !name.startsWith('.') && safeName(name) && name.substringAfterLast('.', "").lowercase() in FORMATS

        internal fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        internal fun isValidJpegThumbnail(bytes: ByteArray, maxSide: Int): Boolean {
            if (bytes.size < 4 || (bytes[0].toInt() and 0xFF) != 0xFF || (bytes[1].toInt() and 0xFF) != 0xD8) {
                return false
            }
            var pos = 2
            while (pos < bytes.size) {
                if ((bytes[pos].toInt() and 0xFF) != 0xFF) return false
                while (pos < bytes.size && (bytes[pos].toInt() and 0xFF) == 0xFF) pos++
                if (pos >= bytes.size) return false
                val marker = bytes[pos++].toInt() and 0xFF
                if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
                if (marker == 0xD9 || marker == 0xDA) return false
                if (pos + 2 > bytes.size) return false
                val segLen = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
                if (segLen < 2 || pos + segLen > bytes.size) return false
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    if (segLen < 7) return false
                    val height = ((bytes[pos + 3].toInt() and 0xFF) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
                    val width = ((bytes[pos + 5].toInt() and 0xFF) shl 8) or (bytes[pos + 6].toInt() and 0xFF)
                    return width in 1..maxSide && height in 1..maxSide
                }
                pos += segLen
            }
            return false
        }
    }
}
