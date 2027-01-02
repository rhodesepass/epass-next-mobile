package cc.iccmc.epassnext.manager.material.pass

import kotlin.math.abs

// 对齐 drm_app_neo/src/render/fbdraw.c、pass_theme.c 与 pass_cards.c 的 720x1280 C8 绘图原语。

internal const val UI_SCALE = 2
const val OVERLAY_WIDTH = 720
const val OVERLAY_HEIGHT = 1280
internal const val OVERLAY_BUF_PIXELS = OVERLAY_WIDTH * OVERLAY_HEIGHT
internal const val THEME_ONE = 1024

enum class FontRole { BODY, TITLE, DISPLAY }
internal enum class TextAlign { LEFT, CENTER, RIGHT }

internal fun S(v: Int): Int = v * UI_SCALE

internal val FBDRAW_BAYER8 = arrayOf(
    intArrayOf(0, 32, 8, 40, 2, 34, 10, 42),
    intArrayOf(48, 16, 56, 24, 50, 18, 58, 26),
    intArrayOf(12, 44, 4, 36, 14, 46, 6, 38),
    intArrayOf(60, 28, 52, 20, 62, 30, 54, 22),
    intArrayOf(3, 35, 11, 43, 1, 33, 9, 41),
    intArrayOf(51, 19, 59, 27, 49, 17, 57, 25),
    intArrayOf(15, 47, 7, 39, 13, 45, 5, 37),
    intArrayOf(63, 31, 55, 23, 61, 29, 53, 21),
)

private val SIN0_90 = intArrayOf(
    0, 572, 1144, 1715, 2286, 2856, 3425, 3993, 4560, 5126, 5690, 6252, 6813, 7371, 7927, 8481,
    9032, 9580, 10126, 10668, 11207, 11743, 12275, 12803, 13328, 13848, 14365, 14876, 15384, 15886, 16384, 16877,
    17364, 17847, 18324, 18795, 19261, 19720, 20174, 20622, 21063, 21498, 21926, 22348, 22763, 23170, 23571, 23965,
    24351, 24730, 25102, 25466, 25822, 26170, 26510, 26842, 27166, 27482, 27789, 28088, 28378, 28660, 28932, 29197,
    29452, 29698, 29935, 30163, 30382, 30592, 30792, 30983, 31164, 31336, 31499, 31651, 31795, 31928, 32052, 32166,
    32270, 32365, 32449, 32524, 32588, 32643, 32688, 32723, 32748, 32763, 32768,
)

internal const val LV_TRIGO_SIN_MAX = 32_767

internal fun lvTrigoSin(angle: Int): Int {
    var a = angle % 360
    if (a < 0) a += 360
    val ret = when {
        a < 90 -> SIN0_90[a]
        a < 180 -> SIN0_90[180 - a]
        a < 270 -> -SIN0_90[a - 180]
        else -> -SIN0_90[360 - a]
    }
    return when (ret) {
        32_767 -> 32_768
        -32_767 -> -32_768
        else -> ret
    }
}

private const val CUBIC_BITS = 10
internal const val LV_BEZIER_VAL_MAX = 1 shl CUBIC_BITS

private fun doCubicBezier(t: Int, a: Int, b: Int, c: Int): Int {
    var ret = a
    ret = (ret * t) shr CUBIC_BITS
    ret += b
    ret = (ret * t) shr CUBIC_BITS
    ret += c
    ret = (ret * t) shr CUBIC_BITS
    return ret
}

