package cc.iccmc.epassnext.wireless

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

// The BMC has one file transaction slot for both radios. Queue BLE lease
// refreshes between Wi-Fi batches, never behind a whole file or its rollback.
internal class UploadChannel : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<UploadChannel>
    val wire = ReentrantLock(true)
}

/** Keep peer checks on every frame, including rollback after the page has been closed. */
internal fun sessionFiles(
    owner: CoroutineContext,
    checkSession: () -> Unit,
    batch: (() -> WirelessFiles.Batch)? = null,
    exchange: (CoroutineContext, ByteArray) -> ByteArray,
): WirelessFiles {
    val wire = owner[UploadChannel]?.wire
    fun <T> checked(context: CoroutineContext, action: () -> T): T {
        wire?.lock()
        try {
            context.ensureActive()
            checkSession()
            return action().also {
                checkSession()
                context.ensureActive()
            }
        } finally {
            wire?.unlock()
        }
    }

    // Once exclusive create starts, consume its reply even if the caller leaves.
    // Only a successful create allows WirelessFiles to send a matching discard.
    val control = owner.minusKey(Job)
    fun controlFrame(frame: ByteArray) = checked(control) { exchange(control, frame) }
    val upload = WirelessFiles.UploadControl(
        create = { owner.ensureActive(); controlFrame(it) },
        discard = ::controlFrame,
    )
    val checkedBatch = batch?.let { open ->
        {
            val window = checked(owner, open)
            WirelessFiles.Batch(window.frameSize, window.count) { body, limit ->
                checked(owner) { window.exchange(body, limit) }
            }
        }
    }
    return WirelessFiles(checkedBatch, upload) { frame -> checked(owner) { exchange(owner, frame) } }
}
