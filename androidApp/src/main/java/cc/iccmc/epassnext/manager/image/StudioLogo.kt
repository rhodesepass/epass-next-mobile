package cc.iccmc.epassnext.manager.image

import cc.iccmc.epassnext.image.BootLogo
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream

internal data class StudioLogo(
    val gzip: ByteArray, val pixels: IntArray, val colors: Int, val block: Int,
) {
    val crc: Long get() = CRC32().apply { update(gzip) }.value

    companion object {
        fun encode(pixels: IntArray, colors: Int, capacity: Int): StudioLogo {
            require(capacity in 1..BootLogo.LIMIT) { "设备没有可用的开机图容量" }
            require(pixels.size == BootLogo.WIDTH * BootLogo.HEIGHT && colors in 2..256)
            val limits = listOf(colors) + listOf(128, 64, 32, 16, 8, 4, 2).filter { it < colors }
            var best: StudioLogo? = null
            var bestError = Long.MAX_VALUE
            for (block in intArrayOf(1, 2, 3, 4, 6, 8, 16, 32, 480)) {
                val sampled = sample(pixels, block)
                for (limit in if (block == 480) listOf(1) else limits) {
                    val indexed = BootLogo.index(sampled, limit, block)
                    val gzip = compress(indexed)
                    if (gzip.size > capacity) continue
                    var error = 0L
                    for (i in pixels.indices) {
                        val candidate = indexed.palette[indexed.indices[i].toInt() and 255]
                        val r = ((pixels[i] ushr 16) and 255) - ((candidate ushr 16) and 255)
                        val g = ((pixels[i] ushr 8) and 255) - ((candidate ushr 8) and 255)
                        val b = (pixels[i] and 255) - (candidate and 255)
                        error += r * r + g * g + b * b
                    }
                    val previous = best
                    if (error < bestError || (error == bestError && previous != null &&
                                block == previous.block && gzip.size < previous.gzip.size)) {
                        val preview = IntArray(pixels.size) { indexed.palette[indexed.indices[it].toInt() and 255] }
                        best = StudioLogo(gzip, preview, indexed.palette.size, block)
                        bestError = error
                        if (error == 0L) return best
                    }
                }
            }
            best?.let { return it }
            val black = 0xff000000.toInt()
            val gzip = compress(BootLogo(intArrayOf(black), ByteArray(pixels.size)))
            require(gzip.size <= capacity) { "设备容量 ${capacity} 字节，纯色开机图需要 ${gzip.size} 字节" }
            return StudioLogo(gzip, IntArray(pixels.size) { black }, 1, 480)
        }

        private fun compress(logo: BootLogo): ByteArray {
            val output = ByteArrayOutputStream()
            GZIPOutputStream(output, 8192).use { it.write(logo.scanout()) }
            return output.toByteArray()
        }

        private fun sample(pixels: IntArray, block: Int): IntArray {
            if (block == 1) return pixels
            val width = BootLogo.WIDTH / block
            val area = block * block
            return IntArray(width * (BootLogo.HEIGHT / block)) { i ->
                val x = i % width * block
                val startY = i / width * block
                var red = 0
                var green = 0
                var blue = 0
                for (y in startY until startY + block) {
                    val start = y * BootLogo.WIDTH + x
                    for (index in start until start + block) {
                        val pixel = pixels[index]
                        red += (pixel ushr 16) and 255
                        green += (pixel ushr 8) and 255
                        blue += pixel and 255
                    }
                }
                (0xff shl 24) or ((red / area) shl 16) or ((green / area) shl 8) or (blue / area)
            }
        }
    }
}

internal data class LogoStatus(val source: String, val capacity: Int, val gzipLength: Int, val crc: Long) {
    companion object {
        fun parse(json: String): LogoStatus {
            val data = JSONObject(json)
            fun unsigned(name: String, max: Long): Long {
                val value = data.get(name)
                require(value is Int || value is Long) { "设备返回的 Logo 数值无效" }
                return (value as Number).toLong().also {
                    require(it in 0..max) { "设备返回的 Logo 数值超出范围" }
                }
            }
            val source = data.getString("source")
            require(source == "custom" || source == "default") { "设备返回的 Logo 来源无效" }
            return LogoStatus(source, unsigned("capacity", BootLogo.LIMIT.toLong()).toInt(),
                unsigned("gzip_len", BootLogo.LIMIT.toLong()).toInt(), unsigned("gzip_crc32", 0xffffffffL))
        }
    }

    fun acceptsPreview(asset: StudioLogo) = asset.gzip.size <= capacity

    fun verify(asset: StudioLogo) {
        check(source == "custom" && gzipLength == asset.gzip.size && crc == asset.crc) {
            "写入后的 Logo 长度或 CRC32 不匹配，请重新读取设备状态"
        }
    }
}
