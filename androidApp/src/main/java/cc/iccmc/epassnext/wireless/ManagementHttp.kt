package cc.iccmc.epassnext.wireless

import android.content.Context
import android.app.Activity
import android.net.*
import android.net.wifi.WifiNetworkSpecifier
import android.system.ErrnoException
import android.system.OsConstants
import cc.iccmc.epass.cast.CastLauncher
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.Inet4Address
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

internal class WifiRoute(val network: Network?, val lost: Deferred<Unit>, private val release: () -> Unit) : Closeable {
    private val released = AtomicBoolean()
    val systemDefault get() = network == null
    override fun close() { if (released.compareAndSet(false, true)) release() }
}

internal fun systemRoute(context: Context): WifiRoute {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val original = cm.activeNetwork ?: error("手机当前没有可用网络")
    val lost = CompletableDeferred<Unit>()
    val observer = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { if (network != original) lost.complete(Unit) }
        override fun onLost(network: Network) { if (network == original) lost.complete(Unit) }
    }
    cm.registerDefaultNetworkCallback(observer)
    return WifiRoute(null, lost) { runCatching { cm.unregisterNetworkCallback(observer) } }
}

private class DeviceHttpException(val status: Int) :
    IOException(when (status) {
        401 -> "Wi-Fi 管理令牌无效或已失效，请重新获取"
        403 -> "此会话没有管理权限，请使用管理令牌"
        else -> "设备 HTTP $status"
    })

internal fun interruptedResponse(error: IOException) = generateSequence<Throwable>(error) { it.cause }.any {
    val message = it.message.orEmpty()
    it is EOFException || it is SocketException && listOf("reset", "broken pipe", "aborted").any { term -> message.contains(term, true) } ||
        it is IOException && message.contains("unexpected end of stream", true)
}

private fun transientCapabilityFailure(error: IOException): Boolean {
    val causes = generateSequence<Throwable>(error) { it.cause }
    if (causes.any {
        val message = it.message.orEmpty()
        it is DeviceHttpException || it is SecurityException ||
            it is ErrnoException && (it.errno == OsConstants.EPERM || it.errno == OsConstants.EACCES) ||
            message.contains("EPERM", true) || message.contains("EACCES", true) ||
            message.contains("permission denied", true) || message.contains("operation not permitted", true)
    }) return false
    // 单独的 Failed to connect 没有给出原因，不能据此认定是瞬时故障。
    return interruptedResponse(error) || causes.any {
        val message = it.message.orEmpty()
        it is SocketTimeoutException ||
            it is ErrnoException && (it.errno == OsConstants.ETIMEDOUT || it.errno == OsConstants.ECONNRESET) ||
            it is SocketException && (message.contains("ETIMEDOUT", true) || message.contains("timed out", true))
    }
}

private fun capabilityFailure(systemDefault: Boolean, error: IOException, previous: List<IOException>): IOException {
    val last = if (!systemDefault && socketBindingDenied(error)) {
        // 外层可能改用通过设备验证的系统路由，保留原路由被拒绝的原因。
        Logger.getLogger("ManagementHttp").log(Level.WARNING, "设备 Wi-Fi 绑定被拒绝", error)
        IOException("Android 拒绝将管理连接绑定到设备 Wi-Fi。请检查 VPN 的局域网访问设置或网络管理策略（EPERM）。", error)
    } else error
    if (previous.isEmpty()) return last
    val reason = last.message?.takeIf { it.isNotBlank() } ?: last.javaClass.simpleName
    return IOException("查询设备管理能力失败（已尝试 ${previous.size + 1} 次）。\n$reason", last).apply {
        previous.forEach { addSuppressed(it) }
    }
}

