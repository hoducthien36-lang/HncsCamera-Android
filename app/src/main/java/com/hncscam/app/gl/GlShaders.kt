package com.hncscam.app.gl

import android.opengl.GLES30
import android.util.Log

object GlShaders {

    private const val TAG = "GlShaders"

    // Shared brand color science GLSL functions (identical math in Preview and RAW pipeline)
    private const val COLOR_SCIENCE_COMMON = """
vec3 rgb2hsl(vec3 c) {
    float maxC = max(max(c.r, c.g), c.b);
    float minC = min(min(c.r, c.g), c.b);
    float l = (maxC + minC) * 0.5;
    float d = maxC - minC;
    if (d < 1e-5) return vec3(0.0, 0.0, l);
    float s = l > 0.5 ? d / max(1e-5, 2.0 - maxC - minC) : d / max(1e-5, maxC + minC);
    float h = 0.0;
    if (maxC == c.r) h = (c.g - c.b) / d + (c.g < c.b ? 6.0 : 0.0);
    else if (maxC == c.g) h = (c.b - c.r) / d + 2.0;
    else h = (c.r - c.g) / d + 4.0;
    return vec3(h / 6.0, s, l);
}

float hue2rgb(float p, float q, float t) {
    if (t < 0.0) t += 1.0;
    if (t > 1.0) t -= 1.0;
    if (t < 1.0 / 6.0) return p + (q - p) * 6.0 * t;
    if (t < 0.5) return q;
    if (t < 2.0 / 3.0) return p + (q - p) * (2.0 / 3.0 - t) * 6.0;
    return p;
}

vec3 hsl2rgb(vec3 hsl) {
    if (hsl.y < 1e-5) return vec3(hsl.z);
    float q = hsl.z < 0.5 ? hsl.z * (1.0 + hsl.y) : hsl.z + hsl.y - hsl.z * hsl.y;
    float p = 2.0 * hsl.z - q;
    return vec3(
        hue2rgb(p, q, hsl.x + 1.0 / 3.0),
        hue2rgb(p, q, hsl.x),
        hue2rgb(p, q, hsl.x - 1.0 / 3.0)
    );
}

float hueWeight(float h, float centerDeg, float widthDeg) {
    float diff = abs(h * 360.0 - centerDeg);
    diff = min(diff, 360.0 - diff);
    float x = diff / widthDeg;
    return exp(-x * x * 2.0);
}

// Filmic highlight roll-off curve in linear space
vec3 filmicCurve(vec3 x, float toe, float shoulder) {
    vec3 c = max(vec3(0.0), x);
    vec3 num = c * (c * shoulder + 0.30);
    vec3 den = c * (c * shoulder + 1.08) + toe;
    return clamp(num / den, 0.0, 1.0);
}

vec3 srgbToLinear(vec3 s) {
    vec3 lo = s / 12.92;
    vec3 hi = pow(max((s + 0.055) / 1.055, vec3(0.0)), vec3(2.4));
    return mix(lo, hi, step(vec3(0.04045), s));
}

vec3 linearToSrgb(vec3 lin) {
    vec3 c = max(lin, vec3(0.0));
    vec3 lo = c * 12.92;
    vec3 hi = 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055;
    return clamp(mix(lo, hi, step(vec3(0.0031308), c)), 0.0, 1.0);
}

// 0: Hasselblad HNCS, 1: Leica Classic, 2: Canon Portrait, 3: Nikon Landscape, 4: Sony FL
vec3 applyBrandStyle(vec3 linRgb, vec2 uv, int styleId, bool isLinearRaw) {
    vec3 c = max(vec3(0.0), linRgb);
    float gain = isLinearRaw ? 1.35 : 1.05;

    if (styleId == 0) {
        // Hasselblad HNCS: soft highlight roll-off, deep natural blue, restrained greens, refined skin
        c = isLinearRaw ? filmicCurve(c * gain, 0.022, 2.25) : mix(c, filmicCurve(c * 1.15, 0.015, 2.0), 0.72);
        vec3 s = linearToSrgb(c);
        vec3 hsl = rgb2hsl(s);
        float wSkin  = hueWeight(hsl.x,  28.0, 22.0);
        float wGreen = hueWeight(hsl.x, 120.0, 38.0);
        float wBlue  = hueWeight(hsl.x, 215.0, 36.0);
        hsl.x -= 0.007 * wSkin;
        hsl.y *= (1.0 - 0.16 * wGreen + 0.09 * wBlue - 0.04 * wSkin);
        hsl.z *= (1.0 - 0.07 * wBlue - 0.05 * wGreen + 0.03 * wSkin);
        return clamp(hsl2rgb(clamp(hsl, 0.0, 1.0)), 0.0, 1.0);
    } else if (styleId == 1) {
        // Leica Classic: rich contrast, subtle cool-cyan shadows, warm highlights, vivid red, vignette
        c = isLinearRaw ? filmicCurve(c * (gain * 0.96), 0.042, 2.55) : mix(c, filmicCurve(c * 1.10, 0.035, 2.4), 0.80);
        vec3 s = linearToSrgb(c);
        float luma = dot(s, vec3(0.2126, 0.7152, 0.0722));
        s += mix(vec3(-0.014, 0.004, 0.018), vec3(0.012, 0.006, -0.008), luma);
        vec3 hsl = rgb2hsl(clamp(s, 0.0, 1.0));
        float wRed = hueWeight(hsl.x, 5.0, 24.0);
        float wGreen = hueWeight(hsl.x, 125.0, 35.0);
        hsl.y *= (1.0 + 0.18 * wRed - 0.12 * wGreen);
        s = hsl2rgb(clamp(hsl, 0.0, 1.0));
        float dist = length(uv - 0.5);
        s *= smoothstep(0.95, 0.28, dist) * 0.28 + 0.72;
        return clamp(s, 0.0, 1.0);
    } else if (styleId == 2) {
        // Canon Portrait: rosy luminous skin tones, gentle bright tone curve
        c = isLinearRaw ? filmicCurve(c * (gain * 1.05), 0.018, 2.00) : mix(c, filmicCurve(c * 1.18, 0.012, 1.85), 0.65);
        vec3 s = linearToSrgb(c);
        vec3 hsl = rgb2hsl(s);
        float wSkin = hueWeight(hsl.x, 26.0, 26.0);
        hsl.x -= 0.015 * wSkin;
        hsl.y *= (1.0 - 0.03 * wSkin);
        hsl.z = clamp(hsl.z + 0.045 * wSkin, 0.0, 1.0);
        return clamp(hsl2rgb(clamp(hsl, 0.0, 1.0)), 0.0, 1.0);
    } else if (styleId == 3) {
        // Nikon Landscape: crisp clarity, open shadows, vibrant blue/cyan skies
        c = isLinearRaw ? filmicCurve(c * (gain * 1.02), 0.015, 1.80) : mix(c, filmicCurve(c * 1.12, 0.010, 1.75), 0.65);
        vec3 s = linearToSrgb(c);
        vec3 hsl = rgb2hsl(s);
        float wCyanBlue = hueWeight(hsl.x, 200.0, 45.0);
        float wYellow = hueWeight(hsl.x, 55.0, 25.0);
        hsl.y *= (1.0 + 0.14 * wCyanBlue + 0.05 * wYellow);
        return clamp(hsl2rgb(clamp(hsl, 0.0, 1.0)), 0.0, 1.0);
    } else {
        // Sony FL Creative Look: muted cinematic saturation, crisp darks, cool cyan-teal cast
        c = isLinearRaw ? filmicCurve(c * (gain * 0.98), 0.036, 2.40) : mix(c, filmicCurve(c * 1.10, 0.028, 2.25), 0.78);
        vec3 s = linearToSrgb(c);
        vec3 hsl = rgb2hsl(s);
        hsl.y *= 0.84;
        s = hsl2rgb(clamp(hsl, 0.0, 1.0));
        s *= vec3(0.96, 1.01, 1.04);
        return clamp(s, 0.0, 1.0);
    }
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
uniform sampler3D uLutTex;
uniform int uBrandStyle;
uniform int uUseExternalLut;
uniform float uLutSize;

in vec2 vTexCoord;
in vec2 vScreenUv;
out vec4 fragColor;
$COLOR_SCIENCE_COMMON
void main() {
    vec3 srgb = texture(uCameraTex, vTexCoord).rgb;
    vec3 lin = srgbToLinear(srgb);
    vec3 graded = applyBrandStyle(lin, vScreenUv, uBrandStyle, false);

    if (uUseExternalLut == 1) {
        float scale = (uLutSize - 1.0) / uLutSize;
        float offset = 0.5 / uLutSize;
        graded = texture(uLutTex, clamp(graded, 0.0, 1.0) * scale + offset).rgb;
    }

    fragColor = vec4(clamp(graded, 0.0, 1.0), 1.0);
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
uniform sampler3D uLutTex;
uniform int uUseExternalLut;
uniform float uLutSize;

uniform ivec2 uRawSize;
uniform vec4 uBlackLevel;
uniform float uWhiteLevel;
uniform int uCfaPattern;
uniform vec3 uWbGains;
uniform mat3 uCamToLinearSrgb;
uniform int uBrandStyle;

in vec2 vTexCoord;
out vec4 fragColor;
$COLOR_SCIENCE_COMMON

float fetchNorm(ivec2 p) {
    ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
    float raw = float(texelFetch(uRawTex, c, 0).r);
    int idx = (c.y & 1) * 2 + (c.x & 1);
    float blk = uBlackLevel[idx];
    float norm = max(0.0, (raw - blk) / max(1.0, uWhiteLevel - blk));

    if (uHasLensShading == 1) {
        vec2 uv = (vec2(c) + 0.5) / vec2(uRawSize);
        vec4 gains = texture(uLensShadingTex, uv);
        // Android LensShadingMap order: [R, G_even, G_odd, B]
        ivec2 offset = ivec2(0);
        if (uCfaPattern == 1) offset = ivec2(1, 0);
        else if (uCfaPattern == 2) offset = ivec2(0, 1);
        else if (uCfaPattern == 3) offset = ivec2(1, 1);
        ivec2 ph = (c + offset) & ivec2(1);
        float g = gains.r;
        if (ph == ivec2(1, 0)) g = gains.g;
        else if (ph == ivec2(0, 1)) g = gains.b;
        else if (ph == ivec2(1, 1)) g = gains.a;
        norm *= g;
    }
    return norm;
}

// Malvar-He-Cutler 5x5 Demosaic
vec3 demosaicMHC(ivec2 p) {
    ivec2 offset = ivec2(0);
    if (uCfaPattern == 1) offset = ivec2(1, 0);
    else if (uCfaPattern == 2) offset = ivec2(0, 1);
    else if (uCfaPattern == 3) offset = ivec2(1, 1);
    ivec2 phase = (p + offset) & ivec2(1);

    float c  = fetchNorm(p);
    float n1 = fetchNorm(p + ivec2( 0, -1));
    float s1 = fetchNorm(p + ivec2( 0,  1));
    float w1 = fetchNorm(p + ivec2(-1,  0));
    float e1 = fetchNorm(p + ivec2( 1,  0));

    float n2 = fetchNorm(p + ivec2( 0, -2));
    float s2 = fetchNorm(p + ivec2( 0,  2));
    float w2 = fetchNorm(p + ivec2(-2,  0));
    float e2 = fetchNorm(p + ivec2( 2,  0));

    float nw = fetchNorm(p + ivec2(-1, -1));
    float ne = fetchNorm(p + ivec2( 1, -1));
    float sw = fetchNorm(p + ivec2(-1,  1));
    float se = fetchNorm(p + ivec2( 1,  1));

    float diag = nw + ne + sw + se;
    float axial2 = n2 + s2 + w2 + e2;

    if (phase == ivec2(0, 0)) {
        float g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - axial2) * 0.125;
        float b = (12.0 * c + 4.0 * diag - 3.0 * axial2) * 0.0625;
        return max(vec3(0.0), vec3(c, g, b));
    } else if (phase == ivec2(1, 1)) {
        float g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - axial2) * 0.125;
        float r = (12.0 * c + 4.0 * diag - 3.0 * axial2) * 0.0625;
        return max(vec3(0.0), vec3(r, g, c));
    } else if (phase == ivec2(1, 0)) {
        float r = (10.0 * c + 8.0 * (w1 + e1) - 2.0 * diag - 2.0 * (w2 + e2) + (n2 + s2)) * 0.0625;
        float b = (10.0 * c + 8.0 * (n1 + s1) - 2.0 * diag - 2.0 * (n2 + s2) + (w2 + e2)) * 0.0625;
        return max(vec3(0.0), vec3(r, c, b));
    } else {
        float b = (10.0 * c + 8.0 * (w1 + e1) - 2.0 * diag - 2.0 * (w2 + e2) + (n2 + s2)) * 0.0625;
        float r = (10.0 * c + 8.0 * (n1 + s1) - 2.0 * diag - 2.0 * (n2 + s2) + (w2 + e2)) * 0.0625;
        return max(vec3(0.0), vec3(r, c, b));
    }
}

void main() {
    ivec2 px = ivec2(vTexCoord * vec2(uRawSize));
    vec3 camRgb = demosaicMHC(px);
    camRgb *= uWbGains;
    vec3 linSrgb = max(vec3(0.0), uCamToLinearSrgb * camRgb);

    vec3 srgb = applyBrandStyle(linSrgb, vTexCoord, uBrandStyle, true);

    if (uUseExternalLut == 1) {
        float scale = (uLutSize - 1.0) / uLutSize;
        float offset = 0.5 / uLutSize;
        srgb = texture(uLutTex, clamp(srgb, 0.0, 1.0) * scale + offset).rgb;
    }

    fragColor = vec4(clamp(srgb, 0.0, 1.0), 1.0);
}
"""

    val JPEG_STYLIZE_FRAGMENT_SHADER = """#version 300 es
precision highp float;

uniform sampler2D uPhotoTex;
uniform sampler3D uLutTex;
uniform int uBrandStyle;
uniform int uUseExternalLut;
uniform float uLutSize;

in vec2 vTexCoord;
out vec4 fragColor;
$COLOR_SCIENCE_COMMON
void main() {
    vec3 srgb = texture(uPhotoTex, vTexCoord).rgb;
    vec3 lin = srgbToLinear(srgb);
    vec3 graded = applyBrandStyle(lin, vTexCoord, uBrandStyle, false);

    if (uUseExternalLut == 1) {
        float scale = (uLutSize - 1.0) / uLutSize;
        float offset = 0.5 / uLutSize;
        graded = texture(uLutTex, clamp(graded, 0.0, 1.0) * scale + offset).rgb;
    }

    fragColor = vec4(clamp(graded, 0.0, 1.0), 1.0);
}
"""

    fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)

        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)

        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            Log.e(TAG, "Program link failed: $log")
            throw RuntimeException("GL Program link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            Log.e(TAG, "Shader compile failed: $log")
            throw RuntimeException("GL Shader compile failed: $log")
        }
        return shader
    }
}
