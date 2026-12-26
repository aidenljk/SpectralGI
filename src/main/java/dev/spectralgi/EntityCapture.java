package dev.spectralgi;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Optional;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.entity.Entity;
import net.minecraft.entity.vehicle.BoatEntity;
import dev.spectralgi.EntityAtlas.Patch;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL33C.*;

/**
 * Render-thread geometry for live lighting, photos and recording.
 * EntityAtlas also owns the texture layout during headless movie replay.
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
 * Live primary models have a separate section and a per-owner motion history.
 */
final class EntityCapture {
    private EntityCapture() {}

    static final int RANGE = Settings.integer("entityRange", 48, 0, 160);
    private static final String BLOCK_ATLAS = "minecraft:textures/atlas/blocks.png";
    private static final String WATER_MASK = "#water-mask";
    private static boolean broken;

    /** One captured frame: the section (null if no entity) and its key. Real time with traced entities: their own
     *  section (keyed y + TRACED_KEY_Y; null if none), where its quads' corners were in the previous captured frame
     *  (12 floats per quad, local to the same section, null for camera motion alone) and their owners.
     *  Live data is borrowed for synchronous upload. A photo or movie owns its section. */
    record Frame(SceneSnapshot.Section section, int keyX, int keyY, int keyZ, SceneSnapshot.Section traced,
                 ByteBuffer previous, java.util.Set<Object> tracedModels) {}
    record Model(Object owner, Recorder geometry) {}
    // Preserve values in older properties files and film takes.
    static final int TRACE_NONE = 0, TRACE_PLAYER = 1, TRACE_ALL = 2, TRACE_BOATS = 3;

    private static boolean primary(Entity e, Entity self, int mode) {
        return switch (mode) {
            case TRACE_PLAYER -> e == self;
            case TRACE_ALL -> true;
            // A boat straddles the primary surface. Drawing its dry part
            // with raster lighting gives a visible seam at the waterline.
            // Leave name labels and the outline pass with the game.
            case TRACE_BOATS -> e instanceof BoatEntity && !e.hasCustomName() && !e.isGlowing();
            default -> false;
        };
    }
    // Identity separates a replacement block at the same position and an
    // entity that reuses a departed entity's id. Nothing crosses a world reset.
    private static IdentityHashMap<Object, double[]> lastCorners = new IdentityHashMap<>();

    private static final ModelMesh secondary = new ModelMesh(), primary = new ModelMesh();

    // ---- recording vertex consumers
    private static final class Layer implements VertexConsumer {
        final String texture; final boolean blockAtlas;
        final ModelMesh.Vertices vertices = new ModelMesh.Vertices();
        Layer(String texture) { this.texture = texture; this.blockAtlas = texture.equals(BLOCK_ATLAS); }
        @Override public VertexConsumer vertex(float x, float y, float z) { vertices.add(x, y, z); return this; }
        @Override public VertexConsumer color(int r, int g, int b, int a) { vertices.color(r, g, b, a); return this; }
        @Override public VertexConsumer texture(float u, float v) { vertices.texture(u, v); return this; }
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
    static final class Recorder implements VertexConsumerProvider {
        final Vec3d anchor;
        ModelPalette palette;

        Recorder(Vec3d anchor) { this.anchor = anchor; }
        private boolean missingLayer;

        boolean complete() {
            if (missingLayer || order.isEmpty()) return false;
            for (Layer layer : order) if (layer.vertices.count() % 4 != 0) return false;
            return true;
        }

        private VertexConsumer ignoreLayer() {
            missingLayer = true;
            return IGNORED;
        }

        final IdentityHashMap<RenderLayer, Layer> layers = new IdentityHashMap<>();
        final ArrayList<Layer> order = new ArrayList<>();
        @Override public VertexConsumer getBuffer(RenderLayer layer) {
            Layer l = layers.get(layer);
            if (l != null) return l;
            if (layer.getDrawMode() != VertexFormat.DrawMode.QUADS) return ignoreLayer();
            String id = layer == RenderLayer.getWaterMask() ? WATER_MASK : textureOf(layer);
            if (id == null || id.contains("shadow") || id.contains("font") || id.contains("glint") || id.contains("misc/")) return ignoreLayer();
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
    private static final EntityAtlas.Cache textureCache = new EntityAtlas.Cache(16 << 20);
    static void forgetMotion() { lastCorners.clear(); }

    static void reload() {
        textureCache.clear();
        BlockModels.reload();
        forgetMotion();
        broken = false;
    }

    private static Patch read(String key, Identifier id) {
        Patch cached = textureCache.get(key);
        if (cached != null) return cached;
        var texture = MinecraftClient.getInstance().getTextureManager().getTexture(id);
        if (texture == null) return null;
        int old = glGetInteger(GL_TEXTURE_BINDING_2D);
        ByteBuffer rgba = null;
        try (var transfer = new GlState.Pixels()) {
            glBindTexture(GL_TEXTURE_2D, texture.getGlId());
            int w = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH), h = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
            if (w <= 0 || h <= 0 || w > 1024 || h > 1024) return null;
            rgba = MemoryUtil.memAlloc(w * h * 4);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            byte[] bytes = new byte[w * h * 4]; rgba.get(0, bytes);
            Patch p = new Patch(0, 0, w, h, bytes);
            textureCache.put(key, p);
            return p;
        } finally {
            if (rgba != null) MemoryUtil.memFree(rgba);
            glBindTexture(GL_TEXTURE_2D, old);
        }
    }

