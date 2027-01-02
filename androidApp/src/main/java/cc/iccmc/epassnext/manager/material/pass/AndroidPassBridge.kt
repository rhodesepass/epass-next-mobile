package cc.iccmc.epassnext.manager.material.pass

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import cc.iccmc.epassnext.manager.material.arkClassBox
import cc.iccmc.epassnext.manager.material.arkLogoBox
import cc.iccmc.epassnext.manager.material.decodeMark
import cc.iccmc.epassnext.manager.model.OverlayConfig
import cc.iccmc.epassnext.manager.model.OverlayType
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.roundToInt

internal inline fun spacedGlyphs(
    text: String, letterSpace: Int, widthOf: (Int) -> Int, draw: (Int, Int) -> Unit,
): Int {
    var x = 0
    var hasAdvance = false
    for (cp in text.codePointsList()) {
        val width = widthOf(cp)
        if (width > 0 && hasAdvance) x += letterSpace
        draw(cp, x)
        if (width > 0) {
            x += width
            hasAdvance = true
        }
    }
    return x
}

internal class AndroidGlyphRasterizer(assets: AssetManager) : GlyphRasterizer {
    private val displayTypeface: Typeface = runCatching {
        Typeface.createFromAsset(assets, "material_editor/fonts/BebasNeue.otf")
    }.getOrDefault(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL))

    private val bodyTypeface: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    private val titleTypeface: Typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Typeface.create(Typeface.SERIF, 900, false)
    } else {
        Typeface.create(Typeface.SERIF, Typeface.BOLD)
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val glyphWidthCache = HashMap<Long, Int>(512)
    private val lineCache = object : LinkedHashMap<String, RasterizedLine>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RasterizedLine>?): Boolean =
            size > 256
    }

    private fun configurePaint(role: FontRole, px: Int) {
        paint.typeface = when (role) {
            FontRole.DISPLAY -> displayTypeface
            FontRole.TITLE -> titleTypeface
            FontRole.BODY -> bodyTypeface
        }
        paint.textSize = px.toFloat()
        paint.isFakeBoldText = role == FontRole.TITLE && Build.VERSION.SDK_INT < Build.VERSION_CODES.P
    }

    @Synchronized
    override fun hasGlyph(cp: Int, role: FontRole, px: Int): Boolean {
        if (cp < 0x20) return false
        if (cp in 0xD800..0xDFFF) return false
        if (cp in 0xE000..0xF8FF) return false
        if (cp >= 0xF0000) return false
        if (role == FontRole.DISPLAY) return cp < 0x0100
        if (cp in 0x10000 until 0x20000) return false
        configurePaint(role, px)
        return paint.hasGlyph(String(Character.toChars(cp)))
    }

    @Synchronized
    override fun measureGlyphWidth(cp: Int, role: FontRole, px: Int): Int {
        val key = (role.ordinal.toLong() shl 48) or (px.toLong() shl 24) or (cp.toLong() and 0xFFFFFFL)
        glyphWidthCache[key]?.let { return it }
        configurePaint(role, px)
        val w = paint.measureText(String(Character.toChars(cp))).roundToInt()
        if (glyphWidthCache.size >= 4096) glyphWidthCache.clear()
        glyphWidthCache[key] = w
        return w
    }

    @Synchronized
    override fun measureWidth(text: String, role: FontRole, px: Int, letterSpace: Int): Int {
        if (text.isEmpty()) return 0
        if (letterSpace == 0) {
            configurePaint(role, px)
            return paint.measureText(text).roundToInt()
        }
        return spacedGlyphs(text, letterSpace, { measureGlyphWidth(it, role, px) }) { _, _ -> }
    }

    @Synchronized
    override fun rasterizeLine(text: String, role: FontRole, px: Int, letterSpace: Int): RasterizedLine {
        val cacheKey = "${role.ordinal}:$px:$letterSpace:$text"
        lineCache[cacheKey]?.let { return it }

        configurePaint(role, px)
        val fm = paint.fontMetrics
        val advWidth = measureWidth(text, role, px, letterSpace)
        val width = (advWidth + ceil(px * 0.2f).toInt() + 2).coerceIn(1, 2048)
        val ascent = maxOf(ceil(-fm.ascent).toInt(), px)
        val descent = maxOf(ceil(fm.descent).toInt(), ceil(px * 0.35f).toInt())
        val height = (ascent + descent + 2).coerceIn(1, 512)

        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
        val canvas = Canvas(bmp)
        if (letterSpace == 0) {
            canvas.drawText(text, 0f, ascent.toFloat(), paint)
        } else {
            spacedGlyphs(text, letterSpace, { measureGlyphWidth(it, role, px) }) { cp, x ->
                configurePaint(role, px)
                canvas.drawText(String(Character.toChars(cp)), x.toFloat(), ascent.toFloat(), paint)
            }
        }

        val rowBytes = bmp.rowBytes
        val raw = ByteArray(rowBytes * height)
        bmp.copyPixelsToBuffer(ByteBuffer.wrap(raw))
        bmp.recycle()

        val alpha = if (rowBytes == width) {
            raw
        } else {
            ByteArray(width * height).also { dst ->
                for (row in 0 until height) {
                    System.arraycopy(raw, row * rowBytes, dst, row * width, width)
                }
            }
        }

        return RasterizedLine(
            width = width,
            height = height,
            baselineOffset = ascent,
            alpha = alpha,
        ).also { lineCache[cacheKey] = it }
    }
}

