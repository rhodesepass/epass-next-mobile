package cc.iccmc.epassnext.wireless

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONObject

internal fun JSONObject.displayVersion() = optString("app_ver").ifBlank { optString("version", "未知") }

internal data class ComponentVersion(
    val id: String, val title: String, val version: String,
    val current: String?, val description: String,
    val displayVersion: String, val installedVersion: String?,
) {
    val comparison: String get() = when {
        current == null -> "未安装 → $displayVersion"
        current == version -> "$displayVersion · 同版"
        runCatching { packageOrder(version,current.orEmpty()) < 0 }.getOrDefault(false) -> "降级 $current → $version"
        installedVersion == displayVersion -> "$displayVersion · 修订 ${current.substringAfterLast("-r")} → ${version.substringAfterLast("-r")}"
        else -> "$installedVersion → $displayVersion"
    }
}

internal class ReleaseBundle(private val source: File, catalog: JSONObject) {
    val components: List<ComponentVersion>
    val system: String
    val rootfs: String
    private val artifacts: JSONObject
    private val bmcArtifact: BmcArtifact
    private val requiredTargets: Set<String>

    private fun ZipFile.read(name: String, limit: Long = 1024 * 1024L): ByteArray {
        val entry = getEntry(name) ?: error("发布包缺少 $name")
        require(entry.size in 1..limit) { "发布文件长度无效" }
        return getInputStream(entry).use { stream ->
            val buf = ByteArray(entry.size.toInt())
            var pos = 0
            while (pos < buf.size) {
                val n = stream.read(buf, pos, buf.size - pos)
                check(n > 0) { "发布文件不完整" }
                pos += n
            }
            check(stream.read() == -1)
            buf
        }
    }

    private fun checkFile(data: ByteArray, digest: String): ByteArray {
        val sum = MessageDigest.getInstance("SHA-256").digest(data)
        check(sum.joinToString("") { "%02x".format(it) } == digest) { "发布文件摘要不匹配" }
        return sum
    }

    init {
        val live = catalog.getJSONArray("items")
        val active = (0 until live.length()).map { live.getJSONObject(it) }.filter { it.optBoolean("selected") }
        val device = catalog.getJSONObject("firmware")
        val (manifest, index) = ZipFile(source).use { zip ->
            val names = mutableSetOf<String>()
            val entries = zip.entries()
            while (entries.hasMoreElements()) require(names.add(entries.nextElement().name)) { "系统包存在重名文件" }
            val raw = zip.read("release-manifest.json")
            val release = JSONObject(raw.decodeToString())
            check(release.getString("board") == "epass-next")
            val packages = zip.read("packages/packages.json")
            checkFile(packages, release.getJSONObject("packages").getString("sha256"))
            val metadata = BmcArtifact.read(release.optJSONObject("esp_firmware"))
            if (metadata.kind == BmcImageKind.NEW) {
                // Only the bridge writes a table. Its embedded table must
                // describe the same layout as the requested firmware.
                val name = "esp/partition-table.bin"
                val table = zip.read(name, 0xc00)
                val hash = table.sha256()
                val record = release.getJSONObject("artifacts").getJSONObject(name)
                check(record.isNull("ota_target") && record.opt("bytes") == table.size &&
                    hash == "2f945b340086c49e7ca216687a970f81b59b91bbe722b35c806d7907c73696d9" &&
                    hash == record.opt("sha256")) { INCOMPATIBLE_BMC }
            }
            release to JSONObject(packages.decodeToString())
        }
        artifacts = manifest.optJSONObject("artifacts") ?: JSONObject()
        bmcArtifact = BmcArtifact.read(manifest.optJSONObject("esp_firmware"))
        // A repository can repeat the same omission as the ZIP. The full-system
        // minimum is independent of both manifests; rescue validates one image separately.
        requiredTargets = buildSet {
            add("boot")
            add("rootfs")
            if (manifest.has("default_ota_targets")) {
                val defaults = manifest.getJSONArray("default_ota_targets")
                for (i in 0 until defaults.length()) add(defaults.getString(i))
            }
        }
        val support = PackageCompatibility.firmware(index)
        check(support.platforms.single() == manifest.opt("platform")) { "固件和组件清单的平台不一致" }
        support.mismatch(catalog.packageDevice())?.let {
            throw IllegalArgumentException("固件与设备的$it。")
        }
        val abi = index.opt("abi")
        check(abi is Int && abi in 1..65535 && abi == manifest.getJSONObject("packages").opt("abi")) {
            "固件和组件清单的 ABI 不一致"
        }
        val targetDevice = PackageDevice(support.platforms.single(), support.arch, abi)
        val built = manifest.getJSONObject("packages").getString("rootfs_id")
        rootfs = built
        val kernel = manifest.optString("linux_version")
        val target = manifest.optJSONObject("touch_firmware")?.optString("firmware_version") ?: "未知"
        val match = if (device.optString("rootfs") == built) "与本机一致" else "与本机不同"
        system = "发布系统 ${built.take(12)} · $match\nLinux $kernel · 触控目标 $target · ABI $abi"
        val rows = index.getJSONArray("items")
        components = (0 until rows.length()).map { i ->
            val r = rows.getJSONObject(i)
            check(PackageCompatibility.parse(r.getJSONObject("compatibility")).mismatch(targetDevice) == null) {
                "内置组件与目标固件不兼容"
            }
            val installed = active.firstOrNull { it.optString("package") == r.getString("package") }
            ComponentVersion(r.getString("id"), r.getString("name"), r.getString("version"),
                installed?.optString("version"),
                r.optString("description"), r.displayVersion(), installed?.displayVersion())
        }.sortedBy { it.version == it.current }
    }

