package cc.iccmc.epassnext.manager.material.pass

import cc.iccmc.epassnext.manager.model.OverlayType
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

// 对齐 drm_app_neo/src/overlay/pass_stage.c、pass_celestial.c、pass_signal.c、pass_verdict.c 的七套主题通行证。

internal class PassProfile(
    val name: String,
    val alias: String,
    val group: String,
    val role: String,
    val code: String,
    val tag: String,
    val quote: String,
    val detail: String,
    val rating: Int,
)

internal class PassImages(
    val icon: ArgbImage? = null,
    val logo: ArgbImage? = null,
)

internal open class PassCardState(
    val art: C8Surface,
    var accent: Int,
    var hasLogo: Boolean = false,
    var verdict: VerdictLayers? = null,
)

internal class ThemeFrame(
    val card: PassCardState,
    val screen: C8Surface,
    val part: C8Surface,
    var x: Int = 0,
    var y: Int = 0,
    val ms: Int,
    val prevMs: Int,
    val exitMs: Int,
    val idleMs: Int,
)

internal interface PassDesign {
    val accent: Int
    val colors: IntArray
    fun prepare(card: PassCardState, profile: PassProfile, images: PassImages, raster: GlyphRasterizer)
    fun draw(f: ThemeFrame)
    fun idle(f: ThemeFrame)
}

internal fun themeRegion(f: ThemeFrame, x: Int, y: Int, w: Int, h: Int): C8Surface {
    if (x < 0 || y < 0 || w <= 0 || h <= 0 || w > 360 - x || h > 640 - y || w * h > 66_000) {
        f.part.width = 0
        f.part.height = 0
        return f.part
    }
    f.x = S(x)
    f.y = S(y)
    f.part.width = S(w)
    f.part.height = S(h)
    f.part.pixels.fill(0, 0, f.part.width * f.part.height)
    return f.part
}

internal fun themeReveal(f: ThemeFrame, xIn: Int, yIn: Int, wIn: Int, hIn: Int, dx: Int, dy: Int) {
    var x = xIn
    var y = yIn
    var w = wIn
    var h = hIn
    if (x < 0) {
        w += x
        x = 0
    }
    if (y < 0) {
        h += y
        y = 0
    }
    val width = minOf(S(w), f.part.width - S(x))
    val height = minOf(S(h), f.part.height - S(y))
    if (width <= 0 || height <= 0) return
    fbCopyRect(f.card.art, f.x + S(x), f.y + S(y), width, height, f.part, S(x) + S(dx), S(y) + S(dy), width, height)
}

internal fun themePresent(f: ThemeFrame) {
    if (f.part.width <= 0 || f.part.height <= 0) return
    fbCopyRect(f.part, 0, 0, f.part.width, f.part.height, f.screen, f.x, f.y, f.part.width, f.part.height)
}

private fun idlePatch(f: ThemeFrame, x: Int, y: Int, w: Int, h: Int): C8Surface {
    val fb = themeRegion(f, x, y, w, h)
    themeReveal(f, 0, 0, w, h, 0, 0)
    return fb
}

private fun passImg(fb: C8Surface, img: ArgbImage?, x: Int, y: Int, w: Int, h: Int): Boolean {
    if (img == null || x < 0 || y < 0 || w <= 0 || h <= 0 || S(x + w) > fb.width || S(y + h) > fb.height) {
        return false
    }
    return fitImage(fb, img, x, y, w, h)
}

private const val WHITE = 0xFFFFFFFF.toInt()

// ============================================================================
// 1. BanG Dream! & 2. 魔法少女的魔女审判 (pass_stage.c)
// ============================================================================

private const val STAGE_NIGHT = 0xFF181530.toInt()
private const val STAGE_VELVET = 0xFF302550.toInt()
private const val STAGE_LILAC = 0xFFDDD5FE.toInt()
private const val STAGE_AQUA = 0xFF73F3EE.toInt()
private const val STAGE_SHADE = 0x60000000
private const val STAGE_GROOVE = 0xFF614488.toInt()
private const val STAGE_IRIS = 0xFF936DCC.toInt()
private const val BEAM_START = 8
private const val BEAM_STEPS = 9

private val STAGE_COLORS = intArrayOf(
    STAGE_NIGHT, STAGE_VELVET, STAGE_LILAC, STAGE_AQUA, STAGE_SHADE, 0xE8181530.toInt(), STAGE_GROOVE, STAGE_IRIS,
    0x0AFF72BC, 0x14FF72BC, 0x21FF72BC, 0x2FFF72BC, 0x3FFF72BC,
    0x52FF72BC, 0x68FF72BC, 0x82FF72BC.toInt(), 0xA3FF72BC.toInt(),
    0x0A73F3EE, 0x1473F3EE, 0x2173F3EE, 0x2F73F3EE, 0x3F73F3EE,
    0x5273F3EE, 0x6873F3EE, 0x8273F3EE.toInt(), 0xA373F3EE.toInt(),
)

private fun contrastingInk(color: Int): Int {
    val light = 3 * ((color ushr 16) and 255) + 6 * ((color ushr 8) and 255) + (color and 255)
    return if (light >= 1250) STAGE_NIGHT else WHITE
}

private fun beat(t: Int, period: Int): Int =
    (abs(lvTrigoSin((t * 360) / period)) * THEME_ONE) / 32_768

private fun barRest(i: Int): Int = 2 + ((i * 19 + i * i * 7) % 13)

private fun barInk(i: Int, accent: Int): Int = when {
    i % 9 < 3 -> STAGE_AQUA
    i % 9 == 4 -> WHITE
    else -> accent
}

private fun waveform(fb: C8Surface, y: Int, t: Int, height: Int, pulse: Int, accent: Int) {
    for (i in 0 until 65) {
        val dynamic = beat(t + 23 * i, 496) + beat(t + 87 * i, 780)
        val rest = barRest(i)
        val h = themeScale(rest + themeScale(dynamic / 82 - rest, pulse), height)
        val x = 18 + i * 5
        if (h > 0) themeBox(fb, x, y - h, 3, h, barInk(i, accent))
        if (h > 6) themeBox(fb, x, y - h - 3, 3, 1, WHITE)
    }
}

private fun vinylGloss(fb: C8Surface, cx: Int, cy: Int, end: Int, span: Int) {
    for (i in 0 until span) {
        val a = (end - i) % 360
        val x = lvTrigoSin(a + 90)
        val y = lvTrigoSin(a)
        val tone = when {
            i < 4 -> STAGE_IRIS
            i < 13 -> STAGE_GROOVE
            else -> STAGE_VELVET
        }
        var sign = -1
        while (sign <= 1) {
            themeLine(
                fb,
                cx + (sign * 34 * x) / 32_768,
                cy + (sign * 34 * y) / 32_768,
                cx + (sign * 58 * x) / 32_768,
                cy + (sign * 58 * y) / 32_768,
                1,
                tone,
            )
            sign += 2
        }
    }
}

private fun vinylSurface(fb: C8Surface, cx: Int, cy: Int, angle: Int) {
    var r = 34
    while (r < 59) {
        themeRing(fb, cx, cy, r, 1, STAGE_VELVET)
        r += 4
    }
    vinylGloss(fb, cx, cy, angle, 24)
    themeStar(fb, cx - 41, cy - 30, 6, STAGE_AQUA)
    themeStar(fb, cx - 33, cy - 37, 3, WHITE)
}

private fun spotlights(f: ThemeFrame, fb: C8Surface) {
    val t = f.ms
    var power = themeScale(themePhase(t, 0, 360), THEME_ONE - themePhase(t, 1370, 2200))
    power = themeScale(power, THEME_ONE - themePhase(f.exitMs, 0, 260))
    val length = themeScale(96, power)
    if (length == 0) return
    for (i in 0 until 4) {
        val x = i * 90 + 45
        val tilt = (lvTrigoSin((t / 4 + 96 * i) % 360) * 84) / 32_768
        val baseIdx = BEAM_START + (i % 2) * BEAM_STEPS
        for (y in 0 until length) {
            val level = BEAM_STEPS - 1 - (y * (BEAM_STEPS - 1)) / length
            val mid = x + (tilt * y) / 96
            val r = 3 + y / 4
            themeBox(fb, mid - r, 54 + y, 2 * r, 1, STAGE_COLORS[baseIdx + level - 1])
            themeBox(fb, mid - r / 2, 54 + y, r, 1, STAGE_COLORS[baseIdx + level])
        }
        val glint = themeScale(10, power)
        if (glint != 0) themeStar(fb, x, 57, glint, WHITE)
    }
}

internal val themeBangdream = object : PassDesign {
    override val accent = 0xFFFF478C.toInt()
    override val colors = STAGE_COLORS

    override fun prepare(card: PassCardState, profile: PassProfile, images: PassImages, raster: GlyphRasterizer) {
        val fb = card.art
        val color = card.accent
        val ink = contrastingInk(color)
        for (y in 0 until 31) {
            val x = 23 - y / 3
            themeBox(fb, x, 17 + y, 222, 1, 0xE8181530.toInt())
            themeBox(fb, x, 17 + y, 52, 1, color)
            themeBox(fb, x + 224, 17 + y, 4, 1, STAGE_AQUA)
            themeBox(fb, x + 230, 17 + y, 2, 1, WHITE)
        }
        themeDisc(fb, 30, 32, 3, ink)
        themeText(fb, 39, 25, 31, 13, "LIVE", ink, TextAlign.LEFT, raster)
        themeText(fb, 79, 25, 149, 14, profile.group.ifEmpty { "LIVE SESSION" }, WHITE, TextAlign.LEFT, raster)
        if (!passImg(fb, images.logo, 261, 9, 86, 44)) {
            for (i in 0 until 15) {
                val h = 4 + beat(i * 90, 960) / 55
                themeBox(fb, 270 + i * 5, 32 - h / 2, 3, h, STAGE_SHADE)
                themeBox(fb, 269 + i * 5, 31 - h / 2, 3, h, if (i < 8) STAGE_AQUA else color)
            }
        }

        waveform(fb, 493, 0, THEME_ONE, 0, color)
        themeDisc(fb, 77, 562, 62, STAGE_SHADE)
        themeDisc(fb, 74, 559, 62, STAGE_NIGHT)
        themeRing(fb, 74, 559, 62, 2, color)
        vinylSurface(fb, 74, 559, 156)
        themeDisc(fb, 74, 559, 30, color)
        themeRing(fb, 74, 559, 27, 1, ink)
        if (!passImg(fb, images.icon, 58, 538, 32, 26)) {
            themeDisc(fb, 74, 550, 7, ink)
            themeDisc(fb, 74, 550, 3, color)
        }
        themeText(fb, 52, 564, 44, 10, profile.code.ifEmpty { "SIDE A" }, ink, TextAlign.CENTER, raster)

        for (y in 0 until 128) {
            val bevel = maxOf(0, y - 113)
            themeBox(fb, 145, 499 + y, 203 - bevel, 1, STAGE_SHADE)
            themeBox(fb, 142, 496 + y, 203 - bevel, 1, if (y < 77) STAGE_NIGHT else STAGE_VELVET)
            themeBox(fb, 340 - bevel, 496 + y, 5, 1, color)
        }
        for (y in 0 until 18) {
            themeBox(fb, 142, 496 + y, 89 - y / 2, 1, color)
        }
        themeText(fb, 148, 498, 73, 12, profile.tag.ifEmpty { "ARTIST" }, ink, TextAlign.LEFT, raster)
        themeText(fb, 234, 499, 98, 12, profile.role, STAGE_LILAC, TextAlign.RIGHT, raster)
        themeText(fb, 151, if (profile.alias.isNotEmpty()) 518 else 528, 182, 32, profile.name, WHITE, TextAlign.LEFT, raster)
        themeText(fb, 152, 553, 179, 12, profile.alias, STAGE_AQUA, TextAlign.LEFT, raster)
        themeText(fb, 152, if (profile.detail.isNotEmpty()) 578 else 589, 179, 14, profile.quote, WHITE, TextAlign.LEFT, raster)
        themeText(fb, 152, if (profile.quote.isNotEmpty()) 600 else 589, if (profile.rating > 0) 127 else 172, 12, profile.detail, STAGE_LILAC, TextAlign.LEFT, raster)
        for (i in 0 until profile.rating) {
            themeStar(fb, 322 - i * 8, 607, 3, STAGE_AQUA)
        }
    }

    override fun draw(f: ThemeFrame) {
        val t = f.ms
        val exit = f.exitMs
        if (f.prevMs < 2200 || exit >= 0) {
            val head = themeRegion(f, 0, 0, 360, 150)
            spotlights(f, head)
            val slide = themeEase(themePhase(t, 140, 660))
            val leave = themePhase(exit, 10, 345)
            val offset = themeScale(260, THEME_ONE - slide) + themeScale(260, leave)
            themeReveal(f, 0, 8, 255, 47, -offset, 0)
            val logo = themeEase(themePhase(t, 370, 820))
            themeReveal(f, 255, 8, 105, 47, themeScale(106, THEME_ONE - logo + leave), 0)
            themePresent(f)
        }

        val ticket = themeRegion(f, 0, 460, 360, 180)
        val intro = themeEase(themePhase(t, 530, 1220))
        val fall = themePhase(exit, 100, 500)
        var dy = themeScale(147, THEME_ONE - intro) + themeScale(146, themeScale(fall, fall))
        val bounce = THEME_ONE - abs(2 * themePhase(t, 1060, 1410) - THEME_ONE)
        dy -= themeScale(6, bounce)
        val vinyl = themeEase(themePhase(t, 340, 1000))
        val split = themeEase(themePhase(exit, 0, 380))
        val dx = -themeScale(142, THEME_ONE - vinyl + split)
        themeReveal(f, 0, 36, 141, 144, dx, 0)
        themeReveal(f, 141, 36, 219, 144, 0, dy)
        if (vinyl != 0 && t < 2820) {
            val spin = themeEase(themePhase(t, 340, 2820))
            val end = 456 + themeScale(780, spin)
            val span = themeScale(28, THEME_ONE - themePhase(t, 2200, 2820))
            vinylGloss(ticket, 74 + dx, 99, end, span)
        }
        val height = themeScale(themePhase(t, 300, 850), THEME_ONE - themePhase(exit, 0, 260))
        val pulse = THEME_ONE - themePhase(t, 2240, 3000)
        waveform(ticket, 33, t, height, pulse, f.card.accent)
        themePresent(f)
    }

    override fun idle(f: ThemeFrame) {
        val t = f.idleMs % 4000
        val pulse = beat(t, 8000)
        var fb = themeRegion(f, 18, 465, 323, 28)
        themeReveal(f, 0, 0, 323, 28, 0, 0)
        for (i in 0 until 65) {
            val mix = (beat(t + 23 * i, 1000) + beat(t + 87 * i, 1600)) / 2
            val rise = themeScale(11, themeScale(mix, pulse))
            if (rise == 0) continue
            val x = 5 * i
            val y = 28 - barRest(i)
            themeBox(fb, x, y - 3, 3, 1, 0)
            themeBox(fb, x, y - rise, 3, rise, barInk(i, f.card.accent))
            if (y - rise < 22) themeBox(fb, x, y - rise - 3, 3, 1, WHITE)
        }
        themePresent(f)

        fb = themeRegion(f, 14, 499, 121, 121)
        themeReveal(f, 0, 0, 121, 121, 0, 0)
        val turn = ((f.idleMs % 12_000) * 360) / 12_000
        if (turn != 0) {
            themeRing(fb, 60, 60, 59, 27, STAGE_NIGHT)
            vinylSurface(fb, 60, 60, 156 + turn)
        }
        themePresent(f)
    }
}