private fun Bitmap.toArgbImageAndRecycle(): ArgbImage {
    val w = width
    val h = height
    val px = IntArray(w * h)
    getPixels(px, 0, w, 0, 0, w, h)
    recycle()
    return ArgbImage(px, w, h)
}

private fun decodeFullScreenUri(context: Context, uri: Uri): ArgbImage? = runCatching {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val s = info.size
        if (s.width != 360 || s.height != 640) {
            decoder.setTargetSize(OVERLAY_WIDTH, OVERLAY_HEIGHT)
        }
    }
    val finalBmp = if (decoded.width == OVERLAY_WIDTH && decoded.height == OVERLAY_HEIGHT) {
        decoded
    } else {
        val nearest = decoded.width == 360 && decoded.height == 640
        Bitmap.createScaledBitmap(decoded, OVERLAY_WIDTH, OVERLAY_HEIGHT, !nearest).also {
            if (it !== decoded) decoded.recycle()
        }
    }
    finalBmp.toArgbImageAndRecycle()
}.getOrNull()

private fun decodeAssetScaled(context: Context, assetPath: String, factor: Int): ArgbImage? = runCatching {
    val raw = context.assets.open(assetPath).use { BitmapFactory.decodeStream(it) } ?: return null
    val scaled = if (factor == 1) {
        raw
    } else {
        Bitmap.createScaledBitmap(raw, raw.width * factor, raw.height * factor, true).also {
            if (it !== raw) raw.recycle()
        }
    }
    scaled.toArgbImageAndRecycle()
}.getOrNull()

private fun decodeMarkUri(context: Context, uri: Uri, box: Pair<Int, Int>, pad: Boolean = true): ArgbImage? =
    runCatching { decodeMark(context, uri, box, pad).toArgbImageAndRecycle() }.getOrNull()

internal fun decodeOverlayImages(context: Context, overlay: OverlayConfig): OverlayDecodedImages {
    return when (overlay) {
        is OverlayConfig.None -> OverlayDecodedImages()
        is OverlayConfig.Image -> OverlayDecodedImages(
            fullImage = overlay.imageUri?.let { decodeFullScreenUri(context, it) },
        )
        is OverlayConfig.Arknights -> {
            val logo = if (overlay.customLogo != null) {
                decodeMarkUri(context, overlay.customLogo, arkLogoBox, pad = false)
            } else {
                decodeAssetScaled(context, overlay.logoPreset.assetPath, 2)
            }
            val classIcon = if (overlay.customClassIcon != null) {
                decodeMarkUri(context, overlay.customClassIcon, arkClassBox, pad = true)
            } else {
                decodeAssetScaled(context, overlay.operatorClassPreset.assetPath, 2)
            }
            OverlayDecodedImages(classIcon = classIcon, logo = logo)
        }
        is OverlayConfig.Profile -> {
            if (overlay.fullImage) {
                return OverlayDecodedImages(
                    fullImage = overlay.images["image"]?.let { decodeFullScreenUri(context, it) },
                )
            }
            fun mark(key: String): ArgbImage? {
                if (key !in overlay.imageKeys) return null
                val uri = overlay.images[key] ?: return null
                return decodeMarkUri(context, uri, overlay.type.markSize(key))
            }
            when (overlay.type) {
                OverlayType.BlueArchive -> OverlayDecodedImages(
                    schoolLogo = mark("school_logo"),
                    clubLogo = mark("club_logo"),
                    logo = mark("logo"),
                )
                OverlayType.Endfield -> OverlayDecodedImages(
                    classIcon = mark("operator_class_icon"),
                    logo = mark("logo"),
                )
                else -> OverlayDecodedImages(
                    icon = mark("icon"),
                    logo = mark("logo"),
                )
            }
        }
    }
}

/** Keep Android URI and preset selection outside the platform-independent rasterizer. */
internal fun OpinfoSession.prepare(
    overlay: OverlayConfig,
    materialName: String,
    materialDescription: String,
    images: OverlayDecodedImages,
    c8Assets: C8AssetSet,
    glyphRasterizer: GlyphRasterizer,
) {
    val model = when (overlay) {
        is OverlayConfig.None -> PassOverlay(overlay.type)
        is OverlayConfig.Image -> PassOverlay(overlay.type, durationMs = overlay.durationMs)
        is OverlayConfig.Arknights -> PassOverlay(overlay.type, mapOf(
            "top_left_rhodes" to overlay.topLeftRhodesText,
            "operator_name" to overlay.operatorName,
            "operator_code" to overlay.operatorCode,
            "barcode_text" to overlay.barcodeText,
            "aux_text" to overlay.auxText,
            "staff_text" to overlay.staffText,
            "top_right_bar_text" to overlay.topRightBarText,
        ), overlay.color)
        is OverlayConfig.Profile -> PassOverlay(overlay.type, overlay.text, overlay.color, overlay.rating,
            overlay.opaquePanel, fullImage = overlay.fullImage)
    }
    prepare(model, materialName, materialDescription, images, c8Assets, glyphRasterizer)
}
