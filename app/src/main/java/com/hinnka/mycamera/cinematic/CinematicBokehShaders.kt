package com.hinnka.mycamera.cinematic

/**
 * GLSL ES 3.0 sources of the real-time cinematic bokeh. All passes use the app's
 * `Shaders.SIMPLE_VERTEX_SHADER` (aPosition / aTexCoord -> vTexCoord).
 *
 * Pipeline per frame (see CinematicBokehGl):
 *   1. PREPARE   full-res colour + depth  -> working-res RGBA16F: rgb = colour, a = SIGNED circle of confusion
 *                (px at working resolution; negative = in front of the focus plane, positive = behind it).
 *   2. TILE_MAX  working texture          -> max |CoC| per 16x16 tile (lets sharp areas skip the gather).
 *   3. GATHER    working + tile           -> two-layer (near / far) disc gather with occlusion rules.
 *   4. COMPOSITE full-res sharp + blurred -> final frame; in-focus pixels stay bit-exact sharp.
 *
 * Signed CoC is monotonic with distance from the focus plane, so it doubles as the depth ordering.
 */
internal object CinematicBokehShaders {

    /** Pass 1. Joint-bilateral depth upsampling + circle of confusion. */
    val PREPARE = """
        #version 300 es
        precision highp float;
        precision highp int;
        in vec2 vTexCoord;
        out vec4 fragColor;
        uniform sampler2D uColor;
        uniform highp sampler2D uDepthPrev;
        uniform highp sampler2D uDepthCurr;
        uniform float uDepthBlend;
        uniform vec2 uSrcTexel;
        uniform vec2 uSrcPerWork;
        uniform vec2 uDepthSize;
        uniform float uFocusDisparity;
        uniform float uSlab;
        uniform float uCocScale;
        uniform float uDepthSoftRange;
        uniform float uGuideSigma;

        float fetchDepth(ivec2 t) {
            float a = texelFetch(uDepthPrev, t, 0).r;
            float b = texelFetch(uDepthCurr, t, 0).r;
            return mix(a, b, uDepthBlend);
        }

        void main() {
            vec2 o = 0.25 * uSrcPerWork * uSrcTexel;
            vec3 center = 0.25 * (
                texture(uColor, vTexCoord + vec2(-o.x, -o.y)).rgb +
                texture(uColor, vTexCoord + vec2( o.x, -o.y)).rgb +
                texture(uColor, vTexCoord + vec2(-o.x,  o.y)).rgb +
                texture(uColor, vTexCoord + vec2( o.x,  o.y)).rgb);

            // Depth rows are stored top-down; image v points up.
            vec2 duv = vec2(vTexCoord.x, 1.0 - vTexCoord.y);
            vec2 dp = duv * uDepthSize - 0.5;
            ivec2 base = ivec2(floor(dp + 0.5));
            ivec2 dsz = ivec2(uDepthSize);
            float sum = 0.0;
            float wsum = 0.0;
            float inv2s = 1.0 / (2.0 * uGuideSigma * uGuideSigma);
            for (int j = -1; j <= 1; j++) {
                for (int i = -1; i <= 1; i++) {
                    ivec2 t = clamp(base + ivec2(i, j), ivec2(0), dsz - 1);
                    vec2 tuv = (vec2(t) + 0.5) / uDepthSize;
                    vec3 g = texture(uColor, vec2(tuv.x, 1.0 - tuv.y)).rgb;
                    vec2 sd = vec2(t) - dp;
                    float ws = exp(-dot(sd, sd) / (2.0 * 0.8 * 0.8));
                    vec3 gd = g - center;
                    float w = ws * exp(-dot(gd, gd) * inv2s);
                    sum += fetchDepth(t) * w;
                    wsum += w;
                }
            }
            float d = wsum > 1e-4 ? sum / wsum : fetchDepth(clamp(base, ivec2(0), dsz - 1));

            float diff = d - uFocusDisparity;               // > 0: nearer than the focus plane
            // The foreground gets a wider sharp band and a little less blur, so hands and hair stay natural.
            float slab = diff > 0.0 ? uSlab * 1.25 : uSlab;
            float mag = smoothstep(slab, slab + max(uDepthSoftRange, 1e-3), abs(diff));
            float coc = uCocScale * mag * (diff > 0.0 ? 0.84 : 1.0);
            // Blur in linear light so that bright points keep their energy.
            fragColor = vec4(pow(center, vec3(2.2)), diff > 0.0 ? -coc : coc);
        }
    """.trimIndent()

