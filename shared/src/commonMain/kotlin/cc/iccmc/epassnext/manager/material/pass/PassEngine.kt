package cc.iccmc.epassnext.manager.material.pass

import cc.iccmc.epassnext.manager.model.OverlayType
import kotlin.math.abs

// 对齐 drm_app_neo/src/prts/operators.c、src/overlay/opinfo.c 与 pass_cards.c 的通行证与图片叠加渲染引擎。

const val OPINFO_PASS_DURATION_US = 3_000_000L
const val PASS_END_MS = 3000
const val PASS_EXIT_MS = 500
const val PASS_STEP_US = 1_000_000L / 30L

private const val ICE = 0xFF8FEEFF.toInt()
private const val SKY = 0xFF3DBDFF.toInt()
private const val BLUE = 0xFF1175E4.toInt()
private const val SUN = 0xFFFFDF16.toInt()
private const val INK = 0xFF17191C.toInt()
private const val WHITE = 0xFFFFFFFF.toInt()

private val ARK_RECT_OFFSET_X = S(55)
private val ARK_BTM_INFO_OFFSET_X = S(70)
private val ARK_OPNAME_OFFSET_Y = S(415)
private val ARK_UPPERLINE_OFFSET_Y = S(455)
private val ARK_LOWERLINE_OFFSET_Y = S(475)
private val ARK_LINE_WIDTH = S(280)
private val ARK_OPCODE_OFFSET_Y = S(460)
private val ARK_STAFF_TEXT_OFFSET_Y = S(481)
private val ARK_CLASS_ICON_OFFSET_Y = S(525)
private val ARK_AK_BAR_OFFSET_Y = S(577)
private val ARK_AUX_TEXT_OFFSET_Y = S(592)
private val ARK_BARCODE_OFFSET_Y = S(450)
private val ARK_BARCODE_WIDTH = S(50)
private val ARK_BARCODE_HEIGHT = S(180)
private val ARK_TOP_RIGHT_ARROW_OFFSET_Y = S(100)
private const val ARK_CORNER_RADIUS = 192

private val ARK_LEFT_W = S(97)
private val ARK_LEFT_H = S(416)
private val ARK_RIGHT_W = S(64)
private val ARK_RIGHT_H = S(446)
private val ARK_X = ARK_BTM_INFO_OFFSET_X
private val ARK_Y = ARK_OPNAME_OFFSET_Y - S(5)
private val ARK_W = OVERLAY_WIDTH - ARK_X
private val ARK_H = OVERLAY_HEIGHT - ARK_Y
private const val ARK_ONE = 1024
private const val ARK_LEFT_END = 840
private const val ARK_RIGHT_END = 630
private const val ARK_BARCODE_END = 1440

class OverlayDecodedImages(
    val classIcon: ArgbImage? = null,
    val logo: ArgbImage? = null,
    val icon: ArgbImage? = null,
    val schoolLogo: ArgbImage? = null,
    val clubLogo: ArgbImage? = null,
    val fullImage: ArgbImage? = null,
)

data class RenderResult(
    val visible: Boolean,
    val offsetY: Int,
)

private class AcademyProfile(
    val familyName: String,
    val familyReading: String,
    val givenName: String,
    val englishName: String,
    val shortName: String,
    val school: String,
    val club: String,
    val birthday: String,
    val cv: String,
)

private class ArkEndfieldParams(
    val operatorName: String,
    val operatorCode: String,
    val barcodeText: String,
    val staffText: String,
    val auxText: String,
    val rhodesText: String,
    val topRightBarText: String,
    val opaquePanel: Boolean,
    val color: Int,
    val classImg: ArgbImage?,
    val logoImg: ArgbImage?,
)

private class ArkScanState(
    val params: ArkEndfieldParams,
    val nameW: Int,
    val staffW: Int,
    val codePoints: IntArray,
    val accent: Int,
    val ramp: IntArray,
    val left: C8Surface,
    val right: C8Surface,
    val barcode: C8Surface,
)

private enum class CardKind { THEME, BLUEARCHIVE, ENDFIELD }

private class CardRuntimeState(
    val kind: CardKind,
    val design: PassDesign?,
    art: C8Surface,
    accent: Int,
    hasLogo: Boolean = false,
    var railCells: Int = 0,
    var structured: Boolean = true,
) : PassCardState(art, accent, hasLogo)

fun isAcademyPass(desc: String): Boolean =
    desc == "Blue Archive." || desc == "Blue Archive" || desc.startsWith("Blue Archive - ")

fun isTalosPass(label: String?): Boolean {
    if (label.isNullOrEmpty()) return false
    val prefixLen = "ENDFIELD TALOS-II".length
    if (!label.startsWith("ENDFIELD TALOS-II") && !label.startsWith("ENDFILED TALOS-II")) {
        return false
    }
    return label.substring(prefixLen).all { it == ' ' || it == '\t' }
}

private fun safeStrcpyUtf8(text: String, cap: Int): String {
    if (text.isEmpty() || cap <= 1) return ""
    val bytes = text.encodeToByteArray()
    if (bytes.size < cap) return text
    var n = cap - 1
    while (n > 0 && (bytes[n].toInt() and 0xC0) == 0x80) {
        n--
    }
    return bytes.decodeToString(0, n)
}

private fun profileText(raw: String?, cap: Int): String {
    if (raw.isNullOrEmpty() || cap <= 1) return ""
    val trimmedStart = raw.trimStart(' ', '\t', '\r', '\n')
    val bytes = trimmedStart.encodeToByteArray()
    var n = bytes.size
    if (n >= cap) {
        n = cap - 1
        while (n > 0 && (bytes[n].toInt() and 0xC0) == 0x80) {
            n--
        }
    }
    while (n > 0) {
        val b = bytes[n - 1].toInt() and 0xFF
        if (b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D || b == 0x0B || b == 0x0C) {
            n--
        } else {
            break
        }
    }
    return bytes.decodeToString(0, n)
}

private fun cloneImage(img: ArgbImage?): ArgbImage? {
    if (img == null || img.width <= 0 || img.height <= 0 || img.pixels.isEmpty()) return null
    return ArgbImage(img.pixels.copyOf(), img.width, img.height)
}

private fun assetSurface(asset: C8Asset, pal: C8Palette): C8Surface =
    C8Surface(asset.pixels, asset.width, asset.height, pal)

private fun arkPhase(ms: Int, begin: Int, end: Int): Int {
    if (ms <= begin) return 0
    if (ms >= end) return ARK_ONE
    return ((ms - begin) * ARK_ONE) / (end - begin)
}

private fun arkOut(p: Int): Int {
    val rest = ARK_ONE - p
    return ARK_ONE - (rest * rest) / ARK_ONE
}

private fun arkScale(size: Int, p: Int): Int = (size * p) / ARK_ONE

private fun arkCopy(to: C8Surface, x: Int, y: Int, from: C8Surface, sy: Int, h: Int) {
    if (h <= 0) return
    fbCopyRect(from, 0, sy, from.width, h, to, x, y, from.width, h)
}

private fun arkTextWidth(text: String, role: FontRole, basePx: Int, raster: GlyphRasterizer): Int {
    val width = raster.measureWidth(text, role, S(basePx), 0) + S(3)
    return minOf(ARK_W, width)
}

private fun star(fb: C8Surface, x: Int, y: Int, r: Int) {
    if (r < 1) return
    for (i in -r..r) {
        val d = r - abs(i)
        val w = (d * d) / (r * 2)
        fbFillRect(fb, x - w, y + i, w * 2 + 1, 1, if (abs(i) > r / 2) ICE else WHITE)
    }
}

private fun shard(fb: C8Surface, x: Int, y: Int, r: Int, color: Int) {
    for (i in 0 until r) {
        fbFillRect(fb, x - i / 2, y + i, r - i, 1, color)
    }
}

private fun halo(fb: C8Surface, cx: Int, cy: Int, radius: Int, angle: Int, arc: Int) {
    if (radius < S(2) || arc == 0) return
    var x = cx
    var y = cy
    for (i in 0 until arc) {
        val a = (((angle - arc + i) % 360) + 360) % 360
        val u = (radius * lvTrigoSin(a + 90)) / 32_768
        val v = (radius * lvTrigoSin(a)) / 98_304
        x = cx + u
        y = cy + v - u / 4
        val pen = if (i < arc / 4) S(1) else S(2)
        fbFillRect(fb, x, y, pen, pen, if (i < arc / 4) SKY else ICE)
    }
    star(fb, x, y, S(5))
}

