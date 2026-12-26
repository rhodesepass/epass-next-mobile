package cc.iccmc.epassnext.wireless

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

internal const val TEST_OWNER = "112233445566"
internal const val TEST_BRIDGE_VERSION = "test-migration"
internal const val TEST_FINAL_VERSION = "test-normal"

internal fun taggedImage(bridge: Boolean, size: Int = 512): ByteArray = bmcImage(size).apply {
    (if (bridge) "EPN-MIG2" else "EPN-LAY2").encodeToByteArray().copyInto(this, 288)
    (if (bridge) TEST_BRIDGE_VERSION else TEST_FINAL_VERSION).encodeToByteArray().copyInto(this, 48)
}

internal fun testMigrationManifest(bridge: ByteArray) = """{"schema":1,"platform":"srgncity","from":1,"to":2,
    "versions":["test-old"],"bridge":{"path":"bmc-migrate-v2.bin","bytes":${bridge.size},
    "sha256":"${bridge.sha256()}","version":"$TEST_BRIDGE_VERSION"}}"""

class BmcMigrationTest {
    private val oldIdentity = """{"device_id":"$TEST_OWNER","platform":"srgncity","model":"arbitrary","bmc_version":"test-old"}"""
    private val before = BmcBoard.read(JSONObject(oldIdentity))
    private val old = before.copy(layout = BmcLayout.OLD, slot = "ota_1")
    private val bridge = old.copy(version = TEST_BRIDGE_VERSION, bridge = true)
    private val migrated = bridge.copy(layout = BmcLayout.NEW, slot = "ota_0")
    private val normal = migrated.copy(version = TEST_FINAL_VERSION, bridge = false)
    private val initial = MigrationState(TEST_OWNER, TEST_BRIDGE_VERSION, TEST_FINAL_VERSION)

    @Test fun aVersionOrModelNeverProvesFlashGeometry() {
        assertEquals(BmcLayout.UNREPORTED, before.layout)
        val data = JSONObject(oldIdentity).put("bmc_layout", 2).put("bmc_slot", "ota_0")
        assertEquals(BmcLayout.UNKNOWN, BmcBoard.read(data).layout)
        for (value in listOf(0, LEGACY_BMC_SLOT_SIZE, BMC_SLOT_SIZE.toString(), BMC_SLOT_SIZE + 1)) {
            assertEquals(BmcLayout.UNKNOWN, BmcBoard.read(data.put("bmc_slot_size", value)).layout)
        }
        assertEquals(BmcLayout.NEW, BmcBoard.read(data.put("bmc_slot_size", BMC_SLOT_SIZE)).layout)
        assertEquals(BmcLayout.UNKNOWN, BmcBoard.read(data.put("bmc_layout", 0)).layout)
        assertEquals(BmcLayout.OLD, BmcBoard.read(data.put("bmc_layout", 1)
            .put("bmc_slot_size", LEGACY_BMC_SLOT_SIZE)).layout)
        assertEquals(BmcLayout.UNKNOWN, BmcBoard.read(data.put("bmc_slot", "factory")).layout)
    }

    @Test fun onlyOfficialNewBundlesCanUpgradeAnOldBoard() {
        for (board in listOf(before, old, bridge, migrated)) {
            assertEquals(FirmwareRoute.MIGRATE, board.route(BmcImageKind.NEW, true))
            assertEquals(FirmwareRoute.BLOCKED, board.route(BmcImageKind.NEW, false))
            assertEquals(FirmwareRoute.BLOCKED, board.route(BmcImageKind.BRIDGE, true))
        }
        assertEquals(FirmwareRoute.DIRECT, normal.route(BmcImageKind.NEW, false))
        assertEquals(FirmwareRoute.DIRECT, old.route(BmcImageKind.OLD, false))
        assertEquals(FirmwareRoute.BLOCKED, normal.route(BmcImageKind.OLD, true))
        assertEquals(FirmwareRoute.BLOCKED, bridge.route(null, true))
        assertEquals(FirmwareRoute.BLOCKED, old.copy(layout = BmcLayout.UNKNOWN).route(BmcImageKind.NEW, true))
        assertEquals(BmcImageKind.BRIDGE, bmcImageKind(taggedImage(true)))
        assertEquals(BmcImageKind.OLD, bmcImageKind(bmcImage(288)))
        assertEquals(BmcImageKind.NEW, bmcImageKind(taggedImage(false, BMC_SLOT_SIZE)))
        assertThrows(IllegalArgumentException::class.java) { bmcImageKind(bmcImage(LEGACY_BMC_SLOT_SIZE + 1)) }
    }