    /** Pass 2. Largest |CoC| inside each tile. */
    val TILE_MAX = """
        #version 300 es
        precision highp float;
        precision highp int;
        in vec2 vTexCoord;
        out vec4 fragColor;
        uniform sampler2D uWork;
        uniform ivec2 uWorkSize;
        uniform int uTilePx;
        void main() {
            ivec2 origin = ivec2(gl_FragCoord.xy) * uTilePx;
            float m = 0.0;
            for (int j = 0; j < 16; j++) {
                if (j >= uTilePx) break;
                for (int i = 0; i < 16; i++) {
                    if (i >= uTilePx) break;
                    ivec2 p = min(origin + ivec2(i, j), uWorkSize - 1);
                    m = max(m, abs(texelFetch(uWork, p, 0).a));
                }
            }
            fragColor = vec4(m, 0.0, 0.0, 1.0);
        }
    """.trimIndent()

    /**
     * Pass 3. Two-layer gather.
     *  - Every source pixel spreads over a disc of its own |CoC|. Per target we estimate that sum with a
     *    golden-angle spiral (Monte Carlo), weight 1/area so energy is conserved, and test coverage per sample.
     *  - Sources behind the target are limited to twice the target's own blur (no halo around sharp subjects).
     *  - Sources in front of the focus plane form a NEAR layer with an alpha (how much of the target's disc they
     *    cover) and are composited over the FAR/in-focus layer.
     * Output: rgb = blurred colour, a = how much of the pixel differs from the sharp frame (blend mask).
     */
    val GATHER = """
        #version 300 es
        precision highp float;
        precision highp int;
        in vec2 vTexCoord;
        out vec4 fragColor;
        uniform sampler2D uWork;
        uniform sampler2D uTile;
        uniform ivec2 uWorkSize;
        uniform ivec2 uTileSize;
        uniform int uTilePx;
        uniform int uSamples;
        uniform float uHighlight;
        uniform int uBlades;
        uniform float uBladeRotation;
        uniform int uStyle; // 0 round, 1 swirly (cat eye), 2 anamorphic, 3 polygon

        const float GOLDEN = 2.39996323;
        const float PI = 3.14159265;

        float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

        void main() {
            ivec2 ip = ivec2(gl_FragCoord.xy);
            vec4 c0 = texelFetch(uWork, ip, 0);
            float cocC = c0.a;

            ivec2 tp = ip / uTilePx;
            float R = 0.0;
            for (int j = -1; j <= 1; j++) {
                for (int i = -1; i <= 1; i++) {
                    ivec2 t = clamp(tp + ivec2(i, j), ivec2(0), uTileSize - 1);
                    R = max(R, texelFetch(uTile, t, 0).r);
                }
            }
            if (R < 0.75) {
                fragColor = vec4(c0.rgb, 0.0);
                return;
            }

            float noise = fract(52.9829189 * fract(dot(vec2(ip), vec2(0.06711056, 0.00583715))));
            float noise2 = fract(sin(dot(vec2(ip), vec2(12.9898, 78.233))) * 43758.5453);
            float ang0 = noise * 2.0 * PI;
            vec2 fromCentre = vec2(ip) + 0.5 - 0.5 * vec2(uWorkSize);
            vec2 radial = fromCentre / max(length(fromCentre), 1e-3);
            vec2 tangent = vec2(-radial.y, radial.x);
            float edge = clamp(2.0 * length(fromCentre) / length(vec2(uWorkSize)), 0.0, 1.0);
            float N = float(uSamples);
            float k = R * R / N;

            vec3 nearAcc = vec3(0.0);
            float nearWb = 0.0;
            float nearW0 = 0.0;
            vec3 farAcc = vec3(0.0);
            float farWb = 0.0;
            float farW0 = 0.0;

            for (int i = 0; i < 64; i++) {
                if (i >= uSamples) break;
                float r = R * sqrt((float(i) + 0.5 + (noise2 - 0.5) * 0.9) / N);
                float a = ang0 + float(i) * GOLDEN;
                float shape = 1.0;
                if (uBlades >= 3) {
                    float seg = 2.0 * PI / float(uBlades);
                    float aa = mod(a - uBladeRotation, seg) - 0.5 * seg;
                    shape = cos(0.5 * seg) / cos(aa);
                }
                vec2 off = vec2(cos(a), sin(a)) * (r * shape);
                if (uStyle == 1) {
                    off = radial * (dot(off, radial) * (1.0 - 0.55 * edge))
                        + tangent * (dot(off, tangent) * (1.0 + 0.15 * edge));
                } else if (uStyle == 2) {
                    off.x *= 0.55;
                }
                ivec2 sp = clamp(ip + ivec2(floor(off + 0.5)), ivec2(0), uWorkSize - 1);
                vec4 s = texelFetch(uWork, sp, 0);
                float sC = s.a;
                float sR = abs(sC);
                if (sC > cocC) sR = min(sR, 2.0 * abs(cocC));
                float dist = r; // coverage is tested in the unshaped disc
                float m = smoothstep(dist - 0.5, dist + 0.5, sR);
                float area = max(sR, 0.5);
                area *= area;
                float boost = 1.0 + uHighlight * 24.0 * smoothstep(0.55, 1.0, luma(s.rgb));
                float w0 = m / area;
                if (sC < -0.5) {
                    nearAcc += s.rgb * (w0 * boost);
                    nearWb += w0 * boost;
                    nearW0 += w0;
                } else {
                    farAcc += s.rgb * (w0 * boost);
                    farWb += w0 * boost;
                    farW0 += w0;
                }
            }

            // The target pixel is itself a source of exactly one pixel's worth of area.
            float wc = 1.0 / max(cocC * cocC, 0.25);
            float nearAlphaRaw = k * nearW0;
            float farWeightRaw = k * farW0;
            vec3 nearSum = k * nearAcc;
            float nearWeightB = k * nearWb;
            vec3 farSum = k * farAcc;
            float farWeightB = k * farWb;
            if (cocC < -0.5) {
                nearAlphaRaw += wc;
                nearSum += c0.rgb * wc;
                nearWeightB += wc;
            } else {
                farWeightRaw += wc;
                farSum += c0.rgb * wc;
                farWeightB += wc;
            }
            float nearAlpha = clamp(nearAlphaRaw, 0.0, 1.0);
            vec3 nearColor = nearWeightB > 1e-5 ? nearSum / nearWeightB : c0.rgb;
            vec3 farColor = farWeightB > 1e-5 ? farSum / farWeightB : c0.rgb;
            vec3 outc = mix(farColor, nearColor, nearAlpha);

            float spillFar = farWeightRaw > 1e-5 ? (k * farW0) / farWeightRaw : 0.0;
            float blend = max(max(nearAlpha, spillFar), smoothstep(0.5, 1.5, abs(cocC)));
            fragColor = vec4(outc, clamp(blend, 0.0, 1.0));
        }
    """.trimIndent()