private fun studentRail(card: CardRuntimeState, name: String, raster: GlyphRasterizer) {
    if (name.isEmpty()) return
    val clean = profileGlyphs(name, FontRole.BODY, 12, raster, 199)
    val cps = clean.codePointsList()
    val count = cps.size
    if (count == 0) return
    val visible = minOf(count, 32)
    card.railCells = maxOf(14, visible)
    for (i in 0 until visible) {
        val glyph = if (i == visible - 1 && count > visible) "…" else glyphString(cps[i])
        val center = ((2 * i + 1) * 508) / (2 * card.railCells)
        themeText(card.art, 320, center - 6, 36, 12, glyph, WHITE, TextAlign.CENTER, raster)
    }
}

private fun academyArt(
    card: CardRuntimeState,
    academy: AcademyProfile,
    color: Int,
    schoolLogo: ArgbImage?,
    clubLogo: ArgbImage?,
    logo: ArgbImage?,
    raster: GlyphRasterizer,
) {
    val fb = card.art
    card.structured = true
    card.accent = color or (0xFF shl 24)
    var top = if (academy.familyReading.isNotEmpty()) 42 else 60
    if (academy.familyReading.isNotEmpty()) {
        themeText(fb, 8, top, 164, 20, academy.familyReading, WHITE, TextAlign.LEFT, raster)
        top += 30
    }
    if (academy.familyName.isNotEmpty()) {
        themeText(fb, 7, top, 172, 36, academy.familyName, WHITE, TextAlign.LEFT, raster)
        top += 40
    }
    if (academy.givenName.isNotEmpty()) {
        themeText(fb, 7, top, 172, 36, academy.givenName, WHITE, TextAlign.LEFT, raster)
        top += 40
    }
    top += 10
    if (academy.shortName.isNotEmpty()) {
        fbFillRect(fb, S(9), S(top + 4), S(7), S(7), card.accent)
        themeText(fb, 21, top, 154, 14, academy.shortName, WHITE, TextAlign.LEFT, raster)
        top += 20
    }
    if (academy.club.isNotEmpty()) {
        val width = (raster.measureWidth(academy.club, FontRole.BODY, S(12), 0) / UI_SCALE + 28).coerceIn(92, 171)
        for (i in 0 until S(17)) {
            fbFillRect(fb, S(8), S(top) + i, S(width) - i / 2, 1, WHITE)
        }
        themeText(fb, 12, top + 2, width - 16, 12, academy.club, INK, TextAlign.CENTER, raster)
        top += 20
    }
    if (academy.birthday.isNotEmpty()) {
        themeText(fb, 8, top, 169, 10, "BIRTHDAY  ${academy.birthday}", WHITE, TextAlign.LEFT, raster)
        top += 15
    }
    if (academy.cv.isNotEmpty()) {
        themeText(fb, 8, top, 169, 14, "CV  ${academy.cv}", WHITE, TextAlign.LEFT, raster)
    }
    studentRail(card, academy.englishName, raster)
    val hasClub = fitImage(fb, clubLogo, 94, 576, 112, 58)
    if (!fitImage(fb, schoolLogo, 8, 568, 80, 66) && academy.school.isNotEmpty()) {
        val y = if (hasClub) 545 else 606
        fbFillRect(fb, S(9), S(y - 6), S(29), S(2), card.accent)
        themeText(fb, 8, y, 198, 16, academy.school, WHITE, TextAlign.LEFT, raster)
    }
    card.hasLogo = fitImage(fb, logo, 224, 576, 132, 60)
}

private fun stripes(fb: C8Surface, x: Int, y: Int, count: Int, h: Int, color: Int) {
    for (i in 0 until count) {
        for (j in 0 until S(h)) {
            fbFillRect(fb, S(x + i * 6) + (S(h) - j) / 2, S(y) + j, S(3), 1, color)
        }
    }
}

private fun endfieldArt(card: CardRuntimeState, opt: ArkEndfieldParams, raster: GlyphRasterizer) {
    val fb = card.art
    for (y in 0 until S(34)) {
        fbFillRect(fb, 0, S(14) + y, S(154) - y / 2, 1, 0xE0000000.toInt())
    }
    stripes(fb, 9, 23, 3, 16, SUN)
    textLine(fb, 37, 19, 65, "ENDFIELD", FontRole.DISPLAY, 20, 18, WHITE, raster)
    fbFillRect(fb, S(100), S(23), S(1), S(16), 0x80FFFFFF.toInt())
    textLine(fb, 108, 24, 27, "TALOS-II", FontRole.DISPLAY, 12, 9, SUN, raster)
    if (opt.logoImg != null) {
        for (y in 0 until S(34)) {
            fbFillRect(fb, S(270) - y / 2, S(14) + y, S(108), 1, 0xC0000000.toInt())
        }
        fitImage(fb, opt.logoImg, 271, 14, 80, 34)
    }
    for (i in 0..36) {
        val y = S(68 + i * 11)
        val len = if (i % 6 != 0) S(3) else S(9)
        val c = if (i % 6 != 0) 0x80FFFFFF.toInt() else WHITE
        fbFillRect(fb, S(6), y, len, S(1), c)
        fbFillRect(fb, OVERLAY_WIDTH - S(6) - len, y, len, S(1), c)
        if (i % 12 == 0) {
            fbFillRect(fb, S(10), y - S(4), S(1), S(9), SUN)
            fbFillRect(fb, OVERLAY_WIDTH - S(11), y - S(4), S(1), S(9), SUN)
        }
    }

    for (y in 0 until S(176)) {
        val alpha = 32 + if (opt.opaquePanel) {
            themeScale(223, themePhase(y, 0, S(16)))
        } else {
            themeScale(184, themePhase(y, 0, S(95)))
        }
        val step = (255 - alpha) * C8PAL_THEME_RAMP_LEVELS
        val level = step / 255
        val hiAlpha = (255 * (C8PAL_THEME_RAMP_LEVELS - level)) / C8PAL_THEME_RAMP_LEVELS
        val loAlpha = (255 * (C8PAL_THEME_RAMP_LEVELS - level - 1)) / C8PAL_THEME_RAMP_LEVELS
        val hi = fb.pal.findExact(hiAlpha shl 24)
        val lo = fb.pal.findExact(loAlpha shl 24)
        if (hi >= 0 && lo >= 0) {
            val rowOff = fb.offset + (S(464) + y) * OVERLAY_WIDTH
            val bayerRow = FBDRAW_BAYER8[y and 7]
            val thresh = step % 255
            val loByte = lo.toByte()
            val hiByte = hi.toByte()
            for (x in 0 until OVERLAY_WIDTH) {
                fb.pixels[rowOff + x] = if (bayerRow[x and 7] * 4 < thresh) loByte else hiByte
            }
            continue
        }
        fbFillRect(fb, 0, S(464) + y, OVERLAY_WIDTH, 1, alpha shl 24)
    }

    fbFillRect(fb, S(16), S(480), S(61), S(14), SUN)
    textLine(fb, 21, 480, 52, "OPERATOR   /   ID", FontRole.DISPLAY, 12, 10, INK, raster)
    textLine(fb, 85, 480, 200, opt.barcodeText, FontRole.DISPLAY, 12, 10, WHITE, raster)
    stripes(fb, 301, 483, 7, 7, SUN)
    textLine(fb, 16, 496, 241, opt.operatorName, FontRole.DISPLAY, 40, 22, WHITE, raster)
    fbFillRect(fb, S(17), S(544), S(4), S(14), card.accent)
    textLine(fb, 28, 541, 234, opt.operatorCode, FontRole.BODY, 16, 11, WHITE, raster)
    if (opt.classImg != null) {
        fbFillRect(fb, S(282), S(502), S(61), S(58), 0xC0000000.toInt())
        fitImage(fb, opt.classImg, 288, 506, 49, 49)
        fbFillRect(fb, S(282), S(502), S(12), S(2), SUN)
        fbFillRect(fb, S(282), S(502), S(2), S(12), SUN)
        fbFillRect(fb, S(331), S(558), S(12), S(2), SUN)
        fbFillRect(fb, S(341), S(548), S(2), S(12), SUN)
    }
    fbFillRect(fb, S(16), S(568), S(327), S(1), 0x80FFFFFF.toInt())
    fbFillRect(fb, S(16), S(568), S(48), S(2), SUN)
    textLine(fb, 16, 577, 327, opt.staffText, FontRole.BODY, 14, 11, WHITE, raster)

    var rest = opt.auxText.trimStart(' ', '\t', '\r', '\n')
    var lineIdx = 0
    while (lineIdx < 3 && rest.isNotEmpty()) {
        val br = rest.indexOfFirst { it == '\r' || it == '\n' }
        val line = if (br >= 0) rest.substring(0, br) else rest
        textLine(fb, 17, 598 + 11 * lineIdx, 326, line, FontRole.BODY, 10, 10, 0xC0FFFFFF.toInt(), raster)
        rest = if (br >= 0) rest.substring(br).trimStart(' ', '\t', '\r', '\n') else ""
        lineIdx++
    }

    fbFillRect(fb, 0, S(635), S(110), S(5), card.accent)
    fbFillRect(fb, S(113), S(635), S(16), S(5), SUN)
    stripes(fb, 267, 634, 15, 6, WHITE)
}

