package dev.spectralgi.api;

/**
 * Uniform, centred temporal aperture. At 24 fps, 180 degrees exposes for
 * 1/48 s. The renderer takes a full estimate at each stratum midpoint.
 * Outside the take the first or last pose is held. Radiance is averaged,
 * so changing the shutter angle alone does not change a steady exposure.
 */
public record Shutter(double angle, int samples) {
    public static final Shutter INSTANT = new Shutter(0,1);

    public Shutter {
        if (!(angle >= 0 && angle <= 360))
            throw new IllegalArgumentException("Shutter angle must be between 0 and 360 degrees");
        if (angle == 0 ? samples != 1 : samples < 2 || samples > 256)
            throw new IllegalArgumentException("Use one time sample at zero degrees or 2 to 256 with an open shutter");
    }

    public boolean active() { return samples > 1; }

    /** Representative time for the motion/depth guide and metadata. For
     * even sample counts this is the first stratum after the midpoint. */
    public int guide() { return samples / 2; }

    public double seconds(int frame, int frames, int fps, int index) {
        if (index < 0 || index >= samples || frame < 0 || frame >= frames || fps <= 0)
            throw new IllegalArgumentException("Invalid shutter time");
        return time(frame, frames, fps, index + .5);
    }

    /** Begin or end of a temporal stratum. Index zero opens the shutter,
     * index samples() closes it. Times outside the take hold the end pose. */
    public double boundary(int frame, int frames, int fps, int index) {
        if (index < 0 || index > samples || frame < 0 || frame >= frames || fps <= 0)
            throw new IllegalArgumentException("Invalid shutter boundary");
        return time(frame, frames, fps, index);
    }

    private double time(int frame, int frames, int fps, double index) {
        double offset = (index/samples - .5) * (angle/360.);
        return Math.clamp(frame+offset,0,frames-1.)/fps;
    }

    /** Distinct streams, exactly representable in the native float settings
     * block. The same stratum keeps its stream throughout the shot. */
    public int seed(int base, int index) {
        if (index < 0 || index >= samples) throw new IllegalArgumentException("Invalid shutter sample");
        return active() ? stream(base,index) : base;
    }

    /** A fresh stream per exposure when the proposal uses earlier frames.
     * Use the absolute zero-based frame number even for partial takes.
     * All 2^24 streams are distinct before this sequence repeats. Discard
     * trained proposals at that boundary if they depend on the old draws. */
    public int exposureSeed(int base, int frame, int index) {
        if (frame < 0 || index < 0 || index >= samples)
            throw new IllegalArgumentException("Invalid frame or shutter sample");
        return stream(base,frame*samples+index);
    }

    private static int stream(int base, int exposure) {
        // Only the low 24 bits are passed through the native float block.
        // Odd stride permutes that entire range even across integer overflow.
        return ((base ^ (base >>> 24)*0x45d9f3b) + exposure*0x9e3779) & 0xffffff;
    }
}
