package cc.iccmc.epassnext.wireless

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking

class ReleaseBundleTest {
    private val device = JSONObject("""{"schema":3,"abi":1,"firmware":{"model":"ArkEPassNext R0.5","platform":"srgncity","arch":"riscv64","rootfs":"other"},
        "items":[{"selected":true,"package":"epass-drm-app","version":"1-r0"}]}""")

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun v2Table(): ByteArray {
        val result = ByteArray(0xc00) { 0xff.toByte() }
        val data = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
        fun row(name: String, type: Int, subtype: Int, offset: Int, size: Int) {
            data.putShort(0x50aa).put(type.toByte()).put(subtype.toByte()).putInt(offset).putInt(size)
                .put(name.encodeToByteArray().copyOf(16)).putInt(0)
        }
        row("nvs", 1, 2, 0x9000, 0x6000)
        row("otadata", 1, 0, 0xf000, 0x2000)
        row("phy_init", 1, 1, 0x11000, 0x1000)
        row("storage", 1, 0x82, 0x12000, 0x1d000)
        row("logo_meta", 1, 0x42, 0x2f000, 4096)
        row("boot_logo", 1, 0x41, 0x30000, 0x10000)
        row("ota_1", 0, 0x11, 0x40000, BMC_SLOT_SIZE)
        row("ota_0", 0, 0x10, 0x220000, BMC_SLOT_SIZE)
        val end = data.position()
        data.putShort(0xebeb.toShort())
        data.position(end + 16)
        data.put(MessageDigest.getInstance("MD5").digest(result.copyOf(end)))
        return result
    }

    private fun writeZip(target: File, damaged: String? = null, manifestPlatform: String = "srgncity",
                         componentAbi: Int = 1, omitted: String? = null,
                         defaults: List<String>? = null, bmc: ByteArray = bmcImage(),
                         declaredSize: Int? = null): RepoVersion {
        val packages = """{"schema":3,"platform":"srgncity","arch":"riscv64","abi":1,"platform_package":{},"items":[
            {"id":"drm_app","package":"epass-drm-app","name":"主界面","version":"2-r0",
             "compatibility":{"platforms":["srgncity"],"arch":["riscv64"],"abi":[$componentAbi]}}]}""".encodeToByteArray()
        val images = mapOf(
            "bmc" to ("esp/epass_bmc.bin" to bmc),
            "boot" to ("boot.itb" to testBootFit()),
            "rootfs" to ("rootfs.ubi" to "UBI#".encodeToByteArray().copyOf(131072)),
        ).filterKeys { it != omitted }
        val hashes = images.mapValues { sha(it.value.second) }
        val artifacts = JSONObject()
        for ((key, image) in images) {
            artifacts.put(image.first, JSONObject().put("bytes", image.second.size)
                .put("sha256", hashes.getValue(key)).put("ota_target", key))
        }
        val release = JSONObject("""{"board":"epass-next","platform":"$manifestPlatform",
            "packages":{"abi":1,"rootfs_id":"123","sha256":"${sha(packages)}"}}""").put("artifacts", artifacts)
        if (defaults != null) release.put("default_ota_targets", org.json.JSONArray(defaults))
        if (declaredSize != null) {
            release.put("esp_firmware", JSONObject().put("bmc_layout", 2)
                .put("bmc_bytes", declaredSize).put("version", TEST_FINAL_VERSION))
            artifacts.put("esp/partition-table.bin", JSONObject().put("bytes", 0xc00).put("sha256", sha(v2Table())))
        }
        ZipOutputStream(FileOutputStream(target)).use { out ->
            fun entry(name: String, data: ByteArray) {
                out.putNextEntry(ZipEntry(name))
                out.write(if (name == damaged) ByteArray(data.size) else data)
                out.closeEntry()
            }
            entry("release-manifest.json",release.toString().encodeToByteArray())
            entry("packages/packages.json",packages)
            if (declaredSize != null) entry("esp/partition-table.bin", v2Table())
            for ((name, bytes) in images.values) entry(name, bytes)
        }
        return RepoVersion("系统", "", "1", PackageCompatibility(setOf("srgncity"), "riscv64", emptySet()),
            RepoArtifact(URI("https://example.org/fw.zip"), target.length(), target.readBytes().sha256()),
            null, false, hashes.keys, "123", targetHashes = hashes,
            bmcArtifact = if (declaredSize == null) null else BmcArtifact(BmcImageKind.NEW, declaredSize))
    }

