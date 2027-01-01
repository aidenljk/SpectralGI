import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.WaterExclusion;
import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A pool straddling a section boundary. Check actual first-hit depth,
 * dynamic refits, switching the mesh off, edits and the Embree export. */
public final class WaterGeometryTest {
    static final int W=128,H=76,N=W*H;
    static ByteBuffer bytes(int n) {return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());}
    static final ByteBuffer frame=bytes(N*8);
    static void require(boolean ok,String reason) {if(!ok) throw new AssertionError(reason);}

    static void sheet(ByteBuffer m,int x,float y,int z,int size,int mat,boolean reverse) {
        for(int i=0;i<4;++i) {
            int u=i>=2?size:0,v=i==0||i==3?0:size;
            m.putFloat(x+(reverse?v:u)).putFloat(y).putFloat(z+(reverse?u:v))
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        m.putInt(mat);
    }
    static void section(int sx,boolean dry) {
        var m=bytes(100*513);
        for(int z=0;z<16;++z) for(int x=0;x<16;++x) {
            if(dry && z>=6 && z<10 && x<3) continue;
            sheet(m,x,4,z,1,3,false);
            sheet(m,x,4,z,1,3,true);
        }
        // Test packed 100 -> 96 byte records. A missing opaque surface
        // below the water would be immediately visible in the transport test.
        sheet(m,0,2,0,16,5|1<<18|2<<19,false);
        int count=m.position()/100;
        NativeBridge.section(sx,0,0,m.flip(),count);
        NativeBridge.offlineSection(sx,0,0,m.rewind(),count);
    }
    static float[] camera(int level,float t,float x,float origin) {
        float[] c=new float[32];
        c[0]=x-origin; c[1]=8; c[2]=8;
        c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.8f; c[13]=(float)W/H;
        c[15]=-1; c[18]=t; c[23]=64; c[27]=1;
        return Environment.from(c).waves(true,1.35f).waveSpectrum(Boolean.getBoolean("spectrum"))
                .waterGeometry(level).wind(.21f,6).snapshot();
    }
    static float[] depth(int level,float time,float x,float origin) throws Exception {
        return depth(camera(level,time,x,origin),origin);
    }
    static float[] depth(float[] c,float origin) throws Exception {
        NativeBridge.origin(origin,0);
        NativeBridge.render(0,W,H,c,5,6,0);
        NativeBridge.readbackFrame(frame);
        float[] z=new float[N];
        for(int i=0;i<N;++i) z[i]=frame.getFloat(4*(i+N));
        return z;
    }
    static double rms(float[] a,float[] b) {
        double total=0;
        for(int i=0;i<a.length;++i) total+=(a[i]-b[i])*(a[i]-b[i]);
        return Math.sqrt(total/a.length);
    }
    static float[] hull(int level,float origin,float age) {
        float[] c=camera(level,21.5f,16,origin);
        var history=new dev.spectralgi.api.HullTrack(4,age,.25f,1,
                11-origin,8, 12-origin,8, 13-origin,8, 14-origin,8,
                15-origin,8, 16-origin,8, 17-origin,8, 18-origin,8);
        return Environment.from(c).waves(true,0).whitecaps(1).hull(history).snapshot();
    }
    static void verifyHull(float[] flat) throws Exception {
        // Reuse the same clock, eye and number of live emitters. The
        // pressure path alone must invalidate the displaced mesh.
        float[] c=hull(1,0,0);
        float[] a=depth(c,0);
        float[] clean=depth(Environment.from(c).whitecaps(0).snapshot(),0);
        require(rms(a,clean)==0,"foam changed water geometry");
        float[] b=depth(hull(1,0,.25f),0);
        float[] paused=depth(hull(1,0,.25f),0);
        float[] rewind=depth(c,0);
        float[] shift=depth(hull(1,128,0),128);
        float[] fine=depth(hull(2,0,0),0);
        float[] disabled=depth(Environment.from(c).interactionWaves(false).snapshot(),0);
        float[] rest=depth(Environment.from(c).clearHull().snapshot(),0);
        System.out.printf(Locale.ROOT,"hull RMS %.7f motion %.7f refinement %.7f paused %.8f rewind %.8f rebase %.8f%n",
                rms(flat,a),rms(a,b),rms(a,fine),rms(paused,b),rms(rewind,a),rms(a,shift));
        require(rms(flat,a)>.005 && rms(a,b)>.005 && rms(a,fine)<.003,"pressure mesh");
        require(rms(paused,b)==0 && rms(rewind,a)<1.e-6 && rms(a,shift)<2.e-5,"stale hull");
        require(rms(flat,rest)==0 && rms(flat,disabled)==0,"hull switch");
    }
    static void probeKeel(boolean offline,boolean visible,float ox) {
        // One open water sheet and no enclosing walls. The upward ray
        // is the *only* medium vote. A cut-out in the sheet used to
        // misclassify every depth under the boat as air.
        float x=16.17f-ox,z=8.31f;
        for(float y:new float[]{3.12f,3.84f,4.41f}) {
            int material=offline?NativeBridge.offlineMediumAt(x,y,z):NativeBridge.liveMediumAt(x,y,z);
            int expected=y<4 && (!visible || y<3.75f)?3:0;
            require((material&255)==expected,"keel probe " + (offline?"offline":"live") +
                    " visible="+visible+" y="+y+" returned "+(material&255)+" expected "+expected);
        }
    }

    static void verifyCameraBelowKeel(boolean offline, float origin) {
        float[] c=camera(2,21.5f,16.17f,origin);
        // Probing needs the interface only. Avoid building the adaptive and
        // bidirectional kernels on a machine with a cold OptiX cache.
        var options=new java.util.Properties();
        options.setProperty("mode","MANUAL");
        float[] settings=dev.spectralgi.OfflineSettings.load(options).toNative(NativeBridge.PROBE_CAMERA);
        c[2]=8.31f;
        for(float y:new float[]{3.84f,3.12f,4.41f}) {
            int expected = y<3.75f ? 3 : 0;
            c[1]=y;
            c[19]=expected==3?0:1;
            if (offline) {
                NativeBridge.offlineBegin(8,8,settings,c,null,true);
            } else {
                NativeBridge.origin(origin,0);
                NativeBridge.renderAt(0,W,H,c,5,6,0,NativeBridge.PROBE_CAMERA);
            }
            int material=NativeBridge.frameMedium(offline);
            require((material&255)==expected,"wrong prepared frame at "+y+" medium="+material);
        }
    }

    // Use a distinctive, almost opaque display fade. Keep alpha below
    // one so the primary ray still reaches the emitter behind the fade.
    static void verifyFogSwitch(float origin) {
        float[] c = camera(2,21.5f,16.17f,origin);
        c[2] = 8.31f;
        NativeBridge.origin(origin,0);
        NativeBridge.terrainFog(0,.05f,false,1,0,1,.985f,0);
        try {
            for (float y : new float[]{3.84f,3.12f,3.84f}) {
                boolean wet = y < 3.75f;
                c[1] = y;
                c[19] = wet ? 0 : 1;
                NativeBridge.renderAt(0,W,H,c,13,6,0,NativeBridge.PROBE_CAMERA);
                require(((NativeBridge.frameMedium(false)&255)==3)==wet,"wrong fog test medium");
                NativeBridge.readback(frame);
                int count = 0;
                for (int j=H/2-8;j<H/2+8;j++) for (int i=W/2-8;i<W/2+8;i++) {
                    int pixel = frame.getInt(4*(j*W+i));
                    if ((pixel&255)>240 && (pixel>>>8&255)<15 && (pixel>>>16&255)>240) ++count;
                }
                System.out.printf(Locale.ROOT,"camera y %.2f water %b, terrain fog %d/256%n",y,wet,count);
                require(wet ? count<4 : count>252,"terrain fog disagrees with final camera medium");
            }
        } finally { NativeBridge.terrainFog(0,0,false,0,0,0,0,0); }
    }

    // A moving dry volume has no triangles. It excludes the interface
    // only in the oriented footprint and only on rays that see its owner.
    static void verifyExclusion(float[] flat) throws Exception {
        int live=SceneSnapshot.TRACED_KEY_Y,recorded=SceneSnapshot.ENTITY_KEY_Y;
        var m=bytes(100);
        var water=new WaterExclusion(new Vec3(16,4,8),new Vec3(1.2f,0,.9f),
                new Vec3(0,.25f,0),new Vec3(-.6f,0,.8f));
        water.put(m);
        NativeBridge.section(0,recorded,0,m.flip(),1);
        require(rms(flat,depth(0,21.5f,16,0))==0,"secondary-only boat changed primary rays");
        probeKeel(false,false,0);
        NativeBridge.remove(0,recorded,0);
        NativeBridge.section(0,live,0,m.rewind(),1);
        float[] a=depth(0,21.5f,16,0);
        int removed=0;
        for(int j=0;j<H;j++) for(int i=0;i<W;i++) {
            float z=a[j*W+i];
            if(z>5) removed++;
            // GL composition uses the nearest depth over 3x3 first
            // hits. Project that square onto each rotated half-edge.
            double x=i+.5-W*.5,y=j+.5-H*.5,pitch=2.*4*.8/H;
            boolean dry=(Math.abs(.8*x-.6*y)+1.4)*pitch<1.5 &&
                        (Math.abs(.6*x+.8*y)+1.4)*pitch<1;
            require(Math.abs(z-(dry?6:4))<1e-4,"wrong mask at "+i+","+j);
        }
        require(removed==682,"wrong dry area "+removed);
        probeKeel(false,true,0);
        for(int level:new int[]{0,1,2}) {
            float[] motion=depth(level,21.5f,16,0);
            float[] shifted=depth(level,21.5f,16,128);
            probeKeel(false,true,128);
            require(rms(motion,shifted)<.04,"exclusion lost on rebase");
            require(Math.abs(motion[N/2+W/2]-6)<1e-4,"displaced interior still wet");
        }
        verifyCameraBelowKeel(false,128);
        verifyFogSwitch(128);
        var moved=new WaterExclusion(new Vec3(20,4,8),water.u(),water.v(),water.w());
        moved.put(m.clear());
        NativeBridge.section(0,live,0,m.flip(),1);
        require(Math.abs(depth(0,21.5f,16,0)[N/2+W/2]-4)<1e-4,"stale exclusion");
        NativeBridge.remove(0,live,0);
        require(rms(flat,depth(0,21.5f,16,0))==0,"dry volume survived section deletion");
        if(Boolean.getBoolean("liveOnly")) return;
        water.put(m.clear());
        NativeBridge.offlineSection(0,recorded,0,m.flip(),1);
        probeKeel(true,true,0);
        verifyCameraBelowKeel(true,0);
        NativeBridge.offlineSection(0,recorded,0,bytes(0),0);
        // Cover the whole pool with an air box for an unambiguous CPU/GPU
        // comparison. The reference contains the same emitting floor.
        var pool=new WaterExclusion(new Vec3(16,4,8),new Vec3(16,0,0),new Vec3(0,.3f,0),new Vec3(0,0,8));
        pool.put(m.clear());
        double wet=green(0,false,-1);
        NativeBridge.offlineSection(0,recorded,0,m.flip(),1);
        for(int level:new int[]{0,2}) {
            double gpu=green(level,false,-1),cpu=green(level,true,-1);
            System.out.printf(Locale.ROOT,"dry footprint %d level %d, wet %.5f dry GPU %.5f CPU %.5f%n",removed,level,wet,gpu,cpu);
            require(gpu>1.4*wet && Math.abs(cpu/gpu-1)<.02,"missing Embree or OptiX mask");
            require(green(level,false,0)==green(level,false,1),"inside masked water");
        }
        NativeBridge.offlineSection(0,recorded,0,bytes(0),0);
        require(Math.abs(green(0,false,-1)-wet)<1e-5,"stale offline mask");
    }
    static double green(int level,boolean cpu,int atEye) {
        int samples=cpu?48:128;
        float[] c=Boolean.getBoolean("hull") && atEye==-1?hull(level,0,0):camera(level,21.5f,16,0);
        float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,0,.5f,0,1153,0,.001f,.75f,.3f,0,0,0};
        if(atEye!=-1) {
            c[0]=16.25f; c[2]=8.26f; c[1]=4.f;
            c[19]=atEye;
            settings[23]=atEye*3;
            samples=16;
        }
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        var film=bytes(16*N);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,samples);
            NativeBridge.offlineCpuStart(6);
            try {
                long end=System.nanoTime()+35_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<samples && System.nanoTime()<end) Thread.sleep(10);
            } catch(InterruptedException e) {
                throw new AssertionError(e);
            } finally {NativeBridge.offlineCpuStop();}
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            for(int i=0;i<samples;i+=16) NativeBridge.offlineRender(16,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        double g=0;
        for(int i=0;i<N;++i) {
            require(film.getFloat(16*i+12)==samples,"incomplete film");
            g+=film.getFloat(16*i+4)/samples;
        }
        return g/N;
    }
    // Compare the same optical paths after a long run of wave updates
    // and after a forced topology rebuild. Include a hole, a camera move,
    // frozen samples and a change of terrain on the same tick as the wave.
    static void waterBounds() throws Exception {
        for (int level : new int[]{1,2}) {
            int snapshots=18;
            float[][] sequence=new float[snapshots][];
            for (int i=0;i<snapshots;i++) {
                if (i%6==0) section(1,i==6);
                float t=35.f+i*.183f, x=15.6f+.03f*i;
                sequence[i]=depth(level,t,x,0);
                if (i%6==4) require(rms(sequence[i],depth(level,t,x,0))<1.e-6,"unstable paused frame");
                for (float z:sequence[i]) require(Float.isFinite(z) && z>3.88f && z<6.01f,"wave bounds "+z);
            }
            double worst=0;
            for (int i=snapshots-1;i>=0;i--) {
                depth(0,0,16,0);
                section(1,i>=6 && i<12);
                float[] rebuilt=depth(level,35.f+i*.183f,15.6f+.03f*i,0);
                worst=Math.max(worst,rms(sequence[i],rebuilt));
            }
            System.out.printf(Locale.ROOT,"level %d updated vs rebuilt max depth RMS %.8g%n",level,worst);
            require(worst<1.e-6,"stale wave bounds or instance descriptor");
        }
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            NativeBridge.reset(); NativeBridge.offlineReset();
            var atlas=bytes(4).putInt(0,-1);
            NativeBridge.atlas(1,1,atlas); NativeBridge.offlineAtlas(1,1,atlas);
            section(0,false); section(1,false);
            float[] flat=depth(0,21.5f,16,0);
            float[] a=depth(1,21.5f,16,0);
            float[] b=depth(1,22.25f,16,0);
            float[] paused=depth(1,22.25f,16,0);
            float[] rewind=depth(1,21.5f,16,0);
            float[] fine=depth(2,21.5f,16,0);
            float[] shift=depth(1,21.5f,16,128);
            float[] restored=depth(0,21.5f,16,0);
            double max=0,range=0;
            for(int i=0;i<N;i++) {
                max=Math.max(max,Math.abs(flat[i]-4));
                range=Math.max(range,Math.abs(a[i]-4));
            }
            System.out.printf(Locale.ROOT,"flat %.7f envelope %.6f rms displacement %.6f motion %.6f detail %.7f paused %.8f rewind %.8f restore %.8f shift %.7f%n",
                    max,range,rms(flat,a),rms(a,b),rms(a,fine),rms(paused,b),rms(rewind,a),rms(flat,restored),rms(a,shift));
            require(max<.0001 && range<.111 && rms(flat,a)>.008 && rms(a,b)>.008,"wrong water depth");
            require(rms(a,fine)>.00001 && rms(a,fine)<.003,"refinement unstable");
            require(rms(paused,b)==0 && rms(rewind,a)<1.e-6 && rms(flat,restored)==0 && rms(a,shift)<2.e-5,"non-repeatable");
            depth(1,21.5f,16,0);
            section(1,true);
            float[] hole=depth(1,21.5f,16,0);
            int removed=0;
            for(float v:hole) if(v>5) removed++;
            require(removed>150 && removed<2000,"lost edit "+removed);
            section(1,false);
            float[] fixed=depth(1,21.5f,16,0);
            require(rms(a,fixed)<1.e-6,"stale edited section");
            depth(1,21.5f,86,0);
            require(rms(a,depth(1,21.5f,16,0))<1.e-6,"stale window");
            waterBounds();
            if(Boolean.getBoolean("hull")) { verifyHull(flat); verifyExclusion(flat); }
            if(!Boolean.getBoolean("liveOnly")) for(int level:new int[]{0,1,2,0}) {
                double gpu=green(level,false,-1),cpu=green(level,true,-1);
                System.out.printf(Locale.ROOT,"level %d green gpu %.6f cpu %.6f%n",level,gpu,cpu);
                require(gpu>.03 && Math.abs(cpu/gpu-1)<.02,"CPU mismatch");
            }
            if(!Boolean.getBoolean("liveOnly")) {
                double fromAir=green(1,false,0),fromWater=green(1,false,1);
                System.out.printf(Locale.ROOT,"wave at camera, captured air %.7f water %.7f%n",fromAir,fromWater);
                require(fromAir>.02 && Math.abs(fromAir-fromWater)<.000001,"stale camera medium");
            }
            System.out.println("PASS water displacement, edit, rebase, replay and restoration");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