    @Test fun conflictingHttpSlotOrIdentityPreventsWriting() {
        val reply = JSONObject().put("version", normal.version).put("project", "epass_bmc")
            .put("running_partition", normal.slot).put("boot_partition", normal.slot)
            .put("committed", false).put("bmc_layout", 2).put("bmc_slot_size", BMC_SLOT_SIZE)
            .put("bmc_migration", 0)
        normal.checkWifi(reply)
        for ((key, value) in mapOf("running_partition" to "ota_1", "boot_partition" to "ota_1",
            "committed" to true, "version" to "other", "project" to "other", "bmc_layout" to 1,
            "bmc_slot_size" to LEGACY_BMC_SLOT_SIZE, "bmc_migration" to 1)) {
            assertThrows(IllegalStateException::class.java) { normal.checkWifi(JSONObject(reply.toString()).put(key, value)) }
        }
        reply.remove("bmc_slot_size")
        assertThrows(IllegalStateException::class.java) { normal.checkWifi(reply) }
    }

    @Test fun bridgePathsStayOnTheOfficialOrigin() {
        val raw = testMigrationManifest(taggedImage(true))
        val manifest = MigrationBridge.parse(raw)
        assertEquals("https://epmanifest.iccmc.cc/eprv/migrations/bmc-migrate-v2.bin", manifest.artifact.source.toString())
        for (file in listOf("../x.bin", "a/b.bin", "//example.org/a.bin", "https://example.org/b.bin",
            "bad.bin?x=1", "%2e%2e%2fbad.bin", "a.zip")) {
            assertTrue(runCatching { MigrationBridge.parse(raw.replace("bmc-migrate-v2.bin", file)) }.isFailure)
        }
        for (bad in listOf(raw.replace("srgncity", "other"), raw.replace("\"schema\":1", "\"schema\":2"),
            raw.replace("\"from\":1", "\"from\":2"), raw.replace("\"to\":2", "\"to\":1"),
            raw.replace("\"bytes\":512", "\"bytes\":1572865"))) {
            assertTrue(runCatching { MigrationBridge.parse(bad) }.isFailure)
        }
    }

    @Test fun powerAndUnreadAndIncompleteOtaAreCheckedBeforeWriting() = runBlocking {
        val legacy = "pending=0 requested=0 stage=0 state=0 session=0 ack=0 consumed=0 durable=0 error=0 bmc_staged=0 bmc_committed=0"
        val modern = "$legacy repair=0 finished=0 guard_error=0"
        suspend fun validate(ota: String, charger: String = "pg=1 vbus=sdp", pass: String = "{\"unread\":0}") {
            checkMigrationConditions {
                when (it) {
                    "ota-status" -> ota
                    "ble-pass-status" -> pass
                    "charger-status" -> charger
                    else -> error("unexpected command $it")
                }
            }
        }
        validate(legacy)
        validate(modern)
        for (field in listOf("pending", "requested", "error", "bmc_staged", "bmc_committed", "repair", "guard_error")) {
            assertTrue(runCatching { validate(modern.replace("$field=0", "$field=1")) }.isFailure)
        }
        assertTrue(runCatching { validate("$legacy pending=0") }.isFailure)
        assertTrue(runCatching { validate("pending=0") }.isFailure)
        for (charger in listOf("pg=0 vbus=sdp", "pg=1 vbus=otg", "pg=1")) {
            assertTrue(runCatching { validate(legacy, charger) }.isFailure)
        }
        for (pass in listOf("{}", "{\"unread\":1}", "{\"unread\":\"0\"}"))
            assertTrue(runCatching { validate(legacy, pass = pass) }.isFailure)
        assertFalse(readyForMigration("state=0 armed=0 mainsys=1"))
        assertTrue(readyForMigration("state=1 armed=1 mainsys=1"))
    }

