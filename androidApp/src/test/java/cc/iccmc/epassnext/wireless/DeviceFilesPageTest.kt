package cc.iccmc.epassnext.wireless

import org.junit.Assert.*
import org.junit.Test

class DeviceFilesPageTest {
    @Test fun newFolderStaysUnderTheCurrentDirectory() {
        assertEquals("/资料", deviceChildPath("/", "资料"))
        assertEquals("/sd/音乐/现场 1", deviceChildPath("/sd/音乐", "现场 1"))
        for (name in listOf("资料", "现场 1", ".config", "a..b", "音".repeat(85)))
            assertNull(name, folderNameError("/sd", name))
        for (name in listOf("", "  ", ".", "..", "/root", "../test", "a/b", "a\\b", "a\u0000b", "a\nb",
                "x".repeat(256), "音".repeat(86)))
            assertNotNull(name, folderNameError("/sd", name))
    }

    @Test fun newFolderFitsTheUtf8FrameIncludingParentAndSeparator() {
        val parent = "/${"a".repeat(238)}".repeat(8)
        assertEquals(1916, deviceChildPath(parent, "图").encodeToByteArray().size)
        assertNull(folderNameError(parent, "图"))
        assertNotNull(folderNameError(parent, "图1"))
    }

    @Test fun defaultDirectoryDoesNotRestrictNavigation() {
        for (path in listOf("/", "/root", "/sd/音乐", "/lib/libatomic.so")) assertTrue(validDevicePath(path))
        for (path in listOf("", "root", "/root/..", "/sd//a", "/./a")) assertFalse(validDevicePath(path))
    }

    @Test fun openPathChecksUtf8BytesIncludingSeparators() {
        val parent = "/${"a".repeat(238)}".repeat(8)
        for (name in listOf("abc", "图")) {
            val path = "$parent/$name"
            assertEquals(1916, path.encodeToByteArray().size)
            assertTrue(validDevicePath(path))
            assertFalse(validDevicePath("${path}1"))
            assertEquals("设备路径过长", devicePathError("${path}1"))
        }
    }

    @Test fun onlyPrefetchNearTheEndOfAnIdleList() {
        assertFalse(shouldLoadDirectory(40, 34, 40L, false))
        assertTrue(shouldLoadDirectory(40, 35, 40L, false))
        assertTrue(shouldLoadDirectory(3, 2, 3L, false))
        assertFalse(shouldLoadDirectory(3, -1, 3L, false))
        assertFalse(shouldLoadDirectory(40, 39, 40L, true))
        assertFalse(shouldLoadDirectory(40, 39, null, false))
    }

    @Test fun offsetsAreBytePositions() {
        assertEquals(16L, parseFileOffset(" 0X10 ", 17))
        assertEquals(16L, parseFileOffset("16", 17))
        for (value in listOf("-1", "17", "0x11", "0x", "0xFFFFFFFFFFFFFFFF"))
            assertNull(parseFileOffset(value, 17))
    }

    @Test fun hexOffsetsRejectSignsAfterThePrefix() {
        for (value in listOf("0x+10000", "0X+f", "0x-0", "0X-00"))
            assertNull(value, parseFileOffset(value, 65537))
        assertEquals(65536L, parseFileOffset("0x10000", 65537))
        assertEquals(65535L, parseFileOffset(" 0XfFff ", 65537))
        assertEquals(0L, parseFileOffset("0x0", 1))
    }

    @Test fun hexRowsAlignPrintableAndPartialBytes() {
        val data = byteArrayOf(0, 32, 65, -1, 126, 127)
        assertEquals("00000600  00 20 41 ff  . A.", hexRow(data, 0, 4, 1536, 8))
        assertEquals("00000604  7e 7f        ~.", hexRow(data, 4, 4, 1536, 8))
        assertEquals("100000000  7e 7f  ~.", hexRow(data, 4, 2, 0xfffffffcL, 9))
    }
}
