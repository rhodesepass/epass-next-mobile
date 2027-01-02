package cc.iccmc.epassnext.manager.model

enum class OverlayType(
    val token: String,
    val title: String,
    val accent: Long = 0xFFFFFFFFL,
    val labels: List<String> = emptyList(),
) {
    None("none", "无"),
    Image("image", "图片"),
    Arknights("arknights", "明日方舟"),
    BlueArchive("bluearchive", "蔚蓝档案", 0xFF72B3FCL),
    Endfield("endfield", "终末地", 0xFFFFDF16L),
    BangDream("bangdream", "BanG Dream!", 0xFFFF478CL, listOf("乐队", "乐器或分工", "演出编号", "舞台")),
    StarRail("starrail", "崩坏：星穹铁道", 0xFF83DBEAL, listOf("航线或阵营", "命途", "票号", "属性")),
    Manosaba("manosaba", "魔法少女的魔女审判", 0xFFB32649L, listOf("审判庭", "魔法", "档案编号", "印章短文")),
    Genshin("genshin", "原神", 0xFF93E5DBL, listOf("地区", "身份", "图鉴编号", "元素")),
    Zzz("zzz", "绝区零", 0xFFC4FF3DL, listOf("阵营", "定位", "录像带编号", "属性")),
    Wuwa("wuwa", "鸣潮", 0xFF7BF4F1L, listOf("组织", "职能", "频段编号", "属性")),
    Danganronpa("danganronpa_v3", "弹丸论破 V3", 0xFFFF2084L, listOf("班级", "才能", "学号", "状态"));

    val fields: Map<String, String>
        get() = when (this) {
            BlueArchive -> linkedMapOf(
                "family_reading" to "姓氏读音", "family_name" to "姓", "given_name" to "名",
                "english_name" to "英文名", "short_name" to "简称", "school" to "学校",
                "club" to "社团", "birthday" to "生日", "cv" to "声优",
            )
            Endfield -> linkedMapOf(
                "operator_name" to "干员名", "operator_code" to "副标题", "barcode_text" to "档案编号",
                "staff_text" to "台词", "aux_text" to "辅助说明",
            )
            else -> if (labels.isEmpty()) emptyMap() else linkedMapOf(
                "name" to "姓名", "alias" to "别名", "group" to labels[0], "role" to labels[1],
                "code" to labels[2], "tag" to labels[3], "quote" to "台词", "detail" to "补充说明",
            )
        }

    // 与 drm_app_neo 的 theme_image 和 fit_image 绘制框一致，避免设备再用最近邻缩小。
    fun markSize(key: String): Pair<Int, Int> = when (this) {
        BlueArchive -> when (key) {
            "club_logo" -> 224 to 116
            "school_logo" -> 160 to 132
            else -> 264 to 120
        }
        Endfield -> if (key == "logo") 160 to 68 else 98 to 98
        BangDream -> if (key == "logo") 172 to 88 else 64 to 52
        StarRail -> if (key == "logo") 112 to 52 else 64 to 64
        Manosaba -> if (key == "logo") 64 to 84 else 40 to 38
        Genshin -> if (key == "logo") 184 to 68 else 52 to 52
        Zzz -> if (key == "logo") 218 to 76 else 70 to 70
        Wuwa -> if (key == "logo") 168 to 86 else 64 to 64
        Danganronpa -> if (key == "logo") 164 to 96 else 76 to 76
        else -> error("该模板不使用资料徽标")
    }

    val marks: Map<String, String>
        get() = when (this) {
            BlueArchive -> mapOf("school_logo" to "校徽", "club_logo" to "社团徽标", "logo" to "作品标志")
            Endfield -> mapOf("operator_class_icon" to "职业图标", "logo" to "阵营标志")
            else -> mapOf("icon" to "图标", "logo" to "标志")
        }
}
