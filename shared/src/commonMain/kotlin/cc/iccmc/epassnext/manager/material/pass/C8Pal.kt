package cc.iccmc.epassnext.manager.material.pass

// 对齐 drm_app_neo/src/render/c8pal.c 与 c8pal_baked.h 的 256 色调色板与抖动量化器。

internal const val C8PAL_BAKED_COUNT = 96
internal const val C8PAL_IDX_TRANSPARENT = 0
internal const val C8PAL_DYN_BASE = 96
internal const val C8PAL_DYN_QUOTA = 159
internal const val C8PAL_IMAGE_BASE = 1
internal const val C8PAL_IMAGE_QUOTA = 254

internal const val C8PAL_QUOTA_CLASS = 16
internal const val C8PAL_QUOTA_AKLOGO = 24
internal const val C8PAL_QUOTA_CUSTOM_IMG = 32
internal const val C8PAL_THEME_RAMP_LEVELS = 32
internal const val C8PAL_COLOR_RAMP_LEVELS = 8

private const val QUANT_MAX_SAMPLES = 32_768

private val C8PAL_BAKED = intArrayOf(
    0x00000000, 0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xE0FFFFFF.toInt(),
    0xC0FFFFFF.toInt(), 0xA0FFFFFF.toInt(), 0x80FFFFFF.toInt(), 0x60FFFFFF.toInt(),
    0x40FFFFFF.toInt(), 0x28FFFFFF, 0x10FFFFFF, 0xE0000000.toInt(),
    0xC0000000.toInt(), 0xA0000000.toInt(), 0x80000000.toInt(), 0x60000000,
    0x40000000, 0x28000000, 0x10000000, 0xFF111111.toInt(),
    0xFF222222.toInt(), 0xFF333333.toInt(), 0xFF444444.toInt(), 0xFF555555.toInt(),
    0xFF666666.toInt(), 0xFF777777.toInt(), 0xFF888888.toInt(), 0xFF999999.toInt(),
    0xFFAAAAAA.toInt(), 0xFFBBBBBB.toInt(), 0xFFCCCCCC.toInt(), 0xFFDDDDDD.toInt(),
    0xFFEEEEEE.toInt(), 0xFF1A1A1A.toInt(), 0x23000000, 0xFFFFFFFF.toInt(),
    0xFF000000.toInt(), 0xFF000000.toInt(), 0xE9000000.toInt(), 0x5C000000,
    0x27FFFFFF, 0x2B000000, 0xFFA58920.toInt(), 0xFF000000.toInt(),
    0xEEFFFFFF.toInt(), 0xC0FFFFFF.toInt(), 0xF6000000.toInt(), 0x84FFFFFF.toInt(),
    0x5FFFFFFF, 0x48FFFFFF, 0x8F1A1A1A.toInt(), 0x0CFFFFFF,
    0x13171717, 0xFFFCFDFE.toInt(), 0xFF000000.toInt(), 0xC5AC8B07.toInt(),
    0xFF000000.toInt(), 0xA4FFFFFF.toInt(), 0xA3FFFFFF.toInt(), 0xFEFFFFFF.toInt(),
    0xFF000000.toInt(), 0xFEFFFFFF.toInt(), 0xFDFFFFFF.toInt(), 0xFDFFFFFF.toInt(),
    0xFF000000.toInt(), 0xFDFFFFFF.toInt(), 0xFF000000.toInt(), 0xFDFFFFFF.toInt(),
    0xC3AA9346.toInt(), 0xFF000000.toInt(), 0xFEFEFEFE.toInt(), 0x1E99864A,
    0xFF9DC0DD.toInt(), 0xB1DFDFD9.toInt(), 0xFA050400.toInt(), 0xE4352B06.toInt(),
    0xDD433D29.toInt(), 0x3FFFFFFF, 0x49FFFFFF, 0x52FDFDFD,
    0xFF000000.toInt(), 0xFF000000.toInt(), 0xFF030201.toInt(), 0xFF191918.toInt(),
    0xCA8AA6CC.toInt(), 0xFF45778D.toInt(), 0x1DD7E4F4, 0xFF9F96A0.toInt(),
    0x86FEFEFE.toInt(), 0x2C000000, 0x27514000, 0x1EAC8800,
    0xCFFFDFEFE.toInt() and -1, 0x82090909.toInt(), 0x1C8F7510, 0x1F9CA2A3,
).also {
    // 修正索引 92 的精确 32 位烘焙色值 0xCFFDFEFE
    it[92] = 0xCFFDFEFE.toInt()
}

