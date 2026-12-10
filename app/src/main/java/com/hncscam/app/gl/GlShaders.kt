package com.hncscam.app.gl

object GlShaders {

    private const val COLOR_SCIENCE_PIPELINE = """
uniform sampler3D uHsvLookTex;
uniform vec3 uHsvDims;
uniform int uHsvSrgbEncoded;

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

// Exact Bradford-adapted ProPhoto D50 <-> Linear sRGB D65 matrices (column-major)
const mat3 PROPHOTO_TO_SRGB = mat3(
     2.034085, -0.228810, -0.008570,
    -0.727347,  1.231727, -0.153292,
    -0.306738, -0.002917,  1.161862
);
const mat3 SRGB_TO_PROPHOTO = mat3(
    0.529317, 0.098368, 0.016879,
    0.330092, 0.873465, 0.117663,
    0.140591, 0.028167, 0.865458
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

// Adobe DNG 1.7 Spec: 3D ProPhoto-HSV LookTable / HueSatMap (HDR-headroom safe)
vec3 applyDngHsvLookTable(vec3 proLin) {
    vec3 pos = max(proLin, vec3(0.0));
    float over = max(1.0, max(pos.r, max(pos.g, pos.b)));
    vec3 normLin = pos / over;
    vec3 enc = (uHsvSrgbEncoded == 1) ? linearToSrgb(normLin) : normLin;
    vec3 hsv = rgbToHsv(enc);

    float sCoord = (hsv.y * (uHsvDims.x - 1.0) + 0.5) / uHsvDims.x;
    float hCoord = (uHsvDims.y > 1.0) ? (hsv.x / 6.0 + 0.5 / uHsvDims.y) : 0.5;
    float vCoord = (clamp(hsv.z, 0.0, 1.0) * (uHsvDims.z - 1.0) + 0.5) / uHsvDims.z;

    vec3 delta = texture(uHsvLookTex, vec3(sCoord, hCoord, vCoord)).rgb;
    hsv.x = mod(hsv.x + delta.x / 60.0 + 60.0, 6.0);
    hsv.y = clamp(hsv.y * delta.y, 0.0, 1.0);
    hsv.z = max(hsv.z * delta.z, 0.0);

    vec3 outEnc = hsvToRgb(hsv);
    vec3 outLin = (uHsvSrgbEncoded == 1) ? srgbToLinear(outEnc) : outEnc;
    return outLin * over;
}

// Exact darktable/src/iop/sigmoid.c Generalized Log-Logistic Sigmoid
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

// Adobe DNG SDK / RawTherapee Hue-Preserving Film-Like RGB Tone Curve
float sampleToneCurve(float x) {
    float u = clamp(x, 0.0, 1.0) * (255.0 / 256.0) + (0.5 / 256.0);
    return texture(uToneCurveTex, vec2(u, 0.5)).r;
}

vec3 applyAdobeFilmLikeCurve(vec3 lin) {
    vec3 c = clamp(lin, 0.0, 1.0);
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

vec3 developProPhotoToDisplay(vec3 proLin, vec2 uv, bool isRaw) {
    vec3 lookedPro = applyDngHsvLookTable(proLin);
    vec3 linSrgb = max(PROPHOTO_TO_SRGB * lookedPro, vec3(0.0));

    vec3 displayLin = (uUseDcpToneCurve == 1)
        ? (isRaw ? applyAdobeFilmLikeCurve(linSrgb) : mix(clamp(linSrgb, 0.0, 1.0), applyAdobeFilmLikeCurve(linSrgb), 0.72))
        : applyDarktableSigmoid(linSrgb, isRaw);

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
out vec2 vTexCoord;
out vec2 vScreenUv;

void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vScreenUv = aTexCoord;
    vec2 centered = (aTexCoord - 0.5) * uCropScale + 0.5;
    vTexCoord = (uTexMatrix * vec4(centered, 0.0, 1.0)).xy;
}
"""

