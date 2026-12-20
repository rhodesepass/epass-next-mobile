package cc.iccmc.epassnext.manager.material.pass

import cc.iccmc.epassnext.manager.model.OverlayConfig
import cc.iccmc.epassnext.manager.model.OverlayType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.roundToInt

class PassEngineTest {
    @Test fun zeroAdvanceMarksDoNotInsertAdditionalSpacingOrClipTheLastGlyph() {
        for (text in listOf("AB", "ÁB", "A\u0301B", "A\u0301\u0300B")) {
            val positions = mutableListOf<Int>()
            val width = spacedGlyphs(text, 4, { if (it in 0x300..0x36f) 0 else 10 }) { cp, x ->
                if (cp !in 0x300..0x36f) positions += x
            }
            assertEquals(listOf(0, 14), positions)
            assertEquals(24, width)
            assertEquals(width, positions.last() + 10)
        }
    }

    private val fakeRasterizer = object : GlyphRasterizer {
        override fun hasGlyph(cp: Int, role: FontRole, px: Int): Boolean {
            if (cp < 0x20 || cp in 0x10000 until 0x20000) return false
            if (role == FontRole.DISPLAY) return cp < 0x0100
            return true
        }

        override fun measureGlyphWidth(cp: Int, role: FontRole, px: Int): Int =
            if (cp >= 0x80) px else maxOf(4, (px * 0.55f).roundToInt())

        override fun measureWidth(text: String, role: FontRole, px: Int, letterSpace: Int): Int {
            if (text.isEmpty()) return 0
            val cps = text.codePointsList()
            var w = 0
            for (cp in cps) {
                w += measureGlyphWidth(cp, role, px) + letterSpace
            }
            return if (cps.isNotEmpty()) w - letterSpace else 0
        }

        override fun rasterizeLine(text: String, role: FontRole, px: Int, letterSpace: Int): RasterizedLine {
            val width = maxOf(1, measureWidth(text, role, px, letterSpace))
            val ascent = maxOf(1, (px * 0.8f).roundToInt())
            val descent = maxOf(1, (px * 0.25f).roundToInt())
            val height = ascent + descent
            val alpha = ByteArray(width * height)
            var cursorX = 0
            for (cp in text.codePointsList()) {
                val gw = measureGlyphWidth(cp, role, px)
                if (cp != 0x20) {
                    val x0 = minOf(width - 1, cursorX + 1)
                    val x1 = minOf(width, cursorX + maxOf(2, gw - 1))
                    val y0 = maxOf(0, (ascent * 0.2f).roundToInt())
                    val y1 = minOf(height, ascent)
                    for (y in y0 until y1) {
                        alpha.fill(0xFF.toByte(), y * width + x0, y * width + x1)
                    }
                }
                cursorX += gw + letterSpace
            }
            return RasterizedLine(width, height, ascent, alpha)
        }
    }

    private fun loadAssets(): C8AssetSet {
        val candidates = listOf(
            File("src/main/assets/material_editor/c8"),
            File("androidApp/src/main/assets/material_editor/c8"),
        )
        val dir = candidates.firstOrNull { it.isDirectory }
            ?: error("找不到 material_editor/c8 资源目录 (user.dir=${System.getProperty("user.dir")})")
        return C8Assets.fromDirectory(dir)
    }

    private fun solidImage(w: Int, h: Int, argb: Int): ArgbImage =
        ArgbImage(IntArray(w * h) { argb }, w, h)

    private fun countNonZero(buf: ByteArray): Int {
        var n = 0
        for (b in buf) if (b.toInt() != 0) n++
        return n
    }

    private fun countRegionNonZero(buf: ByteArray, x0: Int, y0: Int, w: Int, h: Int): Int {
        var n = 0
        for (y in y0 until y0 + h) {
            val off = y * OVERLAY_WIDTH
            for (x in x0 until x0 + w) {
                if (buf[off + x].toInt() != 0) n++
            }
        }
        return n
    }