private fun palDist(c: Int, r: Int, g: Int, b: Int, a: Int): Int {
    val dr = ((c ushr 16) and 0xFF) - r
    val dg = ((c ushr 8) and 0xFF) - g
    val db = (c and 0xFF) - b
    val da = ((c ushr 24) and 0xFF) - a
    return dr * dr + dg * dg + db * db + 4 * da * da
}

private fun clamp255(v: Int): Int = when {
    v < 0 -> 0
    v > 255 -> 255
    else -> v
}

internal class C8Palette {
    private val shadow = IntArray(256)
    private val lutOp = IntArray(32 * 32 * 32) { 0xFF }
    private val lutTr = IntArray(16 * 16 * 16 * 16) { 0xFF }

    init {
        restoreBaked()
        commit()
    }

    fun restoreBaked() {
        shadow.fill(0)
        C8PAL_BAKED.copyInto(shadow, 0, 0, C8PAL_BAKED_COUNT)
        shadow[255] = 0xFF000000.toInt()
    }

    fun writeRange(base: Int, colors: IntArray, count: Int) {
        if (base < 0 || base + count > 255) return
        for (i in 0 until count) {
            shadow[base + i] = colors[i]
        }
    }

    fun resetOpaqueCache() {
        lutOp.fill(0xFF)
    }

    fun commit() {
        resetOpaqueCache()
        lutTr.fill(0xFF)
        shadow[0] = 0
    }

    fun color(idx: Int): Int = shadow[idx and 0xFF]

    fun findExact(argb: Int): Int {
        for (i in 0 until 255) {
            if (shadow[i] == argb) return i
        }
        return -1
    }

    fun index(argb: Int): Int {
        val a = (argb ushr 24) and 0xFF
        if (a < 8) return C8PAL_IDX_TRANSPARENT
        if (a >= 240) {
            val key = ((argb ushr 9) and 0x7C00) or ((argb ushr 6) and 0x3E0) or ((argb ushr 3) and 0x1F)
            var v = lutOp[key]
            if (v == 0xFF) {
                v = scanNearest((argb ushr 16) and 0xFF, (argb ushr 8) and 0xFF, argb and 0xFF, 255)
                lutOp[key] = v
            }
            return v
        }
        val key = ((a ushr 4) shl 12) or (((argb ushr 20) and 0xF) shl 8) or (((argb ushr 12) and 0xF) shl 4) or ((argb ushr 4) and 0xF)
        var v = lutTr[key]
        if (v == 0xFF) {
            v = scanNearest(
                ((argb ushr 16) and 0xF0) or 8,
                ((argb ushr 8) and 0xF0) or 8,
                (argb and 0xF0) or 8,
                (a and 0xF0) or 8,
            )
            lutTr[key] = v
        }
        return v
    }

    fun expandToArgb32(c8: ByteArray, outArgb32: IntArray) {
        val lut = shadow
        for (i in c8.indices) {
            val idx = c8[i].toInt() and 0xFF
            outArgb32[i] = if (idx == 0) 0 else lut[idx]
        }
    }

    private fun scanNearest(r: Int, g: Int, b: Int, a: Int): Int {
        var bestD = Int.MAX_VALUE
        var best = C8PAL_IDX_TRANSPARENT
        for (i in 0 until 255) {
            val d = palDist(shadow[i], r, g, b, a)
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        return best
    }
}

internal class C8ColorPool(val cap: Int) {
    val colors = IntArray(cap)
    var count = 0

    fun add(items: IntArray, cnt: Int = items.size) {
        for (i in 0 until cnt) {
            val c = items[i]
            var dup = false
            for (j in 0 until count) {
                if (colors[j] == c) {
                    dup = true
                    break
                }
            }
            if (dup) continue
            if (count >= cap) return
            colors[count++] = c
        }
    }

