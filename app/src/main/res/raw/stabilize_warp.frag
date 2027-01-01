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

// Advanced Noise Reduction Engine (Poisson-Gaussian sensor model + Optical Flow + Spatial NR)
uniform int uDenoiseEnabled;
uniform float uLumaDenoiseStrength;     // 0.0 .. 1.0 (adaptive edge-preserving Y NR)
uniform float uChromaDenoiseStrength;   // 0.0 .. 1.0 (wide luma-guided Cb/Cr cross-bilateral)
uniform float uNoiseSigmaLuma;          // Mid-grey fallback sigma
uniform float uNoiseSigmaChroma;
uniform float uNoiseShotA;              // Exposure-scaled Poisson shot-noise slope `a`
uniform float uNoiseReadVarB;           // Exposure-scaled Gaussian read-noise variance `b`

// Multi-frame Motion-Compensated Temporal NR (up to 7 previous RGBA16F frames = 8-frame window)
uniform int uTemporalEnabled;
uniform int uTemporalPrevCount;         // 0..7 valid previous frames allowed by sharpness
uniform float uTemporalStrength;        // 0.0 .. 1.0 blend strength
uniform float uTemporalSharpness;       // 0.0 (max clean / 8 frames) .. 1.0 (sharpest / 2 frames)
uniform int uMotionCompensationEnabled; // 1 = patch block-matching optical flow, 0 = static alignment
uniform sampler2D uPrevFrame0;          // t - 1
uniform sampler2D uPrevFrame1;          // t - 2
uniform sampler2D uPrevFrame2;          // t - 3
uniform sampler2D uPrevFrame3;          // t - 4
uniform sampler2D uPrevFrame4;          // t - 5
uniform sampler2D uPrevFrame5;          // t - 6
uniform sampler2D uPrevFrame6;          // t - 7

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

// RAW Photo Develop controls (neutral / 0 for .mcraw video!)
uniform int uPhotoAdjustEnabled;
uniform float uContrast;      // -1.0 .. 1.0
uniform float uHighlights;    // -1.0 .. 1.0
uniform float uShadows;       // -1.0 .. 1.0
uniform float uSaturation;    // -1.0 .. 1.0
uniform mat3 uWorkingToOutputGamut; // Identity for video/DNG; Working->sRGB for JPEG; Working->BT.2020 for HDR10
// Output mode:
//   0 = Video Log/HLG/Preview (legacy default)
//   1 = SDR sRGB (JPEG & Ultra HDR base)
//   2 = HDR10 SMPTE ST 2084 PQ (BT.2020, 1.0 = 203 nits diffuse white)
//   3 = Linear 16-bit High Byte (DNG export pass A)
//   4 = Linear 16-bit Low Byte  (DNG export pass B)
//   5 = Ultra HDR Gainmap ratio (log2(hdr / sdr) normalized [0..log2(maxRatio)])
uniform int uPhotoOutputMode;
uniform float uLinearMaxValue; // Full-scale linear ceiling for DNG (e.g. 1.0 or 4.0) / Gainmap maxRatio (e.g. 4.0)

// Linear-RAW Optical Bokeh powered by Depth Anything V2 (runs BEFORE tone-mapping / sRGB / Log)
uniform int uBokehEnabled;
uniform sampler2D uDepthTex;
uniform float uBokehFocusDepth;      // 0.0 (far) .. 1.0 (near)
uniform float uBokehAperture;        // 0.0 (subtle f/8) .. 1.0 (creamy f/1.0)
uniform float uBokehHighlightBoost;  // 0.0 .. 1.0 specular bokeh-ball pop in linear HDR space
uniform int uBokehShowDepth;         // 1 = visualize refined depth map & active focus band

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

float lumaOf(vec3 rgb) {
    return dot(rgb, vec3(0.2627, 0.6780, 0.0593));
}

// Exact DNG Poisson-Gaussian expected noise variance in exposure-scaled linear space:
//   sigma^2(Y) = a * max(Y, 0) + b
float sensorNoiseVar(float y) {
    return max(uNoiseShotA * max(y, 0.0) + uNoiseReadVarB, 1e-6);
}