    @Test fun onlineAndLocalBundlesMustAgreeWithTheEmbeddedImage() {
        val zip = File.createTempFile("layout", ".zip")
        try {
            val large = taggedImage(false, BMC_SLOT_SIZE)
            val valid = writeZip(zip, bmc = large, declaredSize = large.size)
            val reader = ReleaseBundle(zip, device)
            for (source in listOf(null, valid)) {
                assertEquals(large.size, reader.allFirmware(source).single { it.target == OtaTarget.BMC }.data.size)
            }
            assertTrue(runCatching { reader.allFirmware(valid.copy(bmcArtifact = null)) }.isFailure)
            writeZip(zip, damaged = "esp/partition-table.bin", bmc = large, declaredSize = large.size)
            assertTrue(runCatching { ReleaseBundle(zip, device).allFirmware() }.isFailure)
            for ((bytes, size) in listOf(large to null, large to large.size - 1, taggedImage(true) to null,
                taggedImage(true) to 512, bmcImage() to 512)) {
                val remote = writeZip(zip, bmc = bytes, declaredSize = size)
                for (source in listOf(null, remote)) {
                    assertTrue(runCatching { ReleaseBundle(zip, device).allFirmware(source) }.isFailure)
                }
            }
        } finally { zip.delete() }
    }

