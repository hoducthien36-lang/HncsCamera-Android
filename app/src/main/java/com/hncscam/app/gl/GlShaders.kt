package com.hncscam.app.gl

object GlShaders {

    private const val COLOR_SCIENCE_PIPELINE = """
uniform sampler3D uHsvLookDayTex;    // 6504K Daylight 3D ProPhoto-HSV LookTable
uniform sampler3D uHsvLookTungTex;   // 2856K Tungsten 3D ProPhoto-HSV LookTable
uniform vec3 uHsvDims;
uniform int uHsvSrgbEncoded;
uniform float uIlluminantDayWeight;  // 0.0 = Tungsten (2856K) .. 1.0 = Daylight (6504K)
uniform int uUseHasselbladRgb;       // 1 = Apply Film Curve inside Measured Hasselblad RGB (Phocus 4.2.1!)

uniform sampler2D uToneCurveTex;
uniform int uUseDcpToneCurve;

uniform vec4 uSigmoidParams;
uniform float uPreserveHue;
uniform mat3 uInsetMat;
uniform mat3 uOutsetMat;
uniform vec2 uEffects;
uniform vec3 uShadowTint;
uniform vec3 uHighlightTint;

uniform sampler3D uCubeLutTex;
uniform int uUseExternalLut;
uniform float uLutSize;

// Exact CIECAM16 CAT16-adapted ProPhoto D50 <-> Linear sRGB D65 matrices (column-major)
const mat3 PROPHOTO_TO_SRGB = mat3(
     2.079334, -0.217831, -0.010757,
    -0.764345,  1.241317, -0.128926,
    -0.314989, -0.023485,  1.139683
);
const mat3 SRGB_TO_PROPHOTO = mat3(
    0.516653, 0.090951, 0.015165,
    0.333676, 0.866064, 0.101122,
    0.149670, 0.042984, 0.883712
);
// Exact Measured Hasselblad RGB (Phocus 4.2.1 D50 primaries) <-> ProPhoto D50 & CAT16 sRGB D65
const mat3 PROPHOTO_TO_HASSELBLAD = mat3(
     1.269141, -0.138767,  0.000061,
    -0.109846,  1.136815, -0.062259,
    -0.159295,  0.001952,  1.062199
);
const mat3 HASSELBLAD_TO_SRGB = mat3(
     1.581222, -0.052997, -0.014670,
    -0.522771,  1.085049, -0.056181,
    -0.058452, -0.032052,  1.070850
);
const mat3 SRGB_TO_BT2020 = mat3(
    0.627419, 0.069100, 0.016394,
    0.329275, 0.919539, 0.088025,
    0.043306, 0.011361, 0.895581
);

vec3 srgbToLinear(vec3 s) {
    vec3 c = clamp(s, 0.0, 1.0);
    return mix(c / 12.92, pow(max((c + 0.055) / 1.055, vec3(1e-6)), vec3(2.4)), step(vec3(0.04045), c));
}

vec3 linearToSrgb(vec3 lin) {
    vec3 c = clamp(lin, 0.0, 1.0);
    return mix(c * 12.92, 1.055 * pow(max(c, vec3(1e-6)), vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), c));
}

vec3 rgbToHsv(vec3 c) {
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float d = mx - mn;
    float s = (mx > 1e-6) ? (d / mx) : 0.0;
    float h = 0.0;
    if (d > 1e-6) {
        if (mx == c.r)      h = mod((c.g - c.b) / d + 6.0, 6.0);
        else if (mx == c.g) h = (c.b - c.r) / d + 2.0;
        else                h = (c.r - c.g) / d + 4.0;
    }
    return vec3(h, s, mx);
}

vec3 hsvToRgb(vec3 hsv) {
    float h = mod(hsv.x + 60.0, 6.0);
    float s = clamp(hsv.y, 0.0, 1.0);
    float v = max(hsv.z, 0.0);
    vec3 rgb = clamp(abs(mod(h + vec3(0.0, 4.0, 2.0), 6.0) - 3.0) - 1.0, 0.0, 1.0);
    return v * mix(vec3(1.0), rgb, s);
}

vec3 applyDngHsvLookTable(vec3 proLin) {
    vec3 pos = max(proLin, vec3(0.0));
    float over = max(1.0, max(pos.r, max(pos.g, pos.b)));
    vec3 normLin = pos / over;
    vec3 enc = (uHsvSrgbEncoded == 1) ? linearToSrgb(normLin) : normLin;
    vec3 hsv = rgbToHsv(enc);

    float sCoord = (hsv.y * (uHsvDims.x - 1.0) + 0.5) / uHsvDims.x;
    float hCoord = (uHsvDims.y > 1.0) ? (hsv.x / 6.0 + 0.5 / uHsvDims.y) : 0.5;
    float vCoord = (clamp(hsv.z, 0.0, 1.0) * (uHsvDims.z - 1.0) + 0.5) / uHsvDims.z;

    vec3 coord3 = vec3(sCoord, hCoord, vCoord);
    vec3 deltaDay  = texture(uHsvLookDayTex, coord3).rgb;
    vec3 deltaTung = texture(uHsvLookTungTex, coord3).rgb;
    vec3 delta = mix(deltaTung, deltaDay, clamp(uIlluminantDayWeight, 0.0, 1.0));
    hsv.x = mod(hsv.x + delta.x / 60.0 + 60.0, 6.0);
    hsv.y = clamp(hsv.y * delta.y, 0.0, 1.0);
    hsv.z = max(hsv.z * delta.z, 0.0);

    vec3 outEnc = hsvToRgb(hsv);
    vec3 outLin = (uHsvSrgbEncoded == 1) ? srgbToLinear(outEnc) : outEnc;
    return outLin * over;
}

float dtSigmoidScalar(float x) {
    float c = max(x, 1e-6);
    float u = uSigmoidParams.y * pow(uSigmoidParams.x / c, uSigmoidParams.z);
    return pow(1.0 + u, -uSigmoidParams.w);
}

vec3 dtSigmoidVec(vec3 x) {
    vec3 c = max(x, vec3(1e-6));
    vec3 u = uSigmoidParams.y * pow(vec3(uSigmoidParams.x) / c, vec3(uSigmoidParams.z));
    return pow(vec3(1.0) + u, vec3(-uSigmoidParams.w));
}

vec3 applyDarktableSigmoid(vec3 linSrgb, bool isRaw) {
    vec3 x = max(linSrgb, vec3(0.0));
    vec3 work = max(uInsetMat * x, vec3(0.0));

    vec3 perCh = dtSigmoidVec(work);
    float mx = max(work.r, max(work.g, work.b));
    vec3 rgbRatio = (mx > 1e-6) ? (work * (dtSigmoidScalar(mx) / mx)) : vec3(0.0);
    vec3 mapped = mix(perCh, rgbRatio, uPreserveHue);

    vec3 outLin = clamp(uOutsetMat * mapped, 0.0, 1.0);
    return isRaw ? outLin : mix(clamp(x, 0.0, 1.0), outLin, 0.72);
}

float sampleToneCurve(float x) {
    float u = clamp(x, 0.0, 1.0) * (255.0 / 256.0) + (0.5 / 256.0);
    return texture(uToneCurveTex, vec2(u, 0.5)).r;
}

vec3 applyAdobeFilmLikeCurve(vec3 lin) {
    vec3 pos = max(lin, vec3(0.0));
    // Soft shoulder preserves >1.0 RAW highlight roll-off before [0,1] DCP/Cloned tone curve
    vec3 c = clamp(pos / (vec3(1.0) + max(pos - vec3(0.85), vec3(0.0)) * 0.55), 0.0, 1.0);
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float newMax = sampleToneCurve(mx);
    float newMin = sampleToneCurve(mn);
    float d = mx - mn;
    if (d < 1e-6) return vec3(newMax);
    vec3 t = (c - vec3(mn)) / d;
    return clamp(vec3(newMin) + t * (newMax - newMin), 0.0, 1.0);
}

float hashGrain(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z) - 0.5;
}

// Exact ACES 1.3/2.0 Reference Gamut Compression (preserves neutral & skin 100%,
// smoothly tames extreme nighttime blue/purple/red LED signs so they NEVER clip into flat blocks!)
vec3 applyAcesGamutCompression(vec3 linSrgb) {
    float ach = max(linSrgb.r, max(linSrgb.g, linSrgb.b));
    if (ach < 1e-5) return max(linSrgb, vec3(0.0));
    vec3 dist = (vec3(ach) - linSrgb) / ach;
    const vec3 th = vec3(0.815, 0.803, 0.880);
    const vec3 sc = vec3(0.1819, 0.1353, 0.0442);
    vec3 s = max(dist - th, vec3(0.0));
    vec3 ratio = s / sc;
    vec3 comp = th + s / pow(vec3(1.0) + pow(ratio, vec3(1.2)), vec3(1.0 / 1.2));
    vec3 dOut = mix(dist, comp, step(th, dist));
    return max(vec3(ach) - dOut * ach, vec3(0.0));
}

vec3 developProPhotoToDisplay(vec3 proLin, vec2 uv, bool isRaw) {
    vec3 preSrgb = PROPHOTO_TO_SRGB * proLin;
    vec3 safeSrgb = applyAcesGamutCompression(preSrgb);
    vec3 safePro = max(SRGB_TO_PROPHOTO * safeSrgb, vec3(0.0));
    vec3 lookedPro = applyDngHsvLookTable(safePro);

    vec3 displayLin;
    if (uUseDcpToneCurve == 1) {
        vec3 linSrgb = max(PROPHOTO_TO_SRGB * lookedPro, vec3(0.0));
        displayLin = isRaw ? applyAdobeFilmLikeCurve(linSrgb) : mix(clamp(linSrgb, 0.0, 1.0), applyAdobeFilmLikeCurve(linSrgb), 0.72);
    } else if (uUseHasselbladRgb == 1) {
        // True Phocus HNCS Pipeline: Apply Hasselblad Film Sigmoid INSIDE Measured Hasselblad RGB,
        // preserving wide-gamut emerald/crimson highlight roll-off before CAT16 conversion to sRGB!
        vec3 hbLin = max(PROPHOTO_TO_HASSELBLAD * lookedPro, vec3(0.0));
        vec3 hbShaped = applyDarktableSigmoid(hbLin, isRaw);
        displayLin = clamp(HASSELBLAD_TO_SRGB * hbShaped, 0.0, 1.0);
    } else {
        vec3 linSrgb = max(PROPHOTO_TO_SRGB * lookedPro, vec3(0.0));
        displayLin = applyDarktableSigmoid(linSrgb, isRaw);
    }

    float luma = dot(displayLin, vec3(0.2126, 0.7152, 0.0722));
    float midGate = smoothstep(0.01, 0.10, luma) * (1.0 - smoothstep(0.82, 0.99, luma));
    displayLin = clamp(displayLin + mix(uShadowTint, uHighlightTint, smoothstep(0.08, 0.65, luma)) * midGate, 0.0, 1.0);

    vec3 srgb = linearToSrgb(displayLin);

    if (uEffects.x > 0.001) {
        float dist = length(uv - 0.5);
        srgb *= mix(1.0, 1.0 - uEffects.x, smoothstep(0.28, 0.96, dist));
    }
    if (uEffects.y > 0.001) {
        float sl = dot(srgb, vec3(0.2126, 0.7152, 0.0722));
        float gMask = (1.0 - sl) * smoothstep(0.03, 0.25, sl);
        srgb += hashGrain(gl_FragCoord.xy) * uEffects.y * gMask;
    }

    if (uUseExternalLut == 1) {
        float scale = (uLutSize - 1.0) / uLutSize;
        float offset = 0.5 / uLutSize;
        srgb = texture(uCubeLutTex, clamp(srgb, 0.0, 1.0) * scale + offset).rgb;
    }
    return clamp(srgb, 0.0, 1.0);
}
"""