    /** Render thread: the entities around the camera as one section; new textures are added to `region`. */
    static Frame capture(EntityAtlas region) { return capture(region, RANGE, false, TRACE_NONE, false); }

    /** range: blocks around the camera; ownBody: keep the first-person camera entity's body (real time: it is invisible
     *  to camera rays there, VIS_SECONDARY, and casts the player's shadow / shows in reflections). */
    static Frame live(EntityAtlas region, int range, boolean ownBody, int traced) {
        return capture(region, range, ownBody, traced, true);
    }

    private static Frame capture(EntityAtlas region, int range, boolean ownBody, int traced, boolean live) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (broken || range <= 0 || client.world == null || client.gameRenderer == null || SpectralClient.materials == null) return null;
        try {
            return captureUnchecked(client, region, range, ownBody, traced, live);
        } catch (RuntimeException | LinkageError e) {
            broken = true;                       // the feature switches itself off; the snapshot stays valid without it
            SpectralClient.LOG.warn("Entity capture disabled", e);
            return null;
        }
    }

    private static Frame captureUnchecked(MinecraftClient client, EntityAtlas region, int range, boolean ownBody, int traced, boolean live) {
        var camera = client.gameRenderer.getCamera();
        Vec3d eye = camera.getPos();
        float tickDelta = client.getRenderTickCounter().getTickDelta(false);
        var dispatcher = client.getEntityRenderDispatcher();
        Entity self = client.getCameraEntity();
        boolean firstPerson = client.options.getPerspective().isFirstPerson();
        Recorder all = new Recorder(eye), own = new Recorder(eye);
        ArrayList<Model> models = new ArrayList<>();
        dispatcher.setRenderShadows(false);
        try {
            for (Entity e : client.world.getEntities()) {
                if (e instanceof net.minecraft.entity.LightningEntity) continue; // emitted from the camera event
                if (Film.observer(e)) continue; // a spectator skin is just a head, including in saved snapshots
                Vec3d p = e.getLerpedPos(tickDelta);
                if (p.squaredDistanceTo(eye) > (double)range * range) continue;
                Recorder into = e == self && firstPerson && !ownBody ? own : all;
                // a traced entity gets its own recorder: its quads stay together, in the same order every frame
                if (into == all && !(e == self && firstPerson) && primary(e, self, traced)) {
                    into = new Recorder(eye);
                    models.add(new Model(e, into));
                }
                try {
                    dispatcher.render(e, p.x - eye.x, p.y - eye.y, p.z - eye.z, e.getYaw(tickDelta), tickDelta, new MatrixStack(), into, 0xF000F0);
                } catch (RuntimeException ex) {
                    if (into != all && into != own) into.order.clear();
                    SpectralClient.LOG.debug("Entity {} not captured", e, ex);
                }
            }
        } finally {
            dispatcher.setRenderShadows(client.options.getEntityShadows().getValue());
        }
        int kx = (int)Math.floor(eye.x / 16), ky = (int)Math.floor(eye.y / 16), kz = (int)Math.floor(eye.z / 16);
        ModelMesh mesh = (live ? secondary : new ModelMesh()).begin(kx, ky, kz);
        collect(all, false, region, mesh);
        collect(own, true, region, mesh);
        BlockModels.capture(client, eye, tickDelta, range, live, models);
        if (traced == TRACE_NONE) {
            // A snapshot and a live frame with raster entities both use
            // the single entity section. Only the live one is secondary.
            for (var model : models) collectWhole(model.geometry(), region, mesh);
        }
        var section = section(mesh, kx, ky, kz, SceneSnapshot.ENTITY_KEY_Y);
        if (traced == TRACE_NONE) return new Frame(section, kx, ky + SceneSnapshot.ENTITY_KEY_Y, kz, null, null, java.util.Set.of());
        primary.begin(kx, ky, kz);
        var corners = new IdentityHashMap<Object, double[]>();
        for (var model : models) {
            int first = primary.count();
            collectWhole(model.geometry(), region, primary);
            if (first == primary.count()) continue;
            corners.put(model.owner(), primary.motion(first, lastCorners.get(model.owner())));
        }
        lastCorners = corners;
        return new Frame(section, kx, ky + SceneSnapshot.ENTITY_KEY_Y, kz,
                section(primary, kx, ky, kz, SceneSnapshot.TRACED_KEY_Y), primary.previous(),
                java.util.Collections.unmodifiableSet(corners.keySet()));
    }

