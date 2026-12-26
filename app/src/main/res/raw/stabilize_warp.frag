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

// Adaptive linear-space YCbCr edge-preserving denoise
uniform int uDenoiseEnabled;
uniform float uDenoiseStrength; // 0.0 .. 1.0
uniform float uNoiseSigmaLuma;  // Derived from DNG NoiseProfile & ISO
uniform float uNoiseSigmaChroma;

// Transfer curve selection:
// 0 = ARRI LogC3 (EI 800), 1 = Sony S-Log3, 2 = BT.2100 HLG
uniform int uLogCurve;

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
    // Only run polynomial distortion when coefficients are non-zero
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

    // Apply adaptive crop scale around frame center
    vec2 zoomed = center + (px - center) / max(uCropScale, 1.0);

    // Apply rolling-shutter row homography
    mat3 h = interpolateRowMatrix(outUv.y);
    vec3 proj = h * vec3(zoomed, 1.0);
    vec2 warpedPx = proj.xy / max(proj.z, 1e-5);

    // Apply lens distortion mapping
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
// Edge-preserving opponent YCbCr bilateral denoise (linear light)
// Stronger chroma suppression removes color blotches without smearing luma detail.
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

vec3 applyAdaptiveDenoise(vec3 centerRgb, vec2 centerUv) {
    vec2 texel = 1.0 / vec2(uImageSize);
    vec3 centerYcc = rgbToYcbcr(centerRgb);

    // Shot-noise scales approximately with sqrt(signal) in linear light
    float signalLevel = max(centerYcc.x, 0.002);
    float sLuma = max(uNoiseSigmaLuma * sqrt(signalLevel) * mix(0.4, 2.2, uDenoiseStrength), 1e-4);
    float sChroma = max(uNoiseSigmaChroma * sqrt(signalLevel) * mix(0.8, 3.8, uDenoiseStrength), 1e-4);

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
        float lumaWeight = wSpatial * exp(-(dLuma * dLuma) * invLumaVar);

        float dChroma = dot(tapYcc.yz - centerYcc.yz, tapYcc.yz - centerYcc.yz);
        float chromaWeight = wSpatial * exp(-(dLuma * dLuma) * (invLumaVar * 0.25) - dChroma * invChromaVar);

        sumY += tapYcc.x * lumaWeight;
        wY += lumaWeight;
        sumC += tapYcc.yz * chromaWeight;
        wC += chromaWeight;
    }

    vec3 denoisedYcc = vec3(
        mix(centerYcc.x, sumY / wY, uDenoiseStrength * 0.85),
        mix(centerYcc.y, sumC.x / wC, clamp(uDenoiseStrength * 1.15, 0.0, 1.0)),
        mix(centerYcc.z, sumC.y / wC, clamp(uDenoiseStrength * 1.15, 0.0, 1.0))
    );
    return ycbcrToRgb(denoisedYcc);
}

// ---------------------------------------------------------------------------
// Cinema Transfer Curves (OETF)
// ---------------------------------------------------------------------------

// Official ARRI LogC3 (EI 800) curve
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

// Official Sony S-Log3 curve
float encodeSLog3(float x) {
    const float cut = 0.01125000;
    float safeX = max(x, 0.0);
    if (safeX >= cut) {
        return (420.0 + (log((safeX + 0.01) / (0.18 + 0.01)) / log(10.0)) * 261.5) / 1023.0;
    } else {
        return (safeX * (171.2102946929 - 95.0) / cut + 95.0) / 1023.0;
    }
}

// Official ITU-R BT.2100 HLG OETF
float encodeHlg(float x) {
    const float a = 0.17883277;
    const float b = 0.28466892; // 1 - 4*a
    const float c = 0.55991073; // 0.5 - a * ln(4*a)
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

void main() {
    vec2 srcUv = warpUv(vUv);

    // Out-of-bounds pixels after stabilization fall back to black cleanly
    if (srcUv.x < 0.0 || srcUv.x > 1.0 || srcUv.y < 0.0 || srcUv.y > 1.0) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec3 linearRgb = sampleCatmullRom(srcUv);

    if (uDenoiseEnabled != 0 && uDenoiseStrength > 0.001) {
        linearRgb = applyAdaptiveDenoise(linearRgb, srcUv);
    }

    vec3 encoded = clamp(applyTransferCurve(linearRgb), vec3(0.0), vec3(1.0));

    if (uLut3dEnabled != 0 && uLut3dIntensity > 0.001) {
        vec3 span = max(uLut3dDomainMax - uLut3dDomainMin, vec3(1e-5));
        vec3 normCoord = clamp((encoded - uLut3dDomainMin) / span, vec3(0.0), vec3(1.0));
        // Half-texel offset ensures exact corner fidelity with GL_LINEAR trilinear filtering
        float scale = (uLut3dSize - 1.0) / max(uLut3dSize, 1.0);
        float offset = 0.5 / max(uLut3dSize, 1.0);
        vec3 lutRgb = texture(uLut3dTex, normCoord * scale + offset).rgb;
        encoded = clamp(mix(encoded, lutRgb, uLut3dIntensity), vec3(0.0), vec3(1.0));
    }

    fragColor = vec4(encoded, 1.0);
}
