package cc.iccmc.epassnext.manager.material.pass

// 对齐 drm_app_neo/src/utils/code128.c 的 GS1 Code128 最短路径编码实现。

private const val QUIET_ZONE_LEN = 10
private const val CHAR_LEN = 11
private const val STOP_CODE_LEN = 13

private const val START_CODE_A = 103
private const val START_CODE_B = 104
private const val START_CODE_C = 105
private const val FNC1 = '\u00F1'

private val PATTERNS = intArrayOf(
    1740, 1644, 1638, 1176, 1164, 1100, 1224, 1220, 1124, 1608, 1604, 1572,
    1436, 1244, 1230, 1484, 1260, 1254, 1650, 1628, 1614, 1764, 1652, 1902,
    1868, 1836, 1830, 1892, 1844, 1842, 1752, 1734, 1590, 1304, 1112, 1094,
    1416, 1128, 1122, 1672, 1576, 1570, 1464, 1422, 1134, 1496, 1478, 1142,
    1910, 1678, 1582, 1768, 1762, 1774, 1880, 1862, 1814, 1896, 1890, 1818,
    1914, 1602, 1930, 1328, 1292, 1200, 1158, 1068, 1062, 1424, 1412, 1232,
    1218, 1076, 1074, 1554, 1616, 1978, 1556, 1146, 1340, 1212, 1182, 1508,
    1268, 1266, 1956, 1940, 1938, 1758, 1782, 1974, 1400, 1310, 1118, 1512,
    1506, 1960, 1954, 1502, 1518, 1886, 1966, 1668, 1680, 1692,
)

private const val STOP_PATTERN = 6379

private enum class CodeMode { A, B, C }

private class CodeStep(
    val prevIx: Int,
    val pos: Int,
    val len: Int,
    val mode: CodeMode,
    val code: Int,
)

private fun switchCode(fromMode: CodeMode, toMode: CodeMode): Int = when (fromMode) {
    CodeMode.A -> if (toMode == CodeMode.B) 100 else 99
    CodeMode.B -> if (toMode == CodeMode.A) 101 else 99
    CodeMode.C -> if (toMode == CodeMode.B) 100 else 101
}

private fun codeA(ch: Char): Int {
    if (ch == FNC1) return 102
    val c = ch.code
    if (c in 32..95) return c - 32
    if (c in 0 until 32) return c + 64
    return -1
}

private fun codeB(ch: Char): Int {
    if (ch == FNC1) return 102
    val c = ch.code
    if (c in 32..127) return c - 32
    return -1
}

private fun codeC(s: String, pos: Int): Pair<Int, Int>? {
    if (s[pos] == FNC1) return 102 to 1
    if (pos + 1 < s.length) {
        val c0 = s[pos].code - 48
        val c1 = s[pos + 1].code - 48
        if (c0 in 0..9 && c1 in 0..9) {
            return (c0 * 10 + c1) to 2
        }
    }
    return null
}

private fun appendPattern(pattern: Int, length: Int, out: ByteArray, startOffset: Int): Int {
    var offset = startOffset
    for (i in length - 1 downTo 0) {
        out[offset++] = if ((pattern and (1 shl i)) != 0) 0xFF.toByte() else 0
    }
    return offset
}

private fun encodeRaw(raw: String): ByteArray {
    if (raw.isEmpty()) return ByteArray(0)
    val estLen = QUIET_ZONE_LEN * 2 + CHAR_LEN * (2 + (raw.length * 11) / 10) + STOP_CODE_LEN
    val overhead = QUIET_ZONE_LEN * 2 + CHAR_LEN + STOP_CODE_LEN
    if (estLen < overhead + CHAR_LEN * 2) return ByteArray(0)

    var maxLength = estLen - overhead
    var bestIx = -1
    val steps = ArrayList<CodeStep>(raw.length * 4)
    steps.add(CodeStep(-1, 0, CHAR_LEN, CodeMode.C, START_CODE_C))
    steps.add(CodeStep(-1, 0, CHAR_LEN, CodeMode.A, START_CODE_A))
    steps.add(CodeStep(-1, 0, CHAR_LEN, CodeMode.B, START_CODE_B))

    var curIx = 0
    while (curIx < steps.size) {
        val step = steps[curIx]
        if (step.pos >= raw.length) {
            if (step.len < maxLength || (bestIx < 0 && step.len == maxLength)) {
                bestIx = curIx
                maxLength = step.len
            }
            curIx++
            continue
        }
        if (step.len >= maxLength) {
            curIx++
            continue
        }

        fun push(pos: Int, len: Int, mode: CodeMode, code: Int) {
            for (i in steps.size - 1 downTo 0) {
                val ex = steps[i]
                if (ex.mode == mode && ex.pos == pos) {
                    if (ex.len <= len) return
                    steps[i] = CodeStep(curIx, pos, len, mode, code)
                    return
                }
            }
            steps.add(CodeStep(curIx, pos, len, mode, code))
        }

        val ch = raw[step.pos]
        when (step.mode) {
            CodeMode.A -> {
                val ca = codeA(ch)
                if (ca >= 0) push(step.pos + 1, step.len + CHAR_LEN, CodeMode.A, ca)
            }
            CodeMode.B -> {
                val cb = codeB(ch)
                if (cb >= 0) push(step.pos + 1, step.len + CHAR_LEN, CodeMode.B, cb)
            }
            CodeMode.C -> {
                val cc = codeC(raw, step.pos)
                if (cc != null) push(step.pos + cc.second, step.len + CHAR_LEN, CodeMode.C, cc.first)
            }
        }

        for (target in CodeMode.entries) {
            if (target != step.mode) {
                push(step.pos, step.len + CHAR_LEN, target, switchCode(step.mode, target))
            }
        }
        curIx++
    }

    if (bestIx < 0) return ByteArray(0)

    val chain = ArrayList<Int>()
    var ix = bestIx
    while (ix >= 0) {
        chain.add(steps[ix].code)
        ix = steps[ix].prevIx
    }
    chain.reverse()

    var checksum = 0
    for (i in chain.indices) {
        val weight = if (i == 0) 1 else i
        checksum = (checksum + chain[i] * weight) % 103
    }

    val totalLen = QUIET_ZONE_LEN * 2 + (chain.size + 1) * CHAR_LEN + STOP_CODE_LEN
    val out = ByteArray(totalLen)
    var off = QUIET_ZONE_LEN
    for (code in chain) {
        off = appendPattern(PATTERNS[code], CHAR_LEN, out, off)
    }
    off = appendPattern(PATTERNS[checksum], CHAR_LEN, out, off)
    appendPattern(STOP_PATTERN, STOP_CODE_LEN, out, off)
    return out
}

fun code128EncodeGs1(str: String): ByteArray {
    if (str.isEmpty()) return ByteArray(0)
    val sb = StringBuilder(str.length + 1)
    sb.append(FNC1)
    for (ch in str) {
        if (ch == FNC1 || ch.code in 0..127) {
            sb.append(ch)
        }
    }
    return encodeRaw(sb.toString())
}
