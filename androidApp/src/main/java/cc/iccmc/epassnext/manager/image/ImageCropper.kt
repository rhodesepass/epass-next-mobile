package cc.iccmc.epassnext.manager.image

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import cc.iccmc.epassnext.manager.model.MaterialCropCalculator
import cc.iccmc.epassnext.manager.model.MaterialResolution
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 图片裁剪：把任意源图按归一化的 (scale / xFraction / yFraction) 裁出 9:16 区域，
 * 输出到档位精确尺寸（360×640 或 720×1280）。裁剪参数与源尺寸、档位均无关，
 * 因此预览可用降采样图交互，最终从 [Loaded] 全工作分辨率重裁，质量最佳。
 */
object ImageCropper {
    // 工作分辨率上限：足够 720×1280 输出，又避免超大图爆内存。
    private const val MAX_WORK_DIM = 2400

    data class Loaded(val bitmap: Bitmap, val width: Int, val height: Int)

    fun load(context: Context, uri: Uri): Loaded {
        return withImageSource(context.cacheDir, { openOrThrow(context.contentResolver, uri) }, ::decode)
    }

    // A picker may grant a single non-seekable stream. Snapshot it once on
    // disk so bounds, EXIF and sampled pixels all refer to the same bytes.
    internal fun <T> withImageSource(directory: File, open: () -> InputStream, read: (File) -> T): T {
        val source = File.createTempFile("crop-", ".tmp", directory)
        try {
            open().use { input -> source.outputStream().use { output -> input.copyTo(output, 64 * 1024) } }
            return read(source)
        } finally {
            source.delete()
        }
    }

    private fun decode(source: File): Loaded {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalArgumentException("无法读取图片尺寸")
        }

        val rotation = exifRotation(source)
        val swap = rotation == 90 || rotation == 270
        val srcW = if (swap) bounds.outHeight else bounds.outWidth
        val srcH = if (swap) bounds.outWidth else bounds.outHeight

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(srcW, srcH, MAX_WORK_DIM)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(source.absolutePath, decodeOpts)
            ?: throw IllegalArgumentException("无法解码图片")

        val oriented = if (rotation != 0) {
            val m = Matrix().apply { postRotate(rotation.toFloat()) }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
        return Loaded(oriented, oriented.width, oriented.height)
    }

    fun rotate(loaded: Loaded, degrees: Int): Loaded {
        val norm = ((degrees % 360) + 360) % 360
        if (norm == 0) return loaded
        val m = Matrix().apply { postRotate(norm.toFloat()) }
        val rotated = Bitmap.createBitmap(loaded.bitmap, 0, 0, loaded.width, loaded.height, m, true)
        return Loaded(rotated, rotated.width, rotated.height)
    }

    fun cropBitmap(
        loaded: Loaded,
        resolution: MaterialResolution,
        scale: Float,
        xFraction: Float,
        yFraction: Float,
        fitFullImage: Boolean = false,
    ): Bitmap {
        if (fitFullImage) {
            val out = Bitmap.createBitmap(resolution.width, resolution.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.BLACK)
            val ratio = minOf(
                resolution.width.toFloat() / loaded.width.coerceAtLeast(1),
                resolution.height.toFloat() / loaded.height.coerceAtLeast(1),
            )
            val dstW = loaded.width * ratio
            val dstH = loaded.height * ratio
            val left = (resolution.width - dstW) / 2f
            val top = (resolution.height - dstH) / 2f
            canvas.drawBitmap(
                loaded.bitmap,
                null,
                RectF(left, top, left + dstW, top + dstH),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
            return out
        }
        val rect = MaterialCropCalculator.calculate(
            sourceWidth = loaded.width,
            sourceHeight = loaded.height,
            scale = scale,
            xFraction = xFraction,
            yFraction = yFraction,
        )
        val x = rect.left.roundToInt().coerceIn(0, loaded.width - 1)
        val y = rect.top.roundToInt().coerceIn(0, loaded.height - 1)
        val w = rect.width.roundToInt().coerceIn(1, loaded.width - x)
        val h = rect.height.roundToInt().coerceIn(1, loaded.height - y)

        val sub = Bitmap.createBitmap(loaded.bitmap, x, y, w, h)
        val scaled = Bitmap.createScaledBitmap(sub, resolution.width, resolution.height, true)
        if (scaled !== sub) sub.recycle()
        return scaled
    }

    fun cropToJpeg(
        loaded: Loaded,
        resolution: MaterialResolution,
        scale: Float,
        xFraction: Float,
        yFraction: Float,
        quality: Int = 90,
        fitFullImage: Boolean = false,
    ): ByteArray = encode(loaded, resolution, scale, xFraction, yFraction, Bitmap.CompressFormat.JPEG, quality, fitFullImage)

    fun cropToPng(
        loaded: Loaded,
        resolution: MaterialResolution,
        scale: Float,
        xFraction: Float,
        yFraction: Float,
    ): ByteArray = encode(loaded, resolution, scale, xFraction, yFraction, Bitmap.CompressFormat.PNG, 100, false)

    private fun encode(
        loaded: Loaded,
        resolution: MaterialResolution,
        scale: Float,
        xFraction: Float,
        yFraction: Float,
        format: Bitmap.CompressFormat,
        quality: Int,
        fitFullImage: Boolean,
    ): ByteArray {
        val bmp = cropBitmap(loaded, resolution, scale, xFraction, yFraction, fitFullImage)
        return try {
            ByteArrayOutputStream().use { out ->
                if (!bmp.compress(format, quality, out)) throw IllegalStateException("图片编码失败")
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun openOrThrow(resolver: ContentResolver, uri: Uri): InputStream {
        try {
            resolver.openInputStream(uri)?.let { return it }
        } catch (_: Exception) {
        }
        val pfd: ParcelFileDescriptor = resolver.openFileDescriptor(uri, "r")
            ?: throw IllegalArgumentException("无法打开图片")
        return ParcelFileDescriptor.AutoCloseInputStream(pfd)
    }

    private fun exifRotation(source: File): Int {
        val orientation = ExifInterface(source.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_UNDEFINED,
        )
        return when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }

    internal fun calculateInSampleSize(srcW: Int, srcH: Int, maxDim: Int): Int {
        var inSampleSize = 1
        while (max(srcW, srcH).toLong() > maxDim.toLong() * inSampleSize) {
            inSampleSize *= 2
        }
        return max(1, inSampleSize)
    }
}
