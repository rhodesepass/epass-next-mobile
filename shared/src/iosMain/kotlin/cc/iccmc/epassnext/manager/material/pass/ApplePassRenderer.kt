@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package cc.iccmc.epassnext.manager.material.pass

import cc.iccmc.epassnext.manager.model.OverlayType
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create
import platform.posix.memcpy

/** Bulk transfers keep a full 720 × 1280 frame out of per-pixel Swift/Kotlin calls. */
class ApplePassRenderer {
    private val session = OpinfoSession()
    private val images = mutableMapOf<String, ArgbImage>()
    var offsetY = 0
        private set

    @Throws(Exception::class)
    fun addImage(key: String, width: Int, height: Int, argb: NSData) {
        require(width in 1..720 && height in 1..1280 && argb.length == (width * height * 4).toULong())
        val pixels = IntArray(width * height)
        pixels.usePinned { memcpy(it.addressOf(0), argb.bytes, argb.length) }
        images[key] = ArgbImage(pixels, width, height)
    }

    @Throws(Exception::class)
    fun prepare(
        template: String, text: Map<String, String>, color: Long, rating: Int, opaque: Boolean,
        durationMs: Long, name: String, description: String, assets: Map<String, NSData>, raster: GlyphRasterizer,
    ) {
        val type = OverlayType.entries.first { it.token == template }
        val decoded = OverlayDecodedImages(
            classIcon = images["operator_class_icon"], logo = images["logo"], icon = images["icon"],
            schoolLogo = images["school_logo"], clubLogo = images["club_logo"], fullImage = images["image"],
        )
        val model = PassOverlay(type, text, color, rating, opaque, durationMs, decoded.fullImage != null)
        val c8 = PassArtwork.loadSet { key ->
            val data = assets.getValue(key)
            require(data.length in 8uL..(1024uL * 1024uL))
            ByteArray(data.length.toInt()).also { bytes ->
                bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
            }
        }
        session.prepare(model, name, description, decoded, c8, raster)
        images.clear()
    }

    @Throws(Exception::class)
    fun frame(elapsedUs: Long, exitMs: Int): NSData? {
        val result = session.render(elapsedUs, exitMs)
        offsetY = result.offsetY
        if (!result.visible) return null
        return session.argb32.usePinned {
            NSData.create(bytes = it.addressOf(0), length = (session.argb32.size * 4).toULong())
        }
    }

    companion object {
        fun line(width: Int, height: Int, baseline: Int, alpha: NSData): RasterizedLine {
            if (width !in 1..2048 || height !in 1..512 || alpha.length != (width * height).toULong()) {
                return RasterizedLine(1, 1, 0, ByteArray(1))
            }
            val coverage = ByteArray(width * height)
            coverage.usePinned { memcpy(it.addressOf(0), alpha.bytes, alpha.length) }
            return RasterizedLine(width, height, baseline, coverage)
        }
    }
}
