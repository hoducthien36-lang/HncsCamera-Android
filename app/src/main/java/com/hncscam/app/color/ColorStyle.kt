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
            contrast = 1.40, skew = +0.05, preserveHue = 0.40,
            attenRgb = doubleArrayOf(0.11, 0.08, 0.16),
            rotDegRgb = doubleArrayOf(+2.0, -0.6, -1.6),
            purityRecovery = 0.92
        )
    ),
    LEICA_CLASSIC(
        id = 1,
        displayName = "徕卡经典",
        subtitle = "徕卡经典 · 深邃扎实暗部、浓郁砖红与德系微暗角",
        dayAssetPath = "profiles/leica_classic_day.hsv3d",
        tungAssetPath = "profiles/leica_classic_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.56, skew = -0.06, preserveHue = 0.28,
            attenRgb = doubleArrayOf(0.10, 0.08, 0.15),
            rotDegRgb = doubleArrayOf(+1.6, -0.5, -1.4),
            purityRecovery = 0.94,
            vignette = 0.20f,
            grain = 0.005f,
            shadowTintRgb = floatArrayOf(-0.005f, 0.001f, 0.007f),
            highlightTintRgb = floatArrayOf(0.005f, 0.002f, -0.003f)
        )
    ),
    CANON_PORTRAIT(
        id = 2,
        displayName = "佳能人像",
        subtitle = "佳能人像 · 粉润通透肤色与明快立体光影",
        dayAssetPath = "profiles/canon_portrait_day.hsv3d",
        tungAssetPath = "profiles/canon_portrait_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.34, skew = +0.12, preserveHue = 0.48,
            attenRgb = doubleArrayOf(0.10, 0.08, 0.15),
            rotDegRgb = doubleArrayOf(+2.2, -0.7, -1.4),
            purityRecovery = 0.93,
            highlightTintRgb = floatArrayOf(0.004f, 0.001f, 0.002f)
        )
    ),
    NIKON_LANDSCAPE(
        id = 3,
        displayName = "尼康风光",
        subtitle = "尼康风光 · 高通透反差与清澈蓝青层次",
        dayAssetPath = "profiles/nikon_landscape_day.hsv3d",
        tungAssetPath = "profiles/nikon_landscape_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.36, skew = +0.03, preserveHue = 0.44,
            attenRgb = doubleArrayOf(0.11, 0.09, 0.17),
            rotDegRgb = doubleArrayOf(+1.8, -0.6, -1.8),
            purityRecovery = 0.92
        )
    ),
    SONY_FL_FILM(
        id = 4,
        displayName = "索尼 FL",
        subtitle = "索尼 FL · 克制青灰电影感与细腻胶片颗粒",
        dayAssetPath = "profiles/sony_fl_day.hsv3d",
        tungAssetPath = "profiles/sony_fl_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.48, skew = -0.03, preserveHue = 0.34,
            attenRgb = doubleArrayOf(0.11, 0.09, 0.16),
            rotDegRgb = doubleArrayOf(+1.5, -0.8, -1.6),
            purityRecovery = 0.85,
            vignette = 0.10f,
            grain = 0.009f,
            shadowTintRgb = floatArrayOf(-0.006f, 0.002f, 0.006f),
            highlightTintRgb = floatArrayOf(0.004f, 0.002f, -0.002f)
        )
    )
}
