package dev.spectralgi;

import dev.spectralgi.api.SnowCoating;

/**
 * A regional storm clock. The biome map selects where ice can settle.
 * Advance both mass and excess ice surface area analytically so a skipped
 * frame does not turn an old drift back into fresh powder.
 */
final class SnowHistory {
    private static final double NEW_RADIUS = 80, OLD_RADIUS = 440;
    private static final double SPECIFIC_EXCESS = 1 / NEW_RADIUS - 1 / OLD_RADIUS;
    private static final double AGE_RATE = 1. / 130;
    private double mass, excess;

    void clear() {
        mass = excess = 0;
    }

    void advance(double dt, float storm) {
        if (!(dt > 0)) return;
        // Visual time constants in game seconds. The spatial response
        // of a roof or a slope is applied separately at the hit.
        double loss = storm > 0 ? 1. / 42 : 1. / 170;
        double equilibrium = 1.45 * Math.clamp(storm, 0, 1);
        double fresh = equilibrium * loss * SPECIFIC_EXCESS;
        mass += (equilibrium - mass) * -Math.expm1(-dt * loss);
        excess += (fresh / (loss + AGE_RATE) - excess) * -Math.expm1(-dt * (loss + AGE_RATE));
        if (mass < 1e-5 && storm <= 0) clear();
    }

    boolean active() { return mass >= 1e-5; }

    SnowCoating coating() {
        if (!active()) return null;
        double radius = mass / (mass / OLD_RADIUS + Math.max(0, excess));
        return new SnowCoating((float)mass, (float)Math.clamp(radius, NEW_RADIUS, OLD_RADIUS));
    }
}
