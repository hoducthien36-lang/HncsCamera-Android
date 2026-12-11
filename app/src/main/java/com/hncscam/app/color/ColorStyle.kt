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
        subtitle = "哈苏 HNCS · 饱满通透中画幅真实色彩与扎实黑位",
        dayAssetPath = "profiles/hasselblad_hncs_day.hsv3d",
        tungAssetPath = "profiles/hasselblad_hncs_tung.hsv3d",
        useHasselbladRgb = true,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.44, skew = +0.05, preserveHue = 0.45,
            attenRgb = doubleArrayOf(0.08, 0.06, 0.12),
            rotDegRgb = doubleArrayOf(+1.5, -0.5, -1.2),
            purityRecovery = 0.96,
            vibrance = 0.34f,
            saturation = 1.12f,
            exposureGainMul = 1.04f
        )
    ),
    LEICA_CLASSIC(
        id = 1,
        displayName = "徕卡经典",
        subtitle = "徕卡经典 · 深邃高反差、浓烈砖红琥珀与德系微暗角",
        dayAssetPath = "profiles/leica_classic_day.hsv3d",
        tungAssetPath = "profiles/leica_classic_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.64, skew = -0.09, preserveHue = 0.25,
            attenRgb = doubleArrayOf(0.08, 0.06, 0.11),
            rotDegRgb = doubleArrayOf(+1.2, -0.4, -1.0),
            purityRecovery = 0.97,
            vignette = 0.26f,
            grain = 0.005f,
            shadowTintRgb = floatArrayOf(-0.010f, 0.002f, 0.014f),
            highlightTintRgb = floatArrayOf(0.012f, 0.005f, -0.007f),
            vibrance = 0.28f,
            saturation = 1.12f,
            exposureGainMul = 0.95f
        )
    ),
    CANON_PORTRAIT(
        id = 2,
        displayName = "佳能人像",
        subtitle = "佳能人像 · 明快通透粉润肤色与柔美中灰光影",
        dayAssetPath = "profiles/canon_portrait_day.hsv3d",
        tungAssetPath = "profiles/canon_portrait_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.32, skew = +0.16, preserveHue = 0.52,
            attenRgb = doubleArrayOf(0.08, 0.06, 0.11),
            rotDegRgb = doubleArrayOf(+2.0, -0.5, -1.0),
            purityRecovery = 0.96,
            shadowTintRgb = floatArrayOf(0.004f, -0.002f, 0.004f),
            highlightTintRgb = floatArrayOf(0.012f, 0.002f, 0.006f),
            vibrance = 0.30f,
            saturation = 1.09f,
            exposureGainMul = 1.14f
        )
    ),
    NIKON_LANDSCAPE(
        id = 3,
        displayName = "尼康风光",
        subtitle = "尼康风光 · 高鲜活锐丽色彩与清澈蓝青层次",
        dayAssetPath = "profiles/nikon_landscape_day.hsv3d",
        tungAssetPath = "profiles/nikon_landscape_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.46, skew = +0.02, preserveHue = 0.48,
            attenRgb = doubleArrayOf(0.07, 0.05, 0.11),
            rotDegRgb = doubleArrayOf(+1.2, -0.5, -1.4),
            purityRecovery = 0.98,
            shadowTintRgb = floatArrayOf(-0.004f, 0.002f, 0.006f),
            highlightTintRgb = floatArrayOf(0.004f, 0.004f, 0.000f),
            vibrance = 0.44f,
            saturation = 1.18f,
            exposureGainMul = 1.04f
        )
    ),
    SONY_FL_FILM(
        id = 4,
        displayName = "索尼 FL",
        subtitle = "索尼 FL · 电影感青橙冷暗暖高光与细腻胶片微粒",
        dayAssetPath = "profiles/sony_fl_day.hsv3d",
        tungAssetPath = "profiles/sony_fl_tung.hsv3d",
        useHasselbladRgb = false,
        sigmoid = DarktableSigmoid.solve(
            contrast = 1.54, skew = -0.05, preserveHue = 0.32,
            attenRgb = doubleArrayOf(0.09, 0.07, 0.13),
            rotDegRgb = doubleArrayOf(+1.5, -0.8, -1.5),
            purityRecovery = 0.92,
            vignette = 0.16f,
            grain = 0.010f,
            shadowTintRgb = floatArrayOf(-0.018f, 0.010f, 0.016f),
            highlightTintRgb = floatArrayOf(0.016f, 0.008f, -0.010f),
            vibrance = 0.16f,
            saturation = 0.98f,
            exposureGainMul = 0.98f
        )
    )
}
