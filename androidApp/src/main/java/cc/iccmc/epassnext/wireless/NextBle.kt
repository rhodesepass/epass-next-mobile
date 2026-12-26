package cc.iccmc.epassnext.wireless

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.selects.select
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val serviceId = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
private val controlId = UUID.fromString("6e400004-b5a3-f393-e0a9-e50e24dcca9e")
private val uploadId = UUID.fromString("6e400006-b5a3-f393-e0a9-e50e24dcca9e")
private val statusId = UUID.fromString("6e400007-b5a3-f393-e0a9-e50e24dcca9e")
private val uartId = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
private val uartWriteId = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
private val logId = UUID.fromString("6e400005-b5a3-f393-e0a9-e50e24dcca9e")
private val filesInId = UUID.fromString("6e400008-b5a3-f393-e0a9-e50e24dcca9e")
private val filesOutId = UUID.fromString("6e400009-b5a3-f393-e0a9-e50e24dcca9e")
private val authId = UUID.fromString("6e40000a-b5a3-f393-e0a9-e50e24dcca9e")
private val cccdId = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

private fun chrIdFor(id: UUID): Int = when (id) {
    uartWriteId -> 2
    uartId -> 3
    controlId -> 4
    logId -> 5
    uploadId -> 6
    statusId -> 7
    filesInId -> 8
    filesOutId -> 9
    else -> 0
}

data class NearbyBmc(
    val device: BluetoothDevice,
    val label: String,
    val rssi: Int?,
    val idTail: String? = null,
    val pairable: Boolean = false,
    val rescue: Boolean = false,
    val connectable: Boolean,
    val known: Boolean = false,
) {
    val selectable get() = canSelectDevice(connectable, pairable, rescue, known)
}

internal fun canSelectDevice(connectable: Boolean, pairable: Boolean, rescue: Boolean, known: Boolean) =
    connectable && (pairable || rescue || known)

internal fun BleBondRecord.matchesScan(address: String, tail: String?): Boolean =
    lastAddress.equals(address, ignoreCase = true) && (tail == null || deviceId.endsWith(tail, ignoreCase = true))

internal class DiagnosticInbox {
    private val dropped = AtomicLong()
    val packets = Channel<Pair<Boolean, ByteArray>>(256, BufferOverflow.DROP_OLDEST) {
        dropped.incrementAndGet()
    }
    val lost get() = dropped.get()
}

internal class BleLiveStream(private val consume: (Boolean, ByteArray) -> Unit) {
    val failure = CompletableDeferred<Throwable>()
    @Volatile var uartBytes = 0L
        private set
    @Volatile var logBytes = 0L
        private set
    private var ended = false

    @Synchronized fun deliver(bmc: Boolean, bytes: ByteArray) {
        if (ended || failure.isCompleted) return
        try {
            consume(bmc, bytes.copyOf())
            if (bmc) logBytes += bytes.size else uartBytes += bytes.size
        } catch (error: Exception) { failure.complete(error) }
    }
    @Synchronized fun end(cause: Throwable? = null) {
        ended = true
        if (cause != null) failure.complete(cause)
    }
}

internal class UartLossMonitor(private val initialLost: Long, received: Long) {
    private var lastChecked = received
    private var lastSeen = received
    private var busyTicks = 0
    private var reported = initialLost

    suspend fun poll(received: Long, readLost: suspend () -> Long?): Long? {
        val newBytes = received - lastSeen
        lastSeen = received
        // At 500 kbaud, notifications can starve the ATT response. A timed-out
        // status request closes the whole link, including the terminal.
        if (newBytes > 32 * 1024) {
            busyTicks = 0
            return null
        }
        // Skip short echoes. Check after a pause or every four moderate ticks.
        if (received - lastChecked < 1024 || (newBytes > 0 && ++busyTicks < 4)) return null
        busyTicks = 0
        val lost = readLost() ?: return null
        lastChecked = received
        if (lost <= reported) return null
        reported = lost
        return lost - initialLost
    }
}

