package dev.spectralgi.api;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * Reusable, single-owner storage for up to 65,536 independent ray queries.
 * Append commands in any order, trace the batch, read results in the same
 * order, then clear. A result view is valid until the next trace or clear.
 */
public final class RayBatch {
    public static final int MAX_RAYS = 65536, CAMERA_MEDIUM = -1, AIR = 0;
    /** Include surfaces visible only to the camera and its specular continuations. */
    public static final int LOOK = 4;
    /** Sample one light and compute a straight shadow ray at a non-delta event. */
    public static final int DIRECT = 8;
    /** Force a smooth dielectric branch, with Fresnel included in its weight. Ignored on rough boundaries. */
    public static final int REFLECT = 32, TRANSMIT = 64;
    /** Include the solar proposal for this vertex (water, a dielectric interior or nearby reflectors and panes). */
    public static final int SOLAR = 256;

    public enum Light { NONE, KEY, SKY, EMITTER }
    public enum Event { SKY, SURFACE, BOUNDARY, VOLUME, ABSORBED, SHADOW, MEDIUM, MISS, FILM }
    public record Vec3(float x, float y, float z) {
        public Vec3 unit() {
            double n = Math.sqrt((double)x * x + (double)y * y + (double)z * z);
            if (!(n > 0 && Double.isFinite(n))) throw new IllegalArgumentException("Invalid direction");
            return new Vec3((float)(x / n), (float)(y / n), (float)(z / n));
        }
        public float dot(Vec3 b) { return x * b.x + y * b.y + z * b.z; }
    }

    private static final int INTERSECT = 0, SCATTER = 1, SHADOW = 2, LOCATE = 3, EVALUATE = 16;
    private static final int CAMERA = 128;
    private static final int INPUT_BYTES = 64, OUTPUT_BYTES = 256;
    private static final Vec3 UP = new Vec3(0, 1, 0);
    private static final Light[] LIGHTS = Light.values();
    private static final Event[] EVENTS = Event.values();
    private final ByteBuffer input, output;
    private final int capacity;
    private int size, ready;
    private long generation, tracedScene, evaluationScene;

    public RayBatch(int capacity) {
        if (capacity < 1 || capacity > MAX_RAYS) throw new IllegalArgumentException("Invalid ray capacity");
        this.capacity = capacity;
        input = ByteBuffer.allocateDirect(INPUT_BYTES * capacity).order(ByteOrder.nativeOrder());
        output = ByteBuffer.allocateDirect(OUTPUT_BYTES * capacity).order(ByteOrder.nativeOrder());
    }

    public int capacity() { return capacity; }
    public int size() { return size; }
    public void clear() { generation++; ready = size = 0; tracedScene = evaluationScene = 0; }

    /** Trace geometry only. A limit of zero permits the sky, a positive limit returns MISS on escape. */
    public int intersect(Vec3 origin, Vec3 direction, float nm, float limit, int flags) {
        check(flags, LOOK);
        return append(origin, direction, nm, limit, 0, AIR, AIR, INTERSECT | flags, null);
    }

    /** Find the surrounding medium at a point, e.g. for an arbitrary new camera. */
    public int mediumAt(Vec3 origin) { return append(origin, UP, 550, 0, 0, AIR, AIR, LOCATE, null); }

    /** Straight transmittance. Solid dielectric interfaces block this ray. Zero distance means infinity. */
    public int visibility(Vec3 origin, Vec3 direction, float nm, float distance, int seed,
                          int medium, int outer, int flags) {
        check(flags, LOOK);
        return append(origin, direction, nm, distance, seed, medium, outer, SHADOW | flags, null);
    }

    int primary(Vec3 eye, Vec3 direction, float nm, int seed, int flags) {
        check(flags, DIRECT | REFLECT | TRANSMIT | SOLAR);
        return append(eye, direction, nm, 0, seed, CAMERA_MEDIUM, AIR, SCATTER | LOOK | CAMERA | flags, null);
    }

    /** One sampled radiance event, including the segment to it. No path roulette. */
    public int step(Vec3 origin, Vec3 direction, float nm, int seed, int medium, int outer, int flags) {
        check(flags, LOOK | DIRECT | REFLECT | TRANSMIT | SOLAR);
        return append(origin, direction, nm, 0, seed, medium, outer, SCATTER | flags, null);
    }

    /** Like step, with a caller-chosen outgoing direction at non-delta events. */
    public int evaluate(Vec3 origin, Vec3 direction, float nm, int seed, int medium, int outer,
                        int flags, Vec3 outgoing) {
        check(flags, LOOK | DIRECT | REFLECT | TRANSMIT | SOLAR);
        return append(origin, direction, nm, 0, seed, medium, outer, SCATTER | EVALUATE | flags,
                Objects.requireNonNull(outgoing));
    }

