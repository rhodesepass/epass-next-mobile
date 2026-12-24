package cc.iccmc.epassnext.wireless

import cc.iccmc.epassnext.manager.repository.DeviceNameIndex
import cc.iccmc.epassnext.manager.repository.deviceNameError
import cc.iccmc.epassnext.manager.ui.fileErrorSummary
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import org.junit.Assert.*
import org.junit.Test

class DeviceFileRulesTest {
    @Test fun commonNamesApplyToEverySegmentOnBothVolumes() {
        val bad = listOf("", "  ", ".", "..", "end.", "end ", "f\tg", "f\u007fg", "f\u0085g",
            "中".repeat(86), "a".repeat(256), "🌕".repeat(64)) + "/\\:*?\"<>|".map { "a${it}b" }
        for (root in listOf("/root", "/sd")) {
            for (name in bad) {
                assertNotNull(name, deviceNameError(name))
                assertNotNull(name, folderNameError(root, name))
                if ('/' !in name) {
                    assertNotNull(name, uploadPathError("$root/$name"))
                    assertFalse(name, validDevicePath("$root/$name/test"))
                }
            }
            for (name in listOf(".config", "中".repeat(85), "🌕".repeat(63), "a".repeat(255), " 文件夹", "a..x")) {
                assertNull(name, folderNameError(root, name))
                assertNull(name, uploadPathError("$root/$name"))
            }
        }
    }

    @Test fun atomicRenameReservesTemporaryName() {
        val parent = ("/" + "a".repeat(229)).repeat(4)
        val path = "$parent/" + "b".repeat(44)
        assertEquals(1916, path.length + parent.length + "/.epass-upload-".length + 16)
        assertNull(uploadPathError(path))
        assertNotNull(uploadPathError(path + "b"))
        assertTrue(validDevicePath(path + "b"))
        assertNotNull(uploadPathError("/"))
        assertNotNull(uploadPathError("/root/.epass-upload-abc"))
        assertNull(uploadPathError("/root/.epass-upload-notes"))
    }

    @Test fun portableComparisonChecksBothAliasOrdersWithoutBanningTildes() {
        for ((left, right) in listOf("Case.txt" to "case.txt", "汉字Ab.TXT" to "汉字ab.txt",
                "Photoalbum.txt" to "PHOTOA~1.TXT", "a bc.txt" to "abc~2.txt", "dir" to "DIR")) {
            for ((a,b) in listOf(left to right, right to left)) {
                val index = DeviceNameIndex()
                assertNull(index.add(a))
                assertEquals(a, index.add(b))
            }
        }
        val index = DeviceNameIndex()
        for (s in listOf("Photoalbum.txt", "Photoalbum2.txt", "photoa~1.png", "hello~1.txt", "été", "e\u0301te\u0301"))
            assertNull(s, index.add(s))
    }

    /** One name per page, including an unlisted short alias resolved by stat. */
    private class Device(val root: String) {
        val entries = mutableListOf("first", "Case.txt", "Photoalbum.txt", "images")
        var error = 0
        var onList: () -> Unit = {}
        var onFinish: () -> Unit = {}
        var staged = byteArrayOf()
        val statPaths = mutableListOf<String>()
        val ops = mutableListOf<Int>()
        val files = WirelessFiles { frame ->
            val header = ByteBuffer.wrap(frame).order(LITTLE_ENDIAN)
            val path = frame.decodeToString(32, 32 + header.getInt(28))
            val op = header.getShort(6).toInt()
            ops += op
            val reply = ByteBuffer.wrap(frame.copyOf(32)).order(LITTLE_ENDIAN)
            reply.putInt(28, 0).putInt(24, 0).putLong(16, 0)
            var body = byteArrayOf()
            when (op) {
                4 -> {
                    onList()
                    val names = if (path == "/") listOf(root.drop(1)) else entries
                    val start = header.getLong(16).toInt()
                    names.getOrNull(start)?.encodeToByteArray()?.let { name ->
                        body = byteArrayOf(name.size.toByte(), 0) + name
                        reply.putLong(16, start + 1L)
                    }
                }
                1 -> {
                    statPaths += path
                    val mode = when {
                        path == root || path == "$root/images" -> 0x4000
                        error != 0 -> { reply.putInt(12, error); 0 }
                        path.substringAfterLast('/') in entries || path == "$root/AB12CD~1.TXT" -> 0x8000
                        else -> { reply.putInt(12, 2); 0 }
                    }
                    body = ByteBuffer.allocate(20).order(LITTLE_ENDIAN).putInt(16, mode).array()
                }
                20 -> {
                    val dest = frame.decodeToString(32 + header.getInt(28))
                    if (dest.substringAfterLast('/') in entries)
                        body = ByteBuffer.allocate(20).order(LITTLE_ENDIAN).putInt(16, 0x8000).array()
                }
                3 -> {
                    staged = frame.copyOfRange(32 + header.getInt(28), frame.size)
                    reply.putLong(16, staged.size.toLong()).putInt(24, staged.size)
                }
                2 -> {
                    body = staged
                    reply.putLong(16, body.size.toLong())
                }
                22, 21 -> onFinish()
                5 -> Unit
                else -> fail("Unexpected request $op")
            }
            if (op != 3) reply.putInt(24, body.size)
            reply.array() + body
        }
    }

