package cc.iccmc.epassnext.manager.repository

import org.junit.Assert.*
import org.junit.Test

class ManagerReleaseTest {
    private val app = "cc.iccmc.epassnext.manager"
    private val manifest = """{"applicationId":"$app","versionCode":2,"versionName":"0.1.1",
        "apkUrl":"https://epmanifest.iccmc.cc/android/ePass-Next-0.1.1.apk","bytes":5000000,
        "sha256":"${"a".repeat(64)}","certificateSha256":"${"b".repeat(64)}","changelog":"更新"}"""

    @Test fun updateUsesVersionCode() {
        val item = ManagerRelease.parse(manifest, app)
        assertTrue(item.newerThan(1))
        assertFalse(item.newerThan(2))
        assertFalse(item.newerThan(3))
    }

    @Test fun rejectsAnotherAppOrDownloadHost() {
        for (bad in listOf(manifest.replace(app, "cc.iccmc.epassmanager"),
            manifest.replace("epmanifest.iccmc.cc","example.com"),manifest.replace("0.1.1.apk","0.1.2.apk"))) {
            assertThrows(IllegalArgumentException::class.java) { ManagerRelease.parse(bad, app) }
        }
    }

    @Test fun onlyIntermediateNotesAreIncluded() {
        val data = manifest.dropLast(1) + ""","history":[{"versionCode":1,"versionName":"0.1.0","changelog":"旧版"}]}"""
        val item = ManagerRelease.parse(data, app)
        assertEquals(listOf("0.1.0" to "旧版"), item.between(0))
        assertTrue(item.between(1).isEmpty())
    }
}
