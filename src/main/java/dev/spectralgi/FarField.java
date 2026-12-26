package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.FogShape;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.world.Heightmap;
import net.minecraft.world.chunk.WorldChunk;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import static org.lwjgl.opengl.GL33C.*;

/**
 * Far field: what lies beyond the traced sections (vanilla's rasterized terrain) is re-lit in a screen pass with a small
 * lighting model whose parameters are fitted every frame to the path-traced near field.
 *
 * Model (display-linear, per colour channel c): T_c = a_c (A_c + B_c n.y + S_c s), where
 *   a = vanilla's colour with its fog and face shading removed (texture x tint x lightmap x vanilla AO),
 *   n = the face normal (from vanilla's depth, snapped to the block axes),
 *   s = max(0, n.L) x V, the sun (moon at night) with V a shadow test against the world's height map (MOTION_BLOCKING,
 *       leaves included, uploaded around the camera).
 * A (ambient), B (sky above vs. ground below) and S (direct light) are found by least squares over the traced pixels
 * (where both images exist): the same model evaluated in the near field is matched to the path tracer's own result, so
 * exposure, sky colour, sun colour, the average bounce light and the light look all carry over and the seam between the
 * traced and the raster region closes. The far field keeps vanilla's geometry and textures and gets directional sunlight
 * with terrain and canopy shadows instead of vanilla's fixed face shading.
 * The fit is read back asynchronously (one frame late) and smoothed over frames; until the first fit vanilla stays.
 */
final class FarField {
    static volatile boolean enabled = Settings.flag("farField", true);
    private static final boolean MATCH_NIGHT = Settings.flag("farNight", true);
    static final boolean MATCH_BLOOM = Settings.flag("farBloom", true);
    private static final int HEIGHT_SIZE = 1024, GRID_X = 48, GRID_Y = 30, TARGETS = 3, SUMS = 10;
    private static final int CHUNKS_PER_FRAME = Settings.integer("farFieldChunks", 48, 4, 1024);

