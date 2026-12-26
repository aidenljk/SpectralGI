import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Directional, monochromatic and film checks for scattering by liquid rain. */
public final class RainbowTest {
    static final int FIRST=37, COUNT=401;
    static final float ELEVATION=12;
    static final float[] WAVELENGTHS={450,550,650};
    static ByteBuffer buffer(int bytes) { return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()); }
    static float sin(double a) { return (float)Math.sin(Math.toRadians(a)); }
    static float cos(double a) { return (float)Math.cos(Math.toRadians(a)); }
    static void require(boolean ok,String message) { if(!ok) throw new AssertionError(message); }

    static SceneSnapshot scene(boolean enabled,float rain,boolean clouds,String code) {
        SceneSnapshot s=new SceneSnapshot();
        float[] c=s.camera;
        c[1]=64; c[4]=sin(29); c[5]=cos(29); c[6]=-1; c[10]=cos(29); c[11]=-sin(29);
        c[12]=.115f; c[13]=1; c[18]=6; c[23]=224;
        s.camera=Environment.from(c).sun(0,sin(ELEVATION),-cos(ELEVATION),.7f,0)
                .sky(true,2.2f).rain(.4f).weather(rain,0,0,1)
                .clouds(clouds,.52f,192,96,1).wind(.42f,3).cloudTravel(11)
                .precipitation(false,1).rainbows(enabled).exposure(0,1).snapshot();
        if(!code.isEmpty()) s.camera=GraphicsProgram.compile("spectralgi 1\n"+code).apply(s.camera);
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=buffer(4).putInt(0,-1);
        ByteBuffer q=buffer(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?-64:64).putFloat(61).putFloat(i==0||i==3?-64:64)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        s.sections.add(new SceneSnapshot.Section(0,0,0,1,q.putInt(0).flip()));
        return s;
    }

    static double[][] sweep(SceneSnapshot s) {
        try(var r=RayScene.open(s)) {
            var rays=new RayBatch(COUNT*3);
            for(float nm:WAVELENGTHS) for(int i=0;i<COUNT;i++) {
                double a=FIRST+.05*i-ELEVATION;
                rays.step(r.eye(),new Vec3(0,sin(a),cos(a)),nm,109,0,0,RayBatch.LOOK);
            }
            r.trace(rays);
            double[][] out=new double[3][COUNT];
            for(int k=0;k<rays.size();k++) {
                var x=rays.get(k);
                require(x.event()==RayBatch.Event.SKY && x.keyRadiance()==0,"expected indirect sky");
                require(Float.isFinite(x.radiance()) && x.radiance()>=0,"nonfinite or negative spectrum");
                out[k/COUNT][k%COUNT]=x.radiance();
            }
            return out;
        }
    }

    static double[][] effect(float rain,boolean clouds,String code) {
        var off=sweep(scene(false,rain,clouds,code));
        var on=sweep(scene(true,rain,clouds,code));
        for(int i=0;i<3;++i) for(int j=0;j<COUNT;++j) on[i][j]-=off[i][j];
        return on;
    }
    static double magnitude(double[][] a) {
        double sum=0;
        for(var row:a) for(double v:row) sum+=Math.abs(v);
        return sum;
    }
    static int peak(double[] a,int lo,int hi) {
        int best=lo;
        for(int i=lo+1;i<=hi;i++) if(a[i]>a[best]) best=i;
        return best;
    }
    static void angles(double[][] rows) {
        int prevPrimary=-1, prevSecondary=COUNT;
        for(int c=0;c<rows.length;c++) {
            var y=rows[c];
            int p=peak(y,0,140),s=peak(y,220,400);
            System.out.printf(Locale.ROOT,"%.0f nm primary %.2f secondary %.2f energy %.6f %.6f band %.6f%n",
                    WAVELENGTHS[c],FIRST+p*.05,FIRST+s*.05,y[p],y[s],y[180]);
            require(p>prevPrimary && s<prevSecondary,"inverted spectrum");
            require(p>45 && p<122 && s>240 && s<380,"peak position");
            require(y[p]>3*y[s] && y[s]>3*y[180] && y[180]>0,"dark band or normalization");
            prevPrimary=p;
            prevSecondary=s;
        }
    }
    // Independent tensor quadrature. A 1 or 2 nm midpoint grid aliases solar lines.
    // Shift each wavelength stratum through all 64 phases on every image row
    // and column. No importance distribution or film kernel enters this estimate.
    static double[] quadrature(boolean enabled) {
        final int side=64,step=1,channels=470/step;
        double[] sum=new double[3];
        try(var r=RayScene.open(scene(enabled,.4f,false,""))) {
            var b=new RayBatch(side*channels);
            for(int y=0;y<side;++y) {
                b.clear();
                for(int x=0;x<side;x++) {
                    Vec3 dir=r.direction((x+.5f)/side,(y+.5f)/side);
                    float phase=((x*39+y*17 & 63)+.5f)/64;
                    for(int i=0;i<channels;i++)
                        b.step(r.eye(),dir,360+step*(i+phase),0,0,0,RayBatch.LOOK);
                }
                r.trace(b);
                for(int i=0;i<b.size();i++) {
                    var v=b.get(i);
                    require(v.event()==RayBatch.Event.SKY,"sky expected");
                    double e=v.radiance()*v.segment()*step/(side*side);
                    var rgb=v.observer();
                    sum[0]+=e*rgb.x(); sum[1]+=e*rgb.y(); sum[2]+=e*rgb.z();
                }
            }
        }
        System.out.printf(Locale.ROOT,"integral bow %b RGB %.6f %.6f %.6f%n",enabled,sum[0],sum[1],sum[2]);
        return sum;
    }

    // A wall at a known distance. The optional roof is wholly above
    // the sight line. It only removes the rain from the camera segment.
    static double foreground(int distance,boolean roof) {
        var s=scene(true,.4f,false,"");
        s.camera[0]=8; s.camera[1]=2; s.camera[2]=1;
        int count=roof?2:1;
        ByteBuffer q=buffer(100*count);
        for(int i=0;i<4;i++) q.putFloat(i<2?0:16).putFloat(i==0||i==3?0:14).putFloat(1+distance)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(0);
        if(roof) {
            for(int i=0;i<4;i++) q.putFloat(i<2?0:16).putFloat(12).putFloat(i==0||i==3?0:16)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
            q.putInt(0);
        }
        s.sections.clear();
        s.sections.add(new SceneSnapshot.Section(0,0,0,count,q.flip()));
        try(var r=RayScene.open(s)) {
            var b=new RayBatch(2);
            Vec3 dir=new Vec3(0,sin(29.5),cos(29.5));
            r.primary(b,dir,550,0,0);
            b.step(r.eye(),dir,550,0,0,0,RayBatch.LOOK);
            r.trace(b);
            require(b.get(0).event()==RayBatch.Event.SURFACE,"missing wall");
            require(Math.abs(b.get(0).distance()*cos(29.5)-distance)<.001,"wrong depth");
            require(b.get(1).foreground().y()==0,"secondary ray counted foreground twice");
            return b.get(0).foreground().y();
        }
    }

    static double[] film(int mode,boolean enabled) throws Exception {
        final int w=64,h=64,n=w*h,samples=96;
        SceneSnapshot s=scene(enabled,.4f,false,"");
        ByteBuffer pixels=buffer(n*16);
        if(mode==-1 || mode==-3) {
            s.uploadRealtime();
            int flags=1|32|(mode==-3?NativeBridge.SPECTRAL_WALK:0);
            for(int i=0;i<samples;++i) NativeBridge.render(0,w,h,s.camera,flags,4,0);
            NativeBridge.readLinear(pixels);
        } else {
            s.uploadOffline();
            float[] cfg={0,3,1,1,0,8,0,0,0,1,0,0,1,0,.012f,.5f,0,71,Math.max(mode,0),.05f,.75f,.3f,0};
            NativeBridge.offlineBegin(w,h,cfg,s.camera,null,true);
            if(mode==-2) {
                NativeBridge.offlineCpuSchedule(0,samples);
                NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+60_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<samples && System.nanoTime()<end) Thread.sleep(10);
                    require(NativeBridge.offlineCpuPasses()==samples,"CPU incomplete");
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(pixels,null,null,null);
            } else {
                int step=mode<2?8:1;
                for(int i=0;i<samples;i+=step) NativeBridge.offlineRender(step,0,0,w,h);
                NativeBridge.offlineRead(pixels,null,null,null,null);
            }
        }
        double[] sum=new double[3];
        for(int i=0;i<n;i++) {
            float count=pixels.getFloat(i*16+12);
            require(count>0 && Float.isFinite(count),"invalid count");
            for(int k=0;k<3;k++)
                sum[k]+=pixels.getFloat(i*16+4*k)/(mode==-1 || mode==-3?1:count)/n;
        }
        System.out.printf(Locale.ROOT,"mode %d bow %b RGB %.6f %.6f %.6f%n",mode,enabled,sum[0],sum[1],sum[2]);
        return sum;
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            var profiles=effect(.4f,false,"");
            angles(profiles);
            double clear=magnitude(profiles);
            require(clear>1,"rain contribution missing");
            for(float p:new float[]{0,-.4f}) require(magnitude(effect(p,false,""))==0,"not liquid rain");
            for(String code:new String[]{"key=0","sky=0"}) require(magnitude(effect(.4f,false,code))<1.e-5,code);
            double cloud=magnitude(effect(.4f,true,"cloud=1"));
            System.out.printf(Locale.ROOT,"covered/clear %.7f%n",cloud/clear);
            require(cloud<clear*.12,"blocked beam visible");
            double close=foreground(4,false),far=foreground(12,false),roof=foreground(12,true);
            System.out.printf(Locale.ROOT,"rain segment at 4, 12, 12 covered = %.8f %.8f %.8f%n",close,far,roof);
            require(close>0 && far>2.9*close && far<3.1*close && roof==0,"distance or roof");
            var pt=film(0,true);
            var off=film(0,false);
            var integral=quadrature(true);
            var dry=quadrature(false);
            for(int i=0;i<3;++i) {
                double reference=integral[i]-dry[i];
                require(reference>.001,"missing solar scattering");
                require(Math.abs(pt[i]-integral[i])<.001,"camera integral mismatch");
                require(Math.abs((pt[i]-off[i])/reference-1)<.05,"scattering integral mismatch");
            }
            for(int mode:Boolean.getBoolean("all")?new int[]{-1,-2,-3,1,2,3,4,5,7,6}:new int[]{-1,-2,-3}) {
                var y=film(mode,true);
                for(int i=0;i<3;++i) require(Math.abs(y[i]/pt[i]-1)<(mode==-1?.085:.02),"film mismatch");
            }
            System.out.println("PASS solar rain scattering, dark band, shadowing, pack edits and spectral film");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