private fun copyPixelRegion(p: ThemeFrame, x: Int, y: Int, w: Int, h: Int, dx: Int, dy: Int) {
    if (w <= 0 || h <= 0) return
    fbCopyRect(p.card.art, p.x + x, p.y + y, w, h, p.part, x + dx, y + dy, w, h)
}

private fun academyRowStart(row: Int): Int = when {
    row < 69 -> 190
    row < 109 -> 370
    row < 154 -> 540
    row < 180 -> 750
    row < 201 -> 920
    row < 218 -> 1100
    else -> 1250
}

private fun academyDraw(p: ThemeFrame, card: CardRuntimeState) {
    if (p.prevMs < 2000 || p.exitMs >= 0) {
        val t = p.ms
        val out = themeEase(themePhase(p.exitMs, 0, 410))
        themeRegion(p, 0, 0, 190, 264)
        val drift = themeScale(S(205), out)
        for (y in 0 until p.part.height) {
            val row = y / UI_SCALE
            val start = if (card.structured) academyRowStart(row) else 240 + row * 4
            val q = themeEase(themePhase(t, start, start + 600))
            val edge = themeScale(S(204), q) - ((row % 40) * UI_SCALE) / 3
            val w = minOf(edge, p.part.width)
            val dx = -themeScale(S(19), THEME_ONE - q) - drift
            copyPixelRegion(p, 0, y, w, 1, dx, 0)
            if (q in 1 until THEME_ONE && edge < S(152)) {
                fbFillRect(p.part, edge + dx, y, S(3), 1, if (card.structured) card.accent else SKY)
            }
        }
        val grow = themeEase(themePhase(t, 0, 640))
        val tail = THEME_ONE - themePhase(t, 740, 1480)
        if (tail != 0 && grow != 0) {
            halo(p.part, S(62) - drift, S(101), themeScale(S(62), grow), (t * 3) / 5, themeScale(320, themeScale(grow, tail)))
            halo(p.part, S(62) - drift, S(101), themeScale(S(69), grow), 180 + (t * 3) / 5, themeScale(146, themeScale(grow, tail)))
        }
        for (i in 0 until 7) {
            val q = themePhase(t, 220 + i * 160, 1020 + i * 160)
            if (q == 0 || q == THEME_ONE) continue
            val r = themeScale(S(8), THEME_ONE - abs(2 * q - THEME_ONE))
            val x = S(102 + (i * 31) % 59) - drift + themeScale(S(12), q)
            val y = S(56 + i * 26) - themeScale(S(37), themeEase(q))
            if ((i and 1) != 0) star(p.part, x, y, r)
            else shard(p.part, x, y, r * 2, if (i % 3 != 0) ICE else BLUE)
        }
        if (out in 1 until THEME_ONE && t > 240) {
            halo(p.part, S(70) - drift / 3, S(120), themeScale(S(65), THEME_ONE - out), 360 - out / 4, 240)
        }
        themePresent(p)
    }

    if ((p.prevMs < 2350 || p.exitMs >= 0) && (!card.structured || card.railCells > 0)) {
        themeRegion(p, 312, 0, 48, 508)
        for (y in 0 until p.part.height) {
            val cells = card.railCells
            val cell = if (cells != 0) (y * cells) / S(508) else y / S(36)
            val delay = if (cells != 0) (cell * 1470) / cells else cell * 105
            val start = 400 + delay
            val q = themeEase(themePhase(p.ms, start, start + 480))
            val stagger = if (cells != 0) (cell * 168) / cells else cell * 12
            val exit = themePhase(p.exitMs, stagger, 310 + stagger)
            val x = themeScale(S(38), THEME_ONE - q) + themeScale(S(48), exit)
            copyPixelRegion(p, 0, y, p.part.width, 1, x, 0)
        }
        val q = themePhase(p.ms, 360, 2200)
        if (q in 1 until THEME_ONE) {
            val y = themeScale(S(508), q)
            shard(p.part, S(22), y, S(9), SKY)
            star(p.part, S(26), y - S(14), S(4))
        }
        themePresent(p)
    }

    if (p.ms >= 1320) {
        themeRegion(p, 0, 508, 360, 132)
        val rise = themeEase(themePhase(p.ms, 1320, 2240))
        val stamp = themeEase(themePhase(p.ms, 1830, 2650))
        val fall = themePhase(p.exitMs, 100, PASS_EXIT_MS)
        val left = themeScale(S(132), THEME_ONE - rise) + themeScale(S(132), themeScale(fall, fall))
        val right = themeScale(S(132), THEME_ONE - stamp) + themeScale(S(132), fall)
        copyPixelRegion(p, 0, 0, S(218), S(132), 0, left)
        copyPixelRegion(p, S(218), 0, S(142), S(132), 0, right)
        val glint = themePhase(p.ms, 2220, PASS_END_MS)
        if (glint in 1 until THEME_ONE && fall == 0 && card.hasLogo) {
            val x = S(218) + themeScale(S(132), glint)
            val y = S(126) - themeScale(S(53), glint)
            val size = themeScale(S(11), THEME_ONE - abs(2 * glint - THEME_ONE))
            star(p.part, x, y, size)
            star(p.part, x - S(17), y - S(12), size / 2)
        }
        if (fall in 1 until THEME_ONE) {
            for (i in 0 until 8) {
                if (!card.hasLogo && i >= 5) break
                val y = S(92 + (i * 27) % 36) - themeScale(S(80), fall)
                shard(p.part, S(20 + i * 44), y, themeScale(S(12), THEME_ONE - fall), if (i % 2 != 0) ICE else SKY)
            }
        }
        themePresent(p)
    }

    if (card.structured) return
    if (p.ms >= 1500 && (p.prevMs < 1500 || p.exitMs >= 0)) {
        if (p.exitMs < 200) {
            fbCopyRect(card.art, S(190), 0, S(122), S(264), p.screen, S(190), 0, S(122), S(264))
            fbCopyRect(card.art, 0, S(264), S(312), S(244), p.screen, 0, S(264), S(312), S(244))
        } else {
            fbFillRect(p.screen, S(190), 0, S(122), S(264), 0)
            fbFillRect(p.screen, 0, S(264), S(312), S(244), 0)
        }
    }
}

private fun academyIdle(p: ThemeFrame) {
    val t = p.idleMs % 6000
    val rad = themeScale(29, themeEase(themePhase(t, 0, 740)))
    val arc = themeScale(304, themeScale(themePhase(t, 0, 1500), THEME_ONE - themePhase(t, 3760, 5560)))
    val fb = themeRegion(p, 6, 0, 134, 40)
    if (arc != 0) halo(fb, S(39), S(18), S(rad), (t * 360) / 3200, arc)
    for (i in 0 until 3) {
        val q = themePhase(t, 580 + i * 1260, 2160 + i * 1260)
        val size = themeScale(S(6), THEME_ONE - abs(2 * q - THEME_ONE))
        if (size != 0) star(fb, S(77 + i * 19), S(27) - themeScale(S(16), q), size)
    }
    for (y in 0 until fb.height) {
        val srcOff = (p.y + y) * OVERLAY_WIDTH + p.x
        val dstOff = fb.offset + y * fb.width
        for (x in 0 until fb.width) {
            val idx = p.card.art.pixels[srcOff + x]
            if (idx.toInt() != 0) {
                fb.pixels[dstOff + x] = idx
            }
        }
    }
    themePresent(p)
}

private fun shutters(p: ThemeFrame, delay: Int) {
    val fb = p.part
    if (p.exitMs <= delay) return
    var y = 0
    while (y < fb.height) {
        val stripe = y / S(12)
        val q = themePhase(p.exitMs, delay + (stripe % 3) * 32, PASS_EXIT_MS - (2 - stripe % 3) * 25)
        val cut = themeScale(fb.width, q)
        if (cut != 0) {
            val edge = if (stripe % 2 != 0) fb.width - cut else cut
            fbFillRect(fb, if (stripe % 2 != 0) edge else 0, y, cut, S(12), 0)
            if (q < THEME_ONE) fbFillRect(fb, edge, y, S(2), S(12), SUN)
        }
        y += S(12)
    }
}

