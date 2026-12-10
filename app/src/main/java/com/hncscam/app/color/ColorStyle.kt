package com.hncscam.app.color

enum class ColorStyle(
    val id: Int,
    val displayName: String,
    val subtitle: String,
    val assetPath: String,
    val sigmoid: SigmoidParams
) {
    HASSELBLAD_HNCS(
        id = 0,
        displayName = "哈苏 HNCS",
        subtitle = "哈苏 HNCS · 3D ProPhoto 色度表 + Sigmoid 柔顺高光",
        assetPath = "profiles/hasselblad_hncs.hsv3d",
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.36, skew = +0.06, preserveHue = 0.35,
            attenRgb = doubleArrayOf(0.14, 0.11, 0.22),
            rotDegRgb = doubleArrayOf(+2.2, -0.8, -1.8),
            purityRecovery = 0.76
        )
    ),
    LEICA_CLASSIC(
        id = 1,
        displayName = "徕卡经典",
        subtitle = "徕卡经典 · 深沉暗部、浓郁砖红与光学暗角",
        assetPath = "profiles/leica_classic.hsv3d",
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.62, skew = -0.14, preserveHue = 0.22,
            attenRgb = doubleArrayOf(0.12, 0.10, 0.20),
            rotDegRgb = doubleArrayOf(+1.8, -0.6, -1.5),
            purityRecovery = 0.82,
            vignette = 0.24f,
            grain = 0.008f,
            shadowTintRgb = floatArrayOf(-0.006f, 0.001f, 0.009f),
            highlightTintRgb = floatArrayOf(0.005f, 0.002f, -0.004f)
        )
    ),
    CANON_PORTRAIT(
        id = 2,
        displayName = "佳能人像",
        subtitle = "佳能人像 · 粉润通透肤色与明亮柔和过渡",
        assetPath = "profiles/canon_portrait.hsv3d",
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.30, skew = +0.12, preserveHue = 0.45,
            attenRgb = doubleArrayOf(0.13, 0.10, 0.20),
            rotDegRgb = doubleArrayOf(+2.4, -0.8, -1.6),
            purityRecovery = 0.80,
            highlightTintRgb = floatArrayOf(0.004f, 0.001f, 0.001f)
        )
    ),
    NIKON_LANDSCAPE(
        id = 3,
        displayName = "尼康风光",
        subtitle = "尼康风光 · 高宽容度长肩部与清澈蓝青天空",
        assetPath = "profiles/nikon_landscape.hsv3d",
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.28, skew = +0.02, preserveHue = 0.40,
            attenRgb = doubleArrayOf(0.15, 0.12, 0.23),
            rotDegRgb = doubleArrayOf(+2.0, -0.8, -2.0),
            purityRecovery = 0.78
        )
    ),
    SONY_FL_FILM(
        id = 4,
        displayName = "索尼 FL",
        subtitle = "索尼 FL · 低饱和电影青调与细腻胶片颗粒",
        assetPath = "profiles/sony_fl.hsv3d",
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.50, skew = -0.07, preserveHue = 0.30,
            attenRgb = doubleArrayOf(0.14, 0.11, 0.22),
            rotDegRgb = doubleArrayOf(+1.6, -1.0, -1.8),
            purityRecovery = 0.68,
            vignette = 0.12f,
            grain = 0.013f,
            shadowTintRgb = floatArrayOf(-0.008f, 0.003f, 0.007f),
            highlightTintRgb = floatArrayOf(0.003f, 0.002f, -0.002f)
        )
    )
}
