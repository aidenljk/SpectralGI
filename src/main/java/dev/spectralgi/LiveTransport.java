package dev.spectralgi;

import dev.spectralgi.api.GraphicsProgram;

/** Common live path budgets for the game, directed shots and headless playback. */
enum LiveTransport {
    RGB(0),
    FULL(NativeBridge.SPECTRAL_WALK),
    BALANCED(NativeBridge.SPECTRAL_WALK | NativeBridge.SPECTRAL_BALANCED),
    FAST(NativeBridge.SPECTRAL_WALK | NativeBridge.SPECTRAL_FAST);

    private static final int PHOTONS = 2, REFERENCE = 32;
    private static final int RGB_ONLY = PHOTONS | 128 | 256 | 512;
    private static final int BUDGET = NativeBridge.SPECTRAL_BALANCED | NativeBridge.SPECTRAL_FAST;
    private static final long ROULETTE = 1L << GraphicsProgram.Stage.ROULETTE.ordinal();
    private final int bits;

    LiveTransport(int bits) { this.bits = bits; }

    static LiveTransport parse(String name) {
        return switch (name) {
            case "rgb" -> RGB;
            case "full" -> FULL;
            case "balanced" -> BALANCED;
            case "fast" -> FAST;
            default -> throw new IllegalArgumentException("Expected rgb, full, balanced or fast");
        };
    }

    static LiveTransport selected(boolean spectral, int budget) {
        if (!spectral) return RGB;
        return switch (budget) {
            case 1 -> BALANCED;
            case 2 -> FAST;
            default -> FULL;
        };
    }

    /** Mirror native live::canonicalFlags so the logs record what a pack actually selects. */
    int flags(int base, GraphicsProgram program) {
        int mask = base | bits;
        if (program.requiresSpectralWalk()) mask |= NativeBridge.SPECTRAL_WALK;
        if ((mask & NativeBridge.SPECTRAL_WALK) == 0) return mask & ~BUDGET;
        mask &= ~RGB_ONLY;
        if ((mask & REFERENCE) != 0 || (program.stageBits() & ROULETTE) != 0) mask &= ~BUDGET;
        if ((mask & NativeBridge.SPECTRAL_FAST) != 0) mask &= ~NativeBridge.SPECTRAL_BALANCED;
        return mask;
    }
}
