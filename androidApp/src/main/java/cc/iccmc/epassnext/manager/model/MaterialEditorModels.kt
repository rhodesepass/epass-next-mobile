package cc.iccmc.epassnext.manager.model

import android.net.Uri

data class MaterialVideoInfo(
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val width: Int,
    val height: Int
)

enum class MaterialEditorTab(val title: String) {
    Trim("裁剪"),
    Intro("入场"),
    Transition("过渡"),
    Overlay("叠加")
}

data class VideoSegmentState(
    val videoInfo: MaterialVideoInfo? = null,
    val startMs: Long = 0L,
    val endMs: Long = 0L,
    val cropScale: Float = 1f,
    val cropX: Float = 0.5f,
    val cropY: Float = 0.5f,
) {
    val cropRect: MaterialCropRect?
        get() = videoInfo?.let { info ->
            MaterialCropCalculator.calculate(
                sourceWidth = info.width,
                sourceHeight = info.height,
                scale = cropScale,
                xFraction = cropX,
                yFraction = cropY,
            )
        }
}

enum class SegmentTarget { Loop, Intro }

enum class TransitionType(val token: String, val title: String) {
    None("none", "无"),
    Fade("fade", "渐隐"),
    Move("move", "移动"),
    Swipe("swipe", "扫掠"),
}

data class TransitionConfig(
    val type: TransitionType = TransitionType.None,
    val durationMs: Long = 500L,
    val imageUri: Uri? = null,
    val backgroundColor: Long = 0xFF000000L,
)

/**
 * 预设的 logo 资源。运行时和导出时都从 app assets 直接读取。
 * assetPath 是相对 `app/src/main/assets/` 的路径。
 */
enum class LogoPreset(
    val token: String,
    val title: String,
    val assetPath: String,
) {
    Arknights("arknights", "明日方舟", "material_editor/logo/arknights.png"),
    Starrail("starrail", "崩坏：星穹铁道", "material_editor/logo/starrail.png"),
}

/**
 * 预设的干员职业图标（50x50）。
 */
enum class OperatorClassPreset(
    val token: String,
    val title: String,
    val assetPath: String,
) {
    Vanguard("vanguard", "先锋", "material_editor/class_icons/vanguard.png"),
    Guard("guard", "近卫", "material_editor/class_icons/guard.png"),
    Defender("defender", "重装", "material_editor/class_icons/defender.png"),
    Sniper("sniper", "狙击", "material_editor/class_icons/sniper.png"),
    Caster("caster", "术师", "material_editor/class_icons/caster.png"),
    Medic("medic", "医疗", "material_editor/class_icons/medic.png"),
    Supporter("supporter", "辅助", "material_editor/class_icons/supporter.png"),
    Specialist("specialist", "特种", "material_editor/class_icons/specialist.png"),
}

sealed class OverlayConfig {
    abstract val type: OverlayType

    data object None : OverlayConfig() {
        override val type: OverlayType = OverlayType.None
    }

    data class Image(
        val appearTimeMs: Long = 500L,
        // duration = 叠加图片从屏幕底部向上移动进入图层所用的时长
        val durationMs: Long = 500L,
        val imageUri: Uri? = null,
    ) : OverlayConfig() {
        override val type: OverlayType = OverlayType.Image
    }

    data class Profile(
        override val type: OverlayType,
        val appearTimeMs: Long = 500L,
        val text: Map<String, String> = emptyMap(),
        val images: Map<String, Uri> = emptyMap(),
        val color: Long = type.accent,
        val rating: Int = 0,
        val opaquePanel: Boolean = false,
    ) : OverlayConfig() {
        init {
            require(type.fields.isNotEmpty())
        }

        val fullImage get() = type == OverlayType.BlueArchive && "image" in images
        val imageKeys get() = if (fullImage) setOf("image") else type.marks.keys.intersect(images.keys)
    }

    data class Arknights(
        val appearTimeMs: Long = 500L,
        val operatorName: String = "OPERATOR",
        val operatorCode: String = "ARKNIGHT - UNK0",
        val barcodeText: String = "OPERATOR - ARKNIGHTS",
        val auxText: String = "Operator of Rhodes Island\nUndefined/Rhodes Island\n Hypergryph",
        val staffText: String = "STAFF",
        val color: Long = 0xFFFF0000L,
        val logoPreset: LogoPreset = LogoPreset.Arknights,
        val operatorClassPreset: OperatorClassPreset = OperatorClassPreset.Vanguard,
        val customLogo: Uri? = null,
        val customClassIcon: Uri? = null,
        /**
         * 左上 RHODES 区域的自定义文字（旋转 90°，72px Bebas Bold）。
         * 非空时替代默认的 top_left_rhodes.png 图案；写入 JSON 字段 `top_left_rhodes`。
         */
        val topLeftRhodesText: String = "",
        /**
         * 右上 BAR 自定义文字（旋转 90°，10px Bebas Bold）。
         * 空格分两段：前段 faux-bold，后段 regular；写入 JSON 字段 `top_right_bar_text`。
         */
        val topRightBarText: String = "",
    ) : OverlayConfig() {
        override val type: OverlayType = OverlayType.Arknights
    }
}

data class MaterialCropRect(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

enum class MaterialResolution(
    val width: Int,
    val height: Int,
    val screenName: String,
    val label: String,
) {
    R360(360, 640, "360x640", "360p"),
    R720(720, 1280, "720x1280", "720p");
}

object MaterialCropCalculator {
    private const val TARGET_ASPECT = 9f / 16f
    private const val MIN_CROP_SCALE = 0.25f

    fun calculate(
        sourceWidth: Int,
        sourceHeight: Int,
        scale: Float,
        xFraction: Float,
        yFraction: Float
    ): MaterialCropRect {
        require(sourceWidth > 0 && sourceHeight > 0) {
            "视频尺寸无效"
        }

        val sourceAspect = sourceWidth.toFloat() / sourceHeight.toFloat()
        val (maxCropWidth, maxCropHeight) = if (sourceAspect > TARGET_ASPECT) {
            sourceHeight * TARGET_ASPECT to sourceHeight.toFloat()
        } else {
            sourceWidth.toFloat() to sourceWidth / TARGET_ASPECT
        }

        val boundedScale = scale.coerceIn(MIN_CROP_SCALE, 1f)
        val cropWidth = maxCropWidth * boundedScale
        val cropHeight = maxCropHeight * boundedScale
        val maxLeft = (sourceWidth - cropWidth).coerceAtLeast(0f)
        val maxTop = (sourceHeight - cropHeight).coerceAtLeast(0f)

        return MaterialCropRect(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            left = maxLeft * xFraction.coerceIn(0f, 1f),
            top = maxTop * yFraction.coerceIn(0f, 1f),
            width = cropWidth,
            height = cropHeight
        )
    }
}
