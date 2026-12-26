import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.DiffusionProfile;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Matched indices remove the boundary. Compare the spectral query API
 * to the analytic EON solution, then check a finite disc through all paths. */
public final class RoughDiffuseTest {
    static final double PI=Math.PI, RHO=Math.pow((.8+.055)/1.055,2.4);
    static final int W=48,H=32,SPP=96;
    static final float VIEW=.45f;

    static ByteBuffer data(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }
    static Vec3 direction(float mu,double angle) {
        double sin=Math.sqrt(1.-mu*mu);
        return new Vec3((float)(sin*Math.cos(angle)),mu,(float)(sin*Math.sin(angle)));
    }
    static SceneSnapshot scene(boolean rough) {
        SceneSnapshot s=new SceneSnapshot();
        float[] c=s.camera;
        float x=(float)Math.sqrt(1-VIEW*VIEW);
        c[1]=1; c[3]=-x; c[4]=-VIEW; c[8]=1; c[9]=-VIEW; c[10]=x;
        c[12]=.002f; c[13]=(float)W/H;
        c[14]=x; c[15]=VIEW; c[17]=1; c[18]=-1; c[23]=64; c[27]=1;
        s.camera=Environment.from(c).roughDiffuse(rough).snapshot();
        s.atlasW=s.atlasH=s.atlasUvRows=s.pbrW=s.pbrH=1;
        s.atlas=data(4).putInt(0,0xffcccccc);
        s.normal=data(4).putInt(0,0xffff8080);
        s.spec=data(4).putInt(0,0xff000000);
        ByteBuffer q=data(100);
        for(int i=0;i<4;i++) q.putFloat(i>=2?16:-16).putFloat(0).putFloat(i==0||i==3?-16:16)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        s.sections.add(new SceneSnapshot.Section(0,0,0,1,q.putInt(0).flip()));
        return s;
    }

    // Analytic angular coefficients from EON equations 8, 13, 15, 19.
    // No lookup table or GPU texture interpolation in this reference.
    static double g(double v) {
        double t=Math.acos(v),s=Math.sin(t);
        return (s*(t-s*v)+(2./3)*s*((1-s*s*s)/v-1))/PI;
    }
    static double reference(Vec3 v,Vec3 l) {
        double peak=.5-2/(3*PI),mean=2./3-28/(15*PI);
        double A=1/(1+peak),loss=A*(peak-mean);
        double h=(double)v.x()*l.x()+(double)v.z()*l.z();
        double shape=h>0?h/Math.max(v.y(),l.y()):h;
        double single=RHO*A*(1+shape);
        double multi=RHO*RHO*(1-loss)/(1-RHO*loss)*A*A*(peak-g(v.y()))*(peak-g(l.y()))/loss;
        return (single+multi)*l.y()/PI;
    }
    static void queries() {
        float[] mu={.005f,.025f,.12f,.33f,.72f,.95f,1};
        RayBatch b=new RayBatch(8192);
        double[] values=new double[b.capacity()];
        try(RayScene rs=RayScene.open(scene(true))) {
            for(float nm:new float[]{370,475,550,640,820}) for(float v:mu)
                for(float l:mu) for(int k=0;k<16;k++) {
                    Vec3 a=direction(v,0),d=direction(l,k*PI/8);
                    int i=b.evaluate(a,new Vec3(-a.x(),-a.y(),-a.z()),nm,b.size()+3,0,0,RayBatch.LOOK,d);
                    values[i]=reference(a,d);
                }
            rs.trace(b);
            double max=0;
            for(int i=0;i<b.size();i++) {
                var q=b.get(i);
                if(q.event()!=RayBatch.Event.SURFACE || q.pdf()<=0 || q.weight()<0 || !Float.isFinite(q.weight()))
                    throw new AssertionError("invalid scatter "+i);
                double err=Math.abs(q.weight()-values[i]);
                max=Math.max(max,err);
                if(err>3e-5) throw new AssertionError(i+" expected "+values[i]+" got "+q.weight());
            }
            System.out.printf(Locale.ROOT,"%d matched-index evaluations, max error %.8g%n",b.size(),max);
        }
    }

    static SceneSnapshot polished(boolean coupled) {
        var s=scene(true);
        // Black pigment isolates the interface. A one-block profile can
        // reach an edge, so give the central rays ample room to travel.
        var q=s.sections.getFirst().quads();
        for(int i=0;i<4;++i) for(int k:new int[]{0,8})
            q.putFloat(24*i+k,.25f*q.getFloat(24*i+k));
        q.putInt(96,new DiffusionProfile(.06,.06,.06,1,false).material());
        s.atlas.putInt(0,0xff000000);
        s.spec.putInt(0,MaterialTexture.spec(.37f,26,255,255));
        s.camera=Environment.from(s.camera).subsurface(coupled?1:0).snapshot();
        return s;
    }