    /**
     * Pass 3b / 3c. Separable edge-aware smoothing of the gather output (run horizontally, then vertically).
     * The gather uses a limited number of samples, so wide discs carry sampling noise; the smoothing width grows
     * with the local blur radius, and neighbours with a clearly different CoC (silhouettes) are excluded.
     */
    val SMOOTH = """
        #version 300 es
        precision highp float;
        precision highp int;
        in vec2 vTexCoord;
        out vec4 fragColor;
        uniform sampler2D uBlurred;
        uniform sampler2D uWork;
        uniform ivec2 uWorkSize;
        uniform ivec2 uDir;
        void main() {
            ivec2 ip = ivec2(gl_FragCoord.xy);
            vec4 c = texelFetch(uBlurred, ip, 0);
            float cocC = texelFetch(uWork, ip, 0).a;
            float amount = smoothstep(2.0, 8.0, abs(cocC));
            if (c.a < 0.02 || amount <= 0.0) {
                fragColor = c;
                return;
            }
            float sigma = mix(0.8, 3.0, smoothstep(4.0, 20.0, abs(cocC)));
            float cocTol = 2.5 + 0.15 * abs(cocC);
            vec4 acc = vec4(0.0);
            float wsum = 0.0;
            for (int t = -6; t <= 6; t++) {
                ivec2 p = clamp(ip + uDir * t, ivec2(0), uWorkSize - 1);
                float dc = texelFetch(uWork, p, 0).a - cocC;
                float w = exp(-float(t * t) / (2.0 * sigma * sigma)) * exp(-dc * dc / (2.0 * cocTol * cocTol));
                acc += texelFetch(uBlurred, p, 0) * w;
                wsum += w;
            }
            fragColor = mix(c, acc / max(wsum, 1e-5), amount);
        }
    """.trimIndent()

