package cc.iccmc.epassnext.wireless

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BleReadFrameTest {
    private fun buffer(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    @Test fun fragmentedRequestAndReplyAtMinimumMtu() = runBlocking {
        val path = ("/assets/" + "a".repeat(70)).encodeToByteArray()
        val req = buffer(ByteArray(32 + path.size)).apply {
            putInt(0x31534645).putShort(1).putShort(2).putInt(17)
            putInt(28, path.size)
            position(32); put(path)
        }.array()
        val reply = req.copyOf(200).also { for (i in 32 until it.size) it[i] = i.toByte() }
        val received = mutableListOf<Byte>()
        var offset = 0
        var repliedBusy = false
        val result = exchangeBleFile(req, 23, { packet ->
            val header = buffer(packet)
            assertTrue(packet.size <= 20)
            assertEquals(17, header.int)
            assertEquals(req.size, header.short.toInt())
            assertEquals(received.size, header.short.toInt())
            received.addAll(packet.drop(8))
        }, { packet -> offset = buffer(packet).getShort(4).toInt() }, {
            if (!repliedBusy) {
                repliedBusy = true
                buffer(ByteArray(9)).putInt(17).array()
            } else {
                val n = minOf(13, reply.size - offset)
                buffer(ByteArray(9 + n)).putInt(17).putShort(reply.size.toShort()).putShort(offset.toShort())
                    .put(1).put(reply, offset, n).array()
            }
        })
        assertArrayEquals(req, received.toByteArray())
        assertArrayEquals(reply, result)
    }

    @Test fun rejectsMalformedWritesBeforeGatt() {
        val req = buffer(ByteArray(34)).apply { putInt(0x31534645).putShort(1).putShort(3).putInt(5) }.array()
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { exchangeBleFile(req, 247, { fail() }, { fail() }, { error("unexpected read") }) }
        }
    }

    @Test fun mkdirUsesBleAndReturnsTheDeviceErrorOnDuplicate() {
        val path = "/sd/相册/冬天 01"
        var attempts = 0
        val files = WirelessFiles { request ->
            val received = mutableListOf<Byte>()
            val id = buffer(request).getInt(8)
            runBlocking {
                exchangeBleFile(request, 247, { received.addAll(it.drop(8)) }, { fail() }, {
                    val frame = received.toByteArray()
                    assertEquals(5, buffer(frame).getShort(6).toInt())
                    assertEquals(path, frame.decodeToString(32))
                    val reply = frame.copyOf(32)
                    buffer(reply).putInt(28, 0).putInt(12, if (attempts++ == 0) 0 else 17)
                    buffer(ByteArray(41)).putInt(id).putShort(32).putShort(0).put(1).put(reply).array()
                })
            }
        }
        files.mkdir(path)
        val conflict = assertThrows(WirelessFiles.FileError::class.java) { files.mkdir(path) }
        assertEquals(17L, conflict.errno)
        assertEquals(2, attempts)
    }

    @Test fun rejectsInvalidMkdirBeforeWritingAnyFragments() {
        fun request(path: String): ByteArray {
            val bytes = path.encodeToByteArray()
            return buffer(ByteArray(32 + bytes.size)).apply {
                putInt(0x31534645).putShort(1).putShort(5).putInt(23)
                putInt(28, bytes.size)
                position(32)
                put(bytes)
            }.array()
        }
        fun reject(frame: ByteArray) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { exchangeBleFile(frame, 247, { fail() }, { fail() }, { error("unexpected read") }) }
            }
        }
        for (path in listOf("/", "relative", "/root/", "/a//b", "/./b", "/sd/../b", "/x\\y", "/x\u0000y", "/x\ny"))
            reject(request(path))
        for (field in listOf(12, 16, 20, 24, 28)) {
            reject(request("/root/test").also { buffer(it).putInt(field, 1) })
        }
        reject(request("/root/test") + 1.toByte())
    }

    @Test fun textPageKeepsSplitMultibyteCharacters() {
        val data = "A绿🌙Z".encodeToByteArray()
        for (i in 1 until data.size)
            assertEquals("A绿🌙Z", blePreviewText(data.copyOfRange(0, minOf(i + 3, data.size)), i, false) +
                blePreviewText(data.copyOfRange(i, data.size), data.size - i, true))
    }

    @Test fun allowsReloadAssetsAndDispImgDeleteOverBle() = runBlocking {
        for ((op, rawPath) in listOf(10 to "/", 6 to "/dispimg/card.jpg")) {
            val path = rawPath.encodeToByteArray()
            val req = buffer(ByteArray(32 + path.size)).apply {
                putInt(0x31534645).putShort(1).putShort(op.toShort()).putInt(23)
                putInt(28, path.size)
                position(32); put(path)
            }.array()
            val reply = req.copyOf(32).also { buffer(it).putInt(28, 0) }
            val result = exchangeBleFile(req, 247, {}, {}, {
                buffer(ByteArray(9 + reply.size)).putInt(23).putShort(reply.size.toShort()).putShort(0)
                    .put(1).put(reply).array()
            })
            assertArrayEquals(reply, result)
        }
    }
}