// ---------------------------------------------------------------------------
// Top-notch Variance-Normalized Patch Motion Detection & Optical Flow
// Uses a 5-tap cross patch normalized by the exact Poisson-Gaussian sensor noise
// variance so single-pixel shot noise cancels out, plus fast early-exit on static
// regions and sub-pixel parabolic refinement along X/Y.
// ---------------------------------------------------------------------------
float patchCost(
    sampler2D prevTex,
    vec2 curUv,
    vec2 prevUv,
    vec2 texel,
    float curC, float curL, float curR, float curU, float curD,
    float invNoiseVar
) {
    vec2 pUv = clamp(prevUv, vec2(0.0), vec2(1.0));
    float dC = lumaOf(texture(prevTex, pUv).rgb) - curC;
    float dL = lumaOf(texture(prevTex, clamp(pUv + vec2(-texel.x, 0.0), vec2(0.0), vec2(1.0))).rgb) - curL;
    float dR = lumaOf(texture(prevTex, clamp(pUv + vec2( texel.x, 0.0), vec2(0.0), vec2(1.0))).rgb) - curR;
    float dU = lumaOf(texture(prevTex, clamp(pUv + vec2(0.0, -texel.y), vec2(0.0), vec2(1.0))).rgb) - curU;
    float dD = lumaOf(texture(prevTex, clamp(pUv + vec2(0.0,  texel.y), vec2(0.0), vec2(1.0))).rgb) - curD;

    // Slight center weighting keeps motion boundaries tight without sacrificing noise immunity
    float ssd = (1.6 * dC * dC + dL * dL + dR * dR + dU * dU + dD * dD) * (1.0 / 5.6);
    // Out-of-frame penalty prevents sticking vectors to border edges
    vec2 oob = max(max(-prevUv, prevUv - vec2(1.0)), vec2(0.0));
    float borderPenalty = dot(oob, oob) * 1e6;
    return ssd * invNoiseVar + borderPenalty;
}

vec2 estimateMotionAndCost(
    sampler2D prevTex,
    vec2 uv,
    vec2 texel,
    float curC, float curL, float curR, float curU, float curD,
    float invNoiseVar,
    out float bestCostOut
) {
    // 1. Always evaluate zero-motion first (fast path & static-background stability bias)
    float zeroCost = patchCost(prevTex, uv, uv, texel, curC, curL, curR, curU, curD, invNoiseVar);
    vec2 bestMv = vec2(0.0);
    float bestCost = zeroCost;
    float bestScore = zeroCost;

    if (uMotionCompensationEnabled == 0 || zeroCost < 0.75) {
        bestCostOut = zeroCost;
        return bestMv;
    }

    // 2. Coarse diamond/octagonal search (radius ~3 px)
    const vec2 coarseDirs[8] = vec2[8](
        vec2(-3.0,  0.0), vec2( 3.0,  0.0), vec2( 0.0, -3.0), vec2( 0.0,  3.0),
        vec2(-2.0, -2.0), vec2( 2.0, -2.0), vec2(-2.0,  2.0), vec2( 2.0,  2.0)
    );
    for (int i = 0; i < 8; ++i) {
        vec2 mv = coarseDirs[i];
        float c = patchCost(prevTex, uv, uv + mv * texel, texel, curC, curL, curR, curU, curD, invNoiseVar);
        // Tiny motion prior prevents noisy flat areas from jumping unnecessarily
        float penalized = c + 0.025 * dot(mv, mv);
        if (penalized < bestScore) {
            bestScore = penalized;
            bestCost = c;
            bestMv = mv;
        }
    }

    // 3. Fine 1-px cross refinement around winning vector
    vec2 centerMv = bestMv;
    float cLeft  = patchCost(prevTex, uv, uv + (centerMv + vec2(-1.0,  0.0)) * texel, texel, curC, curL, curR, curU, curD, invNoiseVar);
    float cRight = patchCost(prevTex, uv, uv + (centerMv + vec2( 1.0,  0.0)) * texel, texel, curC, curL, curR, curU, curD, invNoiseVar);
    float cUp    = patchCost(prevTex, uv, uv + (centerMv + vec2( 0.0, -1.0)) * texel, texel, curC, curL, curR, curU, curD, invNoiseVar);
    float cDown  = patchCost(prevTex, uv, uv + (centerMv + vec2( 0.0,  1.0)) * texel, texel, curC, curL, curR, curU, curD, invNoiseVar);

    if (cLeft  < bestCost) { bestCost = cLeft;  bestMv = centerMv + vec2(-1.0,  0.0); }
    if (cRight < bestCost) { bestCost = cRight; bestMv = centerMv + vec2( 1.0,  0.0); }
    if (cUp    < bestCost) { bestCost = cUp;    bestMv = centerMv + vec2( 0.0, -1.0); }
    if (cDown  < bestCost) { bestCost = cDown;  bestMv = centerMv + vec2( 0.0,  1.0); }

    // 4. Sub-pixel parabolic refinement when the winning vector is centered
    float denomX = (cLeft + cRight - 2.0 * bestCost);
    if (length(bestMv - centerMv) < 0.01 && abs(denomX) > 1e-4 && cLeft >= bestCost && cRight >= bestCost) {
        bestMv.x += clamp(0.5 * (cLeft - cRight) / denomX, -0.45, 0.45);
    }
    float denomY = (cUp + cDown - 2.0 * bestCost);
    if (length(bestMv - centerMv) < 0.01 && abs(denomY) > 1e-4 && cUp >= bestCost && cDown >= bestCost) {
        bestMv.y += clamp(0.5 * (cUp - cDown) / denomY, -0.45, 0.45);
    }

    bestCostOut = bestCost;
    return bestMv;
}