    @Test
    fun loadsAllSixBaked2xC8Assets() {
        val assets = loadAssets()
        assertEquals(330 to 24, assets.akBar.width to assets.akBar.height)
        assertEquals(124 to 443, assets.btmLeftBar.width to assets.btmLeftBar.height)
        assertEquals(84 to 78, assets.topLeftRect.width to assets.topLeftRect.height)
        assertEquals(114 to 832, assets.topLeftRhodes.width to assets.topLeftRhodes.height)
        assertEquals(128 to 892, assets.topRightBar.width to assets.topRightBar.height)
        assertEquals(48 to 200, assets.topRightArrow.width to assets.topRightArrow.height)
    }

    @Test
    fun encodesGs1Code128MatchingDeviceQuietZoneAndBars() {
        val bars = code128EncodeGs1("OPERATOR - ARKNIGHTS")
        assertTrue(bars.size > 60)
        assertTrue((0 until 10).all { bars[it].toInt() == 0 })
        assertTrue((bars.size - 10 until bars.size).all { bars[it].toInt() == 0 })
        assertTrue(countNonZero(bars) > 20)
    }

    @Test
    fun rendersArknightsIncrementalEqualsDirectSeekAndScrollsArrow() {
        val c8Assets = loadAssets()
        val config = OverlayConfig.Arknights(
            appearTimeMs = 500L,
            operatorName = "AMIYA",
            operatorCode = "ARKNIGHT - R001",
            barcodeText = "OPERATOR - ARKNIGHTS",
            auxText = "Operator of Rhodes Island\nCaster/Rhodes Island\nHypergryph",
            staffText = "PRTS",
            color = 0xFF3DBDFFL,
            topLeftRhodesText = "",
            topRightBarText = "RHODES ISLAND",
        )
        val images = OverlayDecodedImages(
            logo = solidImage(200, 100, 0xFFFF4422.toInt()),
            classIcon = solidImage(106, 104, 0xFFEEEEEE.toInt()),
        )

        val inc = OpinfoSession()
        inc.prepare(config, "阿米娅", "", images, c8Assets, fakeRasterizer)
        var ms = 0L
        while (ms <= 3000L) {
            inc.render(ms * 1000L)
            ms += 100L
        }

        val seek = OpinfoSession()
        seek.prepare(config, "阿米娅", "", images, c8Assets, fakeRasterizer)
        seek.render(OPINFO_PASS_DURATION_US)

        assertArrayEquals(inc.c8, seek.c8)
        assertTrue(countRegionNonZero(seek.c8, 2, 900, 100, 360) > 20_000)
        assertNotEquals(0, seek.c8[(OVERLAY_HEIGHT - 4) * OVERLAY_WIDTH + (OVERLAY_WIDTH - 4)].toInt())

        val beforeIdle = seek.c8.copyOf()
        seek.render(OPINFO_PASS_DURATION_US + 100_000L)
        assertFalse(beforeIdle.contentEquals(seek.c8))

        seek.render(OPINFO_PASS_DURATION_US, PASS_EXIT_MS)
        assertEquals(0, countRegionNonZero(seek.c8, 140, 820, 580, 460))
    }

    @Test
    fun matchesOperatorsSpecialTemplateFallbacks() {
        assertTrue(isTalosPass("ENDFIELD TALOS-II"))
        assertTrue(isTalosPass("ENDFILED TALOS-II \t"))
        assertFalse(isTalosPass("RHODES ISLAND"))

        assertTrue(isAcademyPass("Blue Archive"))
        assertTrue(isAcademyPass("Blue Archive."))
        assertTrue(isAcademyPass("Blue Archive - Shiroko"))
        assertFalse(isAcademyPass("Arknights"))

        val c8Assets = loadAssets()
        val arkAsEndfield = OverlayConfig.Arknights(
            operatorName = "PERLICA",
            operatorCode = "",
            barcodeText = "EF-01",
            auxText = "",
            staffText = "",
            color = 0xFF000000L,
            topLeftRhodesText = "ENDFIELD TALOS-II ",
        )
        val session = OpinfoSession()
        session.prepare(arkAsEndfield, "佩丽卡", "", OverlayDecodedImages(), c8Assets, fakeRasterizer)
        session.render(OPINFO_PASS_DURATION_US)
        assertTrue(countRegionNonZero(session.c8, 10, 32, 200, 40) > 4000)
    }