internal data class BleBootCounters(val uart: Long, val lost: Long, val log: Long) {
    companion object {
        fun parse(response: String): BleBootCounters {
            val fields = response.split(' ').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            fun count(name: String) = fields[name]?.toLongOrNull()?.takeIf { it >= 0 }
                ?: error("BMC 状态缺少计数 $name")
            return BleBootCounters(count("uart"), count("lost"), count("log"))
        }
    }

    fun checkDelivery(end: BleBootCounters, uartReceived: Long, logReceived: Long, hadUartHistory: Boolean) {
        check(end.uart >= uart && end.lost >= lost && end.log >= log) { "BMC 计数归零，启动采集不完整" }
        val missed = end.lost - lost
        val newUart = end.uart - uart
        val newLog = end.log - log
        if (missed > 0 && (uart == 0L || hadUartHistory || newUart > uartReceived)) {
            throw IOException("BMC 在采集窗口上报 UART 环形缓冲覆盖 $missed 字节，UART 新增 $newUart 字节，手机已收 $uartReceived 字节")
        }
        if (newUart > uartReceived || newLog > logReceived) {
            throw IOException("结束时仍有数据未送达：UART $uartReceived / $newUart 字节，BMC 日志 $logReceived / $newLog 字节")
        }
    }
}

internal suspend fun sendUartBytes(data: ByteArray, mtu: Int, send: suspend (ByteArray) -> Unit) {
    val block = minOf(244, mtu - 3)
    require(block > 0) { "UART 的 BLE MTU 无效" }
    var offset = 0
    while (offset < data.size) {
        val count = minOf(block, data.size - offset)
        send(data.copyOfRange(offset, offset + count))
        offset += count
    }
}

internal suspend fun <T> withBleNotifications(
    ids: List<UUID>,
    configure: suspend (UUID, Boolean) -> Unit,
    onCleanupFailure: () -> Unit,
    requestPriority: (Int) -> Boolean = { false },
    action: suspend () -> T,
): T {
    val attempted = mutableListOf<UUID>()
    // At 500 kbaud a 4 KiB UART buffer holds about 82 ms of output.
    // A priority request is advisory. Unsupported phones can still subscribe.
    val boosted = runCatching { requestPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }.getOrDefault(false)
    try {
        withContext(NonCancellable) {
            for (id in ids) {
                attempted += id
                configure(id, true)
            }
        }
        currentCoroutineContext().ensureActive()
        return action()
    } finally {
        withContext(NonCancellable) {
            val cleaned = attempted.asReversed().map { runCatching { configure(it, false) }.isSuccess }.all { it }
            if (boosted) runCatching { requestPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
            if (!cleaned) onCleanupFailure()
        }
    }
}

@SuppressLint("MissingPermission")
internal suspend fun scanBmcs(context: Context): List<NearbyBmc> {
    val manager = context.getSystemService(BluetoothManager::class.java)
    val scanner = manager.adapter?.bluetoothLeScanner
        ?: error("请先开启手机蓝牙")
    val found = ConcurrentHashMap<String, NearbyBmc>()
    val failure = CompletableDeferred<Unit>()
    val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val adv = BleCrypto.parseManufacturerData(result.scanRecord?.getManufacturerSpecificData(BLE_ADV_COMPANY_ID))
            val fallbackName = adv?.let { "EPASS-${it.idTail.uppercase()}" } ?: "ePass"
            found[result.device.address] = NearbyBmc(
                device = result.device,
                label = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() } ?: fallbackName,
                rssi = result.rssi,
                connectable = result.isConnectable,
                idTail = adv?.idTail,
                pairable = adv?.pairable == true,
                rescue = adv?.rescue == true,
            )
        }
        override fun onScanFailed(errorCode: Int) { failure.completeExceptionally(IOException("蓝牙扫描失败 ($errorCode)")) }
    }
    val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceId)).build()
    val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
    scanner.startScan(listOf(filter), settings, callback)
    try {
        withTimeoutOrNull(5000) { failure.await() }
    } finally { scanner.stopScan(callback) }
    return found.values.sortedByDescending { it.rssi }.withKnownDevices(context)
}