    private static final String VERTEX = """
            #version 330 core
            out vec2 uv;
            void main() {
                vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                uv = p;
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
            """;
    private static final String COMMON = """
            #version 330 core
            uniform sampler2D vanillaColor;   // copy of vanilla's opaque terrain
            uniform sampler2D glowPlate;
            uniform bool useGlow;
            uniform sampler2D vanillaDepth;
            uniform sampler2D traced;         // premultiplied RGBA8 (display encoded)
            uniform sampler2D tracedDepth;    // first-hit view depth (1e4 = sky / nothing)
            uniform sampler2D heights;        // first free y per column
            uniform mat4 invViewProj;         // clip -> camera-relative world
            uniform vec3 forward;             // camera forward (view depth = dot(p, forward))
            uniform vec2 heightOrigin;        // camera-relative x, z of the height map's texel (0, 0) corner
            uniform float cameraY, heightTop;
            uniform vec3 keyDir;              // sun, or the moon at night
            uniform vec4 fogColor;
            uniform vec2 fogRange;
            uniform float opaqueEnd;
            uniform int fogShape, useTracedDepth;
            uniform vec2 screen;              // vanilla framebuffer size
            uniform vec3 boxMin, boxMax;      // camera-relative box of the traced sections
            uniform vec2 cover;               // traced coverage radius and its fade band (blocks)

            vec3 positionAt(ivec2 p) {
                float d = texelFetch(vanillaDepth, p, 0).r;
                vec4 c = invViewProj * vec4((vec2(p) + 0.5) / screen * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
                return c.xyz / c.w;
            }
            // Face normal from the depth of the neighbours (the side with the smaller step), snapped to the block axes.
            vec3 normalAt(ivec2 p, vec3 here) {
                ivec2 m = ivec2(screen) - 1;
                vec3 r = positionAt(min(p + ivec2(1, 0), m)), l = positionAt(max(p - ivec2(1, 0), ivec2(0)));
                vec3 u = positionAt(min(p + ivec2(0, 1), m)), d = positionAt(max(p - ivec2(0, 1), ivec2(0)));
                float lh = length(here);
                vec3 dx = abs(length(r) - lh) < abs(length(l) - lh) ? r - here : here - l;
                vec3 dy = abs(length(u) - lh) < abs(length(d) - lh) ? u - here : here - d;
                vec3 n = cross(dx, dy);
                if (dot(n, here) > 0.0) n = -n;
                vec3 a = abs(n);
                if (a.y >= a.x && a.y >= a.z) return vec3(0.0, sign(n.y), 0.0);
                if (a.x >= a.z) return vec3(sign(n.x), 0.0, 0.0);
                return vec3(0.0, 0.0, sign(n.z));
            }
            // Vanilla's directional block shading (overworld): up 1, down .5, north / south .8, east / west .6.
            float faceShade(vec3 n) { return n.y > 0.5 ? 1.0 : n.y < -0.5 ? 0.5 : abs(n.z) > 0.5 ? 0.8 : 0.6; }
            float fogAmount(vec3 p) {
                float d = fogShape == 0 ? length(p) : max(length(p.xz), abs(p.y));
                if (d <= fogRange.x) return 0.0;
                return (d < fogRange.y ? smoothstep(fogRange.x, fogRange.y, d) : 1.0) * fogColor.a;
            }
            float rasterFog(vec3 p) {
                if (opaqueEnd <= fogRange.y) return fogAmount(p);
                float d = fogShape == 0 ? length(p) : max(length(p.xz), abs(p.y));
                return smoothstep(fogRange.x, opaqueEnd, d) * fogColor.a;
            }
            vec3 toLinear(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
            vec3 toSrgb(vec3 c) { return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c)); }
            // SpectralGI's display curve (optics.cuh filmEncode) and its inverse.
            vec3 film(vec3 x) { x = max(x, 0.0); return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0); }
            vec3 unfilm(vec3 y) {
                y = clamp(y, 0.0, 0.985);
                vec3 a = 2.43 * y - 2.51, b = 0.59 * y - 0.03, c = 0.14 * y;
                return (-b - sqrt(max(b * b - 4.0 * a * c, 0.0))) / (2.0 * a);
            }
            // Compare heights before filtering: an averaged height would invent
            // sloping walls in the gaps between adjacent crowns.
            float columnLight(ivec2 cell, float y, float r) {
                float top = texelFetch(heights, cell, 0).r;
                return smoothstep(-r, r, y - top);
            }
            float keyVisibility(vec3 p, vec3 n) {
                if (keyDir.y <= 0.0) return 0.0;
                vec3 q = p + n * 0.05;
                float visibility = 1.0;
                float footprint = clamp(length(p) * 0.5 / screen.y, 0.02, 0.15);
                ivec2 last = textureSize(heights, 0) - 1;
                float t = 0.35, stepLength = 0.5;
                for (int i = 0; i < 56; ++i) {
                    vec3 s = q + keyDir * t;
                    if (s.y + cameraY > heightTop) break;
                    vec2 uv = s.xz - heightOrigin;
                    ivec2 cell = ivec2(floor(uv));
                    if (any(lessThan(cell, ivec2(0))) || any(greaterThan(cell, last))) break;
                    // Contact shadows stay sharp. Widen by the sun's angular
                    // radius with blocker distance, up to a one-column filter.
                    float r = min(0.5, footprint + 0.00465 * t);
                    float y = s.y + cameraY + 0.01;
                    float v = columnLight(cell, y, r);
                    vec2 d = fract(uv) - 0.5;
                    if (max(abs(d.x), abs(d.y)) > 0.5 - r) {
                        ivec2 other = clamp(cell + ivec2(sign(d)), ivec2(0), last);
                        vec2 w = smoothstep(vec2(0.5 - r), vec2(0.5 + r), abs(d));
                        float vx = columnLight(ivec2(other.x, cell.y), y, r);
                        float vz = columnLight(ivec2(cell.x, other.y), y, r);
                        v = mix(mix(v, vx, w.x), mix(vz, columnLight(other, y, r), w.x), w.y);
                    }
                    visibility = min(visibility, v);
                    if (visibility == 0.0) break;
                    t += stepLength; stepLength = min(stepLength * 1.08, 12.0);
                }
                return visibility;
            }
            """;
    private static final String NIGHT = """
            uniform vec3 nightResponse;     // scene strength, adapted foot, exposure
            const vec3 sensor = vec3(.2126, .7152, .0722);
            // Extra gain from the adapted branch of optics.cuh lookNight.
            float nightGain(float y) {
                float amount = nightResponse.x * nightResponse.y * (1.0 - smoothstep(.015, .15, y));
                return amount * .060 / ((y + .002) * (1.0 + y / .050));
            }
            """;
    // Re-lights vanilla's far terrain where the trace has nothing (alpha ~0), before vanilla's own water / glass.
    private static final String SHADE = COMMON + Presenter.ATMOSPHERE + NIGHT + """
            uniform vec3 A, B, S;
            // Keep the chromatic response of optics.cuh lookNight. Add the
            // extra luminance as neutral light so the lift does not amplify
            // colour errors in the vanilla texture and lightmap.
            vec3 terrainColour(vec3 d) {
                if (nightResponse.x <= 0.0) return d;
                float y = dot(d, sensor);
                float mixWeight = 1.0 - smoothstep(.015, .15, y);
                if (nightResponse.y > 0.0 && nightResponse.z > 0.0 && y > .015 && y < .5) {
                    float faint = 1.0 - smoothstep(.005, .014, y / nightResponse.z);
                    float neutral = 1.0 - smoothstep(.24, .68, (d.r - d.b) / y);
                    float shoulder = 1.0 - smoothstep(.16, .5, y);
                    mixWeight += (1.0 - mixWeight) * nightResponse.y * faint * neutral * shoulder;
                }
                vec3 tint = vec3(.82, 1.03, 1.28);
                vec3 colour = mix(d, tint * (y / dot(tint, sensor)), nightResponse.x * mixWeight);
                return nightResponse.z > 0.0 && y < .15 ? colour + vec3(y * nightGain(y)) : colour;
            }
            uniform sampler2D sky;
            uniform int skyValid;
            uniform sampler2D cloudVolume;
            uniform float cloudHeight;
            in vec2 uv;
            out vec4 result;
            // Match raster.h. No interpolation across adjacent atlas tiles.
            vec4 sliceAt(int k) {
                if (k <= 0) return vec4(0.0, 0.0, 0.0, 1.0);
                vec2 border = 1.5 / vec2(textureSize(cloudVolume, 0));
                vec2 local = clamp(uv, border, vec2(1.0) - border);
                int i = min(8, k - 1);
                return texture(cloudVolume, (local + vec2(i % 3, i / 3)) / 3.0);
            }
            vec3 inFront(vec3 p, vec3 color) {
                if (cloudHeight <= 0.0) return color;
                float top = deckBase + cloudHeight;
                if (deckBase >= max(0.0, p.y) || top <= min(0.0, p.y)) return color;
                float distanceToHit = length(p);
                float first = 0.0, last = clamp(1.6 * landscapeRange, 384.0, 2048.0);
                if (abs(p.y) > 1e-7 * distanceToHit) {
                    vec2 plane = vec2(deckBase, top) * (distanceToHit / p.y);
                    first = max(0.0, min(plane.x, plane.y));
                    last = min(last, max(plane.x, plane.y));
                }
                if (first >= last) return color;
                float t = 9.0 * clamp((distanceToHit - first) / (last - first), 0.0, 1.0);
                vec4 layer = mix(sliceAt(int(t)), sliceAt(int(t) + 1), fract(t));
                return layer.rgb + layer.a * color;
            }
            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                float depth = texelFetch(vanillaDepth, p, 0).r;
                if (depth >= 1.0) discard;                                   // sky
                vec3 pos = positionAt(p);
                vec4 surfaceRay = texture(traced, uv);
                float z = useTracedDepth != 0 ? texture(tracedDepth, uv).r : 1e4;
                // A clearly closer section is still waiting for upload. Never replace it with sky.
                bool hit = z > 0.0 && z < traceSkyThreshold;
                bool pending = hit && dot(pos, forward) < z * 0.97 - 0.3;
                bool occluded = hit && projectedDepth(z) > depth;
                bool atmosphere = skyValid == 2 && fogColor.a >= .999;
                vec3 haze = atmosphere ? texture(sky, uv).rgb : fogColor.rgb;
                if (surfaceRay.a > 0.99 && !pending && !occluded && (hit || !atmosphere)) discard;
                float e = max(abs(pos.x), max(abs(pos.y), abs(pos.z)));
                bool interior = e <= cover.x - 0.99 * cover.y &&
                        all(greaterThan(pos, boxMin - 0.05)) && all(lessThan(pos, boxMax + 0.05));
                if (interior && !pending) {
                    if (skyValid == 0 || !hit) discard;
                    result = skyValid == 2 ? texture(sky, uv) : texelFetch(sky, p, 0);
                    // Two cutout samples can hit different sprigs of the same crown.
                    // If GL_LEQUAL will reject the trace, composite it here instead of
                    // leaving a sky pinhole. Keep the real raster depth for entities.
                    if (occluded)
                        result.rgb = daylightLook(surfaceRay.rgb, surfaceRay.a) + (1.0 - surfaceRay.a) * result.rgb;
                    return;
                }
                // Keep the floor behind traced water, except in the actual coverage fade band.
                if (interior && surfaceRay.a <= 0.99) discard;
                float f = rasterFog(pos);
                if (f > 0.92 && !atmosphere) discard;
                if (f >= .999) {
                    result = vec4(daylightLook(haze, 1.0), 1.0);
                    return;
                }
                vec3 n = normalAt(p, pos);
                vec3 v = texelFetch(vanillaColor, p, 0).rgb;
                vec3 surface = clamp((v - f * fogColor.rgb) / (1.0 - f), 0.0, 1.0);
                vec3 a = toLinear(surface) / faceShade(n);
                float s = max(dot(n, keyDir), 0.0);
                if (s > 0.0) s *= keyVisibility(pos, n);
                vec3 T = terrainColour(a * max(A + B * n.y + S * s, vec3(0.0)));
                vec3 light = atmosphere ? inFront(pos, T) : T;
                // A later GL_LEQUAL pass adds the glow once where the trace
                // wins. A closer raster fragment rejects that pass, including
                // its lens flare. Restore just the optical term before film.
                if (useGlow && (occluded || z >= traceSkyThreshold || surfaceRay.a < .003))
                    light += texture(glowPlate, uv).rgb;
                vec3 c = toSrgb(film(light));
                // The sky texture describes an escape. A finite hit
                // receives a veil, not a copy of the cloud behind it.
                float edge = atmosphere ? groundEdge(pos, fogAmount(pos), fogRange.y) : f;
                c = mix(c, fogColor.rgb, displayFog(pos, 0.0));
                result = vec4(daylightLook(mix(c, haze, edge), 1.0), 1.0);
            }
            """;
    // Outside a capped trace there is no RR coverage. A single raster sample can switch from
    // a dark leaf to sky in one frame. Resolve just these depth breaks *after* re-lighting:
    // averaging the inputs would shade a sky texel as if it were part of the leaf.
    private static final String EDGES = COMMON + """
            in vec2 uv;
            out vec4 result;
            void main() {
                if (texture(traced, uv).a > 0.99) discard;
                ivec2 p = ivec2(gl_FragCoord.xy), last = ivec2(screen) - 1;
                vec3 pos = abs(positionAt(p));
                if (max(pos.x, max(pos.y, pos.z)) < cover.x - cover.y) discard;
                float lo = 1.0, hi = 0.0;
                vec3 sum = vec3(0.0);
                for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x) {
                    ivec2 q = clamp(p + ivec2(x, y), ivec2(0), last);
                    float z = texelFetch(vanillaDepth, q, 0).r;
                    lo = min(lo, z); hi = max(hi, z);
                    float w = float((2 - abs(x)) * (2 - abs(y)));
                    sum += w * texelFetch(vanillaColor, q, 0).rgb;
                }
                // Preserve texture on a continuous surface. Depth is reciprocal in screen space.
                if (hi - lo <= 0.015 * (1.0 - lo)) discard;
                result = vec4(sum * (1.0 / 16.0), texelFetch(vanillaColor, p, 0).a);
            }
            """;
    // Apply the two light tints of the sampled frame before summing RGB.
    // One symmetric matrix, right-hand side and weight fit in three RGBA32F targets.
    private static final String FIT = COMMON + Presenter.ATMOSPHERE + NIGHT + """
            uniform vec2 tile;     // tile size in pixels
            uniform int stride, tracedFog;
            uniform vec3 fitAmbient, fitKey;
            // A linear light fit cannot represent the shadow lift. Invert
            // y = l * (1 + gain(l)) for the scale l/y in [0,1]. The native
            // response is monotone. Interpolate inside the final bracket.
            vec3 beforeLift(vec3 target) {
                if (nightResponse.x <= 0.0 || nightResponse.y <= 0.0 || nightResponse.z <= 0.0) return target;
                float y = dot(target, sensor);
                if (y <= 0.0 || y >= .15) return target;
                float lo = 0.0, hi = 1.0, lower = 0.0, upper = 1.0 + nightGain(y);
                for (int i = 0; i < 8; ++i) {
                    float t = .5 * (lo + hi);
                    float value = t * (1.0 + nightGain(t * y));
                    if (value < 1.0) { lo = t; lower = value; }
                    else { hi = t; upper = value; }
                }
                return target * mix(lo, hi, (1.0 - lower) / (upper - lower));
            }
            layout(location = 0) out vec4 o0;
            layout(location = 1) out vec4 o1;
            layout(location = 2) out vec4 o2;
            void main() {
                vec4 first = vec4(0.0), second = vec4(0.0);
                vec2 last = vec2(0.0);
                ivec2 base = ivec2(floor(gl_FragCoord.xy) * tile), size = ivec2(tile);
                for (int y = stride / 2; y < size.y; y += stride) for (int x = stride / 2; x < size.x; x += stride) {
                    ivec2 p = base + ivec2(x, y);
                    if (p.x >= int(screen.x) || p.y >= int(screen.y)) continue;
                    float depth = texelFetch(vanillaDepth, p, 0).r;
                    if (depth >= 1.0) continue;
                    vec2 uv = (vec2(p) + 0.5) / screen;
                    vec4 t = texture(traced, uv);
                    if (t.a < 0.99) continue;
                    vec3 pos = positionAt(p);
                    float viewDepth = dot(pos, forward);
                    if (useTracedDepth != 0) {
                        float z = texture(tracedDepth, uv).r;
                        if (abs(z - viewDepth) > 0.03 * viewDepth + 0.08) continue;   // different surfaces (water, entities)
                    }
                    float f = fogAmount(pos);
                    if (f > 0.3) continue;
                    vec3 n = normalAt(p, pos);
                    vec3 v = texelFetch(vanillaColor, p, 0).rgb;
                    float raster = rasterFog(pos);
                    vec3 a = toLinear(clamp((v - raster * fogColor.rgb) / (1.0 - raster), 0.0, 1.0)) / faceShade(n);
                    // Undo the native display fade before fitting incident light.
                    float ft = tracedFog != 0 ? displayFog(pos, f) : 0.0;
                    vec3 surface = clamp((t.rgb / t.a - ft * fogColor.rgb) / (1.0 - ft), 0.0, 1.0);
                    // The input is already developed with lens glow. Remove its
                    // broad component before fitting the lighting so it is not
                    // applied to every distant surface and added again in SHADE.
                    vec3 T = unfilm(toLinear(surface));
                    if (useGlow) T = max(T - textureLod(glowPlate, uv, 0.0).rgb, vec3(0.0));
                    T = beforeLift(T);
                    float s = max(dot(n, keyDir), 0.0);
                    if (s > 0.0) s *= keyVisibility(pos, n);
                    float distance = length(pos);
                    // the far end of the trace counts most (it looks like the far field: the close-up canopy does not)
                    float w = clamp((distance - 8.0) / 40.0, 0.05, 1.0); w *= w;
                    // Columns A, B and S are ambient, n.y * ambient and direct.
                    vec3 ambient = a * fitAmbient, direct = a * fitKey * s;
                    float aa = dot(ambient, ambient), ad = dot(ambient, direct), at = dot(ambient, T);
                    first += w * vec4(aa, aa * n.y, ad, aa * n.y * n.y);
                    second += w * vec4(ad * n.y, dot(direct, direct), at, at * n.y);
                    last += w * vec2(dot(direct, T), 1.0);
                }
                o0 = first;
                o1 = second;
                o2 = vec4(last, 0.0, 0.0);
            }
            """;