internal fun lvCubicBezier(t: Int, x1: Int, y1: Int, x2: Int, y2: Int): Int {
    if (t <= 0) return 0
    if (t >= LV_BEZIER_VAL_MAX) return LV_BEZIER_VAL_MAX
    val cx = 3 * x1
    val bx = 3 * (x2 - x1) - cx
    val ax = LV_BEZIER_VAL_MAX - cx - bx
    val cy = 3 * y1
    val by = 3 * (y2 - y1) - cy
    val ay = LV_BEZIER_VAL_MAX - cy - by

    var guess = t
    for (i in 0 until 8) {
        val x = doCubicBezier(guess, ax, bx, cx) - t
        if (abs(x) <= 1) break
        var dx = 3 * ax
        dx = (dx * guess) shr CUBIC_BITS
        dx += 2 * bx
        dx = (dx * guess) shr CUBIC_BITS
        dx += cx
        if (dx == 0) break
        guess -= (x shl CUBIC_BITS) / dx
        if (guess < 0) guess = 0
        if (guess > LV_BEZIER_VAL_MAX) guess = LV_BEZIER_VAL_MAX
    }
    return doCubicBezier(guess, ay, by, cy)
}

internal fun easeInOutOffsetY(elapsedUs: Long, durationUs: Long, height: Int): Int {
    val dur = if (durationUs > 0L) durationUs else 1_000_000L
    val stepCount = (dur / 20_000L).toInt()
    if (stepCount <= 0 || elapsedUs >= dur) return 0
    val stepIdx = (elapsedUs / 20_000L).toInt().coerceIn(0, stepCount - 1)
    if (stepIdx == stepCount - 1) return 0
    val t = (stepIdx * LV_BEZIER_VAL_MAX) / stepCount
    val bez = lvCubicBezier(
        t,
        (0.42f * LV_BEZIER_VAL_MAX).toInt(),
        0,
        (0.58f * LV_BEZIER_VAL_MAX).toInt(),
        LV_BEZIER_VAL_MAX,
    )
    return height + ((bez * -height) shr CUBIC_BITS)
}

class RasterizedLine(
    val width: Int,
    val height: Int,
    val baselineOffset: Int,
    val alpha: ByteArray,
)

interface GlyphRasterizer {
    fun measureWidth(text: String, role: FontRole, px: Int, letterSpace: Int): Int
    fun measureGlyphWidth(cp: Int, role: FontRole, px: Int): Int
    fun hasGlyph(cp: Int, role: FontRole, px: Int): Boolean
    fun rasterizeLine(text: String, role: FontRole, px: Int, letterSpace: Int): RasterizedLine
}

internal data class FontMetricsInfo(val px: Int, val lineHeight: Int, val baseLine: Int)

internal fun fontMetrics(role: FontRole, basePx: Int): FontMetricsInfo {
    val px = S(basePx)
    val lhPct = if (role == FontRole.BODY) 110 else 115
    val descPer1000 = when (role) {
        FontRole.BODY -> 288
        FontRole.TITLE -> 286
        FontRole.DISPLAY -> 300
    }
    val lineHeight = (px * lhPct) / 100
    val baseLine = (px * descPer1000 + 999) / 1000
    return FontMetricsInfo(px, lineHeight, baseLine)
}