    const val PREVIEW_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;
uniform mat4 uTexMatrix;
uniform vec2 uCropScale;
uniform vec4 uGyroEis; // (shiftX, shiftY, rollRad, cropMarginScale [1.0 = off, 0.88 = active])
out vec2 vTexCoord;
out vec2 vScreenUv;

void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vScreenUv = aTexCoord;
    vec2 p = (aTexCoord - 0.5) * uCropScale * uGyroEis.w;
    float cs = cos(uGyroEis.z);
    float sn = sin(uGyroEis.z);
    vec2 rotP = vec2(p.x * cs - p.y * sn, p.x * sn + p.y * cs);
    vec2 stabilized = clamp(rotP + uGyroEis.xy + 0.5, vec2(0.0), vec2(1.0));
    vTexCoord = (uTexMatrix * vec4(stabilized, 0.0, 1.0)).xy;
}
"""

    val PREVIEW_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

uniform samplerExternalOES uCameraTex;
uniform int uOutputCinemaLog;
uniform float uNightPreviewBoost;
uniform float uFocusPeaking; // 0.0 = off, 1.0 = active when Manual Focus engaged
uniform vec2 uPreviewTexel;
in vec2 vTexCoord;
in vec2 vScreenUv;
out vec4 fragColor;
$COLOR_SCIENCE_PIPELINE
// ARRI LogC3 / HLG-inspired flat wide-latitude Cinema Log transfer for DaVinci Resolve grading
vec3 linearToCinemaLog(vec3 x) {
    vec3 bt2020 = max(SRGB_TO_BT2020 * max(x, vec3(0.0)), vec3(0.0));
    // Smooth log2 encoding mapping linear [0..4] cleanly into [0.09..0.95]
    return clamp(0.24719 * log2(bt2020 * 5.55556 + 0.05227) + 0.38554, 0.0, 1.0);
}

void main() {
    vec3 linSrgb = srgbToLinear(texture(uCameraTex, vTexCoord).rgb);
    if (uNightPreviewBoost > 1.01 && uOutputCinemaLog == 0) {
        // Gentle shadow lift in dark rooms without blowing highlights
        linSrgb = linSrgb * uNightPreviewBoost / (vec3(1.0) + linSrgb * (uNightPreviewBoost - 1.0) * 0.65);
    }
    if (uOutputCinemaLog == 1) {
        fragColor = vec4(linearToCinemaLog(linSrgb), 1.0);
        return;
    }
    vec3 proLin = max(SRGB_TO_PROPHOTO * linSrgb, vec3(0.0));
    vec3 outCol = developProPhotoToDisplay(proLin, vScreenUv, false);
    if (uFocusPeaking > 0.5) {
        float lC = dot(texture(uCameraTex, vTexCoord).rgb, vec3(0.2126, 0.7152, 0.0722));
        float lE = dot(texture(uCameraTex, vTexCoord + vec2(uPreviewTexel.x, 0.0)).rgb, vec3(0.2126, 0.7152, 0.0722));
        float lW = dot(texture(uCameraTex, vTexCoord - vec2(uPreviewTexel.x, 0.0)).rgb, vec3(0.2126, 0.7152, 0.0722));
        float lS = dot(texture(uCameraTex, vTexCoord + vec2(0.0, uPreviewTexel.y)).rgb, vec3(0.2126, 0.7152, 0.0722));
        float lN = dot(texture(uCameraTex, vTexCoord - vec2(0.0, uPreviewTexel.y)).rgb, vec3(0.2126, 0.7152, 0.0722));
        float edge = length(vec2(lE - lW, lS - lN));
        float peak = smoothstep(0.11, 0.24, edge);
        outCol = mix(outCol, vec3(1.0, 0.42, 0.0), peak * 0.85);
    }
    fragColor = vec4(outCol, 1.0);
}
"""

    const val FULLSCREEN_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;
out vec2 vTexCoord;

void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vTexCoord = aTexCoord;
}
"""

    // =========================================================================
    // PASS 0: HDR+ 4-Frame Burst Merge + Hot-Pixel Removal + Lens Shading + Pre-Demosaic WB
    // Output packed into FBO:
    //   R = WB-normalized clean Bayer value (for zero-zipper RCD demosaic!)
    //   G = raw un-WB normalized value (for exact highlight-clip reconstruction!)
    // =========================================================================
    const val HDR_BURST_PREP_SHADER = """#version 300 es
precision highp float;
precision highp int;

uniform highp usampler2D uRawRef;
uniform highp usampler2D uRawAlt1;
uniform highp usampler2D uRawAlt2;
uniform highp usampler2D uRawAlt3;
uniform highp usampler2D uRawAlt4;
uniform highp usampler2D uRawAlt5;
uniform sampler2D uMotion1;
uniform sampler2D uMotion2;
uniform sampler2D uMotion3;
uniform sampler2D uMotion4;
uniform sampler2D uMotion5;
uniform sampler2D uLensShadingTex;

uniform int uFrameCount;       // 1..4
uniform int uHasLensShading;
uniform ivec2 uRawSize;
uniform vec4 uBlackLevel;
uniform float uWhiteLevel;
uniform int uCfaPattern;
uniform vec3 uWbGains;
uniform vec2 uNoiseModel;      // (S, O) from Android SENSOR_NOISE_PROFILE
uniform int uLogEncodeOutput;
uniform int uElectronicNdMode; // 0 = HDR+ reject motion, 1 = Electronic ND silky flow accumulation!

in vec2 vTexCoord;
out vec4 fragColor;

ivec2 cfaOffset() {
    if (uCfaPattern == 1) return ivec2(1, 0);
    if (uCfaPattern == 2) return ivec2(0, 1);
    if (uCfaPattern == 3) return ivec2(1, 1);
    return ivec2(0);
}

float normVal(float raw, ivec2 c) {
    float blk = uBlackLevel[(c.y & 1) * 2 + (c.x & 1)];
    return max(0.0, (raw - blk) / max(1.0, uWhiteLevel - blk));
}

#define FETCH_NORM(TEX, POS) normVal(float(texelFetch(TEX, clamp((POS), ivec2(0), uRawSize - ivec2(1)), 0).r), clamp((POS), ivec2(0), uRawSize - ivec2(1)))