    @Test fun publishedBleRepliesAndLegacyFirmwareStatusRemainReadable() = runBlocking {
        val versions = listOf("br-74f38e8a3b6a", "br-6e872cc29bd8", "br-52d4cabfba11")
        val pass = """{"mode":"auto","configured":false,"enabled":false,"confirmed":false,
            "peer_id":"0000000000000000","rf":"off","unread":0,"rtc_records":0,
            "flash_records":0,"flash_pages":0,"pocket_s":0,"blocked":0}"""
        val charger = "verified=1 enabled=1 input_ma=500 charge_ma=480 voltage_mv=4208 pre_ma=60 " +
            "term_ma=60 vbus=dcp chg=fast pg=1 thermal=0 fault=0x00 latched=0x00"
        val ota = "pending=0 requested=0 stage=0 state=0 session=0 ack=0 consumed=0 durable=0 " +
            "error=0 bmc_staged=0 bmc_committed=0"
        val power = "epoch=123 state=1 armed=1 mainsys=1 boot_attempts=0 key_gpio=0 key_level=1 " +
            "key_stable=0 key_released=1 key_edges=0 bat_valid=1 bat_mv=3900 bat_filt_mv=3900 " +
            "bat_soc=70 bat_age_ms=1 bat_ttf_s=-1 bat_tte_s=-1 bat_est_ma=100 bat_load=1 " +
            "bat_adj_mv=0 sleep=awake sleep_error=0 wake=0 wake_pins=0x0 sleep_block=lifecycle_or_key"
        assertTrue(readyForMigration(power))
        for ((i, version) in versions.withIndex()) {
            val board = BmcBoard.read(JSONObject(oldIdentity).put("bmc_version", version))
            assertEquals(BmcLayout.UNREPORTED, board.layout)
            val http = JSONObject("""{"running_partition":"ota_1","boot_partition":"ota_1","version":"$version",
                "project":"epass_bmc","staged":false,"committed":false}""")
            if (i == 2) http.put("reboot_pending", false)
            board.checkWifi(http)
            checkMigrationConditions {
                when (it) {
                    "ota-status" -> if (i == 2) "$ota repair=0 finished=0 guard_error=0" else ota
                    "ble-pass-status" -> if (i == 2) JSONObject(pass).put("rf_target", "off")
                        .put("rf_scan", false).put("rf_adv", false).put("rf_scan_err", 0).put("rf_adv_err", 0)
                        .toString() else pass
                    "charger-status" -> charger
                    else -> error(it)
                }
            }
        }
    }

