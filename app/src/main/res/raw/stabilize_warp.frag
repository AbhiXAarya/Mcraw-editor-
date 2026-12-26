#version 320 es
precision highp float;
precision highp int;

in vec2 vUv;
out vec4 fragColor;

// Linear scene-referred Wide Gamut RGBA16F texture from Pass 1 (raw_pipeline.frag)
uniform sampler2D uLinearFrameTex;
uniform ivec2 uImageSize;

// Rolling-shutter row-band homographies from GyroflowBridge (max 32 bands)
const int MAX_ROW_BANDS = 32;
uniform int uRowCount;
uniform mat3 uRowMatrices[MAX_ROW_BANDS];
uniform float uCropScale;

// OpenCV fisheye/radial lens calibration
uniform vec2 uFocalLength;      // fx, fy (pixels)
uniform vec2 uPrincipalPoint;   // cx, cy (pixels)
uniform vec4 uDistortion;       // k1, k2, k3, k4

// Advanced Noise Reduction Engine (independent linear-space YCbCr + Temporal NR)
uniform int uDenoiseEnabled;
uniform float uLumaDenoiseStrength;     // 0.0 .. 1.0 (spatial Y bilateral)
uniform float uChromaDenoiseStrength;   // 0.0 .. 1.0 (spatial Cb/Cr bilateral)
uniform float uNoiseSigmaLuma;          // Derived from DNG NoiseProfile & ISO
uniform float uNoiseSigmaChroma;

// Multi-frame Temporal NR (up to 3 previous linear RGBA16F frames = 4-frame window)
uniform int uTemporalEnabled;
uniform int uTemporalPrevCount;         // 0..3 valid previous frames allowed by sharpness
uniform float uTemporalStrength;        // 0.0 .. 1.0 blend strength
uniform float uTemporalSharpness;       // 0.0 (max clean / 4 frames) .. 1.0 (sharpest / 2 frames)
uniform sampler2D uPrevFrame0;          // t - 1
uniform sampler2D uPrevFrame1;          // t - 2
uniform sampler2D uPrevFrame2;          // t - 3

// Transfer curve selection:
// 0 = ARRI LogC3 (EI 800), 1 = Sony S-Log3, 2 = BT.2100 HLG
uniform int uLogCurve;

// Preview display tone-mapping toggle (ALWAYS 0 during HEVC export!)
uniform int uPreviewViewTransform;

// Optional creative / technical .cube 3D LUT applied after Log/HDR encoding
uniform int uLut3dEnabled;
uniform highp sampler3D uLut3dTex;
uniform float uLut3dSize;
uniform vec3 uLut3dDomainMin;
uniform vec3 uLut3dDomainMax;
uniform float uLut3dIntensity; // 0.0 .. 1.0

// ---------------------------------------------------------------------------
// Rolling-shutter homography interpolation & fisheye distortion warp
// ---------------------------------------------------------------------------
mat3 interpolateRowMatrix(float normalizedY) {
    if (uRowCount <= 1) {
        return uRowMatrices[0];
    }
    float scaled = clamp(normalizedY, 0.0, 1.0) * float(uRowCount - 1);
    int idx0 = int(floor(scaled));
    int idx1 = min(idx0 + 1, uRowCount - 1);
    float t = scaled - float(idx0);

    mat3 m0 = uRowMatrices[idx0];
    mat3 m1 = uRowMatrices[idx1];
    return mat3(
        mix(m0[0], m1[0], t),
        mix(m0[1], m1[1], t),
        mix(m0[2], m1[2], t)
    );
}

vec2 applyFisheyeDistortion(vec2 pixelCoord) {
    if (dot(abs(uDistortion), vec4(1.0)) < 1e-7) {
        return pixelCoord;
    }
    vec2 n = (pixelCoord - uPrincipalPoint) / max(uFocalLength, vec2(1e-4));
    float r = length(n);
    if (r < 1e-6) {
        return pixelCoord;
    }
    float theta = atan(r);
    float theta2 = theta * theta;
    float theta4 = theta2 * theta2;
    float theta6 = theta4 * theta2;
    float theta8 = theta4 * theta4;
    float thetaD = theta * (
        1.0
        + uDistortion.x * theta2
        + uDistortion.y * theta4
        + uDistortion.z * theta6
        + uDistortion.w * theta8
    );
    float scale = thetaD / r;
    return (n * scale) * uFocalLength + uPrincipalPoint;
}

