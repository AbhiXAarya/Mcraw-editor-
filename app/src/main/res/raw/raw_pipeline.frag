#version 320 es
precision highp float;
precision highp int;
precision highp usampler2D;

in vec2 vUv;
out vec4 fragColor;

// Lossless 16-bit integer RAW Bayer plane uploaded as GL_R16UI
uniform usampler2D uRawBayerTex;
uniform ivec2 uImageSize;

// 0 = RGGB, 1 = GRBG, 2 = GBRG, 3 = BGGR
uniform int uBayerPattern;

// Sensor calibration
uniform vec4 uBlackLevel;       // [R, Gr, Gb, B] or 2x2 tile order
uniform float uWhiteLevel;
uniform vec3 uAsShotNeutral;    // DNG AsShotNeutral (inverse WB multipliers)
uniform float uExposureScale;   // Linear exposure multiplier (e.g. pow(2, baselineExposureEv))

// RAW highlight reconstruction control (on/off; full 1-ch & 2-ch recovery when enabled)
uniform int uHighlightRecoveryEnabled;

// Color pipeline matrices (column-major for GLSL)
// uCamToTargetGamut = (XYZ_D65 -> TargetGamut) * (CamRGB -> XYZ_D65)
uniform mat3 uCamToTargetGamut;

// Optional Adobe DNG Camera Profile (.dcp) 3D HSV Look/HueSat table
uniform int uDcpHsvEnabled;
uniform highp sampler3D uDcpHsvTex;
uniform vec3 uDcpHsvDims; // (hueDivs, satDivs, valDivs)

// Optional LinearRaw RGB DNG input (e.g., ProRAW or RawCine-exported .dng)
uniform int uIsLinearRgb;
uniform highp usampler2D uLinearRgbTex;

// Returns sensor color channel at integer pixel coord: 0 = R, 1 = G, 2 = B
int getBayerChannel(ivec2 p) {
    int phase = (p.x & 1) | ((p.y & 1) << 1);
    if (uBayerPattern == 0) {         // RGGB
        const int map[4] = int[4](0, 1, 1, 2);
        return map[phase];
    } else if (uBayerPattern == 1) {  // GRBG
        const int map[4] = int[4](1, 0, 2, 1);
        return map[phase];
    } else if (uBayerPattern == 2) {  // GBRG
        const int map[4] = int[4](1, 2, 0, 1);
        return map[phase];
    } else {                          // BGGR
        const int map[4] = int[4](2, 1, 1, 0);
        return map[phase];
    }
}

float getBlackLevel(ivec2 p) {
    int phase = (p.x & 1) | ((p.y & 1) << 1);
    return uBlackLevel[phase];
}

// Clamped raw normalized sample [0 .. ~1+] prior to white balance
float fetchRawNorm(ivec2 p) {
    ivec2 clamped = clamp(p, ivec2(0), uImageSize - ivec2(1));
    float rawVal = float(texelFetch(uRawBayerTex, clamped, 0).r);
    float bl = getBlackLevel(clamped);
    float denom = max(uWhiteLevel - bl, 1.0);
    return max(0.0, (rawVal - bl) / denom);
}

// Raw white-balanced sample plus sensor clip tracking
float fetchRawWb(ivec2 p, out float normRaw) {
    normRaw = fetchRawNorm(p);
    int ch = getBayerChannel(p);
    float wbGain = 1.0 / max(uAsShotNeutral[ch], 1e-4);
    // Normalize green gain to 1.0 so highlight ceiling stays anchored to sensor saturation
    float greenGain = 1.0 / max(uAsShotNeutral.g, 1e-4);
    return normRaw * (wbGain / greenGain);
}