    fun allFirmware(remote: RepoVersion? = null): List<OtaImage> {
        val names = artifacts.keys().asSequence().mapNotNull {
            val entry = artifacts.getJSONObject(it)
            if (entry.isNull("ota_target")) return@mapNotNull null
            val target = entry.getString("ota_target")
            if (remote != null) require(remote.targetHashes[target] == entry.getString("sha256")) {
                "固件摘要与软件源清单不一致"
            }
            target
        }.toList()
        val targets = OtaTarget.entries.filter { it.name.lowercase() in names }
        require(targets.isNotEmpty() && targets.size == names.size) { "发布包的 OTA 目标无效" }
        require(bmcArtifact.bytes == null || "bmc" in names) { INCOMPATIBLE_BMC }
        val missing = requiredTargets - names.toSet()
        require(missing.isEmpty()) { "系统更新包缺少 ${missing.joinToString("、")}，请使用完整的系统 ZIP。单独写入请使用「单镜像救援」。" }
        if (remote != null) {
            require(remote.rootfs == rootfs && remote.targets == names.toSet()) { "固件与软件源清单不一致" }
            if ("bmc" in names) {
                val remoteBmc = remote.bmcArtifact ?: BmcArtifact(BmcImageKind.OLD, null)
                require(remoteBmc == bmcArtifact) { "固件与软件源清单不一致" }
            }
        }
        return targets.map(::firmware)
    }

    fun firmware(t: OtaTarget): OtaImage = ZipFile(source).use { zip ->
        val name = when (t) {
            OtaTarget.BMC -> "esp/epass_bmc.bin"
            OtaTarget.BOOT -> "boot.itb"
            OtaTarget.ROOTFS -> "rootfs.ubi"
            OtaTarget.OPENSBI -> "opensbi.itb"
        }
        val entry = artifacts.getJSONObject(name)
        check(entry.getString("ota_target") == t.name.lowercase())
        val size = entry.getLong("bytes")
        require(size in 1..t.limit.toLong()) { "固件大小超限" }
        val bytes = zip.read(name, size)
        check(bytes.size.toLong() == size)
        if (t == OtaTarget.BMC) bmcArtifact.verify(bytes)
        OtaImage(t, bytes, checkFile(bytes, entry.getString("sha256")))
    }
}

internal fun copyReleaseFile(input: InputStream, target: File) {
    target.outputStream().use { output ->
        val buf = ByteArray(65536)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= 256L * 1024 * 1024) { "软件包过大" }
            output.write(buf, 0, n)
        }
    }
}
