package cc.iccmc.epassnext.wireless

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WirelessProtocolTest {
    @Test fun borrowedNetworkNeverStopsThePhysicalLink() {
        assertEquals("wifi-return", releaseRadioCommand(true, true))
        assertEquals("wifi-return", releaseRadioCommand(true, false))
        assertEquals("wifi-stop-owned", releaseRadioCommand(false, true))
        assertEquals("wifi-stop", releaseRadioCommand(false, false))
    }

    @Test fun onlyFollowSupportedPrimaryChannels() {
        for (channel in 1..11)
            assertEquals("wifi-ap-owned $channel", ownedApCommand(2407 + channel * 5))
        for (mhz in listOf(-1, 0, 2413, 2467, 2484, 5180, 5955))
            assertEquals("wifi-ap-owned", ownedApCommand(mhz))
    }

    private fun words(data: ByteArray) = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

    private fun dataFrame(seq: Int, offset: Int): ByteArray = ByteArray(2052).also {
        words(it).putInt(0x31555042).putInt(11).putInt(37).putInt(seq).putInt(offset).putInt(2016)
    }

    private fun ack(seq: Int, amount: Int) = OtaAck(37, seq, amount, amount, 3, 2)

    @Test fun lostResponseResendsOnlyIdenticalUnacknowledgedFrames() = runBlocking {
        val frames = listOf(dataFrame(2, 0), dataFrame(3, 2016), dataFrame(4, 4032))
        val sent = mutableListOf<List<ByteArray>>()
        val end = sendOtaBatch(frames, { part ->
            sent.add(part.map { it.copyOf() })
            if (sent.size < 3) null else ack(4, 6048)
        }, { ack(2, 2016) })
        assertEquals(6048, end.received)
        assertEquals(listOf(3, 2, 2), sent.map { it.size })
        for (batch in sent.drop(1)) batch.forEachIndexed { i, bytes -> assertArrayEquals(frames[i + 1], bytes) }
    }

    @Test fun lostEndResponseWithCompleteAckIsNeverSentAgain() = runBlocking {
        val frame = dataFrame(9, 7137).also { words(it).putInt(4, 12).putInt(20, 0) }
        var calls = 0
        val end = ack(9, 7137).copy(state = 4)
        assertEquals(end, sendOtaBatch(listOf(frame), { calls++; null }, { end }))
        assertEquals(1, calls)
        val bad = runCatching { sendOtaBatch(listOf(frame), { null }, { end.copy(state = 3) }) }
        assertTrue(bad.isFailure)
    }

    @Test fun changedSessionOrOffsetStopsResend() = runBlocking {
        for (bad in listOf(ack(1, 12), ack(1, 0).copy(session = 10), ack(8, 2016))) {
            var writes = 0
            val result = runCatching { sendOtaBatch(listOf(dataFrame(2, 0)), { writes++; null }, { bad }) }
            assertTrue(result.isFailure)
            assertEquals(1, writes)
        }
    }

    private class MockBmc(val image: ByteArray, val shortEnd: Boolean,
                          override val bmcSlotSize: Int = LEGACY_BMC_SLOT_SIZE) : OtaLink {
        val commands = mutableListOf<String>()
        var received = 0
        override suspend fun command(value: String) { commands += value }
        override suspend fun bmcStaged() = received == image.size
        override suspend fun waitStage(stage: Int) { assertEquals(3, stage) }
        override suspend fun batchSize(target: OtaTarget) = 3
        override suspend fun send(frames: List<ByteArray>): OtaAck {
            var end: OtaAck? = null
            for (frame in frames) {
                val b = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(2052, frame.size)
                assertEquals(0x31555042, b.int)
                val op = b.int
                val session = b.int.toLong() and 0xffffffffL
                val seq = b.int
                assertEquals(received, b.int)
                val length = b.int
                val crc = CRC32().apply { update(frame, 0, 2048) }
                assertEquals(crc.value, b.getInt(2048).toLong() and 0xffffffffL)
                if (op == 10) {
                    assertEquals(40, length)
                    assertEquals(image.size, b.getInt(32))
                    assertEquals(7, b.getInt(36))
                    assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(image), frame.copyOfRange(40, 72))
                }
                if (op == 11) {
                    assertArrayEquals(image.copyOfRange(received, received + length), frame.copyOfRange(32, 32 + length))
                    received += length
                }
                val durable = if (op == 12 && shortEnd) received - 1 else received
                end = OtaAck(session, seq, received, durable, if (op == 12) 4 else 3, 3)
            }
            return requireNotNull(end)
        }
    }

    @Test fun combinedUpdateLoadsMaintenanceOnceAndCommitsOnlyAfterLastAck() = runBlocking {
        val events = mutableListOf<String>()
        var failLast = false
        val link = object : OtaLink {
            override suspend fun command(value: String) { events.add(value) }
            override suspend fun bmcStaged() = "image7" in events
            override suspend fun waitStage(stage: Int) { events.add("stage$stage") }
            override suspend fun batchSize(target: OtaTarget) = 8
            override suspend fun send(frames: List<ByteArray>): OtaAck {
                val frame = words(frames.last())
                val op = frame.getInt(4)
                if (op == 10) events.add("image${frame.getInt(36)}")
                val end = op == 12
                val pos = frame.getInt(16) + if (op == 11) frame.getInt(20) else 0
                val durable = if (end && failLast && events.last() == "image2") 0 else pos
                return OtaAck(frame.getInt(8).toLong() and 0xffffffffL, frame.getInt(12), pos, durable,
                    if (end) 4 else 3, 2)
            }
        }
        val images = OtaTarget.entries.map(::image)
        installImages(link, images) {}
        assertEquals(listOf("ota-bmc", "stage3", "image7", "ota", "stage2",
            "image3", "image1", "image2", "ota-finish"), events)
        events.clear()
        failLast = true
        assertTrue(runCatching { installImages(link, images) {} }.isFailure)
        assertEquals("image2", events.last())
    }

    private fun image(target: OtaTarget): OtaImage {
        val bytes = when (target) {
            OtaTarget.BMC -> bmcImage()
            OtaTarget.ROOTFS -> "UBI#".encodeToByteArray().copyOf(131072)
            OtaTarget.OPENSBI -> testOpenSbiFit()
            OtaTarget.BOOT -> testBootFit()
        }
        return OtaImage(target, bytes, ByteArray(32))
    }

    private class OtaDevice(var staged: Boolean = false, val failure: String? = null,
                            val combine: Boolean = false) : OtaLink {
        var bmcSession = 0L
        override suspend fun startBmc(): Boolean {
            command("ota-bmc")
            return combine
        }
        val events = mutableListOf<String>()
        var commits = 0
        private var target = 0
        private fun event(value: String) {
            events += value
            if (value == failure) error("lost $value")
        }
        override suspend fun command(value: String) {
            event(value)
            when (value) {
                "ota-abort" -> if (failure != "still staged") staged = false
                "ota-bmc" -> staged = false
                "ota-finish" -> if (staged) commits++
            }
        }
        override suspend fun bmcStaged() = staged
        override suspend fun waitStage(stage: Int) = event("stage$stage")
        override suspend fun batchSize(target: OtaTarget) = 128
        override suspend fun send(frames: List<ByteArray>): OtaAck {
            val frame = ByteBuffer.wrap(frames.last()).order(ByteOrder.LITTLE_ENDIAN)
            val op = frame.getInt(4)
            when (op) {
                10 -> {
                    target = frame.getInt(36)
                    if (target == 7) bmcSession = frame.getInt(8).toLong() and 0xffffffffL
                    event("begin$target")
                }
                11 -> if ("data$target" == failure) error("lost batch")
                12 -> {
                    event("end$target")
                    if (target == 7 || failure == "foreign BMC") staged = true
                }
            }
            val pos = frame.getInt(16) + if (op == 11) frame.getInt(20) else 0
            return OtaAck(frame.getInt(8).toLong() and 0xffffffffL, frame.getInt(12), pos, pos,
                if (op == 12) 4 else 3, if (target == 7) 3 else 2)
        }
    }

    @Test fun onlyAcknowledgedCommitPublishesTheLastImageReceipt() = runBlocking {
        val images = listOf(image(OtaTarget.BMC), image(OtaTarget.BOOT))
        for (failure in listOf(null, "ota-finish")) {
            val device = OtaDevice(failure = failure)
            var last: OtaAck? = null
            var committed: OtaAck? = null
            val result = runCatching {
                installImages(device, images, { if (it == OtaStage.Committed) committed = last }) { last = it.ack }
            }
            assertEquals(failure == null, result.isSuccess)
            if (failure != null) assertNull(committed)
            else {
                val ack = requireNotNull(committed)
                assertEquals(2, ack.stage)
                assertEquals(4, ack.state)
                assertEquals(images.last().data.size, ack.durable)
            }
        }
    }

    @Test fun mixedUpdateBindsBmcSessionDigestAndTargets() = runBlocking {
        val bmc = image(OtaTarget.BMC)
        bmc.sha256.fill(0xab.toByte())
        val images = listOf(bmc, image(OtaTarget.OPENSBI), image(OtaTarget.BOOT))
        for (combine in listOf(false, true)) {
            val device = OtaDevice(combine = combine)
            installImages(device, images) {}
            val id = device.bmcSession.toString(16).padStart(8, '0')
            val command = if (combine) "ota-combine $id 5 ${"ab".repeat(32)}" else "ota"
            assertEquals(command, device.events[4])
            assertEquals(1, device.commits)
        }
    }

    @Test fun maintenanceAndBeginFailuresNameTheNewTargetAndFinishIsSeparate() = runBlocking {
        val images = listOf(OtaTarget.BMC, OtaTarget.BOOT, OtaTarget.ROOTFS).map(::image)
        for ((fault, expected) in mapOf("ota-bmc" to OtaTarget.BMC, "ota" to OtaTarget.BOOT,
            "stage2" to OtaTarget.BOOT, "begin2" to OtaTarget.ROOTFS, "data2" to OtaTarget.ROOTFS,
            "end2" to OtaTarget.ROOTFS, "ota-finish" to null)) {
            val device = OtaDevice(failure = fault)
            var stage: OtaStage? = null
            val result = runCatching { installImages(device, images, { stage = it }) {} }
            assertTrue(fault, result.isFailure)
            if (expected != null) {
                assertEquals(fault, expected, (stage as OtaStage.Image).target)
                assertTrue(stage!!.interrupted.contains(expected.title))
                assertFalse("ota-finish" in device.events)
            } else {
                assertEquals(OtaStage.Commit, stage)
                assertTrue(stage!!.interrupted.contains("提交结果待确认"))
            }
        }
    }

    @Test fun nandOnlyCannotCommitAnotherRunsStagedBmc() = runBlocking {
        val boot = image(OtaTarget.BOOT)
        for (staged in listOf(false, true)) {
            val device = OtaDevice(staged)
            installImage(device, boot) {}
            val cleanup = if (staged) listOf("ota-abort") else emptyList()
            assertEquals(cleanup + listOf("ota", "stage2", "begin1", "end1", "ota-finish"), device.events)
            assertEquals(0, device.commits)
        }
        for (fault in listOf("ota-abort", "still staged", "foreign BMC")) {
            val device = OtaDevice(true, fault)
            assertTrue(runCatching { installImage(device, boot) {} }.isFailure)
            assertFalse("ota-finish" in device.events)
            if (fault != "foreign BMC") assertFalse("ota" in device.events)
        }
        val combined = OtaDevice(staged = true)
        installImages(combined, listOf(boot, image(OtaTarget.BMC))) {}
        assertFalse("ota-abort" in combined.events)
        assertEquals(1, combined.commits)
    }

    @Test fun bmcChecksCrcHashEndAndDurableBeforeFinish() = runBlocking {
        val data = bmcImage(7100)
        val image = OtaImage(OtaTarget.BMC, data, MessageDigest.getInstance("SHA-256").digest(data))
        val good = MockBmc(data, false)
        installImage(good, image) {}
        assertEquals(listOf("ota-bmc", "ota-finish"), good.commands)
        val bad = MockBmc(data, true)
        assertTrue(runCatching { installImage(bad, image) {} }.isFailure)
        assertEquals(listOf("ota-bmc"), bad.commands)
    }

    @Test fun checkCapacityBeforeEnteringMaintenanceOrStartingOtherTargets() = runBlocking {
        for (size in listOf(LEGACY_BMC_SLOT_SIZE, LEGACY_BMC_SLOT_SIZE + 1, BMC_SLOT_SIZE)) {
            val data = bmcImage(size)
            val bmc = OtaImage(OtaTarget.BMC, data, MessageDigest.getInstance("SHA-256").digest(data))
            for (capacity in listOf(0, LEGACY_BMC_SLOT_SIZE, BMC_SLOT_SIZE, BMC_SLOT_SIZE + 1)) {
                val device = MockBmc(data, false, capacity)
                if (capacity in size..BMC_SLOT_SIZE) {
                    installImage(device, bmc) {}
                    assertEquals(size, device.received)
                } else {
                    val attempt = runCatching { installImages(device, listOf(image(OtaTarget.BOOT), bmc)) {} }
                    assertTrue(attempt.isFailure)
                    assertTrue(device.commands.isEmpty())
                    assertEquals(0, device.received)
                }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { OtaTarget.BMC.validate(bmcImage(BMC_SLOT_SIZE + 1)) }
        Unit
    }

    @Test fun efsRejectsForeignReplyAndDoesNotPublishUnverifiedFile() {
        assertThrows(IllegalStateException::class.java) {
            WirelessFiles { req -> req.copyOf(32).also { words(it).putInt(8, 0).putInt(28, 0) } }.deviceInfo()
        }
        val ops = mutableListOf<Int>()
        val file = WirelessFiles { req ->
            val head = words(req)
            val op = head.getShort(6).toInt()
            ops += op
            val payload = if (op == 2) byteArrayOf(1, 2) else byteArrayOf()
            req.copyOf(32 + payload.size).also {
                val outcome = words(it)
                val n = if (op == 3) head.getInt(24) else payload.size
                outcome.putInt(24, n).putInt(28, 0)
                outcome.putLong(16, head.getLong(16) + n)
                payload.copyInto(it, 32)
            }
        }
        assertThrows(IllegalStateException::class.java) { file.writeAtomic("/tmp/pic", byteArrayOf(1, 3)) }
        assertEquals(listOf(11, 3, 2, 6), ops)
    }
}