// ---------------------------------------------------------------------------
// Malvar-He-Cutler (2004) 5x5 gradient-corrected linear Bayer demosaicing
// Returns pre-color-matrix linear camera RGB at integer pixel coordinate p.
// ---------------------------------------------------------------------------
vec3 demosaicMalvarHeCutler(ivec2 p) {
    float dummy;
    float c  = fetchRawWb(p, dummy);
    float l1 = fetchRawWb(p + ivec2(-1,  0), dummy);
    float r1 = fetchRawWb(p + ivec2( 1,  0), dummy);
    float t1 = fetchRawWb(p + ivec2( 0, -1), dummy);
    float b1 = fetchRawWb(p + ivec2( 0,  1), dummy);

    float tl = fetchRawWb(p + ivec2(-1, -1), dummy);
    float tr = fetchRawWb(p + ivec2( 1, -1), dummy);
    float bl = fetchRawWb(p + ivec2(-1,  1), dummy);
    float br = fetchRawWb(p + ivec2( 1,  1), dummy);

    float l2 = fetchRawWb(p + ivec2(-2,  0), dummy);
    float r2 = fetchRawWb(p + ivec2( 2,  0), dummy);
    float t2 = fetchRawWb(p + ivec2( 0, -2), dummy);
    float b2 = fetchRawWb(p + ivec2( 0,  2), dummy);

    int ch = getBayerChannel(p);

    if (ch == 0) {
        // Red pixel site
        float g = (4.0 * c + 2.0 * (l1 + r1 + t1 + b1) - (l2 + r2 + t2 + b2)) * 0.125;
        float b = (6.0 * c + 2.0 * (tl + tr + bl + br) - 1.5 * (l2 + r2 + t2 + b2)) * 0.125;
        return vec3(c, max(0.0, g), max(0.0, b));
    } else if (ch == 2) {
        // Blue pixel site
        float g = (4.0 * c + 2.0 * (l1 + r1 + t1 + b1) - (l2 + r2 + t2 + b2)) * 0.125;
        float r = (6.0 * c + 2.0 * (tl + tr + bl + br) - 1.5 * (l2 + r2 + t2 + b2)) * 0.125;
        return vec3(max(0.0, r), max(0.0, g), c);
    } else {
        // Green pixel site: distinguish R-row vs B-row by checking horizontal neighbor
        int leftCh = getBayerChannel(p + ivec2(-1, 0));
        bool onRedRow = (leftCh == 0);

        float horizMajor = (5.0 * c + 4.0 * (l1 + r1) - (l2 + r2 + tl + tr + bl + br) + 0.5 * (t2 + b2)) * 0.125;
        float vertMajor  = (5.0 * c + 4.0 * (t1 + b1) - (t2 + b2 + tl + tr + bl + br) + 0.5 * (l2 + r2)) * 0.125;

        if (onRedRow) {
            return vec3(max(0.0, horizMajor), c, max(0.0, vertMajor));
        } else {
            return vec3(max(0.0, vertMajor), c, max(0.0, horizMajor));
        }
    }
}

