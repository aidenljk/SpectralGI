import dev.spectralgi.NativeBridge;
import dev.spectralgi.OfflineSettings;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.SpectralIntegrator;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;
import java.util.ServiceLoader;

/** Compare a separately built estimator to the native path tracer.
 * Both scene instances stay alive. All samples, including solar paths,
 * contribute to each independent batch. No clipping or denoising. */
public final class IntegratorParity {
    static final int W=Integer.getInteger("width",96), H=Integer.getInteger("height",54);
    static final int N=W*H, SPP=Integer.getInteger("samples",256), RUNS=Integer.getInteger("runs",16);
    static final boolean DUMP=Boolean.getBoolean("dump");

    static double mean(float[] values,String tag) throws Exception {
        double sum=0;
        for(int i=0;i<N;i++)
            sum+=.2126*values[i*3]+.7152*values[i*3+1]+.0722*values[i*3+2];
        if(!Double.isFinite(sum)) throw new AssertionError(tag+" non-finite");
        if(DUMP) {
            var b=ByteBuffer.allocate(N*12).order(ByteOrder.LITTLE_ENDIAN);
            b.asFloatBuffer().put(values);
            Files.write(Path.of(tag+".f32"),b.array());
        }
        return sum/N;
    }

    static double nativeBatch(SceneSnapshot snapshot,ByteBuffer film,int trial) throws Exception {
        Properties p=new Properties();
        p.setProperty("mode","MANUAL");
        p.setProperty("integrator","PATH");
        p.setProperty("devices","GPU");
        p.setProperty("seed",""+(12931+trial*349));
        var settings=OfflineSettings.load(p);
        NativeBridge.offlineBegin(W,H,settings.toNative(snapshot.cameraMedium),snapshot.camera,null,true);
        for(int n=0;n<SPP;n+=16) NativeBridge.offlineRender(Math.min(16,SPP-n),0,0,W,H);
        NativeBridge.offlineRead(film,null,null,null,null);
        var data=film.asFloatBuffer();
        float[] rgb=new float[N*3];
        for(int i=0;i<N;i++) {
            float count=data.get(i*4+3);
            if(count!=SPP) throw new AssertionError("native sample count "+count);
            for(int c=0;c<3;c++) rgb[3*i+c]=data.get(4*i+c)/count;
        }
        return mean(rgb,"native-"+trial);
    }

    static double extensionBatch(SpectralIntegrator.Session session,int trial) throws Exception {
        float[] sum=new float[N*3], rgb=new float[N*3], alb=new float[N*3], nor=new float[N*3], depth=new float[N];
        for(int i=0;i<SPP;i++) {
            Arrays.fill(rgb,Float.NaN);
            session.render(new SpectralIntegrator.Tile(0,0,W,H,i,rgb,alb,nor,depth));
            for(int k=0;k<sum.length;k++) sum[k]+=rgb[k];
        }
        for(int k=0;k<sum.length;k++) sum[k]/=SPP;
        return mean(sum,"extension-"+trial);
    }

    static SpectralIntegrator.Tile tile(int x,int y,int w,int h,int pass) {
        int n=w*h;
        float[] rgb=new float[3*n];
        Arrays.fill(rgb,Float.NaN);
        return new SpectralIntegrator.Tile(x,y,w,h,pass,rgb,new float[3*n],new float[3*n],new float[n]);
    }

    static void exact(float[] reference,float[] actual,int at,int local,int components) {
        for(int c=0;c<components;c++) {
            float a=reference[at*components+c], b=actual[local*components+c];
            if(!Float.isFinite(a) || Float.floatToIntBits(a)!=Float.floatToIntBits(b))
                throw new AssertionError("Tile mismatch at pixel "+at+" channel "+c+" "+a+" vs "+b);
        }
    }

    // Cross the sample-block boundary, change the ray batches and visit
    // subtiles in reverse order. Include the primary split and all guides.
    static void tiles(SpectralIntegrator.Session session) throws Exception {
        for(int pass:new int[]{65535,65536}) {
            var all=tile(0,0,W,H,pass);
            session.render(all);
            for(int y=(H-1)/29*29;y>=0;y-=29) for(int x=(W-1)/53*53;x>=0;x-=53) {
                var sub=tile(x,y,Math.min(53,W-x),Math.min(29,H-y),pass);
                session.render(sub);
                for(int i=0;i<sub.size();i++) {
                    int at=sub.pixelY(i)*W+sub.pixelX(i);
                    exact(all.rgb(),sub.rgb(),at,i,3);
                    exact(all.albedo(),sub.albedo(),at,i,3);
                    exact(all.normal(),sub.normal(),at,i,3);
                    exact(all.depth(),sub.depth(),at,i,1);
                }
            }
        }
        System.out.println("PASS reversed tiles, colour and guides at passes 65535/65536");
    }

    public static void main(String[] args) throws Exception {
        if(RUNS<2 || SPP<1 || W<1 || H<1 || W>256 || H>256) throw new IllegalArgumentException("test dimensions");
        var src=SceneSnapshot.load(Path.of(args[0]));
        src.camera[13]=(float)W/H;
        String program=System.getProperty("program","");
        if(!program.isEmpty()) {
            var pack=GraphicsProgram.compile("spectralgi 1\n"+program.replace(';','\n'));
            src.camera=GraphicsProgram.embedded(src.camera).overlay(pack).apply(src.camera);
        }
        String requested=System.getProperty("provider","prism_path:pt");
        var ext=ServiceLoader.load(SpectralIntegrator.class).stream().map(ServiceLoader.Provider::get)
                .filter(p->requested.equals(p.id())).findFirst().orElseThrow();
        var options=new RayScene.Options(true,false,true,0,64,8,.75f,.012f);
        var film=ByteBuffer.allocateDirect(N*16).order(ByteOrder.nativeOrder());
        double a=0,b=0,d2=0;
        try(var rays=RayScene.open(src,options)) {
            if(Boolean.parseBoolean(System.getProperty("tiles",""+requested.equals("prism_path:pt")))) {
                try(var session=ext.open(rays,new SpectralIntegrator.Frame(W,H,619,1.5f))) {
                    tiles(session);
                }
            }
            src.uploadOffline();
            for(int i=0;i<RUNS;i++) {
                // Independently scrambled estimates give a meaningful
                // run-to-run standard error for a digital net.
                var frame=new SpectralIntegrator.Frame(W,H,619+977*i,1.5f);
                double x,y;
                try(var session=ext.open(rays,frame)) {
                    if(i%2==0) {x=nativeBatch(src,film,i); y=extensionBatch(session,i);}
                    else {y=extensionBatch(session,i); x=nativeBatch(src,film,i);}
                }
                a+=x; b+=y; d2+=(y-x)*(y-x);
                System.out.printf(Locale.ROOT,"%3d native %.8f extension %.8f%n",i,x,y);
            }
        } finally { NativeBridge.offlineClose(); }
        double diff=(b-a)/RUNS, stderr=Math.sqrt(Math.max(0,d2/RUNS-diff*diff)/(RUNS-1));
        System.out.printf(Locale.ROOT,"%s %d x %d spp native %.8f extension %.8f ratio %.6f delta %.8f SE %.8f%n",
                requested,RUNS,SPP,a/RUNS,b/RUNS,b/a,diff,stderr);
        if(!(a>0 && b>0 && Math.abs(diff)<=4.5*stderr+.001*a/RUNS))
            throw new AssertionError("Investigate transport mismatch");
        System.out.println("PASS independent estimator");
    }
}
