package dev.spectralgi;

import dev.spectralgi.api.LeafOptics;
import dev.spectralgi.api.Pigment;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Optional;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteContents;
import net.minecraft.client.texture.SpriteLoader;
import net.minecraft.resource.Resource;
import net.minecraft.resource.ResourceManager;
import net.minecraft.util.Identifier;
import org.lwjgl.system.MemoryUtil;

/**
 * LabPBR _s/_n atlases in the block atlas layout; pixels are RGBA bytes, row 0 = top. Resource-pack maps are used
 * where present; every other sprite gets generated maps from the material database (MaterialMap):
 * per-texel smoothness / F0 / porosity-SSS from the material class modulated by the texture's own relief, and
 * tangent-space normals from a height field derived from the albedo (Sobel, wrapping within the sprite).
 */
final class PbrAtlas {
    static volatile int packSprites, generatedSprites;
    private record Region(String name, int x, int y, int w, int h, boolean hasS, boolean hasN,
                          String id, List<GraphicsBridge.Edit> edits) {}
    private final java.util.Map<Identifier, Integer> diffusion = new java.util.HashMap<>();
    int diffusion(Identifier id, String name) {
        return diffusion.getOrDefault(id, MaterialMap.diffusionProfile(name));
    }
    private final java.util.Map<Identifier, Pigment> pigments = new java.util.HashMap<>();
    Pigment pigment(Identifier sprite) { return pigments.getOrDefault(sprite, Pigment.GENERIC); }
    private final java.util.Map<Identifier, Integer> finishes = new java.util.HashMap<>();
    int finish(Identifier sprite) { return finishes.getOrDefault(sprite, 0); }
    private final java.util.Map<Identifier, LeafOptics> foliage = new java.util.HashMap<>();
    LeafOptics leafOptics(Identifier sprite) { return foliage.getOrDefault(sprite, LeafOptics.NONE); }
    private final Set<Identifier> lights = new HashSet<>();
    boolean emits(Identifier sprite) { return lights.contains(sprite); }
    private final List<Region> regions = new ArrayList<>();
    final TorchCapture torches;
    private final int width, height;
    private ByteBuffer spec, normal;

    PbrAtlas(SpriteLoader.StitchResult layout) {
        width = layout.width();
        height = layout.height();
        boolean ready = false;
        try {
            torches = build(layout);
            ready = true;
        } finally {
            if (!ready) free();
        }
    }

