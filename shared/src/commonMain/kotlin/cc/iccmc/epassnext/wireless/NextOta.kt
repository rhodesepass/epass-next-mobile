package cc.iccmc.epassnext.wireless

import kotlin.random.Random

const val LEGACY_BMC_SLOT_SIZE = 0x180000
const val BMC_SLOT_SIZE = 0x1e0000

enum class OtaTarget(val wire: Int, val limit: Int, val title: String) {
    BOOT(1, 10 shl 20, "Linux 启动镜像"),
    ROOTFS(2, 28 shl 20, "Linux 根文件系统"),
    OPENSBI(3, 1 shl 20, "OpenSBI"),
    BMC(7, BMC_SLOT_SIZE, "BMC（含 srgnboot、触控）");

    fun validate(bytes: ByteArray) {
        require(bytes.size in 1..limit) { "$title 的镜像大小超限或为空" }
        when (this) {
            BOOT -> validateBootFit(bytes)
            ROOTFS -> require(bytes.size % (128 shl 10) == 0 && bytes.le(0, 4) == 0x23494255L) { "根文件系统需要按 128 KiB 对齐的 UBI 镜像" }
            BMC -> {
                // ESP32-C3 image header (24), first segment header (8), esp_app_desc_t (256).
                val project = "epass_bmc".encodeToByteArray().copyOf(32)
                require(bytes.size >= 288 && bytes.le(0, 1) == 0xe9L && bytes.le(12, 2) == 5L &&
                    bytes.le(32, 4) == 0xabcd5432L && bytes.copyOfRange(80, 112).contentEquals(project)) {
                    "请选择 ESP32-C3 的 epass_bmc.bin 应用镜像，请勿选择 bootloader.bin"
                }
            }
            OPENSBI -> {
                val total = bytes.takeIf { it.size >= 40 }?.let {
                    (4..7).fold(0) { size, index -> (size shl 8) or (it[index].toInt() and 255) }
                }
                require(total == bytes.size && bytes.le(0, 4) == 0xedfe0dd0L &&
                    bytes.decodeToString(0, minOf(512, bytes.size)).contains("ePass Next OpenSBI\u0000")) { "请选择独立的 opensbi.itb" }
            }
        }
    }
}

class OtaImage(val target: OtaTarget, val data: ByteArray, val sha256: ByteArray) {
    init { target.validate(data); require(sha256.size == 32) }
}

data class OtaProgress(val target: OtaTarget, val received: Int, val durable: Int, val total: Int, val ack: OtaAck? = null)

/** A phase starts before its first command, independently of acknowledged byte counts. */
sealed class OtaStage(val message: String, val interrupted: String) {
    class Image(val target: OtaTarget) : OtaStage("正在更新${target.title}",
        "更新在「${target.title}」阶段中断，部分固件可能已写入，请检查设备状态。")
    data object Verify : OtaStage("正在核对本轮固件…", "提交前核对失败，未发送最终提交命令。")
    data object Commit : OtaStage("正在提交固件…", "最终提交结果待确认，请先检查设备状态，勿直接重复更新。")
    data object Committed : OtaStage("固件已提交", "固件已提交，请重新连接检查版本。")
}

data class OtaAck(val session: Long, val sequence: Int, val received: Int, val durable: Int, val state: Int, val stage: Int) {
    companion object {
        fun parse(data: ByteArray): OtaAck {
            check(data.size == 32 && data.le(0, 4) == 0x31555042L) { "OTA 状态长度或标识错误" }
            val ack = OtaAck(data.le(4, 4), data.le(8, 4).toInt(), data.le(12, 4).toInt(),
                data.le(16, 4).toInt(), data.le(20, 4).toInt(), data.le(28, 4).toInt())
            val error = data.le(24, 4)
            check(error == 0L && ack.state != 5) { "设备拒绝 OTA，错误 $error，阶段 ${ack.stage}" }
            check(ack.state in 0..4 && ack.stage in 0..3 && ack.durable in 0..ack.received) { "OTA 状态值无效" }
            return ack
        }
    }
}

interface OtaLink {
    suspend fun command(value: String)
    val bmcSlotSize: Int get() = LEGACY_BMC_SLOT_SIZE
    /** Older BMCs did not advertise explicit composition in the ota-bmc reply. */
    suspend fun startBmc(): Boolean {
        command("ota-bmc")
        return false
    }
    /** Must fail if the device already committed a BMC or cannot confirm its staging state. */
    suspend fun bmcStaged(): Boolean
    suspend fun waitStage(stage: Int)
    suspend fun batchSize(target: OtaTarget): Int
    suspend fun send(frames: List<ByteArray>): OtaAck
}

/** A lost HTTP response may leave a durable prefix. Re-send only the unacknowledged suffix. */
suspend fun sendOtaBatch(
    frames: List<ByteArray>,
    transmit: suspend (List<ByteArray>) -> OtaAck?,
    status: suspend () -> OtaAck,
): OtaAck {
    require(frames.size in 1..128 && frames.all { it.size == 2052 })
    val first = frames.first()
    val session = first.le(8, 4)
    val start = first.le(12, 4).toInt()
    require(frames.withIndex().all { (i, frame) ->
        frame.le(8, 4) == session && frame.le(12, 4).toInt() == start + i &&
            (frames.size == 1 || frame.le(4, 4) == 11L)
    })
    var accepted = 0
    repeat(3) {
        val response = transmit(frames.subList(accepted, frames.size))
        val ack = response ?: status()
        val count = ack.sequence - start + 1
        check(ack.session == session && count in accepted..frames.size) { "OTA 会话或序号改变，停止重传" }
        val frame = if (count > 0) frames[count - 1] else first
        val op = frame.le(4, 4).toInt()
        val offset = frame.le(16, 4) + if (count > 0 && op == 11) frame.le(20, 4) else 0L
        check(ack.received.toLong() == offset && (count == 0 || op != 12 || ack.state == 4)) { "OTA 接收位置或 END 状态不符" }
        if (count == frames.size) return ack
        check(response == null) { "设备没有确认整个 OTA 批次" }
        accepted = count
    }
    error("OTA 连续三次未收到完整确认，请查询设备状态")
}

