package dev.spectralgi;

import java.nio.*;
import java.nio.file.*;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

/**
 * Check an unedited .sgscene against the static PNGs in a test pack.
 * Arguments: scene pack topRow cellSide orderedSpriteId...
 * Mixed shelves use explicit spriteId@x,y,size in pixels from the top of the shelf.
 * Assumes the test pack provides all three maps at equal resolution.
 */
public final class CheckDetail {
    private static long words;
    record Rect(String name,int x,int y,int size) {
        boolean contains(float u,float v) {
            return u>=x && u<x+size && v>=y && v<y+size;
        }
        boolean overlaps(Rect b) {
            return x<b.x+b.size && x+size>b.x && y<b.y+b.size && y+size>b.y;
        }
    }
    static int compare(ByteBuffer plane,int width,int left,int top,ZipFile zip,
                               String id,String suffix) throws Exception {
        String[] name=id.split(":",2);
        String file="assets/"+name[0]+"/textures/"+name[1]+suffix+".png";
        var entry=zip.getEntry(file);
        if(entry==null) throw new AssertionError("Missing "+file);
        try(var in=zip.getInputStream(entry)) {
            var image=ImageIO.read(in);
            int side=image.getWidth();
            if(side!=image.getHeight()) throw new AssertionError("Non-square sprite "+file);
            int[] row=new int[side];
            for(int y=0;y<side;y++) {
                image.getRGB(0,y,side,1,row,0,side);
                for(int x=0;x<side;x++) {
                    int c=row[x],rgba=(c&0xff00ff00)|((c&255)<<16)|((c>>16)&255);
                    int expected="_s".equals(suffix)?MaterialMap.canonicalSpec(rgba):rgba;
                    int value=plane.getInt(4*(width*(y+top)+x+left));
                    if(value!=expected) throw new AssertionError(
                            file+" at "+x+","+y+" got "+Integer.toHexString(value)+" expected "+Integer.toHexString(expected));
                    words++;
                }
            }
            return side;
        }
    }

    public static void main(String[] args) throws Exception {
        var s=SceneSnapshot.load(Path.of(args[0]));
        int w=s.atlasW,top=Integer.parseInt(args[2]),cell=Integer.parseInt(args[3]),count=args.length-4;
        if(s.atlasUvRows<=0 || top<s.atlasUvRows || s.spec==null || s.normal==null || count<1 ||
                cell<1 || cell>w) throw new AssertionError("Unexpected shelves");
        Rect[] rects=new Rect[count];
        int extent=0;
        for(int i=0;i<count;i++) {
            var pieces=args[i+4].split("@");
            Rect r;
            if(pieces.length==1) r=new Rect(pieces[0],i%(w/cell)*cell,i/(w/cell)*cell,cell);
            else {
                var a=pieces[1].split(",");
                r=new Rect(pieces[0],Integer.parseInt(a[0]),Integer.parseInt(a[1]),Integer.parseInt(a[2]));
            }
            if(r.x<0 || r.y<0 || r.size<1 || r.size>cell || r.x+r.size>w) throw new AssertionError(r);
            for(int j=0;j<i;j++) if(rects[j].overlaps(r)) throw new AssertionError("Overlap "+r);
            rects[i]=r;
            extent=Math.max(extent,r.y+r.size);
        }
        if(s.atlasH!=top+(extent+cell-1)/cell*cell) throw new AssertionError("Unexpected height "+s.atlasH);
        int[] uses=new int[count];
        for(var section:s.sections) {
            var faces=section.quads();
            for(int p=0;p<section.count()*100;p+=100) {
                float x=0,y=0;
                for(int off=p+12;off<p+96;off+=24) {
                    x+=faces.getFloat(off);
                    y+=faces.getFloat(off+4);
                }
                x*=.25f*w;
                y=.25f*y*s.atlasUvRows-top;
                if(y<0) continue;
                int slot=0;
                while(slot<count && !rects[slot].contains(x,y)) ++slot;
                if(slot==count) throw new AssertionError("UV points outside detail shelf "+x+","+y);
                Rect r=rects[slot];
                for(int off=p+12;off<p+96;off+=24) {
                    float u=faces.getFloat(off)*w,v=faces.getFloat(off+4)*s.atlasUvRows-top;
                    if(u<r.x || u>r.x+r.size || v<r.y || v>r.y+r.size)
                        throw new AssertionError("Footprint crosses tile boundary "+r);
                }
                ++uses[slot];
            }
        }
        try(var zip=new ZipFile(args[1])) {
            for(int i=0;i<count;i++) {
                int left=rects[i].x,y=top+rects[i].y;
                String id=rects[i].name;
                int size=compare(s.atlas,w,left,y,zip,id,"");
                if(size!=rects[i].size || compare(s.spec,w,left,y,zip,id,"_s")!=size ||
                        compare(s.normal,w,left,y,zip,id,"_n")!=size || uses[i]==0)
                    throw new AssertionError("Invalid slot "+id);
                System.out.printf("%s %d px, %d faces%n",id,size,uses[i]);
            }
        }
        System.out.println("PASS "+words+" RGBA words and "+count+" occupied slots");
    }
}
