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
                          String id, List<GraphicsBridge.Edit> edits, byte[] slope) {}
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
    DetailAtlas detail;
    private final Set<Identifier> leafMaps = new HashSet<>();
    boolean mappedLeaves(Identifier id) { return leafMaps.contains(id); }
    boolean emits(Identifier sprite) { return lights.contains(sprite); }
    private final List<Region> regions = new ArrayList<>();
    final TorchCapture torches;
    private final int width, height;
    private MaterialTiles spec, normal;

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

    private record Tile(Identifier id,Sprite sprite,int width,int height,boolean proxy) {}
    private TorchCapture build(SpriteLoader.StitchResult layout) {
        spec = new MaterialTiles(width,height,MaterialMap.defaultSpec(""),MemoryUtil::memAlloc,MemoryUtil::memFree);
        normal = new MaterialTiles(width,height,MaterialMap.NORMAL,MemoryUtil::memAlloc,MemoryUtil::memFree);
        ResourceManager resources = MinecraftClient.getInstance().getResourceManager();
        List<Tile> all = new ArrayList<>(), proxies = new ArrayList<>();
        for (var entry : layout.regions().entrySet()) {
            Identifier id = entry.getKey();
            Sprite sprite = entry.getValue();
            int x = sprite.getX(), y = sprite.getY();
            int w = Math.min(width - x, sprite.getContents().getWidth()), h = Math.min(height - y, sprite.getContents().getHeight());
            if (x < 0 || y < 0 || w <= 0 || h <= 0) continue;
            boolean proxy = DetailSources.original(id) > 0 && w == DetailSources.PROXY && h == w
                    && id.equals(sprite.getContents().getId());
            Tile tile = new Tile(id,sprite,w,h,proxy);
            all.add(tile);
            if (proxy) proxies.add(tile);
        }
        try (var batch = new DetailBatch<>(proxies,DetailSources.WORKERS,Reduction::new,
                (tile,pair) -> pair.decode(tile,resources))) {
            return assemble(resources,all,batch);
        }
    }

    private TorchCapture assemble(ResourceManager resources,List<Tile> all,DetailBatch<Tile,Reduction> batch) {
        TorchCapture.Sprite torch = null, soul = null;
        IntBuffer scratch = IntBuffer.allocate(256);
        var candidates = new ArrayList<DetailAtlas.Source>();
        int found = 0, failures = 0;
        Exception first = null;
        for (var tile : all) {
            Identifier id = tile.id;
            Sprite sprite = tile.sprite;
            int x = sprite.getX(), y = sprite.getY(), w = tile.width, h = tile.height;
            String path = id.getPath();
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (!tile.proxy && scratch.capacity() < w*h) scratch = IntBuffer.allocate(w*h);
            // A broken normal map must not discard a valid specular map (or vice versa).
            int previousFailures = failures;
            boolean hasS = false, hasN = false;
            Reduction pair = tile.proxy ? batch.take() : null;
            IntBuffer s = pair == null ? scratch : pair.spec;
            if (pair != null) {
                hasS=pair.hasS;
                hasN=pair.hasN;
                if (first == null) first=pair.failure;
                failures+=pair.failures;
            } else try { hasS = copy(resources,id,"_s",s,w,h,sprite.getContents(),null); }
            catch (Exception | LinkageError e) {
                if (failures++ == 0) first = e instanceof Exception ex ? ex : new RuntimeException(e);
            }
            if (hasS) spec.put(x,y,w,h,s);
            var edits = GraphicsBridge.material(id.toString());
            var pigment = GraphicsBridge.pigment(id.toString(), hasS ? Pigment.GENERIC : PigmentMap.vanilla(id.toString()));
            if (pigment != Pigment.GENERIC) pigments.put(id, pigment);
            if (GraphicsBridge.emitter(edits, hasS) || hasS && ((pair!=null && pair.emits) ||
                    MaterialMap.emits(s,0,0,w,h,w))) lights.add(id);
            // A pack can opt out of the vanilla profile. Use a separate ID
            // per authored sprite to keep adjacent unrelated media apart.
            boolean graphDiffusion = GraphicsBridge.subsurface(edits, hasS);
            if (hasS || graphDiffusion) {
                int key = regions.size() + 1;
                diffusion.put(id, key <= 65535 && (graphDiffusion || (pair!=null && pair.diffuses)
                        || MaterialMap.hasDiffusion(s,0,0,w,h,w))
                        ? key << 8 | 7 : 0);
            }
            // Ordinary sprites can reuse scratch after their specular
            // metadata has been collected. A proxy has both planes ready.
            IntBuffer n = pair==null ? scratch : pair.normal;
            if (pair==null) try { hasN = copy(resources,id,"_n",n,w,h,sprite.getContents(),null); }
            catch (Exception | LinkageError e) {
                if (failures++ == 0) first = e instanceof Exception ex ? ex : new RuntimeException(e);
            }
            if (hasN) normal.put(x,y,w,h,n);
            byte[] slope = pair!=null && hasN && !hasS ? pair.slope : null;
            String spriteId = id.toString();
            var leaf = GraphicsBridge.leafOptics(spriteId, hasS ? LeafOptics.NONE : LeafOptics.vanilla(spriteId));
            if (name.endsWith("_leaves") || leaf != LeafOptics.NONE) {
                if (hasN || hasS || !edits.isEmpty() || w > 16 || h > 16 || !name.endsWith("_leaves")) leafMaps.add(id);
                if (leaf != LeafOptics.NONE) foliage.put(id, leaf);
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
            regions.add(new Region(name, x, y, w, h, hasS, hasN, id.toString(), edits, slope));
            if (tile.proxy && ((x|y)&15)==0) {
                var source = DetailAtlas.source(resources,id,name,x,y,hasS,hasN,edits);
                if (source != null) candidates.add(source);
            }
        }
        if (!candidates.isEmpty()) detail = DetailAtlas.create(width,height,candidates);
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

    /** Only masked, streaming sprites need a second albedo decode. Reuse
     * the mask between both maps, and the storage between sprites. */
    private static final class Reduction {
        final IntBuffer spec = IntBuffer.allocate(DetailSources.PROXY * DetailSources.PROXY);
        final IntBuffer normal = IntBuffer.allocate(DetailSources.PROXY * DetailSources.PROXY);
        byte[] slope, alpha;
        boolean loaded,hasS,hasN,emits,diffuses;
        int failures;
        Exception failure;
        void decode(Tile tile,ResourceManager resources) {
            slope=null;
            loaded=hasS=hasN=emits=diffuses=false;
            failures=0;
            failure=null;
            var contents=tile.sprite.getContents();
            try { hasS=copy(resources,tile.id,"_s",spec,tile.width,tile.height,contents,this); }
            catch (Exception | LinkageError error) { failed(error); }
            try { hasN=copy(resources,tile.id,"_n",normal,tile.width,tile.height,contents,this); }
            catch (Exception | LinkageError error) { failed(error); }
            if (hasN && hasS) DetailMaterial.composite(spec,slope);
        }
        private void failed(Throwable error) {
            if (failures++==0) failure=error instanceof Exception ex ? ex : new RuntimeException(error);
        }
        byte[] coverage(ResourceManager resources, Identifier id, int size) throws IOException {
            if (!DetailSources.masked(id) || size != DetailSources.original(id)) return null;
            if (loaded) return alpha;
            var albedo = resources.getResource(id.withPath("textures/" + id.getPath() + ".png"));
            if (albedo.isEmpty()) return null;
            try (var in=albedo.get().getInputStream(); var image=NativeImage.read(in)) {
                if (image.getWidth() != size || image.getHeight() != size ||
                        image.getFormat() != NativeImage.Format.RGBA) return null;
                long ptr=((dev.spectralgi.mixin.ImageAccess)(Object)image).spectralgi$pointer();
                if (ptr==0) return null;
                IntBuffer raw=MemoryUtil.memIntBuffer(ptr,size*size);
                if (alpha==null || alpha.length<size*size) alpha=new byte[size*size];
                for (int i=0;i<size*size;i++) alpha[i]=(byte)(raw.get(i)>>>24);
                loaded=true;
                return alpha;
            }
        }
    }

    /** Copy the first frame. Only streamed, static fallback maps use the
     * area filter. Other resolutions keep their original point sampling. */
    private static boolean copy(ResourceManager resources, Identifier id, String suffix, IntBuffer dst,
                         int w, int h, SpriteContents contents, Reduction reduction) throws IOException {
        Optional<Resource> resource = resources.getResource(Identifier.of(id.getNamespace(), "textures/" + id.getPath() + suffix + ".png"));
        if (resource.isEmpty()) return false;
        try (InputStream in = resource.get().getInputStream(); NativeImage image = NativeImage.read(in)) {
            int iw = image.getWidth(), ih = image.getHeight();
            int spriteW = contents.getWidth(), spriteH = contents.getHeight();
            int frameH = Math.clamp(Math.round((float)iw * spriteH / spriteW), 1, ih);
            boolean specular = suffix.equals("_s");
            // A one-texel lamp or SSS mask can disappear between samples
            // of the low resolution fallback. Classify the full first frame.
            if (reduction!=null && image.getFormat()==NativeImage.Format.RGBA) {
                long pixels = ((dev.spectralgi.mixin.ImageAccess)(Object)image).spectralgi$pointer();
                if (pixels != 0) {
                    IntBuffer raw = MemoryUtil.memIntBuffer(pixels, Math.multiplyExact(iw,frameH));
                    if (specular) {
                        reduction.emits=MaterialMap.emits(raw,0,0,iw,frameH,iw);
                        reduction.diffuses=MaterialMap.hasDiffusion(raw,0,0,iw,frameH,iw);
                    }
                    if (iw==frameH && iw>w && iw<=1024 && Integer.bitCount(iw)==1) {
                        byte[] mask=reduction.coverage(resources,id,iw);
                        if (specular) DetailMaterial.specular(raw,iw,dst,w,mask);
                        else reduction.slope=DetailMaterial.normals(raw,iw,dst,w,mask);
                        return true;
                    }
                }
            }
            if (iw == w && spriteW == w && frameH == spriteH && image.getFormat() == NativeImage.Format.RGBA) {
                long pixels = ((dev.spectralgi.mixin.ImageAccess)(Object)image).spectralgi$pointer();
                if (pixels != 0) {
                    dst.put(0, MemoryUtil.memIntBuffer(pixels, w*h), 0, w*h);
                    if (specular) for (int i = 0; i < w*h; ++i) dst.put(i, MaterialMap.canonicalSpec(dst.get(i)));
                    return true;
                }
            }
            for (int py = 0; py < h; ++py) {
                int sy = Math.min(frameH - 1, py * frameH / spriteH);
                for (int px = 0; px < w; ++px) {
                    int texel = image.getColor(Math.min(iw - 1, px * iw / spriteW), sy);
                    dst.put(py*w+px, specular ? MaterialMap.canonicalSpec(texel) : texel);
                }
            }
        }
        return true;
    }

    /**
     * Fills spec and normal texels of every sprite the resource packs left empty, from the block atlas colours
     * (RGBA bytes, row 0 = top, the layout of this atlas).
     */
    synchronized void generate(ByteBuffer albedo) {
        if (spec == null || albedo == null || albedo.remaining() < width * height * 4)
            throw new IllegalArgumentException("Missing material albedo");
        IntBuffer atlas = albedo.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        IntBuffer a = IntBuffer.allocate(256), s = IntBuffer.allocate(256), n = IntBuffer.allocate(256);
        int count = 0;
        for (Region r : regions) {
            if (r.hasS && r.hasN && r.edits.isEmpty()) continue;
            int pixels = r.w*r.h;
            if (pixels > a.capacity()) {
                a = IntBuffer.allocate(pixels); s = IntBuffer.allocate(pixels); n = IntBuffer.allocate(pixels);
            }
            for (int y = 0; y < r.h; ++y) a.put(y*r.w, atlas, (r.y+y)*width+r.x, r.w);
            if (!r.hasS) java.util.Arrays.fill(s.array(),0,pixels,MaterialMap.defaultSpec(r.name));
            else if (!r.edits.isEmpty()) spec.get(r.x,r.y,r.w,r.h,s);
            if (!r.hasN) java.util.Arrays.fill(n.array(),0,pixels,MaterialMap.NORMAL);
            else if (!r.edits.isEmpty()) normal.get(r.x,r.y,r.w,r.h,n);
            if (MaterialMap.generate(r.name,0,0,r.w,r.h,r.w,r.hasS,r.hasN,a,s,n)) ++count;
            DetailMaterial.composite(s,r.slope);
            if (!r.edits.isEmpty()) GraphicsBridge.texture(r.edits,r.id,r.w,r.h,0,r.w,r.hasS,r.hasN,a,s,n);
            if (!r.hasS || !r.edits.isEmpty()) spec.put(r.x,r.y,r.w,r.h,s);
            if (!r.hasN || !r.edits.isEmpty()) normal.put(r.x,r.y,r.w,r.h,n);
        }
        generatedSprites = count;
    }

    synchronized void upload() {
        NativeBridge.pbrTiles(width,height,spec.directory(),spec.slabs(),spec.pageCount(),
                              normal.directory(),normal.slabs(),normal.pageCount());
    }
    int width() { return width; }
    int height() { return height; }

    synchronized void free() {
        if (spec != null) spec.close();
        if (normal != null) normal.close();
        spec = normal = null;
    }
}