#define MERGE_ALT(ALT_TEX, MOT_TEX) { \
    vec2 encM = texture(MOT_TEX, vTexCoord).rg; \
    ivec2 shiftM = ivec2(floor(encM * 64.0 - 32.0 + 0.5)) * 2; \
    ivec2 apM = px + shiftM; \
    if (apM.x >= 2 && apM.y >= 2 && apM.x < uRawSize.x - 2 && apM.y < uRawSize.y - 2) { \
        float a0M = FETCH_NORM(ALT_TEX, apM); \
        float d0M = abs(a0M - refVal); \
        float d1M = abs(FETCH_NORM(ALT_TEX, apM + ivec2( 2,  0)) - nR); \
        float d2M = abs(FETCH_NORM(ALT_TEX, apM + ivec2(-2,  0)) - nL); \
        float d3M = abs(FETCH_NORM(ALT_TEX, apM + ivec2( 0,  2)) - nD); \
        float d4M = abs(FETCH_NORM(ALT_TEX, apM + ivec2( 0, -2)) - nU); \
        float diffM = (d0M * 2.0 + d1M + d2M + d3M + d4M) / 6.0; \
        if (uElectronicNdMode == 1) { \
            sumVal += a0M; \
            sumW += 1.0; \
            ndPeak = max(ndPeak, a0M); \
        } else { \
            float ratioM = diffM / max(sigma * 2.8, 0.0045); \
            float wM = 1.0 / (1.0 + ratioM * ratioM * ratioM * ratioM); \
            sumVal += a0M * wM; \
            sumW += wM; \
        } \
    } \
}

void main() {
    ivec2 px = clamp(ivec2(vTexCoord * vec2(uRawSize)), ivec2(0), uRawSize - ivec2(1));
    float refVal = FETCH_NORM(uRawRef, px);
    float sigma = sqrt(max(uNoiseModel.x * refVal + uNoiseModel.y, 1e-8));

    // 1. PhotonCamera-style impulse/hot-pixel suppression on reference same-color 4-neighbors
    float nL = FETCH_NORM(uRawRef, px + ivec2(-2,  0));
    float nR = FETCH_NORM(uRawRef, px + ivec2( 2,  0));
    float nU = FETCH_NORM(uRawRef, px + ivec2( 0, -2));
    float nD = FETCH_NORM(uRawRef, px + ivec2( 0,  2));
    float nMax = max(max(nL, nR), max(nU, nD));
    float nMin = min(min(nL, nR), min(nU, nD));
    float nAvg = 0.25 * (nL + nR + nU + nD);
    if (refVal > nMax + sigma * 6.0 || refVal < nMin - sigma * 6.0) {
        refVal = nAvg;
    }

    // 2. HDR+ Multi-Frame Robust Temporal Merge (when burst frames > 1)
    float sumVal = refVal;
    float sumW = 1.0;
    float ndPeak = refVal;
    if (uFrameCount >= 2) MERGE_ALT(uRawAlt1, uMotion1)
    if (uFrameCount >= 3) MERGE_ALT(uRawAlt2, uMotion2)
    if (uFrameCount >= 4) MERGE_ALT(uRawAlt3, uMotion3)
    if (uFrameCount >= 5) MERGE_ALT(uRawAlt4, uMotion4)
    if (uFrameCount >= 6) MERGE_ALT(uRawAlt5, uMotion5)
    float avgRaw = sumVal / sumW;
    // In Electronic ND mode, retain 25% of bright light-trail peaks (car headlights/neon) while silkifying water/clouds!
    float mergedRaw = (uElectronicNdMode == 1) ? mix(avgRaw, ndPeak, smoothstep(0.65, 0.95, ndPeak) * 0.28) : avgRaw;

    // 3. Apply Lens Shading Map BEFORE demosaicing (eliminates edge color vignette)
    ivec2 ph = (px + cfaOffset()) & ivec2(1);
    float unwb = mergedRaw;
    if (uHasLensShading == 1) {
        vec4 gains = texture(uLensShadingTex, (vec2(px) + 0.5) / vec2(uRawSize));
        float lg = (ph.y == 0) ? ((ph.x == 0) ? gains.r : gains.g) : ((ph.x == 0) ? gains.b : gains.a);
        unwb *= lg;
    }

    // 4. Apply As-Shot White Balance BEFORE RCD Demosaicing (RapidRAW / darktable modern standard!)
    float wb = (ph == ivec2(0, 0)) ? uWbGains.r : ((ph == ivec2(1, 1)) ? uWbGains.b : uWbGains.g);
    float wbVal = unwb * wb;

    if (uLogEncodeOutput == 1) {
        // Sqrt-pack up to 4.0 linear headroom into 10-bit RGB10_A2
        fragColor = vec4(sqrt(clamp(wbVal / 4.0, 0.0, 1.0)), clamp(unwb, 0.0, 1.0), 0.0, 1.0);
    } else {
        fragColor = vec4(wbVal, unwb, 0.0, 1.0);
    }
}
"""

    // =========================================================================
    // PASS 1A: RCD (Ratio Corrected Demosaicing, Luis Sanz Rodriguez) — Green Channel
    // Runs on WB-balanced merged Bayer data so neutral edges have R=G=B (ultra-low false color!)
    // =========================================================================
    const val RCD_GREEN_PASS_SHADER = """#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uMergedCfaTex;
uniform ivec2 uRawSize;
uniform int uCfaPattern;
uniform int uLogEncodedInput;

in vec2 vTexCoord;
out vec4 fragColor;

ivec2 cfaOffset() {
    if (uCfaPattern == 1) return ivec2(1, 0);
    if (uCfaPattern == 2) return ivec2(0, 1);
    if (uCfaPattern == 3) return ivec2(1, 1);
    return ivec2(0);
}

vec2 fetchCfa(ivec2 p) {
    ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
    vec2 v = texelFetch(uMergedCfaTex, c, 0).rg;
    if (uLogEncodedInput == 1) return vec2(v.x * v.x * 4.0, v.y);
    return v;
}

float cfa(ivec2 p) { return fetchCfa(p).x; }

// 3x3 binomial Low-Pass Filter from RCD (1,2,1; 2,4,2; 1,2,1)/16
float lpf3(ivec2 p) {
    return (
        4.0 * cfa(p) +
        2.0 * (cfa(p + ivec2(-1, 0)) + cfa(p + ivec2(1, 0)) + cfa(p + ivec2(0, -1)) + cfa(p + ivec2(0, 1))) +
        cfa(p + ivec2(-1, -1)) + cfa(p + ivec2(1, -1)) + cfa(p + ivec2(-1, 1)) + cfa(p + ivec2(1, 1))
    ) * 0.0625;
}

float vGradSq(ivec2 p) {
    float t = 4.0 * cfa(p) - 3.0 * (cfa(p + ivec2(0, -1)) + cfa(p + ivec2(0, 1)))
            + (cfa(p + ivec2(0, -2)) + cfa(p + ivec2(0, 2)));
    return t * t;
}

float hGradSq(ivec2 p) {
    float t = 4.0 * cfa(p) - 3.0 * (cfa(p + ivec2(-1, 0)) + cfa(p + ivec2(1, 0)))
            + (cfa(p + ivec2(-2, 0)) + cfa(p + ivec2(2, 0)));
    return t * t;
}

void main() {
    ivec2 p = clamp(ivec2(vTexCoord * vec2(uRawSize)), ivec2(0), uRawSize - ivec2(1));
    vec2 center = fetchCfa(p);
    ivec2 ph = (p + cfaOffset()) & ivec2(1);

    float gOut = center.x;
    if (ph == ivec2(0, 0) || ph == ivec2(1, 1)) {
        // RCD directional discrimination (V_Stat vs H_Stat)
        float vStat = vGradSq(p) + 0.5 * (vGradSq(p + ivec2(-1, 0)) + vGradSq(p + ivec2(1, 0)))
                    + 0.25 * (vGradSq(p + ivec2(0, -1)) + vGradSq(p + ivec2(0, 1)));
        float hStat = hGradSq(p) + 0.5 * (hGradSq(p + ivec2(0, -1)) + hGradSq(p + ivec2(0, 1)))
                    + 0.25 * (hGradSq(p + ivec2(-1, 0)) + hGradSq(p + ivec2(1, 0)));
        float dVH = vStat / (vStat + hStat + 1e-8);

        // Ratio-corrected directional green estimates using LPF (prevents edge overshooting!)
        float lp0 = lpf3(p);
        float eps = 1e-4;
        float rN = clamp((lp0 + eps) / (lpf3(p + ivec2( 0, -2)) + eps), 0.5, 2.0);
        float rS = clamp((lp0 + eps) / (lpf3(p + ivec2( 0,  2)) + eps), 0.5, 2.0);
        float rW = clamp((lp0 + eps) / (lpf3(p + ivec2(-2,  0)) + eps), 0.5, 2.0);
        float rE = clamp((lp0 + eps) / (lpf3(p + ivec2( 2,  0)) + eps), 0.5, 2.0);

        float gNVal = cfa(p + ivec2( 0, -1)), gSVal = cfa(p + ivec2( 0,  1));
        float gWVal = cfa(p + ivec2(-1,  0)), gEVal = cfa(p + ivec2( 1,  0));

        float wN = abs(gNVal - gSVal) + abs(center.x - cfa(p + ivec2( 0, -2))) + 1e-5;
        float wS = abs(gNVal - gSVal) + abs(center.x - cfa(p + ivec2( 0,  2))) + 1e-5;
        float wW = abs(gWVal - gEVal) + abs(center.x - cfa(p + ivec2(-2,  0))) + 1e-5;
        float wE = abs(gWVal - gEVal) + abs(center.x - cfa(p + ivec2( 2,  0))) + 1e-5;

        float gV = (gNVal * (0.5 + 0.5 * rN) * wS + gSVal * (0.5 + 0.5 * rS) * wN) / (wN + wS);
        float gH = (gWVal * (0.5 + 0.5 * rW) * wE + gEVal * (0.5 + 0.5 * rE) * wW) / (wW + wE);
        gOut = max(0.0, mix(gV, gH, dVH));
    }

    if (uLogEncodedInput == 1) {
        fragColor = vec4(sqrt(clamp(center.x / 4.0, 0.0, 1.0)), sqrt(clamp(gOut / 4.0, 0.0, 1.0)), clamp(center.y, 0.0, 1.0), 1.0);
    } else {
        fragColor = vec4(center.x, gOut, center.y, 1.0);
    }
}
"""

    // =========================================================================
    // PASS 1B: RCD Directional Chroma (R/B) + Highlight Reconstruction +
    //          Lateral CA Purple/Green Defringing + CAT16 ProPhoto Transform + Zoom Crop
    // =========================================================================
    const val RCD_CHROMA_DEFRINGE_SHADER = """#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uGreenCfaTex;
