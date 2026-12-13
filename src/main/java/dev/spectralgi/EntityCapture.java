package dev.spectralgi;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.entity.Entity;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL33C.*;

/**
 * Entities, players and held items for the offline renderer (render thread, only when a photo is taken or a cinema
 * frame is recorded: real-time frames never walk entities, read textures back or upload entity geometry).
 *
 * Every entity within RANGE is drawn by the game's own EntityRenderDispatcher into a recording vertex consumer
 * provider (identity matrices, camera-relative position, full-bright light), so poses, animation, armour, held items
 * and tints are exactly the game's. QUADS layers are kept; their texture comes from the layer (reflection, intermediary
 * or Yarn names, toString as the last resort; a failure only disables this feature). Quads on the block atlas (held
 * blocks and items, e.g. a torch) keep their UVs and get the block's material, so a held torch is a real emitter; other
 * textures (mob and player skins, armour) are read from GL once per texture and placed on shelves in a region appended
 * below the block atlas (the block atlas keeps its UVs: atlas rows per unit v = its height, Params.atlasUvHeight), and
 * become alpha-cutout surfaces (kind 4). In first person the camera's own body is left out (the camera would sit inside
 * it); its block-atlas emitters (a held torch) are kept, so its light reaches the scene.
 * All quads go to one section keyed at the camera's section with y + SceneSnapshot.ENTITY_KEY_Y.
 */
final class EntityCapture {
    private EntityCapture() {}

    static final int RANGE = Settings.integer("entityRange", 48, 0, 160);
    private static final String BLOCK_ATLAS = "minecraft:textures/atlas/blocks.png";
    private static boolean broken;

    /** Texture placed in the entity region: rows y.. below the block atlas. */
    record Patch(int x, int y, int w, int h, byte[] rgba) {}

    /** The entity texture region below the block atlas (shelf packing in the atlas width). */
    static final class Region {
        final int width, top, maxRows;
        int rows, shelfX, shelfY, shelfH;
        final HashMap<String, int[]> placed = new HashMap<>();
        final ArrayList<Patch> patches = new ArrayList<>();
        Region(int width, int top, int maxRows) { this.width = width; this.top = top; this.maxRows = maxRows; }

        int[] place(String id, int w, int h) {
            int[] at = placed.get(id);
            if (at != null) return at;
            if (w > width || w <= 0 || h <= 0) return null;
            if (shelfX + w > width) { shelfY += shelfH; shelfX = 0; shelfH = 0; }
            if (shelfY + h > maxRows) return null;
            at = new int[]{shelfX, shelfY, w, h};
            shelfX += w; shelfH = Math.max(shelfH, h);
            rows = Math.max(rows, shelfY + shelfH);
            placed.put(id, at);
            return at;
        }
    }

    /** One captured frame: the section (null if no entity) and its key. Real time with traced entities: their own
     *  section (keyed y + TRACED_KEY_Y; null if none), where its quads' corners were in the previous captured frame
     *  (12 floats per quad, local to the same section) and the ids of the entities in it. */
    record Frame(SceneSnapshot.Section section, int keyX, int keyY, int keyZ, SceneSnapshot.Section traced,
                 ByteBuffer previous, java.util.Set<Integer> tracedIds) {}
    /** Traced entities: nobody, the third-person player, or every captured entity. */
    static final int TRACE_NONE = 0, TRACE_PLAYER = 1, TRACE_ALL = 2;
    // world positions of each traced entity's quad corners in the last captured frame (12 per quad), by entity id
    private static HashMap<Integer, double[]> lastCorners = new HashMap<>();

