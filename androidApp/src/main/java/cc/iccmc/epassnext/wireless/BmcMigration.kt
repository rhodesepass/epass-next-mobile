package cc.iccmc.epassnext.wireless

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal const val MIGRATION_RECOVERY = "分区升级未完成。请在电脑网页端「工具 → 首次刷机」恢复，此操作会清空数据。"
internal const val MIGRATION_RECONNECT = "无法确认上次分区升级结果，请重新连接原通行证"
internal const val MIGRATION_SOURCE = "请切换到官方软件源后再升级 BMC 分区"
internal const val MIGRATION_SYNC = "请让通行证保持开机，等待擦身记录同步完成"
internal const val MIGRATION_POWER = "请将通行证接入外部电源后再继续"
internal const val MIGRATION_BUSY = "设备仍有待处理的更新，请先核对提交状态"
internal const val MIGRATION_UNAVAILABLE = "没有找到适用于此设备的官方过渡固件，请检查软件源或联系维护者"
internal const val MIGRATION_RETRY = "通行证仍在使用旧分区，未发现待执行的升级。请在手机端「设备 → 系统更新 → 继续系统更新」重新确认。"
internal const val MIGRATION_LOGO = "原开机 Logo 无法迁移。请在手机端「设备 → 开机 Logo → 恢复设备默认 Logo → 恢复默认」恢复默认图案，或更换开机图，再到「设备 → 系统更新 → 继续系统更新」重试。"
internal val migrationManifest: URI = URI(DEFAULT_REPOSITORY).resolve("migrations/v2.json")

private fun statusFields(value: String): Map<String, String> {
    val fields = mutableMapOf<String, String>()
    for (item in value.trim().split(' ')) {
        val key = item.substringBefore('=')
        val text = item.substringAfter('=', "")
        check(key.isNotBlank() && text.isNotBlank() && fields.put(key, text) == null) { MIGRATION_RECONNECT }
    }
    return fields
}

internal suspend fun checkMigrationConditions(query: suspend (String) -> String) {
    val ota = statusFields(query("ota-status"))
    val required = setOf("pending", "requested", "stage", "state", "session", "ack", "consumed",
        "durable", "error", "bmc_staged", "bmc_committed")
    check(ota.keys in listOf(required, required + setOf("repair", "finished"), required + setOf("repair", "finished", "guard_error")) &&
        ota.values.all { it.toUIntOrNull() != null } &&
        listOf("pending", "requested", "error", "bmc_staged", "bmc_committed").all { ota[it] == "0" } &&
        ota.getOrDefault("repair", "0") == "0" && ota.getOrDefault("guard_error", "0") == "0") { MIGRATION_BUSY }
    val pass = JSONObject(query("ble-pass-status"))
    check(pass.opt("unread") == 0) { MIGRATION_SYNC }
    val charger = statusFields(query("charger-status"))
    check(charger["pg"] == "1" && charger["vbus"] in listOf("sdp", "cdp", "dcp", "unk", "none")) {
        MIGRATION_POWER
    }
}

internal fun readyForMigration(status: String): Boolean = statusFields(status).let {
    it["armed"] == "1" && it["state"] == "1" && it["mainsys"] == "1"
}

internal data class MigrationBridge(
    val versions: Set<String>, val artifact: RepoArtifact, val version: String,
) {
    companion object {
        fun parse(raw: String): MigrationBridge {
            val doc = JSONObject(raw)
            require(doc.opt("schema") == 1 && doc.opt("from") == 1 && doc.opt("to") == 2 &&
                doc.opt("platform") == "srgncity") { INCOMPATIBLE_BMC }
            val versions = doc.getJSONArray("versions")
            val allowed = (0 until versions.length()).map { versions.get(it) as String }.toSet()
            val bridge = doc.getJSONObject("bridge")
            val name = bridge.get("path") as String
            val bytes = bridge.get("bytes") as? Int ?: error(INCOMPATIBLE_BMC)
            val hash = bridge.get("sha256") as String
            val version = bridge.get("version") as String
            val validVersion = Regex("[a-zA-Z0-9._+-]{1,31}")
            require(allowed.isNotEmpty() && allowed.size == versions.length() && allowed.all(validVersion::matches) &&
                version.matches(validVersion) && bytes in 296..LEGACY_BMC_SLOT_SIZE &&
                hash.matches(Regex("[0-9a-f]{64}")) && name.matches(Regex("[a-zA-Z0-9_-][a-zA-Z0-9._-]*[.]bin"))) {
                INCOMPATIBLE_BMC
            }
            return MigrationBridge(allowed, RepoArtifact(migrationManifest.resolve(name), bytes.toLong(), hash), version)
        }
    }
}

internal enum class MigrationPhase { PREPARED, BRIDGE_COMMIT, SWITCH_SENT, FINAL_COMMIT, UNSUPPORTED }
internal enum class MigrationStep { BRIDGE, RESTART, SWITCH, CHECK_SWITCH, INSTALL, VERIFY }

