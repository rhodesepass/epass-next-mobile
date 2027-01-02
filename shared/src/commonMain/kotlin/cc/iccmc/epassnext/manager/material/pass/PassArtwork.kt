package cc.iccmc.epassnext.manager.material.pass

import cc.iccmc.epassnext.manager.model.OverlayType

/** The renderer accepts decoded artwork, independent of the platform's file or image handles. */
class PassOverlay(
    val type: OverlayType,
    val text: Map<String, String> = emptyMap(),
    val color: Long = type.accent,
    val rating: Int = 0,
    val opaquePanel: Boolean = false,
    val durationMs: Long = 500L,
    val fullImage: Boolean = false,
)

class C8Asset(
    val width: Int,
    val height: Int,
    val pixels: ByteArray,
)

class C8AssetSet(
    val akBar: C8Asset,
    val btmLeftBar: C8Asset,
    val topLeftRect: C8Asset,
    val topLeftRhodes: C8Asset,
    val topRightBar: C8Asset,
    val topRightArrow: C8Asset,
)

object PassArtwork {
    fun loadSet(read: (String) -> ByteArray): C8AssetSet =
        C8AssetSet(
            akBar = parseC8(read("ak_bar_2x.c8")),
            btmLeftBar = parseC8(read("btm_left_bar_2x.c8")),
            topLeftRect = parseC8(read("top_left_rect_2x.c8")),
            topLeftRhodes = parseC8(read("top_left_rhodes_2x.c8")),
            topRightBar = parseC8(read("top_right_bar_2x.c8")),
            topRightArrow = parseC8(read("top_right_arrow_2x.c8")),
        )

    private fun parseC8(bytes: ByteArray): C8Asset {
        require(
            bytes.size >= 8 &&
                (bytes[0].toInt() and 0xFF) == 0x43 &&
                (bytes[1].toInt() and 0xFF) == 0x38 &&
                (bytes[2].toInt() and 0xFF) == 0x41 &&
                (bytes[3].toInt() and 0xFF) == 0x00,
        ) { "无效的 .c8 资源头" }
        val width = (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8)
        val height = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
        require(width in 1..720 && height in 1..1280)
        val expected = width * height
        require(bytes.size >= 8 + expected) { "截断的 .c8 资源" }
        return C8Asset(
            width = width,
            height = height,
            pixels = bytes.copyOfRange(8, 8 + expected),
        )
    }
}
