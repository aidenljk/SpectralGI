package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Random;

/** Direct-buffer bounds and round trips through the actual live renderer. Optional argument is a captured HD pack. */
public final class LiveMaterialTest {
    private static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void reject(Runnable op) {
        try { op.run(); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("Expected a rejected atlas request");
    }
    static void albedo(int w, int h, int extra, ByteBuffer a, ByteBuffer dst, ByteBuffer shortMap) {
        reject(() -> NativeBridge.copyAlbedo(w,h,0,0,w,h,1,shortMap));
        reject(() -> NativeBridge.copyAlbedo(w,h,0,0,w,h,0,dst));
        reject(() -> NativeBridge.copyAlbedo(w,h,0,0,w,h,Integer.MAX_VALUE,dst));
        reject(() -> NativeBridge.copyAlbedo(w,h,1,0,w,h,1,dst));
        reject(() -> NativeBridge.copyAlbedo(w,h,0,Integer.MAX_VALUE,1,1,1,dst));
        reject(() -> NativeBridge.copyAlbedo(w,h+1,0,0,1,1,1,dst));
        if (extra>0) reject(() -> NativeBridge.copyAlbedo(w,h+extra,0,h,1,1,1,dst));
        NativeBridge.copyAlbedo(w,h,0,0,w,h,1,dst);
        if (dst.mismatch(a.duplicate().clear().limit(dst.capacity()))!=-1)
            throw new AssertionError("Snapshot differs from uploaded albedo");

        int x=w-33,y=h-21;
        var patch=buffer(4*33*21);
        for (int q=0;q<patch.capacity();q+=4) patch.putInt(q,q^0xa5038f2b);
        NativeBridge.atlasRegion(x,y,33,21,patch);
        // This also verifies that the sampled direction in the horizon palette
        // remains top-down with non-integral last strides and animation.
        for (int step : new int[]{1,2,4,7,31,64,32768}) {
            int cols=1+32/step,rows=1+20/step;
            var sample=buffer(cols*rows*4);
            reject(()->NativeBridge.copyAlbedo(w,h,x,y,33,21,step,buffer(sample.capacity()-1)));
            NativeBridge.copyAlbedo(w,h,x,y,33,21,step,sample);
            for (int r=0;r<rows;r++) for (int c=0;c<cols;c++)
                if (sample.getInt(4*(r*cols+c))!=patch.getInt(4*step*(r*33+c)))
                    throw new AssertionError("Wrong albedo update at "+r+","+c+" with stride "+step);
        }
        NativeBridge.copyAlbedo(w,h,0,0,w,h,1,dst);
        for (int p=0;p<w*h;p++) {
            int u=p%w-x,v=p/w-y;
            if (dst.getInt(p*4)!=(u>=0 && v>=0 ? patch.getInt((v*33+u)*4) : a.getInt(p*4)))
                throw new AssertionError("Albedo patch escaped its rectangle");
        }
    }
    static void frames() {
        final int w=1031,h=1152,skipX=5,skipY=2,width=w-skipX,height=h-skipY,stride=1061;
        // Five DMA slabs with two unmodified borders and a partial final line.
        int length=4*((height-1)*stride+width);
        var source=buffer(length+24).slice(24,length).order(ByteOrder.nativeOrder());
        var atlas=buffer(4*w*h);
        var result=buffer(4*w*h);
        NativeBridge.atlas(w,h,atlas);
        reject(()->NativeBridge.atlasFrame(skipX,skipY,width,height,width-1,source));
        reject(()->NativeBridge.atlasFrame(skipX,skipY,width,height,32769,source));
        reject(()->NativeBridge.atlasFrame(skipX,skipY,width,height,stride,source.slice(0,length-1)));
        reject(()->NativeBridge.atlasFrame(0,0,1,1,1,ByteBuffer.allocate(4)));
        Random random=new Random(420);
        for(int i=0;i<length;i+=4) source.putInt(i,random.nextInt());
        for(int pass=0;pass<3;pass++) {
            for(int r=0;r<height;r++) {
                int src=4*r*stride, dest=4*((r+skipY)*w+skipX);
                for(int u=0;u<width;u++) {
                    int pixel=pass==0 || r==17 || r>=height-3 ? random.nextInt() : atlas.getInt(dest+4*u);
                    atlas.putInt(dest+4*u,pixel);
                    source.putInt(src+4*u,pixel);
                }
            }
            NativeBridge.atlasFrame(skipX,skipY,width,height,stride,source);
            source.asLongBuffer().put(0,0L);
            NativeBridge.copyAlbedo(w,h,0,0,w,h,1,result);
            if (result.mismatch(atlas)!=-1) throw new AssertionError("Grid sprite escaped its cell or lost rows");
        }
        // Exactly one changed row, followed by the same upload with different padding.
        int last=4*((height-1)*stride+width-1);
        source.putLong(0,atlas.getLong(4*(skipY*w+skipX)));
        source.putInt(last,42);
        atlas.putInt(atlas.capacity()-4,42);
        for(int value:new int[]{17,29}) {
            source.putInt(4*width,value);
            NativeBridge.atlasFrame(skipX,skipY,width,height,stride,source);
            NativeBridge.copyAlbedo(w,h,0,0,w,h,1,result);
            if (result.mismatch(atlas)!=-1) throw new AssertionError("Last row or stride padding");
        }
    }
    static void one(int w,int h,ByteBuffer a,ByteBuffer s,ByteBuffer n,int extra) {
        int bytes=w*h*4;
        ByteBuffer shortMap=buffer(bytes-1),p=buffer(bytes),q=buffer(bytes);
        reject(()->NativeBridge.atlasReserved(w,h,-1,a));
        reject(()->NativeBridge.atlasReserved(w,h,32768,a));
        reject(()->NativeBridge.atlasReserved(w,h,extra,shortMap));
        NativeBridge.atlasReserved(w,h,extra,a);
        albedo(w,h,extra,a,p,shortMap);
        reject(()->NativeBridge.copyPbr(w,h,p,q));
        NativeBridge.pbrAtlas(w,h,s,n);
        reject(()->NativeBridge.copyPbr(w,h,p,shortMap));
        reject(()->NativeBridge.copyPbr(w,h-1,p,q));
        NativeBridge.copyPbr(w,h,p,q);
        if (p.mismatch(s.duplicate().clear().limit(bytes))!=-1 || q.mismatch(n.duplicate().clear().limit(bytes))!=-1)
            throw new AssertionError("Decoded material differs from the original");
        try (var st = new MaterialTiles(w,h,0,ByteBuffer::allocateDirect,b -> {});
             var nt = new MaterialTiles(w,h,0,ByteBuffer::allocateDirect,b -> {})) {
            st.put(0,0,w,h,s.duplicate().clear().order(ByteOrder.nativeOrder()).asIntBuffer());
            nt.put(0,0,w,h,n.duplicate().clear().order(ByteOrder.nativeOrder()).asIntBuffer());
            var si = st.directory().clone();
            si[si.length-1] = st.pageCount();
            reject(()->NativeBridge.pbrTiles(w,h,si,st.slabs(),st.pageCount(),nt.directory(),nt.slabs(),nt.pageCount()));
            reject(()->NativeBridge.pbrTiles(w,h,st.directory(),st.slabs(),st.pageCount(),
                                            nt.directory(),new ByteBuffer[]{buffer(1)},1));
            NativeBridge.pbrTiles(w,h,st.directory(),st.slabs(),st.pageCount(),nt.directory(),nt.slabs(),nt.pageCount());
            p.putInt(0,~p.getInt(0)); q.putInt(bytes-4,~q.getInt(bytes-4));
            NativeBridge.copyPbr(w,h,p,q);
            if (p.mismatch(s.duplicate().clear().limit(bytes))!=-1 || q.mismatch(n.duplicate().clear().limit(bytes))!=-1)
                throw new AssertionError("Staged material differs from the original");
        }
        if (extra>0 && w<=2048) {
            ByteBuffer spec=buffer(4*w*(h+extra)),normal=buffer(spec.capacity());
            NativeBridge.copyPbr(w,h+extra,spec,normal);
            for (int i=bytes;i<spec.capacity();i+=4)
                if(spec.getInt(i)!=0x00000a28 || normal.getInt(i)!=0xffff8080)
                    throw new AssertionError("Unexpected entity material");
        }
        if (w<=2048) for (int shelf : new int[]{0,4,116}) {
            var snap=new SceneSnapshot();
            snap.atlasW=w; snap.atlasH=h;
            snap.readAtlas(shelf,true);
            if (snap.atlasUvRows!=(shelf!=0?h:0) || snap.atlasH!=h+shelf ||
                    snap.pbrH!=snap.atlasH || snap.pbrW!=w || snap.spec.remaining()!=w*(h+shelf)*4)
                throw new AssertionError("Invalid snapshot shelf");
            for (int at=0;at<bytes;at+=4) {
                if (snap.spec.getInt(at)!=s.getInt(at) || snap.normal.getInt(at)!=n.getInt(at))
                    throw new AssertionError("Live material prefix differs");
            }
            for (int at=bytes;at<snap.spec.capacity();at+=4)
                if (snap.atlas.getInt(at)!=0 || snap.spec.getInt(at)!=0x00000a28 || snap.normal.getInt(at)!=0xffff8080)
                    throw new AssertionError("Wrong snapshot shelf defaults");
        }
        System.out.println("PASS live reflectance and normal words "+w+"x"+h+" + "+extra);
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            frames();
            for(String file:args) {
                SceneSnapshot snap=SceneSnapshot.load(Path.of(file));
                one(snap.atlasW,snap.atlasUvRows==0?snap.atlasH:snap.atlasUvRows,snap.atlas,snap.spec,snap.normal,512);
            }
            for (int w : new int[]{2048,65,1024}) {
                int h=1024, bytes=w*h*4;
                ByteBuffer a=buffer(bytes),s=buffer(bytes),n=buffer(bytes);
                Random r=new Random(4450);
                for (int i=0;i<w*h;i++) {
                    a.putInt(i*4,r.nextInt());
                    s.putInt(i*4,(i%64)*0x1000000|0x012345);
                    n.putInt(i*4,i%(w*64)<16*w?r.nextInt():0xffff8080);
                }
                one(w,h,a,s,n,w==65?0:512);
            }
        } finally { NativeBridge.close(); }
    }
}
