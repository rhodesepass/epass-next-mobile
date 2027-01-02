package cc.iccmc.epassnext.wireless

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal data class RepoArtifact(val source: URI, val bytes: Long, val hash: String)
internal data class RepoVersion(
    val name: String, val description: String, val version: String, val compatibility: PackageCompatibility,
    val artifact: RepoArtifact, val icon: RepoArtifact?, val sd: Boolean,
    val targets: Set<String> = emptySet(), val rootfs: String = "", val bmc: String = "",
    val targetHashes: Map<String, String> = emptyMap(),
    val bmcArtifact: BmcArtifact? = null,
    val changelog: String = "",
)
internal data class RepoItem(val id: String, val pkg: String, val scope: String,
                             val uuid: String?, val releases: List<RepoVersion>)
internal data class PackageRepository(val channel: String,
                                      val packages: List<RepoItem>, val firmware: List<RepoVersion>)

internal fun List<RepoVersion>.latestFor(device: PackageDevice?) =
    firstOrNull { device == null || it.compatibility.mismatch(device) == null }

private val digestPattern = Regex("[a-f0-9]{64}")
private val versionPattern = Regex("[0-9]+(?:[.][0-9]+)*-r[0-9]+")
private val firmwarePattern = Regex("[0-9]+(?:[.][0-9]+)*")

internal fun packageOrder(a: String, b: String): Int {
    fun segments(s: String) = s.substringBefore("-r").split('.').map { it.toBigInteger() }
    val left = segments(a)
    val right = segments(b)
    for (i in 0 until minOf(left.size, right.size)) {
        val delta = left[i].compareTo(right[i])
        if (delta != 0) return delta
    }
    if (left.size != right.size) return left.size.compareTo(right.size)
    return a.substringAfter("-r","0").toBigInteger().compareTo(b.substringAfter("-r","0").toBigInteger())
}

private fun JSONArray.objects() = List(length()) { getJSONObject(it) }

internal fun manifestUri(raw: String): URI {
    val url = URI(raw.trim())
    require(!url.host.isNullOrBlank() && url.rawUserInfo == null && url.rawQuery == null &&
        url.rawFragment == null && url.path.endsWith(".json") &&
        (url.scheme == "https" || url.scheme == "http" && url.host in setOf("127.0.0.1","localhost","10.0.2.2"))) {
        "请输入 HTTPS 清单地址，例如 https://example.org/manifest.json"
    }
    return url
}