private val ENDFIELD_CUTS = intArrayOf(0, 32, 76, 103, 111)

private fun endfieldDraw(p: ThemeFrame) {
    val t = p.ms
    if (p.prevMs < 780 || p.exitMs >= 0) {
        themeRegion(p, 0, 0, 360, 60)
        val a = themeEase(themePhase(t, 0, 560))
        val b = themeEase(themePhase(t, 160, 780))
        copyPixelRegion(p, 0, 0, S(180), S(60), -themeScale(S(160), THEME_ONE - a), 0)
        copyPixelRegion(p, S(180), 0, S(180), S(60), themeScale(S(110), THEME_ONE - b), 0)
        shutters(p, 100)
        themePresent(p)
    }
    if (p.prevMs < 1450 || p.exitMs >= 0) {
        val h = themeScale(S(404), themeEase(themePhase(t, 160, 1300)))
        for (side in 0..1) {
            themeRegion(p, if (side != 0) 340 else 0, 60, 20, 404)
            val y = if (side != 0) S(404) - h else 0
            copyPixelRegion(p, 0, y, S(20), h, 0, 0)
            if (h != 0 && t < 1450) fbFillRect(p.part, 0, if (side != 0) y else h - S(3), S(20), S(3), SUN)
            val cover = themeScale(S(404), themePhase(p.exitMs, 90, 420))
            fbFillRect(p.part, 0, if (side != 0) 0 else S(404) - cover, S(20), cover, 0)
            themePresent(p)
        }
    }
    if (t < 460) return
    themeRegion(p, 0, 464, 360, 176)
    val fb = p.part
    for (i in 0 until 4) {
        val y = S(ENDFIELD_CUTS[i])
        val h = S(ENDFIELD_CUTS[i + 1] - ENDFIELD_CUTS[i])
        val q = themeEase(themePhase(t, 460 + i * 140, 1060 + i * 140))
        val edge = themeScale(S(270), q)
        copyPixelRegion(p, 0, y, edge, h, 0, 0)
        if (q in 1 until THEME_ONE) {
            fbFillRect(fb, edge, y, S(3), h, SUN)
            fbFillRect(fb, edge + S(5), y, S(1), h, WHITE)
        }
    }
    for (i in 0 until 9) {
        val y = S(i * 13)
        val h = minOf(S(13), S(111) - y)
        val q = themeEase(themePhase(t, 980 + i * 45, 1590 + i * 45))
        val shift = themeScale(S(90), THEME_ONE - q)
        copyPixelRegion(p, S(270), y, S(90), h, shift, 0)
        if (q in 1 until THEME_ONE) fbFillRect(fb, S(270) + shift, y, S(2), h, SUN)
    }
    val readout = themeEase(themePhase(t, 1490, 2260))
    copyPixelRegion(p, 0, S(111), themeScale(S(360), readout), S(22), 0, 0)
    for (i in 0 until 3) {
        val q = themeEase(themePhase(t, 1850 + i * 145, 2480 + i * 145))
        copyPixelRegion(p, 0, S(133 + i * 12), themeScale(S(360), q), S(12), 0, 0)
    }
    val meter = themePhase(t, 2040, PASS_END_MS)
    val length = themeScale(S(360), meter)
    copyPixelRegion(p, 0, S(169), length, S(7), 0, 0)
    if (meter in 1 until THEME_ONE) {
        fbFillRect(fb, length, S(169), S(7), S(7), SUN)
        for (i in 0 until 3) fbFillRect(fb, length - i * S(4), S(104), S(2), S(2), SUN)
    }
    shutters(p, 0)
    themePresent(p)
}

private fun endfieldIdle(p: ThemeFrame) {
    val t = p.idleMs % 8000
    for (side in 0..1) {
        val fb = themeRegion(p, if (side != 0) 340 else 0, 60, 20, 404)
        themeReveal(p, 0, 0, 20, 404, 0, 0)
        val q = themePhase(t, side * 740, 6040 + side * 740)
        if (q in 1 until THEME_ONE) {
            val pos = themeScale(428, q) - 12
            val y = if (side != 0) 404 - pos else pos
            for (i in 0 until 3) {
                val span = 15 - 4 * i
                themeBox(fb, if (side != 0) 19 - span else 1, y + (if (side != 0) 1 else -1) * i * 4, span, 2, if (i != 0) SUN else WHITE)
            }
        }
        themePresent(p)
    }
    val meter = themeRegion(p, 0, 635, 130, 5)
    themeReveal(p, 0, 0, 130, 5, 0, 0)
    val x = ((t % 4000) * 158) / 4000 - 26
    themeBox(meter, x, 0, 20, 5, WHITE)
    themeBox(meter, x - 5, 0, 3, 5, SUN)
    themePresent(p)
}

private enum class SessionMode { NONE, IMAGE, ARKNIGHTS, CARD }

class OpinfoSession {
    private val palette = C8Palette()
    val c8 = ByteArray(OVERLAY_BUF_PIXELS)
    val argb32 = IntArray(OVERLAY_BUF_PIXELS)

    private val screen = createC8Surface(OVERLAY_WIDTH, OVERLAY_HEIGHT, palette, c8)
    private val arkPanelBuf = ByteArray(ARK_W * ARK_H)
    private val scratchBuf = ByteArray(66_000 * UI_SCALE * UI_SCALE)

    private var mode = SessionMode.NONE
    private var assets: C8AssetSet? = null
    private var raster: GlyphRasterizer? = null
    private var imageDurationUs = 1_000_000L
    private var ark: ArkScanState? = null
    private var card: CardRuntimeState? = null

    private var prevMs = -1
    private var lastElapsedUs = -1L
    private var lastExitMs = -1

    fun resetTimeline() {
        prevMs = -1
        lastElapsedUs = -1L
        lastExitMs = -1
    }

    fun prepare(
        overlay: PassOverlay,
        materialName: String,
        materialDescription: String,
        images: OverlayDecodedImages,
        c8Assets: C8AssetSet,
        glyphRasterizer: GlyphRasterizer,
    ) {
        resetTimeline()
        assets = c8Assets
        raster = glyphRasterizer
        ark = null
        card = null
        c8.fill(0)
        argb32.fill(0)

        if (overlay.type == OverlayType.None) {
            mode = SessionMode.NONE
            return
        }

        val effectiveName = materialName.trim().ifEmpty { "未命名素材" }
        val effectiveDesc = materialDescription.trim().ifEmpty { "(无描述)" }

        when (overlay.type) {
            OverlayType.None -> {
                mode = SessionMode.NONE
            }
            OverlayType.Image -> {
                if (isAcademyPass(effectiveDesc)) {
                    prepareBlueArchiveFullImage(images.fullImage)
                    return
                }
                val full = cloneImage(images.fullImage)
                if (full == null) {
                    mode = SessionMode.NONE
                    return
                }
                mode = SessionMode.IMAGE
                imageDurationUs = if (overlay.durationMs > 0L) overlay.durationMs * 1000L else 1_000_000L
                val pool = C8ColorPool(C8PAL_IMAGE_QUOTA)
                poolQuantizeImage(pool, full.pixels, full.width, full.height, C8PAL_IMAGE_QUOTA)
                palette.restoreBaked()
                palette.writeRange(C8PAL_IMAGE_BASE, pool.colors, pool.count)
                palette.commit()
                fbCopyArgbRect(full, 0, 0, full.width, full.height, screen, 0, 0, full.width, full.height)
                palette.expandToArgb32(c8, argb32)
            }
            OverlayType.Arknights -> {
                prepareArkOrEndfield(
                    isArkInput = true,
                    rawRhodes = overlay.text["top_left_rhodes"].orEmpty(),
                    opn = overlay.text["operator_name"].orEmpty(),
                    opc = overlay.text["operator_code"].orEmpty(),
                    bct = overlay.text["barcode_text"].orEmpty(),
                    aux = overlay.text["aux_text"].orEmpty(),
                    stf = overlay.text["staff_text"].orEmpty(),
                    trbt = overlay.text["top_right_bar_text"].orEmpty(),
                    opaquePanel = false,
                    color = (overlay.color.toInt() or (0xFF shl 24)),
                    effectiveName = effectiveName,
                    images = images,
                    c8Assets = c8Assets,
                    glyphRasterizer = glyphRasterizer,
                )
            }
            else -> {
                if (overlay.type == OverlayType.Endfield) {
                    prepareArkOrEndfield(
                        isArkInput = false,
                        rawRhodes = "",
                        opn = overlay.text["operator_name"]?.trim().orEmpty(),
                        opc = overlay.text["operator_code"]?.trim().orEmpty(),
                        bct = overlay.text["barcode_text"]?.trim().orEmpty(),
                        aux = overlay.text["aux_text"]?.trim().orEmpty(),
                        stf = overlay.text["staff_text"]?.trim().orEmpty(),
                        trbt = "",
                        opaquePanel = overlay.opaquePanel,
                        color = (overlay.color.toInt() or (0xFF shl 24)),
                        effectiveName = effectiveName,
                        images = images,
                        c8Assets = c8Assets,
                        glyphRasterizer = glyphRasterizer,
                    )
                } else if (overlay.type == OverlayType.BlueArchive) {
                    prepareBlueArchive(overlay, effectiveName, images, glyphRasterizer)
                } else {
                    prepareThemeCard(overlay, effectiveName, images, glyphRasterizer)
                }
            }
        }
    }