// Evaluates one previous frame with motion compensation, gradient consistency,
// chroma disocclusion detection, and smooth rational Cauchy weighting.
float evaluateTemporalCandidate(
    sampler2D prevTex,
    vec2 uv,
    vec2 texel,
    vec3 centerYcc,
    float curL, float curR, float curU, float curD,
    float curGradMag,
    float invNoiseVar,
    float invChromaVar,
    float rejectTightness,
    float ageWeight,
    out vec3 alignedYcc
) {
    float normPatchCost = 0.0;
    vec2 mv = estimateMotionAndCost(
        prevTex, uv, texel,
        centerYcc.x, curL, curR, curU, curD,
        invNoiseVar,
        normPatchCost
    );
    vec2 alignedUv = clamp(uv + mv * texel, vec2(0.0), vec2(1.0));
    alignedYcc = rgbToYcbcr(texture(prevTex, alignedUv).rgb);

    // Structural gradient consistency (catches thin moving edges to eliminate ghosting)
    float pL = lumaOf(texture(prevTex, clamp(alignedUv + vec2(-texel.x, 0.0), vec2(0.0), vec2(1.0))).rgb);
    float pR = lumaOf(texture(prevTex, clamp(alignedUv + vec2( texel.x, 0.0), vec2(0.0), vec2(1.0))).rgb);
    float pU = lumaOf(texture(prevTex, clamp(alignedUv + vec2(0.0, -texel.y), vec2(0.0), vec2(1.0))).rgb);
    float pD = lumaOf(texture(prevTex, clamp(alignedUv + vec2(0.0,  texel.y), vec2(0.0), vec2(1.0))).rgb);
    float prevGradMag = length(vec2(pR - pL, pD - pU));
    float gradDiffNorm = (prevGradMag - curGradMag) * (prevGradMag - curGradMag) * (invNoiseVar * 0.5);

    // Chroma disocclusion check (rejects foreground/background swaps)
    vec2 dc = alignedYcc.yz - centerYcc.yz;
    float chromaDiffNorm = dot(dc, dc) * invChromaVar;

    // Combined robust Cauchy weight: smooth, artifact-free transition without hard gating
    float totalError = (normPatchCost * 0.72 + gradDiffNorm * 0.28 + chromaDiffNorm * 0.55) / rejectTightness;
    return ageWeight / (1.0 + totalError * totalError);
}