// 热点刚就绪时只探测管理能力。每轮直达 requestOnce，避免叠加普通读取的即时重试。
private inline fun readCapabilitiesWithRetry(
    systemDefault: Boolean,
    checkPeer: () -> Unit,
    pause: (Long) -> Unit,
    read: () -> JSONObject,
): JSONObject {
    val failures = mutableListOf<IOException>()
    val backoff = longArrayOf(300, 600, 1200)
    while (true) {
        checkPeer()
        try {
            return read()
        } catch (e: IOException) {
            val wait = backoff.getOrNull(failures.size)
            if (wait == null || !transientCapabilityFailure(e)) throw capabilityFailure(systemDefault, e, failures)
            failures.add(e)
            Logger.getLogger("ManagementHttp").log(Level.WARNING, "第 ${failures.size} 次查询设备管理能力失败，${wait} ms 后重试", e)
            pause(wait)
        } catch (e: IllegalStateException) {
            // 例如响应超限。保留原有错误类型，取消时不修改协程的异常。
            if (e !is CancellationException) failures.forEach { e.addSuppressed(it) }
            throw e
        }
    }
}

internal suspend fun probeCapabilities(
    systemDefault: Boolean,
    checkPeer: () -> Unit,
    read: suspend () -> JSONObject,
): JSONObject = readCapabilitiesWithRetry(systemDefault, {
    currentCoroutineContext().ensureActive()
    checkPeer()
}, { delay(it) }) { read() }

internal fun replayableRead(method: String, path: String, data: ByteArray?): Boolean {
    if (method == "GET") return data == null && path in setOf("/v1/capabilities", "/v1/boot-logo", "/v1/status")
    if (method != "POST" || data == null || path !in setOf("/v1/files", "/v1/files/batch")) return false
    val frame = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    fun op(offset: Int, length: Int): Int {
        if (length < 32 || offset > data.size - length || frame.getInt(offset) != 0x31534645 ||
            frame.getShort(offset + 4).toInt() != 1) return -1
        return frame.getShort(offset + 6).toInt()
    }
    // 12、13 查询内容寻址的目录与缩略图缓存，两者不会修改干员文件。
    if (path == "/v1/files") return op(0, data.size) in setOf(1, 2, 4, 9, 12, 13, 14)
    if (data.size < 2) return false
    val count = frame.getShort(0).toInt() and 0xffff
    var offset = 2 + count * 2
    if (count !in 1..16 || offset > data.size) return false
    repeat(count) {
        val length = frame.getShort(2 + it * 2).toInt() and 0xffff
        if (op(offset, length) != 2) return false
        offset += length
    }
    return offset == data.size
}

internal suspend fun routeToDevice(context: Context, mode: String, ssid: String, password: String, ip: String): WifiRoute {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val peer = InetAddresses.parseNumericAddress(ip)
    val lost = CompletableDeferred<Unit>()
    if (mode == "sta") {
        // 双 Wi-Fi 手机的主网络默认路由也能匹配目标地址，优先选到设备的直连网段。
        val network = (listOfNotNull(cm.activeNetwork) + cm.allNetworks)
            .distinct().mapNotNull { candidate ->
                val caps = cm.getNetworkCapabilities(candidate) ?: return@mapNotNull null
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
                val prefix = cm.getLinkProperties(candidate)?.routes?.filter { it.matches(peer) }
                    ?.maxOfOrNull { it.destination.prefixLength } ?: return@mapNotNull null
                candidate to prefix
            }
            .maxByOrNull { it.second }?.first
            ?: error("请先让手机连接设备所在的 Wi-Fi")
        val observer = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(n: Network) { if (n == network) lost.complete(Unit) }
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        cm.registerNetworkCallback(request, observer)
        return WifiRoute(network, lost) { runCatching { cm.unregisterNetworkCallback(observer) } }
    }
    require(mode == "ap")
    val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(password).build()
    val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
    val selected = CompletableDeferred<Network>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        private var candidate: Network? = null
        private var hasRoute = false
        private var isWifi = false
        private var blocked: Boolean? = null

        private fun ready(network: Network) {
            if (candidate != network || !isWifi || !hasRoute) return
            if (blocked == false) selected.complete(network)
            if (blocked == true) selected.completeExceptionally(IOException("Android 已阻止此应用访问设备热点，请检查 VPN 或系统网络策略"))
        }
        override fun onAvailable(network: Network) {
            candidate = network; hasRoute = false; isWifi = false; blocked = null
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network != candidate) return
            isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            ready(network)
        }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            if (network != candidate) return
            hasRoute = properties.linkAddresses.any { it.address is Inet4Address } && properties.routes.any { it.matches(peer) }
            ready(network)
        }
        override fun onBlockedStatusChanged(network: Network, value: Boolean) {
            if (network != candidate) return
            blocked = value
            ready(network)
        }
        override fun onLost(network: Network) {
            if (candidate != network) return
            lost.complete(Unit)
            selected.completeExceptionally(IOException("设备热点连接已断开"))
        }
        override fun onUnavailable() { selected.completeExceptionally(IOException("未能加入 ePass 热点")) }
    }
    cm.requestNetwork(request, callback, 90000)
    val release = { runCatching { cm.unregisterNetworkCallback(callback) }; Unit }
    return try { WifiRoute(withTimeout(95000) { selected.await() }, lost, release = release) }
    catch (t: Throwable) { release(); throw t }
}