    /**
     * Replay a stepped surface or volume with a chosen outgoing direction.
     * Keeps the incoming ray, pupil, free flight, spatial sample and solar
     * proposal. Trace this batch on the original scene. The direct shadow
     * test is skipped. Count the segment, camera sources and lighting once.
     * As for the explicit evaluate overload, divide scatter() by your own
     * sampling density when using the result as a continuation. Use an
     * independent random stream for this choice. The original native
     * direction draw is skipped during replay.
     *
     * @since 0.5.0
     */
    public int evaluate(Result hit, Vec3 outgoing) {
        Objects.requireNonNull(outgoing);
        Event event = hit.event();
        int options = hit.source().getInt(hit.in + 32);
        if ((event != Event.SURFACE && event != Event.VOLUME) || (options & 3) != SCATTER)
            throw new IllegalArgumentException("Expected a stepped surface or volume");
        long scene = hit.scene();
        if (evaluationScene != 0 && evaluationScene != scene)
            throw new IllegalArgumentException("Cannot mix evaluations from different scenes");
        int p = copyInput(hit);
        input.putInt(p + 32, SCATTER | EVALUATE | (options & (LOOK | CAMERA | SOLAR)));
        put(p + 48, outgoing, 0);
        evaluationScene = scene;
        return size++;
    }

    /**
     * Replay a smooth dielectric event with a forced branch. Reuses the
     * original incoming ray, free-flight samples and stochastic coverage.
     * Add the two forced continuation weights, counting foreground once.
     */
    public int branch(Result hit, int branch) {
        if (hit.event() != Event.BOUNDARY || !hit.delta() || (branch != REFLECT && branch != TRANSMIT))
            throw new IllegalArgumentException("Expected a stepped smooth dielectric and one forced branch");
        int p = copyInput(hit);
        int options = input.getInt(p + 32) & ~(EVALUATE | REFLECT | TRANSMIT);
        input.putInt(p + 32, options | branch);
        return size++;
    }

    private int copyInput(Result hit) {
        if (size >= capacity) throw new IllegalStateException("Ray batch full");
        int p = size * INPUT_BYTES;
        ByteBuffer original = hit.source();
        // Absolute copies preserve both buffer positions. When appending to
        // the source batch the new row lies beyond all readable results.
        input.put(p, original == input ? original.duplicate() : original, hit.in, INPUT_BYTES);
        return p;
    }

    /** Append the continuation to the next batch, preserving medium state, wavelength and RNG. */
    public int follow(Result r, int flags) {
        check(flags, DIRECT | REFLECT | TRANSMIT | SOLAR);
        if (!(r.weight() > 0)) throw new IllegalArgumentException("No continuation");
        if ((r.delta() || r.roughBoundary()) && r.look()) flags |= LOOK;
        return step(r.origin(), r.direction(), r.nm(), r.seed(), r.medium(), r.outer(), flags);
    }

    private static void check(int flags, int allowed) {
        if ((flags & ~allowed) != 0 || (flags & (REFLECT | TRANSMIT)) == (REFLECT | TRANSMIT))
            throw new IllegalArgumentException("Invalid ray flags");
    }

    private void put(int p, Vec3 v, float w) {
        input.putFloat(p, v.x).putFloat(p + 4, v.y).putFloat(p + 8, v.z).putFloat(p + 12, w);
    }

    private int append(Vec3 origin, Vec3 direction, float nm, float limit, int seed, int medium, int outer,
                       int options, Vec3 outgoing) {
        if (size >= capacity) throw new IllegalStateException("Ray batch full");
        int p = size * INPUT_BYTES;
        put(p, origin, limit);
        put(p + 16, direction, nm);
        input.putInt(p + 32, options).putInt(p + 36, seed).putInt(p + 40, medium).putInt(p + 44, outer);
        if (outgoing != null) put(p + 48, outgoing, 0);
        return size++;
    }

    void trace(long id) {
        if (evaluationScene != 0 && evaluationScene != id)
            throw new IllegalArgumentException("Trace replayed evaluations on the original scene");
        generation++;
        ready = 0;
        if (size > 0) RayScene.submit(id, size, input, output);
        tracedScene = id;
        ready = size;
    }

    public Result get(int index) {
        return new Result(Objects.checkIndex(index, ready));
    }