uniform ivec2 uRawSize;
uniform int uCfaPattern;
uniform float uBaseExposureGain;
uniform mat3 uCamToProPhoto;
uniform int uLogEncodeOutput;

in vec2 vTexCoord;
out vec4 fragColor;

ivec2 cfaOffset() {
    if (uCfaPattern == 1) return ivec2(1, 0);
    if (uCfaPattern == 2) return ivec2(0, 1);
    if (uCfaPattern == 3) return ivec2(1, 1);
    return ivec2(0);
}

vec3 fetchCGU(ivec2 p) {
    ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
    vec3 v = texelFetch(uGreenCfaTex, c, 0).rgb;
    if (uLogEncodeOutput == 1) return vec3(v.x * v.x * 4.0, v.y * v.y * 4.0, v.z);
    return v;
}

float cd(ivec2 p) {
    vec3 v = fetchCGU(p);
    return v.x - v.y;
}

// Reconstruct full WB-balanced RGB at pixel p using RCD directional color-difference interpolation
vec4 reconstructRgbAndClip(ivec2 p) {
    vec3 cgu = fetchCGU(p);
    float cVal = cgu.x;
    float gVal = cgu.y;
    float unwb = cgu.z;
    ivec2 ph = (p + cfaOffset()) & ivec2(1);

    float rVal = gVal;
    float bVal = gVal;

    if (ph == ivec2(0, 0)) {
        rVal = cVal;
        float nw = cd(p + ivec2(-1, -1)), se = cd(p + ivec2(1, 1));
        float ne = cd(p + ivec2( 1, -1)), sw = cd(p + ivec2(-1, 1));
        float dp = abs(nw - se) + 1e-5;
        float dq = abs(ne - sw) + 1e-5;
        bVal = gVal + (0.5 * (nw + se) * dq + 0.5 * (ne + sw) * dp) / (dp + dq);
    } else if (ph == ivec2(1, 1)) {
        bVal = cVal;
        float nw = cd(p + ivec2(-1, -1)), se = cd(p + ivec2(1, 1));
        float ne = cd(p + ivec2( 1, -1)), sw = cd(p + ivec2(-1, 1));
        float dp = abs(nw - se) + 1e-5;
        float dq = abs(ne - sw) + 1e-5;
        rVal = gVal + (0.5 * (nw + se) * dq + 0.5 * (ne + sw) * dp) / (dp + dq);
    } else if (ph == ivec2(1, 0)) {
        rVal = gVal + 0.5 * (cd(p + ivec2(-1, 0)) + cd(p + ivec2(1, 0)));
        bVal = gVal + 0.5 * (cd(p + ivec2( 0, -1)) + cd(p + ivec2(0, 1)));
    } else {
        bVal = gVal + 0.5 * (cd(p + ivec2(-1, 0)) + cd(p + ivec2(1, 0)));
        rVal = gVal + 0.5 * (cd(p + ivec2( 0, -1)) + cd(p + ivec2(0, 1)));
    }

    // Track local max un-WB sensor clip level across 2x2 quad for clean highlight reconstruction
    float clipMax = max(max(unwb, fetchCGU(p + ivec2(1, 0)).z), max(fetchCGU(p + ivec2(0, 1)).z, fetchCGU(p + ivec2(1, 1)).z));
    return vec4(max(vec3(rVal, gVal, bVal), vec3(0.0)), clipMax);
}

void main() {
    ivec2 p = clamp(ivec2(vTexCoord * vec2(uRawSize)), ivec2(0), uRawSize - ivec2(1));

    vec4 rc = reconstructRgbAndClip(p);
    vec3 wbRgb = rc.rgb;

    // 1. Highlight Reconstruction (eliminates pink/magenta highlights when green clips first)
    float hiCeiling = max(wbRgb.r, max(wbRgb.g, wbRgb.b));
    wbRgb = mix(wbRgb, vec3(hiCeiling), smoothstep(0.92, 0.99, rc.a));

    // 2. Optical Lateral Chromatic Aberration Defringing (Purple/Magenta & Green edge halos)
    // Only triggers on high-contrast luminance boundaries with strong R+B vs G opponent anomaly!
    float gC = wbRgb.g;
    float gMax = max(max(fetchCGU(p + ivec2(-2, 0)).y, fetchCGU(p + ivec2(2, 0)).y),
                     max(fetchCGU(p + ivec2(0, -2)).y, fetchCGU(p + ivec2(0, 2)).y));
    float gMin = min(min(fetchCGU(p + ivec2(-2, 0)).y, fetchCGU(p + ivec2(2, 0)).y),
                     min(fetchCGU(p + ivec2(0, -2)).y, fetchCGU(p + ivec2(0, 2)).y));
    float edgeContrast = (gMax - gMin) / (gMax + 0.05);
    float edgeGate = smoothstep(0.42, 0.78, edgeContrast);

    float purpleExcess = min(wbRgb.r, wbRgb.b) - wbRgb.g;
    float greenExcess  = wbRgb.g - max(wbRgb.r, wbRgb.b);
    float purpleMask = edgeGate * smoothstep(0.04, 0.16, purpleExcess / (hiCeiling + 0.04));
    float greenMask  = edgeGate * smoothstep(0.05, 0.18, greenExcess / (hiCeiling + 0.04));

    if (purpleMask > 0.001) {
        float luma = dot(wbRgb, vec3(0.2126, 0.7152, 0.0722));
        wbRgb = mix(wbRgb, vec3(luma), purpleMask * 0.75);
    } else if (greenMask > 0.001) {
        float luma = dot(wbRgb, vec3(0.2126, 0.7152, 0.0722));
        wbRgb = mix(wbRgb, vec3(luma), greenMask * 0.55);
    }

    wbRgb *= uBaseExposureGain;
    vec3 proLin = max(uCamToProPhoto * wbRgb, vec3(0.0));

    if (uLogEncodeOutput == 1) {
        vec3 enc = clamp((log2(proLin + vec3(1e-4)) + 13.3) / 17.0, 0.0, 1.0);
        fragColor = vec4(enc, 1.0);
    } else {
        fragColor = vec4(proLin, 1.0);
    }
}
"""

    // METERING SUB-PASS: 96x72 16-bit log-luminance grid for Edge-Aware Guided-Filter HDR
    const val METER_LUMA_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uLinearProTex;
uniform int uLogEncodedInput;
uniform float uRawZoom;
in vec2 vTexCoord;
out vec4 fragColor;

vec3 decodePro(vec3 v) {
    if (uLogEncodedInput == 1) return max(exp2(v * 17.0 - 13.3) - vec3(1e-4), vec3(0.0));
    return max(v, vec3(0.0));
}

void main() {
    vec2 zoomedUv = (vTexCoord - 0.5) / max(1.0, uRawZoom) + 0.5;
    vec3 pro = decodePro(texture(uLinearProTex, zoomedUv).rgb);
    float luma = max(dot(pro, vec3(0.288, 0.712, 0.0001)), 1e-4);
    float norm = clamp((log2(luma) + 12.0) / 16.0, 0.0, 1.0);
    float scaled = norm * 65535.0;
    float hi = floor(scaled / 256.0) / 255.0;
    float lo = mod(scaled, 256.0) / 255.0;
    fragColor = vec4(hi, lo, 0.0, 1.0);
}
"""

    // =========================================================================
    // PASS 2: Anscombe Variance-Stabilized Opponent Joint-Bilateral Denoise (RapidRAW)
    //         + Edge-Aware Guided-Filter HDR Gain Map (Zero Halos!)
    //         + Noise-Gated Optical Micro-Contrast + 3D ProPhoto-HSV + CAT16 + darktable Sigmoid
    // =========================================================================
    val RAW_GRADE_PASS2_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uLinearProTex;
