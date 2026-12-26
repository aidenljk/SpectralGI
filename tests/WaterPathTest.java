package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/** A cyan dry bank beside water of a known depth, both behind a parallel pane. */
public final class WaterPathTest {
    private static final String SHADER = "spectralgi 1\npost=vec3(saturate(water_path),0,saturate(-water_path))";
    private static final int W=112, H=64, N=W*H;
    private static final int DRY=H/2*W+W/4, WET=H/2*W+3*W/4;

    private static void require(boolean ok,String text) { if(!ok) throw new AssertionError(text); }
    private static ByteBuffer bytes(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }
    private static void face(ByteBuffer q,float height,float right,boolean flip,int material) {
        for(int v=0;v<4;++v) {
            int i=flip?3-v:v;
            q.putFloat(i<2?-8:right).putFloat(height).putFloat(i==0||i==3?-8:8);
            q.putFloat(.5f).putFloat(.5f).putInt(0xffffee44);
        }
        q.putInt(material);
    }

    private static SceneSnapshot scene(boolean glass,boolean submerged) {
        var s=new SceneSnapshot();
        float[] c=s.camera;
        c[1]=submerged?-.25f:2;
        c[4]=-1; c[6]=1; c[11]=-1; c[12]=.16f; c[13]=(float)W/H;
        c[15]=c[18]=-1; c[17]=1; c[19]=submerged?1:0; c[23]=96; c[27]=c[29]=1;
        s.camera=GraphicsProgram.compile(SHADER).apply(Environment.from(c).snapshot());
        s.atlasW=s.atlasH=1;
        s.atlas=bytes(4).putInt(0,-1);
        var q=bytes(500);
        face(q,0,8,false,3);
        face(q,-1,8,false,0);
        if(!submerged) face(q,.5f,0,false,0);
        if(glass) {
            face(q,1,8,false,1);
            face(q,.875f,8,true,1);
        }
        s.sections.add(new SceneSnapshot.Section(0,0,0,q.position()/100,q.flip()));
        return s;
    }

    private static void upload(SceneSnapshot s,boolean offline) {
        var section=s.sections.get(0);
        if(offline) {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,s.atlas);
            NativeBridge.offlineSection(0,0,0,section.quads(),section.count());
        } else {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,s.atlas);
            NativeBridge.section(0,0,0,section.quads(),section.count());
        }
    }

    private static void check(float[] guide,boolean submerged,String label) {
        for(float v:guide) require(v>=0 && v<=64,"invalid segment");
        System.out.printf(Locale.ROOT,"%s submerged=%s bank %.5f pool %.5f%n",label,submerged,guide[DRY],guide[WET]);
        require(Math.abs(guide[WET]-(submerged?.75:1))<.04,"wrong length");
        require(submerged?Math.abs(guide[DRY]-.75)<.04:guide[DRY]==0,"dry bank");
    }

    private static void export(float[] camera,float[] guide) throws Exception {
        Path dir=Files.createTempDirectory("spectralgi-path-");
        Path path=dir.resolve("frame-00001-water-path.exr");
        try {
            ExrWriter.writeWaterPath(path,W,H,guide);
            FilmImage recorded=FilmImage.waterPath(path);
            require(Arrays.equals(guide,recorded.pixels()),"scalar EXR round trip");
            float[] rgb=new float[3*N];
            var frame=new FilmFrame(W,H,1,rgb,rgb,rgb,null,0,0,camera,null);
            float[] out=frame.develop(dir.resolve("frame-00001.aov"),new float[3*N*4],W*2,H*2,1,false);
            int wet=3*(4*WET-3*W/2), dry=3*(4*DRY-W/2);
            require(out[wet]>.6 && out[wet+2]==0 && out[dry]==0 && out[dry+2]==0,"guide replay");
            var film=new FilmImage(W,H,3,rgb);
            var image=film.develop(1,camera,false,recorded);
            require((image.getRGB(WET%W,H-1-WET/W)>>16&255)>120,"guided PNG");
            require(Arrays.equals(rgb,new float[3*N]),"changed linear source");
        } finally {
            Files.deleteIfExists(path);
            Files.delete(dir);
        }
    }

    private static void offline() throws Exception {
        SceneSnapshot s=scene(true,false);
        upload(s,true);
        float[] settings={3,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,0,.025f,.75f,.3f,0};
        NativeBridge.offlineBegin(4,4,settings,s.camera,null,true);
        require(WaterPath.capture(W,H,new float[32],null)==null,"unexpected allocation");
        float[] guide=WaterPath.capture(W,H,s.camera,null);
        check(guide,false,"offline");
        export(s.camera,guide);
    }

    private static void post() {
        var c=scene(false,false).camera;
        require(GraphicsProgram.embedded(c).readsWaterPath(),"missing requested input");
        float[] rgb=new float[6];
        NativeBridge.programPost(c,rgb,2,1);
        require(rgb[2]==1 && rgb[5]==1,"unrecorded guide sentinel");
        NativeBridge.programPostWater(c,rgb,2,1,new float[]{0,.875f});
        require(rgb[0]==0 && rgb[3]==.875f && rgb[2]==0,"CPU post guide");
        for(var bad:new float[][]{{0},{0,-1},{Float.NaN,0},{0,64.1f}}) {
            boolean rejected=false;
            try { NativeBridge.programPostWater(c,rgb,2,1,bad); }
            catch(RuntimeException expected) { rejected=true; }
            require(rejected,"invalid post plane accepted");
        }
    }

    private static void live(boolean rr) {
        var s=scene(true,false);
        upload(s,false);
        NativeBridge.look(0,0);
        int[] size=rr?NativeBridge.dlss(W,H,2):new int[]{W,H};
        require(size!=null,NativeBridge.dlssStatus());
        for(int flags:rr?new int[]{9}:new int[]{1,9,33}) {
            for(int i=0;i<3;i++) NativeBridge.render(0,size[0],size[1],s.camera,flags,4,0);
            if(rr) require(NativeBridge.dlssActive(),NativeBridge.dlssStatus());
            var pixels=bytes(4*N);
            NativeBridge.readback(pixels);
            int a=pixels.getInt(DRY*4), b=pixels.getInt(WET*4);
            System.out.printf("live flags=%d RR=%s bank %08x pool %08x%n",flags,rr,a,b);
            require((a&255)<5 && (b&255)>125 && ((b>>16)&255)<5,"live mask or output size");
        }
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            post();
            if(!Boolean.getBoolean("rr")) {
                offline();
                NativeBridge.offlineClose();
                for(boolean glass:new boolean[]{false,true}) for(boolean dive:new boolean[]{false,true}) {
                    SceneSnapshot s=scene(glass,dive);
                    try(var rays=RayScene.open(s)) {
                        check(WaterPath.capture(W,H,s.camera,rays),dive,"RayScene glass="+glass);
                    }
                }
            }
            live(Boolean.getBoolean("rr"));
            System.out.println("PASS spatial water path, dry bank, glass, replay, absent and invalid guides");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