    val PREVIEW_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

uniform samplerExternalOES uCameraTex;
in vec2 vTexCoord;
in vec2 vScreenUv;
out vec4 fragColor;
$COLOR_SCIENCE_PIPELINE
void main() {
    vec3 linSrgb = srgbToLinear(texture(uCameraTex, vTexCoord).rgb);
    vec3 proLin = max(SRGB_TO_PROPHOTO * linSrgb, vec3(0.0));
    fragColor = vec4(developProPhotoToDisplay(proLin, vScreenUv, false), 1.0);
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

    val RAW_DEVELOP_FRAGMENT_SHADER = """#version 300 es
precision highp float;
precision highp int;

uniform highp usampler2D uRawTex;
uniform sampler2D uLensShadingTex;
uniform int uHasLensShading;

uniform ivec2 uRawSize;
uniform vec4 uBlackLevel;
uniform float uWhiteLevel;
uniform int uCfaPattern;
uniform vec3 uWbGains;
uniform float uExposureGain;
uniform mat3 uCamToProPhoto;

in vec2 vTexCoord;
out vec4 fragColor;
$COLOR_SCIENCE_PIPELINE

ivec2 cfaOffset() {
    if (uCfaPattern == 1) return ivec2(1, 0);
    if (uCfaPattern == 2) return ivec2(0, 1);
    if (uCfaPattern == 3) return ivec2(1, 1);
    return ivec2(0);
}

float fetchNorm(ivec2 p) {
    ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
    float raw = float(texelFetch(uRawTex, c, 0).r);
    float blk = uBlackLevel[(c.y & 1) * 2 + (c.x & 1)];
    float norm = max(0.0, (raw - blk) / max(1.0, uWhiteLevel - blk));

    if (uHasLensShading == 1) {
        vec4 gains = texture(uLensShadingTex, (vec2(c) + 0.5) / vec2(uRawSize));
        ivec2 ph = (c + cfaOffset()) & ivec2(1);
        float g = (ph.y == 0) ? ((ph.x == 0) ? gains.r : gains.g) : ((ph.x == 0) ? gains.b : gains.a);
        norm *= g;
    }
    return norm;
}

vec3 demosaicMHC(ivec2 p) {
    ivec2 phase = (p + cfaOffset()) & ivec2(1);
    float c  = fetchNorm(p);
    float n1 = fetchNorm(p + ivec2( 0, -1)), s1 = fetchNorm(p + ivec2( 0,  1));
    float w1 = fetchNorm(p + ivec2(-1,  0)), e1 = fetchNorm(p + ivec2( 1,  0));
    float n2 = fetchNorm(p + ivec2( 0, -2)), s2 = fetchNorm(p + ivec2( 0,  2));
    float w2 = fetchNorm(p + ivec2(-2,  0)), e2 = fetchNorm(p + ivec2( 2,  0));
    float diag = fetchNorm(p + ivec2(-1, -1)) + fetchNorm(p + ivec2(1, -1))
               + fetchNorm(p + ivec2(-1,  1)) + fetchNorm(p + ivec2(1,  1));
    float ax2 = n2 + s2 + w2 + e2;

    if (phase == ivec2(0, 0)) {
        return max(vec3(0.0), vec3(c, (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - ax2) * 0.125, (12.0 * c + 4.0 * diag - 3.0 * ax2) * 0.0625));
    }
    if (phase == ivec2(1, 1)) {
        return max(vec3(0.0), vec3((12.0 * c + 4.0 * diag - 3.0 * ax2) * 0.0625, (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - ax2) * 0.125, c));
    }
    float h = (10.0 * c + 8.0 * (w1 + e1) - 2.0 * diag - 2.0 * (w2 + e2) + (n2 + s2)) * 0.0625;
    float v = (10.0 * c + 8.0 * (n1 + s1) - 2.0 * diag - 2.0 * (n2 + s2) + (w2 + e2)) * 0.0625;
    return max(vec3(0.0), (phase == ivec2(1, 0)) ? vec3(h, c, v) : vec3(v, c, h));
}

void main() {
    vec3 camRgb = demosaicMHC(ivec2(vTexCoord * vec2(uRawSize)));
    vec3 wbRgb = camRgb * uWbGains;

    float hiCeiling = max(wbRgb.r, max(wbRgb.g, wbRgb.b));
    wbRgb = mix(wbRgb, vec3(hiCeiling), smoothstep(0.92, 0.99, camRgb));

    wbRgb *= uExposureGain;

    vec3 proLin = max(uCamToProPhoto * wbRgb, vec3(0.0));
    fragColor = vec4(developProPhotoToDisplay(proLin, vTexCoord, true), 1.0);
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
}