private const val FILE_WINE = 0xFF56152C.toInt()
private const val FILE_GILT = 0xFFCB9856.toInt()
private const val FILE_IVORY = 0xFFFFF1D4.toInt()
private const val FILE_FIBRE = 0xFFEDD9B6.toInt()
private const val FILE_EDGE = 0xFFA78461.toInt()
private const val FILE_INK = 0xFF332027.toInt()
private const val FILE_COPPER = 0xFF916445.toInt()

private val FILE_COLORS = intArrayOf(
    FILE_WINE, FILE_GILT, FILE_IVORY, FILE_FIBRE, FILE_EDGE, FILE_INK, FILE_COPPER, STAGE_NIGHT, STAGE_SHADE,
)

private fun solidDiamond(fb: C8Surface, x: Int, y: Int, r: Int, ink: Int) {
    for (j in -r..r) {
        val w = r - abs(j)
        themeBox(fb, x - w, y + j, 2 * w + 1, 1, ink)
    }
}

internal val themeManosaba = object : PassDesign {
    override val accent = 0xFFB32649.toInt()
    override val colors = FILE_COLORS

    override fun prepare(card: PassCardState, profile: PassProfile, images: PassImages, raster: GlyphRasterizer) {
        val fb = card.art
        for (y in 0 until 35) {
            val span = 178 + abs(17 - y)
            themeBox(fb, 0, 19 + y, span, 1, FILE_WINE)
            themeBox(fb, span - 7, 19 + y, 2, 1, FILE_GILT)
        }
        themeBox(fb, 0, 22, 184, 1, FILE_GILT)
        themeBox(fb, 0, 50, 184, 1, FILE_GILT)
        themeBox(fb, 0, 57, 145, 1, FILE_GILT)
        solidDiamond(fb, 145, 57, 3, FILE_GILT)
        solidDiamond(fb, 154, 57, 2, FILE_IVORY)
        solidDiamond(fb, 161, 57, 1, FILE_GILT)
        solidDiamond(fb, 20, 36, 9, FILE_GILT)
        solidDiamond(fb, 20, 36, 7, FILE_WINE)
        themeStar(fb, 20, 36, 5, FILE_IVORY)
        themeText(fb, 37, 28, 128, 14, profile.group.ifEmpty { "ARCHIVE" }, FILE_IVORY, TextAlign.LEFT, raster)

        for (x in 0 until 48) {
            val h = 71 + (abs(x - 24) * 2) / 3
            themeBox(fb, 290 + x, 0, 1, h, FILE_WINE)
            themeBox(fb, 290 + x, h - 5, 1, 2, FILE_GILT)
        }
        themeBox(fb, 293, 0, 1, 80, FILE_GILT)
        themeBox(fb, 334, 0, 1, 80, FILE_GILT)
        if (!passImg(fb, images.logo, 298, 18, 32, 42)) {
            themeLine(fb, 314, 0, 314, 18, 1, FILE_GILT)
            solidDiamond(fb, 314, 39, 21, FILE_GILT)
            solidDiamond(fb, 314, 39, 19, FILE_WINE)
            themeRing(fb, 314, 39, 12, 1, FILE_GILT)
            themeStar(fb, 314, 39, 10, FILE_IVORY)
            themeDisc(fb, 314, 39, 2, FILE_WINE)
            themeDisc(fb, 314, 65, 2, FILE_IVORY)
        }

        themeBox(fb, 15, 486, 335, 147, STAGE_SHADE)
        themeBox(fb, 11, 482, 335, 147, FILE_WINE)
        for (i in 0 until 14) {
            themeBox(fb, 27 + i, 468 + i, 103 - 2 * i, 1, FILE_WINE)
        }
        themeText(fb, 39, 469, 78, 10, "CASE FILE", FILE_IVORY, TextAlign.CENTER, raster)
        var grain = 1707u
        var tear = 3
        for (x in 0 until 325) {
            grain = grain * 1_664_525u + 1_013_904_223u
            tear = (tear + (grain % 3u).toInt() - 1).coerceIn(0, 6)
            val rough = 1 + ((grain shr 8) % 3u).toInt()
            themeBox(fb, 16 + x, 484, 1, 134 + tear, FILE_IVORY)
            themeBox(fb, 16 + x, 618 + tear - rough, 1, rough, FILE_FIBRE)
        }
        for (i in 0 until 140) {
            themeBox(fb, 18 + (i * 97) % 319, 488 + (i * 31 + i * i * 7) % 125, 1 + i % 3, 1, FILE_FIBRE)
        }
        themeBox(fb, 23, 484, 2, 136, FILE_EDGE)
        themeBox(fb, 27, 484, 1, 136, FILE_FIBRE)
        for (i in 0 until 4) {
            val y = 499 + i * 34
            themeDisc(fb, 22, y, 4, FILE_COPPER)
            themeBox(fb, 7, y - 2, 17, 5, FILE_INK)
            themeBox(fb, 8, y - 1, 14, 2, FILE_GILT)
        }
        themeText(fb, 38, if (profile.alias.isNotEmpty()) 490 else 501, 197, 32, profile.name, FILE_INK, TextAlign.LEFT, raster)
        themeText(fb, 39, 527, 200, 12, profile.alias, FILE_WINE, TextAlign.LEFT, raster)
        themeText(fb, 240, 493, 87, 13, profile.code, FILE_WINE, TextAlign.RIGHT, raster)
        themeBox(fb, 39, 547, 190, 1, FILE_EDGE)
        solidDiamond(fb, 229, 547, 3, FILE_COPPER)
        if (profile.role.isNotEmpty()) {
            solidDiamond(fb, 43, 563, 4, FILE_WINE)
            themeText(fb, 54, 554, 179, 14, profile.role, FILE_WINE, TextAlign.LEFT, raster)
        }
        themeText(fb, 39, 575, 196, 14, profile.quote, FILE_INK, TextAlign.LEFT, raster)
        themeText(fb, 39, 599, 198, 11, profile.detail, FILE_COPPER, TextAlign.LEFT, raster)
        for (i in 0 until profile.rating) {
            solidDiamond(fb, 286 + (2 * i - profile.rating + 1) * 6, 607, 3, FILE_WINE)
        }

        val cx = 286
        val cy = 557
        val ink = contrastingInk(card.accent)
        themeDisc(fb, cx + 1, cy + 2, 39, FILE_EDGE)
        themeDisc(fb, cx, cy, 39, FILE_WINE)
        themeDisc(fb, cx, cy, 36, card.accent)
        themeRing(fb, cx, cy, 33, 1, ink)
        themeRing(fb, cx, cy, 30, 1, ink)
        for (i in 0 until 20) {
            val deg = i * 18
            val x = cx + (32 * lvTrigoSin(deg + 90)) / 32_768
            val y = cy + (32 * lvTrigoSin(deg)) / 32_768
            themeDisc(fb, x, y, 1, ink)
        }
        if (!passImg(fb, images.icon, cx - 10, cy - 26, 20, 19)) {
            themeStar(fb, cx, cy - 17, 7, ink)
            themeStar(fb, cx - 12, cy - 14, 3, ink)
            themeStar(fb, cx + 12, cy - 14, 3, ink)
        }
        themeBox(fb, cx - 42, cy - 7, 84, 20, FILE_WINE)
        themeBox(fb, cx - 41, cy - 5, 82, 1, FILE_GILT)
        themeBox(fb, cx - 41, cy + 10, 82, 1, FILE_GILT)
        themeText(fb, cx - 38, cy - 3, 76, 12, profile.tag.ifEmpty { "FILED" }, FILE_IVORY, TextAlign.CENTER, raster)
        solidDiamond(fb, cx, cy + 21, 4, ink)
        themeBox(fb, cx - 12, cy + 21, 25, 1, ink)
    }

    override fun draw(f: ThemeFrame) {
        val t = f.ms
        val exit = f.exitMs
        if (f.prevMs < 1010 || exit >= 0) {
            themeRegion(f, 0, 0, 360, 112)
            val group = themeEase(themePhase(t, 130, 755))
            val retreat = themeEase(themePhase(exit, 85, 480))
            themeReveal(f, 0, 0, 204, 112, -themeScale(204, THEME_ONE - group + retreat), 0)
            val mark = themeEase(themePhase(t, 0, 680))
            val sway = THEME_ONE - abs(2 * themePhase(t, 580, 1010) - THEME_ONE)
            val lift = themeEase(themePhase(exit, 0, 340))
            themeReveal(f, 279, 0, 81, 112, themeScale(4, sway), -themeScale(90, THEME_ONE - mark + lift))
            themePresent(f)
        }
        val fb = themeRegion(f, 0, 460, 360, 180)
        val unfold = themeEase(themePhase(t, 360, 1580))
        val close = themeScale(180, themeEase(themePhase(exit, 0, 480)))
        val edge = themeScale(180, unfold) - close
        if (edge > 0) {
            themeReveal(f, 0, 0, 360, edge, 0, 0)
            if (t < 1940 && edge > 55) {
                themeBox(fb, 242, 55, 89, minOf(86, edge - 55), FILE_IVORY)
            }
            if (edge > 86 && t < 1890) {
                val x = 39 + themeScale(190, themePhase(t, 1330, 1890))
                themeBox(fb, x, 84, 233 - x, 7, FILE_IVORY)
            }
            if (edge < 170) {
                themeBox(fb, 15, edge - 6, 329, 7, FILE_EDGE)
                themeBox(fb, 15, edge - 7, 329, 5, FILE_FIBRE)
                themeBox(fb, 15, edge - 6, 329, 2, FILE_IVORY)
            }
        }
        if (exit <= 0) {
            val pen = themePhase(t, 1330, 1890)
            if (pen in 1 until THEME_ONE) {
                val x = 39 + themeScale(190, pen)
                themeLine(fb, x, 87, x + 14, 65, 2, FILE_WINE)
                themeLine(fb, x + 6, 77, x + 14, 65, 4, FILE_GILT)
            }
            val hit = themePhase(t, 1760, 1940)
            if (hit in 1 until THEME_ONE) {
                val r = 39 + themeScale(27, THEME_ONE - hit)
                themeRing(fb, 286, 97, r, 2, FILE_WINE)
                themeRing(fb, 286, 97, r - 5, 1, FILE_GILT)
            }
            val spread = themePhase(t, 1940, 2620)
            if (spread in 1 until THEME_ONE) {
                val r = 41 + themeScale(24, themeEase(spread))
                for (i in 0 until 10) {
                    val x = 286 + (r * lvTrigoSin(90 + 36 * i)) / 32_768
                    val y = 97 + (r * lvTrigoSin(36 * i)) / 32_768
                    val radius = themeScale(5, THEME_ONE - spread)
                    if (radius != 0) themeStar(fb, x, y, radius, if (i % 2 != 0) FILE_WINE else FILE_GILT)
                }
            }
            val flash = themePhase(t, 2350, 3000)
            val glint = themeScale(7, THEME_ONE - abs(2 * flash - THEME_ONE))
            if (glint != 0) {
                themeStar(fb, 259 + themeScale(54, flash), 78 - themeScale(12, flash), glint, WHITE)
            }
        }
        themePresent(f)
    }

    override fun idle(f: ThemeFrame) {
        val t = f.idleMs % 8000
        var fb = themeRegion(f, 246, 516, 80, 34)
        themeReveal(f, 0, 0, 80, 34, 0, 0)
        val q = themePhase(t, 0, 5600)
        if (q in 1 until THEME_ONE) {
            val angle = 205 + themeScale(130, q)
            val size = themeScale(5, beat(t, 11_200))
            for (i in 0 until size * 3) {
                val x = 40 + (34 * lvTrigoSin(angle - i + 90)) / 32_768
                val y = 41 + (34 * lvTrigoSin(angle - i)) / 32_768
                if (i == 0) themeStar(fb, x, y, size, FILE_IVORY)
                else themeBox(fb, x, y, 1, 1, if (i < 5) FILE_IVORY else FILE_GILT)
            }
        }
        themePresent(f)

        fb = themeRegion(f, 285, 62, 58, 28)
        themeReveal(f, 0, 0, 58, 28, 0, 0)
        val fold = themePhase(t, 4100, 8000)
        if (fold != 0) {
            val x = themeScale(47, fold)
            val size = themeScale(4, beat(t - 4100, 7800))
            themeStar(fb, 5 + x, 5 + (abs(x - 24) * 2) / 3, size, FILE_IVORY)
        }
        themePresent(f)
    }
}

