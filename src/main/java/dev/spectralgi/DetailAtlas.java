package dev.spectralgi;

import dev.spectralgi.api.MaterialGraph;
import java.io.IOException;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.resource.Resource;
import net.minecraft.resource.ResourceManager;
import net.minecraft.util.Identifier;
import org.lwjgl.system.MemoryUtil;

/**
 * Optional two-level block atlas. Only the render thread publishes pixels and
 * redirects terrain. One worker decodes into one reusable transfer buffer.
 * Never expose a streamed slot to an independent photo or movie.
 */
final class DetailAtlas {
    static DetailAtlas live;
    private static final ExecutorService DECODER=Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("SpectralGI block textures").factory());
    private static final int ENTITY_ROWS=512;
    record Source(DetailLayout.Sprite sprite,String name,Resource albedo,Resource spec,
                  Resource normal,List<GraphicsBridge.Edit> edits) {
        private static void read(Resource resource,IntBuffer out,int size,boolean albedo) throws IOException {
            try(var in=resource.getInputStream();var image=NativeImage.read(in)) {
                int w=image.getWidth(), h=Math.min(w,image.getHeight());
                if(albedo && (w!=size || image.getHeight()!=size)) throw new IOException("Block changed during reload");
                if(w==size && h==size && image.getFormat()==NativeImage.Format.RGBA) {
                    long ptr=((dev.spectralgi.mixin.ImageAccess)(Object)image).spectralgi$pointer();
                    if(ptr!=0) {
                        out.put(0,MemoryUtil.memIntBuffer(ptr,size*size),0,size*size);
                        return;
                    }
                }
                for(int y=0;y<size;++y) for(int x=0;x<size;++x)
                    out.put(y*size+x,image.getColor(x*w/size,y*h/size));
            }
        }
        private static IntBuffer plane(ByteBuffer data,int count,int index) {
            return data.slice(index*4*count,4*count).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        }
        void decode(ByteBuffer data,List<MaterialGraph.Instance> graphs) throws IOException {
            int size=sprite.full(), count=size*size;
            IntBuffer a=plane(data,count,0), s=plane(data,count,1), n=plane(data,count,2);
            read(albedo,a,size,true);
            if(spec!=null) {
                read(spec,s,size,false);
                for(int i=0;i<count;++i) s.put(i,MaterialMap.canonicalSpec(s.get(i)));
            } else {
                int value=MaterialMap.defaultSpec(name);
                for(int i=0;i<count;++i) s.put(i,value);
            }
            if(normal!=null) read(normal,n,size,false);
            else for(int i=0;i<count;++i) n.put(i,MaterialMap.NORMAL);
            if(spec==null || normal==null)
                MaterialMap.generate(name,0,0,size,size,size,spec!=null,normal!=null,a,s,n);
            for(var graph:graphs) graph.bake(size,size,0,size,spec!=null,normal!=null,a,s,n);
        }
        // Provider code is confined to the same thread as PbrAtlas.generate().
        void finish(ByteBuffer data) {
            if(edits.isEmpty()) return;
            int size=sprite.full(), count=size*size;
            GraphicsBridge.texture(edits,sprite.id(),size,size,0,size,spec!=null,normal!=null,
                    plane(data,count,0),plane(data,count,1),plane(data,count,2));
        }
    }

    private static Resource find(ResourceManager resources,Identifier id,String suffix) {
        return resources.getResource(id.withPath("textures/"+id.getPath()+suffix+".png")).orElse(null);
    }

    static Source source(ResourceManager resources,Identifier id,String name,int x,int y,
                         boolean hasS,boolean hasN,List<GraphicsBridge.Edit> edits) {
        Resource base=find(resources,id,"");
        if(base==null) return null;
        return new Source(new DetailLayout.Sprite(id.toString(),x,y,DetailSources.PROXY,DetailSources.original(id)),
                name,base,hasS?find(resources,id,"_s"):null,hasN?find(resources,id,"_n"):null,edits);
    }

    static DetailAtlas create(int w,int h,List<Source> sources) {
        if(w<1024 || ((w|h)&63)!=0 || LiveEntities.reserved(w,h)!=ENTITY_ROWS) return null;
        sources.sort(Comparator.comparing(it->it.sprite.id()));
        var layout=new DetailLayout(w,h,EntityAtlas.availableRows(w,h)-ENTITY_ROWS,
                DetailSources.BUDGET*1048576L,sources.stream().map(Source::sprite).toList());
        SpectralClient.LOG.info("Block detail: {} sources, {} tiles of {} px, {} MiB capacity",
                sources.size(),layout.slots,layout.unit,12L*w*layout.rows>>20);
        if(layout.slots==0) {
            SpectralClient.LOG.warn("Block detail requires room for one {} MiB row. Using {} px sprites.",
                    12L*w*layout.side>>20,DetailSources.PROXY);
            return null;
        }
        return new DetailAtlas(layout,List.copyOf(sources));
    }

    private final DetailLayout layout;
    private final DetailCache cache;
    private final DetailPriority priority;
    private final BitSet masked=new BitSet();
    private static final boolean VIEW=Settings.flag("detailView",true);
    private static final int REACH=Settings.integer("detailRadius",-1,-1,512);
    private static final long UPLOAD_NS=1000L*Settings.integer("detailUploadMicros",900,0,10000);
    private static final boolean TIME_UPLOAD=Settings.flag("detailTimings",false);
    private final DetailRange range;
    private final Set<Long> redirects=new HashSet<>();
    private final List<Source> sources;
    private ByteBuffer staging;
    private CompletableFuture<Void> flight;
    private List<MaterialGraph.Instance> baking=List.of();
    private int decoding;
    private int stripSlot,firstRow;
    private boolean exhausted;
    private int[] cinema;
    private int cinemaTop;

    private DetailAtlas(DetailLayout layout,List<Source> sources) {
        this.layout=layout;
        cache=new DetailCache(layout);
        priority=layout.slots<layout.total?new DetailPriority(sources.size()):null;
        range=REACH!=0 && priority!=null?new DetailRange():null;
        this.sources=sources;
        for(int i=0;i<sources.size();i++)
            if(DetailSources.masked(Identifier.of(sources.get(i).sprite.id()))) masked.set(i);
    }

    int rows() { return layout.rows; }
    void reset() {
        if(firstRow!=0) { flight=null; firstRow=0; }
        redirects.clear();
        cache.reset();
        if(priority!=null) priority.clear();
        if(range!=null) range.clear();
    }
    void remove(long key) {
        redirects.remove(key);
        cache.remove(key);
        if(priority!=null) priority.remove(key);
        if(range!=null) range.remove(key);
    }
    boolean pending() { return !redirects.isEmpty() || flight!=null || cache.next()>=0 || cache.busy(); }
    boolean redirecting() { return !redirects.isEmpty(); }
    void collect(List<Long> order,Set<Long> changes) {
        for(long key:redirects) if(!changes.contains(key)) order.add(key);
    }
    boolean hasCutouts() { return !masked.isEmpty(); }
    int[] bind(long key,int x,int y,int z,ByteBuffer faces,int count) {
        var demand=new BitSet();
        boolean active=range==null || range.active(key,x,y,z);
        int[] cells=layout.bind(faces,count,demand,active?cache.ready:null,layout.height+ENTITY_ROWS,
                active?priority:null,masked);
        if(range!=null) {
            if(demand.isEmpty()) range.remove(key);
            else range.bind(key,x,y,z,active);
        }
        if(active) {
            if(priority!=null) priority.put(key,x,y,z,demand);
            cache.track(key,demand);
        } else {
            priority.remove(key);
            cache.remove(key);
        }
        redirects.remove(key);
        return cells;
    }

    private ByteBuffer scratch() {
        return ByteBuffer.allocateDirect(layout.side*layout.side*12);
    }

    private boolean publish(int id,int slot,int side) {
        final long start=System.nanoTime();
        final int initial=firstRow;
        if(firstRow==0) {
            cache.begin(id,slot);
            stripSlot=slot;
        }
        int x=layout.x(slot),y=layout.height+ENTITY_ROWS+layout.y(slot);
        // Aim for 128 Ki texels per strip. Only a pending tile can take
        // this path. The renderer samples the proxy until commit().
        int rows=UPLOAD_NS==0?side:Math.min(side,131072/side);
        do {
            NativeBridge.uploadDetailRows(x,y,side,staging,firstRow,rows);
            firstRow+=rows;
        } while(firstRow<side && System.nanoTime()-start<UPLOAD_NS);
        if(TIME_UPLOAD) SpectralClient.LOG.info("Detail upload id={} side={} from={} to={} us={}",
                id,side,initial,firstRow,(System.nanoTime()-start)/1000);
        return firstRow==side;
    }

    void tick(int x,int y,int z,int lines,float projection,
              net.minecraft.client.render.Camera camera, float projectionX) {
        if(range!=null) range.move(x,y,z,DetailRange.distance(REACH,lines,projection),redirects);
        if(flight!=null) {
            if(!flight.isDone()) return;
            int id=decoding,slot=cache.slot(id);
            var source=sources.get(id);
            boolean resume=false;
            try {
                flight.join();
                if(slot>=0 && (firstRow==0 || stripSlot==slot)) {
                    if(baking.isEmpty()) {
                        if(firstRow==0) source.finish(staging);
                    }
                    // A provider may have been quarantined during decode.
                    // Leave this tile pending for a fresh bake in that case.
                    else if(!baking.equals(GraphicsBridge.pureGraphs(source.edits))) return;
                    if(!publish(id,slot,source.sprite.full())) { resume=true; return; }
                    cache.commit(id,slot,redirects);
                    if(Settings.flag("detailLog",false)) SpectralClient.LOG.info(
                            "Block detail: {} in slot {}, {} active, {} waiting",
                            source.sprite.id(),slot,cache.active(),cache.waiting());
                }
            } catch(RuntimeException | LinkageError problem) {
                cache.reject(id);
                SpectralClient.LOG.warn("Using block fallback for {}",source.sprite.id(),problem);
            } finally {
                if(!resume) { flight=null; firstRow=0; }
            }
        }
        int id;
        if (priority!=null && cache.waiting()>0) {
            DetailView view=null;
            if (VIEW) {
                var f=camera.getHorizontalPlane();
                var u=camera.getVerticalPlane();
                view=DetailView.of(f.x,f.y,f.z,u.x,u.y,u.z,1/Math.abs(projectionX),1/Math.abs(projection));
            }
            id=cache.choose(priority.distances(x,y,z,view),redirects);
        } else id=cache.next();
        if(id<0) {
            if(!exhausted && cache.waiting()>0) SpectralClient.LOG.info(
                    "Block detail: {} active, {} at stitch resolution",cache.active(),cache.waiting());
            exhausted=cache.waiting()>0;
            return;
        }
        exhausted=false;
        decoding=id;
        if(staging==null) staging=scratch();
        var source=sources.get(id);
        var graphs=GraphicsBridge.pureGraphs(source.edits);
        baking=graphs;
        flight=CompletableFuture.runAsync(()->{
            try { source.decode(staging,graphs); }
            catch(IOException e) { throw new CompletionException(e); }
        },DECODER);
    }

    void record(ByteBuffer faces,int count) {
        if(cinema!=null) layout.map(faces,count,null,cinema,cinemaTop);
    }

    /** Freeze a private, deterministic copy. Slots used in later recording
     * frames need to keep the exact same meaning until the recording ends. */
    void capture(SceneSnapshot scene,int entityRows,boolean maps,boolean movie) {
        BitSet demand=new BitSet();
        var near=new DetailPriority(sources.size());
        long k=0;
        var used=new BitSet();
        for(var section:scene.sections) {
            used.clear();
            layout.map(section.quads(),section.count(),used,null,0,near);
            near.put(k++,section.x(),section.y(),section.z(),used);
            demand.or(used);
        }
        int top=layout.height+entityRows;
        int room=EntityAtlas.availableRows(layout.width,layout.height)-entityRows;
        int[] ready=layout.empty();
        var distances=near.distances((int)Math.floor(scene.originX+scene.camera[0]),
                (int)Math.floor(scene.camera[1]),(int)Math.floor(scene.originZ+scene.camera[2]),
                VIEW && !movie ? DetailView.from(scene.camera) : null);
        int usedTiles=layout.plan(demand,distances,room,ready);
        scene.readAtlas(entityRows+layout.usedRows(usedTiles),maps);
        if(usedTiles>0) {
            ByteBuffer data=scratch();
            ByteBuffer[] dst={scene.atlas,scene.spec,scene.normal};
            int count=0;
            for(int id=demand.nextSetBit(0);id>=0;id=demand.nextSetBit(id+1)) {
                int slot=ready[id];
                if(slot<0) continue;
                var source=sources.get(id);
                try {
                    source.decode(data,List.of());
                    source.finish(data);
                } catch(IOException | RuntimeException | LinkageError problem) {
                    SpectralClient.LOG.warn("Capturing fallback for {}",source.sprite.id(),problem);
                    ready[id]=-1;
                    continue;
                }
                int x=layout.x(slot),y=top+layout.y(slot),size=source.sprite.full();
                for(int plane=0;plane<(maps?3:1);++plane)
                    for(int row=0;row<size;++row)
                        dst[plane].put(4*((y+row)*layout.width+x),data,4*(plane*size+row)*size,4*size);
                ++count;
            }
            for(var section:scene.sections)
                layout.map(section.quads(),section.count(),null,ready,top);
            SpectralClient.LOG.info("Captured {}/{} full-size block sprites at row {}",count,demand.cardinality(),top);
        }
        if(movie) { cinema=ready; cinemaTop=top; }
    }
}
