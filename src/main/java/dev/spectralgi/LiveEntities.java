package dev.spectralgi;

import java.nio.ByteBuffer;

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
 * Traced entities (tracedEntities: 0 none, 1 the third-person player, 2 all, 3 boats): these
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
    static volatile int traced = Settings.integer("tracedEntities", EntityCapture.TRACE_BOATS, 0, 3);
    static void cycle() {
        if (!enabled) {
            enabled = true;
            traced = EntityCapture.TRACE_NONE;
        } else switch (traced) {
            case EntityCapture.TRACE_NONE -> traced = EntityCapture.TRACE_BOATS;
            case EntityCapture.TRACE_BOATS -> traced = EntityCapture.TRACE_PLAYER;
            case EntityCapture.TRACE_PLAYER -> traced = EntityCapture.TRACE_ALL;
            default -> enabled = false;
        }
        Settings.put("liveEntities", enabled);
        Settings.put("tracedEntities", traced);
    }

    private static int[] tracedKey;
    private static java.util.Set<Object> tracedModels = java.util.Set.of();

    /** Start of a frame's trace: until its entities are captured, the game draws every entity itself. */
    static void begin() {
        tracedModels = java.util.Set.of();
        blockDraws = 0;
    }
    /** Whether this frame's traced picture contains the entity (the game then leaves it out). */
    static boolean traced(Object model) { return !tracedModels.isEmpty() && tracedModels.contains(model); }
    private static int blockDraws;

    static boolean replaces(net.minecraft.block.entity.BlockEntity block) {
        if (!traced(block)) return false;
        if (Film.ENABLED) ++blockDraws;
        return true;
    }

    static String describe() {
        int entities = 0;
        var counts = new java.util.TreeMap<String, Integer>();
        for (Object owner : tracedModels) {
            if (owner instanceof net.minecraft.block.entity.BlockEntity block) {
                var id = net.minecraft.registry.Registries.BLOCK_ENTITY_TYPE.getId(block.getType());
                counts.merge(String.valueOf(id), 1, Integer::sum);
            } else ++entities;
        }
        return "primary entities " + entities + ", block models " + (tracedModels.size() - entities)
                + " " + counts + ", replaced world draws " + blockDraws;
    }

    private static final int RESERVE = 512;
    private static final EntityAtlas.Upload uploads = new EntityAtlas.Upload();
    private static EntityAtlas region;
    private static int[] key;
    private static boolean atlasExtended;
    private static int logged;

    /** The block atlas was uploaded again (resource reload): the entity region starts over. */
    static void atlasReset() {
        region = null;
        atlasExtended = false;
        EntityCapture.reload();
    }

    /** Native reset has already released both dynamic sections. Keep the
     * allocated rows but drop references to the old world's textures. */
    static void worldReset() {
        key = tracedKey = null;
        begin();
        if (region != null) region = new EntityAtlas(region.width, region.top, RESERVE);
        EntityCapture.reload();
    }

    static void frame() {
        if (!enabled) { clear(); return; }
        ByteBuffer atlas; int w, h; ByteBuffer spec, normal;
        synchronized (SpectralClient.class) {
            atlas = SpectralClient.atlasCopy; w = SpectralClient.atlasCopyW; h = SpectralClient.atlasCopyH;
            spec = SpectralClient.specCopy; normal = SpectralClient.normalCopy;
        }
        if (atlas == null) { clear(); return; }
        if (region == null || region.width != w || region.top != h) { region = new EntityAtlas(w, h, RESERVE); atlasExtended = false; }
        if (traced == EntityCapture.TRACE_NONE) EntityCapture.forgetMotion();
        region.beginFrame();
        EntityCapture.Frame f = EntityCapture.live(region, RANGE, selfShadow, traced);
        if (f == null) { clear(); return; }
        if (!region.patches.isEmpty()) uploadAtlas(atlas, spec, normal, w, h);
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
            NativeBridge.sectionPrevious(nextTraced[0], nextTraced[1], nextTraced[2], f.previous(),
                    f.previous() == null ? 0 : f.traced().count());
        }
        tracedKey = nextTraced;
        tracedModels = f.tracedModels();
        // A failed placement already kept the entity on the raster pass.
        // Only repack when old, unused shelves blocked a texture that fits.
        // The current frame keeps every original UV until its draw finishes.
        if (region.needsRepack()) region = new EntityAtlas(w, h, RESERVE);
    }

    private static void clear() {
        EntityCapture.forgetMotion();
        if (key != null) { NativeBridge.remove(key[0], key[1], key[2]); key = null; }
        if (tracedKey != null) { NativeBridge.remove(tracedKey[0], tracedKey[1], tracedKey[2]); tracedKey = null; }
        tracedModels = java.util.Set.of();
    }

    /** Block atlas + RESERVE rows holding every entity texture placed so far (and default PBR rows). */
    private static void uploadAtlas(ByteBuffer atlas, ByteBuffer spec, ByteBuffer normal, int w, int h) {
        if (atlasExtended) {
            for (var patch : region.patches) uploads.send(patch, h, false);
        } else {
            var rgba = EntityAtlas.append(atlas, w, h, RESERVE, 0);
            EntityAtlas.apply(rgba, w, h, region.patches);
            NativeBridge.atlas(w, h + RESERVE, rgba);
            NativeBridge.atlasRows(h);
            if (spec != null && normal != null && spec.capacity() == w * h * 4)
                NativeBridge.pbrAtlas(w, h + RESERVE, EntityAtlas.append(spec, w, h, RESERVE, 0x00000a28),
                        EntityAtlas.append(normal, w, h, RESERVE, 0xffff8080));
            atlasExtended = true;
        }
        region.patches.clear();
    }
}
