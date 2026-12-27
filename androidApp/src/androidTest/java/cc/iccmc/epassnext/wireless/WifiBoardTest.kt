package cc.iccmc.epassnext.wireless

import android.bluetooth.BluetoothManager
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cc.iccmc.epassnext.manager.MainActivity
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.util.UUID
import kotlin.random.Random

class WifiBoardTest {
    @Test fun sharedNetwork() {
        val args = InstrumentationRegistry.getArguments()
        val address = args.getString("epassAddress")
        val policy = args.getString("epassNetworkTest")
        assumeTrue(!address.isNullOrBlank() && policy in listOf("reuse", "keep", "take"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
                NextWireless.connect(activity, NearbyBmc(adapter.getRemoteDevice(address!!), "ePass", null, connectable = true))
            }
            try {
                runBlocking(Dispatchers.Main) {
                    withTimeout(30000) { while (NextWireless.busy) delay(100) }
                    check(NextWireless.identity != null) { NextWireless.pairing.message }
                    suspend fun status() = JSONObject(NextWireless.command("wifi-status"))
                    val before = status()
                    check(before.optBoolean("local") && before.optString("state") == "ready")
                    val token = before.getString("token")
                    val context = InstrumentationRegistry.getInstrumentation().targetContext
                    val access = runCatching {
                        NextWireless.withManagementWifi(context, dedicated = policy != "reuse") { http ->
                            val current = status()
                            check(current.getString("mode") == if (policy == "reuse") before.getString("mode") else "ap")
                            check(current.optBoolean("local") == (policy == "reuse"))
                            check((current.getString("token") == token) == (policy == "reuse"))
                            withContext(Dispatchers.IO) { check(http.capabilities().getInt("protocol") == 1) }
                        }
                    }
                    if (policy == "keep") check(access.exceptionOrNull()?.message == "已保留通行证当前的网络连接")
                    else access.getOrThrow()
                    val after = withTimeout(30000) {
                        var info = status()
                        while (!info.optBoolean("local") || info.optString("state") != "ready") {
                            delay(250)
                            info = status()
                        }
                        info
                    }
                    check(before.getString("mode") == after.getString("mode"))
                    check((after.getString("token") == token) == (policy != "take"))
                }
            } finally { scenario.onActivity { NextWireless.disconnect() } }
        }
    }

    @Test fun roundTrip() {
        val address = InstrumentationRegistry.getArguments().getString("epassAddress")
        assumeTrue(!address.isNullOrBlank())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val adapter = activity.getSystemService(BluetoothManager::class.java).adapter
                NextWireless.connect(activity, NearbyBmc(adapter.getRemoteDevice(address!!), "ePass", null, connectable = true))
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) {
                        withTimeout(30000) { while (NextWireless.busy) delay(100) }
                        check(NextWireless.identity != null) { NextWireless.pairing.message }
                    }
                    val context = InstrumentationRegistry.getInstrumentation().targetContext
                    NextWireless.withManagementWifi(context) { http ->
                        withContext(Dispatchers.IO) {
                            val caps = http.capabilities()
                            val frame = caps.getInt("files_burst_size")
                            val count = caps.getInt("files_batch")
                            fun batch(body: ByteArray, limit: Int) = http.request("POST", "/v1/files/batch", body, limit)
                            val data = Random.nextBytes(1048576)
                            val path = "/tmp/epass-" + UUID.randomUUID()
                            val start = SystemClock.elapsedRealtime()
                            http.files.writeAtomic(path, data.copyOf(65536))
                            try {
                                Log.i("WifiBoard", "atomic 65536 verifiedMs=" + (SystemClock.elapsedRealtime() - start))
                                check(http.files.readFile(path, data.size).contentEquals(data.copyOf(65536)))
                            } finally { http.files.remove(path) }
                            val begin = SystemClock.elapsedRealtime()
                            var created = false
                            try {
                                http.files.writeStagedFile(path, data.size.toLong(), frame, count, ::batch,
                                    { offset, n -> data.copyOfRange(offset.toInt(), offset.toInt() + n) },
                                    { _, _ -> created = true }, verifyReadback = false)
                                val middle = SystemClock.elapsedRealtime()
                                var pos = 0
                                http.files.readPackageFile(path, data.size.toLong(), frame, count, ::batch) { chunk ->
                                    check(chunk.contentEquals(data.copyOfRange(pos, pos + chunk.size)))
                                    pos += chunk.size
                                }
                                check(pos == data.size)
                                val end = SystemClock.elapsedRealtime()
                                Log.i("WifiBoard", "bytes=$pos uploadMs=${middle-begin} downloadMs=${end-middle}")
                            } finally { if (created) http.files.remove(path) }
                            verifyUploadRecovery(http)
                        }
                    }
                }
            } finally { scenario.onActivity { NextWireless.disconnect() } }
        }
    }

    private suspend fun verifyUploadRecovery(http: ManagementHttp) {
        val peer = requireNotNull(NextWireless.identity)
        val path = "/tmp/epass-" + UUID.randomUUID()
        val original = "OLD".encodeToByteArray()
        val replacement = "NEW".encodeToByteArray()
        val payload = "PUT".encodeToByteArray()
        var replaceAfterReadback = true
        var replaceBeforeCommit = false
        var renames = 0
        var writes = 0
        // Forward every frame to epnfiles. Only the timing of the competing
        // write and the loss of the successful rename reply are simulated.
        val client = WirelessFiles { frame ->
            if (frame[6].toInt() == 21 && replaceBeforeCommit) {
                replaceBeforeCommit = false
                http.files.writeAtomic(path, original)
            }
            val reply = http.request("POST", "/v1/files", frame)
            when (frame[6].toInt()) {
                2 -> if (replaceAfterReadback) {
                    replaceAfterReadback = false
                    http.files.writeAtomic(path, replacement)
                }
                3 -> writes++
                21 -> if ((12..15).all { reply[it].toInt() == 0 }) {
                    renames++
                    check(http.files.readFile(path, payload.size).contentEquals(payload))
                    throw SocketTimeoutException("Simulated lost rename reply")
                }
            }
            reply
        }
        suspend fun upload() {
            val target = withBleFiles(peer) { files ->
                val upload = files.beginDeviceUpload(path)
                try {
                    files.confirmDeviceUpload(upload)
                } catch (e: Exception) {
                    upload.handle.discard()
                    throw e
                }
            }
            client.uploadDeviceFile(target, payload.size.toLong(), http.files, { offset, count ->
                payload.copyOfRange(offset.toInt(), offset.toInt() + count)
            }) { _, _ -> }
        }

        http.files.writeAtomic(path, original)
        try {
            val conflict = runCatching { upload() }.exceptionOrNull()
            check(conflict is IllegalStateException && conflict.message?.contains("目标已变化") == true) { "$conflict" }
            check(!replaceAfterReadback && writes == 1 && renames == 0)
            check(http.files.readFile(path, replacement.size).contentEquals(replacement))
            replaceBeforeCommit = true
            val late = runCatching { upload() }.exceptionOrNull()
            check(late is IllegalStateException && late.message?.contains("目标已变化") == true) { "$late" }
            check(!replaceBeforeCommit && writes == 2 && renames == 0)
            check(http.files.readFile(path, original.size).contentEquals(original))
            upload()
            check(writes == 3 && renames == 1)
            upload()
            check(writes == 3 && renames == 1)
            check(http.files.readFile(path, payload.size).contentEquals(payload))
            Log.i("WifiBoard", "upload conflict preserved, lost reply verified, retry skipped")
        } finally {
            http.files.remove(path)
        }
    }
}