internal fun parseRepository(source: URI, raw: String): PackageRepository {
    val doc = JSONObject(raw)
    require(doc.opt("schema") == 3 && listOf("board", "platform", "arch", "screen").none(doc::has)) {
        "软件源清单格式不支持"
    }
    fun asset(json: JSONObject, suffix: String, limit: Long): RepoArtifact {
        val path = json.getString("path")
        require(path.matches(Regex("[a-zA-Z0-9_+-][a-zA-Z0-9_.+/-]*")) &&
            path.split('/').none { it in setOf("",".","..") } && path.endsWith(suffix)) { "仓库文件路径无效" }
        val size = json.getLong("bytes")
        val hash = json.getString("sha256")
        require(size in 1..limit && digestPattern.matches(hash)) { "仓库文件长度或摘要无效" }
        return RepoArtifact(source.resolve(path), size, hash)
    }
    fun versions(array: JSONArray, firmware: Boolean): List<RepoVersion> {
        val seen = mutableMapOf<String, MutableList<PackageCompatibility>>()
        return array.objects().map { obj ->
            val version = obj.getString("version")
            require(version.length <= 64 && version.matches(if (firmware) firmwarePattern else versionPattern)) { "无效的版本号" }
            require((firmware || !obj.has("abi")) && !obj.has("screens")) { "兼容条件重复" }
            val spec = PackageCompatibility.parse(obj.getJSONObject("compatibility"), firmware)
            val variants = seen.getOrPut(version) { mutableListOf() }
            require(variants.none { it.overlaps(spec) }) { "同版本的兼容范围重叠" }
            variants.add(spec)
            val notes = (obj.opt("changelog") as? String)?.trim().orEmpty()
                .takeIf { it.codePointCount(0, it.length) <= 4096 }.orEmpty()
            if (firmware) {
                val abi = obj.opt("abi")
                require(abi is Int && abi in 1..65535)
                val targets = obj.getJSONObject("targets")
                val keys = targets.keys().asSequence().toSet()
                require(keys.isNotEmpty() && keys.all { it in setOf("boot","rootfs","opensbi","bmc") &&
                    digestPattern.matches(targets.getString(it)) })
                require("bmc" in keys || !obj.has("bmc_layout") && !obj.has("bmc_bytes")) { INCOMPATIBLE_BMC }
                val root = obj.getString("rootfs")
                require(digestPattern.matches(root))
                RepoVersion("系统固件", "Linux ${obj.optString("linux")} · ${root.take(12)}", version, spec,
                    asset(obj.getJSONObject("artifact"), ".zip", 256L shl 20), null, false, keys, root, obj.optString("bmc"),
                    keys.associateWith { targets.getString(it) },
                    if ("bmc" in keys) BmcArtifact.read(obj) else null, notes)
            } else {
                RepoVersion(obj.getString("name"), obj.optString("description"), version, spec,
                    asset(obj.getJSONObject("artifact"), ".eppk", 32L shl 20),
                    obj.optJSONObject("icon")?.let { asset(it, ".png", 65536) }, obj.optBoolean("sd"), changelog = notes)
            }
        }.sortedWith { a,b -> packageOrder(b.version,a.version) }
    }
    val ids = mutableSetOf<String>()
    val names = mutableSetOf<String>()
    val packages = doc.getJSONArray("packages").objects().map { obj ->
        val id = obj.getString("id")
        val pkg = obj.getString("package")
        val scope = obj.getString("scope")
        val kind = obj.getString("kind")
        require(id.matches(Regex("[a-z][a-z0-9_-]{0,33}")) && pkg == "epass-" + id.replace('_','-') &&
            ids.add(id) && names.add(pkg) && scope in setOf("system","app") &&
            (kind == "app" || kind == "component" && scope == "system")) { "软件包标识或类型无效" }
        val entries = versions(obj.getJSONArray("releases"), false)
        require(entries.isNotEmpty())
        val uuid = if (kind == "app") java.util.UUID.fromString(obj.getString("uuid")).toString() else null
        RepoItem(id, pkg, scope, uuid, entries)
    }
    return PackageRepository(doc.getString("channel"), packages,
        versions(doc.getJSONArray("firmware"), true))
}

internal fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this)
    .joinToString("") { "%02x".format(it) }

private suspend fun fetch(source: URI, limit: Long, sink: (ByteArray,Int) -> Unit): Long {
    val conn = source.toURL().openConnection() as HttpURLConnection
    try {
        conn.connectTimeout = 10000
        conn.readTimeout = 25000
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.setRequestProperty("Accept-Encoding", "identity")
        check(conn.responseCode == 200) { "仓库返回 HTTP ${conn.responseCode}" }
        require(conn.contentLengthLong <= limit) { "下载超过大小限制" }
        var total = 0L
        conn.inputStream.use { stream ->
            val buffer = ByteArray(65536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = stream.read(buffer)
                if (n < 0) break
                total += n
                require(total <= limit) { "下载超过大小限制" }
                sink(buffer, n)
            }
        }
        return total
    } finally { conn.disconnect() }
}

internal suspend fun fetchManifest(url: String): PackageRepository {
    val src = manifestUri(url)
    return parseRepository(src, fetchManifestText(src))
}

internal suspend fun fetchManifestText(src: URI): String {
    val out = java.io.ByteArrayOutputStream()
    fetch(src, 2L shl 20) { bytes, length -> out.write(bytes, 0, length) }
    return out.toByteArray().decodeToString(throwOnInvalidSequence = true)
}

internal suspend fun RepoArtifact.download(dir: File, progress: (Int) -> Unit = {}): File {
    dir.mkdirs()
    val file = File(dir, hash + "." + source.path.substringAfterLast('.'))
    val tmp = File.createTempFile("download-", ".part", dir)
    try {
        downloadTo(tmp, progress)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return file
    } finally { tmp.delete() }
}

internal suspend fun RepoArtifact.downloadTo(target: File, progress: (Int) -> Unit) {
    val digest = MessageDigest.getInstance("SHA-256")
    var received = 0L
    var last = -1
    target.outputStream().use { output ->
        fetch(source, bytes) { buffer,n ->
            output.write(buffer,0,n)
            digest.update(buffer,0,n)
            received += n
            val pct = (received * 100 / bytes).toInt()
            if (pct != last) { last = pct; progress(pct) }
        }
    }
    require(received == bytes && digest.digest().joinToString("") { "%02x".format(it) } == hash) {
        "仓库文件不完整或 SHA-256 不匹配"
    }
}