// ============================================================================
// 3. 崩坏：星穹铁道 & 4. 原神 (pass_celestial.c)
// ============================================================================

private const val CEL_NIGHT = 0xFF18253E.toInt()
private const val CEL_BLUE_INK = 0xFF344762.toInt()
private const val CEL_PAPER = 0xFFFFF0D0.toInt()
private const val CEL_WATERMARK = 0xFFF1DFB7.toInt()
private const val CEL_BRASS = 0xFFB58B46.toInt()
private const val CEL_GOLD = 0xFFFFCF76.toInt()
private const val CEL_SILK = 0xFFFFEFB6.toInt()
private const val CEL_TRAIL = 0x92FFD996.toInt()
private const val CEL_SHADE = 0x90071228.toInt()

private val TICKET_COLORS = intArrayOf(
    CEL_NIGHT, CEL_BLUE_INK, CEL_PAPER, CEL_WATERMARK, CEL_BRASS, CEL_GOLD, CEL_SILK, CEL_TRAIL, CEL_SHADE,
)

private fun accelerate(p: Int): Int = themeScale(p, p)

private fun wireDiamond(fb: C8Surface, x: Int, y: Int, w: Int, h: Int, color: Int) {
    themeLine(fb, x - w, y, x, y - h, 1, color)
    themeLine(fb, x, y - h, x + w, y, 1, color)
    themeLine(fb, x + w, y, x, y + h, 1, color)
    themeLine(fb, x, y + h, x - w, y, 1, color)
}

private fun caption(
    fb: C8Surface,
    x: Int,
    y: Int,
    w: Int,
    size: Int,
    s: String,
    color: Int,
    align: TextAlign,
    raster: GlyphRasterizer,
) {
    if (s.isEmpty()) return
    themeText(fb, x + 1, y + 1, w, size, s, CEL_SHADE, align, raster)
    themeText(fb, x, y, w, size, s, color, align, raster)
}

private fun railY(x: Int): Int = 94 - (x * x) / 1800

private const val TICKET_Y = 460
private const val TICKET_H = 180
private const val TICKET_SEAM = 263

internal val themeStarrail = object : PassDesign {
    override val accent = 0xFF83DBEA.toInt()
    override val colors = TICKET_COLORS

    override fun prepare(card: PassCardState, profile: PassProfile, images: PassImages, raster: GlyphRasterizer) {
        val fb = card.art
        themeBox(fb, 16, 18, 3, 34, CEL_GOLD)
        caption(fb, 27, 16, 196, 10, "INTERSTELLAR   /   LINE", CEL_SILK, TextAlign.LEFT, raster)
        caption(fb, 27, 30, 201, 16, profile.group, WHITE, TextAlign.LEFT, raster)
        passImg(fb, images.logo, 238, 7, 56, 26)
        var rx = 0
        while (rx < 360) {
            val y = railY(rx)
            val y2 = railY(rx + 6)
            themeLine(fb, rx, y + 2, rx + 6, y2 + 2, 1, CEL_SHADE)
            themeLine(fb, rx, y, rx + 6, y2, 1, CEL_GOLD)
            themeLine(fb, rx, y + 8, rx + 6, y2 + 8, 1, CEL_TRAIL)
            themeLine(fb, rx, y + 5, rx + 1, y + 7, 1, CEL_TRAIL)
            rx += 6
        }
        val stops = intArrayOf(38, 123, 201, 304)
        for (i in stops.indices) {
            val x = stops[i]
            val y = railY(x)
            val r = if (i == 2) 8 else 5
            themeDisc(fb, x, y, r, CEL_NIGHT)
            themeRing(fb, x, y, r, 1, CEL_SILK)
            if (i == 2) {
                wireDiamond(fb, x, y, 11, 14, CEL_GOLD)
                themeStar(fb, x, y, 6, card.accent)
            } else {
                themeDisc(fb, x, y, 2, card.accent)
            }
        }
        themeStar(fb, 92, 71, 3, CEL_SILK)
        themeStar(fb, 315, 63, 4, CEL_SILK)
        themeStar(fb, 150, 107, 2, WHITE)

        for (y in 481 until 624) {
            val bevel = maxOf(0, abs(y - 552) - 65)
            themeBox(fb, 12 + bevel, y, TICKET_SEAM - 12 - bevel, 1, if (y < 506) CEL_GOLD else CEL_PAPER)
            themeBox(fb, TICKET_SEAM, y, 85 - bevel, 1, CEL_NIGHT)
        }
        themeBox(fb, 18, 506, 2, 102, CEL_BRASS)
        themeBox(fb, 18, 608, 18, 1, CEL_BRASS)
        themeBox(fb, 18, 615, 232, 2, CEL_BRASS)
        themeBox(fb, 18, 615, 42, 2, CEL_NIGHT)
        themeBox(fb, 23, 489, 4, 8, CEL_NIGHT)
        themeText(fb, 32, 487, 131, 12, "BOARDING PASS", CEL_NIGHT, TextAlign.LEFT, raster)
        themeText(fb, 164, 487, 83, 12, profile.role, CEL_NIGHT, TextAlign.RIGHT, raster)

        themeRing(fb, 210, 553, 40, 1, CEL_WATERMARK)
        themeRing(fb, 210, 553, 35, 1, CEL_WATERMARK)
        for (i in 0 until 24) {
            val a = i * 0.2617993878
            val r = if (i % 3 != 0) 32 else 26
            themeLine(
                fb,
                (210 + cos(a) * r).toInt(),
                (553 + sin(a) * r).toInt(),
                (210 + cos(a) * 36).toInt(),
                (553 + sin(a) * 36).toInt(),
                1,
                CEL_WATERMARK,
            )
        }
        wireDiamond(fb, 210, 553, 20, 31, CEL_WATERMARK)
        wireDiamond(fb, 210, 553, 31, 20, CEL_WATERMARK)
        themeText(fb, 28, if (profile.alias.isNotEmpty()) 512 else 520, 216, 28, profile.name, CEL_NIGHT, TextAlign.LEFT, raster)
        themeText(fb, 29, 547, if (profile.rating > 0) 143 else 215, 14, profile.alias, CEL_BLUE_INK, TextAlign.LEFT, raster)
        for (i in 0 until profile.rating) {
            themeStar(fb, 239 - i * 13, 554, 5, CEL_BRASS)
        }
        themeBox(fb, 29, 570, 216, 1, CEL_BRASS)
        themeText(fb, 29, if (profile.detail.isNotEmpty()) 577 else 585, 217, 14, profile.quote, CEL_NIGHT, TextAlign.LEFT, raster)
        themeText(fb, 29, 597, 217, 10, profile.detail, CEL_BLUE_INK, TextAlign.LEFT, raster)

        themeText(fb, 270, 490, 70, 12, profile.code, CEL_SILK, TextAlign.CENTER, raster)
        themeRing(fb, 305, 533, 23, 1, CEL_BRASS)
        if (!passImg(fb, images.icon, 289, 517, 32, 32)) {
            themeRing(fb, 305, 533, 17, 1, CEL_GOLD)
            themeLine(fb, 281, 544, 329, 522, 1, card.accent)
            themeStar(fb, 305, 533, 11, CEL_SILK)
            themeDisc(fb, 323, 525, 3, card.accent)
        }
        themeText(fb, 270, 562, 70, 12, profile.tag, WHITE, TextAlign.CENTER, raster)
        for (i in 0 until 16) {
            themeBox(fb, 274 + i * 4, 586, 1 + (i * i + i * 7 + 1) % 3, 21 - i % 4, if (i % 5 != 0) CEL_SILK else CEL_GOLD)
        }
        themeBox(fb, 274, 612, 62, 1, card.accent)

        var py = 492
        while (py < 613) {
            themeBox(fb, TICKET_SEAM - 1, py, 2, 3, CEL_BRASS)
            py += 6
        }
        themeDisc(fb, TICKET_SEAM, 481, 6, 0)
        themeDisc(fb, TICKET_SEAM, 623, 6, 0)
        themeDisc(fb, 12, 552, 7, 0)
        themeDisc(fb, 347, 552, 7, 0)
    }

    override fun draw(f: ThemeFrame) {
        val t = f.ms
        val exit = f.exitMs
        if (f.prevMs < 1210 || exit >= 0) {
            val fb = themeRegion(f, 0, 0, 360, 116)
            val track = themePhase(t, 0, 1210)
            val x = themeScale(408, track)
            val dy = -themeScale(116, accelerate(themePhase(exit, 0, 380)))
            themeReveal(f, 0, 0, minOf(360, x), 116, 0, dy)
            if (track in 1 until THEME_ONE) {
                for (i in 4 downTo 1) {
                    val tail = x - i * 11
                    if (tail >= 0) {
                        themeLine(fb, tail, railY(tail) + dy, tail + 10, railY(tail + 10) + dy, 1 + (4 - i), if (i > 2) CEL_GOLD else CEL_SILK)
                    }
                }
                themeStar(fb, x, railY(x) + dy, 8, WHITE)
            }
            themePresent(f)
        }
        if (t < 470) return
        val fb = themeRegion(f, 0, TICKET_Y, 360, TICKET_H)
        val mainIn = themeEase(themePhase(t, 470, 1460))
        val stubIn = themeEase(themePhase(t, 1080, 1900))
        val tear = themePhase(exit, 0, 180)
        val mainOut = accelerate(themePhase(exit, 130, 500))
        val stubOut = accelerate(themePhase(exit, 45, 395))
        val x1 = -themeScale(TICKET_SEAM, THEME_ONE - mainIn) - themeScale(TICKET_SEAM, mainOut) - themeScale(5, tear)
        val x2 = themeScale(36, THEME_ONE - stubIn) + themeScale(98, stubOut) + themeScale(8, tear)
        val y2 = themeScale(167, THEME_ONE - stubIn) - themeScale(32, stubOut)
        themeReveal(f, 0, 0, TICKET_SEAM, TICKET_H, x1, themeScale(21, mainOut))
        themeReveal(f, TICKET_SEAM, 0, 360 - TICKET_SEAM, TICKET_H, x2, y2)
        if (tear in 1 until THEME_ONE && stubIn == THEME_ONE) {
            val cut = themeScale(132, tear)
            for (i in 0 until 4) {
                val y = 26 + cut - i * 10
                if (y >= 26) themeBox(fb, TICKET_SEAM + x1 - i, y, 4 + i * 2, 2, CEL_GOLD)
            }
            themeStar(fb, TICKET_SEAM, 26 + cut, 5, WHITE)
        }
        val punch = themePhase(t, 1890, 2340)
        if (punch in 1 until THEME_ONE && exit <= 0) {
            val y = 27 + themeScale(130, punch)
            themeDisc(fb, TICKET_SEAM, y, 5, CEL_NIGHT)
            themeRing(fb, TICKET_SEAM, y, 5, 1, f.card.accent)
            themeStar(fb, TICKET_SEAM, y, 4, WHITE)
        }
        val glint = themePhase(t, 2130, 3000)
        if (glint in 1 until THEME_ONE && exit <= 0) {
            val x = 16 + themeScale(324, glint)
            val size = themeScale(9, THEME_ONE - abs(2 * glint - THEME_ONE))
            themeStar(fb, x, 155, size, WHITE)
            if (x > TICKET_SEAM) themeStar(fb, 305, 50, size, CEL_GOLD)
        }
        themePresent(f)
    }

    override fun idle(f: ThemeFrame) {
        val ms = f.idleMs % 8000
        val head = themeScale(420, themePhase(ms, 0, 6100)) - 10
        var x = 0
        while (x < 360) {
            val top = railY(x + 90) - 9
            val fb = idlePatch(f, x, top, 90, railY(x) + 10 - top)
            if (head in (x - 7)..(x + 125)) {
                for (k in 4 downTo 1) {
                    val tail = head - 8 * k
                    themeLine(fb, tail - x, railY(tail) - top, tail + 8 - x, railY(tail + 8) - top, if (k == 1) 2 else 1, if (k > 2) CEL_TRAIL else f.card.accent)
                }
                themeDisc(fb, head - x, railY(head) - top, 3, f.card.accent)
                themeStar(fb, head - x, railY(head) - top, 7, WHITE)
            }
            themePresent(f)
            x += 90
        }
        val fb = idlePatch(f, 271, 607, 68, 12)
        val q = themePhase(ms, 5700, 8000)
        val r = themeScale(5, THEME_ONE - abs(2 * q - THEME_ONE))
        if (r != 0) {
            themeStar(fb, 3 + themeScale(61, q), 5, r, WHITE)
        }
        themePresent(f)
    }
}