    fun render(elapsedUsIn: Long, exitMsIn: Int = -1): RenderResult {
        if (mode == SessionMode.NONE) {
            return RenderResult(visible = false, offsetY = 0)
        }
        val elapsedUs = maxOf(0L, elapsedUsIn)
        val exitMs = exitMsIn

        if (mode == SessionMode.IMAGE) {
            val offsetY = easeInOutOffsetY(elapsedUs, imageDurationUs, OVERLAY_HEIGHT)
            return RenderResult(visible = true, offsetY = offsetY)
        }

        if (elapsedUs == lastElapsedUs && exitMs == lastExitMs && lastElapsedUs >= 0L) {
            return RenderResult(visible = true, offsetY = 0)
        }

        val backward = elapsedUs < lastElapsedUs || (lastExitMs >= 0 && exitMs < 0)
        val prev = if (backward) -1 else prevMs

        if (mode == SessionMode.CARD) {
            card?.let { drawCard(it, (elapsedUs / 1000L).toInt(), prev, exitMs) }
        } else if (mode == SessionMode.ARKNIGHTS) {
            val arkState = ark
            val rast = raster
            val c8Set = assets
            if (arkState != null && rast != null && c8Set != null) {
                if (exitMs >= 0) {
                    if (lastExitMs < 0) {
                        drawArk(arkState, elapsedUs, prev, c8Set, rast)
                    }
                    drawArkExit(arkState, elapsedUs, exitMs)
                } else {
                    drawArk(arkState, elapsedUs, prev, c8Set, rast)
                }
            }
        }

        palette.expandToArgb32(c8, argb32)
        lastElapsedUs = elapsedUs
        lastExitMs = exitMs
        prevMs = if (exitMs >= 0) -1 else minOf((elapsedUs / 1000L).toInt(), PASS_END_MS)
        return RenderResult(visible = true, offsetY = 0)
    }

    private fun prepareArkOrEndfield(
        isArkInput: Boolean,
        rawRhodes: String,
        opn: String,
        opc: String,
        bct: String,
        aux: String,
        stf: String,
        trbt: String,
        opaquePanel: Boolean,
        color: Int,
        effectiveName: String,
        images: OverlayDecodedImages,
        c8Assets: C8AssetSet,
        glyphRasterizer: GlyphRasterizer,
    ) {
        val isEndfield = !isArkInput || isTalosPass(rawRhodes)
        val defaultAux = if (isEndfield) {
            "Operator of Talos-II"
        } else {
            "Operator of Rhodes Island\nUndefined/Rhodes Island\n Hypergryph"
        }
        val classImg = cloneImage(images.classIcon)
        val logoImg = cloneImage(images.logo)
        val params = ArkEndfieldParams(
            operatorName = safeStrcpyUtf8(opn.ifEmpty { "OPERATOR" }, 20),
            operatorCode = safeStrcpyUtf8(opc.ifEmpty { if (isEndfield) effectiveName else "ARKNIGHT - UNK0" }, 40),
            barcodeText = safeStrcpyUtf8(bct.ifEmpty { if (isEndfield) "" else "OPERATOR - ARKNIGHTS" }, 40),
            auxText = safeStrcpyUtf8(aux.ifEmpty { defaultAux }, 256),
            staffText = safeStrcpyUtf8(stf.ifEmpty { if (isEndfield) "" else "STAFF" }, 40),
            rhodesText = safeStrcpyUtf8(rawRhodes, 40),
            topRightBarText = safeStrcpyUtf8(trbt, 40),
            opaquePanel = !isArkInput && opaquePanel,
            color = color,
            classImg = classImg,
            logoImg = logoImg,
        )

        val pool = C8ColorPool(C8PAL_DYN_QUOTA)
        if (isEndfield) {
            pool.add(intArrayOf(SUN, INK), 2)
            pool.addRamp(0xFF000000.toInt(), C8PAL_THEME_RAMP_LEVELS)
        }
        pool.addRamp(params.color or (0xFF shl 24), C8PAL_THEME_RAMP_LEVELS)
        if (classImg != null) {
            poolQuantizeImage(pool, classImg.pixels, classImg.width, classImg.height, C8PAL_QUOTA_CLASS)
        }
        if (logoImg != null) {
            poolQuantizeImage(pool, logoImg.pixels, logoImg.width, logoImg.height, C8PAL_QUOTA_AKLOGO)
        }
        palette.restoreBaked()
        palette.writeRange(C8PAL_DYN_BASE, pool.colors, pool.count)
        palette.commit()

        if (isEndfield) {
            val rgb = params.color and 0x00FFFFFF
            val c = CardRuntimeState(
                kind = CardKind.ENDFIELD,
                design = null,
                art = createC8Surface(OVERLAY_WIDTH, OVERLAY_HEIGHT, palette),
                accent = if (rgb != 0) ((0xFF shl 24) or rgb) else SUN,
                hasLogo = logoImg != null,
                structured = true,
            )
            endfieldArt(c, params, glyphRasterizer)
            palette.resetOpaqueCache()
            card = c
            mode = SessionMode.CARD
            return
        }

        ark = prepareArk(params, c8Assets, glyphRasterizer)
        mode = SessionMode.ARKNIGHTS
    }

    private fun prepareBlueArchive(
        overlay: PassOverlay,
        effectiveName: String,
        images: OverlayDecodedImages,
        glyphRasterizer: GlyphRasterizer,
    ) {
        if (overlay.fullImage || images.fullImage != null) {
            prepareBlueArchiveFullImage(images.fullImage)
            return
        }
        val t = overlay.text
        val familyName = profileText(t["family_name"], 64)
        var givenName = profileText(t["given_name"], 64)
        val englishName = profileText(t["english_name"], 96)
        var shortName = profileText(t["short_name"], 64)
        if (givenName.isEmpty() && familyName.isEmpty()) {
            givenName = profileText(effectiveName, 64)
        }
        if (shortName.isEmpty()) {
            val lastSpace = englishName.lastIndexOf(' ')
            shortName = profileText(if (lastSpace < 0) englishName else englishName.substring(lastSpace + 1), 64)
        }
        val academy = AcademyProfile(
            familyName = familyName,
            familyReading = profileText(t["family_reading"], 64),
            givenName = givenName,
            englishName = englishName,
            shortName = shortName,
            school = profileText(t["school"], 96),
            club = profileText(t["club"], 96),
            birthday = profileText(t["birthday"], 24),
            cv = profileText(t["cv"], 80),
        )
        val color = (overlay.color.toInt() or (0xFF shl 24))
        val schoolLogo = cloneImage(images.schoolLogo)
        val clubLogo = cloneImage(images.clubLogo)
        val logo = cloneImage(images.logo)

        val pool = C8ColorPool(C8PAL_DYN_QUOTA)
        pool.add(intArrayOf(ICE, SKY, BLUE), 3)
        pool.add(intArrayOf(INK, color), 2)
        for (img in arrayOf(schoolLogo, clubLogo, logo)) {
            if (img != null) {
                poolQuantizeImage(pool, img.pixels, img.width, img.height, C8PAL_QUOTA_CUSTOM_IMG)
            }
        }
        palette.restoreBaked()
        palette.writeRange(C8PAL_DYN_BASE, pool.colors, pool.count)
        palette.commit()

        val c = CardRuntimeState(
            kind = CardKind.BLUEARCHIVE,
            design = null,
            art = createC8Surface(OVERLAY_WIDTH, OVERLAY_HEIGHT, palette),
            accent = color,
            structured = true,
        )
        academyArt(c, academy, color, schoolLogo, clubLogo, logo, glyphRasterizer)
        palette.resetOpaqueCache()
        card = c
        mode = SessionMode.CARD
    }