internal data class MigrationState(
    val owner: String, val bridge: String, val finalVersion: String,
    val phase: MigrationPhase = MigrationPhase.PREPARED, val boot: PendingBoot? = null,
) {
    fun next(board: BmcBoard): MigrationStep {
        check(board.id == owner && board.platform == "srgncity") { DEVICE_CHANGED }
        check(board.layout != BmcLayout.UNKNOWN) { LAYOUT_ERROR }
        if (board.bridge) {
            check(board.version == bridge) { MIGRATION_RECONNECT }
            if (board.layout == BmcLayout.NEW)
                return if (phase == MigrationPhase.FINAL_COMMIT) MigrationStep.RESTART else MigrationStep.INSTALL
            check(board.layout == BmcLayout.OLD) { LAYOUT_ERROR }
            return when (phase) {
                MigrationPhase.PREPARED, MigrationPhase.BRIDGE_COMMIT -> MigrationStep.SWITCH
                MigrationPhase.SWITCH_SENT -> MigrationStep.CHECK_SWITCH
                else -> error(MIGRATION_RECOVERY)
            }
        }
        if (board.layout == BmcLayout.NEW) {
            check(board.version == finalVersion) { MIGRATION_RECONNECT }
            return MigrationStep.VERIFY
        }
        return when (phase) {
            MigrationPhase.PREPARED -> MigrationStep.BRIDGE
            MigrationPhase.BRIDGE_COMMIT -> MigrationStep.RESTART
            else -> error(MIGRATION_RECOVERY)
        }
    }
}

// The journal is written before transmission. A reconnect alone is not
// permission to repeat a command whose delivery was uncertain.
internal suspend fun retryIdleSwitch(
    state: MigrationState, board: BmcBoard, manuallyConfirmed: Boolean,
    persist: (MigrationState) -> Unit, send: suspend (String) -> String,
) {
    check(state.next(board) == MigrationStep.CHECK_SWITCH) { MIGRATION_RECONNECT }
    check(readyForMigration(send("power-status"))) { MIGRATION_RECONNECT }
    val status = try { send("layout-status") }
    catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        throw IllegalStateException(MIGRATION_RECONNECT, e)
    }
    check(status == "idle") { MIGRATION_RECONNECT }
    check(manuallyConfirmed) { MIGRATION_RETRY }
    switchLayout(state.copy(phase = MigrationPhase.PREPARED), persist, send)
}

internal suspend fun switchLayout(
    state: MigrationState,
    persist: (MigrationState) -> Unit,
    send: suspend (String) -> String,
) {
    require(state.phase == MigrationPhase.PREPARED || state.phase == MigrationPhase.BRIDGE_COMMIT)
    persist(state.copy(phase = MigrationPhase.SWITCH_SENT, boot = null))
    val answer = try {
        send("layout-migrate ${state.owner}")
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        return
    }
    val message = when (answer) {
        "power_required" -> MIGRATION_POWER
        "sync_required" -> MIGRATION_SYNC
        "logo_invalid" -> MIGRATION_LOGO
        "busy" -> "设备正在执行其他操作，请稍后再试"
        "unsupported" -> MIGRATION_RECOVERY
        else -> return
    }
    val phase = if (answer == "unsupported") MigrationPhase.UNSUPPORTED else MigrationPhase.PREPARED
    persist(state.copy(phase = phase, boot = null))
    error(message)
}

internal class MigrationStore(base: File, private val owner: String) {
    init { require(deviceIdPattern.matches(owner)) }
    private val directory = File(base, "bmc-migration-v2/$owner")
    private val journal = File(directory, "pending.json")
    val active get() = journal.exists()
    val target get() = File(directory, "firmware.zip")
    private val bridge get() = File(directory, "bridge.bin")

