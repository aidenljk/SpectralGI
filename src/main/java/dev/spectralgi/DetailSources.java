package dev.spectralgi;

import java.io.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import net.minecraft.client.resource.metadata.AnimationResourceMetadata;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.resource.Resource;
import net.minecraft.resource.metadata.ResourceMetadata;
import net.minecraft.resource.metadata.ResourceMetadataReader;
import net.minecraft.util.Identifier;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.LoggerFactory;

/** Keep the game's block stitch within its atlas limit. Never edit a pack
 * or replace the resource manager's entry. Only the stitcher gets a proxy.
 * Animated sprites keep the original contents and the game's clock.
 */
final class DetailSources {
    static final int PROXY=128;
    // Zero preserves the ordinary stitch. Positive budgets also opt small
    // packs into streaming. Auto only touches large static block collections.
    private static final int SETTING=Settings.integer("detailPoolMiB",-1,-1,1536);
    static final int BUDGET=SETTING<0?240:SETTING;
    private static final class Info {
        final int side;
        volatile boolean masked;
        Info(int side) { this.side=side; }
    }
    private static volatile Map<Identifier,Info> sprites=Map.of();
    static final int WORKERS=Settings.integer("textureWorkers",
            DetailBatch.workers(Runtime.getRuntime().maxMemory(),Runtime.getRuntime().availableProcessors()),1,8);
    private static final Semaphore RESAMPLE=new Semaphore(WORKERS);

    static int original(Identifier id) {
        Info info=sprites.get(id);
        return info!=null?info.side:0;
    }
    static boolean masked(Identifier id) {
        Info info=sprites.get(id);
        return info!=null && info.masked;
    }
    private static int size(Resource resource) throws IOException {
        try (var input=new DataInputStream(resource.getInputStream())) {
            if(input.readLong()!=0x89504e470d0a1a0aL || input.readInt()!=13 || input.readInt()!=0x49484452) return 0;
            int w=input.readInt(),h=input.readInt();
            return w==h && (w==256 || w==512 || w==1024)?w:0;
        }
    }
    private static InputStream proxy(Resource full,Info info) throws IOException {
        // Limit the number of outstanding full-sized RGBA decodes during
        // a parallel resource reload. Close each image before the next one.
        RESAMPLE.acquireUninterruptibly();
        try {
            int size=info.side;
            try(var in=full.getInputStream();var image=NativeImage.read(in);
                var small=new NativeImage(PROXY,PROXY,false)) {
                if(image.getWidth()!=size || image.getHeight()!=size) throw new IOException("Sprite changed during reload");
                long src=((dev.spectralgi.mixin.ImageAccess)(Object)image).spectralgi$pointer();
                long dst=((dev.spectralgi.mixin.ImageAccess)(Object)small).spectralgi$pointer();
                if(src!=0 && dst!=0 && image.getFormat()==NativeImage.Format.RGBA)
                    info.masked=DetailFilter.reduce(MemoryUtil.memIntBuffer(src,size*size),size,
                                        MemoryUtil.memIntBuffer(dst,PROXY*PROXY),PROXY);
                else image.resizeSubRectTo(0,0,size,size,small);
                return new ByteArrayInputStream(small.getBytes());
            }
        } finally {
            RESAMPLE.release();
        }
    }

    private static ResourceMetadata metadata(Resource resource,int side) throws IOException {
        // Use the winning metadata, including higher pack overrides. A
        // single-frame declaration is common on exported materials. A
        // square PNG can also be an entire grid, even if its timeline
        // plays only the first frame. Inspect the frame size first.
        try {
            var raw=resource.getMetadata();
            var reader=AnimationResourceMetadata.READER;
            var definition=raw.decode(reader).orElse(null);
            if(definition==null) return raw;
            var frame=definition.getSize(side,side);
            if(frame.width()!=side || frame.height()!=side) return null;
            int[] count={0};
            definition.forEachFrame((index,ticks)->count[0]+=index==0 && ticks>0?1:2);
            if(count[0]>1) return null;
            // A declared width of 1024 would reject our 128 px proxy.
            // Only the stitcher sees this view. Forward other metadata.
            return new ResourceMetadata() {
                @Override public <T> Optional<T> decode(ResourceMetadataReader<T> key) {
                    return key==reader?Optional.empty():raw.decode(key);
                }
            };
        } catch (RuntimeException badMetadata) {
            return null; // Keep the original pack and the game diagnostic.
        }
    }

    static Map<Identifier,Resource> stitch(Map<Identifier,Resource> input) {
        sprites=Map.of();
        // Even the smallest positive budget must cap the base stitch.
        // The actual row width and available height are known only later.
        if(SETTING==0) return input;
        Object stock=net.minecraft.client.MinecraftClient.getInstance().getDefaultResourcePack();
        var replacements=new LinkedHashMap<>(input);
        var sizes=new HashMap<Identifier,Info>();
        long pixels=0;
        for(var e:input.entrySet()) {
            Identifier file=e.getKey();
            String path=file.getPath();
            Resource raw=e.getValue();
            if(raw.getPack()==stock || !path.startsWith("textures/block/") || !path.endsWith(".png")) continue;
            // Unreferenced pairs were removed by BlockSources. Remaining
            // suffix names may be genuine model textures, or lone maps
            // in a pack of normals. Keep every name and cap their stitch too.
            try {
                int n=size(raw);
                if(n==0) continue;
                var metadata=metadata(raw,n);
                if(metadata==null) continue;
                Identifier sprite=file.withPath(path.substring("textures/".length(),path.length()-4));
                Info info=new Info(n);
                sizes.put(sprite,info);
                pixels+=(long)n*n;
                replacements.put(file,new Resource(raw.getPack(),()->proxy(raw,info),()->metadata));
            } catch(IOException ignored) {
                // The game provides the ordinary missing-texture diagnostic.
            }
        }
        if(!DetailLayout.useProxies(SETTING,pixels)) return input;
        LoggerFactory.getLogger("SpectralGI").info("Block atlas: {} full-size sprites, {} MiB albedo, {} px stitch",
                sizes.size(),pixels*4>>20,PROXY);
        sprites=Map.copyOf(sizes);
        return replacements;
    }
}