private const val WIND_LEAF = 0xFF93E5DB.toInt()
private const val WIND_BRONZE = 0xFFBC985E.toInt()
private const val WIND_MOON = 0xFFFFF7DD.toInt()
private const val WIND_LATTICE = 0xBAFFDD90.toInt()
private const val WIND_ABYSS = 0xFF112838.toInt()
private const val WIND_LIGHT = 0xFFE8FFEF.toInt()

private val WIND_COLORS = intArrayOf(
    WIND_LEAF, WIND_BRONZE, WIND_MOON, WIND_LATTICE, WIND_ABYSS, WIND_LIGHT, CEL_GOLD, CEL_SILK, CEL_SHADE,
    0x10092032, 0x20092032, 0x30092032, 0x40092032,
    0x50092032, 0x60092032, 0x70092032, 0x80092032.toInt(),
    0x90092032.toInt(), 0xA0092032.toInt(), 0xB0092032.toInt(), 0xC0092032.toInt(),
    0xD0092032.toInt(), 0xE0092032.toInt(), 0xF0092032.toInt(),
)

private val CONSTELLATION_X = intArrayOf(212, 240, 264, 308, 299, 338)
private val CONSTELLATION_Y = intArrayOf(79, 39, 59, 15, 69, 85)
private const val WIND_Y = 460
private const val WIND_H = 180

private fun crystal(fb: C8Surface, cx: Int, cy: Int, radius: Int, accent: Int) {
    val height = (radius * 3) / 2
    for (y in -height..height) {
        val w = ((height - abs(y)) * radius) / height
        themeBox(fb, cx - w, cy + y, w + 1, 1, if (y < 0) WIND_LIGHT else accent)
        themeBox(fb, cx + 1, cy + y, w, 1, if (y < 0) accent else WIND_ABYSS)
    }
    wireDiamond(fb, cx, cy, radius + 2, height + 2, CEL_SILK)
}

private fun vineY(distance: Int): Int = 497 - ((distance - 64) * (distance - 64)) / 480

private fun windsweptLeaf(fb: C8Surface, x: Int, y: Int, side: Int, len: Int, color: Int) {
    val denom = (len * len) / 4
    for (i in 0 until len) {
        val w = 1 + (7 * (len - i) * i) / denom
        val rise = (i * (2 * len - i)) / (2 * len)
        themeBox(fb, x + i * side, y - rise - w / 2, 1, w, color)
        if (w >= 5) themeBox(fb, x + i * side, y - rise + 1, 1, 1, WIND_ABYSS)
    }
}

internal val themeGenshin = object : PassDesign {
    override val accent = WIND_LEAF
    override val colors = WIND_COLORS

    override fun prepare(card: PassCardState, profile: PassProfile, images: PassImages, raster: GlyphRasterizer) {
        val fb = card.art
        themeLine(fb, 36, 0, 36, 100, 1, WIND_LATTICE)
        themeDisc(fb, 36, 14, 2, CEL_SILK)
        wireDiamond(fb, 36, 48, 22, 29, WIND_BRONZE)
        wireDiamond(fb, 36, 48, 26, 21, CEL_SILK)
        themeDisc(fb, 36, 48, 18, WIND_ABYSS)
        themeRing(fb, 36, 48, 18, 1, card.accent)
        crystal(fb, 36, 48, 8, card.accent)
        themeStar(fb, 36, 90, 5, CEL_GOLD)
        caption(fb, 71, 18, 130, 16, profile.group, WIND_MOON, TextAlign.LEFT, raster)
        caption(fb, 71, 41, 130, 12, profile.role, CEL_SILK, TextAlign.LEFT, raster)
        caption(fb, 71, 59, 130, 12, profile.tag, WHITE, TextAlign.LEFT, raster)
        passImg(fb, images.logo, 71, 81, 92, 34)

        for (i in 1 until 6) {
            themeLine(fb, CONSTELLATION_X[i - 1], CONSTELLATION_Y[i - 1], CONSTELLATION_X[i], CONSTELLATION_Y[i], 1, WIND_LATTICE)
        }
        themeLine(fb, 264, 59, 299, 69, 1, WIND_LATTICE)
        for (i in 0 until 6) {
            val px = CONSTELLATION_X[i]
            val py = CONSTELLATION_Y[i]
            if (i == 2 || i == 4) wireDiamond(fb, px, py, 8, 11, card.accent)
            themeStar(fb, px, py, if (i % 2 != 0) 5 else 7, CEL_SILK)
            themeDisc(fb, px, py, 1, WHITE)
        }
        themeStar(fb, 282, 16, 2, WIND_MOON)
        themeStar(fb, 337, 47, 3, WIND_LEAF)
        themeStar(fb, 234, 86, 3, WIND_LEAF)
        themeStar(fb, 300, 90, 2, CEL_SILK)
        caption(fb, 220, 101, 122, 10, profile.code, CEL_SILK, TextAlign.RIGHT, raster)

        val rampStart = WIND_COLORS.size - 15
        for (y in 0 until S(WIND_H)) {
            val density = themeScale(15 * 64, themeEase(themePhase(y, 0, S(135))))
            val bayerRow = FBDRAW_BAYER8[y and 7]
            for (x in 0 until S(360)) {
                val level = density / 64 + if (bayerRow[x and 7] < density % 64) 1 else 0
                if (level > 0) fbWritePx(fb, x, y + S(WIND_Y), WIND_COLORS[rampStart + level - 1])
            }
        }

        var side = -1
        while (side <= 1) {
            var d = 20
            while (d < 160) {
                val x = 180 + side * d
                val y = vineY(d)
                themeLine(fb, x, y, x + side * 5, vineY(d + 5), 1, CEL_SILK)
                if (d < 145) {
                    themeLine(fb, x, y + 3 + (d - 20) / 14, x + side * 5, vineY(d + 5) + 3 + (d - 15) / 14, 1, WIND_LATTICE)
                }
                d += 5
            }
            for (i in 0 until 3) {
                val dd = 35 + i * 20
                windsweptLeaf(fb, 180 + side * dd, vineY(dd) - 1, side, 23 - i * 3, if (i == 1) CEL_SILK else card.accent)
            }
            wireDiamond(fb, 180 + side * 116, vineY(116), 7, 5, WIND_BRONZE)
            themeStar(fb, 180 + side * 116, vineY(116), 3, WHITE)
            themeStar(fb, 180 + side * 160, vineY(160), 5, CEL_SILK)
            themeLine(fb, 180 + side * 160, vineY(160) + 5, 180 + side * 160, 531, 1, WIND_LATTICE)
            wireDiamond(fb, 180 + side * 160, 535, 3, 6, card.accent)
            themeLine(fb, 180 + side * 50, 576, 180 + side * 115, 576, 1, WIND_LATTICE)
            wireDiamond(fb, 180 + side * 122, 576, 6, 3, CEL_SILK)
            windsweptLeaf(fb, 180 + side * 129, 576, side, 17, card.accent)
            side += 2
        }
        themeDisc(fb, 180, 486, 23, WIND_ABYSS)
        themeRing(fb, 180, 486, 23, 1, CEL_GOLD)
        themeRing(fb, 180, 486, 19, 1, card.accent)
        themeStar(fb, 180, 464, 4, WIND_MOON)

        if (!passImg(fb, images.icon, 167, 473, 26, 26)) {
            wireDiamond(fb, 180, 486, 14, 14, card.accent)
            themeStar(fb, 180, 486, 15, WIND_MOON)
            themeLine(fb, 169, 486, 191, 486, 1, CEL_SILK)
            themeDisc(fb, 180, 486, 3, WIND_ABYSS)
            themeDisc(fb, 180, 486, 2, card.accent)
        }
        caption(fb, 37, if (profile.alias.isNotEmpty()) 516 else 524, 286, 28, profile.name, WIND_MOON, TextAlign.CENTER, raster)
        caption(fb, 37, 549, 286, 14, profile.alias, CEL_SILK, TextAlign.CENTER, raster)
        if (profile.rating > 0) {
            for (i in 0 until profile.rating) {
                themeStar(fb, 180 + (2 * i + 1 - profile.rating) * 9, 576, 6, CEL_GOLD)
            }
        } else {
            wireDiamond(fb, 180, 576, 24, 4, WIND_LATTICE)
            themeStar(fb, 180, 576, 5, card.accent)
        }
        caption(fb, 15, if (profile.detail.isNotEmpty()) 590 else 598, 330, 14, profile.quote, WHITE, TextAlign.CENTER, raster)
        caption(fb, 15, 612, 330, 12, profile.detail, WIND_LIGHT, TextAlign.CENTER, raster)
    }

    override fun draw(f: ThemeFrame) {
        val t = f.ms
        val exit = f.exitMs
        if (f.prevMs < 1390 || exit >= 0) {
            val fb = themeRegion(f, 0, 0, 360, 120)
            val drop = themeEase(themePhase(t, 60, 790))
            val fly = accelerate(themePhase(exit, 70, 460))
            val y = -themeScale(120, THEME_ONE - drop + fly)
            themeReveal(f, 0, 0, 205, 120, 0, y)
            val sweep = themePhase(t, 160, 1260)
            val wipe = themePhase(exit, 0, 390)
            val span = themeScale(155, themeScale(sweep, THEME_ONE - wipe))
            themeReveal(f, 205, 0, span, 120, 0, 0)
            for (i in 0 until 6) {
                val px = CONSTELLATION_X[i]
                val py = CONSTELLATION_Y[i]
                val radius = 11 - abs(205 + span - px)
                if (radius > 0 && px < 205 + span) themeStar(fb, px, py, radius, WHITE)
            }
            themePresent(f)
        }
        if (t < 570) return
        val fb = themeRegion(f, 0, WIND_Y, 360, WIND_H)
        var half = 0
        for (y in 0 until WIND_H) {
            val delay = maxOf(0, y - 35) * 9
            val open = themeEase(themePhase(t, 570 + delay, 1580 + delay))
            val close = accelerate(themePhase(exit, 100 - y / 2, 500 - y))
            val w = themeScale(180, themeScale(open, THEME_ONE - close))
            if (y == 0) half = w
            themeReveal(f, 180 - w, y, w * 2, 1, 0, 0)
            if (w in 1 until 165 && y >= 52 && y % 13 == 0) {
                themeStar(fb, 180 - w, y, 2, CEL_SILK)
                themeStar(fb, 180 + w, y, 2, CEL_SILK)
            }
        }
        if (half in 9 until 164) {
            var s = -1
            while (s <= 1) {
                val y = vineY(half) - WIND_Y
                themeStar(fb, 180 + s * half, y, 7, WHITE)
                themeStar(fb, 180 + s * (half + 10), y - 7, 2, f.card.accent)
                s += 2
            }
        }
        val glint = themePhase(t, 2240, 3000)
        if (glint in 1 until THEME_ONE && exit <= 0) {
            val x = 40 + themeScale(280, glint)
            val size = themeScale(9, THEME_ONE - abs(glint * 2 - THEME_ONE))
            themeStar(fb, x, 116, size, WHITE)
            themeStar(fb, x - 15, 111, size / 3, f.card.accent)
        }
        themePresent(f)
    }

    override fun idle(f: ThemeFrame) {
        var fb = idlePatch(f, 204, 4, 144, 94)
        val ms = f.idleMs % 6000
        if (ms in 1 until 5400) {
            val i = ms / 1080
            val q = themePhase(ms % 1080, 0, 1080)
            val x0 = CONSTELLATION_X[i] - 204
            val y0 = CONSTELLATION_Y[i] - 4
            val dx = CONSTELLATION_X[i + 1] - 204 - x0
            val dy = CONSTELLATION_Y[i + 1] - 4 - y0
            val x = x0 + themeScale(dx, q)
            val y = y0 + themeScale(dy, q)
            val tail = maxOf(0, q - 260)
            val r = themeScale(8, themePhase(minOf(ms, 5400 - ms), 0, 330))
            if (r > 0) {
                themeLine(fb, x0 + themeScale(dx, tail), y0 + themeScale(dy, tail), x, y, 1, f.card.accent)
                themeStar(fb, x, y, r, WHITE)
            }
        }
        themePresent(f)

        fb = idlePatch(f, 20, 27, 33, 43)
        val shine = f.idleMs % 4000
        val q = themePhase(shine, 400, 3600)
        val r = themeScale(7, THEME_ONE - abs(2 * q - THEME_ONE))
        if (r != 0) {
            val x = 16 + themeScale(8, THEME_ONE - abs(2 * q - THEME_ONE))
            val y = 9 + themeScale(24, q)
            themeStar(fb, x, y, r, WHITE)
            themeStar(fb, 32 - x, 42 - y, r / 2, CEL_GOLD)
        }
        themePresent(f)
    }
}