    private int shadeProgram, fitProgram, edgeProgram, vao;
    private int colorCopy, copyW, copyH, heightTexture, fitFbo;
    private int sky, skyW, skyH;
    private boolean skyValid;
    private final int[] fitTargets = new int[TARGETS];
    private final int[] packBuffers = new int[2];
    private int frame;
    private int stationary;
    private final float[] lastView = new float[14];
    private boolean pendingRead[] = new boolean[2];
    private final float[] heights = new float[HEIGHT_SIZE * HEIGHT_SIZE];
    private FloatBuffer upload;
    private int originX = Integer.MIN_VALUE, originZ;          // world x, z of texel (0, 0) (chunk aligned)
    private int scanCursor;
    private final boolean[] known = new boolean[(HEIGHT_SIZE / 16) * (HEIGHT_SIZE / 16)];
    private float topY = 320;
    // Fitted parameters (A, B, S per channel) and whether a fit exists yet.
    private final double[] params = new double[9], scalar = new double[3];
    private double[] ambientTint = {1, 1, 1}, keyTint = {1, 1, 1};

    /** Light colours of the model (luminance 1): the sun's (scene.cuh sunTransmittance x SUN_ZENITH) or the moon's
     *  for the direct term, a quarter of the sky's tint for the ambient term (the rest: light from the ground and other surfaces). */
    private void tints(float[] lens) {
        double sx = lens[14], sy = lens[15], sz = lens[16];
        double len = Math.sqrt(sx * sx + sy * sy + sz * sz), y = len > 0 ? sy / len : 0;
        double[] key;
        if (y > 0) {
            double c = Math.min(1, y), zenith = Math.toDegrees(Math.acos(c));
            double mass = 1 / (c + .50572 * Math.pow(Math.max(96.07995 - zenith, .1), -1.6364)), k = Math.max(mass - 1, 0);
            key = new double[]{13.5 * Math.exp(-.12 * k), 12.6 * Math.exp(-.19 * k), 11.4 * Math.exp(-.33 * k)};
        } else key = new double[]{.70, .82, 1.10};
        keyTint = normalised(key);
        double[] sky = normalised(new double[]{lens[20], lens[21], lens[22]});
        ambientTint = normalised(new double[]{.75 + .25 * sky[0], .75 + .25 * sky[1], .75 + .25 * sky[2]});
    }
    private static double[] normalised(double[] c) {
        double l = .2126 * c[0] + .7152 * c[1] + .0722 * c[2];
        if (!(l > 1e-6)) return new double[]{1, 1, 1};
        return new double[]{c[0] / l, c[1] / l, c[2] / l};
    }
    private boolean fitted;
    private ClientWorld world;

