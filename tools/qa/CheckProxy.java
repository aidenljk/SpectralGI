package dev.spectralgi;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

/**
 * Round trip of the static 128 px fallback from copperleaf.py. Rebuild
 * every candidate from the PNGs in isolation and locate it by its colour
 * pixels, independent of the stitcher's ordering. Checks that companion
 * data and coverage belong to this image after parallel pack loading.
 * Arguments: snapshot.sgscene pack.zip number-of-reduced-sprites.
 */
public final class CheckProxy {
    private static final int SIDE=128;

    static int load(ZipFile zip,String path,IntBuffer dst)throws Exception {
        try(var stream=zip.getInputStream(zip.getEntry(path))) {
            var image=ImageIO.read(stream);
            int n=image.getWidth();
            if(n!=image.getHeight() || n>SIDE*8) throw new AssertionError(path);
            int[] row=new int[n];
            for(int y=0;y<n;y++) {
                image.getRGB(0,y,n,1,row,0,n);
                for(int x=0;x<n;x++) {
                    int c=row[x];
                    dst.put(y*n+x,(c&0xff00ff00)|((c&255)<<16)|((c>>16)&255));
                }
            }
            return n;
        }
    }

    static int differences(IntBuffer image,int start,int stride,IntBuffer expected,int maximum) {
        int diff=0;
        for(int y=0;y<SIDE;y++) for(int x=0;x<SIDE;x++)
            if(image.get(start+y*stride+x)!=expected.get(y*SIDE+x) && ++diff>=maximum) return diff;
        return diff;
    }

    static IntBuffer rgba(ByteBuffer data) {
        return data.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
    }
    public static void main(String[] args)throws Exception {
        var s=SceneSnapshot.load(Path.of(args[0]));
        if(s.spec==null || s.normal==null || s.pbrW!=s.atlasW) throw new AssertionError("No material maps");
        IntBuffer colours=rgba(s.atlas),specs=rgba(s.spec),normals=rgba(s.normal);
        var used=new HashSet<Integer>();
        int w=s.atlasW;
        var raw=IntBuffer.allocate(1024*1024);
        var colour=IntBuffer.allocate(SIDE*SIDE);
        var spec=IntBuffer.allocate(SIDE*SIDE);
        var normal=IntBuffer.allocate(SIDE*SIDE);
        byte[] alpha=new byte[raw.capacity()];
        ImageIO.setUseCache(false);
        try(var zip=new ZipFile(args[1])) {
            var sprites=zip.stream().map(e->e.getName())
                    .filter(n->n.startsWith("assets/") && n.endsWith(".png"))
                    .map(n->n.substring(0,n.length()-4))
                    .filter(n->zip.getEntry(n+"_s.png")!=null && zip.getEntry(n+"_n.png")!=null).toList();
            for(String path:sprites) {
                int n=load(zip,path+".png",raw);
                if(n<=SIDE) continue;
                boolean masked=DetailFilter.reduce(raw,n,colour,SIDE);
                if(masked) for(int i=0;i<n*n;i++) alpha[i]=(byte)(raw.get(i)>>>24);
                int start=-1;
                search: for(int y=0;y+SIDE<=s.atlasUvRows;y+=SIDE) for(int x=0;x+SIDE<=w;x+=SIDE) {
                    int here=y*w+x;
                    if(!used.contains(here) && differences(colours,here,w,colour,1)==0) {
                        start=here;
                        break search;
                    }
                }
                if(start<0) throw new AssertionError("Missing or modified fallback "+path);
                used.add(start);
                if(load(zip,path+"_s.png",raw)!=n) throw new AssertionError(path);
                DetailMaterial.specular(raw,n,spec,SIDE,masked?alpha:null);
                if(load(zip,path+"_n.png",raw)!=n) throw new AssertionError(path);
                byte[] slope=DetailMaterial.normals(raw,n,normal,SIDE,masked?alpha:null);
                DetailMaterial.composite(spec,slope);
                int ds=differences(specs,start,w,spec,Integer.MAX_VALUE);
                int dn=differences(normals,start,w,normal,Integer.MAX_VALUE);
                if(ds+dn!=0)
                    throw new AssertionError(path+" different pixels: specular="+ds+", normal="+dn);
            }
        }
        if(used.size()!=Integer.parseInt(args[2]) || used.isEmpty()) throw new AssertionError("Checked "+used.size());
        System.out.println("PASS "+used.size()+" proxies, "+(3L*used.size()*SIDE*SIDE)+" RGBA words");
    }
}