    @Test fun existingEntriesAndUnlistedAliasesAreNeverImplicitlyReplaced() {
        for (root in listOf("/sd", "/root")) {
            val device = Device(root)
            val f = device.files
            assertTrue(f.checkDeviceTarget("$root/Case.txt")!!.regular)
            assertNull(f.checkDeviceTarget("$root/new"))
            for (name in listOf("case.txt","PHOTOA~1.TXT","AB12CD~1.TXT","images","IMAGES/file","absent/file")) {
                assertThrows(IllegalStateException::class.java) { f.checkDeviceTarget("$root/$name") }
                assertThrows(IllegalStateException::class.java) { f.createDeviceFolder("$root/$name") }
            }
            device.error = 13
            assertThrows(WirelessFiles.FileError::class.java) { f.checkDeviceTarget("$root/new") }
            assertTrue(device.ops.all { it == 1 || it == 4 })
        }
    }

    @Test fun rechecksBeforeRenameAndRollsBackWhenTargetAppeared() {
        val device = Device("/sd")
        val path = "/sd/test"
        fun prepare() = device.files.run { confirmDeviceUpload(beginDeviceUpload(path)) }
        val target = prepare()
        assertEquals(20, device.ops.first()) // Pin the removable volume before the first listing.
        device.entries.add("test")
        assertThrows(IllegalStateException::class.java) {
            device.files.uploadDeviceFile(target, 0, source = { _, _ -> error("empty") }) { _, _ -> }
        }
        assertEquals(listOf(20,22), device.ops.filter { it != 1 && it != 4 })
        device.files.uploadDeviceFile(prepare(), 0, source = { _, _ -> error("empty") }) { _, _ -> }
        assertEquals(22, device.ops.last()) // Identical empty file, no second commit.
        device.entries.remove("test")
        device.files.uploadDeviceFile(prepare(), 0, source = { _, _ -> error("empty") }) { _, _ -> }
        assertEquals(21, device.ops.last())
        val oversized = prepare()
        device.ops.clear()
        assertThrows(IllegalArgumentException::class.java) {
            device.files.uploadDeviceFile(oversized, 1L shl 32, source = { _, _ -> error("large") }) { _, _ -> }
        }
        assertEquals(listOf(22), device.ops)
    }

    @Test fun renewalCoversDirectoryChecksWriteAndReadback() = runBlocking {
        val device = Device("/sd")
        val ticks = SynchronousQueue<String>()
        val renewal = UploadRenewal(this, 1) { ticks.offer(it) }
        var temporary = ""
        fun waitForRefresh() = assertEquals(temporary, ticks.poll(5, TimeUnit.SECONDS))
        device.onList = ::waitForRefresh
        val upload = device.files.beginDeviceUpload("/sd/new", renewal) {
            assertEquals(listOf(20), device.ops)
            temporary = it.temporary
        }
        val target = device.files.confirmDeviceUpload(upload)
        device.files.uploadDeviceFile(target, 1, source = { _, _ ->
            waitForRefresh()
            byteArrayOf(7)
        }) { _, _ -> waitForRefresh() }
        assertEquals(listOf(20, 3, 2, 21), device.ops.filter { it != 1 && it != 4 })
    }