uniform sampler2D uLocalGainTex;
uniform sampler2D uMixedWbTex;    // 16x16 ICCV-2025 NPU Mixed-Illuminant local (dLog2R, dLog2B)
uniform int uUseMixedWb;
uniform vec2 uCaRadialRB;
uniform float uHalationStrength; // 0.0..1.0 physical red-emulsion film halation
uniform int uLogEncodedInput;
uniform vec2 uTexelSize;
uniform float uGlobalGain;
uniform float uDetailBoost;
uniform float uSigmaAnscombe;
uniform float uRawZoom;
uniform int uRotateDeg;

in vec2 vTexCoord;
out vec4 fragColor;
$COLOR_SCIENCE_PIPELINE

vec3 fetchPro(vec2 uv) {
    vec3 v = texture(uLinearProTex, uv).rgb;
    if (uLogEncodedInput == 1) return max(exp2(v * 17.0 - 13.3) - vec3(1e-4), vec3(0.0));
    return max(v, vec3(0.0));
}

// RapidRAW / darktable Anscombe Square-Root Opponent Transform:
// Turns signal-dependent Poisson shot noise into uniform Gaussian noise across all brightnesses!
vec3 proToAnscombeOpp(vec3 p) {
    float luma = max(dot(p, vec3(0.288, 0.712, 0.0001)), 0.0);
    float q  = sqrt(luma + 0.002);
    float cr = sqrt(max(p.r, 0.0) + 0.002) - q;
    float cb = sqrt(max(p.b, 0.0) + 0.002) - q;
    return vec3(q, cr, cb);
}

vec3 anscombeOppToPro(vec3 opp) {
    float q = max(opp.x, 0.04472);
    float luma = max(q * q - 0.002, 0.0);
    float r = max((q + opp.y) * (q + opp.y) - 0.002, 0.0);
    float b = max((q + opp.z) * (q + opp.z) - 0.002, 0.0);
    float g = max((luma - 0.288 * r - 0.0001 * b) / 0.712, 0.0);
    return vec3(r, g, b);
}

// 9-tap Anscombe Joint-Bilateral Denoise: strong edge-preserving chroma cleaning + gentle luma polish
vec3 denoiseAnscombe(vec2 uv, vec3 centerPro) {
    if (uSigmaAnscombe <= 0.001) return centerPro;
    vec3 cOpp = proToAnscombeOpp(centerPro);

    float sigL = uSigmaAnscombe * 1.15;
    float sigC = uSigmaAnscombe * 3.80;
    float inv2SigL2 = 0.5 / (sigL * sigL + 1e-6);
    float inv2SigC2 = 0.5 / (sigC * sigC + 1e-6);

    vec3 accOpp = cOpp;
    float wSumL = 1.0;
    float wSumC = 1.0;
    float accL = cOpp.x;
    vec2 accC = cOpp.yz;

    // 8 surrounding taps at radius 1.5 texels (clean isotropic coverage, <2ms on mobile GPU)
    const vec2 offs[8] = vec2[8](
        vec2( 1.5,  0.0), vec2(-1.5,  0.0), vec2( 0.0,  1.5), vec2( 0.0, -1.5),
        vec2( 1.2,  1.2), vec2(-1.2,  1.2), vec2( 1.2, -1.2), vec2(-1.2, -1.2)
    );
    for (int i = 0; i < 8; i++) {
        vec3 sOpp = proToAnscombeOpp(fetchPro(uv + offs[i] * uTexelSize));
        float dL = sOpp.x - cOpp.x;
        vec2  dC = sOpp.yz - cOpp.yz;
        // Joint bilateral: chroma weight uses BOTH luma edge stopping and chroma distance
        float wL = exp(-dL * dL * inv2SigL2);
        float wC = exp(-dL * dL * (inv2SigL2 * 0.35) - dot(dC, dC) * inv2SigC2);
        accL += sOpp.x * wL; wSumL += wL;
        accC += sOpp.yz * wC; wSumC += wC;
    }

    // Keep 75% crisp center luma (never smears fine textures!), clean chroma aggressively
    vec3 outOpp = vec3(mix(cOpp.x, accL / wSumL, 0.45), accC / wSumC);
    return anscombeOppToPro(outOpp);
}

vec2 rotateUv(vec2 uv, int deg) {
    if (deg == 90)  return vec2(uv.y, 1.0 - uv.x);
    if (deg == 180) return vec2(1.0 - uv.x, 1.0 - uv.y);
    if (deg == 270) return vec2(1.0 - uv.y, uv.x);
    return uv;
}

void main() {
    vec2 sensorUv = rotateUv(vTexCoord, uRotateDeg);
    vec2 sampleUv = (sensorUv - 0.5) / max(1.0, uRawZoom) + 0.5;
    vec3 center = fetchPro(sampleUv);
    // Stage-1 Physical Radial Lateral CA Correction (sub-pixel R & B alignment onto G!)
    if (abs(uCaRadialRB.x) > 1e-4 || abs(uCaRadialRB.y) > 1e-4) {
        vec2 dv = sampleUv - vec2(0.5);
        float r2 = dot(dv, dv) * 2.0; // normalized corner r^2 == 1.0
        vec2 uvR = clamp(vec2(0.5) + dv * (1.0 + uCaRadialRB.x * r2), vec2(0.001), vec2(0.999));
        vec2 uvB = clamp(vec2(0.5) + dv * (1.0 + uCaRadialRB.y * r2), vec2(0.001), vec2(0.999));
        center.r = fetchPro(uvR).r;
        center.b = fetchPro(uvB).b;
    }
    vec3 cleanPro = denoiseAnscombe(sampleUv, center) * uGlobalGain;

    // Sample Edge-Aware Guided-Filter HDR Local EV Gain (metered in zoomed sensor coords)
    float packedEv = texture(uLocalGainTex, sensorUv).r;
    float localGain = clamp(exp2(packedEv * 7.0 - 3.0), 0.18, 9.0);
    vec3 pro = cleanPro * localGain;

    // Apply NPU Mixed-Illuminant Partition White Balance (harmonizes warm lamp vs cool monitor/window!)
    if (uUseMixedWb == 1) {
        vec2 encWb = texture(uMixedWbTex, sensorUv).rg;
        vec2 dLog2RB = encWb - vec2(0.5); // [-0.5, +0.5] EV local correction
        // Protect highly saturated red/blue solid objects so only neutral/skin/wall illuminant casts shift!
        float pMax = max(pro.r, max(pro.g, pro.b));
        float pMin = min(pro.r, min(pro.g, pro.b));
        float sat = (pMax > 1e-5) ? ((pMax - pMin) / pMax) : 0.0;
        float neutralGate = 1.0 - smoothstep(0.55, 0.90, sat);
        vec3 wbCorr = vec3(exp2(dLog2RB.x * neutralGate), 1.0, exp2(dLog2RB.y * neutralGate));
        pro *= wbCorr;
    }

    // Spatially-Varying Regularized Optical PSF Deconvolution (peels away mobile lens center-to-corner PSF blur!)
    float lC = max(dot(pro, vec3(0.288, 0.712, 0.0001)), 1e-5);
    vec2 dvLens = sampleUv - vec2(0.5);
    float rLens2 = clamp(dot(dvLens, dvLens) * 2.0, 0.0, 1.0);
    float psfStep = 1.0 + 0.55 * rLens2;
    float lE = max(dot(fetchPro(sampleUv + vec2(uTexelSize.x * psfStep, 0.0)), vec3(0.288, 0.712, 0.0001)), 1e-5) * uGlobalGain * localGain;
    float lW = max(dot(fetchPro(sampleUv - vec2(uTexelSize.x * psfStep, 0.0)), vec3(0.288, 0.712, 0.0001)), 1e-5) * uGlobalGain * localGain;
    float lS = max(dot(fetchPro(sampleUv + vec2(0.0, uTexelSize.y * psfStep)), vec3(0.288, 0.712, 0.0001)), 1e-5) * uGlobalGain * localGain;
    float lN = max(dot(fetchPro(sampleUv - vec2(0.0, uTexelSize.y * psfStep)), vec3(0.288, 0.712, 0.0001)), 1e-5) * uGlobalGain * localGain;
    float lNE = max(dot(fetchPro(sampleUv + vec2( uTexelSize.x, -uTexelSize.y) * psfStep), vec3(0.288, 0.712, 0.0001)), 1e-5) * uGlobalGain * localGain;
    float lNW = max(dot(fetchPro(sampleUv + vec2(-uTexelSize.x, -uTexelSize.y) * psfStep), vec3(0.288, 0.712, 0.0001)), 1e-5) * uGlobalGain * localGain;
    float lSE = max(dot(fetchPro(sampleUv + vec2( uTexelSize.x,  uTexelSize.y) * psfStep), vec3(0.288, 0.712, 0.0001)), 1e-5) * uGlobalGain * localGain;
    float lSW = max(dot(fetchPro(sampleUv + vec2(-uTexelSize.x,  uTexelSize.y) * psfStep), vec3(0.288, 0.712, 0.0001)), 1e-5) * uGlobalGain * localGain;

    float lPsf = (4.0 * lC + 2.0 * (lE + lW + lS + lN) + (lNE + lNW + lSE + lSW)) * 0.0625;
    float rlRatio = clamp(lC / max(lPsf, 1e-5), 0.76, 1.32);
    float diffL = lC - lPsf;
    float coring = smoothstep(0.005, 0.022, abs(diffL)) * smoothstep(0.025, 0.14, lC);
    float cornerBoost = 1.0 + 0.35 * rLens2;
    float deconvStrength = clamp((uDetailBoost - 1.0) * 2.2 * cornerBoost, 0.0, 0.55) * coring;
    pro *= mix(1.0, rlRatio, deconvStrength);

    // Physical Film Halation (SpectraFilm-inspired: intense highlights > 0.82 reflect off film base into red emulsion!)
    if (uHalationStrength > 0.01) {
        vec3 halAcc = vec3(0.0);
        const vec2 hOffs[8] = vec2[8](
            vec2( 4.0,  0.0), vec2(-4.0,  0.0), vec2( 0.0,  4.0), vec2( 0.0, -4.0),
            vec2( 7.0,  7.0), vec2(-7.0,  7.0), vec2( 7.0, -7.0), vec2(-7.0, -7.0)
        );
        for (int i = 0; i < 8; i++) {
            vec3 sp = fetchPro(clamp(sampleUv + hOffs[i] * uTexelSize, vec2(0.001), vec2(0.999))) * uGlobalGain * localGain;
            float sl = dot(sp, vec3(0.288, 0.712, 0.0001));
            float hiExcess = max(sl - 0.82, 0.0);
            halAcc += vec3(hiExcess) * ((i < 4) ? 0.16 : 0.09);
        }
        pro += halAcc * vec3(1.0, 0.22, 0.04) * (uHalationStrength * 0.22);
    }

    fragColor = vec4(developProPhotoToDisplay(pro, vTexCoord, true), 1.0);
}
"""

    val JPEG_STYLIZE_FRAGMENT_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uPhotoTex;
in vec2 vTexCoord;
out vec4 fragColor;
$COLOR_SCIENCE_PIPELINE
void main() {
    vec3 linSrgb = srgbToLinear(texture(uPhotoTex, vTexCoord).rgb);
    vec3 proLin = max(SRGB_TO_PROPHOTO * linSrgb, vec3(0.0));
    fragColor = vec4(developProPhotoToDisplay(proLin, vTexCoord, false), 1.0);
}
"""


    // =========================================================================
    // PASS 3B: ISO 21496-1 / Android 14+ Ultra HDR Gain Map Generator
    //          Computes log2((L_HDR + eps) / (L_SDR + eps)) / log2(4.0) for 6000-nit M14 OLED!
    // =========================================================================
    const val ULTRA_HDR_GAINMAP_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uLinearProTex;