// ---------------------------------------------------------------------------
// RAW Highlight Reconstruction (1-channel AND 2-channel clipped recovery)
// Handles:
//   - 1 channel clipped  (e.g., G clipped, R & B valid) -> ratio propagation
//   - 2 channels clipped (e.g., R & G clipped, only B valid; or G & B clipped)
//       -> anchors both clipped channels from the surviving unclipped channel
//          plus local unclipped chromaticity ratios so skies/sun cores keep
//          true color instead of turning yellow/magenta/cyan.
//   - 3 channels clipped -> smooth neutral rolloff preserving peak headroom.
// ---------------------------------------------------------------------------
vec3 reconstructHighlights(vec3 rgb, ivec2 p) {
    float greenGain = 1.0 / max(uAsShotNeutral.g, 1e-4);
    vec3 wbRatio = (1.0 / max(uAsShotNeutral, vec3(1e-4))) / greenGain;

    // Soft clip threshold per white-balanced channel (96% of sensor ceiling)
    vec3 clipLimit = wbRatio * 0.96;
    vec3 clipMask = smoothstep(clipLimit * 0.82, clipLimit, rgb);
    vec3 validMask = vec3(1.0) - clipMask;

    float clippedCountF = clipMask.r + clipMask.g + clipMask.b;
    if (clippedCountF <= 1e-4) {
        return rgb;
    }

    // Gather reliable unclipped local RGB ratios from 7x7 Bayer neighborhood
    vec3 neighSum = vec3(0.0);
    vec3 neighWeight = vec3(0.0);

    for (int dy = -3; dy <= 3; ++dy) {
        for (int dx = -3; dx <= 3; ++dx) {
            ivec2 q = p + ivec2(dx, dy);
            float rawN = fetchRawNorm(q);
            int ch = getBayerChannel(q);
            float wbVal = rawN * wbRatio[ch];

            // Use only solidly exposed, strictly unclipped samples for chromaticity
            if (rawN < 0.92 && rawN > 0.05) {
                float w = 1.0 / (1.0 + float(dx * dx + dy * dy));
                neighSum[ch] += wbVal * w;
                neighWeight[ch] += w;
            }
        }
    }

    bool haveR = neighWeight.r > 1e-4;
    bool haveG = neighWeight.g > 1e-4;
    bool haveB = neighWeight.b > 1e-4;
    int haveCount = (haveR ? 1 : 0) + (haveG ? 1 : 0) + (haveB ? 1 : 0);

    vec3 localAvg = vec3(
        haveR ? (neighSum.r / neighWeight.r) : rgb.r,
        haveG ? (neighSum.g / neighWeight.g) : rgb.g,
        haveB ? (neighSum.b / neighWeight.b) : rgb.b
    );

    float avgLum = max(localAvg.r + localAvg.g + localAvg.b, 1e-4);
    vec3 chroma = localAvg / avgLum;
    float maxChroma = max(chroma.r, max(chroma.g, chroma.b));
    vec3 normalizedRatio = (maxChroma > 1e-4) ? (chroma / maxChroma) : vec3(1.0);

    float peakVal = max(rgb.r, max(rgb.g, rgb.b));
    vec3 neutralTarget = vec3(peakVal);
    vec3 recovered = rgb;

    // Count strictly clipped channels to choose 1-ch vs 2-ch vs 3-ch solver
    bool rClip = clipMask.r > 0.25;
    bool gClip = clipMask.g > 0.25;
    bool bClip = clipMask.b > 0.25;
    int numClipped = (rClip ? 1 : 0) + (gClip ? 1 : 0) + (bClip ? 1 : 0);

    if (numClipped == 1) {
        // 1-channel recovery: anchor directly on the two unclipped channels
        float anchorWeight = validMask.r + validMask.g + validMask.b;
        float anchorSum =
            rgb.r * validMask.r +
            rgb.g * validMask.g +
            rgb.b * validMask.b;
        float ratioSum =
            normalizedRatio.r * validMask.r +
            normalizedRatio.g * validMask.g +
            normalizedRatio.b * validMask.b;
        float reconstructedLum = (ratioSum > 1e-4 && anchorWeight > 0.2)
            ? (anchorSum / ratioSum)
            : peakVal;
        vec3 candidate = max(rgb, normalizedRatio * reconstructedLum);
        recovered = mix(rgb, candidate, clipMask);
    } else if (numClipped == 2) {
        // 2-channel recovery: reconstruct BOTH clipped channels from the surviving
        // unclipped anchor channel + local unclipped chromaticity ratios.
        // If one or both clipped channels have no unclipped neighbors in the 7x7 window,
        // blend smoothly toward neutral white instead of biasing to WB ceiling multipliers.
        int anchorCh = !rClip ? 0 : (!gClip ? 1 : 2);
        float anchorVal = rgb[anchorCh];
        float anchorHeadroom = clamp(1.0 - clipMask[anchorCh], 0.0, 1.0);
        float blendMask = max(clipMask.r, max(clipMask.g, clipMask.b));

        if (haveCount == 3) {
            float anchorRatio = max(normalizedRatio[anchorCh], 0.12);
            float extrapolatedPeak = max(peakVal, anchorVal / anchorRatio);
            extrapolatedPeak = min(extrapolatedPeak, peakVal * 3.5);

            vec3 twoChCandidate = vec3(
                rClip ? max(rgb.r, extrapolatedPeak * normalizedRatio.r) : rgb.r,
                gClip ? max(rgb.g, extrapolatedPeak * normalizedRatio.g) : rgb.g,
                bClip ? max(rgb.b, extrapolatedPeak * normalizedRatio.b) : rgb.b
            );

            float blendToNeutral = smoothstep(0.65, 1.0, 1.0 - anchorHeadroom) * 0.55;
            vec3 target = mix(twoChCandidate, vec3(extrapolatedPeak), blendToNeutral);
            recovered = mix(rgb, target, blendMask);
        } else {
            // Deep inside a clipped region with no reliable hue for a clipped channel:
            // lift both clipped channels coherently to neutral peak without false magenta/yellow cast.
            float neutralLevel = max(peakVal, anchorVal);
            vec3 target = vec3(
                rClip ? max(rgb.r, neutralLevel) : mix(rgb.r, neutralLevel, smoothstep(0.6, 1.0, 1.0 - anchorHeadroom)),
                gClip ? max(rgb.g, neutralLevel) : mix(rgb.g, neutralLevel, smoothstep(0.6, 1.0, 1.0 - anchorHeadroom)),
                bClip ? max(rgb.b, neutralLevel) : mix(rgb.b, neutralLevel, smoothstep(0.6, 1.0, 1.0 - anchorHeadroom))
            );
            recovered = mix(rgb, target, blendMask);
        }
    } else {
        // All 3 channels clipped: blend toward neutral white while preserving available hue ratio
        float allClip = clipMask.r * clipMask.g * clipMask.b;
        float blendMask = max(clipMask.r, max(clipMask.g, clipMask.b));
        vec3 ratioLift = (haveCount == 3)
            ? max(rgb, normalizedRatio * peakVal * 1.15)
            : neutralTarget * 1.15;
        vec3 target = mix(ratioLift, neutralTarget * 1.15, clamp(allClip * 0.85, 0.0, 1.0));
        recovered = mix(rgb, target, blendMask);
    }

    // Clamp safely inside linear float16 headroom
    return clamp(recovered, vec3(0.0), vec3(64.0));
}