    @Test
    fun rendersAllNineProfileTemplatesAcrossEntranceIdleAndExit() {
        val c8Assets = loadAssets()
        val icon = solidImage(64, 64, 0xFF44CCFF.toInt())
        val logo = solidImage(140, 64, 0xFFFFAA33.toInt())
        val images = OverlayDecodedImages(icon = icon, logo = logo, classIcon = icon, clubLogo = logo)

        val types = OverlayType.entries.filter { it.fields.isNotEmpty() }
        assertEquals(9, types.size)

        for (type in types) {
            val text = when (type) {
                OverlayType.BlueArchive -> mapOf(
                    "family_reading" to "スナオオカミ",
                    "family_name" to "砂狼",
                    "given_name" to "シロコ",
                    "english_name" to "SUNAOKAMI SHIROKO",
                    "school" to "アビドス高等学校",
                    "club" to "対策委員会",
                    "birthday" to "5月16日",
                    "cv" to "小倉唯",
                )
                OverlayType.Endfield -> mapOf(
                    "operator_name" to "PERLICA",
                    "operator_code" to "ENDFIELD SUPERVISOR",
                    "barcode_text" to "TALOS-001",
                    "staff_text" to "协议同步完毕",
                    "aux_text" to "Endfield Industries\nTalos-II",
                )
                else -> mapOf(
                    "name" to "测试角色",
                    "alias" to "TEST CHARACTER",
                    "group" to "第一分队",
                    "role" to "先锋",
                    "code" to "NO-042",
                    "tag" to "ACTIVE",
                    "quote" to "愿前路永远晴朗。",
                    "detail" to "终端档案记录同步通过。",
                )
            }
            val config = OverlayConfig.Profile(
                type = type,
                appearTimeMs = 500L,
                text = text,
                rating = if (type.labels.isNotEmpty()) 5 else 0,
                opaquePanel = type == OverlayType.Endfield,
            )

            val inc = OpinfoSession()
            inc.prepare(config, "默认角色名", "", images, c8Assets, fakeRasterizer)
            inc.render(500_000L)
            assertTrue(type.token, countNonZero(inc.c8) > 500)
            inc.render(1_500_000L)
            inc.render(OPINFO_PASS_DURATION_US)
            val at3s = inc.c8.copyOf()
            assertTrue(type.token, countNonZero(at3s) > 15_000)

            val seek = OpinfoSession()
            seek.prepare(config, "默认角色名", "", images, c8Assets, fakeRasterizer)
            seek.render(OPINFO_PASS_DURATION_US)
            assertArrayEquals(type.token, at3s, seek.c8)

            inc.render(OPINFO_PASS_DURATION_US + 1_250_000L)
            assertTrue(type.token, countNonZero(inc.c8) > 15_000)

            inc.render(OPINFO_PASS_DURATION_US, PASS_EXIT_MS)
            assertEquals(type.token, 0, countNonZero(inc.c8))
        }
    }

    @Test
    fun rendersImageOverlayWith254ColorPaletteAndEaseInOutSlideIn() {
        val c8Assets = loadAssets()
        val img = solidImage(OVERLAY_WIDTH, OVERLAY_HEIGHT, 0xFF2288DD.toInt())
        val config = OverlayConfig.Image(appearTimeMs = 300L, durationMs = 1000L)
        val session = OpinfoSession()
        session.prepare(config, "整图测试", "普通整图描述", OverlayDecodedImages(fullImage = img), c8Assets, fakeRasterizer)

        val r0 = session.render(0L)
        assertTrue(r0.visible)
        assertEquals(OVERLAY_HEIGHT, r0.offsetY)

        val rMid = session.render(500_000L)
        assertTrue(rMid.offsetY in 1 until OVERLAY_HEIGHT)

        val rEnd = session.render(1_000_000L)
        assertEquals(0, rEnd.offsetY)
        assertEquals(0xFF2288DD.toInt(), session.argb32[0])
    }
}