    // ---- recording vertex consumers
    private static final class Layer implements VertexConsumer {
        final String texture; final boolean blockAtlas;
        final ArrayList<float[]> vertices = new ArrayList<>();
        float[] current;
        Layer(String texture) { this.texture = texture; this.blockAtlas = texture.equals(BLOCK_ATLAS); }
        @Override public VertexConsumer vertex(float x, float y, float z) {
            current = new float[]{x, y, z, 0, 0, 1, 1, 1, 1};
            vertices.add(current);
            return this;
        }
        @Override public VertexConsumer color(int r, int g, int b, int a) {
            if (current != null) { current[5] = r / 255f; current[6] = g / 255f; current[7] = b / 255f; current[8] = a / 255f; }
            return this;
        }
        @Override public VertexConsumer texture(float u, float v) { if (current != null) { current[3] = u; current[4] = v; } return this; }
        @Override public VertexConsumer overlay(int u, int v) { return this; }
        @Override public VertexConsumer light(int u, int v) { return this; }
        @Override public VertexConsumer normal(float x, float y, float z) { return this; }
    }
    private static final VertexConsumer IGNORED = new VertexConsumer() {
        @Override public VertexConsumer vertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer color(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer texture(float u, float v) { return this; }
        @Override public VertexConsumer overlay(int u, int v) { return this; }
        @Override public VertexConsumer light(int u, int v) { return this; }
        @Override public VertexConsumer normal(float x, float y, float z) { return this; }
    };
    private static final class Recorder implements VertexConsumerProvider {
        final IdentityHashMap<RenderLayer, Layer> layers = new IdentityHashMap<>();
        final ArrayList<Layer> order = new ArrayList<>();
        @Override public VertexConsumer getBuffer(RenderLayer layer) {
            Layer l = layers.get(layer);
            if (l != null) return l;
            if (layer.getDrawMode() != VertexFormat.DrawMode.QUADS) return IGNORED;
            String id = textureOf(layer);
            if (id == null || id.contains("shadow") || id.contains("font") || id.contains("glint") || id.contains("misc/")) return IGNORED;
            l = new Layer(id);
            layers.put(layer, l); order.add(l);
            return l;
        }
    }

    // ---- the texture of a render layer (RenderLayer$MultiPhase.phases.texture.getId())
    private static Field phasesField, textureField;
    private static Method idMethod;
    @SuppressWarnings("unchecked")
    static String textureOf(RenderLayer layer) {
        try {
            if (phasesField == null) phasesField = field(layer.getClass(), "field_21403", "phases");
            Object phases = phasesField.get(layer);
            if (textureField == null) textureField = field(phases.getClass(), "field_21406", "texture");
            Object texture = textureField.get(phases);
            Method m = method(texture.getClass(), "method_23564", "getId");
            Optional<Identifier> id = (Optional<Identifier>)m.invoke(texture);
            return id.map(Identifier::toString).orElse(null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // last resort: "...Texture[minecraft:textures/entity/pig/pig.png](blur=..." in the layer's description
            String s = layer.toString();
            int a = s.indexOf("Texture[");
            if (a < 0) return null;
            int b = s.indexOf(']', a);
            return b > a ? s.substring(a + 8, b) : null;
        }
    }
    private static Field field(Class<?> c, String... names) throws NoSuchFieldException {
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            for (String n : names) try { Field f = k.getDeclaredField(n); f.setAccessible(true); return f; } catch (NoSuchFieldException ignored) {}
        throw new NoSuchFieldException(names[0]);
    }
    private static Method method(Class<?> c, String... names) throws NoSuchMethodException {
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            for (String n : names) try { Method m = k.getDeclaredMethod(n); m.setAccessible(true); return m; } catch (NoSuchMethodException ignored) {}
        throw new NoSuchMethodException(names[0]);
    }

    // ---- texture pixels from GL (state restored exactly as SpectralClient.uploadAtlas does)
    private static final HashMap<String, Patch> textureCache = new HashMap<>();
    private static Patch read(String key, Identifier id) {
        Patch cached = textureCache.get(key);
        if (cached != null) return cached;
        var texture = MinecraftClient.getInstance().getTextureManager().getTexture(id);
        if (texture == null) return null;
        int old = glGetInteger(GL_TEXTURE_BINDING_2D), pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int align = glGetInteger(GL_PACK_ALIGNMENT), row = glGetInteger(GL_PACK_ROW_LENGTH);
        int rows = glGetInteger(GL_PACK_SKIP_ROWS), pixels = glGetInteger(GL_PACK_SKIP_PIXELS);
        ByteBuffer rgba = null;
        try {
            glBindTexture(GL_TEXTURE_2D, texture.getGlId());
            int w = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH), h = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
            if (w <= 0 || h <= 0 || w > 1024 || h > 1024) return null;
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            glPixelStorei(GL_PACK_ALIGNMENT, 1); glPixelStorei(GL_PACK_ROW_LENGTH, 0);
            glPixelStorei(GL_PACK_SKIP_ROWS, 0); glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
            rgba = MemoryUtil.memAlloc(w * h * 4);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            byte[] bytes = new byte[w * h * 4]; rgba.get(0, bytes);
            Patch p = new Patch(0, 0, w, h, bytes);
            textureCache.put(key, p);
            return p;
        } finally {
            if (rgba != null) MemoryUtil.memFree(rgba);
            glPixelStorei(GL_PACK_ALIGNMENT, align); glPixelStorei(GL_PACK_ROW_LENGTH, row);
            glPixelStorei(GL_PACK_SKIP_ROWS, rows); glPixelStorei(GL_PACK_SKIP_PIXELS, pixels);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
            glBindTexture(GL_TEXTURE_2D, old);
        }
    }

    /** Render thread: the entities around the camera as one section; new textures are added to `region`. */
    static Frame capture(Region region) { return capture(region, RANGE, false, TRACE_NONE); }

    /** range: blocks around the camera; ownBody: keep the first-person camera entity's body (real time: it is invisible
     *  to camera rays there, VIS_SECONDARY, and casts the player's shadow / shows in reflections). */
    static Frame capture(Region region, int range, boolean ownBody, int traced) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (broken || range <= 0 || client.world == null || client.gameRenderer == null || SpectralClient.materials == null) return null;
        try {
            return captureUnchecked(client, region, range, ownBody, traced);
        } catch (RuntimeException | LinkageError e) {
            broken = true;                       // the feature switches itself off; the snapshot stays valid without it
            SpectralClient.LOG.warn("Entity capture disabled", e);
            return null;
        }
    }