    private TorchCapture build(SpriteLoader.StitchResult layout) {
        TorchCapture.Sprite torch = null, soul = null;
        int pixels = Math.multiplyExact(width, height);
        spec = MemoryUtil.memAlloc(Math.multiplyExact(pixels, 4)).order(ByteOrder.LITTLE_ENDIAN);
        normal = MemoryUtil.memAlloc(pixels * 4).order(ByteOrder.LITTLE_ENDIAN);
        IntBuffer s = spec.asIntBuffer(), n = normal.asIntBuffer();
        int fallback = MaterialMap.defaultSpec("");
        for (int i = 0; i < pixels; ++i) { s.put(i, fallback); n.put(i, MaterialMap.NORMAL); }
        ResourceManager resources = MinecraftClient.getInstance().getResourceManager();
        int found = 0, failures = 0;
        Exception first = null;
        for (var entry : layout.regions().entrySet()) {
            Identifier id = entry.getKey();
            Sprite sprite = entry.getValue();
            int x = sprite.getX(), y = sprite.getY();
            int w = Math.min(width - x, sprite.getContents().getWidth()), h = Math.min(height - y, sprite.getContents().getHeight());
            if (x < 0 || y < 0 || w <= 0 || h <= 0) continue;
            String path = id.getPath();
            String name = path.substring(path.lastIndexOf('/') + 1);
            int spriteSpec = MaterialMap.defaultSpec(name);
            fill(s, x, y, w, h, spriteSpec);
            // A broken normal map must not discard a valid specular map (or vice versa).
            int previousFailures = failures;
            boolean hasS = false, hasN = false;
            try { hasS = copy(resources, id, "_s", s, x, y, w, h, sprite.getContents()); }
            catch (Exception | LinkageError e) {
                fill(s, x, y, w, h, spriteSpec);
                if (failures++ == 0) first = e instanceof Exception ex ? ex : new RuntimeException(e);
            }
            try { hasN = copy(resources, id, "_n", n, x, y, w, h, sprite.getContents()); }
            catch (Exception | LinkageError e) {
                fill(n, x, y, w, h, MaterialMap.NORMAL);
                if (failures++ == 0) first = e instanceof Exception ex ? ex : new RuntimeException(e);
            }
            var edits = GraphicsBridge.material(id.toString());
            var pigment = GraphicsBridge.pigment(id.toString(), hasS ? Pigment.GENERIC : PigmentMap.vanilla(id.toString()));
            if (pigment != Pigment.GENERIC) pigments.put(id, pigment);
            if (name.endsWith("_leaves")) {
                String spriteId = id.toString();
                var profile = GraphicsBridge.leafOptics(spriteId, hasS ? LeafOptics.NONE : LeafOptics.vanilla(spriteId));
                if (profile != LeafOptics.NONE) foliage.put(id, profile);
            }
            if (GraphicsBridge.emitter(edits) || hasS && MaterialMap.emits(s, x, y, w, h, width)) lights.add(id);
            // A pack can opt out of the vanilla profile. Use a separate ID
            // per authored sprite to keep adjacent unrelated media apart.
            if (hasS) {
                int key = regions.size() + 1;
                diffusion.put(id, key <= 65535 && MaterialMap.hasDiffusion(s, x, y, w, h, width)
                        ? key << 8 | 7 : 0);
            }
            GraphicsBridge.diffusion(id.toString()).ifPresent(profile ->
                    diffusion.put(id, profile.material() >>> 8));
            int finish = MaterialMap.finish(name, hasS);
            if (finish != 0) finishes.put(id, finish);
            if (hasS || hasN) ++found;
            if ((name.equals("torch") || name.equals("soul_torch")) && id.getNamespace().equals("minecraft")
                    && !hasS && !hasN && previousFailures == failures && edits.isEmpty()
                    && pigment == Pigment.GENERIC && !diffusion.containsKey(id)) {
                if (id.getPath().equals("block/torch")) torch = inspectTorch(resources, id, sprite, name);
                if (id.getPath().equals("block/soul_torch")) soul = inspectTorch(resources, id, sprite, name);
            }
            regions.add(new Region(name, x, y, w, h, hasS, hasN, id.toString(), edits));
        }
        packSprites = found;
        if (failures > 0) SpectralClient.LOG.warn("PBR atlas: {} unreadable _s/_n textures; using defaults", failures, first);
        TorchCapture capture = TorchCapture.create(width, height, torch, soul);
        if (Settings.flag("torchLog", false))
            SpectralClient.LOG.info("Torch geometry enabled {}, torch {}, soul {}", capture != null, torch, soul);
        return capture;
    }

    // Require the real vanilla resources as well as the pixels. A model can
    // add geometry in a separate render layer that a per-layer test cannot see.
    private static boolean vanilla(ResourceManager resources, String... paths) {
        var pack = MinecraftClient.getInstance().getDefaultResourcePack();
        for (String path : paths) {
            var list = resources.getAllResources(Identifier.of("minecraft", path));
            if (list.size() != 1 || list.getFirst().getPack() != pack) return false;
        }
        return true;
    }

