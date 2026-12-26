import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.*;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import static dev.spectralgi.api.RayBatch.*;

/** Directional transmission, medium transitions and a finite lamp through a frosted sheet. */
public final class RoughGlassTest {
    static final int W=48,H=32,N=W*H;
    static final Vec3 EYE=new Vec3(0,2,0), DOWN=new Vec3(0,-1,0);
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String what) { if(!ok) throw new AssertionError(what); }
    static void near(double x,double y,double tolerance,String what) {
        check(Math.abs(x-y)<=tolerance,what+" got "+x+" expected "+y);
    }
    static void sheet(ByteBuffer q,float y,float radius,int material,boolean up,int contact) {
        for(int k=0;k<4;k++) {
            int i=up?k:3-k;
            int alpha=contact==0?255:contact>>>(8*k)&255;
            q.putFloat(i<2?-radius:radius).putFloat(y).putFloat(i==0||i==3?-radius:radius)
             .putFloat((material&255)==5?.75f:.25f).putFloat(.5f).putInt(alpha<<24|0xffffff);
        }
        q.putInt(material);
    }
    static SceneSnapshot slab(int id,int contact,int smooth,boolean enabled,String pack,float lamp) {
        var s=new SceneSnapshot();
        float[] c=s.camera;
        c[1]=2; c[4]=-1; c[6]=1; c[11]=-1; c[12]=.004f; c[13]=(float)W/H;
        c[15]=1; c[17]=0; c[18]=-1; c[23]=64; c[27]=1;
        if(enabled) c=Environment.from(c).roughGlass(true).snapshot();
        // Black reflector with unit emission. Suppress interreflection between
        // the back of the test coupon and the area emitter to isolate transmission.
        s.camera=GraphicsProgram.compile("spectralgi 1\nsky=0\nkey=0\nbsdf=0\n"+pack).apply(c);
        s.atlasW=2; s.atlasH=s.atlasUvRows=1;
        s.atlas=memory(8).putInt(0,-1).putInt(4,-1);
        if(smooth>=0) {
            s.pbrW=2; s.pbrH=1;
            s.spec=memory(8).putInt(0,0xff000a00|smooth).putInt(4,0xff000a28);
            s.normal=memory(8).putInt(0,0xffff8080).putInt(4,0xffff8080);
        }
        int count=id==0?1:3;
        var q=memory(count*100);
        if(id!=0) {
            sheet(q,1,16,id,true,contact);
            sheet(q,.875f,16,id,false,0);
        }
        sheet(q,0,lamp,5|(4<<8),true,0);
        s.sections.add(new SceneSnapshot.Section(0,0,0,count,q.flip()));
        return s;
    }

    static void query() {
        // Frozen contact with glass: read the neighbour from the vertex
        // bytes, not from the position or a primary-ray medium heuristic.
        var s=slab(6,1,178,true,"frost=source.z * (.55+.4*uv.x)",.125f);
        final int n=32768;
        try(var scene=RayScene.open(s)) {
            var rays=new RayBatch(n+5);
            rays.intersect(EYE,DOWN,550,0,LOOK);
            for(int i=0;i<n;i++) rays.step(EYE,DOWN,550,i*747796405+42,1,0,LOOK);
            for(int flag:new int[]{REFLECT,TRANSMIT}) rays.step(EYE,DOWN,550,42,1,0,LOOK|flag);
            rays.step(EYE,DOWN,440,42,1,0,LOOK);
            rays.step(EYE,DOWN,680,42,1,0,LOOK);
            scene.trace(rays);
            Result h=rays.get(0);
            check(h.kind()==6 && h.contact()==1 && h.roughBoundary() && !h.delta(),"rough contact");
            near(h.alpha(),.65*.65,1.e-6,"frost stage");
            int reflected=0,multiple=0;
            double energy=0;
            for(int i=1;i<=n;i++) {
                h=rays.get(i);
                check(h.event()==Event.BOUNDARY && h.roughBoundary() && !h.delta(),"step");
                check(h.pdf()==0 && h.reversePdf()==0 && h.ordinaryPdf()==0 && h.fresnel()==0,"invented PDF");
                if(h.facetCount()>1) multiple++;
                else check(h.facetCount()==1,"event count");
                if(h.weight()==0) continue;
                if(h.reflected()) {
                    reflected++;
                    check(h.medium()==1 && h.direction().y()>0 && h.eta()==1,"reflected ray");
                } else check(h.medium()==6 && h.direction().y()<0 && h.eta()>1.15 && h.eta()<1.17,"transmitted ray");
                energy+=h.weight()/(h.eta()*h.eta());
            }
            check(multiple>n/20 && reflected>0 && reflected<n/2,"distribution");
            near(energy/n,1,.0005,"energy");
            Result first=rays.get(1);
            for(int i=n+1;i<=n+2;i++)
                check(first.direction().equals(rays.get(i).direction()) && first.weight()==rays.get(i).weight(),"smooth-only flag");
            check(!rays.get(n+3).direction().equals(rays.get(n+4).direction()),"dispersion");
            var next=new RayBatch(1);
            try { next.branch(first,TRANSMIT); throw new AssertionError("rough replay accepted"); }
            catch(IllegalArgumentException expected) {}
            next.follow(first,0);
            scene.trace(next);
            check(next.get(0).look(),"lost look visibility");
            System.out.printf(Locale.ROOT,"contact reflected %d multiple %d energy %.8f%n",reflected,multiple,energy/n);
        }
        // Equal-index dye transition on a rough plane. There is no optical
        // interface, but the new medium must absorb with its own colour.
        int dye=0x55aabb02;
        try(var scene=RayScene.open(slab(dye,1,-1,false,"frost=source.y*albedo.b",.1f))) {
            var rays=new RayBatch(1);
            rays.step(EYE,DOWN,500,42,1,0,LOOK);
            scene.trace(rays);
            Result h=rays.get(0);
            check(h.roughBoundary() && h.facetCount()==0 && h.direction().dot(DOWN)==1 &&
                  h.medium()==dye && !h.reflected() && h.weight()==1,"matched contact");
        }
    }

    static double measure(int mode,SceneSnapshot s,boolean dispersion) throws Exception {
        return measure(mode,s,dispersion,mode==-2);
    }
    static double measure(int mode,SceneSnapshot s,boolean dispersion,boolean cpu) throws Exception {
        return measure(mode,s,dispersion,cpu,211,0);
    }
    static double measure(int mode,SceneSnapshot s,boolean dispersion,boolean cpu,int seed,int force) throws Exception {
        int spp=mode==6?512:128;
        var film=memory(N*16);
        if(mode==-3 || mode==-1) {
            s.uploadRealtime();
            int flags=1|32|(dispersion?4:0)|(mode==-1?NativeBridge.SPECTRAL_WALK:0);
            for(int i=0;i<spp;i++) NativeBridge.render(0,W,H,s.camera,flags,6,0);
            NativeBridge.readLinear(film);
        } else {
            s.uploadOffline();
            float[] options={0,3,1,1,0,0,dispersion?1:0,0,0,1,0,0,1,0,.01f,.5f,0,seed,Math.max(0,mode),.04f,.75f,.3f,0,0,0,force};
            NativeBridge.offlineBegin(W,H,options,s.camera,null,true);
            if(cpu) {
                NativeBridge.offlineCpuSchedule(0,spp);
                NativeBridge.offlineCpuStart(6);
                try {
                    long limit=System.nanoTime()+90_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<spp && System.nanoTime()<limit) Thread.sleep(10);
                    check(NativeBridge.offlineCpuPasses()>=spp,"CPU timeout");
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(film,null,null,null);
            } else {
                int step=mode<2?8:1;
                for(int i=0;i<spp;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
                NativeBridge.offlineRead(film,null,null,null,null);
            }
        }
        double sum=0;
        for(int i=0;i<N;i++) {
            float n=film.getFloat(i*16+12);
            check(n>0,"empty film");
            sum+=film.getFloat(i*16+4)/(mode==-1 || mode==-3?1:n);
        }
        double result=sum/N;
        check(result>0 && Double.isFinite(result),"invalid film "+result);
        System.out.printf(Locale.ROOT,"mode %d%s dispersion %b seed %d force %d green %.8f%n",
                mode,cpu?" CPU":"",dispersion,seed,force,result);
        return result;
    }
    public static void main(String[] args) throws Exception {
        if(!Boolean.getBoolean("skipQueries")) query();
        NativeBridge.load();
        try {
            var clear=slab(1,0,255,true,"",.125f);
            var frosted=slab(1,0,102,true,"",.125f);
            double open=measure(0,slab(0,0,255,true,"",.125f),false);
            double window=measure(0,clear,false);
            double f=Math.pow((1.51852-1)/(1.51852+1),2);
            near(window/open,(1-f)/(1+f),.006,"parallel slab");
            near(measure(0,slab(1,0,102,false,"",.125f),false),window,.001,"legacy scene");
            near(measure(0,slab(1,0,-1,true,"",.125f),false),window,.001,"absent atlas");
            near(measure(0,slab(1,0,102,true,"frost=0",.125f),false),window,.001,"clear override");
            double pt=measure(0,frosted,false);
            check(pt>window*.05 && pt<window*.65,"no angular spread");
            near(measure(0,slab(1,0,-1,false,"frost=.6*source.x",.125f),false)/pt,1,.004,"atlas vs program");
            double wide=measure(0,slab(1,0,102,true,"",14),false);
            check(wide>pt*1.8 && wide<open && wide>.56*open,"finite emitter extent");
            double spectral=measure(0,frosted,true);
            near(spectral/pt,1,.035,"dispersion");
            for(int mode:Boolean.getBoolean("all")?new int[]{-3,-2,-1,1,2,3,4,5,7,6}:new int[]{-3,-2,-1,2}) {
                double a=measure(mode,frosted,true);
                near(a/spectral,1,mode==6?.14:.047,"mode "+mode);
            }
            if(Boolean.getBoolean("all")) {
                // A timing-dependent scheduler can switch the entire coupon to PT.
                // Also require BPT on its own for a fixed set of independent seeds.
                for(int seed:new int[]{211,1,23,42})
                    near(measure(7,frosted,true,false,seed,3)/spectral,1,.047,"paired BPT seed "+seed);
                // A whole photon pass has just one packet. A poor sequence
                // leaves a global cast even when the film is nearly noiseless.
                for(int mode:new int[]{3,4,5})
                    near(measure(mode,frosted,true,true)/spectral,1,.047,"CPU mode "+mode);
                var weighted=slab(1,0,102,true,"wavelength=.25+exp(-pow((lambda-500)/85,2))",.125f);
                for(boolean cpu:new boolean[]{false,true})
                    near(measure(3,weighted,true,cpu)/spectral,1,.047,"weighted glass CPU="+cpu);
            }
            System.out.println("PASS rough glass, spectral branches and equal-index contacts");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