    private static Frame captureUnchecked(MinecraftClient client, Region region, int range, boolean ownBody, int traced) {
        var camera = client.gameRenderer.getCamera();
        Vec3d eye = camera.getPos();
        float tickDelta = client.getRenderTickCounter().getTickDelta(false);
        var dispatcher = client.getEntityRenderDispatcher();
        Entity self = client.getCameraEntity();
        boolean firstPerson = client.options.getPerspective().isFirstPerson();
        Recorder all = new Recorder(), own = new Recorder();
        ArrayList<Recorder> tracedRecorders = new ArrayList<>();
        ArrayList<Integer> tracedEntities = new ArrayList<>();
        dispatcher.setRenderShadows(false);
        try {
            for (Entity e : client.world.getEntities()) {
                Vec3d p = e.getLerpedPos(tickDelta);
                if (p.squaredDistanceTo(eye) > (double)range * range) continue;
                Recorder into = e == self && firstPerson && !ownBody ? own : all;
                // a traced entity gets its own recorder: its quads stay together, in the same order every frame
                if (into == all && !(e == self && firstPerson) && (traced == TRACE_ALL || (traced == TRACE_PLAYER && e == self))) {
                    into = new Recorder();
                    tracedRecorders.add(into); tracedEntities.add(e.getId());
                }
                try {
                    dispatcher.render(e, p.x - eye.x, p.y - eye.y, p.z - eye.z, e.getYaw(tickDelta), tickDelta, new MatrixStack(), into, 0xF000F0);
                } catch (RuntimeException ex) {
                    SpectralClient.LOG.debug("Entity {} not captured", e, ex);
                }
            }
        } finally {
            dispatcher.setRenderShadows(client.options.getEntityShadows().getValue());
        }
        int kx = (int)Math.floor(eye.x / 16), ky = (int)Math.floor(eye.y / 16), kz = (int)Math.floor(eye.z / 16);
        ArrayList<float[]> quads = new ArrayList<>();          // 4 vertices (x y z u v r g b a) + material, flattened
        ArrayList<Integer> materials = new ArrayList<>();
        collect(all, false, region, quads, materials);
        collect(own, true, region, quads, materials);
        SceneSnapshot.Section section = quads.isEmpty() ? null : section(quads, materials, eye, kx, ky, kz, SceneSnapshot.ENTITY_KEY_Y);
        if (traced == TRACE_NONE) return new Frame(section, kx, ky + SceneSnapshot.ENTITY_KEY_Y, kz, null, null, java.util.Set.of());
        // Traced entities: their section and where each quad corner was in the previous frame. An entity seen for the
        // first time, or one whose quads changed in number (armour put on), has no previous frame: it stands still.
        ArrayList<float[]> tracedQuads = new ArrayList<>();
        ArrayList<Integer> tracedMaterials = new ArrayList<>();
        HashMap<Integer, double[]> corners = new HashMap<>();
        ArrayList<double[]> before = new ArrayList<>();
        for (int i = 0; i < tracedRecorders.size(); ++i) {
            int first = tracedQuads.size();
            collect(tracedRecorders.get(i), false, region, tracedQuads, tracedMaterials);
            int count = tracedQuads.size() - first;
            double[] now = new double[12 * count];
            for (int q = 0; q < count; ++q) for (int k = 0; k < 4; ++k) {
                float[] f = tracedQuads.get(first + q);
                now[12 * q + 3 * k] = eye.x + f[9 * k]; now[12 * q + 3 * k + 1] = eye.y + f[9 * k + 1]; now[12 * q + 3 * k + 2] = eye.z + f[9 * k + 2];
            }
            double[] last = lastCorners.get(tracedEntities.get(i));
            before.add(last != null && last.length == now.length ? last : now);
            corners.put(tracedEntities.get(i), now);
        }
        lastCorners = corners;
        if (tracedQuads.isEmpty()) return new Frame(section, kx, ky + SceneSnapshot.ENTITY_KEY_Y, kz, null, null, java.util.Set.of());
        ByteBuffer previous = ByteBuffer.allocateDirect(tracedQuads.size() * 48).order(ByteOrder.nativeOrder());
        for (double[] entity : before) for (int i = 0; i < entity.length; i += 3)
            previous.putFloat((float)(entity[i] - kx * 16.0)).putFloat((float)(entity[i + 1] - ky * 16.0)).putFloat((float)(entity[i + 2] - kz * 16.0));
        previous.flip();
        return new Frame(section, kx, ky + SceneSnapshot.ENTITY_KEY_Y, kz,
                section(tracedQuads, tracedMaterials, eye, kx, ky, kz, SceneSnapshot.TRACED_KEY_Y), previous, new java.util.HashSet<>(tracedEntities));
    }