// ---------------------------------------------------------------------------
// Multi-Frame Motion-Compensated Temporal Noise Reduction (linear light)
// Sharpness directly narrows the active frame count (8 -> 6 -> 4 -> 2) and tightens
// the structural Cauchy rejection so detail stays crisp at the cost of noise.
// ---------------------------------------------------------------------------
vec3 applyTemporalDenoise(vec3 centerRgb, vec2 uv) {
    if (uTemporalPrevCount <= 0 || uTemporalStrength <= 0.001) {
        return centerRgb;
    }

    vec2 texel = 1.0 / vec2(uImageSize);
    vec3 centerYcc = rgbToYcbcr(centerRgb);
    float curL = lumaOf(texture(uLinearFrameTex, clamp(uv + vec2(-texel.x, 0.0), vec2(0.0), vec2(1.0))).rgb);
    float curR = lumaOf(texture(uLinearFrameTex, clamp(uv + vec2( texel.x, 0.0), vec2(0.0), vec2(1.0))).rgb);
    float curU = lumaOf(texture(uLinearFrameTex, clamp(uv + vec2(0.0, -texel.y), vec2(0.0), vec2(1.0))).rgb);
    float curD = lumaOf(texture(uLinearFrameTex, clamp(uv + vec2(0.0,  texel.y), vec2(0.0), vec2(1.0))).rgb);
    float curGradMag = length(vec2(curR - curL, curD - curU));

    float noiseVar = sensorNoiseVar(centerYcc.x);
    float invNoiseVar = 1.0 / noiseVar;
    float invChromaVar = 1.0 / max(noiseVar * 2.2, 1e-6);

    // Higher sharpness -> tighter rejection (keeps micro-edges crisp at the cost of more residual grain)
    float rejectTightness = mix(3.20, 0.85, uTemporalSharpness);

    vec3 accumYcc = centerYcc;
    float totalW = 1.0;

    if (uTemporalPrevCount >= 1) {
        vec3 p0Ycc;
        float w0 = evaluateTemporalCandidate(
            uPrevFrame0, uv, texel, centerYcc, curL, curR, curU, curD, curGradMag,
            invNoiseVar, invChromaVar, rejectTightness, 0.94, p0Ycc
        );
        accumYcc += p0Ycc * w0;
        totalW += w0;
    }

    if (uTemporalPrevCount >= 2) {
        vec3 p1Ycc;
        float w1 = evaluateTemporalCandidate(
            uPrevFrame1, uv, texel, centerYcc, curL, curR, curU, curD, curGradMag,
            invNoiseVar, invChromaVar, rejectTightness, 0.82, p1Ycc
        );
        accumYcc += p1Ycc * w1;
        totalW += w1;
    }

    if (uTemporalPrevCount >= 3) {
        vec3 p2Ycc;
        float w2 = evaluateTemporalCandidate(
            uPrevFrame2, uv, texel, centerYcc, curL, curR, curU, curD, curGradMag,
            invNoiseVar, invChromaVar, rejectTightness, 0.78, p2Ycc
        );
        accumYcc += p2Ycc * w2;
        totalW += w2;
    }

    if (uTemporalPrevCount >= 4) {
        vec3 p3Ycc;
        float w3 = evaluateTemporalCandidate(
            uPrevFrame3, uv, texel, centerYcc, curL, curR, curU, curD, curGradMag,
            invNoiseVar, invChromaVar, rejectTightness, 0.70, p3Ycc
        );
        accumYcc += p3Ycc * w3;
        totalW += w3;
    }

    if (uTemporalPrevCount >= 5) {
        vec3 p4Ycc;
        float w4 = evaluateTemporalCandidate(
            uPrevFrame4, uv, texel, centerYcc, curL, curR, curU, curD, curGradMag,
            invNoiseVar, invChromaVar, rejectTightness, 0.62, p4Ycc
        );
        accumYcc += p4Ycc * w4;
        totalW += w4;
    }

    if (uTemporalPrevCount >= 6) {
        vec3 p5Ycc;
        float w5 = evaluateTemporalCandidate(
            uPrevFrame5, uv, texel, centerYcc, curL, curR, curU, curD, curGradMag,
            invNoiseVar, invChromaVar, rejectTightness, 0.54, p5Ycc
        );
        accumYcc += p5Ycc * w5;
        totalW += w5;
    }

    if (uTemporalPrevCount >= 7) {
        vec3 p6Ycc;
        float w6 = evaluateTemporalCandidate(
            uPrevFrame6, uv, texel, centerYcc, curL, curR, curU, curD, curGradMag,
            invNoiseVar, invChromaVar, rejectTightness, 0.46, p6Ycc
        );
        accumYcc += p6Ycc * w6;
        totalW += w6;
    }

    vec3 blendedYcc = mix(centerYcc, accumYcc / totalW, clamp(uTemporalStrength, 0.0, 1.0));
    return ycbcrToRgb(blendedYcc);
}