vec2 warpUv(vec2 outUv) {
    vec2 sizeF = vec2(uImageSize);
    vec2 center = sizeF * 0.5;
    vec2 px = outUv * sizeF;

    vec2 zoomed = center + (px - center) / max(uCropScale, 1.0);
    mat3 h = interpolateRowMatrix(outUv.y);
    vec3 proj = h * vec3(zoomed, 1.0);
    vec2 warpedPx = proj.xy / max(proj.z, 1e-5);

    vec2 distortedPx = applyFisheyeDistortion(warpedPx);
    return distortedPx / sizeF;
}

// ---------------------------------------------------------------------------
// Catmull-Rom bicubic sampling in linear light (sharp, minimal ringing)
// ---------------------------------------------------------------------------
vec4 cubicWeights(float x) {
    float x2 = x * x;
    float x3 = x2 * x;
    return 0.5 * vec4(
        -x + 2.0 * x2 - x3,
         2.0 - 5.0 * x2 + 3.0 * x3,
         x + 4.0 * x2 - 3.0 * x3,
        -x2 + x3
    );
}

vec3 sampleCatmullRom(vec2 uv) {
    vec2 sizeF = vec2(uImageSize);
    vec2 clampedUv = clamp(uv, vec2(0.0), vec2(1.0));
    vec2 texPos = clampedUv * sizeF - 0.5;
    vec2 base = floor(texPos);
    vec2 frac = texPos - base;

    vec4 wx = cubicWeights(frac.x);
    vec4 wy = cubicWeights(frac.y);

    vec3 accum = vec3(0.0);
    float totalW = 0.0;

    for (int j = -1; j <= 2; ++j) {
        float rowW = wy[j + 1];
        for (int i = -1; i <= 2; ++i) {
            float w = wx[i + 1] * rowW;
            vec2 sampleUv = clamp((base + vec2(float(i), float(j)) + 0.5) / sizeF, vec2(0.0), vec2(1.0));
            accum += texture(uLinearFrameTex, sampleUv).rgb * w;
            totalW += w;
        }
    }
    return max(accum / max(totalW, 1e-5), vec3(0.0));
}

// ---------------------------------------------------------------------------
// Opponent YCbCr conversion (BT.2020-derived luma weights in linear light)
// ---------------------------------------------------------------------------
vec3 rgbToYcbcr(vec3 c) {
    float y = dot(c, vec3(0.2627, 0.6780, 0.0593));
    float cb = (c.b - y) * 0.5315;
    float cr = (c.r - y) * 0.6782;
    return vec3(y, cb, cr);
}

vec3 ycbcrToRgb(vec3 ycc) {
    float r = ycc.x + ycc.z / 0.6782;
    float b = ycc.x + ycc.y / 0.5315;
    float g = (ycc.x - 0.2627 * r - 0.0593 * b) / 0.6780;
    return max(vec3(r, g, b), vec3(0.0));
}

// ---------------------------------------------------------------------------
// Motion-aware Multi-Frame Temporal Noise Reduction (linear light)
// Sharpness directly narrows the active frame count (4 -> 3 -> 2) and tightens
// the motion/edge rejection threshold so detail stays crisp at the cost of noise.
// ---------------------------------------------------------------------------
vec3 applyTemporalDenoise(vec3 centerRgb, vec2 uv) {
    if (uTemporalPrevCount <= 0 || uTemporalStrength <= 0.001) {
        return centerRgb;
    }

    vec3 centerYcc = rgbToYcbcr(centerRgb);
    float signalLevel = max(centerYcc.x, 0.002);

    // Higher sharpness -> tighter motion threshold (rejects more pixels/frames, keeps crisper edges)
    float thresholdScale = mix(2.75, 0.72, uTemporalSharpness);
    float tSigmaY = max(uNoiseSigmaLuma * sqrt(signalLevel) * thresholdScale, 1e-4);
    float tSigmaC = max(uNoiseSigmaChroma * sqrt(signalLevel) * thresholdScale * 1.15, 1e-4);
    float invVarY = 0.5 / (tSigmaY * tSigmaY);
    float invVarC = 0.5 / (tSigmaC * tSigmaC);

    vec3 accumYcc = centerYcc;
    float totalW = 1.0;

    // Frame t - 1
    if (uTemporalPrevCount >= 1) {
        vec3 p0 = rgbToYcbcr(texture(uPrevFrame0, uv).rgb);
        float dy = p0.x - centerYcc.x;
        float dc = dot(p0.yz - centerYcc.yz, p0.yz - centerYcc.yz);
        float w = 0.90 * exp(-(dy * dy) * invVarY - dc * invVarC);
        accumYcc += p0 * w;
        totalW += w;
    }

    // Frame t - 2
    if (uTemporalPrevCount >= 2) {
        vec3 p1 = rgbToYcbcr(texture(uPrevFrame1, uv).rgb);
        float dy = p1.x - centerYcc.x;
        float dc = dot(p1.yz - centerYcc.yz, p1.yz - centerYcc.yz);
        float w = 0.75 * exp(-(dy * dy) * invVarY - dc * invVarC);
        accumYcc += p1 * w;
        totalW += w;
    }

    // Frame t - 3
    if (uTemporalPrevCount >= 3) {
        vec3 p2 = rgbToYcbcr(texture(uPrevFrame2, uv).rgb);
        float dy = p2.x - centerYcc.x;
        float dc = dot(p2.yz - centerYcc.yz, p2.yz - centerYcc.yz);
        float w = 0.60 * exp(-(dy * dy) * invVarY - dc * invVarC);
        accumYcc += p2 * w;
        totalW += w;
    }

    vec3 blendedYcc = mix(centerYcc, accumYcc / totalW, clamp(uTemporalStrength, 0.0, 1.0));
    return ycbcrToRgb(blendedYcc);
}

