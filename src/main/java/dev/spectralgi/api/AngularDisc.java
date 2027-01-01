package dev.spectralgi.api;

/**
 * Round source on the celestial sphere, specified by its full apparent
 * diameter in degrees. All pixel measurements are geometric, before
 * antialiasing, defocus, obstructions, phase, highlights or bloom.
 */
public record AngularDisc(double degrees) {
    public AngularDisc {
        if (!(degrees>0 && degrees<180)) throw new IllegalArgumentException("Expected 0 < diameter < 180 degrees");
    }
    private double radius() { return Math.toRadians(degrees)*.5; }

    /** Area of the spherical cap, in steradians. */
    public double solidAngle() {
        double half=Math.sin(radius()*.5);
        return 4*Math.PI*half*half;
    }

    /** Diameter on the optical axis. The vertical half-angle tangent is camera[12]. */
    public double diameterPixels(int height,double tanHalfVerticalFov) {
        if (height<1 || !(tanHalfVerticalFov>0 && Double.isFinite(tanHalfVerticalFov)))
            throw new IllegalArgumentException("Invalid film projection");
        return height*Math.tan(radius())/tanHalfVerticalFov;
    }

    /**
     * Full area of the projected ellipse, including any portion outside
     * the film. Assumes square pixels. The axis angle is the separation
     * in degrees from the centre of the frame. The cone must be entirely
     * in front of the camera for its projection to be bounded.
     */
    public double areaPixels(int height,double tanHalfVerticalFov,double axisDegrees) {
        if (!(axisDegrees>=0 && axisDegrees<90-degrees*.5))
            throw new IllegalArgumentException("Disc crosses the camera plane");
        double r=.5*diameterPixels(height,tanHalfVerticalFov);
        double q=Math.sin(Math.toRadians(axisDegrees))/Math.cos(radius());
        double d=1-q*q;
        if (!(d>0)) throw new IllegalArgumentException("Unbounded disc");
        return Math.PI*r*r/(d*Math.sqrt(d));
    }
}