    private TorchCapture.Sprite inspectTorch(ResourceManager resources, Identifier id, Sprite sprite, String name) {
        SpriteContents contents = sprite.getContents();
        if (!id.equals(contents.getId()) || contents.getWidth() != 16 || contents.getHeight() != 16
                || sprite.getX() > width - 16 || sprite.getY() > height - 16) return null;
        try {
            NativeImage image = ((dev.spectralgi.mixin.SpriteImage)(Object)contents).spectralgi$image();
            if (image.getFormat() != NativeImage.Format.RGBA || !vanilla(resources, "textures/block/" + name + ".png")
                    || !TorchCapture.stock(id.toString(), image.getWidth(), image.getHeight(), image::getColor)) return null;
            String wallName = name.equals("torch") ? "wall_torch" : "soul_wall_torch";
            boolean floor = vanilla(resources, "blockstates/" + name + ".json", "models/block/" + name + ".json",
                    "models/block/template_torch.json");
            boolean wall = vanilla(resources, "blockstates/" + wallName + ".json", "models/block/" + wallName + ".json",
                    "models/block/template_torch_wall.json");
            return floor || wall ? new TorchCapture.Sprite(sprite.getX(), sprite.getY(), floor, wall) : null;
        } catch (RuntimeException | LinkageError problem) {
            SpectralClient.LOG.warn("Keeping original torch geometry for {}", id, problem);
            return null;
        }
    }

    /** Copies the top frame of {@code <ns>:textures/<path><suffix>.png}, nearest-neighbour resampled. */
    private boolean copy(ResourceManager resources, Identifier id, String suffix, IntBuffer dst,
                         int x, int y, int w, int h, SpriteContents contents) throws IOException {
        Optional<Resource> resource = resources.getResource(Identifier.of(id.getNamespace(), "textures/" + id.getPath() + suffix + ".png"));
        if (resource.isEmpty()) return false;
        try (InputStream in = resource.get().getInputStream(); NativeImage image = NativeImage.read(in)) {
            int iw = image.getWidth(), ih = image.getHeight();
            int spriteW = contents.getWidth(), spriteH = contents.getHeight();
            int frameH = Math.clamp(Math.round((float)iw * spriteH / spriteW), 1, ih);
            int[] row = new int[w];
            boolean specular = suffix.equals("_s");
            for (int py = 0; py < h; ++py) {
                int sy = Math.min(frameH - 1, py * frameH / spriteH);
                for (int px = 0; px < w; ++px) {
                    int texel = image.getColor(Math.min(iw - 1, px * iw / spriteW), sy);
                    row[px] = specular ? MaterialMap.canonicalSpec(texel) : texel;
                }
                dst.put((y + py) * width + x, row);
            }
        }
        return true;
    }

    private void fill(IntBuffer dst, int x, int y, int w, int h, int value) {
        for (int py = y; py < y + h; ++py)
            for (int i = py * width + x, end = i + w; i < end; ++i) dst.put(i, value);
    }

    /**
     * Fills spec and normal texels of every sprite the resource packs left empty, from the block atlas colours
     * (RGBA bytes, row 0 = top, the layout of this atlas).
     */
    synchronized void generate(ByteBuffer albedo) {
        if (spec == null || albedo == null || albedo.capacity() < width * height * 4) return;
        IntBuffer s = spec.asIntBuffer(), n = normal.asIntBuffer(), a = albedo.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        int count = 0;
        for (Region r : regions) {
            if (MaterialMap.generate(r.name, r.x, r.y, r.w, r.h, width, r.hasS, r.hasN, a, s, n)) ++count;
            if (!r.edits.isEmpty()) GraphicsBridge.texture(r.edits, r.id, r.w, r.h, r.x + r.y * width,
                    width, r.hasS, r.hasN, a, s, n);
        }
        generatedSprites = count;
    }

    ByteBuffer spec() { return spec; }
    ByteBuffer normal() { return normal; }
    int width() { return width; }
    int height() { return height; }

    synchronized void free() {
        if (spec != null) MemoryUtil.memFree(spec);
        if (normal != null) MemoryUtil.memFree(normal);
        spec = normal = null;
    }
}