// ---------------------------------------------------------------------------
// Independent Spatial Luminance & Chroma Edge-Preserving Bilateral NR
// ---------------------------------------------------------------------------
vec3 applySpatialDenoise(vec3 centerRgb, vec2 centerUv) {
    if (uLumaDenoiseStrength <= 0.001 && uChromaDenoiseStrength <= 0.001) {
        return centerRgb;
    }

    vec2 texel = 1.0 / vec2(uImageSize);
    vec3 centerYcc = rgbToYcbcr(centerRgb);

    float signalLevel = max(centerYcc.x, 0.002);
    float sLuma = max(uNoiseSigmaLuma * sqrt(signalLevel) * mix(0.35, 2.35, uLumaDenoiseStrength), 1e-4);
    float sChroma = max(uNoiseSigmaChroma * sqrt(signalLevel) * mix(0.65, 4.20, uChromaDenoiseStrength), 1e-4);

    float invLumaVar = 0.5 / (sLuma * sLuma);
    float invChromaVar = 0.5 / (sChroma * sChroma);
    const float spatialSigma = 1.65;
    const float invSpatialVar = 0.5 / (spatialSigma * spatialSigma);

    float sumY = centerYcc.x;
    float wY = 1.0;
    vec2 sumC = centerYcc.yz;
    float wC = 1.0;

    // Fast 12-tap edge-preserving diamond kernel (~2x faster than full 5x5 on mobile GPUs)
    const ivec2 taps[12] = ivec2[12](
        ivec2(-1,  0), ivec2( 1,  0), ivec2( 0, -1), ivec2( 0,  1),
        ivec2(-1, -1), ivec2( 1, -1), ivec2(-1,  1), ivec2( 1,  1),
        ivec2(-2,  0), ivec2( 2,  0), ivec2( 0, -2), ivec2( 0,  2)
    );

    for (int i = 0; i < 12; ++i) {
        vec2 off = vec2(taps[i]);
        vec2 tapUv = clamp(centerUv + off * texel, vec2(0.0), vec2(1.0));
        vec3 tapYcc = rgbToYcbcr(texture(uLinearFrameTex, tapUv).rgb);

        float dSpatial = dot(off, off);
        float wSpatial = exp(-dSpatial * invSpatialVar);
        float dLuma = tapYcc.x - centerYcc.x;

        if (uLumaDenoiseStrength > 0.001) {
            float lumaWeight = wSpatial * exp(-(dLuma * dLuma) * invLumaVar);
            sumY += tapYcc.x * lumaWeight;
            wY += lumaWeight;
        }

        if (uChromaDenoiseStrength > 0.001) {
            float dChroma = dot(tapYcc.yz - centerYcc.yz, tapYcc.yz - centerYcc.yz);
            float chromaWeight = wSpatial * exp(-(dLuma * dLuma) * (invLumaVar * 0.22) - dChroma * invChromaVar);
            sumC += tapYcc.yz * chromaWeight;
            wC += chromaWeight;
        }
    }

    vec3 denoisedYcc = vec3(
        mix(centerYcc.x, sumY / wY, clamp(uLumaDenoiseStrength * 0.90, 0.0, 1.0)),
        mix(centerYcc.y, sumC.x / wC, clamp(uChromaDenoiseStrength, 0.0, 1.0)),
        mix(centerYcc.z, sumC.y / wC, clamp(uChromaDenoiseStrength, 0.0, 1.0))
    );
    return ycbcrToRgb(denoisedYcc);
}