// ============================================================================
// 5. 绝区零 & 6. 鸣潮 (pass_signal.c)
// ============================================================================

private const val TAPE_PAPER = 0xFFF9F9EC.toInt()
private const val TAPE_VINYL = 0xFF111217.toInt()
private const val TAPE_RUBBER = 0xFF272932.toInt()
private const val TAPE_STEEL = 0xFF9B9EAB.toInt()
private const val TAPE_LIME = 0xFFC4FF3D.toInt()
private const val TAPE_VERMILION = 0xFFFF642E.toInt()
private const val TAPE_EMBER = 0xFFB0482B.toInt()
private const val TAPE_OXIDE = 0xFF853629.toInt()

private val TAPE_PALETTE = intArrayOf(
    TAPE_PAPER, TAPE_VINYL, TAPE_RUBBER, TAPE_STEEL, TAPE_LIME, TAPE_VERMILION, TAPE_EMBER, TAPE_OXIDE,
)

private fun sine(angle: Int, amplitude: Int): Int =
    (lvTrigoSin(angle) * amplitude) / LV_TRIGO_SIN_MAX

private fun inkOn(bg: Int): Int {
    val luma = ((bg ushr 16) and 255) * 3 + ((bg ushr 8) and 255) * 6 + (bg and 255)
    return if (luma > 1350) TAPE_VINYL else WHITE
}

private fun sticker(fb: C8Surface, x: Int, y: Int, w: Int, h: Int, slope: Int, color: Int) {
    for (i in 0 until S(h)) {
        val dx = (S(slope) * (S(h) - i)) / S(h)
        fbFillRect(fb, S(x) + dx, S(y) + i, S(w), 1, color)
    }
}

private fun playTriangle(fb: C8Surface, x: Int, y: Int, color: Int) {
    for (i in 0 until 13) {
        themeBox(fb, x, y + i, 12 - abs(i - 6) * 2, 1, color)
    }
}

private fun spindle(fb: C8Surface, x: Int, y: Int, angle: Int, accent: Int) {
    themeDisc(fb, x, y, 16, TAPE_VINYL)
    themeRing(fb, x, y, 14, 1, TAPE_STEEL)
    themeDisc(fb, x, y, 10, TAPE_PAPER)
    themeDisc(fb, x, y, 5, TAPE_VINYL)
    for (i in 0 until 6) {
        val a = angle + 60 * i
        themeDisc(fb, x + sine(a + 90, 8), y + sine(a, 8), 2, if (i != 0) TAPE_VINYL else TAPE_VERMILION)
    }
    themeLine(fb, x + sine(angle + 90, 12), y + sine(angle, 12), x + sine(angle + 90, 15), y + sine(angle, 15), 2, accent)
}

private fun tapeWindow(fb: C8Surface, x: Int, y: Int, t: Int, tint: Int) {
    themeBox(fb, x, y, 93, 38, TAPE_VINYL)
    themeBox(fb, x + 28, y + 11, 35, 15, TAPE_RUBBER)
    for (j in 0 until 5) {
        themeBox(fb, x + 34 + j * 6, y + 12, 1, 5, TAPE_STEEL)
    }
    themeBox(fb, x + 34, y + 21, 24, 2, TAPE_STEEL)
    themeBox(fb, x + 48 + sine(((t % 8000) * 360) / 8000, 6), y + 18, 3, 7, TAPE_VERMILION)
    spindle(fb, x + 19, y + 19, 30 + ((t % 6000) * 360) / 6000, tint)
    spindle(fb, x + 74, y + 19, 90 + ((t % 4000) * 360) / 4000, tint)
}

private fun tapeOff(f: ThemeFrame, fb: C8Surface) {
    val shut = themeEase(themePhase(f.exitMs, 25, 300))
    if (shut == 0) return
    val cut = themeScale(88, shut)
    themeBox(fb, 0, 0, 360, cut, 0)
    themeBox(fb, 0, 176 - cut, 360, cut, 0)
    val half = themeScale(177, THEME_ONE - themeEase(themePhase(f.exitMs, 290, 490)))
    if (half > 0) {
        themeBox(fb, 180 - half, cut, 2 * half, 1, TAPE_PAPER)
        themeBox(fb, 180 - half, 175 - cut, 2 * half, 1, f.card.accent)
    }
}

internal val themeZzz = object : PassDesign {
    override val accent = TAPE_LIME
    override val colors = TAPE_PALETTE

    override fun prepare(card: PassCardState, profile: PassProfile, images: PassImages, raster: GlyphRasterizer) {
        val fb = card.art
        val tint = card.accent
        val ink = inkOn(tint)

        sticker(fb, 7, 18, 167, 26, 8, TAPE_VINYL)
        sticker(fb, 5, 15, 69, 26, 8, tint)
        playTriangle(fb, 18, 21, ink)
        themeText(fb, 33, 22, 37, 14, "PLAY", ink, TextAlign.LEFT, raster)
        themeText(fb, 85, 24, 74, 12, profile.code.ifEmpty { "SP  /  01" }, TAPE_PAPER, TextAlign.LEFT, raster)
        themeDisc(fb, 166, 29, 4, TAPE_VERMILION)
        card.hasLogo = passImg(fb, images.logo, 241, 12, 109, 38)
        if (!card.hasLogo) {
            for (i in 0 until 5) {
                sticker(fb, 300 + 9 * i, 22, 5, 14, 5, if (i == 4) TAPE_VERMILION else TAPE_PAPER)
            }
        }

        sticker(fb, 10, 475, 169, 24, 8, TAPE_VINYL)
        themeBox(fb, 23, 483, 5, 7, TAPE_VERMILION)
        themeText(fb, 34, 480, 136, 13, profile.group.ifEmpty { "VIDEO ARCHIVE" }, TAPE_PAPER, TextAlign.LEFT, raster)
        sticker(fb, 200, 477, 138, 21, 7, TAPE_VERMILION)
        themeText(fb, 211, 482, 120, 12, profile.role.ifEmpty { "SIDE  A" }, TAPE_VINYL, TextAlign.CENTER, raster)

        themeBox(fb, 9, 496, 342, 125, TAPE_VINYL)
        themeBox(fb, 15, 501, 331, 58, TAPE_RUBBER)
        sticker(fb, 1, 499, 228, 57, 18, TAPE_VERMILION)
        sticker(fb, -2, 496, 226, 56, 18, tint)
        themeText(fb, 26, if (profile.alias.isNotEmpty()) 501 else 509, 187, 32, profile.name, ink, TextAlign.LEFT, raster)
        if (profile.alias.isNotEmpty()) {
            themeText(fb, 26, 535, 187, 13, profile.alias, ink, TextAlign.LEFT, raster)
        }
        sticker(fb, 218, 497, 4, 54, 18, TAPE_VINYL)
        sticker(fb, 225, 497, 3, 54, 18, TAPE_VINYL)

        tapeWindow(fb, 247, 505, 0, tint)
        for (i in 0 until 5) {
            sticker(fb, 258 + 14 * i, 548, 10, 5, 2, if (i < profile.rating) tint else TAPE_STEEL)
        }

        if (profile.tag.isNotEmpty()) {
            sticker(fb, 16, 565, 95, 16, 5, TAPE_PAPER)
            themeText(fb, 24, 568, 81, 12, profile.tag, TAPE_VINYL, TextAlign.CENTER, raster)
        }
        val start = if (profile.tag.isNotEmpty()) 122 else 19
        themeBox(fb, start, 571, 332 - start, 3, TAPE_STEEL)
        themeBox(fb, start, 571, 46, 3, TAPE_VERMILION)
        themeBox(fb, start + 46, 569, 4, 7, tint)
        val hasIcon = passImg(fb, images.icon, 304, 580, 35, 35)
        val w = if (hasIcon) 279 else 316
        themeText(fb, 19, 586, w, 14, profile.quote, TAPE_PAPER, TextAlign.LEFT, raster)
        themeText(fb, 19, 605, w, 11, profile.detail, TAPE_STEEL, TextAlign.LEFT, raster)
        themeBox(fb, 11, 621, 336, 4, TAPE_PAPER)
        themeBox(fb, 11, 621, 145, 4, tint)
        for (j in 0 until 8) {
            sticker(fb, 281 + j * 8, 621, 4, 4, 2, TAPE_VINYL)
        }
        sticker(fb, 346, 621, 8, 4, 2, TAPE_VERMILION)
    }

    override fun draw(f: ThemeFrame) {
        val t = f.ms
        val eject = themeEase(themePhase(f.exitMs, 0, 265))
        val tint = f.card.accent
        if (f.prevMs < 760 || f.exitMs >= 0) {
            val top = themeRegion(f, 0, 0, 360, 56)
            val a = themeEase(themePhase(t, 0, 410))
            val b = themeEase(themePhase(t, 270, 745))
            themeReveal(f, 0, 0, 192, 56, themeScale(192, a - eject - THEME_ONE), 0)
            themeReveal(f, 228, 0, 132, 56, themeScale(132, THEME_ONE - b + eject), 0)
            if (eject == 0 && t in 411 until 720 && (t / 80) % 2 != 0) {
                themeDisc(top, 166, 29, 4, TAPE_VINYL)
            }
            themePresent(f)
        }
        if (t < 260) return
        val fb = themeRegion(f, 0, 464, 360, 176)
        val tag = themeEase(themePhase(t, 260, 800))
        val role = themeEase(themePhase(t, 450, 930))
        themeReveal(f, 0, 0, 194, 32, themeScale(194, tag - THEME_ONE), 0)
        themeReveal(f, 194, 0, 166, 32, themeScale(166, THEME_ONE - role), 0)

        val body = themeEase(themePhase(t, 590, 1300))
        val shift = themeScale(360, body - THEME_ONE)
        for (i in 0 until 8) {
            var jitter = 0
            if (t in 821 until 1270 && (i + t / 43) % 4 == 1) {
                jitter = if ((i and 1) != 0) -13 else 9
            }
            themeReveal(f, 0, 32 + i * 8, 360, 8, shift + jitter, 0)
            if (jitter != 0) {
                themeBox(fb, 360 + shift - 17 * i, 33 + i * 8, 22, 2, if ((i and 1) != 0) tint else TAPE_VERMILION)
            }
        }
        if (t in 1300 until 2920) {
            val spin = themeEase(themePhase(t, 1300, 2920))
            spindle(fb, 266, 60, 30 + themeScale(720, spin), tint)
            spindle(fb, 321, 60, 90 + themeScale(1080, spin), tint)
        }
        val track = themeEase(themePhase(t, 1030, 1710))
        val edge = themeScale(360, track)
        themeReveal(f, 0, 96, edge, 21, 0, 0)
        if (track in 1 until THEME_ONE) {
            themeBox(fb, edge, 96, 4, 21, tint)
        }
        val words = themeEase(themePhase(t, 1380, 2180))
        val detail = themeEase(themePhase(t, 1600, 2490))
        val tail = themeEase(themePhase(t, 1880, 2660))
        themeReveal(f, 0, 117, themeScale(360, words), 20, 0, 0)
        themeReveal(f, 0, 137, themeScale(360, detail), 20, 0, 0)
        themeReveal(f, 0, 157, 360, 19, themeScale(360, THEME_ONE - tail), 0)
        if (t in 2080 until 3000) {
            val x = themeScale(388, themePhase(t, 2080, 3000)) - 28
            sticker(fb, x, 157, 18, 4, 2, WHITE)
        }
        tapeOff(f, fb)
        themePresent(f)
    }

    override fun idle(f: ThemeFrame) {
        val t = f.idleMs
        val lamp = themeRegion(f, 161, 24, 11, 11)
        themeReveal(f, 0, 0, 11, 11, 0, 0)
        val level = sine(90 + ((t % 2400) * 360) / 2400, 100)
        if (level < 45) {
            themeDisc(lamp, 5, 5, 4, if (level < -65) TAPE_OXIDE else TAPE_EMBER)
        }
        themePresent(f)

        val deck = themeRegion(f, 247, 505, 93, 38)
        tapeWindow(deck, 0, 0, t, f.card.accent)
        themePresent(f)
    }
}