internal suspend fun List<NearbyBmc>.withKnownDevices(context: Context) =
    withContext(Dispatchers.IO) {
        val bonds = AndroidKeyStoreBleBondStore(context).knownDevices()
        map { target ->
            target.copy(known = bonds.any { it.matchesScan(target.device.address, target.idTail) })
        }
    }

// The selected device owns the Wi-Fi lease across several independent GATT connections.
@SuppressLint("MissingPermission")
internal class NextBle(private val onDisconnect: (NextBle) -> Unit) {
    @Volatile private var active: BleLink? = null
    private lateinit var management: BluetoothDevice
    internal val managementDevice get() = management
    private fun link() = checkNotNull(active) { "正在切换蓝牙连接，请稍后重试" }
    private fun newManagement() = BleLink { lost -> if (active === lost) onDisconnect(this) }
    val hello get() = active?.hello

    suspend fun connect(
        context: Context, device: BluetoothDevice, qrTicket: ByteArray?, expectedDeviceId: String?,
        onNcCode: (String) -> Unit, onRescueWait: () -> Unit,
        resumeOnly: Boolean = false,
    ) {
        management = device
        val initial = newManagement()
        active = initial
        initial.connect(context, device, qrTicket = qrTicket, expectedDeviceId = expectedDeviceId, resumeOnly = resumeOnly,
            onNcCode = onNcCode, onRescueWait = onRescueWait)
    }

    fun close() {
        val previous = active
        active = null
        previous?.close()
    }

    private suspend fun restore(context: Context, id: String) {
        var restored = newManagement()
        try {
            // An interrupted switch can leave the C3 waiting for the HID peer for up to 12 seconds.
            withTimeout(18000) {
                try {
                    restored.connect(context, management, expectedDeviceId = id, resumeOnly = true)
                } catch (failure: IOException) {
                    if (restored.hello != null) throw failure
                    delay(350)
                    restored = newManagement()
                    restored.connect(context, management, expectedDeviceId = id, resumeOnly = true)
                }
                restored.command("display-hid restore")
            }
            active = restored
        } catch (e: Exception) {
            restored.close()
            onDisconnect(this)
            throw IOException("未能恢复蓝牙管理连接，请重新选择设备", e)
        }
    }

    suspend fun castInput(context: Context, message: (String) -> Unit) {
        val original = link()
        val id = requireNotNull(original.hello).id
        val address = castAddress(id)
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        val device = if (Build.VERSION.SDK_INT >= 33)
            adapter.getRemoteLeDevice(address, BluetoothDevice.ADDRESS_TYPE_PUBLIC)
        else adapter.getRemoteDevice(address)
        check(device.address != management.address) { "请先更新设备的 BMC 固件" }
        val lost = CompletableDeferred<Unit>()
        val input = BleLink { lost.complete(Unit) }
        message("正在切换投屏键鼠…")
        var switched = false
        try {
            withContext(NonCancellable) {
                original.prepareCast()
                switched = true
                close()
            }
            withTimeout(11000) { input.connect(context, device, expectedDeviceId = id, resumeOnly = true) }
            active = input
            runCastInput(input::command, input::pairInputDevice, lost, message)
        } finally {
            if (switched) withContext(NonCancellable) {
                active = null
                if (!lost.isCompleted && input.hello != null)
                    runCatching { withTimeout(1000) { input.command("display-hid off") } }
                input.close()
                restore(context, id)
            }
        }
    }