// ---------------------------------------------------------------------------
// Wiener-Adaptive Spatial Luminance NR + Wide-Radius Luma-Guided Chroma NR
// Uses exact DNG Poisson-Gaussian noise variance so flat noisy shadows clean up
// cleanly while high-frequency textures/edges stay natural and crisp.
// ---------------------------------------------------------------------------
vec3 applySpatialDenoise(vec3 centerRgb, vec2 centerUv) {
    if (uLumaDenoiseStrength <= 0.001 && uChromaDenoiseStrength <= 0.001) {
        return centerRgb;
    }

    vec2 texel = 1.0 / vec2(uImageSize);
    vec3 centerYcc = rgbToYcbcr(centerRgb);
    float expectedVar = sensorNoiseVar(centerYcc.x);
    float expectedStd = sqrt(expectedVar);

    // Estimate local 3x3 luminance variance to protect fine textures (Wiener edge awareness)
    float l1 = lumaOf(texture(uLinearFrameTex, clamp(centerUv + vec2(-texel.x, 0.0), vec2(0.0), vec2(1.0))).rgb);
    float r1 = lumaOf(texture(uLinearFrameTex, clamp(centerUv + vec2( texel.x, 0.0), vec2(0.0), vec2(1.0))).rgb);
    float u1 = lumaOf(texture(uLinearFrameTex, clamp(centerUv + vec2(0.0, -texel.y), vec2(0.0), vec2(1.0))).rgb);
    float d1 = lumaOf(texture(uLinearFrameTex, clamp(centerUv + vec2(0.0,  texel.y), vec2(0.0), vec2(1.0))).rgb);
    float meanY = (centerYcc.x + l1 + r1 + u1 + d1) * 0.2;
    float localVar = (
        (centerYcc.x - meanY) * (centerYcc.x - meanY) +
        (l1 - meanY) * (l1 - meanY) +
        (r1 - meanY) * (r1 - meanY) +
        (u1 - meanY) * (u1 - meanY) +
        (d1 - meanY) * (d1 - meanY)
    ) * 0.2;
    // Flat region -> edgeFactor ~ 0 (full NR). Strong texture/edge -> edgeFactor ~ 1 (preserve detail).
    float edgeFactor = clamp((localVar - expectedVar * 1.15) / max(localVar + expectedVar * 0.5, 1e-6), 0.0, 1.0);
    float adaptiveLumaMix = clamp(uLumaDenoiseStrength * mix(0.92, 0.28, edgeFactor), 0.0, 1.0);

    float sLuma = max(expectedStd * mix(0.55, 2.50, uLumaDenoiseStrength), 1e-4);
    float sChroma = max(expectedStd * mix(1.30, 8.50, pow(uChromaDenoiseStrength, 1.15)), 1e-4);
    float sChromaGuideY = max(expectedStd * mix(1.40, 4.50, uChromaDenoiseStrength), 1e-4);

    float invLumaVar = 0.5 / (sLuma * sLuma);
    float invChromaVar = 0.5 / (sChroma * sChroma);
    float invGuideYVar = 0.5 / (sChromaGuideY * sChromaGuideY);

    float sumY = centerYcc.x;
    float wY = 1.0;
    vec2 sumC = centerYcc.yz;
    float wC = 1.0;

    // 20-tap multi-ring kernel: inner 12 taps handle Luma + Chroma; outer 8 taps (±4 px & ±6 px)
    // widen Chroma NR aggressively to obliterate ISO 3200-12800 color blotches without softening luma.
    const ivec2 taps[20] = ivec2[20](
        ivec2(-1,  0), ivec2( 1,  0), ivec2( 0, -1), ivec2( 0,  1),
        ivec2(-1, -1), ivec2( 1, -1), ivec2(-1,  1), ivec2( 1,  1),
        ivec2(-2,  0), ivec2( 2,  0), ivec2( 0, -2), ivec2( 0,  2),
        ivec2(-4,  0), ivec2( 4,  0), ivec2( 0, -4), ivec2( 0,  4),
        ivec2(-6,  0), ivec2( 6,  0), ivec2( 0, -6), ivec2( 0,  6)
    );

    for (int i = 0; i < 20; ++i) {
        vec2 off = vec2(taps[i]);
        vec2 tapUv = clamp(centerUv + off * texel, vec2(0.0), vec2(1.0));
        vec3 tapYcc = rgbToYcbcr(texture(uLinearFrameTex, tapUv).rgb);

        float dSpatial = dot(off, off);
        float dLuma = tapYcc.x - centerYcc.x;

        if (uLumaDenoiseStrength > 0.001 && i < 12) {
            float wSpatialL = exp(-dSpatial * (0.5 / (1.75 * 1.75)));
            float lumaWeight = wSpatialL * exp(-(dLuma * dLuma) * invLumaVar);
            sumY += tapYcc.x * lumaWeight;
            wY += lumaWeight;
        }

        if (uChromaDenoiseStrength > 0.001) {
            float wSpatialC = exp(-dSpatial * (0.5 / (4.80 * 4.80)));
            vec2 dChromaVec = tapYcc.yz - centerYcc.yz;
            float chromaWeight = wSpatialC * exp(-(dLuma * dLuma) * invGuideYVar - dot(dChromaVec, dChromaVec) * invChromaVar);
            sumC += tapYcc.yz * chromaWeight;
            wC += chromaWeight;
        }
    }

    vec3 denoisedYcc = vec3(
        mix(centerYcc.x, sumY / wY, adaptiveLumaMix),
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

// Photo develop tone shaping in linear light (highlights, shadows, contrast, saturation)
vec3 applyPhotoToneAdjust(vec3 linearRgb) {
    vec3 c = max(linearRgb, vec3(0.0));
    float y = max(dot(c, vec3(0.2627, 0.6780, 0.0593)), 1e-6);

    // Smooth shadows lift/crush (concentrated below mid-grey)
    if (abs(uShadows) > 0.001) {
        float shadowMask = pow(clamp(1.0 - y / (y + 0.22), 0.0, 1.0), 1.6);
        float shadowMul = pow(2.0, uShadows * 1.45 * shadowMask);
        c *= shadowMul;
        y = max(dot(c, vec3(0.2627, 0.6780, 0.0593)), 1e-6);
    }

    // Smooth highlights recovery/boost (concentrated above mid-grey)
    if (abs(uHighlights) > 0.001) {
        float highMask = smoothstep(0.18, 1.6, y);
        float highMul = pow(2.0, uHighlights * 1.50 * highMask);
        c *= highMul;
    }

    // Pivot contrast around 0.18 linear mid-grey (log-domain symmetric feel)
    if (abs(uContrast) > 0.001) {
        float power = pow(2.0, uContrast * 0.75);
        c = 0.18 * pow(max(c / 0.18, vec3(1e-6)), vec3(power));
    }

    // Perceptual saturation around BT.2020 luminance
    if (abs(uSaturation) > 0.001) {
        float l = dot(c, vec3(0.2627, 0.6780, 0.0593));
        float satScale = max(0.0, 1.0 + uSaturation);
        c = max(mix(vec3(l), c, satScale), vec3(0.0));
    }

    return max(c, vec3(0.0));
}

// Filmic highlight rolloff before sRGB display encoding so raw skies roll off cleanly
vec3 toneMapSdrFilmic(vec3 linearRgb) {
    const float whitePoint = 4.5;
    vec3 x = max(linearRgb, vec3(0.0));
    vec3 mapped = (x * (1.0 + x / (whitePoint * whitePoint))) / (1.0 + x);
    return clamp(mapped, vec3(0.0), vec3(1.0));
}

// Official IEC 61966-2-1 sRGB OETF
float encodeSrgbChannel(float c) {
    float x = clamp(c, 0.0, 1.0);
    return (x <= 0.0031308) ? (12.92 * x) : (1.055 * pow(x, 1.0 / 2.4) - 0.055);
}

vec3 encodeSrgb(vec3 linearSrgb) {
    return vec3(
        encodeSrgbChannel(linearSrgb.r),
        encodeSrgbChannel(linearSrgb.g),
        encodeSrgbChannel(linearSrgb.b)
    );
}

// Official SMPTE ST 2084 PQ OETF (per ITU-R BT.2408: 1.0 linear = 203 nits diffuse white, max 10000 nits)
float encodePqChannel(float linearScene) {
    const float m1 = 2610.0 / 16384.0;
    const float m2 = (2523.0 / 4096.0) * 128.0;
    const float c1 = 3424.0 / 4096.0;
    const float c2 = (2413.0 / 4096.0) * 32.0;
    const float c3 = (2392.0 / 4096.0) * 32.0;
    float nitsNorm = clamp((max(linearScene, 0.0) * 203.0) / 10000.0, 0.0, 1.0);
    float y = pow(nitsNorm, m1);
    return pow((c1 + c2 * y) / (1.0 + c3 * y), m2);
}

vec3 encodePq(vec3 linearRec2020) {
    return vec3(
        encodePqChannel(linearRec2020.r),
        encodePqChannel(linearRec2020.g),
        encodePqChannel(linearRec2020.b)
    );
}

// ---------------------------------------------------------------------------
// Edge-Aware Linear-RAW Optical Bokeh (96-Tap Golden-Angle Vogel Disc Gather)
// ---------------------------------------------------------------------------
float sampleRefinedDepth(vec2 uv, float centerLuma) {
    float cD = texture(uDepthTex, uv).r;
    vec2 stepUv = 1.6 / vec2(uImageSize);
    float dSum = cD * 2.2;
    float wSum = 2.2;

    // 8-tap luma-guided bilateral snap locks depth contours onto stray hair, glasses & collars
    const vec2 offs[8] = vec2[8](
        vec2(-1.0,  0.0), vec2( 1.0,  0.0),
        vec2( 0.0, -1.0), vec2( 0.0,  1.0),
        vec2(-1.0, -1.0), vec2( 1.0, -1.0),
        vec2(-1.0,  1.0), vec2( 1.0,  1.0)
    );
    float guideScale = max(centerLuma * 0.28 + 0.032, 0.032);
    float invGuideVar = 0.5 / (guideScale * guideScale);

    for (int i = 0; i < 8; ++i) {
        vec2 nUv = clamp(uv + offs[i] * stepUv, vec2(0.0), vec2(1.0));
        float nD = texture(uDepthTex, nUv).r;
        float nL = lumaOf(texture(uLinearFrameTex, nUv).rgb);
        float dl = nL - centerLuma;
        float spatialW = (i < 4) ? 1.0 : 0.65;
        float w = spatialW * exp(-(dl * dl) * invGuideVar);
        dSum += nD * w;
        wSum += w;
    }
    return clamp(dSum / max(wSum, 1e-4), 0.0, 1.0);
}

// Signed Circle-of-Confusion radius factor (0.0 = tack sharp .. 1.0 = full aperture disc)
float computeCoc(float d, float focusDepth, float aperture) {
    float signedDist = d - focusDepth;
    // Slight deadzone around focus plane keeps eyes & face razor-sharp
    float deadzone = mix(0.11, 0.030, aperture);
    float falloffSpan = mix(0.55, 0.22, aperture);
    float raw = max(abs(signedDist) - deadzone, 0.0) / max(falloffSpan, 0.08);
    // Natural foreground blur slightly softer than distant background
    float shaped = (signedDist < 0.0) ? raw : (raw * 0.85);
    return clamp(pow(clamp(shaped, 0.0, 1.0), 1.15), 0.0, 1.0);
}

vec3 applyOpticalBokeh(vec3 centerRgb, vec2 uv) {
    float centerLuma = lumaOf(centerRgb);
    float centerDepth = sampleRefinedDepth(uv, centerLuma);
    float centerCoc = computeCoc(centerDepth, uBokehFocusDepth, uBokehAperture);

    // Resolution-independent maximum disc radius (% of image short edge)
    float shortEdge = float(min(uImageSize.x, uImageSize.y));
    float maxRadiusPx = shortEdge * mix(0.006, 0.038, pow(uBokehAperture, 1.10));

    // Fast path for tack-sharp pixels
    if (centerCoc < 0.020) {
        return centerRgb;
    }

    vec2 texel = 1.0 / vec2(uImageSize);
    float centerBlurPx = maxRadiusPx * centerCoc;

    // Seed center sample with modest energy weighting
    float centerSpec = 1.0 + max(centerLuma - 0.35, 0.0) * (uBokehHighlightBoost * 5.0);
    vec3 colorSum = centerRgb * centerSpec;
    float weightSum = centerSpec;

    const int SAMPLES = 96;
    const float GOLDEN_ANGLE = 2.39996323;

    // Slightly rotate spiral per pixel using low-discrepancy hash to eliminate banding at large apertures
    float jitter = fract(sin(dot(uv * vec2(uImageSize), vec2(12.9898, 78.233))) * 43758.5453) * 6.2831853;

    for (int i = 0; i < SAMPLES; ++i) {
        float fi = float(i) + 0.5;
        float rNorm = sqrt(fi / float(SAMPLES));
        float angle = fi * GOLDEN_ANGLE + jitter;
        vec2 dir = vec2(cos(angle), sin(angle));
        vec2 offsetPx = dir * (rNorm * centerBlurPx);
        vec2 tapUv = clamp(uv + offsetPx * texel, vec2(0.0), vec2(1.0));

        float tapDepth = texture(uDepthTex, tapUv).r;
        float tapCoc = computeCoc(tapDepth, uBokehFocusDepth, uBokehAperture);

        // Tight anti-bleed occlusion gating for razor-clean hair, glasses & shoulder edges:
        //   - Sharp foreground subjects MUST NOT bleed into background pixels (prevents halos)
        //   - Out-of-focus background MUST NOT bleed over sharp foreground edges
        float occWeight = 1.0;
        if (tapDepth > centerDepth + 0.022) {
            occWeight = smoothstep(0.16, 0.52, tapCoc);
        } else if (tapDepth < centerDepth - 0.022) {
            occWeight = smoothstep(0.06, 0.25, centerCoc);
        }

        // Reject taps whose own CoC doesn't reach this distance (smooth optical rolloff)
        float tapBlurPx = maxRadiusPx * max(tapCoc, centerCoc * 0.65);
        float sampleRadiusPx = rNorm * centerBlurPx;
        float reachWeight = smoothstep(tapBlurPx + 2.0, max(tapBlurPx - 2.0, 0.0), sampleRadiusPx);

        float w = occWeight * reachWeight;
        if (w <= 0.001) continue;

        vec3 tapRgb = texture(uLinearFrameTex, tapUv).rgb;
        float tapLuma = lumaOf(tapRgb);

        // Linear-light specular highlight weighting -> glowing circular bokeh balls!
        float specBoost = 1.0 + max(tapLuma - 0.32, 0.0) * (uBokehHighlightBoost * 7.2);
        // Subtle optical cat's-eye / bright-rim aperture feel at outer disc edge
        float rimBoost = mix(1.0, 1.0 + 0.16 * rNorm * rNorm, uBokehHighlightBoost);
        float finalW = w * specBoost * rimBoost;

        colorSum += tapRgb * finalW;
        weightSum += finalW;
    }

    vec3 blurred = colorSum / max(weightSum, 1e-4);
    // Smooth transition into focus plane
    float blend = smoothstep(0.02, 0.15, centerCoc);
    return mix(centerRgb, max(blurred, vec3(0.0)), blend);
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

    // Optional depth-map preview overlay showing exact focus plane & cutout mask
    if (uBokehEnabled != 0 && uBokehShowDepth != 0) {
        float rawD = sampleRefinedDepth(srcUv, lumaOf(linearRgb));
        float dist = abs(rawD - uBokehFocusDepth);
        float focusBand = 1.0 - smoothstep(0.025, 0.095, dist);
        vec3 depthGray = vec3(pow(clamp(rawD, 0.0, 1.0), 0.95));
        vec3 focusTint = vec3(0.96, 0.68, 0.24);
        fragColor = vec4(mix(depthGray, focusTint, focusBand * 0.42), 1.0);
        return;
    }

    // Physical linear-RAW optical bokeh (BEFORE tone mapping / sRGB / Log / LUT!)
    // Keeps specular highlights above 1.0 linear so lights bloom into luminous circular discs.
    if (uBokehEnabled != 0 && uBokehAperture > 0.01) {
        linearRgb = applyOpticalBokeh(linearRgb, srcUv);
    }

    if (uPhotoAdjustEnabled != 0) {
        linearRgb = applyPhotoToneAdjust(linearRgb);
    }

    // Specialized RAW photo export modes (JPEG sRGB, HDR10 PQ, 16-bit Linear DNG, Ultra HDR Gainmap)
    if (uPhotoOutputMode == 3) {
        // 16-bit Linear DNG export — High Byte pass
        float invMax = 1.0 / max(uLinearMaxValue, 1e-4);
        vec3 scaled = clamp(linearRgb * invMax, vec3(0.0), vec3(1.0));
        vec3 q = floor(scaled * 65535.0 + 0.5);
        vec3 hi = floor(q / 256.0) / 255.0;
        fragColor = vec4(hi, 1.0);
        return;
    } else if (uPhotoOutputMode == 4) {
        // 16-bit Linear DNG export — Low Byte pass
        float invMax = 1.0 / max(uLinearMaxValue, 1e-4);
        vec3 scaled = clamp(linearRgb * invMax, vec3(0.0), vec3(1.0));
        vec3 q = floor(scaled * 65535.0 + 0.5);
        vec3 lo = mod(q, 256.0) / 255.0;
        fragColor = vec4(lo, 1.0);
        return;
    } else if (uPhotoOutputMode == 5) {
        // Ultra HDR Gainmap ratio: log2(HDR_linear / SDR_linear) normalized to [0..log2(maxRatio)]
        vec3 linOut = max(uWorkingToOutputGamut * linearRgb, vec3(0.0));
        vec3 sdrLin = max(toneMapSdrFilmic(linOut), vec3(0.0));
        float maxRatio = max(uLinearMaxValue, 2.0);
        vec3 ratio = (linOut + vec3(0.0001)) / (sdrLin + vec3(0.0001));
        vec3 logGain = log2(clamp(ratio, vec3(1.0), vec3(maxRatio))) / log2(maxRatio);
        fragColor = vec4(clamp(logGain, vec3(0.0), vec3(1.0)), 1.0);
        return;
    } else if (uPhotoOutputMode == 1) {
        // SDR sRGB display output (JPEG & Ultra HDR base)
        vec3 linSrgb = max(uWorkingToOutputGamut * linearRgb, vec3(0.0));
        vec3 encodedSrgb = encodeSrgb(toneMapSdrFilmic(linSrgb));
        if (uLut3dEnabled != 0 && uLut3dIntensity > 0.001) {
            vec3 logBasis = clamp(applyTransferCurve(linearRgb), vec3(0.0), vec3(1.0));
            vec3 span = max(uLut3dDomainMax - uLut3dDomainMin, vec3(1e-5));
            vec3 normCoord = clamp((logBasis - uLut3dDomainMin) / span, vec3(0.0), vec3(1.0));
            float scale = (uLut3dSize - 1.0) / max(uLut3dSize, 1.0);
            float offset = 0.5 / max(uLut3dSize, 1.0);
            vec3 lutRgb = texture(uLut3dTex, normCoord * scale + offset).rgb;
            encodedSrgb = clamp(mix(encodedSrgb, lutRgb, uLut3dIntensity), vec3(0.0), vec3(1.0));
        }
        fragColor = vec4(encodedSrgb, 1.0);
        return;
    } else if (uPhotoOutputMode == 2) {
        // HDR10 SMPTE ST 2084 PQ BT.2020 output
        vec3 lin2020 = max(uWorkingToOutputGamut * linearRgb, vec3(0.0));
        vec3 encodedPq = encodePq(lin2020);
        fragColor = vec4(clamp(encodedPq, vec3(0.0), vec3(1.0)), 1.0);
        return;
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
