package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Entities in the real-time traced scene (render thread, every traced frame): the same capture as the offline
 * snapshots (EntityCapture), uploaded as one dynamic section keyed at the camera's section with y + ENTITY_KEY_Y.
 * The native side gives that instance VIS_SECONDARY only: camera rays pass through it (vanilla rasterizes the entities
 * on top, sharp and without motion-vector ghosting), while shadow rays, reflections, refractions and indirect bounces
 * see it, and its emissive faces (a held torch or lantern) go into the light table: a moving light. The first-person
 * player's body is left out (vanilla does not draw it either: its shadow and occlusion showed as dark patches around an
 * invisible player), except its emissive faces (a held torch still lights); -Dspectralgi.selfShadow=true (or selfShadow
 * in the settings file / F7) keeps it: its shadow and its image in water and glass. Third person always includes it.
 * Entity textures are appended below the block atlas (RESERVE rows) the first time they are needed; identical frames
 * are not uploaded again (the native section hash). -Dspectralgi.liveEntities=false turns it off,
 * -Dspectralgi.liveEntityRange (blocks, default 32).
 *
 * Traced entities (tracedEntities: 0 none, 1 the third-person player, 2 every captured entity; experimental): these
 * go to a second section that camera rays do see, with the positions of the previous frame for the motion of their
 * pixels, and the game does not draw them (WorldMixin asks traced()). They are then lit like the terrain: sun,
 * shadow, bounced and lamp light. What the capture leaves out is not seen on them: enchantment glint, emissive
 * eyes, translucent layers.
 */
final class LiveEntities {
    private LiveEntities() {}
    static boolean enabled = Settings.flag("liveEntities", true);
    private static final int RANGE = Settings.integer("liveEntityRange", 32, 4, 96);
    static boolean selfShadow = Settings.flag("selfShadow", false);
    static volatile int traced = Settings.integer("tracedEntities", EntityCapture.TRACE_NONE, 0, 2);
    private static int[] tracedKey;
    private static java.util.Set<Integer> tracedIds = java.util.Set.of();

    /** Start of a frame's trace: until its entities are captured, the game draws every entity itself. */
    static void begin() { tracedIds = java.util.Set.of(); }
    /** Whether this frame's traced picture contains the entity (the game then leaves it out). */
    static boolean traced(net.minecraft.entity.Entity entity) { return !tracedIds.isEmpty() && tracedIds.contains(entity.getId()); }
    private static final int RESERVE = 512;
    private static EntityCapture.Region region;
    private static int[] key;
    private static boolean atlasExtended;
    private static int logged;

    /** The block atlas was uploaded again (resource reload): the entity region starts over. */
    static void atlasReset() { region = null; atlasExtended = false; placedPatches.clear(); }

    static void frame() {
        if (!enabled) { clear(); return; }
        ByteBuffer atlas; int w, h; ByteBuffer spec, normal;
        synchronized (SpectralClient.class) {
            atlas = SpectralClient.atlasCopy; w = SpectralClient.atlasCopyW; h = SpectralClient.atlasCopyH;
            spec = SpectralClient.specCopy; normal = SpectralClient.normalCopy;
        }
        if (atlas == null) return;
        if (region == null || region.width != w || region.top != h) { region = new EntityCapture.Region(w, h, RESERVE); atlasExtended = false; }
        EntityCapture.Frame f = EntityCapture.capture(region, RANGE, selfShadow, traced);
        if (f == null) return;
        if (!region.patches.isEmpty() || (!atlasExtended && (f.section() != null || f.traced() != null))) uploadAtlas(atlas, spec, normal, w, h);
        int[] next = {f.keyX(), f.keyY(), f.keyZ()};
        if (key != null && (f.section() == null || !java.util.Arrays.equals(key, next))) NativeBridge.remove(key[0], key[1], key[2]);
        if (f.section() != null) {
            NativeBridge.section(next[0], next[1], next[2], f.section().quads(), f.section().count());
            key = next;
            if (++logged % 600 == 1) SpectralClient.LOG.info("Live entities: {} quads in section {} {} {}, {} lights in the table",
                    f.section().count(), next[0], next[1], next[2], NativeBridge.lightCount());
        } else key = null;
        int[] nextTraced = f.traced() == null ? null : new int[]{f.traced().x(), f.traced().y(), f.traced().z()};
        if (tracedKey != null && !java.util.Arrays.equals(tracedKey, nextTraced)) NativeBridge.remove(tracedKey[0], tracedKey[1], tracedKey[2]);
        if (nextTraced != null) {
            NativeBridge.section(nextTraced[0], nextTraced[1], nextTraced[2], f.traced().quads(), f.traced().count());
            NativeBridge.sectionPrevious(nextTraced[0], nextTraced[1], nextTraced[2], f.previous(), f.traced().count());
        }
        tracedKey = nextTraced;
        tracedIds = f.tracedIds();
    }

    private static void clear() {
        if (key != null) { NativeBridge.remove(key[0], key[1], key[2]); key = null; }
        if (tracedKey != null) { NativeBridge.remove(tracedKey[0], tracedKey[1], tracedKey[2]); tracedKey = null; }
        tracedIds = java.util.Set.of();
    }

    /** Block atlas + RESERVE rows holding every entity texture placed so far (and default PBR rows). */
    private static void uploadAtlas(ByteBuffer atlas, ByteBuffer spec, ByteBuffer normal, int w, int h) {
        if (!atlasExtended) {
            // textures placed before (all of them) are re-applied below: the whole region is written each time
            atlasExtended = true;
        }
        ByteBuffer rgba = extended(atlas, w, h, 0);
        java.util.List<EntityCapture.Patch> all = new java.util.ArrayList<>(placedPatches);
        all.addAll(region.patches);
        placedPatches.clear(); placedPatches.addAll(all);
        region.patches.clear();
        EntityCapture.applyPatches(rgba, w, h, all);
        NativeBridge.atlas(w, h + RESERVE, rgba);
        NativeBridge.atlasRows(h);
        if (spec != null && normal != null && spec.capacity() == w * h * 4)
            NativeBridge.pbrAtlas(w, h + RESERVE, extended(spec, w, h, 0x00000a28), extended(normal, w, h, 0xffff8080));
    }
    private static final java.util.ArrayList<EntityCapture.Patch> placedPatches = new java.util.ArrayList<>();

    private static ByteBuffer extended(ByteBuffer b, int w, int h, int fill) {
        ByteBuffer d = ByteBuffer.allocateDirect(w * (h + RESERVE) * 4).order(ByteOrder.nativeOrder());
        ByteBuffer src = b.duplicate(); src.clear(); src.limit(w * h * 4);
        d.put(src);
        while (d.hasRemaining()) d.putInt(fill);
        d.flip();
        return d;
    }
}
