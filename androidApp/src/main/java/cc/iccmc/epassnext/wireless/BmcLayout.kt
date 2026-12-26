package cc.iccmc.epassnext.wireless

import org.json.JSONObject

internal const val LAYOUT_ERROR = "无法确认 BMC 分区，请重新连接通行证"
internal const val INCOMPATIBLE_BMC = "固件与当前 BMC 分区不兼容，请在手机端「设备 → 系统更新」选择官方整包"
internal const val DEVICE_CHANGED = "设备已改变，请重新检查更新"
internal val deviceIdPattern = Regex("[0-9a-f]{12}")

internal enum class BmcLayout(val capacity: Int) {
    UNREPORTED(LEGACY_BMC_SLOT_SIZE), OLD(LEGACY_BMC_SLOT_SIZE), NEW(BMC_SLOT_SIZE), UNKNOWN(0)
}

internal data class BmcBoard(
    val id: String, val platform: String, val version: String, val layout: BmcLayout,
    val slot: String?, val bridge: Boolean,
) {
    companion object {
        fun read(info: JSONObject): BmcBoard {
            val id = (info.opt("device_id") as? String).orEmpty()
            val version = (info.opt("bmc_version") as? String).orEmpty()
            val platform = (info.opt("platform") as? String).orEmpty()
            val slot = info.opt("bmc_slot") as? String
            val migration = if (info.has("bmc_migration")) info.opt("bmc_migration") else 0
            val layout = when {
                !deviceIdPattern.matches(id) || platform.isBlank() || version.isBlank() -> BmcLayout.UNKNOWN
                listOf("bmc_layout", "bmc_slot_size", "bmc_slot", "bmc_migration").none(info::has) -> BmcLayout.UNREPORTED
                slot !in listOf("ota_0", "ota_1") || migration !in listOf(0, 1) -> BmcLayout.UNKNOWN
                info.opt("bmc_layout") == 1 && info.opt("bmc_slot_size") == LEGACY_BMC_SLOT_SIZE -> BmcLayout.OLD
                info.opt("bmc_layout") == 2 && info.opt("bmc_slot_size") == BMC_SLOT_SIZE -> BmcLayout.NEW
                else -> BmcLayout.UNKNOWN
            }
            return BmcBoard(id, platform, version, layout, slot, migration == 1)
        }
    }

    fun checkWifi(info: JSONObject) {
        check(info.opt("version") == version && info.opt("project") == "epass_bmc") { DEVICE_CHANGED }
        val running = info.opt("running_partition")
        check(running in listOf("ota_0", "ota_1") && running == info.opt("boot_partition") &&
            info.opt("committed") == false) { "BMC 已提交，请先重启并核对版本" }
        check(slot == null || slot == running) { DEVICE_CHANGED }
        if (info.has("bmc_slot_size") || layout == BmcLayout.NEW)
            check(info.opt("bmc_slot_size") == layout.capacity) { LAYOUT_ERROR }
        if (info.has("bmc_migration")) check(info.opt("bmc_migration") == if (bridge) 1 else 0) { LAYOUT_ERROR }
        if (info.has("bmc_layout")) check(info.opt("bmc_layout") == when (layout) {
            BmcLayout.OLD -> 1
            BmcLayout.NEW -> 2
            else -> 0
        }) { LAYOUT_ERROR }
    }
}

internal enum class BmcImageKind { OLD, NEW, BRIDGE }

internal fun bmcVersion(bytes: ByteArray): String =
    bytes.decodeToString(48, 80).substringBefore('\u0000')

internal fun bmcImageKind(bytes: ByteArray): BmcImageKind {
    val marker = if (bytes.size >= 296) bytes.decodeToString(288, 296) else ""
    return when (marker) {
        "EPN-LAY2" -> BmcImageKind.NEW
        "EPN-MIG2" -> BmcImageKind.BRIDGE
        else -> {
            require(!marker.startsWith("EPN-LAY") && !marker.startsWith("EPN-MIG") &&
                bytes.size <= LEGACY_BMC_SLOT_SIZE) { INCOMPATIBLE_BMC }
            BmcImageKind.OLD
        }
    }
}

internal data class BmcArtifact(val kind: BmcImageKind, val bytes: Int?) {
    companion object {
        fun read(json: JSONObject?): BmcArtifact {
            if (json == null || !json.has("bmc_layout") && !json.has("bmc_bytes"))
                return BmcArtifact(BmcImageKind.OLD, null)
            val size = json.opt("bmc_bytes") as? Int ?: error(INCOMPATIBLE_BMC)
            return when {
                json.opt("bmc_layout") == 2 && size in 296..BMC_SLOT_SIZE -> BmcArtifact(BmcImageKind.NEW, size)
                json.opt("bmc_layout") == 1 && size in 288..LEGACY_BMC_SLOT_SIZE -> BmcArtifact(BmcImageKind.OLD, size)
                else -> error(INCOMPATIBLE_BMC)
            }
        }
    }

    fun verify(payload: ByteArray) {
        require((bytes == null || payload.size == bytes) && bmcImageKind(payload) == kind) { INCOMPATIBLE_BMC }
    }
}

internal enum class FirmwareRoute { DIRECT, MIGRATE, BLOCKED }

internal fun BmcBoard.route(kind: BmcImageKind?, official: Boolean): FirmwareRoute = when {
    layout == BmcLayout.UNKNOWN || kind == BmcImageKind.BRIDGE -> FirmwareRoute.BLOCKED
    bridge && (!official || kind != BmcImageKind.NEW) -> FirmwareRoute.BLOCKED
    kind == null -> FirmwareRoute.DIRECT
    kind == BmcImageKind.OLD -> if (layout == BmcLayout.NEW) FirmwareRoute.BLOCKED else FirmwareRoute.DIRECT
    layout == BmcLayout.NEW && !bridge -> FirmwareRoute.DIRECT
    official && platform == "srgncity" -> FirmwareRoute.MIGRATE
    else -> FirmwareRoute.BLOCKED
}