internal fun managementOrigin(input: String): URI {
    val invalid = "请输入设备的私有 IPv4 地址，可指定 HTTP 端口"
    try {
        val address = input.trim()
        val base = URI(if ("://" in address) address else "http://$address")
        val ip = base.host?.split('.')?.mapNotNull { part ->
            part.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 0..255 }
        }.orEmpty()
        require(base.scheme == "http" && base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null &&
            base.rawPath.orEmpty() in setOf("", "/") && ip.size == 4 && ip.joinToString(".") == base.host &&
            (base.port == -1 || base.port in 1..65535) && !base.rawAuthority.endsWith(':') &&
            (ip[0] == 10 || ip[0] == 172 && ip[1] in 16..31 || ip[0] == 192 && ip[1] == 168))
        return URI("http", null, base.host, base.port, null, null, null)
    } catch (_: Exception) { throw IllegalArgumentException(invalid) }
}

class ManagementHttp internal constructor(
    origin: String,
    private val token: String,
    private val route: WifiRoute,
    private val openConnection: (URL) -> HttpURLConnection,
) : Closeable {
    // Keep the primary constructor binary-compatible with already built test APKs.
    internal constructor(origin: String, token: String, route: WifiRoute) : this(
        origin, token, route,
        { url ->
            (if (route.systemDefault) url.openConnection(java.net.Proxy.NO_PROXY)
            else requireNotNull(route.network).openConnection(url, java.net.Proxy.NO_PROXY)) as HttpURLConnection
        },
    )
    private val base = managementOrigin(origin)
    private val firstCapabilityQuery = AtomicBoolean(true)
    private var closed = false
    private val requests = mutableSetOf<HttpURLConnection>()
    internal val available get() = synchronized(requests) { !closed && !route.lost.isCompleted }
    // C3 HTTPD 仅有两个 socket，第三条连接会按 LRU 踢掉前面的会话。
    private val wire = ReentrantLock(true)
    init {
        require(token.matches(Regex("[0-9a-fA-F]{32}"))) { "管理令牌应为 32 位十六进制" }
    }

    internal val transferWindow by lazy {
        val caps = capabilities()
        val count = caps.optInt("files_batch", 1).coerceIn(1, 16)
        val frame = if (count == 1) 1948 else caps.optInt("files_burst_size", 1948).coerceIn(1948, 7168)
        frame to count
    }

    internal fun fileService(
        owner: CoroutineContext = EmptyCoroutineContext,
        checkSession: () -> Unit,
    ): WirelessFiles = sessionFiles(owner, checkSession, batch = {
        val (frame, count) = transferWindow
        WirelessFiles.Batch(frame, count) { body, limit ->
            request("POST", "/v1/files/batch", body, limit)
        }
    }) { _, frame ->
        request("POST", "/v1/files", frame)
    }

    val files = fileService {}
    internal suspend fun clockCommand(command: String): String = withContext(Dispatchers.IO) {
        val result = request("POST", "/v1/control", command.encodeToByteArray()).decodeToString().trim()
        check(result.startsWith("OK ")) { "设备未确认校时请求" }
        result.removePrefix("OK ")
    }
    private fun parseCapabilities(response: ByteArray): JSONObject {
        return try { JSONObject(response.decodeToString()) }
        catch (_: org.json.JSONException) { throw IOException("设备返回了无效的管理能力数据") }
    }

    private fun probeOnce(): JSONObject = wire.withLock {
        // 探测只读小响应，避免连续超时沿用文件传输的 65 秒等待。
        parseCapabilities(requestOnce("GET", "/v1/capabilities", null, 8192, connectTimeout = 3000, readTimeout = 3000))
    }

    fun capabilities(): JSONObject {
        // 直接建立会话的同步调用方也可能用此方法发出首个请求。
        if (firstCapabilityQuery.getAndSet(false))
            return readCapabilitiesWithRetry(route.systemDefault, {}, Thread::sleep, ::probeOnce)
        return parseCapabilities(request("GET", "/v1/capabilities"))
    }

    internal suspend fun confirmAccess(checkPeer: () -> Unit = {}): JSONObject {
        firstCapabilityQuery.set(false)
        return probeCapabilities(route.systemDefault, checkPeer) { withContext(Dispatchers.IO) { probeOnce() } }
    }

    fun getLogo(): String = request("GET", "/v1/boot-logo").decodeToString()
    fun putLogo(gzip: ByteArray): String {
        require(gzip.size in 1..65536) { "开机图压缩后须在 64 KiB 内" }
        return request("PUT", "/v1/boot-logo", gzip).decodeToString()
    }
    fun resetLogo(): String = request("DELETE", "/v1/boot-logo").decodeToString()
    internal fun launchManagedCast(activity: Activity, session: CastLauncher.ManagedSession) {
        check(available) { "投屏所用的设备连接已关闭" }
        CastLauncher.openManaged(activity, base.toString(), token, route.network, session)
    }
    override fun close() {
        val old = synchronized(requests) {
            if (closed) return
            closed = true
            requests.toList()
        }
        old.forEach { it.disconnect() }
        route.close()
    }

    internal fun request(method: String, path: String, bytes: ByteArray? = null, responseLimit: Int = 8192): ByteArray =
        wire.withLock {
            try {
                requestOnce(method, path, bytes, responseLimit)
            } catch (e: IOException) {
                if (!interruptedResponse(e) || !replayableRead(method, path, bytes)) throw e
                requestOnce(method, path, bytes, responseLimit)
            }
        }

    private fun requestOnce(method: String, path: String, bytes: ByteArray?, responseLimit: Int,
                            connectTimeout: Int = 7000, readTimeout: Int = 65000): ByteArray {
        synchronized(requests) { check(!closed) { "该设备的 Wi-Fi 管理会话已关闭" } }
        val url = base.resolve(path).toURL()
        check(!route.lost.isCompleted) { "网络已切换，请重新连接设备" }
        val conn = openConnection(url)
        synchronized(requests) {
            check(!closed) { "该设备的 Wi-Fi 管理会话已关闭" }
            requests.add(conn)
        }
        try {
            conn.connectTimeout = connectTimeout
            conn.readTimeout = readTimeout
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.requestMethod = method
            conn.setRequestProperty("Authorization", "Bearer $token")
            if (bytes != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", if (path == "/v1/control") "text/plain" else "application/octet-stream")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            if (code == -1) throw EOFException("设备在返回 HTTP 状态前关闭了连接")
            if (code !in 200..299) throw DeviceHttpException(code)
            return conn.inputStream.use { stream ->
                val body = ByteArrayOutputStream()
                val buf = ByteArray(2048)
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    check(body.size() + n <= responseLimit) { "设备返回的管理数据过长" }
                    body.write(buf, 0, n)
                }
                val length = conn.contentLengthLong
                if (length >= 0 && length != body.size().toLong()) throw EOFException("设备 HTTP 回复不完整")
                body.toByteArray()
            }
        } finally {
            synchronized(requests) { requests.remove(conn) }
            conn.disconnect()
        }
    }
}

