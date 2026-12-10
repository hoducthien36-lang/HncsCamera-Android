package com.hncscam.app.color

enum class ColorStyle(
    val id: Int,
    val displayName: String,
    val subtitle: String
) {
    HASSELBLAD_HNCS(0, "哈苏 HNCS", "哈苏 HNCS · 自然肤色与柔顺高光滚降"),
    LEICA_CLASSIC(1, "徕卡经典", "徕卡经典 · 深沉暗部、浓郁红与微暗角"),
    CANON_PORTRAIT(2, "佳能人像", "佳能人像 · 白里透粉与暖润通透肤色"),
    NIKON_LANDSCAPE(3, "尼康风光", "尼康风光 · 高宽容度与清澈蓝绿层次"),
    SONY_FL_FILM(4, "索尼 FL", "索尼 FL · 低饱和青调胶片质感")
}
