package cc.iccmc.epassnext.wireless

import java.io.File
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class EppkReaderTest {
    private fun images(): File {
        val release = System.getenv("EPASS_TEST_RELEASE")
        assumeTrue(!release.isNullOrBlank())
        val dir = requireNotNull(File(requireNotNull(release)).parentFile)
        assumeTrue(File(dir, "apps/packages.json").isFile && File(dir, "packages/packages.json").isFile)
        return dir
    }

    @Test fun checksDeviceBeforeOfferingInstall() {
        val catalog = JSONObject("""{"schema":3,"abi":1,"firmware":{"platform":"srgncity","arch":"riscv64","model":"ArkEPassNext R0.5"},"sdMount":0,"items":[
            {"id":"fonts","source":"rom","package":"epass-fonts","version":"2-r1","name":"系统字体"}
        ]}""")
        val spec = PackageCompatibility(setOf("srgncity"), "riscv64", setOf(1,3))
        val component = Eppk("fonts", "epass-fonts", "2-r0", spec, "fonts", "")
        assertEquals(InstallTarget("系统字体", "2-r1", true), component.target(catalog, true, "nand", null))
        catalog.getJSONObject("firmware").put("model", "ArkEPassNext R0.6")
        assertEquals(InstallTarget("系统字体", "2-r1", true), component.target(catalog, true, "nand", null))
        assertThrows(IllegalArgumentException::class.java) { component.target(null, false, "nand", null) }
        val app = Eppk("demo", "epass-demo", "1-r0", spec, "演示", "", "5794ae54-c5b6-4d78-8cdd-6cb5fa4f48d2", true)
        assertNull(app.target(catalog, false, "nand", null).current)
        assertThrows(IllegalArgumentException::class.java) { app.target(catalog, true, "nand", null) }
        assertThrows(IllegalArgumentException::class.java) { app.target(catalog, false, "sd", null) }
        for (bad in listOf(spec.copy(abi=setOf(2)), spec.copy(platforms=setOf("testcity")), spec.copy(arch="armhf"))) {
            assertThrows(IllegalArgumentException::class.java) { app.copy(compatibility=bad).target(catalog, false, "nand", null) }
        }
        catalog.getJSONArray("items").put(JSONObject("""{"id":"demo","source":"nand","package":"epass-demo",
            "uuid":"312bb91e-7f02-4348-bc07-9e4d5156fbbc","version":"1-r0"}"""))
        assertThrows(IllegalArgumentException::class.java) { app.target(catalog, false, "nand", null) }
    }

    @Test fun matchesBuiltPackages() {
        for (source in listOf("apps", "packages")) {
            val dir = File(images(), source)
            val items = JSONObject(File(dir, "packages.json").readText()).getJSONArray("items")
            for (i in 0 until items.length()) {
                val row = items.getJSONObject(i)
                val info = readEppk(File(dir, row.getString("file")))
                assertEquals(row.getString("id"), info.id)
                assertEquals(row.getString("package"), info.pkg)
                assertEquals(row.getString("version"), info.version)
                assertEquals(PackageCompatibility.parse(row.getJSONObject("compatibility")), info.compatibility)
                assertEquals(row.getString("description"), info.description)
                if (row.getString("kind") == "app") {
                    assertEquals(row.getString("name"), info.name)
                    assertEquals(row.getString("uuid"), info.uuid)
                    assertEquals(row.getString("app_ver"), info.displayVersion)
                    if (row.getString("icon").isEmpty()) {
                        assertNull(info.id, info.icon)
                    } else {
                        assertTrue(info.id, info.icon?.isNotEmpty() == true)
                    }
                } else assertNull(info.uuid)
            }
        }
    }

    @Test fun verifiesDisjointNativeDependencies() {
        assertEquals(setOf(1,3), apkAbis(listOf(5 to 1, 17 to 2, 3 to 3)))
        for (bad in listOf(listOf(5 to 1),listOf(0 to 1, 0 to 2),listOf(5 to 1, 3 to 5,17 to 5))) {
            assertTrue(runCatching { apkAbis(bad) }.isFailure)
        }
        val fixture = System.getenv("EPASS_TEST_MULTI")
        if (!fixture.isNullOrBlank()) {
            assertEquals(PackageCompatibility(setOf("srgncity","testcity"), "riscv64", setOf(1,3)),
                readEppk(File(fixture)).compatibility)
        }
    }

    @Test fun applicationMayOmitSupportOrNarrowItsDeclarationsToRelevantFields() {
        val spec = PackageCompatibility(setOf("srgncity","testcity"), "riscv64", setOf(1,3))
        spec.checkConfig(JSONObject())
        spec.checkConfig(JSONObject("""{"compatibility":{"platforms":["testcity","srgncity"],"abi":[3,1]}}"""))
        for (bad in listOf("""{"platforms":["srgncity"]}""", """{"abi":[1,2]}""",
                """{"arch":["armhf"]}""", """{"screens":["720x1280"]}""")) {
            assertTrue(runCatching { spec.checkConfig(JSONObject().put("compatibility", JSONObject(bad))) }.isFailure)
        }
    }

    @Test fun rejectsTruncationAndCorruptionEvenWithoutRepository() {
        val bytes = File(images(), "apps").listFiles()!!.first { it.name.endsWith(".eppk") }.readBytes()
        val file = File.createTempFile("broken-", ".eppk")
        try {
            val inflater = Inflater(true)
            val raw = try { InflaterInputStream(bytes.inputStream(4, bytes.size - 4), inflater).readBytes() }
                finally { inflater.end() }
            file.writeBytes(raw)
            val info = readEppk(file)
            assertNotNull(info.uuid)
            for (invalid in listOf(bytes.copyOf(4), bytes.copyOf(bytes.size - 1), bytes + 0,
                raw.copyOf().also { it[24] = 0 }, raw.copyOf().also { it[it.size - 10]++ }, raw + 0)) {
                file.writeBytes(invalid)
                assertThrows(IllegalArgumentException::class.java) { readEppk(file) }
            }
        } finally { file.delete() }
    }
}