    /** Never place an incomplete model in front of its raster fallback. */
    private static void collectWhole(Recorder r, EntityAtlas region, ModelMesh mesh) {
        int first = mesh.count();
        if (!collect(r, false, region, mesh)) mesh.truncate(first);
    }

    private static boolean collect(Recorder r, boolean lightsOnly, EntityAtlas region, ModelMesh mesh) {
        boolean complete = true;
        Vec3d p = r.anchor;
        for (Layer l : r.order) {
            if (l.vertices.count() == 0 || (lightsOnly && !l.blockAtlas)) continue;
            if (l.texture.equals(WATER_MASK)) {
                var hulls = new ArrayList<float[]>();
                var materials = new ArrayList<Integer>();
                WaterPatch.collect(l.vertices.positions(), hulls, materials);
                for (int i = 0; i < hulls.size(); i++)
                    mesh.append(hulls.get(i), 0, materials.get(i), p.x, p.y, p.z, null, region);
                continue;
            }
            int[] at = null;
            if (!l.blockAtlas) {
                at = region.lookup(l.texture);
                if (at == null) {
                    Identifier id = Identifier.tryParse(l.texture);
                    Patch tex = id == null ? null : read(l.texture, id);
                    if (tex == null || (at = region.place(l.texture, tex)) == null) {
                        complete = false;
                        continue;
                    }
                }
            }
            float[] f = l.vertices.data();
            for (int q = 0; q + 3 < l.vertices.count(); q += 4) {
                int i = q * 9;
                int material;
                // BellBlockEntityRenderer uses the terrain atlas. Its UVs stay
                // in the terrain rows, but the finish belongs to the model.
                if (r.palette != null) material = r.palette.material(f, i);
                else if (l.blockAtlas) {
                    float u = f[i+3] + f[i+12] + f[i+21] + f[i+30];
                    float v = f[i+4] + f[i+13] + f[i+22] + f[i+31];
                    material = SpectralClient.materials.at(u * .25f, v * .25f, 4);
                } else material = 4;
                int kind = material & 255;
                if (lightsOnly && kind != 5) continue;   // first person: only the held lights
                if (kind == 1 || kind == 2 || kind == 3 || kind == 6 || kind == 7) material = 4;   // no entity-sized media
                mesh.append(f, i, material, p.x, p.y, p.z, at, region);
            }
        }
        return complete;
    }

    private static SceneSnapshot.Section section(ModelMesh mesh, int kx, int ky, int kz, int keyOffset) {
        if (mesh.count() == 0) return null;
        ByteBuffer out = mesh.bytes();
        EmitterMedia.mark(out, mesh.count(), kx, ky, kz);     // held lights under water emit into it
        return new SceneSnapshot.Section(kx, ky + keyOffset, kz, mesh.count(), out);
    }

    /** Photo / recording base: entities into the snapshot, the atlas grown by the region (reserveRows: fixed size). */
    static EntityAtlas addTo(SceneSnapshot s, int reserveRows) {
        EntityAtlas region = new EntityAtlas(s.atlasW, s.atlasH, reserveRows > 0 ? reserveRows : 4096);
        Frame f = capture(region);
        int rows = reserveRows > 0 ? reserveRows : region.rows;
        if (rows > 0 && (f != null && f.section() != null || reserveRows > 0)) {
            rows = (rows + 3) & ~3;
            grow(s, rows);
            EntityAtlas.apply(s.atlas, s.atlasW, s.atlasUvRows, region.patches);
            region.patches.clear();
        }
        if (f != null && f.section() != null) s.sections.add(f.section());
        return region;
    }

    /** Appends `rows` rows below the block atlas (and default PBR rows: rough dielectric, flat normal, no AO). */
    private static void grow(SceneSnapshot s, int rows) {
        int w = s.atlasW, h = s.atlasH;
        s.atlas = EntityAtlas.append(s.atlas, w, h, rows, 0);
        if (s.spec != null && s.normal != null && s.pbrW == w && s.pbrH == h) {
            s.spec = EntityAtlas.append(s.spec, w, h, rows, 0x00000a28);
            s.normal = EntityAtlas.append(s.normal, w, h, rows, 0xffff8080);
            s.pbrH = h + rows;
        }
        s.atlasUvRows = h; s.atlasH = h + rows;
    }
}
