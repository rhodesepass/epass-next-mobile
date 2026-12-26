package cc.iccmc.epassnext.manager.dispimg

import cc.iccmc.epassnext.wireless.WirelessFiles
import cc.iccmc.epassnext.manager.ui.fileErrorSummary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RemoteDispImgStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeBoard {
        val files = linkedMapOf<String, ByteArray>()
        val dirs = mutableSetOf("/", "/dispimg", "/run", "/run/epass-operators")
        var reloadCount = 0
        var thumbReads = 0
        var controlCalls = 0
        var bulkCalls = 0
        var available = 32L * 1024 * 1024
        var failRescan = false
        var failWrite = false
        var competing: ByteArray? = null
        private val uploads = mutableMapOf<String, String>()
        var creates = 0

        fun makeJpeg(width: Int, height: Int, fillByte: Byte = 0x42): ByteArray {
            val sof0 = byteArrayOf(
                0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08,
                (height ushr 8).toByte(), (height and 0xFF).toByte(),
                (width ushr 8).toByte(), (width and 0xFF).toByte(),
                0x01, 0x01, 0x11, 0x00,
            )
            return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + sof0 +
                ByteArray(32) { fillByte } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        }

        fun service(): WirelessFiles = WirelessFiles { req ->
            val buf = ByteBuffer.wrap(req).order(ByteOrder.LITTLE_ENDIAN)
            val op = buf.getShort(6).toInt()
            val seq = buf.getInt(8)
            val offset = buf.getLong(16)
            val count = buf.getInt(24)
            val pathLen = buf.getInt(28)
            val path = req.decodeToString(32, 32 + pathLen)
            val extra = req.copyOfRange(32 + pathLen, req.size)

            fun reply(errno: Int = 0, next: Long = offset, amount: Int = 0, payload: ByteArray = byteArrayOf()): ByteArray {
                val out = ByteArray(32 + payload.size)
                ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(0x31534645)
                    putShort(1)
                    putShort(op.toShort())
                    putInt(seq)
                    putInt(errno)
                    putLong(next)
                    putInt(amount)
                    putInt(0)
                }
                payload.copyInto(out, 32)
                return out
            }

            when (op) {
                1 -> {
                    when {
                        path in dirs -> {
                            val st = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                                .putLong(0L).putLong(100L).putInt(0x41ED).array()
                            reply(amount = 20, payload = st)
                        }
                        path in files -> {
                            val size = files.getValue(path).size.toLong()
                            val st = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                                .putLong(size).putLong(100L).putInt(0x81A4).array()
                            reply(amount = 20, payload = st)
                        }
                        else -> reply(errno = 2)
                    }
                }
                2 -> {
                    val body = files[path] ?: return@WirelessFiles reply(errno = 2)
                    if (path.startsWith("/run/epass-operators/dispimg-v1-")) thumbReads++
                    val start = offset.toInt().coerceAtMost(body.size)
                    val end = minOf(body.size, start + count)
                    val slice = body.copyOfRange(start, end)
                    reply(next = offset + slice.size, amount = slice.size, payload = slice)
                }
                3 -> {
                    if (failWrite) return@WirelessFiles reply(errno = 28)
                    val existing = files[path] ?: ByteArray(0)
                    val end = offset.toInt() + extra.size
                    val updated = if (end > existing.size) existing.copyOf(end) else existing
                    extra.copyInto(updated, offset.toInt())
                    files[path] = updated
                    reply(next = offset + extra.size, amount = extra.size)
                }
                4 -> {
                    if (path !in dirs) return@WirelessFiles reply(errno = 2)
                    val prefix = if (path == "/") "/" else "$path/"
                    val children = files.keys
                        .filter { it.startsWith(prefix) && '/' !in it.removePrefix(prefix) }
                        .map { it.removePrefix(prefix) }
                    if (offset >= children.size) {
                        reply(next = offset, amount = 0)
                    } else {
                        val slice = children.drop(offset.toInt())
                        val payload = slice.flatMap { name ->
                            val b = name.encodeToByteArray()
                            listOf((b.size and 0xFF).toByte(), (b.size ushr 8).toByte()) + b.toList()
                        }.toByteArray()
                        reply(next = children.size.toLong(), amount = payload.size, payload = payload)
                    }
                }
                5 -> {
                    dirs += path
                    reply()
                }
                6 -> {
                    if (files.remove(path) == null) reply(errno = 2) else reply()
                }
                7 -> {
                    val dest = extra.decodeToString()
                    val body = files.remove(path) ?: return@WirelessFiles reply(errno = 2)
                    files[dest] = body
                    reply()
                }
                10 -> {
                    reloadCount++
                    reply(errno = if (failRescan) 5 else 0)
                }
                20 -> {
                    creates++
                    if (path in files) return@WirelessFiles reply(errno = 17)
                    val dest = extra.decodeToString()
                    files[path] = byteArrayOf()
                    uploads[path] = dest
                    val old = files[dest]
                    if (old == null) reply() else {
                        val stat = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                            .putLong(old.size.toLong()).putLong(100L).putInt(0x81A4).array()
                        reply(amount = 20, payload = stat)
                    }
                }
                21 -> {
                    val dest = uploads.getValue(path)
                    competing?.let { files[dest] = it }
                    if (dest in files) reply(errno = 116) else {
                        files[dest] = checkNotNull(files.remove(path))
                        uploads.remove(path)
                        reply()
                    }
                }
                22 -> {
                    checkNotNull(uploads.remove(path))
                    files.remove(path)
                    reply()
                }
                11 -> {
                    creates++
                    if (path in files) reply(errno = 17)
                    else {
                        val parent = path.substringBeforeLast('/').ifEmpty { "/" }
                        if (parent !in dirs) reply(errno = 2)
                        else {
                            files[path] = ByteArray(0)
                            reply()
                        }
                    }
                }
                13 -> {
                    val src = files[path] ?: return@WirelessFiles reply(errno = 2)
                    if (path.endsWith(".gif", ignoreCase = true)) {
                        reply(errno = 95)
                    } else {
                        val hash = RemoteDispImgStore.sha256Hex(src)
                        val thumbPath = "/run/epass-operators/dispimg-v1-$hash.jpg"
                        files.putIfAbsent(thumbPath, makeJpeg(135, 240, src.first()))
                        val bytes = thumbPath.encodeToByteArray()
                        reply(amount = bytes.size, payload = bytes)
                    }
                }
                14 -> {
                    val data = """{"nand":{"availableBytes":$available,"blockBytes":4096},"sd":null}""".encodeToByteArray()
                    reply(amount = data.size, payload = data)
                }
                else -> error("unexpected op $op")
            }
        }

        fun transport(): RemoteDispImgStore.Transport = object : RemoteDispImgStore.Transport {
            override suspend fun <T> control(action: (WirelessFiles) -> T): T {
                controlCalls++
                return action(service())
            }

            override suspend fun <T> bulk(action: (WirelessFiles) -> T): T {
                bulkCalls++
                return action(service())
            }
        }
    }

    @Test fun postCommitFailuresNeverReplayUploadAndRefreshRetriesRescan() = runBlocking {
        for (size in listOf(65536, 65537)) {
            for (failedDir in listOf("dispimg-full-v1", "dispimg-thumbs-v1")) {
                val root = temp.newFolder()
                root.resolve(failedDir).writeText("blocked")
                val board = FakeBoard()
                val store = RemoteDispImgStore(root, board.transport())
                board.failRescan = true
                val bytes = ByteArray(size) { 3 }
                val meta = store.upload("new.jpg", bytes, board.makeJpeg(135, 240))
                assertTrue(meta.warning!!.contains("已上传"))
                assertTrue(meta.warning.contains("重扫"))
                assertTrue(meta.warning.contains("未缓存"))
                assertEquals(meta.warning, fileErrorSummary("上传后处理", meta.warning))
                assertArrayEquals(bytes, board.files["/dispimg/new.jpg"])
                assertEquals(1, board.creates)
                assertTrue(store.delete("new.jpg")!!.contains("已删除"))
                assertFalse("/dispimg/new.jpg" in board.files)
                board.failRescan = false
                assertNull(store.rescan())
                assertEquals(3, board.reloadCount)
            }
        }
    }

    @Test fun checkNandBeforeCreateOrHotspotAndKeepBleBoundary() = runBlocking {
        for (size in 65535..65537) {
            val board = FakeBoard()
            val cacheDir = temp.newFolder()
            val store = RemoteDispImgStore(cacheDir, board.transport())
            val payload = ByteArray(size)
            val needed = ((size + 4095) / 4096) * 4096
            val reserve = 5L * 1024 * 1024
            for (available in listOf(0L, needed.toLong(), reserve + needed - 4096)) {
                board.available = available
                val e = runCatching { store.upload("new.jpg", payload) }.exceptionOrNull()
                assertEquals(28L, (e as WirelessFiles.FileError).errno)
                assertTrue(fileErrorSummary("上传扩列图", e.message!!).contains("5 MiB"))
            }
            assertEquals(0, board.creates)
            assertEquals(0, board.bulkCalls)
            assertEquals(0, board.reloadCount)
            assertTrue(cacheDir.list()!!.isEmpty())
            board.available = reserve + needed
            store.upload("new.jpg", payload)
            assertEquals(if (size > 65536) 1 else 0, board.bulkCalls)
            assertEquals(1, board.creates)
            assertArrayEquals(payload, board.files["/dispimg/new.jpg"])
        }
    }

    @Test fun deviceCanRejectAfterPreflightWithoutOverwritingOrRetrying() = runBlocking {
        for (size in listOf(65536, 65537)) {
            val board = FakeBoard()
            val old = byteArrayOf(1, 2, 3)
            board.files["/dispimg/old.jpg"] = old
            val cacheDir = temp.newFolder()
            val store = RemoteDispImgStore(cacheDir, board.transport())
            board.failWrite = true
            val e = runCatching { store.upload("new.jpg", ByteArray(size)) }.exceptionOrNull()
            assertEquals(28L, (e as WirelessFiles.FileError).errno)
            assertEquals(1, board.creates)
            assertEquals(if (size > 65536) 1 else 0, board.bulkCalls)
            assertEquals(setOf("/dispimg/old.jpg"), board.files.keys)
            assertArrayEquals(old, board.files["/dispimg/old.jpg"])
            assertEquals(0, board.reloadCount)
            assertTrue(cacheDir.list()!!.isEmpty())
        }
    }

    @Test fun duplicateNameBeforeOrDuringUploadCannotOverwriteAnExistingImage() = runBlocking {
        for (size in listOf(65536, 65537)) for (late in listOf(false, true)) {
            val board = FakeBoard()
            val original = byteArrayOf(42)
            if (late) board.competing = original else board.files["/dispimg/same.jpg"] = original
            val store = RemoteDispImgStore(temp.newFolder(), board.transport())
            val error = runCatching { store.upload("same.jpg", ByteArray(size)) }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertEquals(setOf("/dispimg/same.jpg"), board.files.keys)
            assertArrayEquals(original, board.files["/dispimg/same.jpg"])
            assertEquals(0, board.reloadCount)
        }
    }

    @Test fun deleteAfterRestartClearsDigestCachesAndUnsupportedPreview() = runBlocking {
        for (name in listOf("picture.jpg", "picture.gif")) {
            val root = temp.newFolder()
            val board = FakeBoard()
            val bytes = board.makeJpeg(720, 1280)
            board.files["/dispimg/$name"] = bytes
            val store = RemoteDispImgStore(root, board.transport())
            val thumb = store.loadCardMeta(name).thumbFile
            val full = store.fetchFullFile(name)
            assertTrue(full.exists())
            if (name.endsWith(".jpg")) assertTrue(thumb!!.exists())
            val reopened = RemoteDispImgStore(root, board.transport())
            assertNull(reopened.delete(name))
            assertFalse(full.exists())
            assertFalse(thumb?.exists() == true)
            assertFalse(root.walkTopDown().any { it.isFile })
        }
    }

    @Test fun bleListThumbnailCacheOverwriteAndGifFallback() = runBlocking {
        val board = FakeBoard()
        board.files["/dispimg/b.jpg"] = board.makeJpeg(720, 1280, 0x11)
        board.files["/dispimg/a.gif"] = "GIF89a".encodeToByteArray()
        board.files["/dispimg/.epass-upload-deadbeef"] = byteArrayOf(1, 2, 3)
        board.files["/dispimg/notes.txt"] = byteArrayOf(4, 5)

        val cacheDir = temp.newFolder("cache")
        val store = RemoteDispImgStore(cacheDir, board.transport())

        val listed = store.list()
        assertEquals(listOf("a.gif", "b.jpg"), listed.map { it.name })
        assertEquals(0, board.bulkCalls)

        val firstMeta = store.loadCardMeta("b.jpg")
        assertNotNull(firstMeta.thumbFile)
        assertTrue(firstMeta.thumbFile!!.isFile)
        assertEquals(1, board.thumbReads)

        // 新建会话复用同一磁盘缓存目录时命中 SHA-256，不再经 BLE 重读缩略图
        val secondStore = RemoteDispImgStore(cacheDir, board.transport())
        val cachedMeta = secondStore.loadCardMeta("b.jpg")
        assertEquals(firstMeta.digest, cachedMeta.digest)
        assertEquals(1, board.thumbReads)

        // 同名文件在板上被替换为新内容后，SHA-256 变化会自动拉取新缩略图
        board.files["/dispimg/b.jpg"] = board.makeJpeg(720, 1280, 0x22)
        val updatedMeta = secondStore.loadCardMeta("b.jpg")
        assertNotEquals(firstMeta.digest, updatedMeta.digest)
        assertEquals(2, board.thumbReads)

        val gifMeta = store.loadCardMeta("a.gif")
        assertTrue(gifMeta.unsupportedThumb)
        assertNull(gifMeta.thumbFile)
        assertEquals(0, board.bulkCalls)
    }

    @Test fun uploadRoutesBySizePrePopulatesCacheAndDeleteStaysOnBle() = runBlocking {
        val board = FakeBoard()
        val cacheDir = temp.newFolder("cache2")
        val store = RemoteDispImgStore(cacheDir, board.transport())

        val thumb = board.makeJpeg(135, 240, 0x33)
        val largeJpeg = board.makeJpeg(720, 1280, 0x55) + ByteArray(70_000) { 0x55 }
        val uploaded = store.upload("card_large.jpg", largeJpeg, thumb)
        assertEquals(1, board.bulkCalls)
        assertEquals(1, board.reloadCount)
        assertArrayEquals(largeJpeg, board.files["/dispimg/card_large.jpg"])

        // 刚上传的原图已落入本地指纹缓存，预览无需再开 Wi-Fi
        val bulkBeforePreview = board.bulkCalls
        val preview = store.fetchFullFile("card_large.jpg", uploaded.digest)
        assertEquals(bulkBeforePreview, board.bulkCalls)
        assertArrayEquals(largeJpeg, preview.readBytes())

        // 删除与刷新直接走 BLE control 通道，不拉起 Wi-Fi
        store.delete("card_large.jpg")
        assertEquals(bulkBeforePreview, board.bulkCalls)
        assertEquals(2, board.reloadCount)
        assertFalse("/dispimg/card_large.jpg" in board.files)
    }
}