    @Test fun migrationPersistsBeforeSwitchAndCanResumeWithoutTheNetwork() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("migration").toFile()
        try {
            val source = File(dir, "release.zip")
            val raw = writeZip(source, bmc = taggedImage(false), declaredSize = 512)
            val release = raw.copy(bmc = TEST_FINAL_VERSION, artifact = raw.artifact.copy(
                source = URI(DEFAULT_REPOSITORY).resolve("firmware/test.zip")))
            val bridge = taggedImage(true)
            val manifest = testMigrationManifest(bridge)
            val board = BmcBoard(TEST_OWNER, "srgncity", "test-old", BmcLayout.UNREPORTED, null, false)
            fun store() = MigrationStore(dir, TEST_OWNER)
            val fetched = mutableListOf<String>()
            suspend fun prepare(old: BmcBoard, repo: RepoVersion = release, blob: ByteArray = bridge) {
                store().prepare(old, repo, device, manifest, { artifact, output, _ ->
                    fetched += artifact.source.path
                    if (artifact.source.path.endsWith(".bin")) output.writeBytes(blob) else source.copyTo(output)
                }) {}
            }
            for (layout in listOf(BmcLayout.UNREPORTED, BmcLayout.OLD, BmcLayout.UNKNOWN))
                assertTrue(runCatching { prepare(board.copy(layout = layout, version = "unlisted")) }.isFailure)
            assertTrue(runCatching { prepare(board, raw.copy(bmc = TEST_FINAL_VERSION)) }.isFailure)
            assertTrue(fetched.isEmpty())
            assertTrue(runCatching { prepare(board, blob = taggedImage(false)) }.isFailure)
            assertFalse(store().active)
            fetched.clear()
            prepare(board)
            assertEquals(2, fetched.size)
            assertArrayEquals(bridge, store().bridgeImage(board).data)
            val ack = PendingBoot(TEST_OWNER, OtaAck(77, 3, 512, 512, 4, 3), "ota-reboot")
            val state = store().state().copy(phase = MigrationPhase.BRIDGE_COMMIT, boot = ack)
            store().checkpoint(state)
            assertEquals(state, store().state())
            switchLayout(state, store()::checkpoint) { throw java.io.IOException("reply lost") }
            assertEquals(MigrationPhase.SWITCH_SENT, store().state().phase)
            assertNull(store().state().boot)
            assertFalse(MigrationStore(dir, "ffeeddccbbaa").active)
            assertTrue(store().images().any { it.target == OtaTarget.BMC })
            store().target.appendBytes(byteArrayOf(0))
            assertTrue(runCatching { store().images() }.isFailure)
            assertTrue(runCatching { store().complete(device) }.isFailure)
            assertTrue(store().active)
            val current = JSONObject(device.toString())
            current.getJSONObject("firmware").put("bmc_version", TEST_FINAL_VERSION).put("rootfs", release.rootfs).put("ready", true)
            store().complete(current)
            assertFalse(store().active)
        } finally { dir.deleteRecursively() }
    }

    @Test fun readOnlyVersionComparisonDoesNotNeedPackagePayloads() {
        val zip = File.createTempFile("epass-bundle", ".zip")
        try {
            writeZip(zip)
            val component = ReleaseBundle(zip, device).components.single()
            assertEquals("1-r0", component.current)
            assertEquals("2-r0", component.version)
            assertEquals("1-r0 → 2-r0", component.comparison)
            for (name in listOf("release-manifest.json", "packages/packages.json")) {
                writeZip(zip, name)
                assertTrue(name, runCatching { ReleaseBundle(zip, device) }.isFailure)
            }
        } finally { zip.delete() }
    }

    @Test fun checkFirmwareAndLoaderBeforeUploading() {
        val zip = File.createTempFile("firmware", ".zip")
        try {
            val otherAbi = JSONObject(device.toString()).put("abi",2)
            fun release() = ReleaseBundle(zip, otherAbi)
            writeZip(zip)
            assertEquals("2-r0", release().components.single().version)
            val images = release().allFirmware()
            assertEquals(setOf(OtaTarget.BMC, OtaTarget.BOOT, OtaTarget.ROOTFS), images.map { it.target }.toSet())
            val otherModel = JSONObject(device.toString())
            otherModel.getJSONObject("firmware").put("model", "ArkEPassNext R0.6")
            assertEquals(OtaTarget.BOOT, ReleaseBundle(zip, otherModel).firmware(OtaTarget.BOOT).target)
            for ((key, value) in mapOf("platform" to "testcity", "arch" to "armhf")) {
                val wrong = JSONObject(device.toString())
                wrong.getJSONObject("firmware").put(key, value)
                assertTrue(runCatching { ReleaseBundle(zip,wrong) }.isFailure)
            }
            writeZip(zip, manifestPlatform = "testcity")
            assertTrue(runCatching { release() }.isFailure)
            writeZip(zip, componentAbi = 2)
            assertTrue(runCatching { release() }.isFailure)
            for ((name, target) in mapOf("esp/epass_bmc.bin" to OtaTarget.BMC, "boot.itb" to OtaTarget.BOOT,
                "rootfs.ubi" to OtaTarget.ROOTFS)) {
                writeZip(zip, name)
                assertTrue(runCatching { release().allFirmware() }.isFailure)
                assertTrue(name,runCatching { release().firmware(target) }.isFailure)
            }
        } finally { zip.delete() }
    }

    @Test fun localAndMatchingRemoteCannotOmitSystemOrDeclaredDefaultTargets() {
        val zip = File.createTempFile("partial-release", ".zip")
        try {
            for (missing in listOf("rootfs", "boot", "bmc")) {
                val defaults = listOf("boot", "rootfs", missing).distinct()
                val remote = writeZip(zip, omitted = missing, defaults = defaults)
                val bundle = ReleaseBundle(zip, device)
                for (source in listOf(null, remote)) {
                    val failure = assertThrows(IllegalArgumentException::class.java) { bundle.allFirmware(source) }
                    assertTrue(failure.message.orEmpty().contains(missing))
                }
            }
            writeZip(zip, omitted = "rootfs")
            val partial = ReleaseBundle(zip, device)
            assertThrows(IllegalArgumentException::class.java) { partial.allFirmware() }
            assertEquals(OtaTarget.BOOT, partial.firmware(OtaTarget.BOOT).target)
            val remote = writeZip(zip, omitted = "bmc", defaults = listOf("boot", "rootfs"))
            assertEquals(listOf(OtaTarget.BOOT, OtaTarget.ROOTFS),
                ReleaseBundle(zip, device).allFirmware(remote).map { it.target })
        } finally { zip.delete() }
    }

    @Test fun readBuildrootReleaseIfProvided() {
        val path = System.getenv("EPASS_TEST_RELEASE")
        assumeTrue(!path.isNullOrEmpty())
        val zip = File(requireNotNull(path))
        val release = ReleaseBundle(zip,device)
        assertEquals(4, release.allFirmware().size)
        val setup = release.components.single { it.id == "quick_start" }
        assertEquals("快速上手", setup.title)
        assertEquals("2", setup.displayVersion)
        assertTrue(setup.description.isNotEmpty())
        assertEquals("主界面", release.components.single { it.id=="drm_app" }.title)
        assertEquals(setOf("drm_app","usb","files","display","fonts","quick_start","wifi_display"),
            release.components.map { it.id }.toSet())
        ZipFile(zip).use { archive ->
            assertFalse(archive.entries().asSequence().any { it.name.endsWith(".eppk", true) })
        }
        for (target in OtaTarget.entries) {
            val image = release.firmware(target)
            assertEquals(target, image.target)
        }
    }
}