internal class AndroidOtaLink(
    private val wifi: ManagementHttp?, private val ble: NextBle?,
    override val bmcSlotSize: Int = LEGACY_BMC_SLOT_SIZE,
) : OtaLink {
    private suspend fun http(method: String, path: String, body: ByteArray? = null) =
        withContext(Dispatchers.IO) { requireNotNull(wifi).request(method, path, body) }

    private suspend fun control(value: String): String {
        if (wifi == null) return requireNotNull(ble).command(value)
        val response = http("POST", "/v1/control", value.encodeToByteArray()).decodeToString()
        check(response.startsWith("OK ")) { "设备未确认 OTA 控制命令" }
        return response.removePrefix("OK ").trim()
    }

    override suspend fun command(value: String) {
        control(value)
    }

    override suspend fun startBmc() = "combine=1" in control("ota-bmc").split(' ')

    override suspend fun bmcStaged(): Boolean {
        val (staged, committed) = if (wifi != null) {
            val info = JSONObject(http("GET", "/v1/bmc/firmware").decodeToString())
            (info.opt("staged") as? Boolean) to (info.opt("committed") as? Boolean)
        } else {
            val fields = requireNotNull(ble).command("ota-status").split(' ')
            fun flag(name: String) = when (fields.singleOrNull { it.startsWith("$name=") }) {
                "$name=0" -> false
                "$name=1" -> true
                else -> null
            }
            flag("bmc_staged") to flag("bmc_committed")
        }
        check(staged != null && committed != null) { "设备未返回有效的 BMC 暂存状态" }
        check(!committed) { "BMC 已提交，请先重启并核对版本" }
        return staged
    }

    private suspend fun state() = OtaAck.parse(if (wifi != null) http("GET", "/v1/status") else requireNotNull(ble).otaStatus())
    override suspend fun waitStage(stage: Int) {
        withTimeout(90000) { while (state().stage != stage) delay(150) }
    }

    override suspend fun batchSize(target: OtaTarget): Int {
        if (wifi == null || target !in setOf(OtaTarget.BOOT, OtaTarget.ROOTFS, OtaTarget.OPENSBI)) return 1
        return withContext(Dispatchers.IO) { wifi.capabilities().optInt("ota_fast_batch", 1).coerceIn(1, 128) }
    }

    override suspend fun send(frames: List<ByteArray>): OtaAck {
        if (wifi != null) {
            return sendOtaBatch(frames, transmit = { pending ->
                val bytes = ByteArray(pending.size * 2052)
                pending.forEachIndexed { i, frame -> frame.copyInto(bytes, i * 2052) }
                try { OtaAck.parse(http("POST", "/v1/channels/ota", bytes)) }
                catch (e: IOException) {
                    if (e is DeviceHttpException && e.status != 504) throw e
                    delay(250)
                    null
                }
            }, status = { state() })
        }
        val frame = frames.single()
        val header = java.nio.ByteBuffer.wrap(frame).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val session = header.getInt(8).toLong() and 0xffffffffL
        val sequence = header.getInt(12)
        requireNotNull(ble).sendOtaFrame(frame)
        return withTimeout(90000) {
            var ack = state()
            while (ack.session != session || ack.sequence < sequence) {
                delay(70)
                ack = state()
            }
            ack
        }
    }
}