    static void polishedQueries() {
        RayBatch batch=new RayBatch(16384);
        Vec3 v=direction(VIEW,0), incoming=new Vec3(-v.x(),-v.y(),0);
        for(int i=0;i<batch.capacity();i++)
            batch.evaluate(v,incoming,550,i+1,0,0,RayBatch.LOOK,direction(VIEW,PI));
        double local;
        try(RayScene rs=RayScene.open(polished(false))) {
            rs.trace(batch);
            local=batch.get(0).weight();
        }
        int displaced=0;
        double surface=0,volume=0;
        try(RayScene rs=RayScene.open(polished(true))) {
            rs.trace(batch);
            for(int i=0;i<batch.size();++i) {
                var r=batch.get(i);
                if(!(r.pdf()>0 && r.reversePdf()>0 && r.weight()>=0))
                    throw new AssertionError("invalid spatial evaluation "+i);
                if(r.spatial()) {
                    volume+=r.weight();
                    displaced++;
                } else surface+=r.weight();
            }
        }
        double fraction=(double)displaced/batch.size();
        double specular=surface/(batch.size()-displaced)*.25;
        System.out.printf(Locale.ROOT,"displaced %.6f specular %.8f vs %.8f spatial %.9g%n",
                fraction,specular,local,volume/displaced);
        if(!(Math.abs(fraction-.75)<.02 && Math.abs(specular/local-1)<.002 &&
                volume/displaced<local*.0001))
            throw new AssertionError("interface weight or leakage");
    }

    static double measure(int mode,boolean back,boolean rough,boolean pile) throws Exception {
        var s=scene(rough);
        if(pile) {
            // Black backing isolates single scattering. The two arrangements
            // have the same projected areas and only differ in half direction.
            s.atlas.putInt(0,0xff000000);
            s.spec.putInt(0,MaterialTexture.spec(1,9,40,255));
            s.sections.getFirst().quads().putInt(96,MaterialTexture.withSheen(0,1));
        }
        return measure(mode,back,s);
    }

    static double measure(int mode,boolean back,SceneSnapshot s) throws Exception {
        if(!back) s.camera[14]*=-1;
        float[] c=GraphicsProgram.compile("spectralgi 1\nsky=0\nkey=1\n").apply(s.camera);
        ByteBuffer film=data(W*H*16);
        if(mode==-3 || mode==-1) {
            s.uploadRealtime();
            int flags=1|32|(mode==-1?NativeBridge.SPECTRAL_WALK:0);
            for(int i=0;i<SPP;i++) NativeBridge.render(0,W,H,c,flags,6,0);
            NativeBridge.readLinear(film);
        } else {
            s.uploadOffline();
            float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,157,Math.max(mode,0),.05f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(mode==-2) {
                NativeBridge.offlineCpuSchedule(0,SPP);
                NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+90_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<SPP && System.nanoTime()<end) Thread.sleep(10);
                    if(NativeBridge.offlineCpuPasses()!=SPP) throw new AssertionError("CPU timeout");
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(film,null,null,null);
            } else {
                int step=mode<2?8:1;
                for(int i=0;i<SPP;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
                NativeBridge.offlineRead(film,null,null,null,null);
            }
        }
        double y=0;
        for(int i=0;i<W*H;i++) {
            float n=film.getFloat(16*i+12);
            if(!(n>0)) throw new AssertionError("empty sample");
            y+=film.getFloat(16*i+4)/(mode==-1||mode==-3?1:n);
        }
        y/=W*H;
        if(!(y>0 && Double.isFinite(y))) throw new AssertionError("invalid response");
        return y;
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            queries();
            polishedQueries();
            Vec3 a=direction(VIEW,0);
            double ratio=reference(a,a)/reference(a,direction(VIEW,PI));
            System.out.printf(Locale.ROOT,"analytic central ray ratio %.5f%n",ratio);
            int[] modes=Boolean.getBoolean("all")?new int[]{-3,-1,-2,0,1,2,3,4,5,6,7}:new int[]{-3,-1,-2,0,2};
            for(int m:modes) {
                double back=measure(m,true,true,false),forward=measure(m,false,true,false),q=back/forward;
                System.out.printf(Locale.ROOT,"mode %d retro %.7f forward %.7f ratio %.6f%n",m,back,forward,q);
                if(Math.abs(q/ratio-1)>(m==6?.08:.025)) throw new AssertionError("directionality mode "+m);
            }
            double legacy=measure(0,true,false,false)/measure(0,false,false,false);
            if(legacy>=ratio*.5) throw new AssertionError("rough diffuse switch ignored "+legacy);
            double width2=.37*.37;
            double expected=Math.pow(width2+(1-width2)*VIEW*VIEW,-2);
            for(int m:modes) {
                double back=measure(m,true,true,true),forward=measure(m,false,true,true);
                System.out.printf(Locale.ROOT,"pile mode %d retro %.8f forward %.8f ratio %.6f expected %.6f%n",
                        m,back,forward,back/forward,expected);
                if(Math.abs(back/forward/expected-1)>(m==6?.08:.025)) throw new AssertionError("pile directionality mode "+m);
            }
            for(int m:modes) {
                double local=measure(m,false,polished(false));
                double travel=measure(m,false,polished(true));
                System.out.printf(Locale.ROOT,"polished %d local %.8f spatial %.8f ratio %.6f%n",
                        m,local,travel,travel/local);
                if(Math.abs(travel/local-1)>(m==6?.10:.04)) throw new AssertionError("lost interface "+m);
            }
            System.out.println("PASS rough diffuse, pile, spatial reflection and compatibility");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