    private int program(String fragment) {
        int vs = shader(GL_VERTEX_SHADER, VERTEX), fs = shader(GL_FRAGMENT_SHADER, fragment);
        int p = glCreateProgram();
        glAttachShader(p, vs); glAttachShader(p, fs);
        glLinkProgram(p);
        glDeleteShader(vs); glDeleteShader(fs);
        if (glGetProgrami(p, GL_LINK_STATUS) == GL_FALSE) throw new IllegalStateException(glGetProgramInfoLog(p));
        glUseProgram(p);
        String[] names = {"vanillaColor", "vanillaDepth", "traced", "tracedDepth", "heights"};
        for (int i = 0; i < names.length; ++i) glUniform1i(glGetUniformLocation(p, names[i]), i);
        return p;
    }
    private static int shader(int stage, String source) {
        int s = glCreateShader(stage);
        glShaderSource(s, source);
        glCompileShader(s);
        if (glGetShaderi(s, GL_COMPILE_STATUS) == GL_FALSE) throw new IllegalStateException(glGetShaderInfoLog(s));
        return s;
    }

    private void initialize() {
        shadeProgram = program(SHADE);
        fitProgram = program(FIT);
        vao = glGenVertexArrays();
        heightTexture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, heightTexture);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_R32F, HEIGHT_SIZE, HEIGHT_SIZE, 0, GL_RED, GL_FLOAT, 0L);
        nearest();
        upload = MemoryUtil.memAllocFloat(HEIGHT_SIZE * HEIGHT_SIZE);
        fitFbo = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, fitFbo);
        int[] buffers = new int[TARGETS];
        for (int i = 0; i < TARGETS; ++i) {
            fitTargets[i] = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, fitTargets[i]);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA32F, GRID_X, GRID_Y, 0, GL_RGBA, GL_FLOAT, 0L);
            nearest();
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + i, GL_TEXTURE_2D, fitTargets[i], 0);
            buffers[i] = GL_COLOR_ATTACHMENT0 + i;
        }
        glDrawBuffers(buffers);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) throw new IllegalStateException("far field fit framebuffer incomplete");
        for (int i = 0; i < 2; ++i) {
            packBuffers[i] = glGenBuffers();
            glBindBuffer(GL_PIXEL_PACK_BUFFER, packBuffers[i]);
            glBufferData(GL_PIXEL_PACK_BUFFER, (long)TARGETS * GRID_X * GRID_Y * 16, GL_STREAM_READ);
        }
    }
    private static void nearest() {
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }

    void captureSky(boolean needed) {
        skyValid = false;
        if (!needed || !enabled) return;
        var target = MinecraftClient.getInstance().getFramebuffer();
        int w = target.textureWidth, h = target.textureHeight;
        if (w < 1 || h < 1) return;
        try (GlState state = new GlState(1, 0)) {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, target.fbo);
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            if (sky == 0) sky = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, sky);
            if (w != skyW || h != skyH) {
                glCopyTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 0, 0, w, h, 0);
                nearest();
                skyW = w; skyH = h;
            } else {
                glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, w, h);
            }
            skyValid = true;
        }
    }

    /**
     * After vanilla's opaque terrain and the trace (prepare), before vanilla's own water and glass: fits the model on the
     * traced pixels and re-lights the raster far field in the main framebuffer.
     */
    void apply(MinecraftClient client, Camera camera, Matrix4f view, Matrix4f projection, float[] lens,
               int traced, int tracedDepth, int plate, int volume, int glow,
               float aerial, boolean tracedFog, float daylight, float exposure) {
        if (!enabled || client.world == null || camera.getSubmersionType() != CameraSubmersionType.NONE) return;
        var target = client.getFramebuffer();
        int fw = target.textureWidth, fh = target.textureHeight;
        if (fw < 1 || fh < 1) return;
        try (GlState state = new GlState(8, TARGETS)) {
            if (shadeProgram == 0) initialize();
            updateHeights(client.world, camera);
            tints(lens);
            readFit();
            // copy of vanilla's colour (sampled while the main framebuffer is drawn to)
            if (colorCopy == 0 || copyW != fw || copyH != fh) {
                if (colorCopy != 0) glDeleteTextures(colorCopy);
                colorCopy = glGenTextures();
                glBindTexture(GL_TEXTURE_2D, colorCopy);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, fw, fh, 0, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
                nearest();
                copyW = fw; copyH = fh;
            }
            glBindFramebuffer(GL_READ_FRAMEBUFFER, target.fbo);
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, colorCopy);
            glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, fw, fh);
            glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, target.getDepthAttachment());
            glActiveTexture(GL_TEXTURE2); glBindTexture(GL_TEXTURE_2D, traced);
            glActiveTexture(GL_TEXTURE3); glBindTexture(GL_TEXTURE_2D, tracedDepth);
            glActiveTexture(GL_TEXTURE4); glBindTexture(GL_TEXTURE_2D, heightTexture);
            glActiveTexture(GL_TEXTURE5); glBindTexture(GL_TEXTURE_2D, plate != 0 ? plate : sky);
            glActiveTexture(GL_TEXTURE6); glBindTexture(GL_TEXTURE_2D, volume);
            glActiveTexture(GL_TEXTURE7); glBindTexture(GL_TEXTURE_2D, glow);
            glActiveTexture(GL_TEXTURE0);
            glDisable(GL_DEPTH_TEST); glDepthMask(false);
            glDisable(GL_CULL_FACE); glDisable(GL_SCISSOR_TEST);
            glBindVertexArray(vao);

            // Both passes use the same completed meter reading.
            long response = MATCH_NIGHT ? NativeBridge.nightResponse() : 0;
            float scene = Float.intBitsToFloat((int)response), foot = Float.intBitsToFloat((int)(response >>> 32));

            // At rest a new fit mostly chases Monte Carlo noise. Keep drawing every frame,
            // but decimate the reduction once the initial exposure has settled.
            stationary = fitted && java.util.Arrays.equals(lastView, 0, 14, lens, 0, 14) ? stationary + 1 : 0;
            System.arraycopy(lens, 0, lastView, 0, 14);
            if (stationary < 60 || (stationary & 3) == 0) {
                glUseProgram(fitProgram);
                uniforms(fitProgram, camera, view, projection, lens, fw, fh, tracedDepth != 0);
                glUniform3f(glGetUniformLocation(fitProgram, "nightResponse"), scene, foot, exposure);
                glUniform1i(glGetUniformLocation(fitProgram, "glowPlate"), 7);
                glUniform1i(glGetUniformLocation(fitProgram, "useGlow"), glow != 0 ? 1 : 0);
                glUniform3f(glGetUniformLocation(fitProgram, "fitAmbient"), (float)ambientTint[0], (float)ambientTint[1], (float)ambientTint[2]);
                glUniform3f(glGetUniformLocation(fitProgram, "fitKey"), (float)keyTint[0], (float)keyTint[1], (float)keyTint[2]);
                glUniform1i(glGetUniformLocation(fitProgram, "tracedFog"), tracedFog ? 1 : 0);
                glUniform1f(glGetUniformLocation(fitProgram, "aerial"), aerial);
                glUniform2f(glGetUniformLocation(fitProgram, "tile"), (float)Math.ceil(fw / (double)GRID_X), (float)Math.ceil(fh / (double)GRID_Y));
                glUniform1i(glGetUniformLocation(fitProgram, "stride"), Math.max(2, (int)Math.ceil(Math.max(fw / (double)GRID_X, fh / (double)GRID_Y) / 9)));
                glBindFramebuffer(GL_FRAMEBUFFER, fitFbo);
                glViewport(0, 0, GRID_X, GRID_Y);
                glDrawArrays(GL_TRIANGLES, 0, 3);
                int slot = frame & 1;
                glBindBuffer(GL_PIXEL_PACK_BUFFER, packBuffers[slot]);
                for (int i = 0; i < TARGETS; ++i) {
                    glReadBuffer(GL_COLOR_ATTACHMENT0 + i);
                    glReadPixels(0, 0, GRID_X, GRID_Y, GL_RGBA, GL_FLOAT, (long)i * GRID_X * GRID_Y * 16);
                }
                glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
                pendingRead[slot] = true;
                ++frame;
            }

            // 2. re-light the far field with the current parameters
            if (fitted) {
                glBindFramebuffer(GL_FRAMEBUFFER, target.fbo);
                glViewport(0, 0, fw, fh);
                glUseProgram(shadeProgram);
                uniforms(shadeProgram, camera, view, projection, lens, fw, fh, tracedDepth != 0);
                glUniform2f(glGetUniformLocation(shadeProgram, "depthTerms"), projection.m22(), projection.m32());
                glUniform1f(glGetUniformLocation(shadeProgram, "aerial"), aerial);
                glUniform1f(glGetUniformLocation(shadeProgram, "daylight"), daylight);
                glUniform3f(glGetUniformLocation(shadeProgram, "nightResponse"), scene, foot, exposure);
                glUniform1i(glGetUniformLocation(shadeProgram, "sky"), 5);
                glUniform1i(glGetUniformLocation(shadeProgram, "cloudVolume"), 6);
                glUniform1i(glGetUniformLocation(shadeProgram, "glowPlate"), 7);
                glUniform1i(glGetUniformLocation(shadeProgram, "useGlow"), glow != 0 ? 1 : 0);
                glUniform1f(glGetUniformLocation(shadeProgram, "cloudHeight"),
                        volume != 0 ? Math.clamp(lens[42], 4, 512) * (1 + .5f * lens[33]) : 0);
                glUniform1i(glGetUniformLocation(shadeProgram, "skyValid"), plate != 0 ? 2 : skyValid && tracedFog &&
                        Scene.coversRenderDistance() && skyW == fw && skyH == fh ? 1 : 0);
                glUniform3f(glGetUniformLocation(shadeProgram, "A"), (float)params[0], (float)params[3], (float)params[6]);
                glUniform3f(glGetUniformLocation(shadeProgram, "B"), (float)params[1], (float)params[4], (float)params[7]);
                glUniform3f(glGetUniformLocation(shadeProgram, "S"), (float)params[2], (float)params[5], (float)params[8]);
                glDrawArrays(GL_TRIANGLES, 0, 3);
                if (!Scene.coversRenderDistance()) {
                    if (edgeProgram == 0) edgeProgram = program(EDGES);
                    glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, fw, fh);  // reuse colorCopy on unit 0
                    glUseProgram(edgeProgram);
                    uniforms(edgeProgram, camera, view, projection, lens, fw, fh, false);
                    glDrawArrays(GL_TRIANGLES, 0, 3);
                }
            }
        } catch (RuntimeException e) {
            enabled = false;                 // the traced image itself is unaffected
            SpectralClient.LOG.error("Far field disabled", e);
        }
    }

    // Vanilla normally writes the fog colour alone at the outer edge,
    // making material recovery ill-conditioned even a few blocks in.
    // Retain colour in the three opaque layers only. Restore the original
    // range before any early return, translucency, HUD or entity pass.
    private float savedEnd, opaqueEnd;

    void beginOpaque(boolean atmosphere) {
        opaqueEnd = 0;
        if (!atmosphere || !enabled || !fitted) return;
        float start = RenderSystem.getShaderFogStart(), end = RenderSystem.getShaderFogEnd();
        float[] color = RenderSystem.getShaderFogColor();
        if (!(start >= 0 && end > start && end >= .9f * Scene.renderRange() && end < 16384)
                || (color.length > 3 && !(color[3] >= .999f))) return;
        savedEnd = end;
        opaqueEnd = end * 1.5f;
        RenderSystem.setShaderFogEnd(opaqueEnd);
    }

    void endOpaque() {
        if (opaqueEnd > 0 && RenderSystem.getShaderFogEnd() == opaqueEnd)
            RenderSystem.setShaderFogEnd(savedEnd);
        else opaqueEnd = 0;
    }

    private void uniforms(int p, Camera camera, Matrix4f view, Matrix4f projection, float[] lens, int fw, int fh, boolean useDepth) {
        Matrix4f inverse = new Matrix4f(projection).mul(view).invert();
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            glUniformMatrix4fv(glGetUniformLocation(p, "invViewProj"), false, inverse.get(stack.mallocFloat(16)));
        }
        glUniform3f(glGetUniformLocation(p, "forward"), lens[3], lens[4], lens[5]);
        var pos = camera.getPos();
        glUniform2f(glGetUniformLocation(p, "heightOrigin"), (float)(originX - pos.x), (float)(originZ - pos.z));
        glUniform1f(glGetUniformLocation(p, "cameraY"), (float)pos.y);
        glUniform1f(glGetUniformLocation(p, "heightTop"), topY);
        float sx = lens[14], sy = lens[15], sz = lens[16];
        float len = (float)Math.sqrt(sx * sx + sy * sy + sz * sz);
        if (len > 0) { sx /= len; sy /= len; sz /= len; }
        if (sy < 0) { sx = -sx; sy = -sy; sz = -sz; }                 // the moon at night
        glUniform3f(glGetUniformLocation(p, "keyDir"), sx, sy, sz);
        float[] fog = RenderSystem.getShaderFogColor();
        glUniform4f(glGetUniformLocation(p, "fogColor"), fog[0], fog[1], fog[2], fog.length > 3 ? fog[3] : 1);
        glUniform2f(glGetUniformLocation(p, "fogRange"), RenderSystem.getShaderFogStart(), RenderSystem.getShaderFogEnd());
        glUniform1f(glGetUniformLocation(p, "opaqueEnd"), opaqueEnd);
        Presenter.landscapeUniforms(p, lens);
        glUniform1i(glGetUniformLocation(p, "fogShape"), RenderSystem.getShaderFogShape() == FogShape.SPHERE ? 0 : 1);
        glUniform1i(glGetUniformLocation(p, "useTracedDepth"), useDepth ? 1 : 0);
        glUniform2f(glGetUniformLocation(p, "screen"), fw, fh);
        double[] box = Scene.tracedBox();
        if (box == null) box = new double[]{0, 0, 0, 0, 0, 0};
        glUniform3f(glGetUniformLocation(p, "boxMin"), (float)(box[0] - pos.x), (float)(box[1] - pos.y), (float)(box[2] - pos.z));
        glUniform3f(glGetUniformLocation(p, "boxMax"), (float)(box[3] - pos.x), (float)(box[4] - pos.y), (float)(box[5] - pos.z));
        glUniform2f(glGetUniformLocation(p, "cover"), Scene.coverageRadius(), Math.max(1e-3f, Scene.coverageBand()));
    }

    // ------------------------------------------------------------------ fit (CPU side)
    private final float[] tileSums = new float[TARGETS * GRID_X * GRID_Y * 4];
    private void readFit() {
        int slot = frame & 1;                // the buffer written two frames ago (the other one is this frame's)
        if (!pendingRead[slot]) return;
        pendingRead[slot] = false;
        glBindBuffer(GL_PIXEL_PACK_BUFFER, packBuffers[slot]);
        ByteBuffer mapped = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, (long)tileSums.length * 4, GL_MAP_READ_BIT);
        if (mapped != null) {
            mapped.order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer().get(tileSums);
            glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
        }
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        if (mapped == null) return;
        double[] sums = new double[SUMS];
        int tiles = GRID_X * GRID_Y;
        for (int t = 0; t < tiles; ++t)
            for (int i = 0; i < SUMS; ++i) sums[i] += tileSums[((i >> 2) * tiles + t) * 4 + (i & 3)];
        double weight = sums[9];
        if (!(weight > 20)) return;           // too few traced pixels in view (keep the last fit)
        // One scalar A, B and S shared by RGB. Apply the current light colours
        // to the solved scalars below, even if they changed during readback.
        double[][] m = {{sums[0], sums[1], sums[2]}, {sums[1], sums[3], sums[4]}, {sums[2], sums[4], sums[5]}};
        double[] r = {sums[6], sums[7], sums[8]};
        double[] prior = fitted ? new double[]{scalar[0], scalar[1], scalar[2]} : new double[]{1, 0, 0};
        double[] x = constrained(m, r, prior);
        if (!fitted) System.arraycopy(x, 0, scalar, 0, 3);
        else for (int i = 0; i < 3; ++i) scalar[i] += (x[i] - scalar[i]) * .15;
        double[] solved = new double[9];
        for (int c = 0; c < 3; ++c) {
            solved[c * 3] = scalar[0] * ambientTint[c];
            solved[c * 3 + 1] = scalar[1] * ambientTint[c];
            solved[c * 3 + 2] = scalar[2] * keyTint[c];
        }
        System.arraycopy(solved, 0, params, 0, 9);
        fitted = true;
        if (DEBUG && (frame % 120) == 0)
            SpectralClient.LOG.info("far field fit: weight {} A {} {} {} B {} {} {} S {} {} {}", Math.round(weight),
                    f(params[0]), f(params[3]), f(params[6]), f(params[1]), f(params[4]), f(params[7]), f(params[2]), f(params[5]), f(params[8]));
    }
    private static final boolean DEBUG = Boolean.getBoolean("spectralgi.farFieldLog") || System.getenv("SPECTRALGI_EXPOSURE_LOG") != null;
    private static String f(double v) { return String.format(java.util.Locale.ROOT, "%.3f", v); }

    /**
     * Least squares under the physical ranges A >= 0, 0 <= B <= A (the sky lights top faces at least as much as sides,
     * ground-facing faces get A - B >= 0), S >= 0: the best feasible solution among the free fit and the fits with
     * constraints active (x = P y for a basis P of each face of the feasible region). Clamping a free fit instead let
     * near-field quirks through (a view of sunlit tops gave B = -A: no sky light on top faces at all).
     */
    private static double[] constrained(double[][] m, double[] r, double[] prior) {
        double[][][] bases = {
            {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}},   // free
            {{1, 0, 0}, {0, 0, 1}},              // B = 0
            {{1, 0, 0}, {0, 1, 0}},              // S = 0
            {{1, 1, 0}, {0, 0, 1}},              // B = A
            {{1, 0, 0}},                         // B = S = 0
            {{1, 1, 0}},                         // B = A, S = 0
            {{0, 0, 1}},                         // A = B = 0
        };
        double[] best = null;
        double bestCost = Double.POSITIVE_INFINITY;
        for (double[][] basis : bases) {
            int k = basis.length;
            double[][] mm = new double[3][3];
            double[] rr = new double[3], pp = new double[3];
            for (int i = 0; i < k; ++i) {
                for (int j = 0; j < k; ++j)
                    for (int a = 0; a < 3; ++a) for (int b = 0; b < 3; ++b) mm[i][j] += basis[i][a] * m[a][b] * basis[j][b];
                for (int a = 0; a < 3; ++a) rr[i] += basis[i][a] * r[a];
                // prior in the reduced coordinates: least-squares projection
                double nn = 0, pd = 0;
                for (int a = 0; a < 3; ++a) { nn += basis[i][a] * basis[i][a]; pd += basis[i][a] * prior[a]; }
                pp[i] = pd / nn;
            }
            for (int i = k; i < 3; ++i) { mm[i][i] = 1; rr[i] = 0; pp[i] = 0; }
            double[] y = solve(mm, rr, pp);
            double[] x = new double[3];
            for (int i = 0; i < k; ++i) for (int a = 0; a < 3; ++a) x[a] += basis[i][a] * y[i];
            if (x[0] < -1e-9 || x[1] < -1e-9 || x[1] > x[0] + 1e-9 || x[2] < -1e-9) continue;
            double cost = 0;
            for (int a = 0; a < 3; ++a) {
                for (int b = 0; b < 3; ++b) cost += x[a] * m[a][b] * x[b];
                cost -= 2 * r[a] * x[a];
            }
            if (cost < bestCost) { bestCost = cost; best = x; }
        }
        if (best == null) return prior.clone();
        best[0] = Math.max(0, best[0]); best[2] = Math.max(0, best[2]); best[1] = Math.max(0, Math.min(best[0], best[1]));
        return best;
    }

    /** Ridge-regularised 3x3 solve towards the prior (keeps directions the view does not constrain where they were). */
    private static double[] solve(double[][] m, double[] r, double[] prior) {
        double[][] a = new double[3][4];
        double scale = (m[0][0] + m[1][1] + m[2][2]) / 3 + 1e-12;
        for (int i = 0; i < 3; ++i) {
            double ridge = .03 * Math.max(m[i][i], 1e-3 * scale) + 1e-9;
            for (int j = 0; j < 3; ++j) a[i][j] = m[i][j] + (i == j ? ridge : 0);
            a[i][3] = r[i] + ridge * prior[i];
        }
        for (int col = 0; col < 3; ++col) {
            int pivot = col;
            for (int row = col + 1; row < 3; ++row) if (Math.abs(a[row][col]) > Math.abs(a[pivot][col])) pivot = row;
            double[] t = a[col]; a[col] = a[pivot]; a[pivot] = t;
            if (Math.abs(a[col][col]) < 1e-15) return prior.clone();
            for (int row = 0; row < 3; ++row) {
                if (row == col) continue;
                double q = a[row][col] / a[col][col];
                for (int j = col; j < 4; ++j) a[row][j] -= q * a[col][j];
            }
        }
        double[] x = new double[3];
        for (int i = 0; i < 3; ++i) x[i] = a[i][3] / a[i][i];
        for (double v : x) if (!Double.isFinite(v)) return prior.clone();
        return x;
    }

    // ------------------------------------------------------------------ height map
    private void updateHeights(ClientWorld w, Camera camera) {
        if (w != world) {
            world = w; originX = Integer.MIN_VALUE; fitted = false;
            java.util.Arrays.fill(pendingRead, false);
        }
        topY = w.getTopY();
        int cx = camera.getBlockPos().getX() >> 4, cz = camera.getBlockPos().getZ() >> 4;
        int half = HEIGHT_SIZE / 32;           // chunks from the centre to an edge
        int ox = (cx - half) << 4, oz = (cz - half) << 4;
        boolean recentre = originX == Integer.MIN_VALUE || Math.abs(ox - originX) > HEIGHT_SIZE / 4 || Math.abs(oz - originZ) > HEIGHT_SIZE / 4;
        int chunks = HEIGHT_SIZE / 16;
        if (recentre) {
            float[] old = originX == Integer.MIN_VALUE ? null : heights.clone();
            boolean[] oldKnown = known.clone();
            int dx = ox - originX, dz = oz - originZ;
            java.util.Arrays.fill(heights, -1e4f);
            java.util.Arrays.fill(known, false);
            if (old != null) for (int z = 0; z < HEIGHT_SIZE; ++z) {
                int sz = z + dz;
                if (sz < 0 || sz >= HEIGHT_SIZE) continue;
                for (int x = 0; x < HEIGHT_SIZE; ++x) {
                    int sx = x + dx;
                    if (sx >= 0 && sx < HEIGHT_SIZE) heights[z * HEIGHT_SIZE + x] = old[sz * HEIGHT_SIZE + sx];
                }
            }
            if (old != null) for (int z = 0; z < chunks; ++z) for (int x = 0; x < chunks; ++x) {
                int sx = x + (dx >> 4), sz = z + (dz >> 4);
                if (sx >= 0 && sz >= 0 && sx < chunks && sz < chunks) known[z * chunks + x] = oldKnown[sz * chunks + sx];
            }
            originX = ox; originZ = oz;
            upload.clear(); upload.put(heights).flip();
            glBindTexture(GL_TEXTURE_2D, heightTexture);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, HEIGHT_SIZE, HEIGHT_SIZE, GL_RED, GL_FLOAT, upload);
        }
        // Unknown chunks first (nearest first is not needed: the budget covers the view distance in a few frames),
        // then a rolling refresh of the known ones (block changes).
        int budget = CHUNKS_PER_FRAME, refreshed = 0;
        var chunkManager = w.getChunkManager();
        glBindTexture(GL_TEXTURE_2D, heightTexture);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        int total = chunks * chunks;
        for (int n = 0; n < total && budget > 0; ++n) {
            int i = scanCursor; scanCursor = (scanCursor + 1) % total;
            int x = i % chunks, z = i / chunks;
            boolean unknown = !known[i];
            if (!unknown && refreshed >= CHUNKS_PER_FRAME / 4) continue;
            WorldChunk chunk = chunkManager.getWorldChunk((originX >> 4) + x, (originZ >> 4) + z, false);
            if (chunk == null || !chunk.hasHeightmap(Heightmap.Type.MOTION_BLOCKING)) continue;
            Heightmap map = chunk.getHeightmap(Heightmap.Type.MOTION_BLOCKING);
            upload.clear();
            boolean changed = unknown;
            for (int lz = 0; lz < 16; ++lz) for (int lx = 0; lx < 16; ++lx) {
                float h = map.get(lx, lz);
                int at = (z * 16 + lz) * HEIGHT_SIZE + x * 16 + lx;
                changed |= heights[at] != h;
                heights[at] = h;
                upload.put(h);
            }
            if (changed) {
                upload.flip();
                glTexSubImage2D(GL_TEXTURE_2D, 0, x * 16, z * 16, 16, 16, GL_RED, GL_FLOAT, upload);
            }
            known[i] = true;
            if (!unknown) ++refreshed;
            --budget;
        }
    }

    void close() {
        if (shadeProgram != 0) { glDeleteProgram(shadeProgram); glDeleteProgram(fitProgram); }
        if (vao != 0) glDeleteVertexArrays(vao);
        if (colorCopy != 0) glDeleteTextures(colorCopy);
        if (sky != 0) glDeleteTextures(sky);
        if (heightTexture != 0) glDeleteTextures(heightTexture);
        for (int t : fitTargets) if (t != 0) glDeleteTextures(t);
        if (fitFbo != 0) glDeleteFramebuffers(fitFbo);
        for (int b : packBuffers) if (b != 0) glDeleteBuffers(b);
        if (upload != null) MemoryUtil.memFree(upload);
        shadeProgram = 0;
    }
}