    /** Pass 4. Sharp full-resolution frame wherever nothing was blurred. */
    val COMPOSITE = """
        #version 300 es
        precision highp float;
        in vec2 vTexCoord;
        out vec4 fragColor;
        uniform sampler2D uColor;
        uniform sampler2D uBlurred;
        uniform sampler2D uWork;
        void main() {
            vec3 sharp = texture(uColor, vTexCoord).rgb;
            // Edge-aware upsampling: prefer blurred neighbours whose colour matches this full resolution pixel,
            // which keeps the outline of a sharp subject free of halos.
            vec2 texel = 1.0 / vec2(textureSize(uBlurred, 0));
            vec3 linearSharp = pow(sharp, vec3(2.2));
            vec4 acc = vec4(0.0);
            float wsum = 0.0;
            for (int i = 0; i < 5; i++) {
                vec2 o = i == 0 ? vec2(0.0) : vec2(i == 1 ? -1.0 : (i == 2 ? 1.0 : 0.0), i == 3 ? -1.0 : (i == 4 ? 1.0 : 0.0));
                vec2 uv = vTexCoord + o * texel;
                vec3 diff = sqrt(max(texture(uWork, uv).rgb, 0.0)) - sqrt(linearSharp);
                float w = (i == 0 ? 1.0 : 0.7) * exp(-dot(diff, diff) * 60.0) + 1e-4;
                acc += texture(uBlurred, uv) * w;
                wsum += w;
            }
            vec4 b = acc / wsum;
            float a = smoothstep(0.02, 0.35, b.a);
            fragColor = vec4(mix(sharp, pow(max(b.rgb, 0.0), vec3(1.0 / 2.2)), a), 1.0);
        }
    """.trimIndent()

    /** Small RGBA8 copy of the frame for the depth model (rows are flipped on the CPU). */
    val AI_DOWNSCALE = """
        #version 300 es
        precision highp float;
        in vec2 vTexCoord;
        out vec4 fragColor;
        uniform sampler2D uColor;
        uniform vec2 uSrcTexel;
        uniform vec2 uSrcPerDst;
        void main() {
            vec2 o = 0.25 * uSrcPerDst * uSrcTexel;
            vec3 c = 0.25 * (
                texture(uColor, vTexCoord + vec2(-o.x, -o.y)).rgb +
                texture(uColor, vTexCoord + vec2( o.x, -o.y)).rgb +
                texture(uColor, vTexCoord + vec2(-o.x,  o.y)).rgb +
                texture(uColor, vTexCoord + vec2( o.x,  o.y)).rgb);
            fragColor = vec4(c, 1.0);
        }
    """.trimIndent()
}