// ---------------------------------------------------------------------------
// Adobe DNG Camera Profile (.dcp) 3D HSV LookTable / HueSatMap application
// ---------------------------------------------------------------------------
vec3 rgbToHsv(vec3 c) {
    vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
    vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
    vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
    float d = q.x - min(q.w, q.y);
    float e = 1.0e-6;
    return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
}

vec3 hsvToRgb(vec3 c) {
    vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
    vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
    return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
}

vec3 applyDcpHsvTable(vec3 linearRgb) {
    vec3 hsv = rgbToHsv(max(linearRgb, vec3(0.0)));
    // Normalized texture coordinates: hue wraps [0,1), sat & val use half-texel clamping
    float valNorm = clamp(hsv.z / (1.0 + hsv.z), 0.0, 1.0); // Smoothly maps HDR values into table [0..1]
    float u = hsv.x;
    float v = (hsv.y * (uDcpHsvDims.y - 1.0) + 0.5) / max(uDcpHsvDims.y, 1.0);
    float w = (valNorm * (uDcpHsvDims.z - 1.0) + 0.5) / max(uDcpHsvDims.z, 1.0);

    vec3 delta = texture(uDcpHsvTex, vec3(u, v, w)).rgb;
    hsv.x = fract(hsv.x + delta.r);
    hsv.y = clamp(hsv.y * delta.g, 0.0, 1.0);
    hsv.z = max(0.0, hsv.z * delta.b);
    return hsvToRgb(hsv);
}

void main() {
    ivec2 px = ivec2(clamp(vUv * vec2(uImageSize), vec2(0.0), vec2(uImageSize - ivec2(1))));

    vec3 camRgb;
    if (uIsLinearRgb != 0) {
        vec3 lin = vec3(texelFetch(uLinearRgbTex, px, 0).rgb) / 65535.0;
        float greenGain = 1.0 / max(uAsShotNeutral.g, 1e-4);
        vec3 wbRatio = (1.0 / max(uAsShotNeutral, vec3(1e-4))) / greenGain;
        camRgb = max(lin * wbRatio, vec3(0.0));
    } else {
        camRgb = demosaicMalvarHeCutler(px);
        if (uHighlightRecoveryEnabled != 0) {
            camRgb = reconstructHighlights(camRgb, px);
        }
    }

    // Apply DCP HueSatMap / LookTable in linear working space before gamut mapping
    vec3 scaledCamRgb = camRgb * uExposureScale;
    if (uDcpHsvEnabled != 0) {
        scaledCamRgb = applyDcpHsvTable(scaledCamRgb);
    }

    // Transform linear camera RGB -> CIE XYZ D65 -> Target Wide Gamut (Rec.2020 / AWG3 / DWG)
    vec3 linearWideGamut = uCamToTargetGamut * scaledCamRgb;

    // Clamp extreme negative out-of-gamut excursions gently while preserving wide-gamut headroom
    fragColor = vec4(max(linearWideGamut, vec3(0.0)), 1.0);
}