    /** A view into the output buffer. Missing attributes are zero, missing geometry IDs are -1. */
    public final class Result {
        private final int in, out;
        private final long epoch = generation;
        private Result(int i) { in = i * INPUT_BYTES; out = i * OUTPUT_BYTES; }
        private void checkValid() {
            if (epoch != generation) throw new IllegalStateException("Expired ray result");
        }
        private int word(int offset) { checkValid(); return output.getInt(out + offset); }
        private float value(int offset) { checkValid(); return output.getFloat(out + offset); }
        private Vec3 vec(int offset) {
            checkValid();
            int p = out + offset;
            return new Vec3(output.getFloat(p), output.getFloat(p + 4), output.getFloat(p + 8));
        }
        private ByteBuffer source() { checkValid(); return input; }
        private long scene() { checkValid(); return tracedScene; }
        public Vec3 incoming() {
            checkValid();
            return new Vec3(input.getFloat(in + 16), input.getFloat(in + 20), input.getFloat(in + 24));
        }
        public float nm() { checkValid(); return input.getFloat(in + 28); }
        public boolean look() { checkValid(); return (input.getInt(in + 32) & LOOK) != 0; }

        public Event event() { return EVENTS[word(0)]; }
        public int material() { return word(4); }
        public int kind() { return material() & 255; }
        public int medium() { return word(8); }
        public int outer() { return word(12); }
        public Vec3 position() { return vec(16); }
        public float distance() { return value(28); }
        public Vec3 geometricNormal() { return vec(32); }
        public float coverage() { return value(44); }
        public Vec3 shadingNormal() { return vec(48); }
        public float alpha() { return value(60); }
        public Vec3 albedo() { return vec(64); }
        /** Mean scattering cosine at nm(). This also describes non-HG phase functions. */
        public float phaseG() { return event() == Event.VOLUME ? value(76) : 0; }
        /** Whether this collision used the molecular plus particle phase function. */
        public boolean naturalWater() { return molecularFraction() > 0; }
        /** A collision with entrained air in liquid water. Use scatter() and
         * pdf() independently. The proposal covers all wavelengths. */
        public boolean bubble() { return event() == Event.VOLUME && (word(196) & 256) != 0; }
        /** Fraction of the angular density contributed by molecules in the mixture at nm().
         * Zero for other models. Use scatter() and pdf() for transport, even for pure water. */
        public float molecularFraction() { return event() == Event.VOLUME ? value(248) : 0; }
        /** Effective diffuse reference after texture and graphics program selection. */
        public Pigment pigment() { return event() == Event.SURFACE ? Pigment.fromCode((int) value(76)) : Pigment.GENERIC; }
        public Vec3 f0() { return vec(80); }
        /** Intrinsic diffuse coefficient at nm(), including the reflectance stage. Zero for a pure
         *  interface, a conductor or a procedural light. Spatial scattering may exit elsewhere.
         *  On a leaf the reflected flux also includes the factor (1 - translucency()).
         *  See {@link #leafReflection()} and {@link #leafTransmission()} for the two fluxes. */
        public float reflectance() { return value(92); }
        /** Signed linear RGB sensitivity per nm, before correction for wavelength sampling. */
        public Vec3 observer() { return vec(96); }
        /** Segment throughput before emission, direct lighting and scattering. */
        public float segment() { return value(108); }
        public float radiance() { return value(112); }
        public float keyRadiance() { return value(116); }
        public float lightHitPdf() { return value(120); }
        public float keyHitPdf() { return event() == Event.SKY ? value(124) : 0; }
        /** Camera radiance from clouds, finite air and the optional landscape transition
         * at nm(). A sky escape through a thin filter includes the source
         * between the camera and the nearest filter. Integrate with the observer
         * once per camera lane, before segment throughput and any splitting. */
        public float aerialRadiance() { return event() == Event.SKY ? value(76) : value(124); }

