package cc.iccmc.epassnext.wireless

import android.graphics.Bitmap
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import cc.iccmc.epassnext.manager.repository.RemotePathStat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import cc.iccmc.epassnext.manager.repository.LibraryDevice
import cc.iccmc.epassnext.manager.ui.screens.AppsScreen
import cc.iccmc.epassnext.operators.OperatorQuery
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PackageControlsTest {
    @get:Rule val ui = createComposeRule()

    private companion object {
        const val boot = "af926371-be0f-40be-9c61-d10d0b71d952\n"

        // apk mkpkg 生成的最小测试包，图标 a.png 排在 appconfig.json 之前。
        val packageBytes = java.util.Base64.getDecoder().decode(
            "QURCZHN0cdIrSM5O92FiAAMbJoYHQqkFicXFumWZKan5ugU5iZWpRSyGukVGQs8mrX02Zd+zrd0v1k99Nq39ye5t7EWZxcllZiac" +
            "EC2JSZmMhgzMQHOsGRgaXIEYZKwHA8MDcYgCoGklaflFubrFRel5yZkllSD5GKA6lqL8/BIgmwWI/zIyCNQAxUCYGeIshhagGcyJ" +
            "BQUg/gKgOIjPmqhXkJeu8PLnrrA+961HN6nrf7bespqZk2uplPl/pincbu8z/ZWX2oLN3IJkJhuQvwFI3wCaAXSjACMQbwPy+YDm" +
            "J+fnpWWm62UV5+cp9F2+9ElccLH8p3yHmWLfPRj4z2v5r0yr3tZ0t0RR7eKXNSBzGBgh5vyGmsMP5LOAwkzBICdnuUNpggn79LY8" +
            "9jpWM/W1DpPKL+68FSGQf87nu/hpBgaQfg9GiF8Eofp9gXwBoDv0waEfDwl9aLi8AKozYGR4UADEIH4HVO8cIF9k/52Xtv3KV1v3" +
            "tl5qL51m+/Gyvs8foBoxIOYA+k0aiPcA1SsAaWMgZsABAoHhBGOHAM3GpgYYT2D7pwDpJUC8Bmg/KF6uAGkdJoieQGjcAf3E0Bng" +
            "587LJcUFZPJ6ergEQYUZOUCRP6E8+B6Q4vF0cQzhuJ78Y/8URgYWb8al73RTX4IM8nT1c1nnlNAEtZudEWIuSGu1UllqUXFmfp6S" +
            "lZGOUl5ibqqSldKL5W0vF02EpNSnM1co6SilpBYnF2UWlIAVKmGmYaCS0tLMFKCcqbmlSWKqqYlusmmSma5JirmFrkVySoquWXKS" +
            "aVqiSZqJRYoRUHVJZQHIprR0IDu1IjW5tCQxKQckAootoFhmMtgmcOoEcoGxGQ90qJKVoY5Scn5uQWJJZlJmDjDtK1lVK8EyRLGS" +
            "VbQSLFMoxQJ1FSVngMSgGQwslJQJFDGMra3lYpCFhi8IKyvqJ2Xm6RdncKVWZJYoGIACGgA="
        )
    }

    private class Fixture(val oldCatalog: Boolean = false) : LibraryDevice, PackageConnection {
        override val deviceId = "fixture"
        override suspend fun catalog() = InstallCatalog(JSONObject(downloadFileBytes(PACKAGE_CATALOG).decodeToString()), boot)
        override suspend fun readIcon(path: String, limit: Int) = downloadFileBytes(path).also { require(it.size <= limit) }
        override suspend fun withWifi(action: suspend (LibraryDevice) -> Unit) = action(this)

        private val icon = ByteArrayOutputStream().also { stream ->
            Bitmap.createBitmap(16,16,Bitmap.Config.ARGB_8888).apply {
                eraseColor(0xffe38b22.toInt())
                compress(Bitmap.CompressFormat.PNG,100,stream)
            }
        }.toByteArray()
        private val hash = icon.sha256()
        var removed = false
        var installs = 0
        var installedVersion = "2-r0"
        var failNextCatalog = false
        var prepares = 0
        var preparedMount: Long? = null
        var uploads = 0
        private var prepared: JSONObject? = null
        var request: JSONObject? = null
        override suspend fun packageCommand(json: String): String {
            val q = JSONObject(json)
            val j = q.optString("job")
            val reply = JSONObject().put("job", j)
            when (q.getString("action")) {
                "catalog" -> reply.put("path", "/run/epass-packages/catalog.json")
                "prepare" -> {
                    prepares++
                    if (preparedMount != null) {
                        assertEquals("sd", q.getString("storage"))
                        assertEquals(2147483680L, q.getLong("mount"))
                        prepared = q.put("mount", preparedMount).put("boot", boot)
                    } else assertEquals("nand", q.getString("storage"))
                    assertEquals("app", q.getString("scope"))
                    val root = if (preparedMount == null) "/overlay/persist/packages/jobs" else "/sd/.epass/packages/.jobs"
                    reply.put("stage", "$root/$j/image.eppk")
                }
                "discard" -> Unit
                "install" -> {
                    installs++
                    if (q.optBoolean("allowDowngrade")) {
                        assertEquals("2-r0",q.getString("fromVersion"))
                        assertEquals("1-r2",q.getString("targetVersion"))
                        assertEquals("epass-video-player",q.getString("targetPackage"))
                    }
                    request = q
                    reply.put("pending",true)
                }
                "remove" -> {
                    assertEquals("video_player", q.getString("id"))
                    request = q
                    reply.put("pending", true)
                }
                "poll" -> {
                    assertEquals(request?.getString("job"), j)
                    if (request?.getString("action") == "install") {
                        val current = installedVersion
                        val version = request!!.getString("targetVersion")
                        val downgrade = packageOrder(version, current) < 0
                        val accepted = !downgrade || request!!.optBoolean("allowDowngrade")
                        if (accepted) installedVersion = version
                        return reply.put("pending",false).put("request",request).put("downgrade",downgrade)
                            .put("id","video_player").put("name","视频播放器").put("package","epass-video-player")
                            .put("currentVersion",current).put("version",version).put("app_ver",version.substringBefore("-r"))
                            .put("error",if (accepted) 0 else 114).toString()
                    }
                    removed = true
                    reply.put("pending", false).put("request", request)
                        .put("id", "video_player").put("name", "视频播放器").put("version", "2-r0").put("app_ver", "2")
                }
                else -> error("unexpected request")
            }
            return reply.toString()
        }
        override suspend fun downloadFileBytes(remotePath: String): ByteArray {
            if (remotePath == deviceIconPath(hash)) return icon
            if (remotePath.endsWith("/request.json")) return requireNotNull(prepared).toString().encodeToByteArray()
            assertEquals("/run/epass-packages/catalog.json", remotePath)
            if (failNextCatalog) {
                failNextCatalog = false
                throw java.io.IOException("catalog interrupted")
            }
            val app = if (removed || oldCatalog) "" else """,{"id":"video_player","name":"视频播放器","scope":"app",
                "package":"epass-video-player","selected":true,"uuid":"5794ae54-c5b6-4d78-8cdd-6cb5fa4f48d2",
                "source":"nand","iconVersion":"$hash","description":"播放视频文件","app_ver":"${installedVersion.substringBefore("-r")}","version":"$installedVersion","state":"active"}"""
            return """{"schema":3,"abi":1,"sdMount":2147483680,"firmware":{"model":"ArkEPassNext R0.6","platform":"srgncity","arch":"riscv64","rootfs":"abcdef","touchVersion":100,"touchTarget":100},
                "items":[{"id":"drm_app","name":"主界面","scope":"system","source":"rom","version":"1-r0","state":"active"},
                {"id":"quick_start","name":"快速上手","app_ver":"2","description":"了解通行证","scope":"system","source":"rom","version":"2-r0","state":"active"}$app]}""".encodeToByteArray()
        }
        override suspend fun uploadStagedFile(file: File, path: String, storage: String, progress: (Long,Long)->Unit) {
            uploads++
            assertEquals(if (preparedMount == null) "nand" else "sd", storage)
            assertTrue(path.endsWith("/image.eppk"))
            assertEquals(storage == "sd", path.startsWith("/sd/.epass/packages/.jobs/"))
            assertArrayEquals(packageBytes, file.readBytes())
            progress(file.length(), file.length())
        }
        override suspend fun uploadBytes(bytes: ByteArray, remotePath: String, onProgress: (Long, Long) -> Unit,
            desireStorage: String?, permission: String?) = error("unexpected upload")
        override suspend fun stat(path: String) = RemotePathStat("","",icon.size.toLong(),"file")
        override suspend fun mkdir(path: String, parents: Boolean, desireStorage: String?) = error(path)
        override suspend fun operatorArtifact(query: OperatorQuery, path: String) = error(path)
        override suspend fun listFiles(path: String) = error(path)
        override suspend fun listDirs(path: String) = error(path)
        override suspend fun deleteFile(remotePath: String, desireStorage: String?) = error(remotePath)
        override suspend fun renameFile(from: String, to: String, desireStorage: String?) = error(from)
        override suspend fun refreshAssets() = error("unexpected reload")
    }

    @Test fun systemShowsOnlyFirmwareAndSystemPackages() {
        val dev = Fixture()
        ui.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PackageControls(dev, system = true) } }
        }
        ui.onNodeWithText("设备详情与已安装组件").performClick()
        ui.onNodeWithText("主界面  1-r0").assertExists()
        ui.onNodeWithText("快速上手  2").assertExists()
        ui.onNodeWithText("了解通行证").assertExists()
        ui.onNodeWithText("视频播放器", substring = true).assertDoesNotExist()
        ui.onNodeWithText("移除").assertDoesNotExist()
    }

    @Test fun sourceMenuKeepsCustomAddressUntilResetIsSaved() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("source-menu-test", 0)
        val custom = "https://example.org/testing/manifest.json"
        try {
            prefs.edit().putString("manifest", custom).apply()
            val source = RepositorySource(prefs)
            ui.setContent { MaterialTheme { RepositoryMenu(source, enabled = true) } }
            fun edit() {
                ui.onNodeWithContentDescription("更多操作").performClick()
                ui.onNodeWithText("软件源").performClick()
                ui.onNodeWithText(custom).assertExists()
            }
            edit()
            ui.onNodeWithText(custom).performTextReplacement("http://example.org/wrong")
            ui.onNodeWithText("保存").performClick()
            ui.onNodeWithText("请输入以 .json 结尾的 HTTPS 清单地址").assertExists()
            ui.onNodeWithText("恢复默认").performClick()
            ui.onNodeWithText(DEFAULT_REPOSITORY).assertExists()
            ui.onNodeWithText("取消").performClick()
            assertEquals(custom, RepositorySource(prefs).url)
            edit()
            ui.onNodeWithText("恢复默认").performClick()
            ui.onNodeWithText("保存").performClick()
            ui.waitForIdle()
            assertFalse(prefs.contains("manifest"))
            assertEquals("https://epmanifest.iccmc.cc/eprv/manifest.json", RepositorySource(prefs).url)
        } finally { prefs.edit().clear().apply() }
    }

    @Test fun systemUpdateUsesSameSourceMenu() {
        ui.setContent { MaterialTheme { WirelessToolPage("ota") {} } }
        ui.onNodeWithText("清单地址").assertDoesNotExist()
        ui.onNodeWithContentDescription("更多操作").performClick()
        ui.onNodeWithText("软件源").performClick()
        ui.onNodeWithText("清单地址").assertExists()
        ui.onNodeWithText("取消").performClick()
    }

    @Test fun refreshFromMenuReloadsVisibleRepository() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("source-refresh-test", 0)
        val online = androidx.compose.runtime.mutableStateOf(true)
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val url = "http://127.0.0.1:${server.localPort}/manifest.json"
            prefs.edit().putString("manifest", url).apply()
            val source = RepositorySource(prefs)
            thread(isDaemon = true) {
                for (channel in listOf("first", "second")) {
                    val client = try { server.accept() } catch (_: java.net.SocketException) { return@thread }
                    client.use {
                        val input = it.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) Unit
                        val body = """{"schema":3,"channel":"$channel","packages":[],"firmware":[]}"""
                        it.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\n" +
                            "Content-Length: ${body.length}\r\n\r\n$body").encodeToByteArray())
                    }
                }
            }
            try {
                ui.setContent {
                    MaterialTheme { Column {
                        RepositoryMenu(source, enabled = true)
                        if (online.value) RepositoryPanel(source, null, true) {}
                    } }
                }
                awaitText("first · 全部平台 · 0 个软件包")
                ui.onNodeWithContentDescription("刷新软件源").assertDoesNotExist()
                ui.onNodeWithText("刷新软件源").assertDoesNotExist()
                ui.onNodeWithContentDescription("更多操作").performClick()
                ui.onNodeWithText("刷新软件源").performClick()
                awaitText("second · 全部平台 · 0 个软件包")
                ui.runOnIdle { online.value = false }
                ui.onNodeWithContentDescription("更多操作").performClick()
                ui.onNodeWithText("软件源").assertExists()
                ui.onNodeWithText("刷新软件源").assertDoesNotExist()
            } finally { prefs.edit().clear().apply() }
        }
    }

    private fun withPackage(dev: Fixture, bytes: ByteArray = packageBytes, test: (File) -> Unit) {
        val file = File.createTempFile("test-", ".eppk", InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        try {
            file.writeBytes(bytes)
            ui.setContent {
                MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                    val incoming = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<Uri?>(Uri.fromFile(file)) }
                    PackageControls(dev, system = false, incoming = incoming.value, onConsumed = { incoming.value = null })
                } }
            }
            test(file)
        } finally { file.delete() }
    }

    private fun awaitText(label: String) {
        ui.waitUntil(6000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun committedUpdateDropsOldActionsUntilCatalogRetry() {
        val dev = Fixture().apply { installedVersion = "0-r1" }
        withPackage(dev) {
            awaitText("更新")
            ui.onNodeWithText("视频播放器  0").assertExists()
            ui.runOnIdle { dev.failNextCatalog = true }
            ui.onNodeWithText("更新").assertIsEnabled().performClick()
            awaitText("应用已更新。未能更新列表，请刷新。")
            ui.onNodeWithText("完成").performClick()
            ui.onNodeWithText("未能更新列表，请刷新。").assertExists()
            ui.onNodeWithText("视频播放器  0").assertDoesNotExist()
            ui.onNodeWithText("移除").assertDoesNotExist()
            ui.onNodeWithText("查询上次任务").assertDoesNotExist()
            ui.onNodeWithText("重新读取设备").assertIsEnabled().performClick()
            awaitText("视频播放器  1")
            ui.onNodeWithText("移除").assertIsEnabled()
            ui.onNodeWithText("重新读取设备").assertDoesNotExist()
            assertEquals("1-r2", dev.installedVersion)
            assertEquals(1, dev.prepares)
            assertEquals(1, dev.uploads)
            assertEquals(1, dev.installs)
        }
    }

    @Test fun successfulRefreshImmediatelyShowsNewVersion() {
        val dev = Fixture().apply { installedVersion = "0-r1" }
        withPackage(dev) {
            awaitText("更新")
            ui.onNodeWithText("更新").assertIsEnabled().performClick()
            awaitText("应用已更新。")
            ui.onNodeWithText("完成").performClick()
            awaitText("视频播放器  1")
            ui.onNodeWithText("移除").assertIsEnabled()
            ui.onNodeWithText("重新读取设备").assertDoesNotExist()
            assertEquals(1, dev.installs)
        }
    }

    @Test fun receivedEppkNeedsExplicitDowngradeApproval() {
        val dev = Fixture()
        withPackage(dev) { file ->
            awaitText("确认降级")
            ui.onNodeWithText("播放测试文件").assertIsDisplayed()
            ui.onNodeWithText("预检").assertDoesNotExist()
            ui.onNodeWithText("2-r0 → 1-r2", substring = true).assertExists()
            ui.onNodeWithText("SD 卡").performClick()
            ui.onNodeWithText("安装").assertExists()
            ui.onNodeWithText("系统盘").performClick()
            assertEquals(0, dev.prepares)
            file.delete()
            ui.onNodeWithText("确认降级").performClick()
            awaitText("应用已降级。")
            assertEquals(1, dev.installs)
            ui.onNodeWithText("完成").performClick()
            ui.onNodeWithText("播放测试文件").assertDoesNotExist()
        }
    }

    @Test fun stopsBeforeUploadIfPrepareBindsAnotherCard() {
        val dev = Fixture()
        withPackage(dev) {
            awaitText("SD 卡")
            ui.onNodeWithText("SD 卡").performClick()
            dev.preparedMount = 2147483691L
            ui.onNodeWithText("安装").performClick()
            awaitText("设备已重启或 SD 卡已改变，请刷新后重新选择。")
            assertEquals(1, dev.prepares)
            assertEquals(0, dev.uploads)
            assertEquals(0, dev.installs)
            ui.onNodeWithText("查询上次任务").assertDoesNotExist()
        }
    }

    @Test fun invalidPackageFailsBeforeTransfer() {
        val dev = Fixture()
        withPackage(dev, packageBytes.copyOf(32)) {
            awaitText("无法打开软件包")
            ui.onNodeWithText("安装").assertDoesNotExist()
            ui.onNodeWithText("确定").performClick()
            assertEquals(0, dev.prepares)
        }
    }

    @Test fun cancelAfterDeviceReportsNewerVersion() {
        val dev = Fixture(oldCatalog = true)
        withPackage(dev) {
            awaitText("安装")
            ui.waitUntil(5000) { ui.onAllNodesWithContentDescription("视频播放器 图标").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("安装").performClick()
            awaitText("确认降级")
            ui.onNodeWithText("取消").performClick()
            ui.onNodeWithText("确认降级").assertDoesNotExist()
            assertEquals(1, dev.installs)
            assertFalse(dev.request!!.optBoolean("allowDowngrade"))
        }
    }

    @Test fun displayInstalledPackageAndConfirmRemoval() {
        val dev = Fixture()
        ui.setContent {
            MaterialTheme { AppsScreen(dev) }
        }
        ui.onNodeWithText("本机").assertDoesNotExist()
        ui.onNodeWithText("用户应用").assertDoesNotExist()
        ui.onNodeWithText("版本清单已更新").assertDoesNotExist()
        ui.onNodeWithText("USB").assertDoesNotExist()
        ui.onNodeWithText("选择 .eppk 应用包").assertDoesNotExist()
        ui.onNodeWithContentDescription("更多操作").performClick()
        ui.onNodeWithText("选择 .eppk 应用包").assertExists()
        ui.onNodeWithText("软件源").assertExists()
        ui.onNodeWithText("读取已安装应用").performClick()
        ui.onNodeWithText("主界面", substring = true).assertDoesNotExist()
        ui.onNodeWithText("视频播放器  2").assertExists()
        ui.onNodeWithText("播放视频文件").assertExists()
        ui.waitUntil(5000) { ui.onAllNodesWithContentDescription("视频播放器 图标").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("移除").performScrollTo().performClick()
        ui.onNodeWithText("取消").performClick()
        assertNull(dev.request)
        ui.onNodeWithText("移除").performClick()
        ui.onAllNodesWithText("移除").onLast().performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText("尚未安装应用").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("视频播放器  2").assertDoesNotExist()
        ui.onNodeWithText("移除").assertDoesNotExist()
    }
}