    private fun prepareBlueArchiveFullImage(rawImage: ArgbImage?) {
        val full = cloneImage(rawImage)
        if (full == null) {
            mode = SessionMode.NONE
            return
        }
        val pool = C8ColorPool(C8PAL_DYN_QUOTA)
        pool.add(intArrayOf(ICE, SKY, BLUE), 3)
        poolQuantizeImage(pool, full.pixels, full.width, full.height, C8PAL_DYN_QUOTA)
        palette.restoreBaked()
        palette.writeRange(C8PAL_DYN_BASE, pool.colors, pool.count)
        palette.commit()

        val art = createC8Surface(OVERLAY_WIDTH, OVERLAY_HEIGHT, palette)
        fbCopyArgbRect(full, 0, 0, full.width, full.height, art, 0, 0, full.width, full.height)
        palette.resetOpaqueCache()
        card = CardRuntimeState(
            kind = CardKind.BLUEARCHIVE,
            design = null,
            art = art,
            accent = 0xFF72B3FC.toInt(),
            hasLogo = true,
            structured = false,
        )
        mode = SessionMode.CARD
    }

    private fun prepareThemeCard(
        overlay: PassOverlay,
        effectiveName: String,
        images: OverlayDecodedImages,
        glyphRasterizer: GlyphRasterizer,
    ) {
        val design = passDesignFor(overlay.type) ?: run {
            mode = SessionMode.NONE
            return
        }
        val t = overlay.text
        val name = profileText(t["name"], 96).ifEmpty { profileText(effectiveName, 96) }
        val profile = PassProfile(
            name = name,
            alias = profileText(t["alias"], 96),
            group = profileText(t["group"], 96),
            role = profileText(t["role"], 96),
            tag = profileText(t["tag"], 64),
            code = profileText(t["code"], 48),
            quote = profileText(t["quote"], 192),
            detail = profileText(t["detail"], 160),
            rating = if (overlay.rating in 0..5) overlay.rating else 0,
        )
        val accent = (overlay.color.toInt() or (0xFF shl 24))
        val icon = cloneImage(images.icon)
        val logo = cloneImage(images.logo)

        val pool = C8ColorPool(C8PAL_DYN_QUOTA)
        pool.addRamp(accent, C8PAL_COLOR_RAMP_LEVELS)
        pool.add(design.colors, design.colors.size)
        for (img in arrayOf(icon, logo)) {
            if (img != null) {
                poolQuantizeImage(pool, img.pixels, img.width, img.height, C8PAL_QUOTA_CUSTOM_IMG)
            }
        }
        palette.restoreBaked()
        palette.writeRange(C8PAL_DYN_BASE, pool.colors, pool.count)
        palette.commit()

        val c = CardRuntimeState(
            kind = CardKind.THEME,
            design = design,
            art = createC8Surface(OVERLAY_WIDTH, OVERLAY_HEIGHT, palette),
            accent = accent,
            structured = true,
        )
        design.prepare(c, profile, PassImages(icon = icon, logo = logo), glyphRasterizer)
        palette.resetOpaqueCache()
        card = c
        mode = SessionMode.CARD
    }

    private fun prepareArk(p: ArkEndfieldParams, c8Assets: C8AssetSet, raster: GlyphRasterizer): ArkScanState {
        val left = createC8Surface(ARK_LEFT_W, ARK_LEFT_H, palette)
        val right = createC8Surface(ARK_RIGHT_W, ARK_RIGHT_H, palette)
        val barcode = createC8Surface(ARK_BARCODE_WIDTH, ARK_BARCODE_HEIGHT, palette)

        arkCopy(left, ARK_RECT_OFFSET_X, 0, assetSurface(c8Assets.topLeftRect, palette), 0, left.height)
        if (p.rhodesText.isNotEmpty()) {
            fbDrawTextRot90(left, 0, S(5), S(67), ARK_OPNAME_OFFSET_Y - S(5), p.rhodesText, FontRole.DISPLAY, 72, WHITE, 0, raster)
        } else {
            arkCopy(left, 0, 0, assetSurface(c8Assets.topLeftRhodes, palette), 0, left.height)
        }
        arkCopy(right, 0, 0, assetSurface(c8Assets.topRightBar, palette), 0, right.height)
        if (p.topRightBarText.isNotEmpty()) {
            fbFillRect(right, S(42), S(314), S(10), S(102), 0xFF000000.toInt())
            fbDrawTextRot90Split(right, S(42), S(314), 10, S(102), p.topRightBarText, FontRole.DISPLAY, 10, WHITE, 2, raster)
        }
        if (p.barcodeText.isNotEmpty()) {
            fbDrawBarcodeRot90(barcode, 0, 0, ARK_BARCODE_WIDTH, ARK_BARCODE_HEIGHT, p.barcodeText, FontRole.BODY, 14, raster)
        }

        val ramp = IntArray(C8PAL_THEME_RAMP_LEVELS + 1)
        for (i in 0 until C8PAL_THEME_RAMP_LEVELS) {
            val alpha = (255 * (C8PAL_THEME_RAMP_LEVELS - i)) / C8PAL_THEME_RAMP_LEVELS
            val argb = (alpha shl 24) or (p.color and 0x00FFFFFF)
            val slot = palette.findExact(argb)
            ramp[i] = if (slot < 0) palette.index(argb) else slot
        }

        return ArkScanState(
            params = p,
            nameW = if (p.operatorName.isNotEmpty()) arkTextWidth(p.operatorName, FontRole.DISPLAY, 40, raster) else 0,
            staffW = if (p.staffText.isNotEmpty()) arkTextWidth(p.staffText, FontRole.BODY, 14, raster) else 0,
            codePoints = p.operatorCode.codePointsList(),
            accent = (0xFF shl 24) or (p.color and 0x00FFFFFF),
            ramp = ramp,
            left = left,
            right = right,
            barcode = barcode,
        )
    }

    private fun drawCard(c: CardRuntimeState, elapsedMs: Int, prev: Int, exitMs: Int) {
        if (exitMs >= PASS_EXIT_MS) {
            c8.fill(0)
            return
        }
        val frame = ThemeFrame(
            card = c,
            screen = screen,
            part = createC8Surface(0, 0, palette, scratchBuf),
            ms = minOf(elapsedMs, PASS_END_MS),
            prevMs = if (exitMs >= 0) minOf(elapsedMs, PASS_END_MS) else prev,
            exitMs = exitMs,
            idleMs = if (elapsedMs >= PASS_END_MS) (elapsedMs - PASS_END_MS) % 120_000 else 0,
        )
        if (elapsedMs >= PASS_END_MS && exitMs <= 0) {
            if (prev < PASS_END_MS) {
                c.art.pixels.copyInto(c8, 0, 0, OVERLAY_BUF_PIXELS)
            }
            when {
                c.design != null -> c.design.idle(frame)
                c.kind == CardKind.BLUEARCHIVE -> academyIdle(frame)
                else -> endfieldIdle(frame)
            }
            return
        }
        if (prev < 0 || exitMs >= 0) {
            c8.fill(0)
        }
        when {
            c.design != null -> c.design.draw(frame)
            c.kind == CardKind.BLUEARCHIVE -> academyDraw(frame, c)
            else -> endfieldDraw(frame)
        }
    }

