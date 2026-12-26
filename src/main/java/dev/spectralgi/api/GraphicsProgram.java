package dev.spectralgi.api;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * A portable, immutable graphics pack. Compilation uses no game classes, native compiler, file system
 * or GPU. The same bounded instruction stream travels with a photo or cinema frame to every worker.
 * Loading a scene never causes arbitrary native or Java code to be loaded.
 */
public final class GraphicsProgram {
    public static final int VERSION = 1;
    public static final int MAX_SOURCE = 65536;
    static final int MAGIC = 73911;
    public static final int MAX_TEMPORARIES = 8, MAX_INSTRUCTIONS = 80;
    public static final int MAX_WORDS = Environment.MAX_GRAPHICS_FLOATS / 4;
    // A curve needs the program header, stage header, input and opcode.
    static final int MAX_KNOTS = 4 * (MAX_WORDS - 4);
    static final float MIN_STEP = 1e-12f;
    public static final GraphicsProgram EMPTY = new GraphicsProgram(new EnumMap<>(Stage.class));

    // Append only within a format version. The native verifier reads the same ABI in graphics.h.
    public enum Stage {
        SKY, KEY, ALBEDO, ROUGHNESS, NORMAL, F0, EMISSION, BSDF, SPECTRUM, PROPOSAL, ROULETTE, POST,
        ILLUMINANT, WATER, PHASE, INDEX, LIGHTS, TAG, CONDUCTOR, FILM, SENSOR, WAVELENGTH, CLOUD, ANISOTROPY, FROST, PIGMENT,
        REFLECTANCE, SHEEN, AIRGLOW, SKY_BANDS, GLASS_WATER, RAIN_FILM, PRECIPITATION, STREAK, GRAIN, SNOW;
        public String id() { return name().toLowerCase(Locale.ROOT); }
    }

    enum Op {
        CONST, VALUE, TIME, SUN, DAYLIGHT, RAIN, THUNDER, WETNESS, WIND, DIR, POSITION, NORMAL,
        ALBEDO, ROUGHNESS, METAL, LEAF, ANGLE, LAMBDA, DEPTH, THROUGHPUT, UV,
        NEG, SIN, COS, ABS, SQRT, SATURATE, EXP, LOG, FLOOR, FRACT, LENGTH, NORMALIZE, LUMA, NOISE, SWIZZLE,
        ADD, SUB, MUL, DIV, MIN, MAX, POW, DOT, CROSS, STEP,
        VEC3, MIX, CLAMP, SMOOTHSTEP, SOURCE, BLACKBODY, METAL_ID, TAG, TEXEL, TAP, CURVE,
        VIEW_RAY, UNDERWATER, MOONLIGHT, WATER_PATH;

        int operands() {
            if (this == SOURCE || this == METAL_ID || this == TAG || this == TEXEL ||
                    this == VIEW_RAY || this == UNDERWATER || this == MOONLIGHT || this == WATER_PATH) return 0;
            if (this == BLACKBODY || this == TAP || this == CURVE) return 1;
            return ordinal() < NEG.ordinal() ? 0 : ordinal() < ADD.ordinal() ? 1 : ordinal() < VEC3.ordinal() ? 2 : 3;
        }
        boolean allowed(Stage stage) {
            boolean glazing = stage == Stage.FROST || stage == Stage.GLASS_WATER;
            boolean particle = stage == Stage.PRECIPITATION || stage == Stage.STREAK;
            boolean surface = stage == Stage.PIGMENT || stage == Stage.SHEEN || stage == Stage.RAIN_FILM ||
                    stage == Stage.GRAIN || stage == Stage.SNOW ||
                    stage.ordinal() >= Stage.ALBEDO.ordinal() && stage.ordinal() <= Stage.F0.ordinal();
            boolean scatter = stage == Stage.BSDF || stage == Stage.SPECTRUM || stage == Stage.PROPOSAL;
            boolean optical = stage == Stage.CONDUCTOR || stage == Stage.FILM || stage == Stage.REFLECTANCE;
            return switch (this) {
                case TEXEL, TAP, VIEW_RAY, UNDERWATER, MOONLIGHT, WATER_PATH -> stage == Stage.POST;
                case DIR -> stage == Stage.SKY || stage == Stage.KEY || stage == Stage.ILLUMINANT || stage == Stage.AIRGLOW || particle;
                case POSITION -> surface || stage == Stage.TAG || stage == Stage.ILLUMINANT || glazing || particle;
                case NORMAL -> surface || stage == Stage.TAG || stage == Stage.ILLUMINANT || glazing;
                case UV -> stage == Stage.POST || stage == Stage.EMISSION || surface || stage == Stage.TAG || stage == Stage.CLOUD || glazing;
                case SOURCE -> stage == Stage.ILLUMINANT || glazing || particle || stage == Stage.RAIN_FILM || stage == Stage.SNOW;
                case ALBEDO -> stage == Stage.ILLUMINANT || glazing || surface || scatter || optical || stage == Stage.ANISOTROPY || stage == Stage.TAG;
                case ROUGHNESS, METAL, LEAF, METAL_ID -> surface || scatter || optical || stage == Stage.ANISOTROPY || stage == Stage.TAG;
                case TAG -> surface || scatter || optical || stage == Stage.ANISOTROPY;
                case ANGLE -> scatter;
                case LAMBDA -> stage == Stage.SPECTRUM || stage == Stage.ILLUMINANT || optical ||
                        stage == Stage.WATER || stage == Stage.INDEX || stage == Stage.SENSOR || stage == Stage.WAVELENGTH || stage == Stage.SKY_BANDS;
                case BLACKBODY -> stage == Stage.SPECTRUM || stage == Stage.ILLUMINANT || stage == Stage.SENSOR || stage == Stage.WAVELENGTH || stage == Stage.SKY_BANDS;
                case DEPTH, THROUGHPUT -> stage == Stage.ROULETTE;
                default -> true;
            };
        }
    }
    // Literal ordinates are owned by the compiler, never supplied by reference
    // to a public method. They travel with their instruction through overlays.
    record Word(Op op, float x, float y, float z, float[] table) {
        Word(Op op, float x, float y, float z) { this(op, x, y, z, null); }
        Word(Op op) { this(op, 0, 0, 0); }
        int payload() { return table == null ? 0 : (table.length + 3) / 4; }
    }
    private final EnumMap<Stage, List<Word>> code;
    private final float[] packed;
    private final long stageBits;
    private final boolean readsPostImage, readsWaterPath;

