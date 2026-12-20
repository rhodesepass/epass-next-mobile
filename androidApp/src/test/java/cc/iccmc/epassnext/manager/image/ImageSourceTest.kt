package cc.iccmc.epassnext.manager.image

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream

class ImageSourceTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun largePickerStreamIsCopiedWithABoundedBufferAndReleasedAfterDecodeFailure() {
        val length = 159 * 1024 * 1024
        var remaining = length
        var opens = 0
        val input = object : InputStream() {
            override fun read(): Int = error("unbuffered")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                check(buffer.size <= 65536)
                if (remaining == 0) return -1
                return minOf(remaining, length).also { remaining -= it }
            }
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            ImageCropper.withImageSource(tmp.root, { opens++; input }) {
                assertEquals(length.toLong(), it.length())
                error("bad image")
            }
        }
        assertEquals("bad image", failure.message)
        assertEquals(1, opens)
        assertTrue(tmp.root.list()!!.isEmpty())
    }

    @Test fun sampleBoundsDoNotOverflowAndSmallImagesStayAtNativeResolution() {
        for (side in listOf(1280, 2400, 2401, 4799, 9600, Int.MAX_VALUE)) {
            val sample = ImageCropper.calculateInSampleSize(720, side, 2400)
            assertTrue(sample > 0 && side <= sample * 2400L)
            if (side <= 2400) assertEquals(1, sample)
        }
    }
}
