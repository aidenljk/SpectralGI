package dev.spectralgi;

import dev.spectralgi.api.GraphicsProgram;

/**
 * Owner-thread state for a hot-reloaded file layered on frame providers.
 * Only a successful composite can advance the last known usable file.
 * Never replay old provider callbacks, camera parameters or weather.
 */
final class LivePack {
    private GraphicsProgram providers, file, accepted;
    private GraphicsProgram requested = GraphicsProgram.EMPTY;
    private GraphicsProgram current = GraphicsProgram.EMPTY;
    private GraphicsProgram previous;
    private long installed;
    private boolean readsImage;
    private String error;

    GraphicsProgram request(GraphicsProgram base, GraphicsProgram local) {
        if (providers != base || file != local) {
            providers = base;
            file = local;
            previous = null;
            try {
                requested = base.overlay(local);
                error = null;
            } catch (IllegalArgumentException overflow) {
                // Both parts passed verification, but replacing a subset of
                // stages can still exceed the combined wire budget.
                error = overflow.getMessage();
                GraphicsProgram fallback = mergePrevious();
                requested = fallback == null ? base : fallback;
            }
        }
        current = requested;
        return current;
    }

    /** Return a compatible pairing with this frame's providers, if any. */
    GraphicsProgram previous() {
        if (error != null) return null;
        GraphicsProgram alternative = mergePrevious();
        // Never launch a second cold compile for a changed provider.
        return alternative != null && alternative.stageBits() == installed
                && alternative.readsPostImage() == readsImage ? alternative : null;
    }

    private GraphicsProgram mergePrevious() {
        if (accepted == null || accepted == file) return null;
        if (previous == null) {
            try { previous = providers.overlay(accepted); }
            catch (IllegalArgumentException incompatible) { return null; }
        }
        return previous;
    }

    /** Called only after checking availability of the previous transport. */
    float[] continueWithPrevious(float[] lens) {
        if (previous() == null) throw new IllegalStateException("No previous graphics program");
        current = previous;
        return current.apply(lens);
    }

    void presented() {
        if (error != null || current != requested) return;
        accepted = file;
        installed = current.stageBits();
        readsImage = current.readsPostImage();
        previous = null;
    }

    void reset() {
        providers = file = accepted = previous = null;
        current = requested = GraphicsProgram.EMPTY;
        error = null;
    }

    GraphicsProgram current() { return current; }
    String error() { return error; }
}