    private GraphicsProgram(EnumMap<Stage, List<Word>> code) {
        this.code = code;
        long mask = 0;
        for (Stage stage : code.keySet()) mask |= 1L << stage.ordinal();
        stageBits = mask;
        readsPostImage = code.containsKey(Stage.POST) && code.get(Stage.POST).stream().anyMatch(w -> w.op() == Op.TAP);
        readsWaterPath = code.containsKey(Stage.POST) && code.get(Stage.POST).stream().anyMatch(w -> w.op() == Op.WATER_PATH);
        int count = code.values().stream().mapToInt(List::size).sum();
        if (count == 0) { packed = new float[0]; return; }
        int words = 1 + count + code.size();
        for (var stage : code.values()) for (var word : stage) words += word.payload();
        if (words > MAX_WORDS)
            throw new IllegalArgumentException("Graphics program needs " + words + " words, maximum " + MAX_WORDS);
        packed = new float[4 * words];
        packed[0] = MAGIC;
        packed[1] = VERSION;
        packed[2] = code.size();
        packed[3] = count;
        int p = 4;
        for (var entry : code.entrySet()) {
            packed[p] = entry.getKey().ordinal();
            packed[p + 1] = entry.getValue().size();
            p += 4;
            for (var word : entry.getValue()) {
                packed[p++] = word.op.ordinal();
                packed[p++] = word.x;
                packed[p++] = word.y;
                packed[p++] = word.z;
                if (word.table != null) {
                    System.arraycopy(word.table, 0, packed, p, word.table.length);
                    p += 4 * word.payload();
                }
            }
        }
    }

    /** Parse a UTF-8 .sgi file. Errors contain a line and column. */
    public static GraphicsProgram compile(String source) {
        var code = Expressions.parse(Objects.requireNonNull(source));
        return code.isEmpty() ? EMPTY : new GraphicsProgram(code);
    }

    /** Read the stages in a scene or movie frame. An unextended camera has no program.
     *  Validates stack effects and the inputs each stage may read before allowing overlays. */
    public static GraphicsProgram embedded(float[] camera) {
        Objects.requireNonNull(camera);
        check(camera.length >= 32);
        int p = Environment.parameterCount(camera), n = camera.length;
        if (n <= p) return EMPTY;
        Stage[] stages = Stage.values();
        Op[] ops = Op.values();
        check(n >= p + 4 && n <= p + 4 * MAX_WORDS);
        for (int i = p; i < n; i++) check(Math.abs(camera[i]) <= 1.e7f);
        check(camera[p] == MAGIC && camera[p + 1] == VERSION);
        int count = integer(camera[p + 2], stages.length);
        int words = integer(camera[p + 3], stages.length * MAX_INSTRUCTIONS);
        p += 4;
        check(count > 0 && p + 4 * (words + count) <= n);
        var code = new EnumMap<Stage, List<Word>>(Stage.class);
        for (int i = 0; i < count; i++) {
            check(p + 4 <= n);
            Stage stage = stages[integer(camera[p], stages.length - 1)];
            int length = integer(camera[p + 1], MAX_INSTRUCTIONS);
            p += 4;
            check(length > 0 && p + 4 * length <= n && !code.containsKey(stage));
            var block = new ArrayList<Word>(length);
            int sp = 0;
            words -= length;
            for (int k = 0; k < length; k++) {
                check(p + 4 <= n);
                Op op = ops[integer(camera[p], ops.length - 1)];
                sp -= op.operands();
                check(sp >= 0 && sp < MAX_TEMPORARIES && op.allowed(stage));
                sp++;
                if (op == Op.SWIZZLE) for (int c = 1; c <= 3; c++) integer(camera[p + c], 2);
                float x = camera[p + 1], y = camera[p + 2], z = camera[p + 3];
                p += 4;
                float[] data = null;
                if (op == Op.CURVE) {
                    int size = integer(z, MAX_KNOTS), padded = (size + 3) & ~3;
                    check(y >= MIN_STEP && size >= 2 && p + padded <= n);
                    data = Arrays.copyOfRange(camera, p, p + size);
                    for (int j = size; j < padded; j++) check(camera[p + j] == 0);
                    p += padded;
                }
                block.add(new Word(op, x, y, z, data));
            }
            check(sp == 1);
            code.put(stage, List.copyOf(block));
        }
        check(p == n && words == 0);
        return new GraphicsProgram(code);
    }