    /** The recorded layers as quads: block-atlas layers keep their UVs and materials, other textures go to the region. */
    private static void collect(Recorder r, boolean lightsOnly, Region region, ArrayList<float[]> quads, ArrayList<Integer> materials) {
        for (Layer l : r.order) {
            int[] at = null;
            if (!l.blockAtlas) {
                Identifier id = Identifier.tryParse(l.texture);
                Patch tex = id == null ? null : read(l.texture, id);
                if (tex == null) continue;
                boolean fresh = !region.placed.containsKey(l.texture);
                at = region.place(l.texture, tex.w(), tex.h());
                if (at == null) continue;                      // region full: this texture's quads are left out
                if (fresh) region.patches.add(new Patch(at[0], at[1], tex.w(), tex.h(), tex.rgba()));
            }
            for (int q = 0; q + 3 < l.vertices.size(); q += 4) {
                float su = 0, sv = 0;
                float[] flat = new float[36];
                for (int k = 0; k < 4; ++k) {
                    float[] v = l.vertices.get(q + k);
                    float u = v[3], t = v[4];
                    su += u; sv += t;
                    if (at != null) {
                        u = (at[0] + Math.clamp(u, 0f, .99999f) * at[2]) / region.width;
                        t = (region.top + at[1] + Math.clamp(t, 0f, .99999f) * at[3]) / region.top;
                    }
                    System.arraycopy(v, 0, flat, 9 * k, 9);
                    flat[9 * k + 3] = u; flat[9 * k + 4] = t;
                }
                int material = l.blockAtlas ? SpectralClient.materials.at(su * .25f, sv * .25f, 4) : 4;
                if (lightsOnly && (material & 255) != 5) continue;   // first person: only the held lights
                int kind = material & 255;
                if (kind == 1 || kind == 2 || kind == 3 || kind == 6 || kind == 7) material = 4;   // no entity-sized media
                quads.add(flat); materials.add(material);
            }
        }
    }

