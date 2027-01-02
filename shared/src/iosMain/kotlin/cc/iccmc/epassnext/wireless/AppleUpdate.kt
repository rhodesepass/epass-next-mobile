@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package cc.iccmc.epassnext.wireless

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSData
import platform.Foundation.create
import platform.posix.memcpy

private fun NSData.bytesArray(): ByteArray {
    require(length <= (28UL shl 20))
    val out = ByteArray(length.toInt())
    if (out.isNotEmpty()) out.usePinned { memcpy(it.addressOf(0), bytes, length) }
    return out
}

private fun ByteArray.binary() = usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }

interface AppleUpdateChannel {
    val wifi: Boolean
    val slotSize: Int
    val window: Int
    @Throws(Exception::class)
    suspend fun control(value: String): String
    @Throws(Exception::class)
    suspend fun staged(): Boolean
    @Throws(Exception::class)
    suspend fun status(): NSData
    /** nil means a timed-out HTTP reply, never a rejection. */
    @Throws(Exception::class)
    suspend fun transmit(bytes: NSData): NSData?
    @Throws(Exception::class)
    fun beforeCommit()
    @Throws(Exception::class)
    fun report(stage: String, received: Int, durable: Int, total: Int, session: Long, sequence: Int, bootStage: Int)
}

// Cross the iOS boundary once per batch, keeping validation, sequence numbers,
// retransmission and the final commit in the same implementation as Android.
class AppleUpdate {
    private val images = mutableListOf<OtaImage>()

    @Throws(Exception::class)
    fun append(name: String, payload: NSData, digest: NSData) {
        val target = OtaTarget.valueOf(name.uppercase())
        check(images.none { it.target == target })
        images += OtaImage(target, payload.bytesArray(), digest.bytesArray())
    }

    @Throws(Exception::class)
    suspend fun run(channel: AppleUpdateChannel) {
        val link = object : OtaLink {
            override val bmcSlotSize get() = channel.slotSize
            override suspend fun command(value: String) { channel.control(value) }
            override suspend fun startBmc() = "combine=1" in channel.control("ota-bmc").split(' ')
            override suspend fun bmcStaged() = channel.staged()
            private suspend fun state() = OtaAck.parse(channel.status().bytesArray())
            override suspend fun waitStage(stage: Int) {
                withTimeout(90000L) { while (state().stage != stage) delay(150) }
            }
            override suspend fun batchSize(target: OtaTarget) =
                if (!channel.wifi || target == OtaTarget.BMC) 1 else channel.window.coerceIn(1, 128)

            override suspend fun send(frames: List<ByteArray>): OtaAck {
                if (channel.wifi) return sendOtaBatch(frames, transmit = { pending ->
                    val data = ByteArray(pending.size * 2052)
                    pending.forEachIndexed { i, frame -> frame.copyInto(data, i * 2052) }
                    channel.transmit(data.binary())?.let { OtaAck.parse(it.bytesArray()) }
                }, status = { state() })
                val frame = frames.single()
                channel.transmit(frame.binary())
                return withTimeout(90000L) {
                    var ack = state()
                    while (ack.session != frame.le(8, 4) || ack.sequence < frame.le(12, 4)) {
                        delay(70)
                        ack = state()
                    }
                    ack
                }
            }
        }
        installImages(link, images, {
            if (it == OtaStage.Commit) channel.beforeCommit()
            channel.report(it.message, 0, 0, 0, 0, 0, 0)
        }) {
            val ack = checkNotNull(it.ack)
            channel.report(it.target.title, it.received, it.durable, it.total, ack.session, ack.sequence, ack.stage)
        }
    }
}
