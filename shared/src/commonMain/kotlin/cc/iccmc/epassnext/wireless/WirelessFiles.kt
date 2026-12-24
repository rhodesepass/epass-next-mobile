package cc.iccmc.epassnext.wireless

import cc.iccmc.epassnext.operators.OperatorQuery
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/** Next EFS1 over an authenticated /v1/files request. */
class WirelessFiles(
    private val batch: (() -> Batch)?,
    private val uploadControl: UploadControl?,
    private val exchange: (ByteArray) -> ByteArray,
) {
    companion object {
        const val MAX_PATH_BYTES = 1948 - 32
        private const val TEMP_PREFIX = "/.epass-upload-"
        private const val TOKEN_LENGTH = 16

        // Both names travel in one rename frame. Reserve the full random suffix.
        fun fitsAtomicPath(path: String): Boolean =
            path.substringBeforeLast('/').encodeToByteArray().size + TEMP_PREFIX.length +
                TOKEN_LENGTH + path.encodeToByteArray().size <= MAX_PATH_BYTES
    }

    constructor(batch: (() -> Batch)?, exchange: (ByteArray) -> ByteArray) : this(batch, null, exchange)
    constructor(exchange: (ByteArray) -> ByteArray) : this(null, exchange)

    /** Only the exclusive create and rollback of our own temporary file may outlive cancellation. */
    class UploadControl(val create: (ByteArray) -> ByteArray, val discard: (ByteArray) -> ByteArray)

    class Batch(val frameSize: Int, val count: Int, val exchange: (ByteArray, Int) -> ByteArray)
    private data class Reply(val data: ByteArray, val next: Long)
    class FileError(val errno: Long) : IllegalStateException("设备文件服务错误 errno=$errno")

    private fun call(op: Int, path: String, offset: Long = 0, count: Int = 0, data: ByteArray = byteArrayOf(),
                     send: (ByteArray) -> ByteArray = exchange): Reply {
        val request = packet(op, path, offset, count, data, 1948)
        return decode(request, send(request), 1948)
    }

    private fun packet(op: Int, path: String, offset: Long, count: Int, data: ByteArray, limit: Int): ByteArray {
        val name = path.encodeToByteArray()
        require(path.startsWith('/') && '\u0000' !in path && name.size + data.size <= limit - 32) { "设备路径或数据长度无效" }
        val seq = Random.nextInt(1, Int.MAX_VALUE)
        val request = ByteArray(32 + name.size + data.size)
        request.setLE(0, 4, 0x31534645)
        request.setLE(4, 2, 1)
        request.setLE(6, 2, op.toLong())
        request.setLE(8, 4, seq.toLong())
        request.setLE(16, 8, offset)
        request.setLE(24, 4, count.toLong())
        request.setLE(28, 4, name.size.toLong())
        name.copyInto(request, 32)
        data.copyInto(request, 32 + name.size)
        return request
    }

    private fun decode(request: ByteArray, reply: ByteArray, limit: Int): Reply {
        val op = request.le(6, 2).toInt()
        val offset = request.le(16, 8)
        val count = request.le(24, 4).toInt()
        check(reply.size in 32..limit && reply.le(0, 4) == 0x31534645L && reply.le(4, 2) == 1L &&
            reply.le(6, 2) == op.toLong() && reply.le(8, 4) == request.le(8, 4) && reply.le(28, 4) == 0L) { "EFS1 回复与请求不匹配" }
        val error = reply.le(12, 4)
        if (error != 0L) throw FileError(error)
        val amount = reply.le(24, 4)
        val next = reply.le(16, 8)
        val payload = reply.copyOfRange(32, reply.size)
        when (op) {
            14, 15, 17, 19, 20 -> check(next == 0L && amount == payload.size.toLong()) { "管理回复长度或偏移不符" }
            1, 2, 4, 9, 12, 13 -> check(amount == payload.size.toLong()) { "EFS1 回复长度不符" }
            3 -> check(payload.isEmpty() && amount == count.toLong() && next == offset + count) { "设备未确认完整写入" }
            else -> check(payload.isEmpty() && amount == 0L) { "EFS1 回复含有意外数据" }
        }
        if (op == 2) check(amount <= count && next == offset + amount) { "文件读取位置不符" }
        return Reply(payload, next)
    }

    fun deviceInfo(): String = call(9, "/").data.decodeToString(throwOnInvalidSequence = true)

    fun settings(change: ByteArray = byteArrayOf()): ByteArray {
        require(change.isEmpty() || change.size == 2)
        return call(19, "/", count = change.size, data = change).data
    }

    fun packageCommand(json: String): String {
        val body = json.encodeToByteArray()
        return call(17, "/", count = body.size, data = body).data.decodeToString(throwOnInvalidSequence = true)
    }

    fun operatorCommand(json: String): String {
        val body = json.encodeToByteArray()
        return call(15, "/", count = body.size, data = body).data.decodeToString(throwOnInvalidSequence = true)
    }

    fun materialCapacity(): String = call(14, "/").data.decodeToString(throwOnInvalidSequence = true)

    fun operatorArtifact(query: OperatorQuery, path: String): String =
        call(query.fileOperation, path).data.decodeToString(throwOnInvalidSequence = true)

    fun refreshAssets() { call(10, "/") }

    /** Caller publishes or discards the enclosing staging directory after every file verifies. */
    fun writeStagedFile(
        path: String, length: Long, frameSize: Int, batchCount: Int,
        exchangeBatch: (ByteArray, Int) -> ByteArray, source: (Long, Int) -> ByteArray,
        progress: (Long, Long) -> Unit, verifyReadback: Boolean = true,
    ) {
        require(length >= 0 && frameSize in 1948..7168 && batchCount in 1..16)
        val pathLength = path.encodeToByteArray().size
        val block = frameSize - 32 - pathLength
        require(block > 0 && pathLength <= 1916)
        call(11, path)
        writeContents(path, length, frameSize, batchCount, exchangeBatch, source, progress, verifyReadback)
    }

    private fun writeContents(
        path: String, length: Long, frameSize: Int, batchCount: Int,
        exchangeBatch: (ByteArray, Int) -> ByteArray, source: (Long, Int) -> ByteArray,
        progress: (Long, Long) -> Unit, verifyReadback: Boolean,
    ) {
        val pathLength = path.encodeToByteArray().size
        val block = frameSize - 32 - pathLength
        for (op in if (verifyReadback) listOf(3, 2) else listOf(3)) {
            val window = if (op == 2) minOf(batchCount, 4094 / (34 + pathLength)) else batchCount
            var pos = 0L
            while (pos < length) {
                val requests = mutableListOf<ByteArray>()
                while (requests.size < window && pos < length) {
                    val count = minOf(block.toLong(), length - pos).toInt()
                    val payload = if (op == 3) source(pos, count).also { check(it.size == count) } else byteArrayOf()
                    requests += packet(op, path, pos, count, payload, frameSize)
                    pos += count
                }
                val replies = transferWindow(requests, batchCount, frameSize, op == 2, exchangeBatch)
                if (op == 3) progress(pos, length)
                else requests.zip(replies).forEach { (frame, reply) ->
                    val expected = frame.le(24, 4).toInt()
                    check(reply.data.size == expected && reply.data.contentEquals(source(frame.le(16, 8), expected))) {
                        "暂存文件回读校验失败"
                    }
                }
            }
        }
    }

    private fun transferWindow(requests: List<ByteArray>, batchCount: Int, frameSize: Int, read: Boolean,
                               exchangeBatch: (ByteArray, Int) -> ByteArray): List<Reply> {
        return if (batchCount == 1 && frameSize == 1948) {
            listOf(decode(requests.single(), exchange(requests.single()), frameSize))
        } else {
            val body = ByteArray(2 + requests.size * 2 + requests.sumOf { it.size })
            body.setLE(0, 2, requests.size.toLong())
            var cursor = 2 + requests.size * 2
            requests.forEachIndexed { index, frame ->
                body.setLE(2 + index * 2, 2, frame.size.toLong())
                frame.copyInto(body, cursor)
                cursor += frame.size
            }
            val limit = if (read) requests.size * (frameSize + 2) else requests.size * 34
            val response = exchangeBatch(body, limit)
            cursor = 0
            requests.map { frame ->
                check(cursor + 2 <= response.size) { "批量回执缺失" }
                val n = response.le(cursor, 2).toInt()
                cursor += 2
                check(n in 32..frameSize && n <= response.size - cursor) { "批量回执截断" }
                decode(frame, response.copyOfRange(cursor, cursor + n), frameSize).also { cursor += n }
            }.also { check(cursor == response.size) { "批量回执含多余数据" } }
        }
    }

    fun readPackageFile(path: String, size: Long, frameSize: Int, batchCount: Int,
                        exchangeBatch: (ByteArray, Int) -> ByteArray, consume: (ByteArray) -> Unit) {
        require(size >= 0 && frameSize in 1948..7168 && batchCount in 1..16)
        val window = minOf(batchCount, 4094 / (34 + path.encodeToByteArray().size))
        require(window > 0)
        var pos = 0L
        while (pos < size) {
            val frames = mutableListOf<ByteArray>()
            while (frames.size < window && pos < size) {
                val count = minOf((frameSize - 32).toLong(), size - pos).toInt()
                frames += packet(2, path, pos, count, byteArrayOf(), frameSize)
                pos += count
            }
            val replies = transferWindow(frames, batchCount, frameSize, true, exchangeBatch)
            frames.zip(replies).forEach { (request, reply) ->
                check(reply.data.size.toLong() == request.le(24, 4)) { "素材在下载过程中发生变化" }
                consume(reply.data)
            }
        }
    }

    fun mkdir(path: String) { call(5, path) }
    fun remove(path: String) { call(6, path) }
    fun rename(path: String, newPath: String) {
        require(newPath.startsWith('/') && '\u0000' !in newPath) { "请选择完整目标路径" }
        val newName = newPath.encodeToByteArray()
        call(7, path, count = newName.size, data = newName)
    }

    data class Stat(val size: Long, val mode: Int, val modifiedSeconds: Long = 0) {
        val directory get() = mode and 0xf000 == 0x4000
        val regular get() = mode and 0xf000 == 0x8000
    }

    fun stat(path: String): Stat = decodeStat(call(1, path).data)

    private fun decodeStat(stat: ByteArray): Stat {
        check(stat.size == 20) { "文件状态长度错误" }
        return Stat(stat.le(0, 8), stat.le(16, 4).toInt(), stat.le(8, 8))
    }

    fun isDirectory(path: String) = stat(path).directory

    class DirectoryChanged : IllegalStateException("目录已变化，请刷新后重试")

    data class DirectoryPage(val names: List<String>, val next: Long?) {
        fun accept(seen: MutableSet<String>): List<String> {
            if (names.any { it in seen } || names.toSet().size != names.size) throw DirectoryChanged()
            seen.addAll(names)
            return names
        }
    }

    fun listPage(path: String, cursor: Long): DirectoryPage {
        require(cursor >= 0)
        val reply = try { call(4, path, cursor, 1916) } catch (e: FileError) {
            if (e.errno == 116L) throw DirectoryChanged()
            throw e
        }
        if (reply.data.isEmpty()) return DirectoryPage(emptyList(), null)
        val names = mutableListOf<String>()
        var pos = 0
        while (pos < reply.data.size) {
            check(pos + 2 <= reply.data.size) { "目录项长度缺失" }
            val length = reply.data.le(pos, 2).toInt()
            pos += 2
            check(length > 0 && pos + length <= reply.data.size) { "目录项名称长度无效" }
            val name = reply.data.decodeToString(pos, pos + length, throwOnInvalidSequence = true)
            check(name != "." && name != ".." && '/' !in name && '\u0000' !in name) { "设备返回了无效目录项" }
            names.add(name)
            pos += length
        }
        // FS_LIST v1 also accepts legacy ordinal cursors. Versioned replies
        // carry the generation in the high word and advance only the low word.
        val generation = reply.next ushr 32
        if (reply.next <= cursor || (cursor != 0L && generation != cursor ushr 32) ||
            (generation != 0L && (reply.next ushr 62 != 1L || reply.next and 0xffffffffL == 0L))) {
            throw DirectoryChanged()
        }
        return DirectoryPage(names, reply.next)
    }

    // Older servers use a row number and reopen the directory on every read.
    // Overlap by one row so removing an earlier entry cannot skip the next one.
    fun listPageAfter(path: String, cursor: Long, lastName: String?, onOverlap: () -> Unit = {}): DirectoryPage {
        if (cursor == 0L || cursor ushr 32 != 0L) return listPage(path, cursor)
        val page = listPage(path, cursor - 1)
        if (lastName == null || page.names.firstOrNull() != lastName) throw DirectoryChanged()
        if (page.next != cursor - 1 + page.names.size) throw DirectoryChanged()
        // A service may cap replies at one name. Only an empty reply means EOF.
        if (page.names.size == 1) {
            onOverlap()
            return listPage(path, cursor)
        }
        return DirectoryPage(page.names.drop(1), page.next)
    }

    fun list(path: String): List<String> {
        val names = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var cursor = 0L
        while (true) {
            val page = listPageAfter(path, cursor, names.lastOrNull())
            names.addAll(page.accept(seen))
            check(names.size <= 65536) { "目录项数量过多" }
            cursor = page.next ?: return names
        }
    }

    fun readRange(path: String, offset: Long, count: Int): ByteArray {
        require(offset >= 0 && count in 1..1916)
        return call(2, path, offset, count).data
    }

    fun readFile(path: String, maxBytes: Int): ByteArray {
        val stat = call(1, path).data
        check(stat.size == 20) { "文件状态长度错误" }
        val size = stat.le(0, 8)
        require(size in 0..maxBytes.toLong() && stat.le(16, 4).toInt() and 0xf000 == 0x8000) { "请选择大小在限制内的普通文件" }
        val result = ByteArray(size.toInt())
        var pos = 0
        readTo(path, size) { chunk ->
            chunk.copyInto(result, pos)
            pos += chunk.size
        }
        return result
    }

    fun readTo(path: String, size: Long, consume: (ByteArray) -> Unit) {
        require(size >= 0)
        readContents(path, size, consume)
        val end = stat(path)
        check(end.regular && end.size == size) { "设备文件大小已变化，请重新下载" }
    }

    private fun readContents(path: String, size: Long, consume: (ByteArray) -> Unit) {
        val window = if (size > 1916) batch?.invoke() else null
        if (window != null) {
            readPackageFile(path, size, window.frameSize, window.count, window.exchange, consume)
            return
        }
        var position = 0L
        while (position < size) {
            val data = readRange(path, position, minOf(1916L, size - position).toInt())
            check(data.isNotEmpty()) { "设备上的文件在读取过程中变短" }
            consume(data)
            position += data.size
        }
    }

    fun writeAtomic(path: String, data: ByteArray, progress: (Long, Long) -> Unit = { _, _ -> }) {
        writeAtomicFrom(path, data.size.toLong(), { offset, length ->
            data.copyOfRange(offset.toInt(), offset.toInt() + length)
        }, progress)
    }

    fun writeAtomicFrom(path: String, size: Long, source: (Long, Int) -> ByteArray, progress: (Long, Long) -> Unit) =
        writeAtomicFrom(path, size, source, {}, progress)

    fun writeAtomicFrom(path: String, size: Long, source: (Long, Int) -> ByteArray,
                        beforeRename: (temporary: String) -> Unit, progress: (Long, Long) -> Unit) {
        require(size >= 0)
        writeAtomicFrom(beginUpload(path), size, source, beforeRename, progress)
    }

    /** The server pins the parent directory and mount for this exclusive upload.
     *  Its owner may switch transports to the same peer, but must never recreate it. */
    class Upload internal constructor(
        val path: String, val temporary: String, internal val guarded: Boolean, val original: Stat?,
        private val rollback: () -> Unit,
    ) {
        internal var pending = true
        fun discard() {
            if (!pending) return
            pending = false
            rollback()
        }
    }

    fun beginUpload(path: String, guarded: Boolean = false): Upload = beginUpload(path, guarded) {}

    /** Also runs before an automatic rollback inside writeAtomicFrom. */
    fun beginUpload(path: String, guarded: Boolean, beforeDiscard: () -> Unit): Upload {
        require(path.substringAfterLast('/').let { it.isNotEmpty() && it != "." && it != ".." }) { "请选择目标文件" }
        require(fitsAtomicPath(path)) { "设备文件路径太长" }
        val temporary = path.substringBeforeLast('/') + TEMP_PREFIX + Random.nextLong().toULong().toString(16)
        // A failed exclusive create does not give us ownership of this path.
        val destination = if (guarded) path.encodeToByteArray() else byteArrayOf()
        val reply = call(if (guarded) 20 else 11, temporary, count = destination.size,
            data = destination, send = uploadControl?.create ?: exchange)
        val original = reply.data.takeIf { it.isNotEmpty() }?.let { decodeStat(it) }
        return Upload(path, temporary, guarded, original) {
            try {
                beforeDiscard()
            } finally {
                call(if (guarded) 22 else 6, temporary, send = uploadControl?.discard ?: exchange)
            }
        }
    }

    fun writeAtomicFrom(upload: Upload, size: Long, source: (Long, Int) -> ByteArray,
                        beforeRename: (temporary: String) -> Unit, progress: (Long, Long) -> Unit) {
        check(upload.pending) { "上传已结束" }
        val temporary = upload.temporary
        try {
            require(size >= 0)
            val block = MAX_PATH_BYTES - temporary.encodeToByteArray().size
            val window = if (size > block) batch?.invoke() else null
            writeContents(temporary, size, window?.frameSize ?: 1948, window?.count ?: 1,
                window?.exchange ?: { _, _ -> error("没有批量传输通道") },
                source, progress, verifyReadback = true)
            beforeRename(temporary)
            // A cancelled request can still commit on the device. From here on
            // the temporary name is unsafe to remove without a definite rejection.
            upload.pending = false
            try {
                if (upload.guarded) call(21, temporary) else rename(temporary, upload.path)
            } catch (e: FileError) {
                upload.pending = e.errno != 2L
                throw e // Matched EFS rejection, not a lost reply.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                resolveRename(upload, size, source, e)
            }
        } finally {
            runCatching { upload.discard() }
        }
    }

    class UploadUnconfirmed(cause: Throwable) :
        IllegalStateException("上传结果待确认，请核对目标文件后再重试", cause)

    private fun resolveRename(upload: Upload, size: Long, source: (Long, Int) -> ByteArray, failure: Exception) {
        try {
            val staged = try { stat(upload.temporary) } catch (e: FileError) {
                if (e.errno != 2L) throw e
                null
            }
            // Check the full contents even when the name and length still match.
            val path = if (staged == null) upload.path else upload.temporary
            val entry = staged ?: stat(path)
            check(entry.regular && entry.size == size)
            var offset = 0L
            readTo(path, size) { bytes ->
                check(bytes.contentEquals(source(offset, bytes.size)))
                offset += bytes.size
            }
            if (staged != null) {
                // epnfiles keeps the logical staging name out of the directory.
                // REMOVE on a visible name could unlink an unrelated regular file.
                val parent = path.substringBeforeLast('/').ifEmpty { "/" }
                val name = path.substringAfterLast('/')
                check(list(parent).none { it.equals(name, ignoreCase = true) })
            }
            check(offset == size && stat(path) == entry)
            if (staged == null) return
            upload.pending = true
            upload.discard()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw UploadUnconfirmed(failure).also { it.addSuppressed(e) }
        }
        throw failure
    }
}

internal fun ByteArray.le(pos: Int, bytes: Int): Long {
    var value = 0L
    for (i in 0 until bytes) value = value or ((this[pos + i].toLong() and 255) shl (i * 8))
    return value
}

internal fun ByteArray.setLE(pos: Int, bytes: Int, value: Long) {
    for (i in 0 until bytes) this[pos + i] = (value ushr (i * 8)).toByte()
}