    private static int integer(float x, int max) {
        check(x >= 0 && x <= max && x == (int)x);
        return (int)x;
    }
    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid embedded graphics program");
    }

    /** Retain unmodified stages, replacing only those provided by the higher-priority pack. */
    public GraphicsProgram overlay(GraphicsProgram override) {
        Objects.requireNonNull(override);
        if (override.isEmpty()) return this;
        if (isEmpty()) return override;
        var merged = new EnumMap<>(code);
        merged.putAll(override.code);
        return new GraphicsProgram(merged);
    }

    /**
     * Compose corresponding stages in source order. Each read of value
     * in the next expression sees this expression's result. Other inputs,
     * including image taps, remain the inputs to the original stage.
     * The combined expressions share the ordinary execution limits.
     * Use {@link #overlay} to replace entire stages instead.
     */
    public GraphicsProgram andThen(GraphicsProgram next) {
        Objects.requireNonNull(next);
        if (next.isEmpty()) return this;
        if (isEmpty()) return next;
        var merged = new EnumMap<>(code);
        next.code.forEach((stage, words) ->
                merged.put(stage, ExpressionOrder.chain(stage, code.get(stage), words)));
        return new GraphicsProgram(merged);
    }

    /** These transfer and proposal stages require the wavelength walk, even for live frames. */
    public boolean requiresSpectralWalk() {
        return code.containsKey(Stage.SPECTRUM) || code.containsKey(Stage.ILLUMINANT) || code.containsKey(Stage.WATER) ||
                code.containsKey(Stage.PHASE) || code.containsKey(Stage.INDEX) || code.containsKey(Stage.LIGHTS) ||
                code.containsKey(Stage.CONDUCTOR) || code.containsKey(Stage.FILM) || code.containsKey(Stage.SENSOR) ||
                code.containsKey(Stage.WAVELENGTH) || code.containsKey(Stage.PIGMENT) || code.containsKey(Stage.REFLECTANCE) ||
                code.containsKey(Stage.SKY_BANDS);
    }
    public boolean isEmpty() { return packed.length == 0; }
    /** Stage presence in the low 32 slots. Use {@link #stageBits()} for the complete set. */
    public int stageMask() { return (int)stageBits; }
    /** All declared stages, one bit per {@link Stage#ordinal()}. Excludes derived post dependencies. */
    public long stageBits() { return stageBits; }
    /** Whether the display stage needs an immutable input image for neighbour taps. */
    public boolean readsPostImage() { return readsPostImage; }

    /** Whether the post stage requests a pinhole path-length guide for visible water. */
    public boolean readsWaterPath() { return readsWaterPath; }
    public Set<Stage> stages() { return Set.copyOf(code.keySet()); }

    /** Costs after composition, let expansion and stack scheduling. */
    public record StageUsage(Stage stage, int instructions, int temporaries, int tableWords) {}
    public List<StageUsage> usage() {
        var result = new ArrayList<StageUsage>(code.size());
        code.forEach((stage, words) -> {
            int peak = 0, stack = 0, tables = 0;
            for (var word : words) {
                stack += 1 - word.op().operands();
                peak = Math.max(peak, stack);
                tables += word.payload();
            }
            result.add(new StageUsage(stage, words.size(), peak, tables));
        });
        return List.copyOf(result);
    }

    /** Number of four-float words, including headers and tables. */
    public int wordCount() { return packed.length / 4; }

    /** SHA-256 of the compiled program in stage order, encoded as big-endian binary32. */
    public String fingerprint() {
        var bytes = ByteBuffer.allocate(packed.length * Float.BYTES);
        for (float word : packed) bytes.putInt(Float.floatToRawIntBits(word));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.array()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** Install on a copy. EMPTY removes a previously installed program. */
    public float[] apply(float[] camera) {
        Objects.requireNonNull(camera);
        if (camera.length < 32) throw new IllegalArgumentException("Expected a complete camera block");
        int fields = Environment.parameterCount(camera);
        if (isEmpty()) return Arrays.copyOf(camera, fields);
        int offset = Math.max(Environment.FLOATS, fields);
        float[] out = Arrays.copyOf(fields < Environment.FLOATS ? Environment.from(camera).snapshot() : camera,
                                    offset + packed.length);
        System.arraycopy(packed, 0, out, offset, packed.length);
        if (code.containsKey(Stage.SKY) || code.containsKey(Stage.KEY)) out[32] = (int)out[32] | 1;
        return out;
    }
}
