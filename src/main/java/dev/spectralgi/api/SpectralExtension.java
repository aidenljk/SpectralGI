package dev.spectralgi.api;

import java.util.Optional;

/**
 * Optional Fabric Loader entrypoint "spectralgi". No mixin, Fabric API or link against a game
 * class is needed. Callbacks are on the client render thread. Calls for different providers
 * are ordered by mod ID, before the local .sgi override. Do not block on IO in a callback.
 */
public interface SpectralExtension {
    /** Version 3 adds the optional immutable material graph. Version 2 providers use the default empty graph. */
    int API_VERSION = 3;

    /** Camera position in world coordinates. Environment.impact uses coordinates relative to originX/Z. */
    record Frame(String dimension, long tick, float fraction, double x, double y, double z,
                 double originX, double originZ, float rain, float thunder, boolean submerged, boolean reference) {}

    /** Called once per displayed world frame. Reference mode holds the edited values until unfrozen. */
    default void environment(Frame frame, Environment environment) {}

    /**
     * Optional access to loaded blocks during this callback. The default
     * delegates to the original two-argument method. Override one form.
     * Keep samples if needed, but never save the view for a later frame.
     */
    default void environment(Frame frame, Environment environment, FrameBlocks blocks) {
        environment(frame, environment);
    }

    /** Return an already compiled immutable program, or EMPTY to leave every stage untouched. */
    default GraphicsProgram graphics(Frame frame) { return GraphicsProgram.EMPTY; }

    /**
     * Select an opaque or cutout block model finish. Called on first use
     * of a supported block ID and part, then cached until reload. Applies
     * to dynamic models such as an opening chest. This is independent of
     * stitched terrain sprites. Return current to keep earlier providers.
     */
    default ModelSurface modelSurface(String block, ModelSurface.Part part, ModelSurface current) {
        return current;
    }

    /** Atlas-time decision. The name includes namespace and sprite path, e.g. minecraft:block/iron_block. */
    default MaterialMode material(String sprite) { return MaterialMode.SKIP; }

    /**
     * Optional immutable atlas graph. Independent of the texture callback. A provider's graph runs
     * before its callback, in provider order. An emission output opts ordinary surfaces into the
     * light table. A supplied resource map protects its plane unless the instance explicitly opts in.
     */
    default Optional<MaterialGraph.Instance> materialGraph(String sprite) { return Optional.empty(); }
    enum MaterialMode {
        SKIP,
        /** Edit PBR maps without changing the geometric light classification. */
        EDIT,
        /** Also classify ordinary surfaces as area lights, using specular alpha as the emission mask. */
        EMITTER
    }

    /** Atlas-time spectral reference, applied after the resource pack and earlier extensions.
     * Return GENERIC to disable matching. Only ordinary opaque, cutout and built-in diffusion
     * materials have storage for this ID. The renderer always gives a metal map precedence. */
    default Pigment pigment(String sprite, Pigment current) { return current; }

    /** Select a paired leaf profile on fancy foliage. Authored specular maps
     * start with NONE. This choice is independent of the pigment reference.
     * Called for every sprite since 0.6. A non-NONE profile can mark a custom
     * ordinary cutout as foliage without a naming convention. */
    default LeafOptics leafOptics(String sprite, LeafOptics current) { return current; }

    /**
     * Atlas-time diffusion override for solid sprites. An empty value
     * selects the resource pack or built-in profile. The argument holds
     * any override from earlier providers. Implementations can also use
     * texture() to paint a mask on the specular map.
     */
    default Optional<DiffusionProfile> diffusion(String sprite, Optional<DiffusionProfile> current) {
        return current;
    }

    /** Work on a private copy. A successful callback publishes the new maps to the next provider. */
    default void texture(MaterialTexture texture) {}
}