private const val TIDE_AQUA = 0xFF7BF4F1.toInt()
private const val TIDE_MIST = 0xFFC1E3EB.toInt()
private const val TIDE_PEARL = 0xFFEFFCFE.toInt()
private const val TIDE_ABYSS = 0xFF0A1F32.toInt()
private const val TIDE_WAKE = 0xA84AD5E9.toInt()
private const val TIDE_RIPPLE = 0x605CD5F0
private const val TIDE_DEPTH = 0x8C0A1F32.toInt()
private const val TIDE_SILVER = 0xAAC5E4EF.toInt()

private const val TIDE_TOP = 148
private const val TIDE_BOTTOM = 472
private const val TIDE_AXIS = 512
private const val TIDE_TEXT = 548

private val TIDE_PALETTE = intArrayOf(
    0x00000000, 0x200A1F32, 0x400A1F32, 0x600A1F32,
    0x800A1F32.toInt(), 0xA00A1F32.toInt(), 0xC00A1F32.toInt(), 0xE00A1F32.toInt(),
    TIDE_AQUA, TIDE_MIST, TIDE_PEARL, TIDE_ABYSS, TIDE_WAKE, TIDE_RIPPLE, TIDE_DEPTH, TIDE_SILVER,
)

private fun tideShade(fb: C8Surface, start: Int, height: Int, rising: Boolean) {
    for (y in 0 until S(height)) {
        val row = S(start) + y
        val dist = if (rising) y else S(height) - y
        val shade = themeScale(7 * 64, themeEase(themePhase(dist, 0, S(height))))
        val bayerRow = FBDRAW_BAYER8[row and 7]
        for (x in 0 until S(360)) {
            val slot = shade / 64 + if (bayerRow[x and 7] < shade % 64) 1 else 0
            fbWritePx(fb, x, row, TIDE_PALETTE[slot])
        }
    }
}

private fun tideWave(fb: C8Surface, axis: Int, accent: Int, spin: Int, spread: Int) {
    if (spread == 0) return
    val radius = themeScale(S(158), spread)
    var last = 0
    var echo = 0
    for (dx in -radius..radius) {
        val u = abs(dx)
        val center = maxOf(0, S(56) - u)
        val side = maxOf(0, S(32) - abs(u - S(81)))
        val envelope = S(2) + center / 2 + side / 3
        val angle = (dx * 7) / UI_SCALE + spin
        val y = sine(angle, envelope) + sine(angle * 2 + 60, envelope / 5)
        val e = sine((dx * 5) / UI_SCALE - spin + 165, (envelope * 2) / 3)
        val x = S(180) + dx
        if (dx == -radius) {
            last = y
            echo = e
        }
        if (dx % S(4) == 0) {
            val h = envelope / 2 + abs(y) / 3
            fbFillRect(fb, x, S(axis) - h, 1, h * 2 + 1, TIDE_RIPPLE)
        }
        fbFillRect(fb, x, S(axis) + minOf(e, echo), 1, abs(e - echo) + 1, TIDE_WAKE)
        fbFillRect(fb, x, S(axis) + minOf(y, last), 1, abs(y - last) + S(1), if (abs(y) > S(12)) TIDE_PEARL else accent)
        last = y
        echo = e
    }
    val r = radius / UI_SCALE
    val size = if (spread == THEME_ONE) 2 else 5
    themeStar(fb, 180 - r, axis, size, TIDE_PEARL)
    themeStar(fb, 180 + r, axis, size, TIDE_PEARL)
}

internal val themeWuwa = object : PassDesign {
    override val accent = TIDE_AQUA
    override val colors = TIDE_PALETTE

    override fun prepare(card: PassCardState, profile: PassProfile, images: PassImages, raster: GlyphRasterizer) {
        val fb = card.art
        val accent = card.accent
        tideShade(fb, 0, TIDE_TOP, false)
        tideShade(fb, TIDE_TEXT, 640 - TIDE_TEXT, true)
        themeStar(fb, 23, 23, 5, accent)
        themeBox(fb, 34, 23, 21, 1, accent)
        themeText(fb, 62, 16, 179, 12, profile.code.ifEmpty { "RESONANCE" }, TIDE_MIST, TextAlign.LEFT, raster)
        themeText(fb, 19, 36, 222, 32, profile.name, TIDE_PEARL, TextAlign.LEFT, raster)
        themeText(fb, 21, 76, 219, 14, profile.alias, accent, TextAlign.LEFT, raster)
        themeText(fb, 21, 99, 217, 12, profile.group, TIDE_MIST, TextAlign.LEFT, raster)

        val cx = 301
        val cy = 57
        themeDisc(fb, cx, cy, 32, TIDE_DEPTH)
        themeRing(fb, cx, cy, 33, 1, TIDE_SILVER)
        themeRing(fb, cx, cy, 24, 1, TIDE_RIPPLE)
        for (i in 0 until 36) {
            val a = i * 10 + 5
            val x = cx + sine(a + 90, 37)
            val y = cy + sine(a, 37)
            if (i % 6 == 0) themeLine(fb, x, y, cx + sine(a + 90, 41), cy + sine(a, 41), 1, accent)
            else themeBox(fb, x, y, 1, 1, TIDE_MIST)
        }
        if (!passImg(fb, images.icon, cx - 16, cy - 16, 32, 32)) {
            for (i in -6..6) {
                val height = 3 + abs(sine(90 + 32 * i, 14 - abs(i)))
                themeBox(fb, cx + i * 3, cy - height, 1, height * 2 + 1, if (i % 3 != 0) accent else WHITE)
            }
        }

        themeText(fb, 255, 103, 92, 12, profile.tag, TIDE_PEARL, TextAlign.CENTER, raster)
        themeBox(fb, 22, 124, 315, 1, TIDE_SILVER)
        themeBox(fb, 22, 124, 36, 1, accent)
        themeStar(fb, 260, 124, 4, TIDE_PEARL)

        tideWave(fb, TIDE_AXIS, accent, 0, THEME_ONE)
        themeText(fb, 18, 553, 324, 16, profile.quote, TIDE_PEARL, TextAlign.CENTER, raster)
        themeBox(fb, 21, 587, 2, 37, accent)
        card.hasLogo = passImg(fb, images.logo, 254, 584, 84, 43)
        val width = if (card.hasLogo) 206 else 302
        val marks = 12 * profile.rating
        for (i in 0 until profile.rating) {
            themeStar(fb, 36 + i * 12, 595, 4, accent)
        }
        themeText(fb, 32 + marks, 588, width - marks, 13, profile.role, TIDE_PEARL, TextAlign.LEFT, raster)
        themeText(fb, 32, 609, width, 11, profile.detail, TIDE_MIST, TextAlign.LEFT, raster)
    }

    override fun draw(f: ThemeFrame) {
        val t = f.ms
        val close = themeEase(themePhase(f.exitMs, 0, 465))
        val accent = f.card.accent
        if (f.prevMs < 1760 || f.exitMs >= 0) {
            val top = themeRegion(f, 0, 0, 360, TIDE_TOP)
            val sweep = themeEase(themePhase(t, 200, 1720))
            val edge = themeScale(250, sweep)
            val iris = themeEase(themePhase(t, 0, 910))
            val open = themeScale(110, iris)
            val swell = themeScale(15, THEME_ONE - abs(2 * sweep - THEME_ONE))
            val crest = themeScale(11, THEME_ONE - abs(2 * iris - THEME_ONE))
            for (y in 0 until TIDE_TOP) {
                val left = edge + sine((y - 124) * 3, swell)
                val right = open - sine((y - 124) * 3, crest)
                themeReveal(f, 0, y, left, 1, 0, 0)
                themeReveal(f, 360 - right, y, right, 1, 0, 0)
            }
            if (edge > 0 && sweep < THEME_ONE) themeStar(top, edge, 124, 5, TIDE_PEARL)
            val pulse = themePhase(t, 180, 1620)
            if (pulse in 1 until THEME_ONE) {
                val angle = themeScale(540, pulse)
                val r = themeScale(7, THEME_ONE - pulse)
                themeStar(top, 301 + sine(angle + 90, 33), 57 + sine(angle, 33), r, TIDE_PEARL)
            }
            val cut = themeScale(360, close)
            themeBox(top, 0, 0, cut, TIDE_TOP, 0)
            if (cut in 1 until 354) themeStar(top, cut, 124, 5, accent)
            themePresent(f)
        }
        if (t < 630) return
        val bottom = themeRegion(f, 0, TIDE_BOTTOM, 360, 640 - TIDE_BOTTOM)
        val spread = themeEase(themePhase(t, 630, 2150))
        val recede = themePhase(f.exitMs, 70, 495)
        val spin = themeScale(675, THEME_ONE - themeEase(themePhase(t, 630, 3000)))
        tideWave(bottom, TIDE_AXIS - TIDE_BOTTOM, accent, spin, themeScale(spread, THEME_ONE - recede))

        val reveal = themeEase(themePhase(t, 1210, 2280))
        val half = themeScale(180, themeScale(reveal, THEME_ONE - close))
        val y = TIDE_TEXT - TIDE_BOTTOM
        themeReveal(f, 180 - half, y, 2 * half, 580 - TIDE_TEXT, 0, 0)
        val depth = themeEase(themePhase(t, 1600, 2790))
        val slide = themeScale(60, THEME_ONE - depth + close)
        themeReveal(f, 0, 580 - TIDE_BOTTOM, 360, 60, 0, slide)
        themePresent(f)
    }

    override fun idle(f: ThemeFrame) {
        val t = f.idleMs
        val phase = ((t % 8000) * 360) / 8000
        val wave = themeRegion(f, 0, TIDE_BOTTOM, 360, TIDE_TEXT - TIDE_BOTTOM)
        tideWave(wave, TIDE_AXIS - TIDE_BOTTOM, f.card.accent, -phase, THEME_ONE)
        themePresent(f)

        val dial = themeRegion(f, 263, 19, 77, 77)
        themeReveal(f, 0, 0, 77, 77, 0, 0)
        val turn = ((t % 10_000) * 360) / 10_000
        val size = sine(turn / 2, 4)
        if (size != 0) {
            for (i in 1..size * 4) {
                themeBox(dial, 38 + sine(turn + 90 - i, 33), 38 + sine(turn - i, 33), 1, 1, f.card.accent)
            }
            themeStar(dial, 38 + sine(turn + 90, 33), 38 + sine(turn, 33), size, TIDE_PEARL)
        }
        themePresent(f)
    }
}