    private fun drawArk(
        a: ArkScanState,
        elapsedUs: Long,
        prev: Int,
        c8Assets: C8AssetSet,
        raster: GlyphRasterizer,
    ) {
        val fb = screen
        val ms = minOf((elapsedUs / 1000L).toInt(), PASS_END_MS)

        if (prev < 0) c8.fill(0)
        if (prev < PASS_END_MS) {
            palette.resetOpaqueCache()
            palette.index(WHITE)
            palette.index(0xFF000000.toInt())
            palette.index(a.accent)
        }

        if (prev < ARK_LEFT_END) {
            val edge = arkScale(ARK_LEFT_H + S(48), arkOut(arkPhase(ms, 0, ARK_LEFT_END)))
            val old = arkScale(ARK_LEFT_H + S(48), arkOut(arkPhase(prev, 0, ARK_LEFT_END)))
            val first = maxOf(0, old - S(50))
            val last = minOf(ARK_LEFT_H, edge + S(2))
            for (y in first until last) {
                val w = if (y < S(39)) ARK_LEFT_W else ((edge - y) * 2 + S(4)).coerceIn(0, ARK_LEFT_W)
                if (w > 0) {
                    a.left.pixels.copyInto(fb.pixels, y * OVERLAY_WIDTH, y * ARK_LEFT_W, y * ARK_LEFT_W + w)
                }
                if (w in 1 until S(58)) {
                    fbFillRect(fb, w - S(2), y, S(2), 1, a.accent)
                }
            }
        }

        val rightH = arkScale(ARK_RIGHT_H, arkOut(arkPhase(ms, 0, ARK_RIGHT_END)))
        if (prev < ARK_RIGHT_END) {
            val x = OVERLAY_WIDTH - ARK_RIGHT_W
            val old = arkScale(ARK_RIGHT_H, arkOut(arkPhase(prev, 0, ARK_RIGHT_END)))
            val first = maxOf(0, old - S(2))
            arkCopy(fb, x, first, a.right, first, rightH - first)
            if (rightH in 1 until ARK_RIGHT_H) {
                fbFillRect(fb, OVERLAY_WIDTH - S(20), rightH - S(2), S(20), S(2), a.accent)
            }
        }

        val arrows = assetSurface(c8Assets.topRightArrow, palette)
        if (arrows.height > 0 && rightH > ARK_TOP_RIGHT_ARROW_OFFSET_Y) {
            val x = OVERLAY_WIDTH - arrows.width
            val offset = ((elapsedUs / PASS_STEP_US) % arrows.height.toLong()).toInt()
            val h = minOf(arrows.height, rightH - ARK_TOP_RIGHT_ARROW_OFFSET_Y)
            arkCopy(fb, x, ARK_TOP_RIGHT_ARROW_OFFSET_Y, arrows, arrows.height - offset, minOf(h, offset))
            arkCopy(fb, x, ARK_TOP_RIGHT_ARROW_OFFSET_Y + offset, arrows, 0, h - offset)
        }

        if (prev < ARK_BARCODE_END) {
            val bar = assetSurface(c8Assets.btmLeftBar, palette)
            val h = arkScale(bar.height, arkOut(arkPhase(ms, 120, 760)))
            if (h in 1..ARK_H && bar.width <= ARK_W) {
                val strip = createC8Surface(bar.width, h, palette, arkPanelBuf)
                arkCopy(strip, 0, 0, bar, bar.height - h, h)
                if (h < bar.height) {
                    fbFillRect(strip, 0, 0, bar.width, S(2), a.accent)
                }
                val phase = arkPhase(ms, 530, ARK_BARCODE_END)
                if (phase != 0 && a.params.barcodeText.isNotEmpty()) {
                    val scan = arkScale(ARK_BARCODE_HEIGHT, phase)
                    val top = ARK_BARCODE_OFFSET_Y - (OVERLAY_HEIGHT - h)
                    arkCopy(strip, S(1), top, a.barcode, 0, scan)
                    if (phase < ARK_ONE) {
                        val y = top + scan
                        var i = S(3)
                        while (i < minOf(scan, S(20))) {
                            fbFillRect(strip, S(1), y - i, ARK_BARCODE_WIDTH, 1, a.accent)
                            i += S(3)
                        }
                        fbFillRect(strip, 0, y - S(2), ARK_BARCODE_WIDTH + S(6), S(3), a.accent)
                        fbFillRect(strip, 0, y - S(2), ARK_BARCODE_WIDTH + S(6), S(1), WHITE)
                        for (j in 0 until S(4)) {
                            fbFillRect(strip, bar.width - 1 - j, y - j, 1, j * 2 + 1, a.accent)
                        }
                    }
                }
                arkCopy(fb, 0, OVERLAY_HEIGHT - h, strip, 0, h)
            }
        }

        if (ms < ARK_RIGHT_END || prev >= PASS_END_MS) return

        val panel = createC8Surface(ARK_W, ARK_H, palette, arkPanelBuf)
        arkPanelBuf.fill(0)
        arkCopy(panel, ARK_W - ARK_RIGHT_W, 0, a.right, ARK_Y, ARK_RIGHT_H - ARK_Y)
        drawArkCorner(a, panel, ms)
        drawArkIdentity(a, panel, ms, raster)
        drawArkClass(a, panel, ms)
        drawArkFooter(a, panel, ms, c8Assets, raster)
        arkCopy(fb, ARK_X, ARK_Y, panel, 0, ARK_H)
    }

    private fun drawArkCorner(a: ArkScanState, panel: C8Surface, ms: Int) {
        val p = a.params
        val radius = arkScale(ARK_CORNER_RADIUS, arkPhase(ms, 1200, 2220))
        if (radius < 2) return
        val beam = arkScale(S(ARK_CORNER_RADIUS + 20), arkPhase(ms, 1550, PASS_END_MS))
        val logoW = p.logoImg?.width ?: 0
        val logoH = p.logoImg?.height ?: 0
        val logoX = ARK_W - S(10) - logoW
        val logoY = ARK_H - S(10) - logoH

        val gradient = IntArray(radius)
        val rampIdx0 = ByteArray(radius)
        val rampIdx1 = ByteArray(radius)
        val rampThresh = IntArray(radius)
        val rgb = p.color and 0x00FFFFFF
        for (i in 0 until radius) {
            val fade = (i * 255) / radius
            gradient[i] = ((255 - fade) shl 24) or rgb
            val value = fade * C8PAL_THEME_RAMP_LEVELS
            val step = value / 255
            rampIdx0[i] = a.ramp[step].toByte()
            rampIdx1[i] = a.ramp[step + 1].toByte()
            rampThresh[i] = value % 255
        }

        val logoPx = p.logoImg?.pixels
        for (dy in 0 until S(radius - 1)) {
            val y = ARK_H - 1 - dy
            val dyLog = dy / UI_SCALE
            val span = S(radius - 1 - dyLog)
            val bayer = FBDRAW_BAYER8[(ARK_Y + y) and 7]
            val rowOff = y * ARK_W
            for (dx in 0 until span) {
                val x = ARK_W - 1 - dx
                val k = dx / UI_SCALE + dyLog
                panel.pixels[rowOff + x] = if (bayer[(ARK_X + x) and 7] * 4 < rampThresh[k]) rampIdx1[k] else rampIdx0[k]
            }

            val edge = beam - dy
            if (edge < 0) continue
            val v = y - logoY
            val hasLogoRow = logoPx != null && v in 0 until logoH
            val logoRowOff = if (hasLogoRow) v * logoW else 0
            var first = maxOf(0, edge - S(20) + 1)
            if (hasLogoRow) first = minOf(first, S(10))
            var dx = first
            while (dx < span && dx <= edge) {
                val x = ARK_W - 1 - dx
                val distance = edge - dx
                val lit = beam > 0 && (
                    distance < S(6) ||
                        (distance >= S(8) && distance < S(9)) ||
                        (distance >= S(12) && distance < S(20) && (x % S(8)) < S(1))
                    )
                val u = x - logoX
                val logo = if (hasLogoRow && u in 0 until logoW) logoPx!![logoRowOff + u] else 0
                val logoA = (logo ushr 24) and 0xFF
                if (lit || logoA != 0) {
                    var pixel = if (lit) {
                        if (distance < S(1)) WHITE else a.accent
                    } else {
                        gradient[dx / UI_SCALE + dyLog]
                    }
                    if (logoA != 0) {
                        pixel = blendOverAt(pixel, (logo ushr 16) and 0xFF, (logo ushr 8) and 0xFF, logo and 0xFF, logoA)
                    }
                    panel.pixels[rowOff + x] = palette.index(pixel).toByte()
                }
                dx++
            }
        }
    }

    private fun drawArkRule(fb: C8Surface, y: Int, phase: Int, accent: Int) {
        if (phase == 0) return
        val end = arkScale(ARK_LINE_WIDTH, arkOut(phase))
        fbFillRect(fb, 0, y, end, S(1), WHITE)
        if (phase == ARK_ONE) return
        val trail = arkScale(S(22), ARK_ONE - abs(2 * phase - ARK_ONE))
        fbFillRect(fb, end - trail, y, trail, S(2), accent)
        fbFillRect(fb, end - S(1), y - S(2), S(3), S(5), WHITE)
        fbFillRect(fb, end + S(3), y, S(2), S(2), accent)
    }

    private fun drawArkText(fb: C8Surface, y: Int, text: String, width: Int, role: FontRole, basePx: Int, raster: GlyphRasterizer) {
        if (width <= 0 || text.isEmpty()) return
        fbDrawText(fb, 0, y - ARK_Y, width, ARK_H, text, role, basePx, WHITE, 0, 0, raster)
    }

