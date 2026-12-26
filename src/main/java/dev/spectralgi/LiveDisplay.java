package dev.spectralgi;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;

/** Display controls of one presented frame. The camera's physical medium and
 * the film's linear radiance are independent of the presentation controls. */
public record LiveDisplay(float bloom, float night, float daylight, Fog fog) {
    public static final LiveDisplay DEFAULT = new LiveDisplay(Look.BLOOM, Look.NIGHT, 0, Fog.CLEAR);
    public static final LiveDisplay OFF = new LiveDisplay(0, 0, 0, Fog.CLEAR);

    public LiveDisplay {
        Objects.requireNonNull(fog);
        if (!(bloom >= 0 && bloom <= 4 && night >= 0 && night <= 1 && daylight >= 0 && daylight <= 1))
            throw new IllegalArgumentException("Invalid display strength");
    }

    /** Distances are in blocks. A zero range turns off the terrain fade. */
    public record Fog(float start, float end, boolean sphere, float red, float green, float blue,
                      float alpha, float aerial) {
        public static final Fog CLEAR = new Fog(0, 0, false, 0, 0, 0, 0, 0);

        private static boolean usableRange(float start, float end) {
            float range = end - start;
            return range > 0 && Float.isFinite(range) && Float.isFinite(1 / range);
        }

        public Fog {
            if ((!(start == 0 && end == 0) && !usableRange(start, end)) ||
                    !Float.isFinite(red) || !Float.isFinite(green) || !Float.isFinite(blue) ||
                    !(alpha >= 0 && alpha <= 1 && aerial >= 0 && aerial <= 1))
                throw new IllegalArgumentException("Invalid terrain fog");
        }

        static Fog fromGame(float start, float end, boolean sphere, float[] color, float aerial) {
            // RenderSystem can be set by other mods. Ignore a malformed
            // fade for one frame without shutting down the whole renderer.
            if (!usableRange(start, end) || color == null || color.length < 3 ||
                    !Float.isFinite(color[0]) || !Float.isFinite(color[1]) || !Float.isFinite(color[2]) ||
                    (color.length > 3 && !Float.isFinite(color[3])) || !Float.isFinite(aerial)) return CLEAR;
            return new Fog(start, end, sphere, color[0], color[1], color[2],
                    color.length > 3 ? Math.clamp(color[3], 0, 1) : 1, Math.clamp(aerial, 0, 1));
        }

        void apply() { NativeBridge.terrainFog(start, end, sphere, red, green, blue, alpha, aerial); }
    }

    /** Match the final medium after the wave and boat tests in the renderer. */
    LiveDisplay inMedium(int medium) {
        if ((medium & 255) != 3 || (daylight == 0 && fog.equals(Fog.CLEAR))) return this;
        return new LiveDisplay(bloom, night, 0, Fog.CLEAR);
    }

    static LiveDisplay select(String look, String fog, LiveDisplay captured) {
        if (("captured".equals(look) || "captured".equals(fog)) && captured == null)
            throw new IllegalArgumentException("The scene has no recorded live display settings");
        LiveDisplay selected = switch (look) {
            case "on" -> DEFAULT;
            case "off" -> OFF;
            case "captured" -> captured;
            default -> throw new IllegalArgumentException("Expected --look on, off or captured");
        };
        if (fog == null) return selected;
        Fog fade;
        if (fog.equals("captured")) fade = captured.fog;
        else {
            int distance = Headless.integer(fog, 0, 65536);
            fade = distance == 0 ? Fog.CLEAR : new Fog(.75f * distance, distance, false, .66f, .79f, .88f, 1, .16f);
        }
        return new LiveDisplay(selected.bloom, selected.night, selected.daylight, fade);
    }

    void write(DataOutputStream out) throws IOException {
        out.writeFloat(bloom); out.writeFloat(night); out.writeFloat(daylight);
        out.writeFloat(fog.start); out.writeFloat(fog.end); out.writeInt(fog.sphere ? 1 : 0);
        out.writeFloat(fog.red); out.writeFloat(fog.green); out.writeFloat(fog.blue);
        out.writeFloat(fog.alpha); out.writeFloat(fog.aerial);
    }

    static LiveDisplay read(DataInputStream in) throws IOException {
        float bloom = in.readFloat(), night = in.readFloat(), daylight = in.readFloat();
        float start = in.readFloat(), end = in.readFloat();
        int shape = in.readInt();
        if (shape != 0 && shape != 1) throw new IOException("Invalid terrain fog shape");
        try {
            Fog fog = new Fog(start, end, shape != 0, in.readFloat(), in.readFloat(), in.readFloat(),
                    in.readFloat(), in.readFloat());
            return new LiveDisplay(bloom, night, daylight, fog);
        } catch (IllegalArgumentException bad) {
            throw new IOException("Invalid recorded live display", bad);
        }
    }

    // The game composites premultiplied RGBA8 after the native display pass.
    // Mirror the final shader in PNG readback. Leave the EXR and meter alone.
    static final String GRADE = """
            vec3 daylightLook(vec3 c, float coverage) {
                vec3 x = min(c / max(coverage, 0.003), vec3(1.0));
                float y = dot(x, vec3(0.2126, 0.7152, 0.0722));
                vec3 toe = 0.09 * (1.0 - x) * (1.0 - x) / (x + 0.05);
                float sun = smoothstep(0.26, 0.62, y) * (1.0 - smoothstep(0.66, 0.84, y));
                return c + daylight * coverage * x * (1.0 - x) * (toe + sun * vec3(0.22, 0.16, 0.08));
            }
            """;

    int grade(int rgba) {
        int alpha = rgba >>> 24;
        if (daylight == 0 || alpha == 0) return rgba;
        float inv = 1f / alpha;
        int r = rgba & 255, g = rgba >>> 8 & 255, b = rgba >>> 16 & 255;
        float x = Math.min(1, r*inv), y = Math.min(1, g*inv), z = Math.min(1, b*inv);
        float luma = .2126f*x + .7152f*y + .0722f*z;
        float sun = smooth(.26f, .62f, luma) * (1 - smooth(.66f, .84f, luma));
        float amount = daylight * alpha;
        return channel(r,x,amount,.22f*sun) | channel(g,y,amount,.16f*sun) << 8 |
                channel(b,z,amount,.08f*sun) << 16 | alpha << 24;
    }

    private static int channel(int c, float x, float amount, float sun) {
        float toe = .09f*(1-x)*(1-x)/(x+.05f);
        return Math.min(255, Math.round(c + amount*x*(1-x)*(toe+sun)));
    }

    private static float smooth(float low, float high, float y) {
        float x = Math.clamp((y-low)/(high-low), 0, 1);
        return x*x*(3-2*x);
    }
}