    suspend fun prepare(
        board: BmcBoard, release: RepoVersion, catalog: JSONObject, manifest: String,
        download: suspend (RepoArtifact, File, (Int) -> Unit) -> Unit = { artifact, file, report ->
            artifact.downloadTo(file, report)
        },
        progress: (Int) -> Unit,
    ) {
        check(!active && board.id == owner && board.platform == "srgncity") { DEVICE_CHANGED }
        check(release.artifact.source.resolve(".") == URI(DEFAULT_REPOSITORY).resolve("firmware/") &&
            release.bmcArtifact?.kind == BmcImageKind.NEW && release.bmc.isNotBlank()) { MIGRATION_SOURCE }
        val migration = try { MigrationBridge.parse(manifest) }
        catch (e: Exception) { throw IllegalArgumentException(MIGRATION_UNAVAILABLE, e) }
        if (board.bridge) check(board.version == migration.version) { MIGRATION_RECONNECT }
        else check(board.layout in listOf(BmcLayout.OLD, BmcLayout.UNREPORTED) &&
            board.version in migration.versions) { MIGRATION_UNAVAILABLE }
        val device = catalog.packageDevice()
        require(device.platform == board.platform) { DEVICE_CHANGED }
        check(directory.mkdirs() || directory.isDirectory)
        try {
            download(release.artifact, target, progress)
            val bundle = ReleaseBundle(target, catalog)
            val images = bundle.allFirmware(release)
            check(images.any { it.target == OtaTarget.BMC && bmcImageKind(it.data) == BmcImageKind.NEW &&
                bmcVersion(it.data) == release.bmc }) { INCOMPATIBLE_BMC }
            if (!board.bridge) {
                download(migration.artifact, bridge) {}
                readBridge(migration.artifact.hash, migration.version)
            }
            val doc = JSONObject().put("owner", owner).put("bridge", migration.version)
                .put("sourceVersion", board.version).put("finalVersion", release.bmc)
                .put("targetHash", release.artifact.hash).put("bridgeHash", migration.artifact.hash)
                .put("rootfs", release.rootfs).put("arch", device.arch).put("abi", device.abi)
                .put("phase", MigrationPhase.PREPARED.name)
            write(doc)
        } catch (e: Exception) {
            if (!active) { bridge.delete(); target.delete() }
            throw e
        }
    }

    private fun write(doc: JSONObject) {
        val temp = File(directory, "pending.tmp")
        FileOutputStream(temp).use { it.write(doc.toString().encodeToByteArray()); it.fd.sync() }
        Files.move(temp.toPath(), journal.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun read(): JSONObject = JSONObject(journal.readText()).also {
        check(it.getString("owner") == owner) { DEVICE_CHANGED }
    }

    fun state(): MigrationState {
        val doc = read()
        val receipt = doc.optJSONObject("receipt")?.let {
            PendingBoot(owner, OtaAck(it.getLong("session"), it.getInt("seq"), it.getInt("received"),
                it.getInt("durable"), it.getInt("state"), it.getInt("stage")), "ota-reboot")
        }
        return MigrationState(owner, doc.getString("bridge"), doc.getString("finalVersion"),
            MigrationPhase.valueOf(doc.getString("phase")), receipt)
    }

    fun checkpoint(state: MigrationState) {
        check(state.owner == owner) { DEVICE_CHANGED }
        val doc = read().put("phase", state.phase.name)
        doc.remove("receipt")
        state.boot?.let { boot ->
            check(boot.owner == owner && boot.command == "ota-reboot") { DEVICE_CHANGED }
            val ack = boot.ack
            doc.put("receipt", JSONObject().put("session", ack.session).put("seq", ack.sequence)
                .put("received", ack.received).put("durable", ack.durable)
                .put("state", ack.state).put("stage", ack.stage))
        }
        write(doc)
    }

    private fun readBridge(expected: String, version: String): OtaImage {
        check(bridge.length() in 296L..LEGACY_BMC_SLOT_SIZE.toLong()) { INCOMPATIBLE_BMC }
        val bytes = bridge.readBytes()
        check(bytes.sha256() == expected && bmcImageKind(bytes) == BmcImageKind.BRIDGE &&
            bmcVersion(bytes) == version) { MIGRATION_UNAVAILABLE }
        return OtaImage(OtaTarget.BMC, bytes, MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    fun bridgeImage(board: BmcBoard): OtaImage {
        val doc = read()
        check(board.id == owner && board.version == doc.getString("sourceVersion")) { DEVICE_CHANGED }
        return readBridge(doc.getString("bridgeHash"), doc.getString("bridge"))
    }

    fun verifyTarget() {
        check(target.length() in 1..(256L shl 20)) { INCOMPATIBLE_BMC }
        val hash = MessageDigest.getInstance("SHA-256")
        target.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        check(hash.digest().joinToString("") { "%02x".format(it) } == read().getString("targetHash")) { INCOMPATIBLE_BMC }
    }

    fun images(): List<OtaImage> {
        verifyTarget()
        val doc = read()
        val catalog = JSONObject().put("schema", 3).put("abi", doc.getInt("abi")).put("items", org.json.JSONArray())
            .put("firmware", JSONObject().put("platform", "srgncity").put("arch", doc.getString("arch")))
        return ReleaseBundle(target, catalog).allFirmware()
    }

    fun complete(catalog: JSONObject) {
        val doc = read()
        val fw = catalog.getJSONObject("firmware")
        // The catalog's ready bit can predate the application handshake.
        // The caller checks the live BMC state before reading this snapshot.
        check(fw.opt("rootfs") == doc.getString("rootfs") && fw.opt("bmc_version") == doc.getString("finalVersion")) {
            "请等待通行证正常启动后再核对系统版本"
        }
        check(journal.delete())
        target.delete()
        bridge.delete()
        directory.delete()
    }
}