        /** Offset origin for the next ray. May include spatial subsurface displacement. */
        public Vec3 origin() { return vec(128); }
        /** Continuation multiplier excluding segment. For evaluate this is the scattering value. */
        public float weight() { return value(140); }
        public Vec3 direction() { return vec(144); }
        public float pdf() { return value(156); }
        public Vec3 lightDirection() { return vec(160); }
        public float lightPdf() { return value(172); }
        public float incident() { return value(176); }
        public float directScatter() { return value(180); }
        public float directScatterPdf() { return value(184); }
        public float lightDistance() { return value(188); }
        public int seed() { return word(192); }
        public boolean front() { return (word(196) & 1) != 0; }
        public boolean delta() { return (word(196) & 2) != 0; }
        public boolean reflected() { return (word(196) & 4) != 0; }
        public boolean spatial() { return (word(196) & 8) != 0; }
        public boolean leaf() { return (word(196) & 16) != 0; }
        /** Paired leaf reference attached to the material, independent of pigment(). */
        public LeafOptics leafOptics() { return leaf() ? LeafOptics.attached(material()) : LeafOptics.NONE; }
        public int metal() { return event() == Event.VOLUME ? 0 : (word(196) >>> 8) & 255; }
        public int tag() { return (word(196) >>> 16) & 255; }
        public int coat() { return word(196) >>> 24; }
        public int instance() { return word(200); }
        public int quad() { return word(204); }
        /** Camera-only RGB contribution. Add before multiplying by segment or observer. */
        public Vec3 foreground() { return vec(208); }
        /** Already included in segment(). */
        public float foregroundT() { return value(220); }
        /** Full geometric area of an emitter quad in square blocks, zero for other events.
         * Includes dark or masked portions. For MIS use the returned sampling density,
         * which accounts for selection and any restriction of the sampled region. */
        public float area() { return value(224); }
        private boolean frostedLeaf() {
            float layer = value(228);
            return layer <= -64 && layer > -65536;
        }
        /** Quantized spatial diffusion mask at the incident texel. One for an unmasked
         *  solid profile, zero for non-diffusion materials and metal texels. Independent
         *  of profile strength, chart availability and the sampled spatial branch. */
        public float diffusionMask() {
            return DiffusionProfile.queryMask(material(), metal(), value(228));
        }
        /** Transmitted share of a thin diffuse proposal, before the specular choice.
         *  On opaque diffusion profiles this is zero. See {@link #diffusionMask()}.
         *  For snow on foliage this is smaller than the LabPBR share. */
        public float translucency() {
            if (kind() == DiffusionProfile.MATERIAL) return 0;
            if (frostedLeaf()) return ((int)(-value(228) / 64) / 380f) / (1 + snowScattering());
            return Math.max(0, value(228));
        }
        /** Reflected and transmitted leaf fluxes at nm() before angular and Fresnel terms.
         *  Includes the paired profile and any snow. Both return zero on other materials. */
        public float leafReflection() { return leaf() ? (1 - translucency()) * reflectance() : 0; }
        /** See {@link #leafReflection()}. This is a flux fraction, not a sampling probability. */
        public float leafTransmission() { return leaf() ? value(248) : 0; }
        /** Fraction of the surface covered by upright fibres, before immersion. */
        public float sheen() { return value(228) < -1 ? 0 : Math.max(0, -value(228)); }
        /** Fraction of rough diffuse return assigned to the wood cone after material edits. */
        public float grain() { return value(228) <= -65536 ? ((int)-value(228) >>> 16) / 255f : 0; }
        /** Dimensionless scattering thickness S of the snow coating, zero on bare surfaces. */
        public float snowScattering() {
            float layer = value(228);
            if (frostedLeaf()) {
                float root = (-layer % 64) / 8;
                return root * root;
            }
            return layer < -2 && layer > -64 ? -2 - layer : 0;
        }
        /** World-space UV fibre axis before projection onto the shading plane.
         *  Either sign represents the same grain. Zero when absent. */
        public Vec3 grainAxis() {
            if (grain() == 0) return new Vec3(0, 0, 0);
            int code = (int)-value(228);
            float u = (code & 255) / 126f - 1, v = (code >>> 8 & 255) / 126f - 1;
            float w = 1 - Math.abs(u) - Math.abs(v);
            if (w < 0) return new Vec3(Math.copySign(1 - Math.abs(v), u),
                    Math.copySign(1 - Math.abs(u), v), w).unit();
            return new Vec3(u, v, w).unit();
        }
        public int contact() { return word(232); }
        public Light light() { return LIGHTS[word(236)]; }
        public boolean displaced() { return (word(196) & 32) != 0; }
        public boolean upperTriangle() { return (word(196) & 64) != 0; }
        public float scatter() { return value(240); }
        public float reversePdf() { return value(244); }
        /** Sample-only GGX or wet glass event. Use weight() directly without a competing light PDF. */
        public boolean roughBoundary() { return (word(196) & 128) != 0; }
        /** A local water layer on glass. The sampled step includes both boundaries and any internal reflections. */
        public boolean wetGlass() { return roughBoundary() && alpha() == 0 && coat() != 0; }
        /** Interface interactions in this step, zero on an ordinary boundary or geometry query. */
        public int facetCount() { return roughBoundary() ? (int)value(248) : 0; }
        public float fresnel() { return roughBoundary() || leaf() || event() == Event.VOLUME ? 0 : value(248); }
        public float eta() { return delta() || roughBoundary() ? value(252) : 0; }
        /** Unmodified BSDF or phase PDF. Useful for estimating roulette survival with guiding. */
        public float ordinaryPdf() { return delta() || roughBoundary() ? pdf() : value(252); }
    }
}