// ---------------------------------------------------------------------------
// Cinema Transfer Curves (OETF)
// ---------------------------------------------------------------------------
float encodeArriLogC3(float x) {
    const float cut = 0.010591;
    const float a = 5.555556;
    const float b = 0.052272;
    const float c = 0.247190;
    const float d = 0.385537;
    const float e = 5.367655;
    const float f = 0.092809;
    float safeX = max(x, 0.0);
    if (safeX > cut) {
        return c * (log(a * safeX + b) / log(10.0)) + d;
    } else {
        return e * safeX + f;
    }
}

float encodeSLog3(float x) {
    const float cut = 0.01125000;
    float safeX = max(x, 0.0);
    if (safeX >= cut) {
        return (420.0 + (log((safeX + 0.01) / (0.18 + 0.01)) / log(10.0)) * 261.5) / 1023.0;
    } else {
        return (safeX * (171.2102946929 - 95.0) / cut + 95.0) / 1023.0;
    }
}

float encodeHlg(float x) {
    const float a = 0.17883277;
    const float b = 0.28466892;
    const float c = 0.55991073;
    float safeX = clamp(x, 0.0, 1.0);
    if (safeX <= (1.0 / 12.0)) {
        return sqrt(3.0 * safeX);
    } else {
        return a * log(12.0 * safeX - b) + c;
    }
}

vec3 applyTransferCurve(vec3 linearRgb) {
    if (uLogCurve == 0) {
        return vec3(
            encodeArriLogC3(linearRgb.r),
            encodeArriLogC3(linearRgb.g),
            encodeArriLogC3(linearRgb.b)
        );
    } else if (uLogCurve == 1) {
        return vec3(
            encodeSLog3(linearRgb.r),
            encodeSLog3(linearRgb.g),
            encodeSLog3(linearRgb.b)
        );
    } else {
        return vec3(
            encodeHlg(linearRgb.r),
            encodeHlg(linearRgb.g),
            encodeHlg(linearRgb.b)
        );
    }
}

// Gentle display-referred tone curve strictly for interactive editor preview
vec3 applyPreviewViewCurve(vec3 linearRgb) {
    vec3 mapped = linearRgb / (linearRgb + vec3(0.42));
    return pow(clamp(mapped * 1.18, vec3(0.0), vec3(1.0)), vec3(1.0 / 2.2));
}

void main() {
    vec2 srcUv = warpUv(vUv);

    if (srcUv.x < 0.0 || srcUv.x > 1.0 || srcUv.y < 0.0 || srcUv.y > 1.0) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec3 linearRgb = sampleCatmullRom(srcUv);

    if (uDenoiseEnabled != 0) {
        // Temporal runs first in linear light to lower shot noise variance across frames
        if (uTemporalEnabled != 0) {
            linearRgb = applyTemporalDenoise(linearRgb, srcUv);
        }
        // Independent spatial Luminance + Chroma bilateral NR cleans residual grain & blotches
        linearRgb = applySpatialDenoise(linearRgb, srcUv);
    }

    vec3 encoded;
    if (uPreviewViewTransform != 0) {
        encoded = applyPreviewViewCurve(linearRgb);
    } else {
        encoded = clamp(applyTransferCurve(linearRgb), vec3(0.0), vec3(1.0));
    }

    if (uLut3dEnabled != 0 && uLut3dIntensity > 0.001) {
        vec3 logBasis = (uPreviewViewTransform != 0)
            ? clamp(applyTransferCurve(linearRgb), vec3(0.0), vec3(1.0))
            : encoded;
        vec3 span = max(uLut3dDomainMax - uLut3dDomainMin, vec3(1e-5));
        vec3 normCoord = clamp((logBasis - uLut3dDomainMin) / span, vec3(0.0), vec3(1.0));
        float scale = (uLut3dSize - 1.0) / max(uLut3dSize, 1.0);
        float offset = 0.5 / max(uLut3dSize, 1.0);
        vec3 lutRgb = texture(uLut3dTex, normCoord * scale + offset).rgb;
        encoded = clamp(mix(encoded, lutRgb, uLut3dIntensity), vec3(0.0), vec3(1.0));
    }

    fragColor = vec4(encoded, 1.0);
}
