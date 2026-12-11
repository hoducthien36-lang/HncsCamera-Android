package com.hncscam.app.color

enum class ColorStyle(
    val id: Int,
    val displayName: String,
    val subtitle: String,
    val dayAssetPath: String,
    val tungAssetPath: String,
    val useHasselbladRgb: Boolean,
    val sigmoid: SigmoidParams
) {
    HASSELBLAD_HNCS(
        id = 0,
        displayName = "哈苏 HNCS",
        subtitle = "哈苏 HNCS · 双光源自适应 LUT + 实测 Hasselblad RGB 色域",
        dayAssetPath = "profiles/hasselblad_hncs_day.hsv3d",
        tungAssetPath = "profiles/hasselblad_hncs_tung.hsv3d",
        useHasselbladRgb = true,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.30, skew = +0.08, preserveHue = 0.35,
            attenRgb = doubleArrayOf(0.14, 0.11, 0.22),
            rotDegRgb = doubleArrayOf(+2.2, -0.8, -1.8),
            purityRecovery = 0.78
        )
    ),
    LEICA_CLASSIC(
        id = 1,
        displayName = "徕卡经典",
        subtitle = "徕卡经典 · 双光源浓郁砖红、油润暗部与光学微暗角",
        dayAssetPath = "profiles/leica_classic_day.hsv3d",
        tungAssetPath = "profiles/leica_classic_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.50, skew = -0.08, preserveHue = 0.22,
            attenRgb = doubleArrayOf(0.12, 0.10, 0.20),
            rotDegRgb = doubleArrayOf(+1.8, -0.6, -1.5),
            purityRecovery = 0.84,
            vignette = 0.22f,
            grain = 0.007f,
            shadowTintRgb = floatArrayOf(-0.006f, 0.001f, 0.009f),
            highlightTintRgb = floatArrayOf(0.006f, 0.003f, -0.004f)
        )
    ),
    CANON_PORTRAIT(
        id = 2,
        displayName = "佳能人像",
        subtitle = "佳能人像 · 室内外粉润通透肤色与明快过渡",
        dayAssetPath = "profiles/canon_portrait_day.hsv3d",
        tungAssetPath = "profiles/canon_portrait_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.24, skew = +0.15, preserveHue = 0.45,
            attenRgb = doubleArrayOf(0.13, 0.10, 0.20),
            rotDegRgb = doubleArrayOf(+2.4, -0.8, -1.6),
            purityRecovery = 0.82,
            highlightTintRgb = floatArrayOf(0.005f, 0.001f, 0.002f)
        )
    ),
    NIKON_LANDSCAPE(
        id = 3,
        displayName = "尼康风光",
        subtitle = "尼康风光 · 高宽容度长肩部与清澈蓝青天空",
        dayAssetPath = "profiles/nikon_landscape_day.hsv3d",
        tungAssetPath = "profiles/nikon_landscape_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.24, skew = +0.04, preserveHue = 0.40,
            attenRgb = doubleArrayOf(0.15, 0.12, 0.23),
            rotDegRgb = doubleArrayOf(+2.0, -0.8, -2.0),
            purityRecovery = 0.80
        )
    ),
    SONY_FL_FILM(
        id = 4,
        displayName = "索尼 FL",
        subtitle = "索尼 FL · 低饱和青灰电影感与细腻胶片颗粒",
        dayAssetPath = "profiles/sony_fl_day.hsv3d",
        tungAssetPath = "profiles/sony_fl_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.44, skew = -0.04, preserveHue = 0.30,
            attenRgb = doubleArrayOf(0.14, 0.11, 0.22),
            rotDegRgb = doubleArrayOf(+1.6, -1.0, -1.8),
            purityRecovery = 0.70,
            vignette = 0.12f,
            grain = 0.012f,
            shadowTintRgb = floatArrayOf(-0.008f, 0.003f, 0.008f),
            highlightTintRgb = floatArrayOf(0.004f, 0.002f, -0.002f)
        )
    )
}