// ============================================================================
// 7. 弹丸论破 V3 (pass_verdict.c)
// ============================================================================

private const val V_INK = 0xFF13101C.toInt()
private const val V_DARK = 0xFF272039.toInt()
private const val V_PAPER = 0xFFFFF9ED.toInt()
private const val V_PINK = 0xFFFF2084.toInt()
private const val V_AQUA = 0xFF43F4E3.toInt()
private const val V_LEMON = 0xFFFFE477.toInt()
private const val V_SMOKE = 0xC012101C.toInt()

private val VERDICT_COLORS = intArrayOf(V_INK, V_DARK, V_PAPER, V_PINK, V_AQUA, V_LEMON, V_SMOKE)

private const val V_HEAD_H = 88
private const val V_FOOT_Y = 460
private const val V_FOOT_H = 640 - V_FOOT_Y
private const val V_NAME_W = 236
private const val V_MAX_LETTERS = 24

internal class VerdictLetter(val x: Int, val w: Int)

internal class VerdictLayers(
    val group: C8Surface,
    val number: C8Surface,
    val status: C8Surface,
    val logo: C8Surface,
    val name: C8Surface,
    val alias: C8Surface,
    val role: C8Surface,
    val badge: C8Surface,
    val quote: C8Surface,
    val detail: C8Surface,
    val letters: MutableList<VerdictLetter> = ArrayList(),
    val rating: Int,
    val hasStatus: Boolean,
    val hasAlias: Boolean,
    val hasDetail: Boolean,
    val hasQuote: Boolean,
)

private fun vContrast(c: Int): Boolean =
    3 * ((c ushr 16) and 255) + 6 * ((c ushr 8) and 255) + (c and 255) > 1350

private fun vEnter(ms: Int, at: Int, duration: Int): Int =
    themeEase(themePhase(ms, at, at + duration))

private fun vLeave(ms: Int, at: Int, end: Int): Int {
    val p = themePhase(ms, at, end)
    return themeScale(p, p)
}

private fun place(
    dst: C8Surface,
    src: C8Surface,
    sx: Int,
    width: Int,
    cx: Int,
    cy: Int,
    angle: Int,
    zoom: Int,
) {
    if (zoom <= 0 || width <= 0 || src.height <= 0) return
    val co = lvTrigoSin(angle + 90)
    val si = lvTrigoSin(angle)
    val rx = (((width * abs(co) + src.height * abs(si)) / 32_768 + 2) * zoom) / (2 * THEME_ONE) + 2
    val ry = (((width * abs(si) + src.height * abs(co)) / 32_768 + 2) * zoom) / (2 * THEME_ONE) + 2
    val left = maxOf(0, cx - rx)
    val right = minOf(dst.width, cx + rx)
    val top = maxOf(0, cy - ry)
    val bottom = minOf(dst.height, cy + ry)
    if (left >= right || top >= bottom) return

    val du = (co * 128) / zoom
    val dv = (si * 128) / zoom
    val blended = IntArray(256)
    val dp = dst.pixels
    val sp = src.pixels
    val dstBase = dst.offset
    val srcBase = src.offset

    for (y in top until bottom) {
        var u = width * 2048 + (left - cx) * du + (y - cy) * dv
        var v = src.height * 2048 + (y - cy) * du - (left - cx) * dv
        val rowOff = dstBase + y * dst.width
        for (x in left until right) {
            val ix = u shr 12
            val iy = v shr 12
            u += du
            v -= dv
            if (ix !in 0 until width || iy !in 0 until src.height) continue
            val px = sp[srcBase + iy * src.width + sx + ix].toInt() and 0xFF
            if (px == 0) continue
            val bg = dp[rowOff + x].toInt() and 0xFF
            if (bg == 0) {
                dp[rowOff + x] = px.toByte()
                continue
            }
            val hit = blended[px]
            if (hit != 0 && (hit ushr 8) == bg) {
                dp[rowOff + x] = (hit and 0xFF).toByte()
                continue
            }
            val color = dst.pal.color(px)
            if (((color ushr 24) and 0xFF) == 255) {
                dp[rowOff + x] = px.toByte()
            } else {
                fbBlendPx(dst, x, y, (color ushr 16) and 0xFF, (color ushr 8) and 0xFF, color and 0xFF, (color ushr 24) and 0xFF)
            }
            blended[px] = (bg shl 8) or (dp[rowOff + x].toInt() and 0xFF)
        }
    }
}

private fun stamp(dst: C8Surface, src: C8Surface, x: Int, y: Int, angle: Int, zoom: Int) {
    place(dst, src, 0, src.width, S(x), S(y), angle, zoom)
}

private fun vDial(fb: C8Surface, cx: Int, cy: Int, radius: Int, turn: Int, tint: Int) {
    if (radius < 4) return
    themeDisc(fb, cx, cy, radius, V_INK)
    themeRing(fb, cx, cy, radius, 2, V_PAPER)
    themeRing(fb, cx, cy, radius - 4, 3, tint)
    themeRing(fb, cx, cy, radius - 9, 1, V_PAPER)
    for (i in 0 until 36) {
        val angle = turn + 10 * i
        val co = lvTrigoSin(angle + 90)
        val si = lvTrigoSin(angle)
        val start = radius - if (i % 3 != 0) 6 else 9
        themeLine(
            fb,
            cx + (start * co) / 32_768,
            cy + (start * si) / 32_768,
            cx + (radius * co) / 32_768,
            cy + (radius * si) / 32_768,
            1,
            if (i % 3 != 0) V_INK else V_PAPER,
        )
        if (i % 6 == 0) {
            val r = (radius * 66) / 100
            val dot = (radius * 19) / 100
            val x = cx + (r * co) / 32_768
            val y = cy + (r * si) / 32_768
            themeDisc(fb, x, y, dot, tint)
            themeRing(fb, x, y, dot, 1, V_PAPER)
            themeDisc(fb, x, y, dot / 2, V_DARK)
        }
    }
}

private fun ribbonY(x: Int): Int = 38 + (x * 123) / 1000

private fun ribbonX(rise: Int): Int = if (rise <= 0) 0 else (rise * 1000 + 122) / 123

private fun ribbon(fb: C8Surface, offset: Int, h: Int, from: Int, to: Int, color: Int) {
    val left = S(maxOf(0, from))
    val right = S(minOf(360, to))
    if (left >= right) return
    val base = S(38 + offset)
    val end = base + ((right - 1) * 123) / 1000 + S(h)
    for (y in (base + (left * 123) / 1000) until end) {
        val x = maxOf(left, ribbonX(y - base - S(h) + 1))
        val limit = minOf(right, ribbonX(y - base + 1))
        fbFillRect(fb, x, y, limit - x, 1, color)
    }
}

private fun reelAngle(idleMs: Int): Int = 420 + ((idleMs % 12_000) * 360) / 12_000

private fun vHeader(fb: C8Surface, c: PassCardState, t: Int, out: Int) {
    val l = c.verdict ?: return
    val base = vEnter(t, 0, 370)
    val strip = vEnter(t, 130, 430)
    val id = vEnter(t, 350, 380)
    val lift = vLeave(out, 80, 430)
    val depart = vLeave(out, 0, 350)
    if (base != 0) {
        val start = themeScale(240, THEME_ONE - base + lift)
        for (i in 0 until 14) {
            val x = 7 + i * 9 - start
            themeBox(fb, x, 3, 9, 8, if (i % 2 != 0) V_INK else V_PAPER)
        }
        themeLine(fb, -start, 12, 221 - start, 12, 3, c.accent)
    }
    val x = 105 - themeScale(217, THEME_ONE - strip + lift)
    stamp(fb, l.group, x, 29, -themeScale(10, THEME_ONE - strip), THEME_ONE)
    if (strip != 0) {
        for (i in 0 until 3) {
            themeLine(fb, x + 100 + i * 8, 42, x + 114 + i * 8, 16, 3, if (i == 1) V_PAPER else c.accent)
        }
    }
    stamp(fb, l.number, 65, 57 - themeScale(80, depart), -themeScale(23, THEME_ONE - id), id)
    if (l.hasStatus) {
        stamp(fb, l.status, 164 + themeScale(220, depart), 57, 0, vEnter(t, 490, 360))
    }
    if (c.hasLogo) {
        stamp(fb, l.logo, 309, 34 - themeScale(70, THEME_ONE - vEnter(t, 240, 480) + lift), 0, THEME_ONE)
    }
}