    fun addSingle(c: Int) {
        for (j in 0 until count) {
            if (colors[j] == c) return
        }
        if (count < cap) {
            colors[count++] = c
        }
    }

    fun addRamp(color: Int, levels: Int) {
        val rgb = color and 0x00FFFFFF
        val baseA = (color ushr 24) and 0xFF
        addSingle(color)
        for (i in 1..levels) {
            val a = (baseA * (levels - i)) / levels
            if (a == 0) continue
            addSingle((a shl 24) or rgb)
        }
    }
}

private fun exactPalette(px: IntArray, quota: Int): IntArray? {
    val seen = IntArray(512)
    val pal = IntArray(quota)
    var count = 0
    var clearTransparent = false
    for (color in px) {
        if (((color ushr 24) and 0xFF) < 8) {
            if (color != 0) clearTransparent = true
            continue
        }
        var slot = (color * -1640531535) ushr 23
        while (seen[slot] != 0 && seen[slot] != color) {
            slot = (slot + 1) and 511
        }
        if (seen[slot] == color) continue
        if (count == quota) return null
        seen[slot] = color
        pal[count++] = color
    }
    if (count > 0 && clearTransparent) {
        for (i in px.indices) {
            if (((px[i] ushr 24) and 0xFF) < 8) {
                px[i] = 0
            }
        }
    }
    return pal.copyOf(count)
}

private fun medianCut(samples: IntArray, count: Int, maxN: Int): IntArray {
    val starts = IntArray(256)
    val lens = IntArray(256)
    var nbox = 1
    starts[0] = 0
    lens[0] = count

    val shifts = intArrayOf(16, 8, 0, 24)

    while (nbox < maxN) {
        var pick = -1
        var pickCh = 0
        var pickScore = 0
        for (i in 0 until nbox) {
            val len = lens[i]
            if (len < 2) continue
            val st = starts[i]
            var lo0 = 255
            var lo1 = 255
            var lo2 = 255
            var lo3 = 255
            var hi0 = 0
            var hi1 = 0
            var hi2 = 0
            var hi3 = 0
            for (j in 0 until len) {
                val c = samples[st + j]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val a = (c ushr 24) and 0xFF
                if (r < lo0) lo0 = r
                if (r > hi0) hi0 = r
                if (g < lo1) lo1 = g
                if (g > hi1) hi1 = g
                if (b < lo2) lo2 = b
                if (b > hi2) hi2 = b
                if (a < lo3) lo3 = a
                if (a > hi3) hi3 = a
            }
            val s0 = hi0 - lo0
            val s1 = hi1 - lo1
            val s2 = hi2 - lo2
            val s3 = (hi3 - lo3) * 2
            if (s0 > pickScore) {
                pickScore = s0
                pick = i
                pickCh = 0
            }
            if (s1 > pickScore) {
                pickScore = s1
                pick = i
                pickCh = 1
            }
            if (s2 > pickScore) {
                pickScore = s2
                pick = i
                pickCh = 2
            }
            if (s3 > pickScore) {
                pickScore = s3
                pick = i
                pickCh = 3
            }
        }
        if (pick < 0) break

        val st = starts[pick]
        val len = lens[pick]
        val shift = shifts[pickCh]
        val boxed = Array(len) { samples[st + it] }
        boxed.sortWith { a, b ->
            val ca = (a ushr shift) and 0xFF
            val cb = (b ushr shift) and 0xFF
            if (ca != cb) return@sortWith ca - cb
            val ar = (a ushr 16) and 0xFF
            val br = (b ushr 16) and 0xFF
            if (ar != br) return@sortWith ar - br
            val ag = (a ushr 8) and 0xFF
            val bg = (b ushr 8) and 0xFF
            if (ag != bg) return@sortWith ag - bg
            val ab = a and 0xFF
            val bb = b and 0xFF
            if (ab != bb) return@sortWith ab - bb
            ((a ushr 24) and 0xFF) - ((b ushr 24) and 0xFF)
        }
        for (j in 0 until len) {
            samples[st + j] = boxed[j]
        }

        val half = len ushr 1
        starts[nbox] = st + half
        lens[nbox] = len - half
        lens[pick] = half
        nbox++
    }

    val out = IntArray(nbox)
    for (i in 0 until nbox) {
        val st = starts[i]
        val len = lens[i]
        var sr = 0L
        var sg = 0L
        var sb = 0L
        var sa = 0L
        for (j in 0 until len) {
            val c = samples[st + j]
            sr += (c ushr 16) and 0xFF
            sg += (c ushr 8) and 0xFF
            sb += c and 0xFF
            sa += (c ushr 24) and 0xFF
        }
        val half = (len / 2).toLong()
        val r = ((sr + half) / len).toInt()
        val g = ((sg + half) / len).toInt()
        val b = ((sb + half) / len).toInt()
        val a = ((sa + half) / len).toInt()
        out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
    }
    return out
}

private fun fsDither(px: IntArray, w: Int, h: Int, pal: IntArray) {
    val n = pal.size
    val cache = IntArray(16 * 16 * 16 * 16) { 0xFF }
    var cur = IntArray((w + 2) * 3)
    var nxt = IntArray((w + 2) * 3)

    for (y in 0 until h) {
        nxt.fill(0)
        val rowOff = y * w
        for (x in 0 until w) {
            val c = px[rowOff + x]
            val a = (c ushr 24) and 0xFF
            if (a < 8) {
                px[rowOff + x] = 0
                continue
            }
            val cx = (x + 1) * 3
            val r = clamp255(((c ushr 16) and 0xFF) + cur[cx] / 16)
            val g = clamp255(((c ushr 8) and 0xFF) + cur[cx + 1] / 16)
            val b = clamp255((c and 0xFF) + cur[cx + 2] / 16)

            val key = ((a ushr 4) shl 12) or ((r ushr 4) shl 8) or ((g ushr 4) shl 4) or (b ushr 4)
            var idx = cache[key]
            if (idx == 0xFF) {
                var bestD = Int.MAX_VALUE
                var best = 0
                for (i in 0 until n) {
                    val d = palDist(pal[i], r, g, b, a)
                    if (d < bestD) {
                        bestD = d
                        best = i
                    }
                }
                idx = best
                cache[key] = idx
            }
            val chosen = pal[idx]
            px[rowOff + x] = chosen

            val er = r - ((chosen ushr 16) and 0xFF)
            val eg = g - ((chosen ushr 8) and 0xFF)
            val eb = b - (chosen and 0xFF)

            cur[cx + 3] += er * 7
            cur[cx + 4] += eg * 7
            cur[cx + 5] += eb * 7

            nxt[cx - 3] += er * 3
            nxt[cx - 2] += eg * 3
            nxt[cx - 1] += eb * 3

            nxt[cx] += er * 5
            nxt[cx + 1] += eg * 5
            nxt[cx + 2] += eb * 5

            nxt[cx + 3] += er
            nxt[cx + 4] += eg
            nxt[cx + 5] += eb
        }
        val tmp = cur
        cur = nxt
        nxt = tmp
    }
}

internal fun poolQuantizeImage(pool: C8ColorPool, px: IntArray, w: Int, h: Int, quota: Int) {
    if (px.isEmpty() || w <= 0 || h <= 0) return
    val remain = pool.cap - pool.count
    val maxN = minOf(quota, remain)
    if (maxN < 2) return

    val exact = exactPalette(px, maxN)
    if (exact != null) {
        if (exact.isNotEmpty()) {
            pool.add(exact, exact.size)
        }
        return
    }

    val total = w * h
    val stride = total / QUANT_MAX_SAMPLES + 1
    val samples = IntArray(QUANT_MAX_SAMPLES + 1)
    var count = 0
    var i = 0
    while (i < total) {
        val c = px[i]
        if (((c ushr 24) and 0xFF) >= 8) {
            samples[count++] = c
        }
        i += stride
    }
    if (count == 0) return

    val pal = medianCut(samples, count, maxN)
    if (pal.isNotEmpty()) {
        fsDither(px, w, h, pal)
        pool.add(pal, pal.size)
    }
}
