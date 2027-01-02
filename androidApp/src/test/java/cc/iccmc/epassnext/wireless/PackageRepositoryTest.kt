package cc.iccmc.epassnext.wireless

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class PackageRepositoryTest {
    private val url = manifestUri("https://example.org/channel/manifest.json")
    private val hash = "ab".repeat(32)
    private val support = """{"platforms":["srgncity"],"arch":["riscv64"],"abi":[1]}"""
    private val data = """{"schema":3,"channel":"stable",
        "packages":[{"id":"demo","package":"epass-demo","scope":"app","kind":"app",
        "uuid":"012bcdb6-336a-420e-9309-7d45336f90f1","releases":[
        {"version":"1-r2","name":"演示","compatibility":$support,"artifact":{"path":"pkg/old.eppk","bytes":4,"sha256":"$hash"}},
        {"version":"1-r10","name":"演示","compatibility":$support,"artifact":{"path":"pkg/new.eppk","bytes":4,"sha256":"$hash"}}
        ]}],"firmware":[{"version":"2026.12.13.1","rootfs":"$hash","abi":1,
        "compatibility":{"platforms":["srgncity"],"arch":["riscv64"]},"targets":{"boot":"$hash"},
        "artifact":{"path":"fw/old.zip","bytes":20,"sha256":"$hash"}}]}"""

    @Test fun notesFollowSelectedVersionAndExcludeCurrentAndDowngrades() {
        val repo = parseRepository(url, data.replace("\"artifact\":", "\"changelog\":\"第一行\\n第二行\",\"artifact\":"))
        val (latest, current) = repo.packages.single().releases
        assertEquals("第一行\n第二行", repo.firmware.single().changelog)
        val versions = listOf(latest, current.copy(version = "1-r9"), current)
        assertEquals(listOf("1-r9" to "第一行\n第二行"), versions.between("1-r2", latest))
        assertTrue(versions.between("1-r10", current).isEmpty())
        assertTrue(versions.between(null, latest).isEmpty())
        assertTrue(parseRepository(url, data).firmware.single().changelog.isEmpty())
    }

    @Test fun matchesSharedRootByBmcAndHidesIncompatibleHistory() {
        val repo = parseRepository(url, data)
        val old = repo.firmware.single().copy(bmc = "a")
        val latest = old.copy(version = "2026.12.14", bmc = "b")
        val other = old.copy(compatibility = old.compatibility.copy(platforms = setOf("other")))
        val releases = repo.copy(firmware = listOf(other, latest, old))
        val device = JSONObject("""{"schema":3,"abi":1,"firmware":{"platform":"srgncity","arch":"riscv64",
            "rootfs":"$hash","bmc_version":"a"}}""")
        val result = releases.versionsFor(device)
        assertEquals(latest, result.latest)
        assertEquals(old, result.current)
        assertEquals(listOf(old), result.history)
        device.getJSONObject("firmware").put("bmc_version", "unknown")
        assertNull(releases.versionsFor(device).current)
    }

    @Test fun historyAndLatestRespectTheDeviceLayoutAndSelectedSource() {
        val doc = JSONObject(data)
        val rows = doc.getJSONArray("firmware")
        val old = rows.getJSONObject(0)
        old.getJSONObject("targets").put("bmc", hash)
        val next = JSONObject(old.toString()).put("version", "2026.12.14").put("bmc_layout", 2)
            .put("bmc_bytes", BMC_SLOT_SIZE).put("bmc", "new")
        rows.put(next)
        val repo = parseRepository(url, doc.toString())
        val catalog = JSONObject("""{"schema":3,"abi":1,"firmware":{"platform":"srgncity","arch":"riscv64"}}""")
        val unreported = BmcBoard(TEST_OWNER, "srgncity", "test-old", BmcLayout.UNREPORTED, null, false)
        val migrated = unreported.copy(layout = BmcLayout.NEW, slot = "ota_0")
        assertEquals("2026.12.13.1", repo.versionsFor(catalog, unreported, false).latest?.version)
        assertEquals("2026.12.14", repo.versionsFor(catalog, unreported, true).latest?.version)
        assertTrue(repo.versionsFor(catalog, migrated, true).history.isEmpty())
        assertEquals(BMC_SLOT_SIZE, repo.versionsFor(catalog, migrated, true).latest?.bmcArtifact?.bytes)
        assertNull(repo.versionsFor(catalog, migrated.copy(layout = BmcLayout.UNKNOWN), true).latest)
        for (bad in listOf(0, BMC_SLOT_SIZE + 1, BMC_SLOT_SIZE.toString())) {
            next.put("bmc_bytes", bad)
            assertTrue(runCatching { parseRepository(url, doc.toString()) }.isFailure)
        }
        next.remove("bmc_bytes")
        assertTrue(runCatching { parseRepository(url, doc.toString()) }.isFailure)
    }

    @Test fun usbInstalledCurrentFirmwareCanStillMigrateWithoutOfferingDowngrade() {
        val parsed = parseRepository(url, data)
        val entry = parsed.firmware.single().copy(bmc = "same-build", targets = setOf("boot", "rootfs", "bmc"),
            bmcArtifact = BmcArtifact(BmcImageKind.NEW, LEGACY_BMC_SLOT_SIZE - 1))
        val repo = parsed.copy(firmware = listOf(entry))
        val catalog = JSONObject("""{"schema":3,"abi":1,"firmware":{"platform":"srgncity","arch":"riscv64",
            "rootfs":"$hash","bmc_version":"same-build"}}""")
        for (slot in listOf("ota_0", "ota_1")) {
            val board = BmcBoard(TEST_OWNER, "srgncity", "same-build", BmcLayout.OLD, slot, false)
            val oldTable = repo.versionsFor(catalog, board, true)
            assertEquals(entry, oldTable.current)
            assertEquals(entry, oldTable.latest)
            assertFalse(oldTable.installed(entry))
            assertTrue(repo.versionsFor(catalog, board.copy(layout = BmcLayout.NEW), true).installed(entry))
            assertNull(repo.versionsFor(catalog, board, false).latest)
            val history = repo.copy(firmware = listOf(entry.copy(version = "2026.12.14", rootfs = "other"), entry))
                .versionsFor(catalog, board, true)
            assertFalse(history.installed(history.history.single()))
        }
    }

    @Test fun readsHistoryAndOrdersRevisionsNumerically() {
        val repo = parseRepository(url,data)
        val entries = repo.packages.single().releases
        assertEquals(listOf("1-r10","1-r2"),entries.map { it.version })
        assertEquals("https://example.org/channel/pkg/old.eppk",entries.last().artifact.source.toString())
        assertEquals(setOf("boot"),repo.firmware.single().targets)
        assertTrue(packageOrder("10.2-r1","9.20-r3")>0)
        assertTrue(packageOrder("1-r0","1-r1")<0)
        assertTrue(ComponentVersion("demo","演示","1-r2","1-r11","","1","1").comparison.contains("降级"))
        assertEquals("/run/epass-packages/icons/$hash",deviceIconPath(hash))
        assertTrue(runCatching { deviceIconPath("../icon") }.isFailure)
    }

    @Test fun rejectsWrongDeviceAndNonLocalPaths() {
        for (bad in listOf("../pkg.eppk","/a.eppk","https://elsewhere/a.eppk","pkg/%2e%2e/a.eppk","bad.apk")) {
            assertTrue(runCatching { parseRepository(url,data.replace("pkg/old.eppk",bad)) }.isFailure)
        }
        for (bad in listOf(data.replace("platforms","boards"), data.replace("1-r10","1-r2"),
            data.replace("srgncity","bad/path"), data.replace("\"schema\":3","\"schema\":2"),
            data.replace("[\"srgncity\"]", "[\"srgncity\",\"srgncity\"]"),
            data.replace("\"abi\":[1]", "\"abi\":[]"),
            data.replace("old.zip","old.bin"),data.replace("boot","touch"))) {
            assertTrue(runCatching { parseRepository(url,bad) }.isFailure)
        }
        assertTrue(runCatching { manifestUri("http://example.com/repo/manifest.json") }.isFailure)
        assertTrue(runCatching { manifestUri("https://user@host/path.json") }.isFailure)
    }

    @Test fun choosesLatestMatchingBuildAndKeepsOlderReleases() {
        val doc = JSONObject(data)
        val releases = doc.getJSONArray("packages").getJSONObject(0).getJSONArray("releases")
        fun variant(index: Int, platform: String, abi: Int) {
            val row = releases.getJSONObject(index)
            row.put("compatibility", JSONObject("""{"platforms":["$platform"],"arch":["riscv64"],"abi":[$abi]}"""))
        }
        variant(1, "testcity", 1)
        releases.put(JSONObject(releases.getJSONObject(1).toString()))
        variant(2, "srgncity", 2)
        val repo = parseRepository(url, doc.toString())
        val versions = repo.packages.single().releases
        val device = PackageDevice("srgncity", "riscv64", 1)
        assertEquals(3, versions.size)
        assertEquals("1-r2", versions.latestFor(device)?.version)
        assertEquals("1-r10", versions.latestFor(device.copy(abi=2))?.version)
        assertEquals("1-r10", versions.latestFor(device.copy(platform="testcity"))?.version)
        assertNull(versions.latestFor(device.copy(platform="unknown")))
        assertNull(versions.latestFor(device.copy(arch="armhf")))
        assertNull(repo.firmware.latestFor(device.copy(platform="testcity")))
        assertNotNull(repo.firmware.latestFor(device.copy(abi=99)))
        variant(2, "testcity", 1)
        assertTrue(runCatching { parseRepository(url, doc.toString()) }.isFailure)
    }

    @Test fun checksWholeDownloadAndRejectsRedirects() = runBlocking {
        val dir = Files.createTempDirectory("eppk-test").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val content = "ADBd".encodeToByteArray()
        server.createContext("/a.eppk") { request ->
            request.sendResponseHeaders(200,content.size.toLong())
            request.responseBody.use { it.write(content) }
        }
        server.createContext("/b.eppk") { req ->
            req.responseHeaders.add("Location","/a.eppk")
            req.sendResponseHeaders(302,-1)
            req.close()
        }
        server.start()
        try {
            val good = RepoArtifact(URI("http://127.0.0.1:${server.address.port}/a.eppk"),4,content.sha256())
            assertArrayEquals(content,good.download(dir).readBytes())
            assertTrue(runCatching { good.copy(bytes=3).download(dir) }.isFailure)
            assertTrue(runCatching { good.copy(bytes=5).download(dir) }.isFailure)
            assertTrue(runCatching { good.copy(hash=hash).download(dir) }.isFailure)
            assertTrue(runCatching { good.copy(source=good.source.resolve("b.eppk")).download(dir) }.isFailure)
            assertEquals(1,dir.listFiles()!!.size)
        } finally { server.stop(0); dir.deleteRecursively() }
    }

    @Test fun acceptsBuiltManifest() {
        val file = System.getenv("EPASS_TEST_MANIFEST")
        assumeTrue(!file.isNullOrBlank())
        val text = File(requireNotNull(file)).readText()
        val repo = parseRepository(url, text)
        assertTrue(repo.packages.any { it.scope=="system" && it.id=="drm_app" })
        assertEquals(7, repo.packages.count { it.scope=="system" })
        // A published feed can also include independently maintained apps.
        val entries = JSONObject(text).getJSONArray("packages")
        val declared = (0 until entries.length()).map { entries.getJSONObject(it) }
            .filter { it.getString("scope") == "app" }.map { it.getString("id") }
        val apps = repo.packages.filter { it.scope == "app" }.map { it.id }
        assertEquals(declared.sorted(), apps.sorted())
        assertTrue(apps.containsAll(listOf("classic_games", "ebook_reader", "epniccc", "image_viewer",
            "music_player", "terminal", "video_player")))
        assertTrue(repo.firmware.isNotEmpty())
        assertTrue(repo.packages.any { it.releases.first().icon!=null })
    }

    @Test fun allReleasesMatchIndependentArtifacts() {
        val path = System.getenv("EPASS_TEST_MANIFEST")
        assumeTrue(!path.isNullOrBlank())
        val manifest = File(requireNotNull(path))
        assumeTrue(File(manifest.parentFile, "packages").isDirectory)
        val repo = parseRepository(url, manifest.readText())
        for (version in repo.firmware) {
            val file = File(manifest.parentFile, url.resolve(".").relativize(version.artifact.source).path)
            assertEquals(version.artifact.hash, file.readBytes().sha256())
            val fw = JSONObject().put("platform", version.compatibility.platforms.single())
                .put("arch", version.compatibility.arch)
            val device = JSONObject().put("schema", 3).put("abi", 1).put("firmware", fw)
                .put("items", org.json.JSONArray())
            val bundle = ReleaseBundle(file, device)
            assertEquals(version.targets, bundle.allFirmware(version).map { it.target.name.lowercase() }.toSet())
            assertThrows(IllegalArgumentException::class.java) {
                bundle.allFirmware(version.copy(targetHashes = emptyMap()))
            }
        }
        for (row in repo.packages) {
            for (release in row.releases) {
                val artifact = release.artifact
                val file = File(manifest.parentFile, url.resolve(".").relativize(artifact.source).path)
                assertEquals(artifact.bytes, file.length())
                assertEquals(artifact.hash, file.readBytes().sha256())
                val info = readEppk(file)
                assertEquals(row.pkg, info.pkg)
                assertEquals(row.uuid, info.uuid)
                assertEquals(release.version, info.version)
                assertEquals(release.compatibility, info.compatibility)
                if (row.scope != "system") continue
                val builtin = JSONObject().put("source", "rom").put("id", row.id).put("package", row.pkg)
                    .put("name", release.name).put("uuid", row.uuid).put("version", "9999-r0")
                val spec = release.compatibility
                val fw = JSONObject().put("platform", spec.platforms.first()).put("arch", spec.arch)
                    .put("model", "ArkEPassNext R0.6")
                val catalog = JSONObject().put("schema", 3).put("firmware", fw).put("abi", spec.abi.first()).put("items", org.json.JSONArray().put(builtin))
                assertTrue(info.target(catalog, true, "nand", null).downgrade)
                assertThrows(IllegalArgumentException::class.java) { info.target(catalog, false, "nand", null) }
            }
        }
    }
}