private fun vLower(fb: C8Surface, c: PassCardState, t: Int, out: Int, idleMs: Int) {
    val l = c.verdict ?: return
    fb.pal.resetOpaqueCache()
    fb.pal.index(V_INK)
    fb.pal.index(V_PAPER)
    fb.pal.index(c.accent)
    fb.pal.index(V_AQUA)
    fb.pal.index(V_LEMON)

    val open = vEnter(t, 60, 790)
    val shrink = vLeave(out, 120, 490)
    val radius = themeScale(81, themeScale(open, THEME_ONE - shrink))
    val cx = 280
    val cy = 83
    if (radius != 0) {
        val turn = reelAngle(idleMs) - themeScale(240, THEME_ONE - open) + themeScale(140, shrink)
        vDial(fb, cx, cy, radius, turn, c.accent)
        if (open < THEME_ONE || shrink != 0) {
            val r = radius + 7
            themeRing(fb, cx, cy, r, 1, c.accent)
            for (i in 0 until 7) {
                val a = turn + i * 51
                val x = lvTrigoSin(a + 90)
                val y = lvTrigoSin(a)
                themeLine(
                    fb,
                    cx + (x * r) / 32_768,
                    cy + (y * r) / 32_768,
                    cx + (x * (r + 11)) / 32_768,
                    cy + (y * (r + 11)) / 32_768,
                    2,
                    V_PAPER,
                )
            }
        }
    }

    val start = themeScale(393, vLeave(out, 165, 465))
    val ends = themeScale(394, vEnter(t, 250, 550))
    ribbon(fb, -32, 3, start, ends, V_AQUA)
    ribbon(fb, -28, 6, start, ends - 20, c.accent)
    val black = vEnter(t, 420, 530)
    val limit = 360 - themeScale(380, vLeave(out, 140, 450))
    ribbon(fb, -20, 44, 360 - themeScale(365, black), limit, V_INK)
    val fontline = vEnter(t, 870, 490)
    val retreat = vLeave(out, 40, 370)
    val bar = themeScale(385, fontline) - themeScale(390, retreat)
    ribbon(fb, 24, 28, 0, bar, V_PAPER)
    ribbon(fb, 52, 2, 0, bar, c.accent)
    ribbon(fb, 56, 1, 0, bar - 24, V_INK)

    if (l.hasAlias) {
        val a = vEnter(t, 580, 490)
        val x = 129 - themeScale(256, THEME_ONE - a + vLeave(out, 40, 365))
        if (a != 0) {
            ribbon(fb, -38, 18, 0, x + 116, if (vContrast(c.accent)) c.accent else V_AQUA)
            stamp(fb, l.alias, x, ribbonY(x) - 29, 7, THEME_ONE)
        }
    }

    val count = l.letters.size
    for (i in 0 until count) {
        val delay = 670 + if (count > 1) (i * 615) / (count - 1) else 0
        val progress = themePhase(t, delay, delay + 390)
        val retreatAt = 50 + ((count - 1 - i) * 112) / count
        val release = vLeave(out, retreatAt, retreatAt + 228)
        if (progress == 0 || release == THEME_ONE) continue
        val incoming = THEME_ONE - themeEase(minOf(THEME_ONE, (progress * 4) / 3))
        val bounce = lvTrigoSin(themeScale(180, themePhase(progress, 768, THEME_ONE)))
        val lift = themeScale(40, incoming) + themeScale(108, release)
        val letter = l.letters[i]
        val x = S(19) + letter.x + letter.w / 2
        var y = S(39) + (x * 123) / 1000
        val sign = if ((i and 1) != 0) -1 else 1
        y += sign * S(lift) - (S(3) * bounce) / 32_768
        val angle = 7 + (i % 3 - 1) * 3 + sign * themeScale(36, incoming + release)
        val zoom = THEME_ONE - themeScale(675, incoming) - themeScale(775, release) + bounce / 350
        place(fb, l.name, letter.x, letter.w, x, y, angle, zoom)
    }

    val role = vEnter(t, 1190, 560)
    if (role != 0 && retreat < THEME_ONE) {
        val x = 136 + themeScale(245, THEME_ONE - role) - themeScale(275, retreat)
        stamp(fb, l.role, x, ribbonY(x) + 38, 7, THEME_ONE)
    }

    val lock = vEnter(t, 1490, 540)
    val dialZoom = themeScale(lock, THEME_ONE - vLeave(out, 80, 340))
    if (dialZoom != 0) {
        val r = themeScale(32, dialZoom)
        val y = ribbonY(294)
        themeDisc(fb, 294, y, r, c.accent)
        themeDisc(fb, 294, y, r - 2, V_INK)
        themeRing(fb, 294, y, r - 4, 1, V_PAPER)
        stamp(fb, l.badge, 294, y, themeScale(-130, THEME_ONE - dialZoom), dialZoom)
        val impact = themePhase(t, 1790, 2240)
        if (impact in 1 until THEME_ONE && out <= 0) {
            val ring = 33 + themeScale(24, impact)
            themeRing(fb, 294, y, ring, 1, V_LEMON)
            themeStar(fb, 294 + ring, y, themeScale(8, THEME_ONE - impact), V_PAPER)
        }
    }

    val base = vEnter(t, 1670, 480)
    val down = vLeave(out, 0, 295)
    val lineY = 134 + themeScale(52, THEME_ONE - base + down)
    themeBox(fb, 0, lineY, 360, 46, V_INK)
    themeBox(fb, 0, lineY, 360, 2, c.accent)
    for (i in 0 until 3) {
        themeLine(fb, 1, lineY + 13 + i * 8, 12, lineY + 2 + i * 8, 2, V_AQUA)
    }
    if (l.hasQuote) {
        val q = vEnter(t, 1900, 480)
        stamp(fb, l.quote, 179 - themeScale(355, THEME_ONE - q + down), lineY + if (l.hasDetail || l.rating > 0) 14 else 23, 0, THEME_ONE)
    }
    if (l.hasDetail || l.rating > 0) {
        val q = vEnter(t, 2130, 520)
        stamp(fb, l.detail, 179 + themeScale(345, THEME_ONE - q + down), lineY + if (l.hasQuote) 33 else 23, 0, THEME_ONE)
    }
    val shine = themePhase(t, 2240, 3000)
    if (shine in 1 until THEME_ONE && out <= 0) {
        val x = themeScale(404, shine) - 20
        themeStar(fb, x, ribbonY(x) + 54, themeScale(6, THEME_ONE - abs(2 * shine - THEME_ONE)), V_LEMON)
    }
}

private fun prepareVerdictName(l: VerdictLayers, rawName: String, accent: Int, raster: GlyphRasterizer) {
    val cps = ArrayList<Int>(V_MAX_LETTERS)
    for (c in rawName.codePointsList()) {
        if (c != 0 && c != 0xFE0F && c != 0x200D) {
            if (cps.size < V_MAX_LETTERS) {
                cps.add(c)
            } else {
                cps[V_MAX_LETTERS - 1] = 0x2026
                break
            }
        }
    }
    val sizes = intArrayOf(36, 28, 20, 14, 12)
    var size = 12
    for (candidate in sizes) {
        size = candidate
        var width = 0
        for (c in cps) {
            val w = raster.measureGlyphWidth(c, FontRole.TITLE, S(size))
            width += (if (w != 0) w else S(size)) + S(2)
        }
        if (width <= S(V_NAME_W)) break
    }

    var x = 0
    var count = cps.size
    var i = 0
    while (i < count) {
        var c = cps[i]
        var role = FontRole.TITLE
        if (!raster.hasGlyph(c, FontRole.TITLE, S(size))) {
            role = FontRole.BODY
            if (!raster.hasGlyph(c, FontRole.BODY, S(size))) {
                c = 0xB7
            }
        }
        var w = raster.measureGlyphWidth(c, role, S(size)) + S(2)
        if (x + w + (if (i + 1 < count) S(size) else 0) > l.name.width) {
            c = 0x2026
            w = raster.measureGlyphWidth(c, role, S(size)) + S(2)
            count = i + 1
        }
        if (x + w > l.name.width) break
        if (c != 32 && c != 0x3000) {
            val slot = l.letters.size
            l.letters.add(VerdictLetter(x, w))
            val word = glyphString(c)
            fbDrawText(
                l.name,
                x + S(1),
                S(46 - size) / 2,
                w - S(1),
                S(size + 5),
                word,
                role,
                size,
                if (slot == 0) accent else V_PAPER,
                0,
                0,
                raster,
            )
        }
        x += w
        i++
    }
}

private val TRAILING_DIGITS = Regex("(\\d+)$")

internal val themeDanganronpa = object : PassDesign {
    override val accent = V_PINK
    override val colors = VERDICT_COLORS

    override fun prepare(card: PassCardState, profile: PassProfile, images: PassImages, raster: GlyphRasterizer) {
        val pal = card.art.pal
        val hot = card.accent
        val l = VerdictLayers(
            group = createC8Surface(S(196), S(30), pal),
            number = createC8Surface(S(86), S(20), pal),
            status = createC8Surface(S(104), S(20), pal),
            logo = createC8Surface(S(82), S(48), pal),
            name = createC8Surface(S(V_NAME_W), S(46), pal),
            alias = createC8Surface(S(220), S(18), pal),
            role = createC8Surface(S(238), S(26), pal),
            badge = createC8Surface(S(52), S(52), pal),
            quote = createC8Surface(S(320), S(21), pal),
            detail = createC8Surface(S(320), S(16), pal),
            rating = profile.rating,
            hasStatus = profile.tag.isNotEmpty(),
            hasAlias = profile.alias.isNotEmpty(),
            hasDetail = profile.detail.isNotEmpty(),
            hasQuote = profile.quote.isNotEmpty(),
        )
        card.verdict = l

        themeBox(l.group, 0, 0, 196, 30, V_INK)
        themeBox(l.group, 3, 3, 45, 24, hot)
        themeText(l.group, 4, 7, 43, 14, "FILE", if (vContrast(hot)) V_INK else V_PAPER, TextAlign.CENTER, raster)
        themeText(l.group, 55, 7, 134, 14, profile.group.ifEmpty { "CLASS RECORD" }, V_PAPER, TextAlign.LEFT, raster)

        themeBox(l.number, 0, 0, 86, 20, V_LEMON)
        themeText(l.number, 3, 3, 80, 13, profile.code.ifEmpty { "NO. 03" }, V_INK, TextAlign.CENTER, raster)

        if (l.hasStatus) {
            themeBox(l.status, 0, 0, 104, 20, V_SMOKE)
            themeText(l.status, 4, 3, 96, 12, profile.tag, V_PAPER, TextAlign.CENTER, raster)
        }

        card.hasLogo = passImg(l.logo, images.logo, 0, 0, 82, 48)
        prepareVerdictName(l, profile.name, if (vContrast(hot)) hot else V_AQUA, raster)
        themeText(l.alias, 3, 3, 212, 13, profile.alias, V_INK, TextAlign.LEFT, raster)
        themeText(l.role, 3, 4, 230, 18, profile.role.ifEmpty { "TALENT  /  UNKNOWN" }, V_INK, TextAlign.LEFT, raster)

        if (!passImg(l.badge, images.icon, 7, 7, 38, 38)) {
            val match = TRAILING_DIGITS.find(profile.code)?.groupValues?.getOrNull(1)
            val digits = if (match != null && match.length <= 3) match else "03"
            themeText(l.badge, 2, 10, 48, 26, digits, V_PAPER, TextAlign.CENTER, raster)
            themeBox(l.badge, 16, 41, 20, 2, hot)
        }

        themeText(l.quote, 1, 2, 318, 15, profile.quote, V_PAPER, TextAlign.LEFT, raster)
        themeText(l.detail, 1, 1, 318 - l.rating * 11, 12, profile.detail, V_LEMON, TextAlign.LEFT, raster)
        for (i in 0 until l.rating) {
            themeStar(l.detail, 314 - 11 * i, 8, 4, V_LEMON)
        }

        val headView = createC8Surface(OVERLAY_WIDTH, S(V_HEAD_H), pal, card.art.pixels, 0)
        vHeader(headView, card, 3000, -1)

        val footView = createC8Surface(OVERLAY_WIDTH, S(V_FOOT_H), pal, card.art.pixels, S(V_FOOT_Y) * OVERLAY_WIDTH)
        vLower(footView, card, 3000, -1, 0)
    }

    override fun draw(f: ThemeFrame) {
        if (f.prevMs < 900 || f.exitMs >= 0) {
            val fb = themeRegion(f, 0, 0, 360, V_HEAD_H)
            vHeader(fb, f.card, f.ms, f.exitMs)
            themePresent(f)
        }
        val fb = themeRegion(f, 0, V_FOOT_Y, 360, V_FOOT_H)
        vLower(fb, f.card, f.ms, f.exitMs, f.idleMs)
        themePresent(f)
    }

    override fun idle(f: ThemeFrame) {
        val l = f.card.verdict ?: return
        val leftX = 194
        val width = 360 - leftX
        val height = 134
        var fb = themeRegion(f, leftX, V_FOOT_Y, width, height)
        vDial(fb, 280 - leftX, 83, 81, reelAngle(f.idleMs), f.card.accent)
        for (y in 0 until S(height)) {
            val dstOff = fb.offset + y * S(width)
            val artOff = (S(V_FOOT_Y) + y) * OVERLAY_WIDTH + S(leftX)
            val left = maxOf(S(leftX), ribbonX(y - S(95) + 1))
            var right = ribbonX(y - S(6) + 1)
            if (l.hasAlias) {
                right = maxOf(right, minOf(S(245), ribbonX(y + 1)))
            }
            right = minOf(S(360), right)
            if (left < right) {
                val dStart = dstOff + (left - S(leftX))
                val aStart = artOff + (left - S(leftX))
                f.card.art.pixels.copyInto(fb.pixels, dStart, aStart, aStart + right - left)
            }
        }
        themePresent(f)

        fb = themeRegion(f, 0, 594, 360, 2)
        themeReveal(f, 0, 0, 360, 2, 0, 0)
        val x = ((f.idleMs % 4000) * 410) / 4000 - 30
        themeBox(fb, x, 0, 22, 2, V_AQUA)
        themeBox(fb, x + 24, 0, 5, 2, V_PAPER)
        themePresent(f)
    }
}

internal fun passDesignFor(type: OverlayType): PassDesign? = when (type) {
    OverlayType.BangDream -> themeBangdream
    OverlayType.Manosaba -> themeManosaba
    OverlayType.StarRail -> themeStarrail
    OverlayType.Genshin -> themeGenshin
    OverlayType.Zzz -> themeZzz
    OverlayType.Wuwa -> themeWuwa
    OverlayType.Danganronpa -> themeDanganronpa
    else -> null
}
