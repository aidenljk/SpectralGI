import dev.spectralgi.*;
import dev.spectralgi.api.*;
import java.util.*;
import java.nio.*;
import java.nio.file.*;

/** Timed live replays of captured scenes. Check both the GPU timer and the
 * external caller in the same frames. Exclude the first third for warmup.
 * Multiple cases are separated by commas, switches within a case by '+'.
 * "full" advances the simulation clock at 60 Hz. "pan" looks 6 degrees
 * either side over four seconds. "glide" also moves 12 cm either side.
 * Use glide only where the sweep stays in the original camera medium. */
public final class StageScan {
    record Emitter(ByteBuffer q,int at,int original) {
        void change(boolean dark) {q.putInt(at,dark ? (original & 65536) != 0 ? 4 : 0 : original);}
    }
    static double p(double[] a, int pct) { return a[a.length * pct / 100]; }
    static void sweep(float[] c,float[] home,int frame,boolean glide) {
        double angle=2*Math.PI*frame/240.;
        double yaw=Math.toRadians(6)*Math.sin(angle);
        double x=glide?.12*Math.sin(2*angle):0;
        double cs=Math.cos(yaw),sn=Math.sin(yaw);
        for(int k=0;k<3;k++) {
            int i=3+3*k;
            c[k]=(float)(home[k]+x*home[6+k]);
            c[i]=(float)(cs*home[i]-sn*home[i+2]);
            c[i+2]=(float)(sn*home[i]+cs*home[i+2]);
        }
    }
    // Store only after the warm frames have been timed. Captures contain
    // the display buffer (no optional grade from the game or the monitor).
    static void proof(int index, int w, int h, double[] gpu, double[] wall) throws Exception {
        String prefix=String.format(Locale.ROOT, "%03d", index);
        var rgba=ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(w,h),4))
                .order(ByteOrder.nativeOrder());
        NativeBridge.readback(rgba);
        var image=new java.awt.image.BufferedImage(w,h,java.awt.image.BufferedImage.TYPE_INT_RGB);
        int[] row=new int[w];
        for (int y=0;y<h;y++) {
            for (int x=0;x<w;x++) {
                int p=rgba.getInt();
                row[x]=((p&255)<<16)|(p&0xff00)|(p>>>16&255);
            }
            image.setRGB(0,h-1-y,w,1,row,0,w);
        }
        try (var stream=Files.newOutputStream(Path.of(prefix+".png"),StandardOpenOption.CREATE_NEW)) {
            if (!javax.imageio.ImageIO.write(image,"png",stream)) throw new java.io.IOException("PNG writer");
        }
        try (var out=Files.newBufferedWriter(Path.of(prefix+".csv"),StandardOpenOption.CREATE_NEW)) {
            out.write("call,warmup,reported_gpu_ms,wall_ms\n");
            for (int i=0;i<gpu.length;i++)
                out.write(i+","+(i<gpu.length/3)+","+gpu[i]+","+wall[i]+"\n");
        }
    }
    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int width = Integer.getInteger("width",1920), height = Integer.getInteger("height",1080);
        int frames = Integer.getInteger("frames", 120), repeats = Integer.getInteger("repeats", 1);
        var cases = System.getProperty("cases","full").split(",");
        if (args.length == 0 || frames < 3 || repeats < 1 || width < 4 || height < 4)
            throw new IllegalArgumentException("Supply captures, output size, repeat count and at least 3 frames");
        int index=0;
        boolean proofs=Boolean.getBoolean("proofs");
        long begin=System.nanoTime();
        NativeBridge.load();
        System.out.printf("Native load %.4f ms%n", (System.nanoTime()-begin)*1.e-6);
        try {
            for (String file : args) {
                Path path = Path.of(file);
                String scene = path.getFileName().toString().replace(".sgscene","");
                if (!scene.matches("[^,\\r\\n]+")) throw new IllegalArgumentException("Invalid scene label in CSV");
                begin=System.nanoTime();
                var input = SceneSnapshot.load(path);
                double load=(System.nanoTime()-begin)*1.e-6;
                ArrayList<Emitter> emitters=new ArrayList<>();
                for(var section : input.sections) {
                    ByteBuffer q=section.quads().duplicate().order(ByteOrder.nativeOrder());
                    for(int i=0;i<section.count();i++){
                        int at=i*100+96,m=q.getInt(at);
                        if((m&255)==5)emitters.add(new Emitter(q,at,m));
                    }
                }
                boolean dark=false;
                begin=System.nanoTime();
                input.uploadRealtime();
                double upload=(System.nanoTime()-begin)*1.e-6;
                begin=System.nanoTime();
                int[] size = NativeBridge.dlss(width,height,0);
                System.out.printf("Setup %s load %.4f ms upload %.4f ms DLSS %.4f ms%n",
                        scene,load,upload,(System.nanoTime()-begin)*1.e-6);
                if (size == null) throw new IllegalStateException(NativeBridge.dlssStatus());
                NativeBridge.look(.35f,.7f);
                for (int rep=0; rep<repeats; ++rep) for (int slot=0;slot<cases.length;slot++) {
                    String label=cases[(rep%2)==0?slot:cases.length-1-slot];
                    int flags=783,grid=320,depth=5;
                    float[] c=input.camera.clone();
                    c[13]=(float)width/height;
                    boolean move=true,disable=false,pan=false,glide=false;
                    for (String what:label.split("\\+")) switch (what) {
                        case "full": break;
                        case "b1": case "b2": case "b3": case "b8": case "b9": depth=what.charAt(1)-48; break;
                        case "noGI": flags&=~513; break;
                        case "noNEE": flags|=64; flags&=~256; break;
                        case "noReservoir": flags&=~768; break;
                        case "noReuse": flags&=~512; break;
                        case "noSun": c[17]=0; break;
                        case "sunOnly": flags=flags&~256|16; break;
                        case "dark": disable=true; break;
                        case "noDI": flags&=~256; break;
                        case "noCaustics": flags&=~2; grid=0; break;
                        case "noDisp": flags&=~4; break;
                        case "static": move=false; break;
                        case "pan": pan=true; break;
                        case "glide": pan=glide=true; break;
                        case "noMesh": c=Environment.from(c).waterGeometry(0).snapshot(); break;
                        case "fine": c=Environment.from(c).waterGeometry(2).snapshot(); break;
                        case "noWaves": c=Environment.from(c).waves(false,0).snapshot(); break;
                        case "flat": c=Environment.from(c).waterGeometry(0).waves(false,0).snapshot(); break;
                        case "rgb": break;
                        case "spectral": flags|=NativeBridge.SPECTRAL_WALK; break;
                        case "balanced": flags|=NativeBridge.SPECTRAL_WALK | NativeBridge.SPECTRAL_BALANCED; break;
                        case "fast": flags|=NativeBridge.SPECTRAL_WALK | NativeBridge.SPECTRAL_FAST; break;
                        default: throw new IllegalArgumentException(label);
                    }
                    if (disable!=dark) {
                        dark=disable;
                        for(var e:emitters) e.change(dark);
                        input.uploadRealtime();
                        System.out.printf("emitters scene=%s changed=%d dark=%b%n",scene,emitters.size(),dark);
                    }
                    GraphicsProgram program=GraphicsProgram.embedded(c);
                    long t=System.nanoTime();
                    // A first glass-heavy frame can request the optional transmission
                    // program. Include its link in preparation on both arms so a cold
                    // link does not spill into steady-state spectral measurements.
                    while (!NativeBridge.prepareLive(flags,program,true)) {
                        Thread.sleep(10);
                        if((System.nanoTime()-t)>900_000_000_000L) throw new AssertionError("cold link timeout");
                    }
                    double prepare=(System.nanoTime()-t)*1.e-6;
                    double[] times=new double[frames-frames/3],walls=new double[times.length];
                    double[] allGpu=proofs?new double[frames]:null,allWall=proofs?new double[frames]:null;
                    double worst=0;
                    for(int i=0;i<frames;i++) {
                        if(move) c[18]+=1f/60;
                        if(pan) sweep(c,input.camera,i,glide);
                        t=System.nanoTime();
                        double ms=NativeBridge.renderAt(0,size[0],size[1],c,flags,depth,grid,input.cameraMedium);
                        double elapsed=(System.nanoTime()-t)*1.e-6;
                        if (i>=frames/3) {
                            if(!(ms>0 && Double.isFinite(ms))) throw new AssertionError("Bad GPU timer");
                            times[i-frames/3]=ms; walls[i-frames/3]=elapsed;
                        }
                        if (proofs) { allGpu[i]=ms; allWall[i]=elapsed; }
                        worst=Math.max(worst,elapsed);
                    }
                    if(!NativeBridge.dlssActive()) throw new AssertionError(NativeBridge.dlssStatus());
                    System.out.printf("LIGHTS %s %s count=%d%n",scene,label,NativeBridge.lightCount());
                    Arrays.sort(times); Arrays.sort(walls);
                    System.out.printf("SCAN,%s,%s,%d,%d,%d,%d,%d,%d,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.8f%n",scene,label,rep,size[0],size[1],flags,depth,grid,p(times,50),p(times,90),p(times,99),p(walls,50),p(walls,90),prepare,worst,NativeBridge.exposure());
                    System.out.flush();
                    if (proofs) proof(index++,width,height,allGpu,allWall);
                }
            }
        } finally {NativeBridge.close();}
    }
}
