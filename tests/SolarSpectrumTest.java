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

/** Solar absorption lines, angular transport and equality of light and camera path endpoints. */
public final class SolarSpectrumTest {
    static final Vec3 SUN=new Vec3((float)Math.sqrt(.75),.5f,0);
    static final Vec3 UP=new Vec3(0,1,0);
    static final Vec3 DOWN=new Vec3(0,-1,0);
    static final float[] LINE={655.6f,656.46f,657.4f};
    static final double SOLID=2*Math.PI*1.105e-5;
    static final int SAMPLES=470*40+1;

    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String reason) { if (!ok) throw new AssertionError(reason); }

    static SceneSnapshot scene(String edits) {
        var s=new SceneSnapshot();
        float[] c=s.camera;
        c[1]=85; c[4]=1; c[8]=1; c[9]=1;
        c[12]=.0001f; c[13]=1; c[23]=256; c[27]=1; c[29]=1;
        s.camera=Environment.from(c).sun(SUN.x(),SUN.y(),0,1,0).weather(0,0,0,0)
                .sky(true,2.2f).clouds(false,0,192,96,1).night(0,0).snapshot();
        if(!edits.isEmpty()) s.camera=GraphicsProgram.compile("spectralgi 1\n"+edits).apply(s.camera);
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=bytes(4).putInt(0,-1);
        ByteBuffer q=bytes(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?-64:64).putFloat(70).putFloat(i==0||i==3?-64:64)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        s.sections.add(new SceneSnapshot.Section(0,0,0,1,q.putInt(0).flip()));
        return s;
    }

    static void illumination(RayScene r) {
        var samples=new RayBatch(8192);
        var hits=new RayBatch(8192);
        int disk=0,sky=0;
        double worst=0;
        for(int i=0;i<samples.capacity();++i)
            samples.step(r.eye(),DOWN,LINE[i%3],i+7,0,0,RayBatch.DIRECT);
        r.trace(samples);
        for(int i=0;i<samples.size();++i) {
            var l=samples.get(i);
            check(l.event()==RayBatch.Event.SURFACE,"floor");
            if (l.light()==RayBatch.Light.NONE || l.lightDirection().y()<.01f) continue;
            hits.step(r.eye(),l.lightDirection(),l.nm(),i,0,0,RayBatch.LOOK);
        }
        r.trace(hits);
        int j=0;
        for(int i=0;i<samples.size();++i) {
            var l=samples.get(i);
            if (l.light()==RayBatch.Light.NONE || l.lightDirection().y()<.01f) continue;
            var h=hits.get(j++);
            boolean key=l.light()==RayBatch.Light.KEY;
            if(key) ++disk; else ++sky;
            double value=key?h.keyRadiance():h.radiance();
            check(value>0 && l.incident()>0,"missing endpoint");
            worst=Math.max(worst,Math.abs(l.incident()/value-1));
        }
        System.out.printf(Locale.ROOT,"paired key %d sky %d, worst relative %.7g%n",disk,sky,worst);
        check(disk>256 && sky>256 && worst<.001,"light / camera endpoint mismatch");
    }

    static double[] lines(RayScene r) {
        var b=new RayBatch(6);
        for(var v:new Vec3[]{SUN,UP}) for(float nm:LINE)
            b.step(r.eye(),v,nm,23,0,0,RayBatch.LOOK);
        r.trace(b);
        double key=b.get(1).keyRadiance()*2./(b.get(0).keyRadiance()+b.get(2).keyRadiance());
        double sky=b.get(4).radiance()*2./(b.get(3).radiance()+b.get(5).radiance());
        System.out.printf(Locale.ROOT,"H-alpha / continuum, key %.7f sky %.7f%n",key,sky);
        return new double[]{key,sky,b.get(1).keyRadiance(),b.get(4).radiance(),b.get(1).observer().y()};
    }

    static double[] integrate(RayScene r,RayBatch b,Vec3 dir,boolean key) {
        b.clear();
        for(int i=0;i<SAMPLES;i++) b.step(r.eye(),dir,360+i/40.f,17,0,0,RayBatch.LOOK);
        r.trace(b);
        double[] out=new double[3];
        for(int i=0;i<SAMPLES;i++) {
            var v=b.get(i);
            check(v.event()==RayBatch.Event.SKY,"expected sky");
            double response=key?v.keyRadiance()*SOLID:v.radiance();
            check(Double.isFinite(response) && response>=0,"invalid spectrum");
            var a=v.observer();
            double l=response*((i==0 || i==SAMPLES-1)?.5:1)/40;
            out[0]+=l*a.x(); out[1]+=l*a.y(); out[2]+=l*a.z();
        }
        System.out.printf(Locale.ROOT,"integrated %s %.9f %.9f %.9f%n",key?"beam":"sky",out[0],out[1],out[2]);
        return out;
    }
    static void relative(double[] rgb,double epsilon,double... reference) {
        for(int i=0;i<3;i++) check(Math.abs(rgb[i]/reference[i]-1)<epsilon,"channel "+i);
    }

    // Use the same daylight cases as tests/reference/sky_walk.cpp.
    // Twilight also has a game-specific night floor and is checked separately.
    static void probes() {
        float[] bands={400,450,515,550,602,656.46f,710};
        for(int test:new int[]{0,3,7,8}) {
            var s=scene("");
            float y=test==3?.15f:.5f;
            if(test==8) s.camera[1]=2800;
            s.camera=Environment.from(s.camera).sun((float)Math.sqrt(1-y*y),y,0,1,0)
                    .sky(true,test==7?9:2.2f).snapshot();
            try(var r=RayScene.open(s)) {
                var b=new RayBatch(32);
                for(int i=test;i<=(test==0?2:test);++i) {
                    float h=.03f,x=(float)Math.sqrt(1-h*h);
                    Vec3 d=i==1 || i==3?new Vec3(x,h,0):i==2?new Vec3(-x,h,0):UP;
                    for(float nm:bands) b.step(r.eye(),d,nm,91,0,0,RayBatch.LOOK);
                }
                r.trace(b);
                for(int i=0;i<b.size();++i) {
                    var h=b.get(i);
                    check(h.event()==RayBatch.Event.SKY,"daylight miss");
                    System.out.printf(Locale.ROOT,"probe,%d,%.2f,%.9g%n",test+i/bands.length,h.nm(),h.radiance());
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            if(Boolean.getBoolean("probes")) { probes(); return; }
            double[] base;
            try(var r=RayScene.open(scene(""))) {
                base=lines(r);
                var b=new RayBatch(SAMPLES);
                var beam=integrate(r,b,SUN,true);
                var zenith=integrate(r,b,UP,false);
                illumination(r);
                check(Math.abs(base[0]-.337)<.01 && Math.abs(base[1]-.337)<.01,"lost solar line");
                // tests/reference/solar_rgb.py integrates the original .025 nm
                // samples. Independent zenith transfer from sky_walk, 470 bands,
                // 1,048,576 paths per band, seed 172937. See docs/daylight.md.
                relative(beam,.001,10.940977537,11.677150005,9.473087782);
                relative(zenith,.004,.053565609,.126506756,.290314171);
            }
            try(var r=RayScene.open(scene("sky=.75\nkey=2"))) {
                var v=lines(r);
                check(Math.abs(v[0]-1)<.00001 && Math.abs(v[1]-1)<.00001,"RGB replacement");
                check(Math.abs(v[2]*SOLID-2)<.00001 && Math.abs(v[3]-.75)<.00001,"program scaling");
            }
            try(var r=RayScene.open(scene("illuminant=value*.25\nsensor=value*.75"))) {
                var v=lines(r);
                check(Math.abs(v[2]/base[2]-.25)<.0001 && Math.abs(v[3]/base[3]-.25)<.0001,
                      "illuminant applied more than once");
                check(Math.abs(v[4]/base[4]-.75)<.0001,"sensor response");
            }
            System.out.println("PASS spectral daylight");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