    /** Quads (camera-relative) as the section of the camera's terrain section (kx, ky, kz), keyed y + keyOffset. */
    private static SceneSnapshot.Section section(ArrayList<float[]> quads, ArrayList<Integer> materials, Vec3d eye,
                                                 int kx, int ky, int kz, int keyOffset) {
        ByteBuffer out = ByteBuffer.allocateDirect(quads.size() * SectionMesh.QUAD_BYTES).order(ByteOrder.nativeOrder());
        for (int i = 0; i < quads.size(); ++i) {
            float[] f = quads.get(i);
            for (int k = 0; k < 4; ++k) {
                int b = 9 * k;
                // section-local position of the terrain section (kx, ky, kz)
                out.putFloat((float)(eye.x + f[b] - kx * 16.0)).putFloat((float)(eye.y + f[b + 1] - ky * 16.0)).putFloat((float)(eye.z + f[b + 2] - kz * 16.0));
                out.putFloat(f[b + 3]).putFloat(f[b + 4]);
                int r = Math.clamp(Math.round(f[b + 5] * 255), 0, 255), g = Math.clamp(Math.round(f[b + 6] * 255), 0, 255);
                int bl = Math.clamp(Math.round(f[b + 7] * 255), 0, 255);
                out.putInt(0xff000000 | bl << 16 | g << 8 | r);
            }
            out.putInt(materials.get(i));
        }
        out.flip();
        EmitterMedia.mark(out, quads.size(), kx, ky, kz);     // held lights under water emit into it
        return new SceneSnapshot.Section(kx, ky + keyOffset, kz, quads.size(), out);
    }

    /** Photo / recording base: entities into the snapshot, the atlas grown by the region (reserveRows: fixed size). */
    static Region addTo(SceneSnapshot s, int reserveRows) {
        Region region = new Region(s.atlasW, s.atlasH, reserveRows > 0 ? reserveRows : 4096);
        Frame f = capture(region);
        int rows = reserveRows > 0 ? reserveRows : region.rows;
        if (rows > 0 && (f != null && f.section() != null || reserveRows > 0)) {
            rows = (rows + 3) & ~3;
            grow(s, rows);
            applyPatches(s.atlas, s.atlasW, s.atlasUvRows, region.patches);
            region.patches.clear();
        }
        if (f != null && f.section() != null) s.sections.add(f.section());
        return region;
    }

    /** Appends `rows` rows below the block atlas (and default PBR rows: rough dielectric, flat normal, no AO). */
    private static void grow(SceneSnapshot s, int rows) {
        int w = s.atlasW, h = s.atlasH;
        s.atlas = appended(s.atlas, w, h, rows, 0);
        if (s.spec != null && s.normal != null && s.pbrW == w && s.pbrH == h) {
            s.spec = appended(s.spec, w, h, rows, 0x00000a28);
            s.normal = appended(s.normal, w, h, rows, 0xffff8080);
            s.pbrH = h + rows;
        }
        s.atlasUvRows = h; s.atlasH = h + rows;
    }
    private static ByteBuffer appended(ByteBuffer b, int w, int h, int rows, int fill) {
        ByteBuffer d = ByteBuffer.allocateDirect(w * (h + rows) * 4).order(ByteOrder.nativeOrder());
        ByteBuffer src = b.duplicate(); src.clear(); src.limit(w * h * 4);
        d.put(src);
        while (d.hasRemaining()) d.putInt(fill);
        d.flip();
        return d;
    }
    /** Writes the patches (rows below the block atlas of height `top`) into an RGBA atlas buffer. */
    static void applyPatches(ByteBuffer atlas, int width, int top, List<Patch> patches) {
        for (Patch p : patches)
            for (int y = 0; y < p.h(); ++y)
                atlas.put(((top + p.y() + y) * width + p.x()) * 4, p.rgba(), y * p.w() * 4, p.w() * 4);
    }
}