    private fun drawArkIdentity(a: ArkScanState, fb: C8Surface, ms: Int, raster: GlyphRasterizer) {
        val p = a.params
        val name = arkOut(arkPhase(ms, ARK_RIGHT_END, 1290))
        if (name != 0 && a.nameW > 0) {
            val edge = arkScale(a.nameW + S(12), name) - S(6)
            drawArkText(fb, ARK_OPNAME_OFFSET_Y, p.operatorName, a.nameW, FontRole.DISPLAY, 40, raster)
            if (name < ARK_ONE) {
                val limitY = ARK_UPPERLINE_OFFSET_Y - ARK_Y
                for (y in 0 until limitY) {
                    val x = edge + S(6) - y / 4
                    fbFillRect(fb, x, y, a.nameW - x, 1, 0)
                    if (x in 1 until a.nameW) {
                        fbFillRect(fb, x, y, S(3), 1, a.accent)
                    }
                }
                val x = a.nameW + S(1) + arkScale(S(10), ARK_ONE - name)
                val y = limitY - S(5)
                fbFillRect(fb, 0, 0, S(9), S(1), a.accent)
                fbFillRect(fb, 0, 0, S(1), S(8), a.accent)
                fbFillRect(fb, x - S(8), y, S(9), S(1), a.accent)
                fbFillRect(fb, x, y - S(7), S(1), S(8), a.accent)
            }
        }

        drawArkRule(fb, ARK_UPPERLINE_OFFSET_Y - ARK_Y, arkPhase(ms, 710, 1390), a.accent)
        drawArkRule(fb, ARK_LOWERLINE_OFFSET_Y - ARK_Y, arkPhase(ms, 880, 1550), a.accent)

        val code = arkPhase(ms, 910, 1720)
        if (code != 0 && p.operatorCode.isNotEmpty()) {
            val text = if (code < ARK_ONE) {
                val fixed = arkScale(a.codePoints.size, code)
                val sb = StringBuilder(p.operatorCode.length)
                for (i in 0 until fixed) {
                    sb.append(glyphString(a.codePoints[i]))
                }
                var i = 0
                while (i < 3 && fixed + i < a.codePoints.size) {
                    val cp = a.codePoints[fixed + i]
                    if (cp == ' '.code) sb.append(' ')
                    else sb.append(('0'.code + (ms / 33 + 7 * i) % 10).toChar())
                    i++
                }
                sb.toString()
            } else {
                p.operatorCode
            }
            drawArkText(fb, ARK_OPCODE_OFFSET_Y, text, ARK_W, FontRole.BODY, 14, raster)
        }

        val staff = arkOut(arkPhase(ms, 1130, 1830))
        if (staff != 0 && a.staffW > 0) {
            drawArkText(fb, ARK_STAFF_TEXT_OFFSET_Y, p.staffText, arkScale(a.staffW, staff), FontRole.BODY, 14, raster)
        }
    }

    private fun drawArkClass(a: ArkScanState, fb: C8Surface, ms: Int) {
        val cls = a.params.classImg
        val lock = arkPhase(ms, 1250, 1990)
        if (lock == 0 || cls == null || cls.width <= 0 || cls.height <= 0) return
        val x = 0
        val y = ARK_CLASS_ICON_OFFSET_Y - ARK_Y
        val w = minOf(cls.width, ARK_W)
        val h = minOf(cls.height, ARK_H - y)
        val scan = arkScale(h, arkPhase(ms, 1370, 1930))
        if (scan > 0) {
            fbCopyArgbRect(cls, 0, 0, cls.width, scan, fb, x, y, cls.width, scan)
        }
        if (lock == ARK_ONE) return
        val gap = S(2) + arkScale(S(10), ARK_ONE - arkOut(lock)) + arkScale(S(5), arkPhase(ms, 1890, 1990))
        for (i in 0..1) {
            for (j in 0..1) {
                val cx = if (i != 0) w + gap else 0
                val cy = y + if (j != 0) h + gap else -gap
                fbFillRect(fb, cx - if (i != 0) S(7) else 0, cy, S(8), S(1), a.accent)
                fbFillRect(fb, cx, cy - if (j != 0) S(7) else 0, S(1), S(8), a.accent)
            }
        }
        if (scan in 1 until h) {
            var i = S(2)
            while (i < minOf(scan, S(9))) {
                fbFillRect(fb, x, y + scan - i, w, S(1), 0xFF000000.toInt())
                i += S(2)
            }
            fbFillRect(fb, x, y + scan, w, S(2), a.accent)
        }
    }

    private fun drawArkFooter(a: ArkScanState, fb: C8Surface, ms: Int, c8Assets: C8AssetSet, raster: GlyphRasterizer) {
        val sweep = arkOut(arkPhase(ms, 1540, 2250))
        if (sweep != 0) {
            val bar = assetSurface(c8Assets.akBar, palette)
            val w = arkScale(bar.width, sweep)
            val y = ARK_AK_BAR_OFFSET_Y - ARK_Y
            if (w > 0) fbCopyRect(bar, 0, 0, w, bar.height, fb, 0, y, w, bar.height)
            if (sweep < ARK_ONE) fbFillRect(fb, w, y, S(2), bar.height, a.accent)
        }
        if (a.params.auxText.isEmpty() || ms < 1720) return
        val lines = a.params.auxText.split('\n')
        for (i in lines.indices) {
            val y = ARK_AUX_TEXT_OFFSET_Y + i * S(14)
            if (y >= OVERLAY_HEIGHT + S(4)) break
            val start = 1720 + i * 240
            val reveal = arkOut(arkPhase(ms, start, minOf(start + 800, PASS_END_MS)))
            if (reveal == 0) break
            val text = lines[i]
            val width = if (reveal == ARK_ONE) ARK_W else arkTextWidth(text, FontRole.BODY, 14, raster)
            drawArkText(fb, y, text, arkScale(width, reveal), FontRole.BODY, 14, raster)
        }
    }

    private fun drawArkExit(a: ArkScanState, elapsedUs: Long, ms: Int) {
        val fb = screen
        val entered = minOf((elapsedUs / 1000L).toInt(), PASS_END_MS)
        val sweep = arkPhase(ms, 0, 335)
        val edge = arkScale(ARK_W + ARK_H / 3, ARK_ONE - sweep)
        if (sweep != 0) {
            for (y in 0 until ARK_H) {
                val x = edge - y / 3
                if (x >= ARK_W) continue
                val cut = ARK_X + maxOf(0, x)
                fbFillRect(fb, cut, ARK_Y + y, OVERLAY_WIDTH - cut, 1, 0)
                if (x <= 0 || entered < 1290) continue
                fbFillRect(fb, cut, ARK_Y + y, S(2), 1, a.accent)
                fbFillRect(fb, cut + S(3), ARK_Y + y, S(1), 1, WHITE)
                if ((y % S(8)) < S(1)) fbFillRect(fb, cut + S(6), ARK_Y + y, S(4), 1, a.accent)
            }
        }

        val drop = arkPhase(ms, 80, 410)
        if (drop != 0) {
            val y = ARK_LEFT_H + arkScale(OVERLAY_HEIGHT - ARK_LEFT_H, drop)
            fbFillRect(fb, 0, ARK_LEFT_H, ARK_X, y - ARK_LEFT_H, 0)
            if (drop < ARK_ONE && entered >= 760) {
                fbFillRect(fb, 0, y - S(3), ARK_BARCODE_WIDTH + S(7), S(3), a.accent)
                fbFillRect(fb, 0, y - S(1), ARK_BARCODE_WIDTH + S(7), S(1), WHITE)
            }
        }

        val right = arkPhase(ms, 95, 425)
        if (right != 0) {
            val y = arkScale(ARK_Y, ARK_ONE - right)
            fbFillRect(fb, OVERLAY_WIDTH - ARK_RIGHT_W, y, ARK_RIGHT_W, ARK_Y - y, 0)
            if (y > 0 && entered >= ARK_RIGHT_END) {
                fbFillRect(fb, OVERLAY_WIDTH - S(22), y, S(22), S(2), a.accent)
            }
        }

        val left = arkPhase(ms, 155, PASS_EXIT_MS)
        if (left != 0) {
            val y = arkScale(ARK_LEFT_H + S(32), ARK_ONE - left)
            val first = maxOf(0, y - S(32))
            for (row in first until minOf(y, ARK_LEFT_H)) {
                val x = (y - row) * 2
                val end = if (row < ARK_Y) ARK_LEFT_W else ARK_X
                fbFillRect(fb, x, row, end - x, 1, 0)
                if (entered >= ARK_LEFT_END) fbFillRect(fb, x, row, S(2), 1, a.accent)
            }
            if (y < ARK_LEFT_H) fbFillRect(fb, 0, y, ARK_X, ARK_LEFT_H - y, 0)
            if (y < ARK_Y) fbFillRect(fb, ARK_X, y, ARK_LEFT_W - ARK_X, ARK_Y - y, 0)
        }
    }
}