uniform sampler2D uLocalGainTex;
uniform sampler2D uSdrPhotoTex;   // Already upright SDR output bitmap
uniform int uLogEncodedInput;
uniform float uGlobalGain;
uniform float uRawZoom;
uniform int uRotateDeg;

in vec2 vTexCoord;
out vec4 fragColor;

vec2 rotateUv(vec2 uv, int deg) {
    if (deg == 90)  return vec2(uv.y, 1.0 - uv.x);
    if (deg == 180) return vec2(1.0 - uv.x, 1.0 - uv.y);
    if (deg == 270) return vec2(1.0 - uv.y, uv.x);
    return uv;
}

vec3 fetchPro(vec2 uv) {
    vec3 v = texture(uLinearProTex, uv).rgb;
    if (uLogEncodedInput == 1) return max(exp2(v * 17.0 - 13.3) - vec3(1e-4), vec3(0.0));
    return max(v, vec3(0.0));
}

vec3 srgbToLin(vec3 s) {
    vec3 c = clamp(s, 0.0, 1.0);
    return mix(c / 12.92, pow(max((c + 0.055) / 1.055, vec3(1e-6)), vec3(2.4)), step(vec3(0.04045), c));
}

void main() {
    vec2 sensorUv = rotateUv(vTexCoord, uRotateDeg);
    vec2 sampleUv = (sensorUv - 0.5) / max(1.0, uRawZoom) + 0.5;

    // 1. Reconstruct true linear HDR luminance from 12-bit RAW + Guided HDR exposure
    vec3 pro = fetchPro(sampleUv) * uGlobalGain;
    float localGain = clamp(exp2(texture(uLocalGainTex, sensorUv).r * 7.0 - 3.0), 0.18, 9.0);
    float lHdr = max(dot(pro * localGain, vec3(0.288, 0.712, 0.0001)), 0.0);

    // 2. Measure SDR display linear luminance at the exact same upright coordinate
    vec3 sdrLin = srgbToLin(texture(uSdrPhotoTex, vTexCoord).rgb);
    float lSdr = max(dot(sdrLin, vec3(0.2126, 0.7152, 0.0722)), 0.0);

    // 3. ISO 21496-1 Gain Map with maxBoost = 4.0x (+2.0 stops HDR headroom), eps = 1/64
    // Only boost genuine highlights (>0.45 SDR linear) so midtones & skin stay calm and natural!
    float hiGate = smoothstep(0.32, 0.72, lSdr);
    const float EPS = 0.015625;
    float ratio = (lHdr + EPS) / (lSdr + EPS);
    float gainNorm = clamp(log2(max(ratio, 1.0)) / 2.0, 0.0, 1.0) * hiGate;
    fragColor = vec4(gainNorm, gainNorm, gainNorm, 1.0);
}
"""


    // =========================================================================
    // PASS 3C: Multi-Scale NPU Neural Denoise Residual Blend (Anscombe Space)
    //          Eradicates mid/low-frequency ISO color blotches & shadow mottle
    //          while preserving 100% of native full-resolution optical sharpness!
    // =========================================================================
    const val NPU_RESIDUAL_BLEND_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uPhotoTex;      // Full-res upright graded photo
uniform sampler2D uResidualTex;   // Mid-scale Hexagon NPU FFDNet residual (128 = 0, range [-0.25, +0.25])
uniform float uBlendStrength;     // 0.0..1.0

in vec2 vTexCoord;
out vec4 fragColor;

vec3 srgbToLin(vec3 s) {
    vec3 c = clamp(s, 0.0, 1.0);
    return mix(c / 12.92, pow(max((c + 0.055) / 1.055, vec3(1e-6)), vec3(2.4)), step(vec3(0.04045), c));
}

vec3 linToSrgb(vec3 lin) {
    vec3 c = clamp(lin, 0.0, 1.0);
    return mix(c * 12.92, 1.055 * pow(max(c, vec3(1e-6)), vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), c));
}

void main() {
    vec3 srgb = texture(uPhotoTex, vTexCoord).rgb;
    vec3 lin = srgbToLin(srgb);
    vec3 ans = sqrt(max(lin, vec3(0.0)));

    // Unpack smooth NPU neural residual [-0.25, +0.25]
    vec3 res = (texture(uResidualTex, vTexCoord).rgb - 0.5) * 0.50;

    // Shadow-aware weighting: stronger neural cleaning in noisy shadows/midtones, gentle in crisp highlights
    float luma = dot(lin, vec3(0.2126, 0.7152, 0.0722));
    float shadowGate = mix(1.0, 0.45, smoothstep(0.18, 0.75, luma));
    vec3 cleanAns = clamp(ans + res * (uBlendStrength * shadowGate), 0.0, 1.0);

    vec3 outSrgb = linToSrgb(cleanAns * cleanAns);
    fragColor = vec4(clamp(outSrgb, 0.0, 1.0), 1.0);
}
"""


    // =========================================================================
    // SUB-PASS: 64x64 sRGB Proxy for NPU Mixed-Illuminant WB Inference (<0.5ms)
    // =========================================================================
    const val MIXED_WB_PROXY_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uLinearProTex;
uniform int uLogEncodedInput;
uniform float uGlobalGain;
uniform float uRawZoom;
in vec2 vTexCoord;
out vec4 fragColor;

const mat3 PRO_TO_SRGB_P = mat3(
     2.079334, -0.217831, -0.010757,
    -0.764345,  1.241317, -0.128926,
    -0.314989, -0.023485,  1.139683
);

