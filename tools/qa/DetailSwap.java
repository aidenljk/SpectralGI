package dev.spectralgi;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import dev.spectralgi.api.GraphicsProgram;

/**
 * Replay detail arrival and retirement, measuring the cost of changing UVs
 * with all three maps already resident. No decode time or GL game frames.
 * Uses a uniform copperleaf capture. Args: scene topRow side tileCount.
 * Four sections per frame, as with the interactive default.
 */
public final class DetailSwap {
    record Pair(SceneSnapshot.Section full,SceneSnapshot.Section proxy,int changed) {}
    private static int w,h,top,size,n;
    private static final int PROXY=128;
    private static int[] address;

    private static int find(IntBuffer atlas,int i) {
        int src=(i/(w/size)*size+top)*w+(i%(w/size))*size;
        var row=IntBuffer.allocate(size*size);
        for(int y=0;y<size;y++) row.put(y*size,atlas,src+y*w,size);
        var small=IntBuffer.allocate(PROXY*PROXY);
        DetailFilter.reduce(row,size,small,PROXY);
        for(int y=0;y<=h-PROXY;y+=PROXY) for(int x=0;x<=w-PROXY;x+=PROXY)
            if(CheckProxy.differences(atlas,y*w+x,w,small,1)==0) return y*w+x;
        throw new AssertionError("No small map for slot "+i);
    }

    private static Pair convert(SceneSnapshot.Section s,int single,int[] counts) {
        var q=s.quads().duplicate().order(ByteOrder.nativeOrder());
        ByteBuffer small=null;
        int changed=0;
        for(int i=0;i<s.count();i++) {
            int a=100*i;
            float u=0,v=0;
            for(int j=a+12;j<a+96;j+=24) { u+=q.getFloat(j); v+=q.getFloat(j+4); }
            u*=.25f*w;
            v=v*.25f*h-top;
            if(v<0) continue;
            int slot=(int)(v/size)*(w/size)+(int)(u/size);
            if(slot<0 || slot>=n) throw new AssertionError("Invalid shelf address");
            counts[slot]++;
            if(single>=0 && single!=slot) continue;
            if(small==null) small=ByteBuffer.allocateDirect(s.count()*100).order(ByteOrder.nativeOrder()).put(q).flip();
            int x=(slot%(w/size))*size,y=top+(slot/(w/size))*size;
            int left=address[slot]%w,up=address[slot]/w;
            for(int j=a+12;j<a+96;j+=24) {
                float dx=(small.getFloat(j)*w-x)*PROXY/size;
                float dy=(small.getFloat(j+4)*h-y)*PROXY/size;
                if(dx<0 || dx>PROXY || dy<0 || dy>PROXY) throw new AssertionError("Outside tile");
                small.putFloat(j,Math.min((left+dx)/w,Math.nextDown((left+PROXY)/(float)w)));
                small.putFloat(j+4,Math.min((up+dy)/h,Math.nextDown((up+PROXY)/(float)h)));
            }
            ++changed;
        }
        return changed==0?null:new Pair(s,new SceneSnapshot.Section(s.x(),s.y(),s.z(),s.count(),small),changed);
    }
    private static double quant(double[] a,int percentile) {
        return a[a.length*percentile/100];
    }
    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        var scene=SceneSnapshot.load(Path.of(args[0]));
        top=Integer.parseInt(args[1]); size=Integer.parseInt(args[2]); n=Integer.parseInt(args[3]);
        w=scene.atlasW;h=scene.atlasUvRows;
        var atlas=CheckProxy.rgba(scene.atlas);
        address=new int[n];
        for(int i=0;i<n;i++) address[i]=find(atlas,i);
        var changes=new ArrayList<Pair>();
        int[] counts=new int[n];
        int slot=Integer.getInteger("slot",-1);
        for(var section:scene.sections) {
            var result=convert(section,slot,counts);
            if(result!=null) changes.add(result);
        }
        int modified=changes.stream().mapToInt(Pair::changed).sum();
        int faces=changes.stream().mapToInt(p->p.full.count()).sum();
        System.out.printf("DETAIL slots %s, %d/%d sections, %d/%d faces changed%n",
                Arrays.toString(counts),changes.size(),scene.sections.size(),modified,faces);
        if(faces==0) throw new AssertionError("No changed faces");
        if(Boolean.getBoolean("census")) return;
        int group=Integer.getInteger("batch",4), rounds=Integer.getInteger("rounds",8);
        int frames=(changes.size()+group-1)/group;
        int width=Integer.getInteger("width",960),height=Integer.getInteger("height",540),flags=783;
        float[] camera=scene.camera;
        camera[13]=width/(float)height;
        NativeBridge.load();
        try {
            scene.uploadRealtime();
            int[] input=NativeBridge.dlss(width,height,0);
            if(input==null) throw new AssertionError(NativeBridge.dlssStatus());
            NativeBridge.look(.35f,.7f);
            var program=GraphicsProgram.embedded(camera);
            long start=System.nanoTime();
            while(!NativeBridge.prepareLive(flags,program)) {
                if(System.nanoTime()-start>360_000_000_000L) throw new AssertionError("Cold compile");
                Thread.sleep(10);
            }
            for(int i=0;i<55;i++) NativeBridge.renderAt(0,input[0],input[1],camera,flags,5,320,scene.cameraMedium);
            for(int repeat=-2;repeat<rounds;repeat++) {
                boolean promote=(repeat&1)!=0;
                var wall=new double[frames];var gpu=new double[frames];var host=new double[frames];
                for(int i=0;i<frames;i++) {
                    long a=System.nanoTime();
                    for(int j=i*group;j<Math.min((i+1)*group,changes.size());j++) {
                        var pair=changes.get(j);
                        ReplayGeometry.upload(promote?pair.full:pair.proxy);
                    }
                    long b=System.nanoTime();
                    double ms=NativeBridge.renderAt(0,input[0],input[1],camera,flags,5,320,scene.cameraMedium);
                    wall[i]=1.e-6*(System.nanoTime()-a);
                    gpu[i]=ms;
                    host[i]=1.e-6*(b-a);
                    if(!(ms>0) || !Double.isFinite(ms)) throw new AssertionError("Bad GPU timer");
                }
                Arrays.sort(host);Arrays.sort(gpu);Arrays.sort(wall);
                if(repeat>=0) System.out.printf(
                    "SWAP,%d,%d,%d,%d,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.6f%n",
                    repeat,promote?1:0,group,frames,Arrays.stream(host).sum(),Arrays.stream(wall).sum(),
                    quant(host,50),quant(gpu,50),quant(wall,50),quant(wall,90),quant(wall,99),NativeBridge.exposure());
            }
        } finally { NativeBridge.close(); }
    }
}