private val crcTable = IntArray(256) { raw ->
    var x = raw
    repeat(8) { x = (x ushr 1) xor (if (x and 1 != 0) 0xedb88320.toInt() else 0) }
    x
}

internal fun ByteArray.otaCrc32(start: Int, length: Int): Int {
    var crc = -1
    for (i in start until start + length) crc = (crc ushr 8) xor crcTable[(crc xor this[i].toInt()) and 255]
    return crc.inv()
}

private fun otaFrame(op: Int, session: Long, seq: Int, position: Int, data: ByteArray, start: Int, length: Int): ByteArray {
    val frame = ByteArray(2052)
    frame.setLE(0, 4, 0x31555042)
    frame.setLE(4, 4, op.toLong())
    frame.setLE(8, 4, session)
    frame.setLE(12, 4, seq.toLong())
    frame.setLE(16, 4, position.toLong())
    frame.setLE(20, 4, length.toLong())
    data.copyInto(frame, 32, start, start + length)
    frame.setLE(2048, 4, frame.otaCrc32(0, 2048).toLong())
    return frame
}

suspend fun installImage(link: OtaLink, image: OtaImage, progress: (OtaProgress) -> Unit) =
    installImages(link, listOf(image), progress)

suspend fun installImages(link: OtaLink, images: List<OtaImage>, progress: (OtaProgress) -> Unit) =
    installImages(link, images, {}, progress)

suspend fun installImages(link: OtaLink, images: List<OtaImage>, stage: (OtaStage) -> Unit,
                          progress: (OtaProgress) -> Unit) {
    val targets = images.map { it.target }
    require(targets.isNotEmpty() && targets.distinct() == targets)
    val nand = images.filter { it.target != OtaTarget.BMC }.sortedBy { if (it.target == OtaTarget.OPENSBI) 0 else it.target.wire }
    suspend fun transfer(item: OtaImage): Long {
        val session = Random.nextLong(1, 0x100000000L)
        val data = item.data
        var seq = 1
        var offset = 0
        fun accepted(ack: OtaAck, end: Boolean = false) {
            check(ack.session == session && ack.sequence == seq && ack.received == offset &&
                (!end || (ack.state == 4 && ack.durable == data.size))) {
                "OTA 确认的会话、进度或持久化字节不符"
            }
            progress(OtaProgress(item.target, offset, ack.durable, data.size, ack))
        }
        val begin = ByteArray(40)
        begin.setLE(0, 4, data.size.toLong())
        begin.setLE(4, 4, item.target.wire.toLong())
        item.sha256.copyInto(begin, 8)
        accepted(link.send(listOf(otaFrame(10, session, seq, 0, begin, 0, begin.size))))
        val batchSize = link.batchSize(item.target).coerceIn(1, 128)
        while (offset < data.size) {
            val frames = ArrayList<ByteArray>(batchSize)
            while (offset < data.size && frames.size < batchSize) {
                val len = minOf(2016, data.size - offset)
                frames += otaFrame(11, session, ++seq, offset, data, offset, len)
                offset += len
            }
            accepted(link.send(frames))
        }
        accepted(link.send(listOf(otaFrame(12, session, ++seq, offset, byteArrayOf(), 0, 0))), end = true)
        return session
    }
    var nandCommand = "ota"
    val bmc = images.find { it.target == OtaTarget.BMC }
    if (bmc != null) {
        val capacity = link.bmcSlotSize
        require((capacity == LEGACY_BMC_SLOT_SIZE || capacity == BMC_SLOT_SIZE) && bmc.data.size <= capacity) {
            "无法确认 BMC 备用槽能容纳此固件，已停止更新"
        }
        stage(OtaStage.Image(bmc.target))
        val combine = link.startBmc()
        link.waitStage(3)
        val session = transfer(bmc)
        if (combine && nand.isNotEmpty()) {
            val mask = nand.sumOf { 1 shl (it.target.wire - 1) }
            val digest = bmc.sha256.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            nandCommand = "ota-combine ${session.toString(16).padStart(8, '0')} $mask $digest"
        }
    }
    for ((index, image) in nand.withIndex()) {
        stage(OtaStage.Image(image.target))
        if (index == 0) {
            // Explicitly discard a foreign stage even on older devices that would silently include it.
            if (bmc == null && link.bmcStaged()) {
                link.command("ota-abort")
                check(!link.bmcStaged()) { "上次暂存的 BMC 未清除，已停止更新" }
            }
            link.command(nandCommand)
            link.waitStage(2)
        }
        transfer(image)
    }
    stage(OtaStage.Verify)
    check(link.bmcStaged() == (bmc != null)) { "设备暂存的 BMC 与本轮更新目标不符" }
    stage(OtaStage.Commit)
    link.command("ota-finish")
    stage(OtaStage.Committed)
}