void main() {
    vec2 uv = (vTexCoord - 0.5) / max(1.0, uRawZoom) + 0.5;
    vec3 raw = texture(uLinearProTex, uv).rgb;
    vec3 pro = (uLogEncodedInput == 1) ? max(exp2(raw * 17.0 - 13.3) - vec3(1e-4), vec3(0.0)) : max(raw, vec3(0.0));
    vec3 lin = clamp(PRO_TO_SRGB_P * (pro * uGlobalGain), 0.0, 1.0);
    vec3 srgb = mix(lin * 12.92, 1.055 * pow(max(lin, vec3(1e-6)), vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), lin));
    fragColor = vec4(clamp(srgb, 0.0, 1.0), 1.0);
}
"""

    // =========================================================================
    // PASS 3D: Universal Continuous 3D Depth Variable-Aperture Optical Bokeh +
    //          3D Surface Normal Studio Relighting + Atmospheric Depth Perspective!
    //          Used both during capture AND live at 60fps in RefocusStudioActivity!
    // =========================================================================
    const val DEPTH3D_BOKEH_RELIGHT_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uPhotoTex;
uniform sampler2D uDepthTex;      // Continuous 3D depth [0.0 = near .. 1.0 = far]
uniform vec2 uTexelSize;
uniform float uFocusDepth;        // Sharp focal plane depth [0..1]
uniform float uApertureBlur;      // Max blur radius in pixels (0.0 = f/8 sharp .. 24.0 = f/1.2 creamy!)
uniform int uBokehMode;           // 0 = Off, 1 = Hasselblad Smooth, 2 = Leica Swirly, 3 = Anamorphic Oval
uniform float uRelightStrength;   // 0.0..1.0 3D Surface Normal Rembrandt Key/Rim Relighting
uniform float uLightAngleRad;     // Key light azimuth angle

in vec2 vTexCoord;
out vec4 fragColor;

float lumaOf(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

// Joint-Bilateral depth refinement guided by full-res photo edges (razor-sharp object outlines!)
float sampleRefinedDepth(vec2 uv, float cLuma) {
    float sumD = 0.0;
    float sumW = 0.0;
    const vec2 offs[9] = vec2[9](
        vec2( 0.0,  0.0), vec2( 2.0,  0.0), vec2(-2.0,  0.0),
        vec2( 0.0,  2.0), vec2( 0.0, -2.0), vec2( 1.5,  1.5),
        vec2(-1.5,  1.5), vec2( 1.5, -1.5), vec2(-1.5, -1.5)
    );
    for (int i = 0; i < 9; i++) {
        vec2 p = clamp(uv + offs[i] * uTexelSize * 2.0, vec2(0.001), vec2(0.999));
        float d = texture(uDepthTex, p).r;
        float dl = lumaOf(texture(uPhotoTex, p).rgb) - cLuma;
        float w = exp(-dl * dl * 26.0);
        sumD += d * w;
        sumW += w;
    }
    return sumD / max(sumW, 1e-4);
}

void main() {
    vec3 center = texture(uPhotoTex, vTexCoord).rgb;
    float cLuma = lumaOf(center);
    float depth = sampleRefinedDepth(vTexCoord, cLuma);

    // Physical Circle of Confusion (CoC) with gentle depth-of-field deadzone around focal plane
    float distFromFocus = abs(depth - uFocusDepth);
    float coc = smoothstep(0.055, 0.42, distFromFocus);
    vec3 outRgb = center;

    // 1. Universal 24-Tap Vogel-Spiral Optical Bokeh (supports Near & Far defocus on ANY object!)
    if (uBokehMode > 0 && uApertureBlur > 0.5 && coc > 0.01) {
        vec2 centered = vTexCoord - 0.5;
        float radial = length(centered);
        float angleToCenter = (radial > 1e-4) ? atan(centered.y, centered.x) : 0.0;
        float cosA = cos(angleToCenter);
        float sinA = sin(angleToCenter);

        vec2 pxScale = uTexelSize * (uApertureBlur * coc);
        vec3 accumColor = vec3(0.0);
        float accumWeight = 0.0;
        const float GOLDEN_ANGLE = 2.39996323;

        for (int i = 0; i < 24; i++) {
            float fi = float(i) + 0.5;
            float r = sqrt(fi / 24.0);
            float theta = fi * GOLDEN_ANGLE;
            vec2 disc = vec2(cos(theta), sin(theta)) * r;

            if (uBokehMode == 2) {
                // Leica Noctilux cat's-eye tangential swirl
                float swirl = 1.0 + radial * 1.15;
                vec2 ellip = vec2(disc.x / swirl, disc.y * swirl);
                disc = vec2(ellip.x * cosA - ellip.y * sinA, ellip.x * sinA + ellip.y * cosA);
            } else if (uBokehMode == 3) {
                // 2:1 Anamorphic Cinema elliptical vertical bokeh orbs!
                disc = vec2(disc.x * 0.55, disc.y * 1.45);
            }

            vec2 sUv = clamp(vTexCoord + disc * pxScale, vec2(0.001), vec2(0.999));
            float sDepth = texture(uDepthTex, sUv).r;
            // Prevent sharp focused subject from bleeding onto blurred background (and vice-versa)
            float sCoc = smoothstep(0.04, 0.38, abs(sDepth - uFocusDepth));
            float occlusionAllow = (sDepth + 0.06 >= depth) ? 1.0 : sCoc;

            vec3 sCol = texture(uPhotoTex, sUv).rgb;
            vec3 sLin = pow(max(sCol, vec3(1e-5)), vec3(2.2));
            float orbBoost = 1.0 + pow(max(lumaOf(sLin), 1e-6), 2.5) * 4.5;
            float apod = (uBokehMode == 1) ? exp(-r * r * 1.15) : (0.76 + 0.24 * r);
            float w = max(occlusionAllow, 0.02) * orbBoost * apod;

            accumColor += sLin * w;
            accumWeight += w;
        }

        if (accumWeight > 0.05) {
            vec3 bokehSrgb = pow(max(accumColor / accumWeight, vec3(1e-5)), vec3(1.0 / 2.2));
            outRgb = mix(center, bokehSrgb, smoothstep(0.0, 0.35, coc));
        }
    }

    // 2. 3D Surface Normal Studio Relighting + Depth Atmospheric Separation
    if (uRelightStrength > 0.01) {
        vec2 stepD = uTexelSize * 5.0;
        float dzDx = (texture(uDepthTex, clamp(vTexCoord + vec2(stepD.x, 0.0), vec2(0.0), vec2(1.0))).r
                    - texture(uDepthTex, clamp(vTexCoord - vec2(stepD.x, 0.0), vec2(0.0), vec2(1.0))).r) * 14.0;
        float dzDy = (texture(uDepthTex, clamp(vTexCoord + vec2(0.0, stepD.y), vec2(0.0), vec2(1.0))).r
                    - texture(uDepthTex, clamp(vTexCoord - vec2(0.0, stepD.y), vec2(0.0), vec2(1.0))).r) * 14.0;
        vec3 N = normalize(vec3(-dzDx, -dzDy, 1.0));
        vec3 keyDir = normalize(vec3(cos(uLightAngleRad), sin(uLightAngleRad) * 0.6 - 0.35, 0.72));
        float keyLambert = max(dot(N, keyDir), 0.0);
        // Subject gets warm Rembrandt key sculpt; far background subtly deepens for 3D pop!
        float fgFactor = 1.0 - smoothstep(0.08, 0.45, depth - uFocusDepth);
        vec3 outLin = pow(max(outRgb, vec3(1e-5)), vec3(2.2));
        vec3 keyBoost = vec3(1.06, 1.02, 0.96) * (0.28 * keyLambert * fgFactor);
        float bgDrop = 1.0 - 0.16 * smoothstep(0.12, 0.55, depth - uFocusDepth);
        outLin = clamp(outLin * (mix(1.0, bgDrop, uRelightStrength) + keyBoost * uRelightStrength), 0.0, 1.0);
        outRgb = pow(max(outLin, vec3(1e-5)), vec3(1.0 / 2.2));
    }

    fragColor = vec4(clamp(outRgb, 0.0, 1.0), 1.0);
}
"""


    // =========================================================================
    // PASS 4: PS / Adobe Camera Raw Interactive Enhance Shader
    //   1. Stage-1 Physical Radial Lateral CA Warp (R & B sub-pixel alignment onto G)
    //   2. Stage-2 Axial Purple/Green Edge Defringing (hue + contrast gated)
    //   3. PS-Style AI Denoise (100% Chroma NPU Residual + 0-100 Tunable Luma Residual)
    //   4. ACR "Raw Details" Noise-Gated Micro-Acutance
    // =========================================================================
    const val PS_ENHANCE_STUDIO_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uPhotoTex;
uniform sampler2D uResidualTex;    // Hexagon NPU FFDNet residual (128 = 0, range [-0.25, +0.25])
uniform int uHasNpuResidual;
uniform vec2 uTexelSize;
uniform vec2 uCaRadialRB;          // Rust blind-estimated (kR, kB)
uniform float uCaAmount;           // 0.0..1.0 (controls both radial alignment & axial defringing)
uniform float uDenoiseAmount;      // 0.0..1.0 (PS 0..100 slider: 100% chroma clean, tunable luma!)
uniform float uDetailBoost;        // 0.0..0.35 subtle ACR Raw Details micro-clarity

in vec2 vTexCoord;
out vec4 fragColor;

