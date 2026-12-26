package dev.spectralgi.api;

/**
 * Integrates horizontal wind for one world or shot. Supply a fresh frame
 * each time. A frame with explicit cloudTravel or cloudDisplacement sets
 * a new anchor. The first frame or a rewind starts at its recorded drift.
 * The input and the graphics program are preserved.
 */
public final class WindTrack {
    private double last = Double.NaN;
    private double x, z, vx, vz;

    public void reset() { last = Double.NaN; }

    /** Sample in increasing simulation seconds. Linear velocity ramps integrate exactly. */
    public float[] apply(double seconds, float[] camera) {
        if (!Double.isFinite(seconds)) throw new IllegalArgumentException("Invalid wind time");
        var env = Environment.from(camera);
        if (camera.length < Environment.FLOATS) camera = env.snapshot();
        double speed = camera[37];
        double u = Math.cos(camera[36]) * speed, v = Math.sin(camera[36]) * speed;
        if (!Double.isFinite(u + v)) throw new IllegalArgumentException("Invalid wind velocity");
        double dt = seconds - last;
        boolean anchor = !(dt >= 0) || camera[49] > 0;
        double dx = anchor ? env.cloudDisplacementX() : x + .5 * (vx + u) * dt;
        double dz = anchor ? env.cloudDisplacementZ() : z + .5 * (vz + v) * dt;
        env.cloudDisplacement(dx, dz);
        last = seconds;
        x = dx;
        z = dz;
        vx = u;
        vz = v;
        return env.snapshot();
    }
}