    suspend fun command(request: String) = link().command(request)
    suspend fun readFiles(request: ByteArray) = link().readFiles(request)
    suspend fun otaStatus() = link().otaStatus()
    suspend fun sendOtaFrame(frame: ByteArray) = link().sendOtaFrame(frame)
    suspend fun monitor(onLoss: (Long) -> Unit, consume: (Boolean, ByteArray) -> Unit) = link().monitor(onLoss, consume)
    suspend fun monitorUart(ready: () -> Unit, onOverrun: (Long) -> Unit, consume: (ByteArray) -> Unit) =
        link().monitorUart(ready, onOverrun, consume)
    suspend fun writeUart(data: ByteArray) = link().writeUart(data)
    suspend fun captureBoot(onChunk: (Boolean, ByteArray) -> Unit, onArmed: () -> Unit, finish: Deferred<Unit>) =
        link().captureBoot(onChunk, onArmed, finish)
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private class BleLink(private val onDisconnect: (BleLink) -> Unit) {
    private data class Event(val kind: String, val status: Int, val value: ByteArray = byteArrayOf())
    private val events = Channel<Event>(32)
    private val authEvents = Channel<ByteArray>(16)
    private val mutex = Mutex()
    private val subscriptions = Mutex()
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var diagnostics: Channel<Pair<Boolean, ByteArray>>? = null
    @Volatile private var live: BleLiveStream? = null
    @Volatile private var terminal: BleLiveStream? = null
    @Volatile private var cipher: BleSessionCipher? = null
    @Volatile var hello: BleHello? = null
        private set
    private lateinit var service: BluetoothGattService
    @Volatile private var mtu = 23
    private fun record(event: Event) {
        val queued = events.trySend(event)
        if (!queued.isSuccess && !queued.isClosed) {
            val failure = IOException("GATT 管理回调队列已满，请重新连接")
            events.close(failure)
            live?.end(failure)
            diagnostics?.close(failure)
        }
    }
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                record(Event("connect", status))
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                events.close(IOException("蓝牙连接已断开 ($status)"))
                authEvents.close(IOException("蓝牙连接已断开 ($status)"))
                diagnostics?.close(IOException("蓝牙诊断连接已断开"))
                live?.end(IOException("蓝牙已断开，已保留收到的部分数据"))
                g.close()
                onDisconnect(this@BleLink)
            }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { record(Event("services", status)) }
        override fun onMtuChanged(g: BluetoothGatt, value: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = value
            record(Event("mtu", status))
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            record(Event("read-" + c.uuid, status, c.value?.clone() ?: byteArrayOf()))
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            record(Event("read-" + c.uuid, status, value.clone()))
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            record(Event("write-" + c.uuid, status))
        }
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            record(Event("notify-" + descriptor.characteristic.uuid, status))
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { notify(c, it) }
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            notify(c, value)
        }
        private fun notify(c: BluetoothGattCharacteristic, data: ByteArray) {
            if (c.uuid == authId) {
                authEvents.trySend(data.copyOf())
                return
            }
            if (c.uuid != uartId && c.uuid != logId) return
            val activeCipher = cipher ?: return
            val cid = chrIdFor(c.uuid)
            val plain = try {
                activeCipher.openS2c(cid, data, allowCachedRepeat = false)
            } catch (e: IOException) {
                live?.end(e)
                diagnostics?.close(e)
                return
            }
            val bmc = c.uuid == logId
            val sink = live
            if (sink != null) sink.deliver(bmc, plain)
            else diagnostics?.trySend(bmc to plain)
        }
    }

    private suspend fun event(kind: String): ByteArray {
        val item = withTimeout(13000) {
            var item = events.receive()
            while (item.kind != kind && item.kind == "mtu") item = events.receive()
            item
        }
        check(item.kind == kind && item.status == BluetoothGatt.GATT_SUCCESS) { "GATT $kind 失败 (${item.status})" }
        return item.value
    }

    suspend fun connect(
        context: Context,
        device: BluetoothDevice,
        bondStore: BleBondStore = AndroidKeyStoreBleBondStore(context),
        qrTicket: ByteArray? = null,
        expectedDeviceId: String? = null,
        clientName: String = Build.MODEL ?: "Android",
        onNcCode: (String) -> Unit = {},
        onRescueWait: () -> Unit = {},
        resumeOnly: Boolean = false,
    ) {
        try {
            val g = device.connectGatt(context.applicationContext, false, callback, BluetoothDevice.TRANSPORT_LE)
                ?: error("无法建立蓝牙连接")
            gatt = g
            event("connect")
            check(g.discoverServices()) { "无法发现蓝牙服务" }
            event("services")
            service = g.getService(serviceId) ?: error("设备没有 Next BMC 服务")
            check(service.getCharacteristic(controlId) != null) { "设备缺少 BMC 管理特征" }
            check(service.getCharacteristic(authId) != null) { "设备固件不支持加密配对特征 (0x0a)" }
            if (g.requestMtu(247)) event("mtu")
            check(mtu >= 128) { "BLE MTU ($mtu) 小于最小要求 128" }
            authenticate(device.address, bondStore, qrTicket, expectedDeviceId, clientName, onNcCode, onRescueWait, resumeOnly)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    private suspend fun authenticate(
        address: String,
        bondStore: BleBondStore,
        qrTicket: ByteArray?,
        expectedDeviceId: String?,
        clientName: String,
        onNcCode: (String) -> Unit,
        onRescueWait: () -> Unit,
        resumeOnly: Boolean,
    ) {
        subscribe(authId, true)
        suspend fun exchangeAuth(payload: ByteArray): ByteArray {
            while (authEvents.tryReceive().isSuccess) {}
            rawWrite(authId, payload)
            return withTimeoutOrNull(12000) { authEvents.receive() } ?: rawRead(authId)
        }
        suspend fun awaitStatus(): ByteArray {
            return withTimeoutOrNull(1500) { authEvents.receive() } ?: rawRead(authId)
        }
        try {
            // 复用系统 HID 链路时，直接读取会拿到上个管理会话的最后一条回复。
            val info = BleHello.parse(exchangeAuth(byteArrayOf(BleAuthOp.HELLO.toByte(), 1)))
            if (expectedDeviceId != null && !info.id.equals(expectedDeviceId, ignoreCase = true)) {
                throw IOException("连接的设备标识 (${info.id}) 与目标不匹配 ($expectedDeviceId)")
            }
            hello = info
            if (resumeOnly) {
                val record = requireNotNull(bondStore.get(info.id)) { "管理器绑定已失效，请重新配对" }
                cipher = BleHandshake.resume(info, record, ::exchangeAuth)
                return
            }
            suspend fun savePair(record: BleBondRecord) {
                try {
                    withContext(Dispatchers.IO) { bondStore.put(record) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException("手机未能保存蓝牙绑定，通行证可能已配对。请检查存储空间后重新配对", e)
                }
            }
            if (qrTicket != null) {
                // A fresh scan can replace an unreadable record after verifying the full device ID.
                val prev = try { bondStore.get(info.id)?.bondId } catch (e: BondReadException) {
                    if (expectedDeviceId == null) throw e
                    null
                }
                val (c, rec) = BleHandshake.pair(
                    info, BlePairMode.QR, ticket = qrTicket, prevBondId = prev,
                    clientName = clientName, address = address,
                    exchange = ::exchangeAuth, awaitStatus = ::awaitStatus,
                )
                savePair(rec)
                cipher = c
                return
            }
            var bond = bondStore.get(info.id)
            if (bond != null) {
                try {
                    val resumed = BleHandshake.resume(info, bond, ::exchangeAuth)
                    val updated = bond.copy(alias = info.alias, defaultName = info.defaultName, lastAddress = address)
                    if (updated != bond) {
                        try {
                            withContext(Dispatchers.IO) { bondStore.put(updated) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            throw IOException("手机未能更新蓝牙绑定，请检查存储空间后重试", e)
                        }
                    }
                    cipher = resumed
                    return
                } catch (e: BleAuthException) {
                    if (e.code == BleAuthErr.UNKNOWN_BOND) {
                        bondStore.delete(info.id)
                        bond = null
                    } else throw e
                }
            }
            val mode = when {
                info.rescue -> BlePairMode.RESCUE
                info.pairable -> BlePairMode.NC
                else -> throw IOException("设备尚未配对。请在通行证上选择「设置 → 连接与设备 → 蓝牙与设备 → 配对新设备」，再扫码或从列表中选择设备。")
            }
            val (c, rec) = withTimeout(35000) {
                BleHandshake.pair(
                    info, mode, prevBondId = null, clientName = clientName, address = address,
                    exchange = ::exchangeAuth, awaitStatus = ::awaitStatus,
                    onNcCode = onNcCode, onRescueWait = onRescueWait,
                )
            }
            savePair(rec)
            cipher = c
        } finally {
            runCatching { subscribe(authId, false) }
        }
    }

    fun close() {
        val g = gatt
        gatt = null
        cipher = null
        events.close(IOException("蓝牙连接已关闭"))
        authEvents.close(IOException("蓝牙连接已关闭"))
        diagnostics?.close(IOException("蓝牙诊断连接已关闭"))
        live?.end(IOException("蓝牙连接已关闭，已保留收到的部分数据"))
        g?.disconnect()
        g?.close()
    }

    private suspend fun rawRead(id: UUID): ByteArray {
        val c = service.getCharacteristic(id) ?: error("设备不支持此功能")
        check(gatt?.readCharacteristic(c) == true) { "无法发起 GATT 读取" }
        return event("read-" + id)
    }

    private suspend fun rawWrite(id: UUID, value: ByteArray) {
        val c = service.getCharacteristic(id) ?: error("设备不支持此功能")
        val g = gatt ?: error("蓝牙连接已断开")
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = value
            g.writeCharacteristic(c)
        }
        check(ok) { "无法发起 GATT 写入" }
        event("write-" + id)
    }

    private suspend fun read(id: UUID): ByteArray {
        val raw = rawRead(id)
        val cid = chrIdFor(id)
        if (cid == 0) return raw
        val activeCipher = cipher ?: error("BLE 会话尚未认证")
        return activeCipher.openS2c(cid, raw, allowCachedRepeat = cid == 4)
    }

    private suspend fun write(id: UUID, value: ByteArray) {
        val cid = chrIdFor(id)
        val wire = if (cid != 0) {
            val activeCipher = cipher ?: error("BLE 会话尚未认证")
            activeCipher.sealC2s(cid, value)
        } else value
        rawWrite(id, wire)
    }

    private suspend fun <T> operation(block: suspend () -> T): T = mutex.withLock {
        try { block() }
        catch (failure: CancellationException) {
            // A late callback from a timed-out ATT request cannot be correlated with its successor.
            close()
            onDisconnect(this)
            throw failure
        }
    }

    suspend fun command(request: String): String = operation { commandLocked(request) }

    suspend fun prepareCast() = ownSubscriptions {
        check(command("display-hid prepare") == "switch") { "设备未确认投屏会话" }
    }

    suspend fun pairInputDevice() {
        val device = requireNotNull(gatt).device
        if (device.bondState == BluetoothDevice.BOND_BONDED) return
        check(device.bondState == BluetoothDevice.BOND_BONDING || device.createBond()) { "无法发起蓝牙键鼠配对" }
        repeat(120) {
            delay(250)
            if (device.bondState == BluetoothDevice.BOND_BONDED) return
            check(it < 4 || device.bondState != BluetoothDevice.BOND_NONE) { "蓝牙键鼠配对已取消" }
        }
        error("蓝牙键鼠配对超时")
    }

    private suspend fun commandLocked(request: String): String {
        val plainMax = minOf(BLE_MAX_PLAINTEXT, mtu - 23)
        require(request.encodeToByteArray().size <= plainMax) { "蓝牙 MTU 无法容纳该命令" }
        write(controlId, request.encodeToByteArray())
        return withTimeout(15000) {
            var reply = read(controlId).decodeToString()
            while (reply.startsWith("BUSY ")) {
                delay(80)
                reply = read(controlId).decodeToString()
            }
            check(reply.startsWith("OK ")) {
                if (request.startsWith("wifi-")) "设备拒绝 Wi-Fi 命令" else reply.take(200)
            }
            reply.removePrefix("OK ").trim()
        }
    }

    suspend fun otaStatus(): ByteArray = operation { read(statusId) }

    suspend fun readFiles(request: ByteArray): ByteArray = mutex.withLock {
        check(service.getCharacteristic(filesInId) != null && service.getCharacteristic(filesOutId) != null) {
            "此 BMC 固件未提供蓝牙文件浏览"
        }
        // 页面切换可以取消排队的读取；已发起的 ATT 回调必须在让出 GATT 前消费。
        withContext(NonCancellable) {
            try {
                val effectiveMtu = minOf(mtu - BLE_AEAD_OVERHEAD, BLE_MAX_PLAINTEXT + 3)
                exchangeBleFile(request, effectiveMtu, { write(filesInId, it) }, { write(filesOutId, it) }, { read(filesOutId) })
            } catch (e: TimeoutCancellationException) {
                close()
                onDisconnect(this@BleLink)
                throw IOException("蓝牙文件请求超时，请重新连接", e)
            }
        }
    }

    private suspend fun subscribe(id: UUID, enabled: Boolean) {
        val g = gatt ?: error("蓝牙已断开")
        val c = service.getCharacteristic(id) ?: error("设备缺少诊断特征")
        val desc = c.getDescriptor(cccdId) ?: error("设备缺少通知配置")
        if (enabled) check(g.setCharacteristicNotification(c, true)) { "Android 未能接收诊断通知" }
        val bytes = if (enabled) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        try {
            val ok = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(desc, bytes) == BluetoothStatusCodes.SUCCESS
            else { desc.value = bytes; g.writeDescriptor(desc) }
            check(ok) { "无法写入诊断通知配置" }
            event("notify-" + id)
        } finally {
            if (!enabled) g.setCharacteristicNotification(c, false)
        }
    }

    private suspend fun <T> ownSubscriptions(block: suspend () -> T): T {
        check(subscriptions.tryLock()) { "已有蓝牙诊断、UART 终端或启动采集在使用通知通道" }
        try { return block() } finally { subscriptions.unlock() }
    }

    suspend fun monitor(onLoss: (Long) -> Unit, consume: (Boolean, ByteArray) -> Unit) =
        ownSubscriptions { monitorLocked(onLoss, consume) }

    private suspend fun monitorLocked(onLoss: (Long) -> Unit, consume: (Boolean, ByteArray) -> Unit) = mutex.withLock {
        val queue = DiagnosticInbox()
        val inbox = queue.packets
        diagnostics = inbox
        val enabled = mutableListOf<UUID>()
        try {
            withContext(NonCancellable) {
                for (id in listOf(logId, uartId)) {
                    enabled += id
                    subscribe(id, true)
                }
            }
            while (true) {
                val bmc = java.io.ByteArrayOutputStream()
                val uart = java.io.ByteArrayOutputStream()
                fun add(packet: Pair<Boolean, ByteArray>) {
                    (if (packet.first) bmc else uart).write(packet.second)
                }
                add(inbox.receive())
                delay(90)
                for (i in 0 until 64) add(inbox.tryReceive().getOrNull() ?: break)
                onLoss(queue.lost)
                if (bmc.size() > 0) consume(true, bmc.toByteArray())
                if (uart.size() > 0) consume(false, uart.toByteArray())
            }
        } finally {
            diagnostics = null
            inbox.close()
            withContext(NonCancellable) {
                val clean = enabled.asReversed().map { runCatching { subscribe(it, false) }.isSuccess }.all { it }
                if (!clean) { close(); onDisconnect(this@BleLink) }
            }
        }
    }

    private suspend fun <T> withLiveStream(
        ids: List<UUID>, stream: BleLiveStream, configure: suspend (UUID, Boolean) -> Unit, action: suspend () -> T,
    ): T {
        live = stream
        try {
            return withBleNotifications(ids, configure, { close(); onDisconnect(this) },
                requestPriority = { gatt?.requestConnectionPriority(it) == true }, action = action)
        } finally {
            stream.end()
            live = null
        }
    }

    suspend fun captureBoot(onChunk: (Boolean, ByteArray) -> Unit, onArmed: () -> Unit, finish: Deferred<Unit>): Unit =
        ownSubscriptions {
            check(mutex.tryLock()) { "蓝牙正在处理其他请求，请稍后采集" }
            val stream = BleLiveStream(onChunk)
            try {
                if (finish.isCompleted) return@ownSubscriptions
                val verifyAfterUnsubscribe = withLiveStream<(() -> Unit)?>(listOf(logId, uartId), stream, ::subscribe) {
                    // Give send_history a chance to account for a stale cursor before sampling lost.
                    var last = stream.uartBytes
                    for (i in 0 until 10) {
                        delay(100)
                        val now = stream.uartBytes
                        if (now == last || finish.isCompleted) break
                        last = now
                    }
                    val startUart = stream.uartBytes
                    val startLog = stream.logBytes
                    val baseline = BleBootCounters.parse(commandLocked("status"))
                    if (stream.failure.isCompleted) throw stream.failure.await()
                    if (finish.isCompleted) return@withLiveStream null
                    onArmed()
                    currentCoroutineContext().ensureActive()
                    if (finish.isCompleted) return@withLiveStream null
                    commandLocked("reset")
                    select {
                        stream.failure.onAwait { throw it }
                        finish.onAwait {}
                    }
                    val end = BleBootCounters.parse(commandLocked("status"))
                    // The device snapshots the totals before its last notification has necessarily reached Android.
                    for (i in 0 until 60) {
                        if (stream.failure.isCompleted) throw stream.failure.await()
                        if (stream.uartBytes - startUart >= end.uart - baseline.uart &&
                            stream.logBytes - startLog >= end.log - baseline.log) break
                        delay(50)
                    }
                    { baseline.checkDelivery(end, stream.uartBytes - startUart, stream.logBytes - startLog, startUart > 0) }
                }
                if (stream.failure.isCompleted) throw stream.failure.await()
                if (verifyAfterUnsubscribe != null) verifyAfterUnsubscribe()
            } finally { mutex.unlock() }
        }

    private suspend fun uartLost(): Long? = try {
        // Finish an in-flight ATT request before unsubscribing when the user leaves.
        BleBootCounters.parse(withContext(NonCancellable) { command("status") }).lost
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IllegalStateException) {
        null // Older firmware may not expose counters.
    }

    suspend fun monitorUart(ready: () -> Unit, onOverrun: (Long) -> Unit, consume: (ByteArray) -> Unit): Unit = ownSubscriptions {
        val stream = BleLiveStream { bmc, bytes -> if (!bmc) consume(bytes) }
        withLiveStream(listOf(uartId), stream, { id, enable -> mutex.withLock { subscribe(id, enable) } }) {
            // Let the BMC advance stale history before measuring this session.
            delay(100)
            val monitor = uartLost()?.let { UartLossMonitor(it, stream.uartBytes) }
            currentCoroutineContext().ensureActive()
            if (stream.failure.isCompleted) throw stream.failure.await()
            terminal = stream
            try {
                coroutineScope {
                    if (monitor != null) launch {
                        while (isActive) {
                            delay(1000)
                            monitor.poll(stream.uartBytes, ::uartLost)?.let(onOverrun)
                        }
                    }
                    ready()
                    throw stream.failure.await()
                }
            } finally { terminal = null }
        }
    }

    suspend fun writeUart(data: ByteArray) {
        val session = terminal ?: error("请先打开 APP UART 终端")
        operation {
            val effectiveMtu = minOf(mtu - BLE_AEAD_OVERHEAD, BLE_MAX_PLAINTEXT + 3)
            sendUartBytes(data, effectiveMtu) { chunk ->
                check(terminal === session && !session.failure.isCompleted) { "UART 会话已结束" }
                write(uartWriteId, chunk)
            }
        }
    }

    suspend fun sendOtaFrame(frame: ByteArray) = operation {
        val block = minOf(BLE_MAX_PLAINTEXT, mtu - 23) - 4
        require(block > 0 && frame.size == 2052)
        var pos = 0
        while (pos < frame.size) {
            val length = minOf(block, frame.size - pos)
            val fragment = ByteArray(4 + length)
            for (i in 0..3) fragment[i] = (pos ushr (i * 8)).toByte()
            frame.copyInto(fragment, 4, pos, pos + length)
            write(uploadId, fragment)
            pos += length
        }
    }
}