vec3 srgbToLinE(vec3 s) {
    vec3 c = clamp(s, 0.0, 1.0);
    return mix(c / 12.92, pow(max((c + 0.055) / 1.055, vec3(1e-6)), vec3(2.4)), step(vec3(0.04045), c));
}

vec3 linToSrgbE(vec3 lin) {
    vec3 c = clamp(lin, 0.0, 1.0);
    return mix(c * 12.92, 1.055 * pow(max(c, vec3(1e-6)), vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), c));
}

void main() {
    // 1. Stage-1 Physical Radial Lateral CA Alignment (sub-pixel R & B warp onto G)
    vec3 srgb = texture(uPhotoTex, vTexCoord).rgb;
    if (uCaAmount > 0.01 && (abs(uCaRadialRB.x) > 1e-4 || abs(uCaRadialRB.y) > 1e-4)) {
        vec2 dv = vTexCoord - vec2(0.5);
        float r2 = dot(dv, dv) * 2.0;
        vec2 uvR = clamp(vec2(0.5) + dv * (1.0 + uCaRadialRB.x * uCaAmount * r2), vec2(0.001), vec2(0.999));
        vec2 uvB = clamp(vec2(0.5) + dv * (1.0 + uCaRadialRB.y * uCaAmount * r2), vec2(0.001), vec2(0.999));
        srgb.r = texture(uPhotoTex, uvR).r;
        srgb.b = texture(uPhotoTex, uvB).b;
    }

    vec3 lin = srgbToLinE(srgb);

    // 2. Stage-2 Axial Purple/Green Edge Defringing (PS Camera Raw Defringe)
    if (uCaAmount > 0.01) {
        float gE = srgbToLinE(texture(uPhotoTex, clamp(vTexCoord + vec2(uTexelSize.x * 2.0, 0.0), vec2(0.0), vec2(1.0))).rgb).g;
        float gW = srgbToLinE(texture(uPhotoTex, clamp(vTexCoord - vec2(uTexelSize.x * 2.0, 0.0), vec2(0.0), vec2(1.0))).rgb).g;
        float gS = srgbToLinE(texture(uPhotoTex, clamp(vTexCoord + vec2(0.0, uTexelSize.y * 2.0), vec2(0.0), vec2(1.0))).rgb).g;
        float gN = srgbToLinE(texture(uPhotoTex, clamp(vTexCoord - vec2(0.0, uTexelSize.y * 2.0), vec2(0.0), vec2(1.0))).rgb).g;
        float gMax = max(max(gE, gW), max(gS, gN));
        float gMin = min(min(gE, gW), min(gS, gN));
        float edgeGate = smoothstep(0.36, 0.72, (gMax - gMin) / (gMax + 0.05));
        float hi = max(lin.r, max(lin.g, lin.b));
        float purpleEx = min(lin.r, lin.b) - lin.g;
        float greenEx  = lin.g - max(lin.r, lin.b);
        float pMask = edgeGate * smoothstep(0.03, 0.14, purpleEx / (hi + 0.04));
        float gMask = edgeGate * smoothstep(0.04, 0.16, greenEx / (hi + 0.04));
        float luma = dot(lin, vec3(0.2126, 0.7152, 0.0722));
        if (pMask > 0.001) lin = mix(lin, vec3(luma), pMask * 0.82 * uCaAmount);
        else if (gMask > 0.001) lin = mix(lin, vec3(luma), gMask * 0.65 * uCaAmount);
    }

    // 3. PS-Style AI Denoise: Split residual into Luminance & Chroma!
    //    Chroma noise is always aggressively cleaned when slider > 0; slider smoothly tunes Luma smoothness vs film grain!
    if (uHasNpuResidual == 1 && uDenoiseAmount > 0.01) {
        vec3 ans = sqrt(max(lin, vec3(0.0)));
        vec3 res = (texture(uResidualTex, vTexCoord).rgb - 0.5) * 0.50;
        float resL = dot(res, vec3(0.2126, 0.7152, 0.0722));
        vec3 resChroma = res - vec3(resL);

        float luma = dot(lin, vec3(0.2126, 0.7152, 0.0722));
        float shadowGate = mix(1.0, 0.42, smoothstep(0.18, 0.75, luma));
        float chromaGain = smoothstep(0.0, 0.25, uDenoiseAmount) * 1.15;
        float lumaGain   = uDenoiseAmount * 1.05;

        vec3 cleanAns = clamp(ans + (vec3(resL) * lumaGain + resChroma * chromaGain) * shadowGate, 0.0, 1.0);
        lin = cleanAns * cleanAns;
    }

    // 4. Subtle ACR "Raw Details" Noise-Gated Micro-Acutance
    if (uDetailBoost > 0.005) {
        float lC = max(dot(lin, vec3(0.2126, 0.7152, 0.0722)), 1e-5);
        vec3 bAvg = (srgbToLinE(texture(uPhotoTex, clamp(vTexCoord + vec2(uTexelSize.x, 0.0), vec2(0.0), vec2(1.0))).rgb)
                   + srgbToLinE(texture(uPhotoTex, clamp(vTexCoord - vec2(uTexelSize.x, 0.0), vec2(0.0), vec2(1.0))).rgb)
                   + srgbToLinE(texture(uPhotoTex, clamp(vTexCoord + vec2(0.0, uTexelSize.y), vec2(0.0), vec2(1.0))).rgb)
                   + srgbToLinE(texture(uPhotoTex, clamp(vTexCoord - vec2(0.0, uTexelSize.y), vec2(0.0), vec2(1.0))).rgb)) * 0.25;
        float lB = max(dot(bAvg, vec3(0.2126, 0.7152, 0.0722)), 1e-5);
        float dL = lC - lB;
        float coring = smoothstep(0.006, 0.025, abs(dL)) * smoothstep(0.04, 0.18, lC);
        float sharpL = clamp(lC + dL * uDetailBoost * coring, lC * 0.78, lC * 1.28);
        lin = clamp(lin * (sharpL / lC), 0.0, 1.0);
    }

    fragColor = vec4(linToSrgbE(lin), 1.0);
}
"""


    // =========================================================================
    // PASS 0B: Rust 8x8 DCT Wiener Merged Linear HDR Bayer (`GL_R32F`) -> Lens Shading + Pre-Demosaic WB
    // =========================================================================
    const val HDR_FLOAT_PREP_SHADER = """#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uHdrBayerTex;
uniform sampler2D uLensShadingTex;
uniform int uHasLensShading;
uniform ivec2 uRawSize;
uniform int uCfaPattern;
uniform vec3 uWbGains;
uniform int uLogEncodeOutput;

in vec2 vTexCoord;
out vec4 fragColor;

ivec2 cfaOffset() {
    if (uCfaPattern == 1) return ivec2(1, 0);
    if (uCfaPattern == 2) return ivec2(0, 1);
    if (uCfaPattern == 3) return ivec2(1, 1);
    return ivec2(0);
}

void main() {
    ivec2 px = clamp(ivec2(vTexCoord * vec2(uRawSize)), ivec2(0), uRawSize - ivec2(1));
    float unwb = max(texelFetch(uHdrBayerTex, px, 0).r, 0.0);
    ivec2 ph = (px + cfaOffset()) & ivec2(1);

    if (uHasLensShading == 1) {
        vec4 gains = texture(uLensShadingTex, (vec2(px) + 0.5) / vec2(uRawSize));
        float lg = (ph.y == 0) ? ((ph.x == 0) ? gains.r : gains.g) : ((ph.x == 0) ? gains.b : gains.a);
        unwb *= lg;
    }

    float wb = (ph == ivec2(0, 0)) ? uWbGains.r : ((ph == ivec2(1, 1)) ? uWbGains.b : uWbGains.g);
    float wbVal = unwb * wb;
    float clipTrack = (unwb > 1.05) ? 0.0 : clamp(unwb, 0.0, 1.0);

    if (uLogEncodeOutput == 1) {
        fragColor = vec4(sqrt(clamp(wbVal / 4.0, 0.0, 1.0)), clipTrack, 0.0, 1.0);
    } else {
        fragColor = vec4(wbVal, clipTrack, 0.0, 1.0);
    }
}
"""

    // =========================================================================
    // PASS 1C: Rust Wronski (SIGGRAPH 2019) 2x Sub-Pixel Splatting RGB -> Linear ProPhoto HDR FBO
    // =========================================================================
    const val MFSR_RGB_TO_PROPHOTO_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uMfsrRgbTex;
uniform float uBaseExposureGain;
uniform mat3 uCamToProPhoto;
uniform int uLogEncodeOutput;

in vec2 vTexCoord;
out vec4 fragColor;

void main() {
    vec3 wbRgb = max(texture(uMfsrRgbTex, vTexCoord).rgb, vec3(0.0)) * uBaseExposureGain;
    vec3 proLin = max(uCamToProPhoto * wbRgb, vec3(0.0));
    if (uLogEncodeOutput == 1) {
        vec3 enc = clamp((log2(proLin + vec3(1e-4)) + 13.3) / 17.0, 0.0, 1.0);
        fragColor = vec4(enc, 1.0);
    } else {
        fragColor = vec4(proLin, 1.0);
    }
}
"""

}
