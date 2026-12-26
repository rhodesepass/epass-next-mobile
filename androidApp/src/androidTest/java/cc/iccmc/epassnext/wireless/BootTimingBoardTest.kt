package cc.iccmc.epassnext.wireless

import android.util.Log
import android.net.Uri
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cc.iccmc.epassnext.manager.MainActivity
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

class BootTimingBoardTest {
    @Test fun installForBootTest() {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("bootAction")
        assumeTrue(mode in setOf("update-bmc", "update-bundle"))
        val id = requireNotNull(args.getString("epassAddress")).replace(":", "").lowercase()
        val build = requireNotNull(args.getString("epassVersion"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, if (mode == "update-bmc") "boot-test.bin" else "boot-test.zip")
        check(deviceIdPattern.matches(id) && file.length() in 1..(64L shl 20))
        check(file.readBytes().sha256() == args.getString("bootImageSha256"))
        val manager = NextWireless
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            try {
                runBlocking(Dispatchers.Main) {
                    val target = scanBmcs(context).single { it.known && it.idTail.equals(id.takeLast(4), true) }
                    check(target.connectable && !target.rescue)
                    manager.connect(context, target)
                    withTimeout(45000) { while (manager.busy) delay(100) }
                    val device = checkNotNull(manager.identity) { manager.pairing.message }
                    val board = BmcBoard.read(device)
                    check(board.id == id && board.version == build && board.layout == BmcLayout.NEW && !board.bridge)
                    check(!manager.migrationPending && !manager.firmwarePending)
                    checkMigrationConditions(manager::command)
                    check(readyForMigration(manager.command("power-status")))
                    if (mode == "update-bmc") manager.ota(context, OtaTarget.BMC, Uri.fromFile(file), true)
                    else manager.installRelease(context, device, null, Uri.fromFile(file), false, DEFAULT_REPOSITORY)
                    var last = ""
                    while (manager.busy) {
                        val line = manager.firmware.message + manager.progress?.let {
                            " ${it.target} ${it.received}/${it.total} durable=${it.durable}"
                        }.orEmpty()
                        if (last != line) Log.i("BootOta", line)
                        last = line
                        delay(750)
                    }
                    Log.i("BootOta", manager.firmware.message)
                    if (mode == "update-bmc") {
                        check(manager.reboot == "ota-reboot") { manager.firmware.message }
                        manager.bootUpdated()
                        while (manager.busy) delay(100)
                        Log.i("BootOta", manager.firmware.message)
                        check(!manager.firmwarePending) { manager.firmware.message }
                    } else check(!manager.firmwarePending && manager.firmware.message.startsWith("固件已提交")) {
                        manager.firmware.message
                    }
                }
            } finally {
                scenario.onActivity { manager.disconnect() }
            }
        }
    }

    @Test fun timedBoot() {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("bootAction")
        assumeTrue(mode in setOf("capture", "status", "rescue-bridge", "boot", "fel", "history"))
        val id = requireNotNull(args.getString("epassAddress")).replace(":", "").lowercase()
        val build = requireNotNull(args.getString("epassVersion"))
        val name = requireNotNull(args.getString("sample"))
        require(deviceIdPattern.matches(id) && name.matches(Regex("[a-zA-Z0-9_-]{1,48}")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val out = File(context.cacheDir, "timed-boot")
        out.mkdirs()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            val peer = NextBle {}
            try {
                runBlocking {
                    val target = scanBmcs(context).single { it.known && it.idTail.equals(id.takeLast(4), true) }
                    peer.connect(context, target.device, null, id, {}, {}, resumeOnly = true)
                    val board = BmcBoard.read(JSONObject(peer.command("device-info")))
                    check(board.id == id && board.version == build && board.layout == BmcLayout.NEW && !board.bridge)
                    fun log(s: String) = Log.i("BootTiming", "$name $s")
                    log("version=${board.version} slot=${board.slot} rescue=${target.rescue}")
                    val ota = peer.command("ota-status")
                    log(ota)
                    log(peer.command("power-status"))
                    if (mode == "history") {
                        log(peer.command("status"))
                        peer.command("log-replay")
                        peer.command("uart-replay")
                        val uartLog = ByteArrayOutputStream()
                        val bmcLog = ByteArrayOutputStream()
                        withTimeoutOrNull(3800) {
                            peer.monitor({ log("lost=$it") }) { bmc, data ->
                                (if (bmc) bmcLog else uartLog).write(data)
                            }
                        }
                        File(out, "$name.uart").writeBytes(uartLog.toByteArray())
                        File(out, "$name.bmc").writeBytes(bmcLog.toByteArray())
                        return@runBlocking
                    }
                    if (mode == "status") return@runBlocking
                    check(listOf("pending=0", "bmc_staged=0", "bmc_committed=0", "guard_error=0").all { it in ota.split(" ") })
                    if (mode != "capture") {
                        log(peer.command(requireNotNull(mode)))
                        delay(3500)
                        return@runBlocking
                    }
                    check(!target.rescue && readyForMigration(peer.command("power-status")))
                    val uart = ByteArrayOutputStream()
                    val bmc = ByteArrayOutputStream()
                    val done = CompletableDeferred<Unit>()
                    val trace = File(out, "$name.trace")
                    val tracing = args.getString("spiTrace") == "yes"
                    if (tracing) log(peer.command("trace-on"))
                    try {
                        val capture = launch {
                            peer.captureBoot({ isBmc, data -> (if (isBmc) bmc else uart).write(data) },
                                { uart.reset(); bmc.reset(); log("reset") }, done)
                        }
                        delay(16500)
                        done.complete(Unit)
                        capture.join()
                        log(peer.command("status"))
                        log(peer.command("power-status"))
                        if (tracing) trace.bufferedWriter().use { file ->
                            for (i in 0 until 256 step 8) {
                                val rows = peer.command("trace $i").trim()
                                if (rows == "end") break
                                file.appendLine(rows)
                            }
                        }
                    } finally {
                        File(out, "$name.uart").writeBytes(uart.toByteArray())
                        File(out, "$name.bmc").writeBytes(bmc.toByteArray())
                        if (tracing) peer.command("trace-off")
                    }
                    check(uart.toString("UTF-8").contains("FALCON backlight us="))
                }
            } finally {
                peer.close()
            }
        }
    }
}
