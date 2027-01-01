package dev.spectralgi;

import java.nio.*;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/** Proxy colour, opacity, local cutout area and finite-memory behaviour. */
public final class DetailFilterTest {
    static void require(boolean ok) {
        if(!ok) throw new AssertionError();
    }
    static IntBuffer storage(int n) {
        return ByteBuffer.allocateDirect(4*n*n).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
    }
    static void coverage(int n) {
        int side=128,scale=n/side;
        var a=storage(n);
        var b=storage(side);
        var rng=new Random(530);
        // Transparent magenta must never enter a visible green texel.
        for(int i=0;i<n*n;i++) a.put(i,rng.nextInt(7)<2?0xff00ff00:0x00ff00ff);
        require(DetailFilter.reduce(a,n,b,side));
        for(int k=1;k<=side;k*=2) {
            for(int y=0;y<side;y+=k) for(int x=0;x<side;x+=k) {
                int source=0,proxy=0;
                for(int j=y*scale;j<(y+k)*scale;j++) for(int i=x*scale;i<(x+k)*scale;i++)
                    source+=a.get(j*n+i)>>>31;
                for(int j=y;j<y+k;j++) for(int i=x;i<x+k;i++) {
                    int c=b.get(j*side+i);
                    require(c==0xff00ff00 || (c>>>24)==0);
                    proxy+=c>>>31;
                }
                require(Math.abs(proxy*scale*scale-source)<scale*scale);
            }
        }
        var repeat=storage(side);
        DetailFilter.reduce(a,n,repeat,side);
        require(a.position()==0 && b.position()==0 && b.equals(repeat));
    }
    static void pbr(int full) {
        int side=128,pixels=side*side,k=full/side;
        var map=storage(full);
        var reduced=storage(side);
        var spec=storage(side);
        byte[] mask=new byte[full*full];
        // A repeated named-conductor checkerboard. A point sample sees
        // only iron. Arithmetic filtering produces a third metal.
        final int iron=0xff06e67f,other=0xff06ed7f;
        for(int i=0;i<mask.length;i++) {
            map.put(i,(i&1)==0?iron:other);
            mask[i]=(byte)((i&1)==0?255:0);
        }
        DetailMaterial.specular(map,full,spec,side,null);
        int count=0;
        for(int i=0;i<pixels;i++) {
            require(spec.get(i)==iron || spec.get(i)==other);
            if(spec.get(i)==iron) count++;
        }
        require(count==pixels/2);
        DetailMaterial.specular(map,full,spec,side,mask);
        for(int i=0;i<pixels;i++) require(spec.get(i)==iron);
        for(int i=0;i<mask.length;i++) map.put(i,(i&1)==0?0xff40ff70:0x00feea92);
        DetailMaterial.specular(map,full,spec,side,null);
        for(int i=0;i<pixels;i++) require(spec.get(i)==0xff40ff70 || spec.get(i)==0xfffeea92);
        // A single bright texel in each footprint and two mutually
        // exclusive dielectric classes. Neither opaque alpha nor zero emits.
        for(int y=0;y<full;y++) for(int x=0;x<full;x++) {
            int a=(x%k==k-1 && y%k==k-1)?192:(x&1)==0?255:0;
            map.put(y*full+x,a<<24|((x&1)==0?0x0a11ff:0xa00aff));
        }
        DetailMaterial.specular(map,full,spec,side,null);
        count=0;
        for(int i=0;i<pixels;i++) {
            int s=spec.get(i);
            require((s>>>24)==192/(k*k));
            require((s&0xffffff)==0x0a11ff || (s&0xffffff)==0xa00aff);
            if((s&0xffffff)==0x0a11ff) count++;
        }
        require(count==pixels/2);
        // Even the lowest positive mask code must survive repeated
        // reduction in aggregate. Empty footprints stay dark.
        for(int y=0;y<full;y++) for(int x=0;x<full;x++) {
            int a=x%(2*k)==k-1 && y%k==k-1?1:255;
            map.put(y*full+x,a<<24|0x0a11ff);
        }
        DetailMaterial.specular(map,full,spec,side,null);
        count=0;
        for(int i=0;i<pixels;i++) {
            int a=spec.get(i)>>>24;
            if(a>0 && a<255) {
                require((i&1)==0);
                count+=a;
            }
        }
        require(count==pixels/(2*k*k));
        for(int i=0;i<pixels;i++) spec.put(i,0xff0a11ff);
        // Equal and opposite micro-slopes. The mean points up, but the
        // polished highlight must broaden. AO and height remain linear.
        for(int i=0;i<mask.length;i++) map.put(i,(i&1)==0?0x60a08040:0xa06080bf);
        byte[] floor=DetailMaterial.normals(map,full,reduced,side,null);
        require(floor!=null);
        for(int i=0;i<pixels;i++) {
            int v=reduced.get(i);
            require((v>>>16)==0x8080 && Math.abs((v&255)-127.5)<=.51);
            require((floor[i]&255)>=178 && (floor[i]&255)<=182);
            reduced.put(i,spec.get(i));
        }
        DetailMaterial.composite(spec,floor);
        for(int i=0;i<pixels;i++) {
            require((spec.get(i)>>>8)==(reduced.get(i)>>>8));
            require((spec.get(i)&255)==255-(floor[i]&255));
        }
        // Invisible slopes have zero influence.
        require(DetailMaterial.normals(map,full,reduced,side,mask)==null);
        for(int i=0;i<pixels;i++) require(reduced.get(i)==0x60a08040);
        for(int i=0;i<mask.length;i++) map.put(i,(i&1)==0?0xffff8080:0x33dd8080);
        require(DetailMaterial.normals(map,full,reduced,side,null)==null);
        for(int i=0;i<pixels;i++) require(reduced.get(i)==0x99ee8080);
        require(map.position()==0 && spec.position()==0 && reduced.position()==0);
    }
    // An isolated steep grain can raise the area-weighted variance by
    // orders of magnitude while the peak stays on the smooth majority.
    static void sparse() {
        var map=storage(8);
        var out=storage(1);
        byte[] coverage=new byte[64];
        for(int grain=0;grain<64;grain++) {
            for(int i=0;i<64;i++) {
                map.put(i,i==grain?0xff0080ff:(i%2==0?0x10808080:0x40907f7f));
                coverage[i]=(byte)255;
            }
            byte[] width=DetailMaterial.normals(map,8,out,1,coverage);
            require(width!=null && (width[0]&255)>14 && (width[0]&255)<24);
            require((out.get(0)&65535)==0x8080);
            coverage[grain]=0;
            require(DetailMaterial.normals(map,8,out,1,coverage)==null);
            require((out.get(0)&65535)==0x8080);
            // Fewer samples, greater opaque area. The majority must
            // follow the alpha weights and ignore height and AO.
            for(int i=0;i<64;i++) coverage[i]=(byte)(i==grain?255:1);
            width=DetailMaterial.normals(map,8,out,1,coverage);
            require(width!=null && (out.get(0)&255)>253);
        }
    }
    static void batching(int workers) {
        var items=IntStream.range(0,301).boxed().toList();
        var allocated=new AtomicInteger();
        var finished=new AtomicInteger();
        try(var batch=new DetailBatch<>(items,workers,()->{
            allocated.incrementAndGet();
            return new int[513];
        },(key,slot)->{
            if(key%3==0) Thread.yield();
            java.util.Arrays.fill(slot,key);
            finished.incrementAndGet();
        })) {
            for(int i:items) {
                int[] slot=batch.take();
                if(i%5==0) Thread.yield();
                for(int v:slot) require(v==i);
            }
        }
        require(allocated.get()<=workers+1 && finished.get()==items.size());
        try(var batch=new DetailBatch<>(items,workers,()->new int[1],(i,slot)->{
            if(i==8) throw new IllegalStateException("decode error");
            slot[0]=i;
        })) {
            for(int i:items) require(batch.take()[0]==i);
            throw new AssertionError("worker failure lost");
        } catch(IllegalStateException expected) { require(expected.getMessage().equals("decode error")); }
    }
    public static void main(String[] args) {
        var a=storage(2);
        var b=storage(1);
        for(int q=0;q<256;q++) {
            int c=q*0x1010101;
            for(int i=0;i<4;i++) a.put(i,c);
            DetailFilter.reduce(a,2,b,1);
            require(b.get(0)==c);
        }
        a.put(0,0xff000000).put(1,0xffffffff).put(2,0xff000000).put(3,0xffffffff);
        DetailFilter.reduce(a,2,b,1);
        require(b.get(0)==0xffbcbcbc);
        a.put(0,0x80ff0000).put(1,0x000000ff).put(2,0x80ff0000).put(3,0x000000ff);
        DetailFilter.reduce(a,2,b,1);
        require(b.get(0)==0x40ff0000);
        sparse();
        for(int n:new int[]{256,512,1024}) { coverage(n); pbr(n); }
        require(DetailBatch.workers(1L<<28,32)==1);
        require(DetailBatch.workers(2L<<30,24)==2);
        require(DetailBatch.workers(8L<<30,32)==4);
        require(DetailBatch.workers(8L<<30,2)==1);
        require(DetailBatch.workers(8L<<30,9)==3);
        for(int workers:new int[]{1,2,4,8}) batching(workers);
        System.out.println("PASS deterministic cutouts, LabPBR classes, emission, normal filtering and bounded decode");
    }
}