internal fun blendOverAt(dst: Int, sr: Int, sg: Int, sb: Int, sa: Int): Int {
    if (sa == 0) return dst
    if (sa == 255) return (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
    val da = (dst ushr 24) and 0xFF
    val dr = (dst ushr 16) and 0xFF
    val dg = (dst ushr 8) and 0xFF
    val db = dst and 0xFF
    val invSa = 255 - sa
    val outA = sa + (da * invSa + 127) / 255
    if (outA == 0) return 0
    val halfA = outA ushr 1
    val outR = (sr * sa + (dr * da * invSa + 127) / 255 + halfA) / outA
    val outG = (sg * sa + (dg * da * invSa + 127) / 255 + halfA) / outA
    val outB = (sb * sa + (db * da * invSa + 127) / 255 + halfA) / outA
    return (outA shl 24) or (outR shl 16) or (outG shl 8) or outB
}

internal class C8Surface(
    val pixels: ByteArray,
    var width: Int,
    var height: Int,
    val pal: C8Palette,
    val offset: Int = 0,
)

class ArgbImage(
    val pixels: IntArray,
    val width: Int,
    val height: Int,
)

internal fun createC8Surface(
    width: Int,
    height: Int,
    pal: C8Palette,
    buf: ByteArray = ByteArray(width * height),
    offset: Int = 0,
): C8Surface = C8Surface(buf, width, height, pal, offset)

internal fun fbFillRect(fb: C8Surface, x: Int, y: Int, w: Int, h: Int, color: Int) {
    var rx = x
    var ry = y
    var rw = w
    var rh = h
    if (rx < 0) {
        rw += rx
        rx = 0
    }
    if (ry < 0) {
        rh += ry
        ry = 0
    }
    if (rx + rw > fb.width) rw = fb.width - rx
    if (ry + rh > fb.height) rh = fb.height - ry
    if (rw <= 0 || rh <= 0) return

    val idx = fb.pal.index(color).toByte()
    val dst = fb.pixels
    val base = fb.offset
    for (j in 0 until rh) {
        val start = base + (ry + j) * fb.width + rx
        dst.fill(idx, start, start + rw)
    }
}

internal fun fbWritePx(fb: C8Surface, x: Int, y: Int, argb: Int) {
    if (x < 0 || x >= fb.width || y < 0 || y >= fb.height) return
    fb.pixels[fb.offset + y * fb.width + x] = fb.pal.index(argb).toByte()
}

internal fun fbBlendPx(fb: C8Surface, x: Int, y: Int, r: Int, g: Int, b: Int, a: Int) {
    if (a == 0 || x < 0 || x >= fb.width || y < 0 || y >= fb.height) return
    val pos = fb.offset + y * fb.width + x
    if (a == 255) {
        fb.pixels[pos] = fb.pal.index((0xFF shl 24) or (r shl 16) or (g shl 8) or b).toByte()
        return
    }
    val bg = fb.pal.color(fb.pixels[pos].toInt() and 0xFF)
    fb.pixels[pos] = fb.pal.index(blendOverAt(bg, r, g, b, a)).toByte()
}

internal fun fbCopyRect(
    src: C8Surface,
    sxIn: Int,
    syIn: Int,
    swIn: Int,
    shIn: Int,
    dst: C8Surface,
    dxIn: Int,
    dyIn: Int,
    dwIn: Int = swIn,
    dhIn: Int = shIn,
) {
    var w = minOf(swIn, dwIn)
    var h = minOf(shIn, dhIn)
    var sx = sxIn
    var sy = syIn
    var dx = dxIn
    var dy = dyIn

    if (sx < 0) {
        val d = -sx
        sx += d
        dx += d
        w -= d
    }
    if (dx < 0) {
        val d = -dx
        sx += d
        dx += d
        w -= d
    }
    if (sy < 0) {
        val d = -sy
        sy += d
        dy += d
        h -= d
    }
    if (dy < 0) {
        val d = -dy
        sy += d
        dy += d
        h -= d
    }
    if (sx + w > src.width) w = src.width - sx
    if (dx + w > dst.width) w = dst.width - dx
    if (sy + h > src.height) h = src.height - sy
    if (dy + h > dst.height) h = dst.height - dy
    if (w <= 0 || h <= 0) return

    val sp = src.pixels
    val dp = dst.pixels
    for (j in 0 until h) {
        val sOff = src.offset + (sy + j) * src.width + sx
        val dOff = dst.offset + (dy + j) * dst.width + dx
        sp.copyInto(dp, dOff, sOff, sOff + w)
    }
}

internal fun fbCopyArgbRect(
    src: ArgbImage,
    sxIn: Int,
    syIn: Int,
    swIn: Int,
    shIn: Int,
    dst: C8Surface,
    dxIn: Int,
    dyIn: Int,
    dwIn: Int = swIn,
    dhIn: Int = shIn,
) {
    var w = minOf(swIn, dwIn)
    var h = minOf(shIn, dhIn)
    var sx = sxIn
    var sy = syIn
    var dx = dxIn
    var dy = dyIn

    if (sx < 0) {
        val d = -sx
        sx += d
        dx += d
        w -= d
    }
    if (dx < 0) {
        val d = -dx
        sx += d
        dx += d
        w -= d
    }
    if (sy < 0) {
        val d = -sy
        sy += d
        dy += d
        h -= d
    }
    if (dy < 0) {
        val d = -dy
        sy += d
        dy += d
        h -= d
    }
    if (sx + w > src.width) w = src.width - sx
    if (dx + w > dst.width) w = dst.width - dx
    if (sy + h > src.height) h = src.height - sy
    if (dy + h > dst.height) h = dst.height - dy
    if (w <= 0 || h <= 0) return

    val sp = src.pixels
    val dp = dst.pixels
    val pal = dst.pal
    for (j in 0 until h) {
        val sOff = (sy + j) * src.width + sx
        val dOff = dst.offset + (dy + j) * dst.width + dx
        for (i in 0 until w) {
            dp[dOff + i] = pal.index(sp[sOff + i]).toByte()
        }
    }
}

internal fun fitImage(
    fb: C8Surface,
    src: ArgbImage?,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
): Boolean {
    if (src == null || src.width <= 0 || src.height <= 0 || src.pixels.isEmpty()) return false
    val w = src.width
    val h = src.height
    var dw = S(width)
    var dh = S(height)
    if (dw * h > dh * w) {
        dw = (dh * w) / h
    } else {
        dh = (dw * h) / w
    }
    if (dw <= 0 || dh <= 0) return false
    val left = S(x) + (S(width) - dw) / 2
    val top = S(y) + (S(height) - dh) / 2
    for (j in 0 until dh) {
        val rowOff = ((j * h) / dh) * w
        for (i in 0 until dw) {
            val pixel = src.pixels[rowOff + (i * w) / dw]
            fbBlendPx(
                fb,
                left + i,
                top + j,
                (pixel ushr 16) and 0xFF,
                (pixel ushr 8) and 0xFF,
                pixel and 0xFF,
                (pixel ushr 24) and 0xFF,
            )
        }
    }
    return true
}

internal fun fbDrawText(
    fb: C8Surface,
    rx: Int,
    ry: Int,
    rw: Int,
    rh: Int,
    text: String,
    role: FontRole,
    basePx: Int,
    color: Int,
    lineH: Int,
    letterSpace: Int,
    raster: GlyphRasterizer,
) {
    val colorA = (color ushr 24) and 0xFF
    if (colorA == 0 || text.isEmpty()) return
    val srcR = (color ushr 16) and 0xFF
    val srcG = (color ushr 8) and 0xFF
    val srcB = color and 0xFF
    val (px, lineHeight, baseLine) = fontMetrics(role, basePx)
    val stepY = if (lineH > 0) lineH else lineHeight
    val left = maxOf(0, rx)
    val right = minOf(fb.width, rx + rw)
    val bottom = minOf(fb.height, ry + rh)
    if (left >= right) return

    val blended = IntArray(256)
    val lines = text.split('\n')
    var cursorY = ry
    for (rawLine in lines) {
        val line = rawLine.replace("\r", "")
        if (line.isNotEmpty()) {
            val glyph = raster.rasterizeLine(line, role, px, letterSpace)
            if (glyph.width > 0 && glyph.height > 0) {
                val dstX0 = rx
                val dstY0 = cursorY + lineHeight - baseLine - glyph.baselineOffset
                val colFirst = maxOf(0, left - dstX0)
                val colEnd = minOf(glyph.width, right - dstX0)
                val rowFirst = maxOf(0, -dstY0)
                val rowEnd = minOf(glyph.height, bottom - dstY0)
                for (row in rowFirst until rowEnd) {
                    val aOff = row * glyph.width
                    val fbOff = fb.offset + (dstY0 + row) * fb.width + dstX0
                    for (col in colFirst until colEnd) {
                        var pa = glyph.alpha[aOff + col].toInt() and 0xFF
                        if (colorA != 255) {
                            pa = (pa * colorA + 127) / 255
                        }
                        if (pa == 0) continue
                        val pos = fbOff + col
                        val bg = if (pa == 255) 0 else (fb.pixels[pos].toInt() and 0xFF)
                        val hit = blended[pa]
                        if (hit != 0 && (hit ushr 8) == bg) {
                            fb.pixels[pos] = (hit and 0xFF).toByte()
                        } else {
                            val argb = blendOverAt(fb.pal.color(bg), srcR, srcG, srcB, pa)
                            val idx = fb.pal.index(argb)
                            fb.pixels[pos] = idx.toByte()
                            blended[pa] = (bg shl 8) or idx
                        }
                    }
                }
            }
        }
        cursorY += stepY
    }
}

private fun drawTextToArgb(
    buf: IntArray,
    bufW: Int,
    bufH: Int,
    rx: Int,
    ry: Int,
    rw: Int,
    rh: Int,
    text: String,
    role: FontRole,
    basePx: Int,
    color: Int,
    letterSpace: Int,
    raster: GlyphRasterizer,
) {
    val colorA = (color ushr 24) and 0xFF
    if (colorA == 0 || text.isEmpty()) return
    val srcR = (color ushr 16) and 0xFF
    val srcG = (color ushr 8) and 0xFF
    val srcB = color and 0xFF
    val (px, lineHeight, baseLine) = fontMetrics(role, basePx)
    val left = maxOf(0, rx)
    val right = minOf(bufW, rx + rw)
    val bottom = minOf(bufH, ry + rh)
    if (left >= right) return

    val glyph = raster.rasterizeLine(text.replace("\r", ""), role, px, letterSpace)
    if (glyph.width <= 0 || glyph.height <= 0) return
    val dstX0 = rx
    val dstY0 = ry + lineHeight - baseLine - glyph.baselineOffset
    val colFirst = maxOf(0, left - dstX0)
    val colEnd = minOf(glyph.width, right - dstX0)
    val rowFirst = maxOf(0, -dstY0)
    val rowEnd = minOf(glyph.height, bottom - dstY0)
    for (row in rowFirst until rowEnd) {
        val aOff = row * glyph.width
        val bOff = (dstY0 + row) * bufW + dstX0
        for (col in colFirst until colEnd) {
            var pa = glyph.alpha[aOff + col].toInt() and 0xFF
            if (colorA != 255) {
                pa = (pa * colorA + 127) / 255
            }
            if (pa == 0) continue
            buf[bOff + col] = blendOverAt(buf[bOff + col], srcR, srcG, srcB, pa)
        }
    }
}

internal fun fbDrawTextRot90(
    fb: C8Surface,
    rx: Int,
    ry: Int,
    rw: Int,
    rh: Int,
    text: String,
    role: FontRole,
    basePx: Int,
    color: Int,
    letterSpace: Int,
    raster: GlyphRasterizer,
) {
    val bufW = rh
    val bufH = rw
    if (bufW <= 0 || bufH <= 0 || text.isEmpty()) return
    val buf = IntArray(bufW * bufH)
    drawTextToArgb(buf, bufW, bufH, 0, 0, bufW, bufH, text, role, basePx, color, letterSpace, raster)
    for (y in ry until ry + rh) {
        for (x in rx until rx + rw) {
            val localX = y - ry
            val localY = (rw - 1) - (x - rx)
            if (localX !in 0 until bufW || localY !in 0 until bufH) continue
            val pixel = buf[localY * bufW + localX]
            val pa = (pixel ushr 24) and 0xFF
            if (pa == 0) continue
            fbBlendPx(fb, x, y, (pixel ushr 16) and 0xFF, (pixel ushr 8) and 0xFF, pixel and 0xFF, pa)
        }
    }
}

internal fun fbDrawTextRot90Split(
    fb: C8Surface,
    rx: Int,
    ry: Int,
    wLogical: Int,
    rh: Int,
    text: String,
    role: FontRole,
    basePx: Int,
    color: Int,
    letterSpaceLogical: Int,
    raster: GlyphRasterizer,
) {
    val baseW = S(wLogical)
    val ls = S(letterSpaceLogical)
    val (px) = fontMetrics(role, basePx)
    val spaceIdx = text.indexOf(' ')
    if (spaceIdx >= 0) {
        val boldPart = text.substring(0, spaceIdx)
        val regPart = text.substring(spaceIdx + 1)
        val boldPx = minOf(raster.measureWidth(boldPart, role, px, ls), rh)
        val spaceGap = S(6)
        if (boldPx > 0 && boldPart.isNotEmpty()) {
            fbDrawTextRot90(fb, rx, ry, baseW, boldPx, boldPart, role, basePx, color, ls, raster)
            fbDrawTextRot90(fb, rx + S(1), ry, baseW, boldPx, boldPart, role, basePx, color, ls, raster)
        }
        val regY = ry + boldPx + spaceGap
        val regH = ry + rh - regY
        if (regH > 0 && regPart.isNotEmpty()) {
            fbDrawTextRot90(fb, rx, regY, baseW, regH, regPart, role, basePx, color, ls, raster)
        }
    } else {
        fbDrawTextRot90(fb, rx, ry, baseW, rh, text, role, basePx, color, ls, raster)
        fbDrawTextRot90(fb, rx + S(1), ry, baseW, rh, text, role, basePx, color, ls, raster)
    }
}

internal fun fbDrawBarcodeRot90(
    fb: C8Surface,
    rx: Int,
    ry: Int,
    rw: Int,
    rh: Int,
    str: String,
    role: FontRole,
    basePx: Int,
    raster: GlyphRasterizer,
) {
    val bufW = rh
    val bufH = rw
    if (bufW <= 0 || bufH <= 0) return

    val buf = IntArray(bufW * bufH) { 0xFFFFFFFF.toInt() }
    val (_, fontHeight) = fontMetrics(role, basePx)
    val barcodeHeight = bufH - fontHeight - S(3)
    if (barcodeHeight < 0) return

    val bars = code128EncodeGs1(str)
    var firstBarIndex = 0
    var firstBarOccurred = false
    for (i in bars.indices) {
        val barIndex = i - firstBarIndex
        if (barIndex < 0) continue
        if (barIndex > bufW / 2) break
        if (bars[i].toInt() != 0) {
            if (!firstBarOccurred) {
                firstBarIndex = i
                firstBarOccurred = true
            }
            val bx = (i - firstBarIndex) * 2
            if (bx + 1 < bufW) {
                for (y in 0 until barcodeHeight) {
                    val row = y * bufW + bx
                    buf[row] = 0xFF000000.toInt()
                    buf[row + 1] = 0xFF000000.toInt()
                }
            }
        }
    }

    drawTextToArgb(buf, bufW, bufH, 0, barcodeHeight + S(3), bufW, fontHeight, str, role, basePx, 0xFF000000.toInt(), 0, raster)

    for (y in ry until ry + rh) {
        for (x in rx until rx + rw) {
            val localX = (rh - 1) - (y - ry)
            val localY = x - rx
            if (localX in 0 until bufW && localY in 0 until bufH) {
                fbWritePx(fb, x, y, buf[localY * bufW + localX])
            }
        }
    }
}

private fun String.glyphAt(index: Int): Int {
    val first = this[index]
    val next = getOrNull(index + 1)
    return if (first.isHighSurrogate() && next != null && next.isLowSurrogate()) {
        0x10000 + ((first.code - 0xd800) shl 10) + next.code - 0xdc00
    } else first.code
}

internal fun glyphString(cp: Int): String {
    if (cp < 0x10000) return cp.toChar().toString()
    val scalar = cp - 0x10000
    return charArrayOf((0xd800 + (scalar shr 10)).toChar(), (0xdc00 + (scalar and 1023)).toChar()).concatToString()
}

fun String.codePointsList(): IntArray {
    val out = IntArray(length)
    var n = 0
    var i = 0
    while (i < length) {
        val cp = glyphAt(i)
        out[n++] = cp
        i += if (cp >= 0x10000) 2 else 1
    }
    return if (n == out.size) out else out.copyOf(n)
}

internal fun profileGlyphs(src: String, role: FontRole, basePx: Int, raster: GlyphRasterizer, maxBytes: Int = 220): String {
    val (px) = fontMetrics(role, basePx)
    val sb = StringBuilder(src.length)
    var usedBytes = 0
    var i = 0
    while (i < src.length) {
        val cp = src.glyphAt(i)
        i += if (cp >= 0x10000) 2 else 1
        if (cp == 0xFE0E || cp == 0xFE0F || cp == 0x200D) continue
        val next = when {
            cp < 32 || cp == 0x3000 -> " "
            !raster.hasGlyph(cp, role, px) -> "·"
            else -> glyphString(cp)
        }
        val len = next.encodeToByteArray().size
        if (usedBytes + len >= maxBytes) break
        sb.append(next)
        usedBytes += len
    }
    return sb.toString()
}

internal fun textLine(
    fb: C8Surface,
    x: Int,
    y: Int,
    w: Int,
    rawText: String,
    roleIn: FontRole,
    sizeIn: Int,
    minSize: Int,
    color: Int,
    raster: GlyphRasterizer,
) {
    val s = rawText.trimStart(' ', '\t', '\r', '\n')
    if (s.isEmpty()) return
    var role = roleIn
    if (role == FontRole.DISPLAY && s.any { it.code >= 128 }) {
        role = FontRole.BODY
    }
    var size = sizeIn
    while (size > minSize && raster.measureWidth(s, role, S(size), 0) > S(w)) {
        size--
    }
    fbDrawText(fb, S(x), S(y), S(w), S(size + 3), s, role, size, color, 0, 0, raster)
}

private val THEME_TEXT_STEPS = intArrayOf(24, 20, 16, 14, 12, 10)

internal fun themeText(
    fb: C8Surface,
    x: Int,
    y: Int,
    w: Int,
    size: Int,
    text: String,
    color: Int,
    align: TextAlign,
    raster: GlyphRasterizer,
) {
    if (text.isEmpty() || w <= 0) return
    var clean = profileGlyphs(text, FontRole.BODY, size, raster, 220)
    if (clean.isEmpty()) return

    var pxBase = size
    var width = raster.measureWidth(clean, FontRole.BODY, S(pxBase), 0)
    for (step in THEME_TEXT_STEPS) {
        if (width <= S(w)) break
        if (step >= pxBase) continue
        pxBase = step
        width = raster.measureWidth(clean, FontRole.BODY, S(pxBase), 0)
    }
    if (width > S(w)) {
        val room = S(w) - raster.measureWidth("…", FontRole.BODY, S(pxBase), 0)
        var used = 0
        val acc = StringBuilder()
        var idx = 0
        while (idx < clean.length) {
            val cp = clean.glyphAt(idx)
            idx += if (cp >= 0x10000) 2 else 1
            val gw = raster.measureGlyphWidth(cp, FontRole.BODY, S(pxBase))
            if (used + gw > room) {
                acc.append('…')
                break
            }
            used += gw
            acc.append(glyphString(cp))
        }
        clean = acc.toString()
        width = raster.measureWidth(clean, FontRole.BODY, S(pxBase), 0)
    }

    val gap = maxOf(S(w) - width, 0)
    val left = S(x) + when (align) {
        TextAlign.RIGHT -> gap
        TextAlign.CENTER -> gap / 2
        TextAlign.LEFT -> 0
    }
    val top = S(y) + (S(size) - S(pxBase)) / 2
    if (color == 0xFFFFFFFF.toInt()) {
        fbDrawText(fb, left + S(1), top + S(1), S(w), S(pxBase + 3), clean, FontRole.BODY, pxBase, 0x80000000.toInt(), 0, 0, raster)
    }
    fbDrawText(fb, left, top, S(w), S(pxBase + 3), clean, FontRole.BODY, pxBase, color, 0, 0, raster)
}

internal fun themePhase(ms: Int, begin: Int, end: Int): Int {
    if (ms <= begin) return 0
    if (ms >= end) return THEME_ONE
    return ((ms - begin) * THEME_ONE) / (end - begin)
}

internal fun themeScale(value: Int, p: Int): Int = (value * p) / THEME_ONE

internal fun themeEase(p: Int): Int {
    val left = THEME_ONE - p
    return THEME_ONE - themeScale(left, left)
}

internal fun themeBox(fb: C8Surface, x: Int, y: Int, w: Int, h: Int, color: Int) {
    if (w > 0 && h > 0) {
        fbFillRect(fb, S(x), S(y), S(w), S(h), color)
    }
}

internal fun themeLine(fb: C8Surface, x1: Int, y1: Int, x2: Int, y2: Int, width: Int, color: Int) {
    if (width < 1) return
    val pen = S(width)
    val half = pen / 2
    var x = S(x1)
    var y = S(y1)
    val tx = S(x2)
    val ty = S(y2)
    val dx = abs(tx - x)
    val dy = abs(ty - y)
    val sx = if (x < tx) 1 else -1
    val sy = if (y < ty) 1 else -1
    if (dx == 0 || dy == 0) {
        fbFillRect(fb, minOf(x, tx) - half, minOf(y, ty) - half, dx + pen, dy + pen, color)
        return
    }
    var error = dx - dy
    while (true) {
        fbFillRect(fb, x - half, y - half, pen, pen, color)
        if (x == tx && y == ty) break
        val step = error * 2
        if (step > -dy) {
            error -= dy
            x += sx
        }
        if (step < dx) {
            error += dx
            y += sy
        }
    }
}

internal fun themeRing(fb: C8Surface, cx: Int, cy: Int, radius: Int, width: Int, color: Int) {
    if (radius < 1 || width < 1) return
    val outer = S(radius)
    val inner = S(maxOf(0, radius - width))
    val pcx = S(cx)
    val pcy = S(cy)
    var right = outer
    var hole = inner
    for (dy in 0..outer) {
        while (right * right + dy * dy > outer * outer) right--
        while (hole > 0 && (hole - 1) * (hole - 1) + dy * dy >= inner * inner) hole--
        var sign = 1
        val minSign = if (dy != 0) -1 else 1
        while (sign >= minSign) {
            val y = pcy + dy * sign
            if (hole == 0) {
                fbFillRect(fb, pcx - right, y, 2 * right + 1, 1, color)
            } else {
                fbFillRect(fb, pcx - right, y, right - hole + 1, 1, color)
                fbFillRect(fb, pcx + hole, y, right - hole + 1, 1, color)
            }
            sign -= 2
        }
    }
}

internal fun themeDisc(fb: C8Surface, cx: Int, cy: Int, radius: Int, color: Int) {
    themeRing(fb, cx, cy, radius, radius, color)
}

internal fun themeStar(fb: C8Surface, cx: Int, cy: Int, radius: Int, color: Int) {
    if (radius < 1) return
    val r = S(radius)
    val pcx = S(cx)
    val pcy = S(cy)
    for (y in -r..r) {
        val d = r - abs(y)
        val w = (d * d) / (r * 2)
        fbFillRect(fb, pcx - w, pcy + y, 2 * w + 1, 1, color)
    }
}