    @Test fun staleIdentityOrInterruptedSwitchCannotSendTheCommandAgain() = runBlocking {
        assertEquals(MigrationStep.BRIDGE, initial.next(before))
        assertEquals(MigrationStep.SWITCH, initial.next(bridge))
        assertEquals(MigrationStep.INSTALL, initial.next(migrated))
        assertThrows(IllegalStateException::class.java) { initial.next(bridge.copy(id = "000000000000")) }
        assertThrows(IllegalStateException::class.java) { initial.next(bridge.copy(version = "changed")) }
        for (result in listOf("restarting", "lost", "cancelled", "unknown")) {
            var stored = initial
            val calls = mutableListOf<String>()
            val run = runCatching {
                switchLayout(stored, { stored = it }) { cmd ->
                    assertEquals(MigrationPhase.SWITCH_SENT, stored.phase)
                    calls.add(cmd)
                    if (result == "lost") throw IOException("busy")
                    if (result == "cancelled") throw CancellationException("cancelled")
                    result
                }
            }
            assertEquals(result == "cancelled", run.isFailure)
            assertEquals(MigrationStep.CHECK_SWITCH, stored.next(bridge))
            assertEquals(MigrationStep.INSTALL, stored.next(migrated))
            assertTrue(runCatching { switchLayout(stored, { stored = it }) { calls.add(it); "restarting" } }.isFailure)
            assertEquals(listOf("layout-migrate $TEST_OWNER"), calls)
        }
        for (result in listOf("power_required", "sync_required", "busy", "logo_invalid", "unsupported")) {
            var stored = initial
            val refusal = runCatching { switchLayout(initial, { stored = it }) { result } }
            assertTrue(refusal.isFailure)
            if (result == "logo_invalid") {
                assertEquals(MIGRATION_LOGO, refusal.exceptionOrNull()?.message)
                assertTrue(MIGRATION_LOGO.contains("设备 → 开机 Logo → 恢复设备默认 Logo → 恢复默认"))
                assertTrue(MIGRATION_LOGO.contains("设备 → 系统更新 → 继续系统更新"))
            }
            if (result == "unsupported") assertThrows(IllegalStateException::class.java) { stored.next(bridge) }
            else assertEquals(MigrationStep.SWITCH, stored.next(bridge))
        }
        val end = initial.copy(phase = MigrationPhase.FINAL_COMMIT)
        assertEquals(MigrationStep.RESTART, end.next(migrated))
        assertEquals(MigrationStep.VERIFY, end.next(normal))
    }

    @Test fun interruptedSwitchRequiresFreshIdentityReadyIdleAndExplicitConfirmation() = runBlocking {
        var stored = initial.copy(phase = MigrationPhase.SWITCH_SENT)
        val calls = mutableListOf<String>()
        val ready = "state=1 armed=1 mainsys=1"
        suspend fun tryAgain(board: BmcBoard = bridge, active: Boolean = true, status: String = "idle",
                             confirmed: Boolean = true) = runCatching {
            calls.clear()
            retryIdleSwitch(stored, board, confirmed, { stored = it }) { cmd ->
                calls.add(cmd)
                when (cmd) {
                    "power-status" -> if (active) ready else "state=0 armed=0 mainsys=1"
                    "layout-status" -> if (status == "lost") throw IOException("idle") else status
                    "layout-migrate $TEST_OWNER" -> {
                        assertEquals(MigrationPhase.SWITCH_SENT, stored.phase)
                        throw IOException("no reply")
                    }
                    else -> error(cmd)
                }
            }
        }
        for (board in listOf(old, migrated, normal, bridge.copy(id = "000000000000"),
            bridge.copy(version = "other"), bridge.copy(layout = BmcLayout.UNKNOWN))) {
            assertTrue(tryAgain(board = board).isFailure)
            assertTrue(calls.isEmpty())
        }
        assertTrue(tryAgain(active = false).isFailure)
        assertEquals(listOf("power-status"), calls)
        for (status in listOf("pending", "error", "lost", "", "idle pending")) {
            assertTrue(tryAgain(status = status).isFailure)
            assertEquals(listOf("power-status", "layout-status"), calls)
        }
        assertEquals(MIGRATION_RETRY, tryAgain(confirmed = false).exceptionOrNull()?.message)
        assertEquals(listOf("power-status", "layout-status"), calls)
        assertTrue(tryAgain().isSuccess)
        assertEquals(listOf("power-status", "layout-status", "layout-migrate $TEST_OWNER"), calls)
        assertEquals(MigrationStep.CHECK_SWITCH, stored.next(bridge))
        assertTrue(tryAgain(confirmed = false).isFailure)
        assertFalse(calls.any { it.startsWith("layout-migrate") })
        assertEquals(MigrationStep.INSTALL, stored.next(migrated))
    }
}