    @Test fun inFlightRenewalDrainsBeforeCommitOrRollback() = runBlocking {
        for (phase in listOf("commit", "cancel", "listing", "readback")) {
            val device = Device("/sd")
            val started = CountDownLatch(1)
            val draining = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val drained = CompletableDeferred<Unit>()
            var finishedAfterDrain = false
            device.onFinish = { finishedAfterDrain = drained.isCompleted }
            val failure = IOException(phase)
            device.onList = {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                if (phase == "listing") throw failure
            }
            val writer = async(Dispatchers.IO) {
                val renewal = UploadRenewal(this, 1) {
                    try {
                        started.countDown()
                        awaitCancellation()
                    } finally {
                        // A sent ATT request must finish consuming its response.
                        draining.complete(Unit)
                        withContext(NonCancellable) {
                            release.await()
                            drained.complete(Unit)
                        }
                    }
                }
                val result = runCatching {
                    val upload = device.files.beginDeviceUpload("/sd/new", renewal)
                    val target = device.files.confirmDeviceUpload(upload)
                    device.files.uploadDeviceFile(target, 1, source = { _, _ ->
                        if (phase == "readback" && 2 in device.ops) throw failure
                        byteArrayOf(7)
                    }) { _, _ -> }
                }
                if (phase == "listing" || phase == "readback") assertSame(failure, result.exceptionOrNull())
                else result.getOrThrow()
            }
            try {
                withTimeout(5000) { draining.await() }
                if (phase == "cancel") writer.cancel()
            } finally {
                release.complete(Unit)
            }
            if (phase == "cancel") writer.join() else writer.await()
            assertTrue(phase, finishedAfterDrain)
            assertEquals(phase, listOf(if (phase == "commit") 21 else 22), device.ops.filter { it == 21 || it == 22 })
        }
    }

    @Test fun onlyMissingStagingStatReportsExpiredUpload() {
        val device = Device("/sd")
        val upload = device.files.beginDeviceUpload("/sd/new")
        val target = device.files.confirmDeviceUpload(upload)
        val missing = WirelessFiles.FileError(2)
        device.onList = { throw missing }
        assertSame(missing, assertThrows(WirelessFiles.FileError::class.java) {
            device.files.uploadDeviceFile(target, 0, source = { _, _ -> error("empty") }) { _, _ -> }
        })
        assertEquals(22, device.ops.last())
        val failure = assertThrows(IllegalStateException::class.java) {
            device.files.refreshUpload(upload.handle.temporary)
        }
        assertTrue(failure.message!!.contains("临时文件已失效"))
    }

    @Test fun slowDirectoryRecheckKeepsOnlyTheActiveUploadAlive() {
        val device = Device("/sd")
        val clock = TestTimeSource()
        val target = device.files.run { confirmDeviceUpload(beginDeviceUpload("/sd/test")) }
        val temporary = target.upload.handle.temporary
        device.entries.add(temporary.substringAfterLast('/'))
        device.files.recheckUploadTarget(target, clock)
        assertFalse(temporary in device.statPaths)
        device.onList = { clock += 30.seconds }
        repeat(2) {
            device.statPaths.clear()
            device.files.recheckUploadTarget(target, clock)
            // A one-name page needs a separate overlap check before each continuation.
            assertEquals(6, device.statPaths.count { it == temporary })
        }
    }

    @Test fun summariesKeepFullPathsOutOfTheInlineMessage() {
        assertEquals("名称与其他文件或目录冲突", fileErrorSummary("上传文件","「a.bin」与「A.bin」冲突"))
        assertEquals("设备存储空间不足", fileErrorSummary("上传素材","设备文件服务错误 errno=28"))
        assertEquals("预览图片失败", fileErrorSummary("预览图片","x".repeat(1024)))
    }
}
