package cc.iccmc.epassnext.wireless

import android.util.Log
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cc.iccmc.epassnext.manager.MainActivity
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.URI

class BmcMigrationBoardTest {
    private fun report(text: String) {
        Log.i("LayoutBoard", text)
    }

    @Test fun exercise() {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("layoutAction")
        assumeTrue(mode in setOf("probe", "start", "resume"))
        val address = requireNotNull(args.getString("epassAddress")).uppercase()
        val id = address.replace(":", "").lowercase()
        require(deviceIdPattern.matches(id))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "layout-board-test")
        val store = MigrationStore(context.noBackupFilesDir, id)
        val link = NextWireless
        suspend fun connect(): BmcBoard {
            val target = scanBmcs(context).singleOrNull { it.known && it.idTail.equals(id.takeLast(4), true) }
                ?: error("No matching advertisement")
            report("RSSI=${target.rssi} known=${target.known} connectable=${target.connectable} rescue=${target.rescue}")
            require(target.connectable && target.known && !target.rescue)
            link.connect(context, target)
            withTimeout(45000) { while (link.busy) delay(100) }
            val board = BmcBoard.read(checkNotNull(link.identity) { link.pairing.message })
            check(board.id == id && board.platform == "srgncity" && board.layout != BmcLayout.UNKNOWN)
            report("BLE ${board.version} ${board.layout} slot=${board.slot} bridge=${board.bridge} pending=${store.active}")
            return board
        }
        suspend fun verify(board: BmcBoard) {
            val firmware = readBleCatalog(requireNotNull(link.identity)).getJSONObject("firmware")
            report("catalog bmc=${firmware.optString("bmc_version")} system=${firmware.optString("rootfs")}")
            check(firmware.getString("bmc_version") == board.version)
            link.withManagementWifi(context) { wifi ->
                withContext(Dispatchers.IO) {
                    val data = JSONObject(wifi.request("GET", "/v1/bmc/firmware").decodeToString())
                    report("HTTP $data")
                    board.checkWifi(data)
                    report("logo " + wifi.getLogo())
                }
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            try {
                runBlocking(Dispatchers.Main) {
                    var board = connect()
                    report("OTA " + link.command("ota-status"))
                    report("unread=" + JSONObject(link.command("ble-pass-status")).getInt("unread"))
                    report("charger " + link.command("charger-status"))
                    report("ready=" + readyForMigration(link.command("power-status")))
                    if (mode == "probe") {
                        verify(board)
                        return@runBlocking
                    }
                    // Only replace the download transport. Pin both input manifests before any write.
                    val manifest = File(directory, "manifest.json").readBytes()
                    val migration = File(directory, "v2.json").readBytes()
                    require(manifest.sha256() == args.getString("releaseManifestSha256"))
                    require(migration.sha256() == args.getString("migrationManifestSha256"))
                    val repo = parseRepository(URI(DEFAULT_REPOSITORY), manifest.decodeToString())
                    val release = repo.firmware.single()
                    val bridge = MigrationBridge.parse(migration.decodeToString())
                    if (mode == "start") {
                        check(!store.active && !board.bridge)
                        check(board.route(release.bmcArtifact?.kind, true) == FirmwareRoute.MIGRATE)
                        val catalog = readBleCatalog(requireNotNull(link.identity))
                        check(repo.versionsFor(catalog, board, official = true).latest == release)
                        checkMigrationConditions(link::command)
                        withContext(Dispatchers.IO) {
                            store.prepare(board, release, catalog, migration.decodeToString(),
                                download = { artifact, out, _ ->
                                    val file = File(directory, artifact.source.path.substringAfterLast('/'))
                                    require(file.length() == artifact.bytes)
                                    file.copyTo(out)
                                    require(out.readBytes().sha256() == artifact.hash)
                                    report("verified ${artifact.bytes} bytes")
                                }, progress = {})
                        }
                        link.disconnect()
                        delay(1500)
                        board = connect()
                    }
                    check(link.migrationPending && store.active)
                    val state = store.state()
                    check(state.owner == board.id && state.bridge == bridge.version && state.finalVersion == release.bmc)
                    report("start ${state.phase} ${state.next(board)}")
                    link.resumeMigration(context, requireNotNull(link.identity))
                    var last = ""
                    while (link.busy) {
                        val progress = link.progress?.let { "${it.target} ${it.received}/${it.total} durable=${it.durable}" }
                        val current = link.identity?.let { BmcBoard.read(it) }
                        val line = "${current?.layout} ${current?.slot} ${current?.bridge} ${link.firmware.message} ${progress.orEmpty()}"
                        if (last != line) report(line)
                        last = line
                        delay(500)
                    }
                    report("end ${link.firmware.message} pending=${store.active}")
                    check(!store.active && !link.migrationPending) { link.firmware.message }
                    val result = BmcBoard.read(requireNotNull(link.identity))
                    check(result.id == id && result.layout == BmcLayout.NEW && !result.bridge && result.version == release.bmc)
                    verify(result)
                    report("verified final device")
                }
            } finally {
                scenario.onActivity { link.disconnect() }
            }
        }
    }
}
