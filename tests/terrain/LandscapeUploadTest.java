package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Compare compact and ordinary uploads through the actual live GAS.
 * A real deck supplies parallel surfaces, vertices below zero, both
 * kinds of seam, all six normals and water at fractional height. */
public final class LandscapeUploadTest implements DistantMesh.Grid {
    private static final int W=192,H=144,FLAGS=1;
    private final DistantTile[] tiles=new DistantTile[16];
    private final HorizonTile fine=new HorizonTile(4,1);
    private static final int WATER=HorizonTile.WATER|0x32769e;
    private static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    private LandscapeUploadTest(int lift) {
        for(int z=0;z<4;++z) for(int x=0;x<4;++x) {
            var t=new HorizonTile(x,z);
            for(int v=0;v<16;++v) for(int u=0;u<16;++u) {
                if(z==1 || z==2) {
                    int y=12+z+lift+(u>>3);
                    t.overhang(u,v,-2,WATER,y,y+4,0x995122+x*48);
                } else t.put(u,v,-6+x+(u>>2),0x3c9241+x*37,0,HorizonTile.EMPTY,0);
                if(x==3 && z==1) fine.put(u,v,-4+(v&3),0x332211,0,HorizonTile.EMPTY,0);
            }
            tiles[x+4*z]=new DistantTile(x,z,true,t);
        }
    }
    public int level(int x,int z) { return x>=0 && z>=0 && x<4 && z<4 ? (x+z)%4 : -1; }
    public DistantTile tile(int x,int z) { return tiles[x+4*z]; }
    public HorizonTile fine(int x,int z) { return x==4 && z==1 ? fine : null; }

    private static void upload(boolean packed,ByteBuffer buffer,int lift) {
        int n=DistantMesh.write(buffer,new LandscapeUploadTest(lift),0,0,packed);
        if(n<=128 || buffer.remaining()!=n*(packed?16:100)) throw new AssertionError("bad mesh");
        if(packed) NativeBridge.landscape(0,0,buffer,n);
        else NativeBridge.section(0,SceneSnapshot.LANDSCAPE_KEY_Y,0,buffer,n);
        // The JNI caller owns this memory immediately after return.
        for(int i=0;i<buffer.remaining();i+=4) buffer.putInt(i,0);
    }

    private static ByteBuffer[] capture(boolean packed) throws Exception {
        var views=new ByteBuffer[4];
        NativeBridge.load();
        try {
            NativeBridge.reset();
            while(!NativeBridge.prepareLive(FLAGS,GraphicsProgram.EMPTY,true)) Thread.sleep(10);
            var mesh=DistantMesh.staging(packed);
            for(int i=0;i<views.length;++i) {
                if(i==3) {
                    if(packed) NativeBridge.landscape(0,0,null,0);
                    else NativeBridge.remove(0,SceneSnapshot.LANDSCAPE_KEY_Y,0);
                } else upload(packed,mesh,i==2?5:0);
                float[] c=new float[32];
                c[0]=32; c[1]=i==1?3:28; c[2]=-12;
                float slope=i==1?.13f:-.44f;
                c[5]=(float)(1/Math.sqrt(1+slope*slope)); c[4]=slope*c[5];
                c[6]=-1; c[10]=c[5]; c[11]=-c[4];
                c[12]=.63f; c[13]=(float)W/H; c[23]=192; c[27]=1;
                c=Environment.from(c).sun(.4f,.8f,-.4f,1,0).sky(true,2.2f).snapshot();
                NativeBridge.render(0,W,H,c,FLAGS,3,0);
                var frame=bytes(8*W*H);
                NativeBridge.readbackFrame(frame);
                views[i]=frame;
            }
        } finally { NativeBridge.close(); }
        return views;
    }

    public static void main(String[] args) throws Exception {
        var ordinary=capture(false);
        var packed=capture(true);
        int[] counts=new int[ordinary.length];
        for(int i=0;i<counts.length;++i) {
            int delta=ordinary[i].mismatch(packed[i]);
            if(delta>=0) throw new AssertionError("landscape view "+i+" first mismatch at byte "+delta);
            for(int p=4*W*H;p<8*W*H;p+=4) {
                float z=ordinary[i].getFloat(p);
                if(z>0 && z<100) ++counts[i];
            }
        }
        if(counts[0]<1000 || counts[1]<500 || counts[2]==counts[0] || counts[3]!=0)
            throw new AssertionError("missing deck, edit or removal "+Arrays.toString(counts));
        System.out.println("PASS landscape colour and depth, hits "+Arrays.toString(counts));
    }
}
