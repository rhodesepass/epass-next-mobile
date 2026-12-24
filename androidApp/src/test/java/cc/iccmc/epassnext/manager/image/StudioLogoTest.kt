package cc.iccmc.epassnext.manager.image

import cc.iccmc.epassnext.image.BootLogo
import org.junit.Assert.*
import org.junit.Test
import java.util.zip.GZIPInputStream
import kotlin.random.Random

class StudioLogoTest {
    @Test fun exactPaletteMatchesSrgnbootByteLayout() {
        val pixels = IntArray(BootLogo.WIDTH * BootLogo.HEIGHT) { if (it % BootLogo.WIDTH < 360) 0xffb88243.toInt() else 0xff102940.toInt() }
        val logo = StudioLogo.encode(pixels, 16, BootLogo.LIMIT)
        val raw = GZIPInputStream(logo.gzip.inputStream()).use { it.readBytes() }
        assertEquals(1024 + pixels.size, raw.size)
        assertArrayEquals(byteArrayOf(0x43, 0x82.toByte(), 0xb8.toByte(), -1, 0x40, 0x29, 0x10, -1),
            raw.copyOf(8))
        assertTrue((0 until 256).all { raw[4 * it + 3] == (-1).toByte() })
        assertEquals(0, raw[1024].toInt())
        assertEquals(1, raw[1024 + 360].toInt())
        assertArrayEquals(pixels, logo.pixels)
        assertEquals(1, logo.block)
    }

    @Test fun noisyPhotoFitsRealCapacityAndPreviewMatchesPayload() {
        val random = Random(17)
        val pixels = IntArray(BootLogo.WIDTH * BootLogo.HEIGHT) { random.nextInt() or (0xff shl 24) }
        val logo = StudioLogo.encode(pixels, 16, 12000)
        val raw = GZIPInputStream(logo.gzip.inputStream()).use { it.readBytes() }
        assertTrue(logo.gzip.size <= 12000)
        assertTrue(logo.block > 1)
        assertTrue(logo.colors in 1..16)
        for (i in pixels.indices step 631) {
            val offset = (raw[1024 + i].toInt() and 255) * 4
            val argb = (0xff shl 24) or ((raw[offset + 2].toInt() and 255) shl 16) or
                ((raw[offset + 1].toInt() and 255) shl 8) or (raw[offset].toInt() and 255)
            assertEquals(argb, logo.pixels[i])
        }
    }

    @Test fun smallerCapacityCannotPublishAnUnseenFallback() {
        val random = Random(817)
        val pixels = IntArray(480 * 480) { if (random.nextBoolean()) -1 else 0xff000000.toInt() }
        val preview = StudioLogo.encode(pixels, 16, 65536)
        val device = LogoStatus("default", 65536, 0, 0)
        assertTrue(device.acceptsPreview(preview))
        val smaller = device.copy(capacity = 1024)
        assertFalse(smaller.acceptsPreview(preview))
        val replacement = StudioLogo.encode(pixels, 16, smaller.capacity)
        assertTrue(smaller.acceptsPreview(replacement))
        assertFalse(preview.pixels.contentEquals(replacement.pixels))
    }

    @Test fun singleColorFallbackDecodesAtTightCapacity() {
        val random = Random(17)
        val pixels = IntArray(BootLogo.WIDTH * BootLogo.HEIGHT) { random.nextInt() or (0xff shl 24) }
        val logo = StudioLogo.encode(pixels, 16, 300)
        val raw = GZIPInputStream(logo.gzip.inputStream()).use { it.readBytes() }
        assertTrue(logo.gzip.size <= 300)
        assertEquals(1024 + 480 * 480, raw.size)
        assertTrue((0 until 256).all { raw[4 * it + 3] == (-1).toByte() })
        assertTrue(raw.drop(1024).all { it == 0.toByte() })
        assertEquals(1, logo.colors)
        assertEquals(480, logo.block)
        assertThrows(IllegalArgumentException::class.java) { StudioLogo.encode(pixels, 16, 1) }
    }

    @Test fun checksUploadAcknowledgementBeforeReportingSuccess() {
        val asset = StudioLogo(byteArrayOf(1, 2, 3), intArrayOf(), 2, 1)
        val status = LogoStatus.parse("""{"source":"custom","capacity":65536,"gzip_len":3,"gzip_crc32":${asset.crc}}""")
        status.verify(asset)
        assertThrows(IllegalStateException::class.java) { status.copy(source = "default").verify(asset) }
        assertThrows(IllegalStateException::class.java) { status.copy(gzipLength = 4).verify(asset) }
        assertThrows(IllegalStateException::class.java) { status.copy(crc = 42).verify(asset) }
        listOf("65537", "0.5", "\"65536\"", "-1").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                LogoStatus.parse("""{"source":"custom","capacity":$invalid,"gzip_len":3,"gzip_crc32":0}""")
            }
        }
    }
}
