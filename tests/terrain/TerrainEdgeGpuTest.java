package dev.spectralgi;

import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/** A horizontal sightline along the surviving half of a landscape sector.
 * A black plate has no way to turn bright except by the boundary dissolve. */
public final class TerrainEdgeGpuTest {
    static final int W=32,H=18;
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    private static SceneSnapshot plate(int cx,int cz) {
        var s=new SceneSnapshot();
        s.originX=16.*cx;
        s.originZ=16.*cz;
        var c=s.camera;
        c[0]=8; c[1]=116; c[2]=8;
        c[5]=1; c[6]=-1; c[10]=1; c[12]=.001f; c[13]=(float)W/H; c[23]=768; c[27]=1;
        float[] range=new float[24];
        Arrays.fill(range,144);
        s.camera=Environment.from(c).sun(.8f,.6f,0,1,0).sky(true,2.2f).night(0,0)
                .landscape(range).aerialPerspective(false).snapshot();
        s.camera[52]=128;
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=bytes(4).putInt(0,-1);
        ByteBuffer q=bytes(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?0:16).putFloat(i==0||i==3?0:12)
                .putFloat(8).putFloat(.5f).putFloat(.5f).putInt(0xff000000);
        s.sections.add(new SceneSnapshot.Section(cx,7,cz+28,1,q.putInt(5|(1<<18)).flip()));
        return s;
    }

    static double read(SceneSnapshot s) {
        NativeBridge.terrainFog(96,128,false,.65f,.79f,.88f,1,0);
        for(int i=0;i<12;++i) NativeBridge.render(0,W,H,s.camera,9,4,0);
        var p=bytes(W*H*16);
        NativeBridge.readLinear(p);
        double sum=0;
        for(int i=0;i<W*H;++i) sum+=p.getFloat(16*i+4);
        return sum/(W*H);
    }

    static void check(int cx,int cz) {
        var s=plate(cx,cz);
        s.uploadRealtime();
        double fallback=read(s);
        TerrainEdge field=new TerrainEdge();
        // A gap at the first angular range does not share the hit's neighbourhood.
        field.update(cx,cz,40,(x,z) -> x!=cx+2 || z!=cz+10);
        NativeBridge.terrainEdge(field.x(),field.z(),field.side(),field.values());
        double opaque=read(s);
        field.update(cx,cz,40,(x,z) -> z<=cz+28);
        NativeBridge.terrainEdge(field.x(),field.z(),field.side(),field.values());
        double feather=read(s);
        s.uploadRealtime();
        double reset=read(s);
        System.out.printf(Locale.ROOT,"edge (%d,%d) fallback %.7g opaque %.7g feather %.7g reset %.7g%n",
                cx,cz,fallback,opaque,feather,reset);
        if(!(fallback>.001 && opaque<.001*fallback && feather>.5*fallback && feather<.95*fallback
                && Math.abs(reset/fallback-1)<.005)) throw new AssertionError("terrain support or reset");
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            check(0,0);
            check(-1800000,1500000);
            System.out.println("PASS streamed terrain, sector fallback and rebase");
        } finally {
            NativeBridge.terrainFog(0,0,false,0,0,0,0,0);
            NativeBridge.close();
        }
    }
}
