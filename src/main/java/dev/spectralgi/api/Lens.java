package dev.spectralgi.api;

import dev.spectralgi.api.RayBatch.Vec3;

/**
 * A normalized thin lens. Focus is axial distance in blocks. Sensor
 * width is measured in mm, with one block per metre. The captured
 * field of view fixes framing. A zero f-number selects the pinhole.
 * Blades are the vertices of an inscribed polygon, zero for a disk.
 * Squeeze scales horizontal over vertical diameter at constant area.
 */
public record Lens(float focus, float fNumber, float sensorWidth, int blades,
                   float bladeAngle, float squeeze) {
    public static final Lens PINHOLE = new Lens(5, 0, 36, 0, 0, 1);
    public Lens {
        range("focus (blocks)", focus, .01f, 1_000_000);
        if (fNumber != 0) range("f-number", fNumber, .1f, 128);
        range("sensor width (mm)", sensorWidth, 1, 300);
        if (blades != 0) range("blade count", blades, 3, 16);
        range("blade angle (degrees)", bladeAngle, -360, 360);
        range("squeeze", squeeze, .125f, 8);
    }

    private static void range(String name, float x, float lo, float hi) {
        if (!(x >= lo && x <= hi))
            throw new IllegalArgumentException(name + " must be between " + lo + " and " + hi);
    }

    public boolean enabled() { return fNumber > 0; }
    public Lens focusAt(float distance) { return new Lens(distance, fNumber, sensorWidth, blades, bladeAngle, squeeze); }
    public Lens atStop(float stop) { return new Lens(focus, stop, sensorWidth, blades, bladeAngle, squeeze); }
    public Lens sensor(float mm) { return new Lens(focus, fNumber, mm, blades, bladeAngle, squeeze); }
    public Lens aperture(int n, float angle, float ratio) { return new Lens(focus, fNumber, sensorWidth, n, angle, ratio); }

    /** Focal length in mm at the current focus for the captured image angle. */
    public double focalLength(double tanHalfVerticalFov, double aspect) {
        if (!(tanHalfVerticalFov > 0 && aspect > 0 && Double.isFinite(tanHalfVerticalFov * aspect)))
            throw new IllegalArgumentException("Invalid lens projection");
        return 1 / (2 * tanHalfVerticalFov * aspect / sensorWidth + .001 / focus);
    }

    /** Maximum tangent-plane displacement of an infinitely distant source.
     * Includes anamorphic squeeze. This is a radius, independent of resolution. */
    public double infinityRadius(double tanHalfVerticalFov, double aspect) {
        if (!enabled()) return 0;
        return .0005 * focalLength(tanHalfVerticalFov, aspect)
                * Math.sqrt(Math.max(squeeze,1.0/squeeze)) / (fNumber * (double)focus);
    }

    /** The ray starts on the sampled aperture, in the coordinates of the scene. */
    public record Ray(Vec3 origin, Vec3 direction) {}

    Ray ray(float[] c, float x, float y, double u, double v) {
        double dx = 0, dy = 0;
        if (enabled()) {
            if (!(u >= 0 && u < 1 && v >= 0 && v < 1))
                throw new IllegalArgumentException("Expected two pupil variates in [0,1)");
            double r = .0005 * focalLength(c[12], c[13]) * Math.sqrt(u) / fNumber;
            double angle = 2 * Math.PI * v, q = 1, b = 0;
            if (blades != 0) {
                double h = Math.PI / blades, sector = Math.floor(v * blades);
                angle = Math.toRadians(bladeAngle) + (2 * sector + 1) * h;
                q = Math.cos(h);
                b = (2 * (v * blades - sector) - 1) * Math.sin(h);
            }
            double scale = Math.sqrt(squeeze);
            dx = r * scale * (q * Math.cos(angle) - b * Math.sin(angle));
            dy = r / scale * (q * Math.sin(angle) + b * Math.cos(angle));
        }
        Vec3 origin = offset(c, 0, (float)dx, (float)dy);
        return new Ray(origin, offset(c, 3, x - (float)dx / focus, y - (float)dy / focus).unit());
    }

    static Vec3 offset(float[] c, int k, float x, float y) {
        return new Vec3(c[k] + x * c[6] + y * c[9],
                        c[k+1] + x * c[7] + y * c[10],
                        c[k+2] + x * c[8] + y * c[11]);
    }
}
