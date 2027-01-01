import dev.spectralgi.TerrainCodec;
import dev.spectralgi.SceneSnapshot;
import java.nio.*;
import java.nio.file.Path;
import java.util.*;

/** Equivalence of standard per-vertex input and Sodium's compact 20-byte layout. */
public final class TerrainCodecTest {
    static ByteBuffer mem(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String msg) { if(!ok)throw new AssertionError(msg); }
    static void vertex(ByteBuffer vanilla,ByteBuffer compact,int x,int y,int z,int u,int v,int color) {
        int[] pos={x,y,z};
        int[] words=new int[2];
        for(int axis=0;axis<3;++axis) {
            vanilla.putFloat(pos[axis]/32768f);
            for(int part=0;part<2;++part)
                words[part]|=((pos[axis]+262144)>>(10*part)&1023)<<(10*axis);
        }
        vanilla.putInt(color).putFloat(u/32768f).putFloat(v/32768f).putLong(0);
        compact.putInt(words[1]).putInt(words[0]).putInt(color);
        compact.putShort((short)(u<16384?u+1:u-1+32768)).putShort((short)(v<16384?v+1:v-1+32768)).putInt(456);
    }
    static void colors() {
        ByteBuffer packet=mem(8+8*TerrainCodec.QUAD_BYTES).position(8);
        // Coincident water front/back with the same raster colour. The old
        // reconstruction divided the back by 0.5. Include a sloped surface,
        // vertical sides and an ordinary face on an integer plane.
        float[][] top={{2,5.87f,7},{2,5.87f,8},{3,5.87f,8},{3,5.87f,7}};
        for(int q=0;q<8;q++) {
            for(int k=0;k<4;k++) {
                int i=(q&1)==1?3-k:k;
                float[] v=top[i];
                if(q<4) packet.putFloat(v[0]).putFloat(v[1]+(q>=2&&i<2?.09f:0)).putFloat(v[2]);
                else if(q<6) packet.putFloat(2.999f).putFloat(v[0]+3).putFloat(v[2]);
                else packet.putFloat(v[0]).putFloat(6).putFloat(v[2]);
                packet.putLong(0).putInt(0x9be4763f);
            }
            packet.putInt(q<6?0x7eecff03:q==6?0x4a000104:0x9105);
        }
        int[] calls={0};
        packet.flip().position(8);
        TerrainCodec.restoreTints(packet,(x,y,z,fluid)->{
            check(x==2 && z==7 && y==5,"wrong owner "+x+" "+y+" "+z);
            calls[0]++;
            return fluid?0x3f76e4:0x8eb971;
        });
        check(calls[0]==7 && packet.position()==8,"unrelated tint or position changed");
        for(int q=0;q<8;q++) {
            int at=8+100*q;
            check(packet.getInt(at+96)==(q<6?0x3f76e403:q==6?0x4a000104:0x9105),"overwrote material");
            for(int i=0;i<4;i++)
                check(packet.getInt(at+24*i+20)==(q==6?0x9b71b98e:0x9be4763f),"albedo or alpha");
        }
        TerrainCodec.restoreTints(packet,(x,y,z,fluid)->-1);
        check(packet.getInt(104)==0x3f76e403,"unknown biome override");
        try {
            TerrainCodec.restoreTints(packet.duplicate().position(9),(x,y,z,w)->0);
            throw new AssertionError("partial tint record");
        } catch(IllegalArgumentException expected) {}
        System.out.println("PASS signed faces, slope, biome tint, water media and alpha");
    }

    static void leafPanels() {
        int id=dev.spectralgi.api.LeafOptics.OAK.apply(0x4a000104);
        int[][] unit={{0,0,0},{0,0,1},{1,0,1},{1,0,0}};
        for (int shape=0;shape<6;shape++) for(int turn=0;turn<4;turn++) for(int side:new int[]{1,-1}) {
            ByteBuffer a=mem(128),b=mem(80);
            for(int k=0;k<4;k++) {
                int[] p=unit[(turn+side*k)&3];
                int x=p[0]*32768,y=0,z=p[2]*32768;
                if(shape==1) y=x/4;
                if(shape==2) x/=2;
                if(shape==3) y=8192;
                if(shape==4) y=z/4-x/8;
                if(shape==5) { y=x; x=0; }
                vertex(a,b,x,y,z,p[0]*1024,p[2]*1024,-1);
            }
            int expected=shape==0 || shape==5?id:id|512;
            TerrainCodec.Atlas lookup=(u,v,fallback)->id;
            byte[] vanilla=TerrainCodec.vanilla(a.flip(),1,32,0,16,12,4,lookup);
            byte[] sodium=TerrainCodec.compact(b.flip(),4,lookup);
            check(Arrays.equals(vanilla,sodium),"inconsistent leaf flags");
            int m=ByteBuffer.wrap(vanilla).order(ByteOrder.nativeOrder()).getInt(96);
            check(m==expected && dev.spectralgi.api.LeafOptics.attached(m|1024)==dev.spectralgi.api.LeafOptics.OAK,
                    "leaf geometry or optical identity lost");
            check(dev.spectralgi.api.LeafOptics.NONE.apply(m|1024)==((expected & 0xff00ffff)|1024),
                    "clearing the profile changed geometry");
        }
        System.out.println("PASS transformed foliage, both windings, both terrain layouts");
    }

    static void codec() {
        Random random=new Random(712);
        int n=3333;
        ByteBuffer base=mem(4+n*128).putInt(0), compressed=mem(4+n*80).putInt(0);
        for(int q=0;q<n;q++) for(int i=0;i<4;i++)
            vertex(base,compressed,random.nextInt(-8192,530000),random.nextInt(0,524289),random.nextInt(-2048,526336),
                    q==0?0:random.nextInt(32769),q==1?32768:random.nextInt(32769),random.nextInt());
        base.flip().position(4);compressed.flip().position(4);
        var lookup=(TerrainCodec.Atlas)(u,v,d)->u<.5f?3:d;
        var vanilla=TerrainCodec.vanilla(base,n,32,0,16,12,4,lookup);
        var sodium=TerrainCodec.compact(compressed,4,lookup);
        check(Arrays.equals(vanilla,sodium),"compact mismatch "+Arrays.mismatch(vanilla,sodium));
        check(base.position()==4 && compressed.position()==4,"read disturbed upload");
        try {
            TerrainCodec.compact(mem(81),4,lookup);
            throw new AssertionError("accepted truncated data");
        } catch (IllegalArgumentException ok) {}
        System.out.println("PASS "+n+" compact quads match byte for byte");
    }
    static int inspect(Path p,boolean lantern) throws Exception {
        var scene=SceneSnapshot.load(p);
        int lights=0,water=0,opaque=0,quads=0;
        for(var sec:scene.sections) {
            if(Math.abs(sec.y())>=4096) continue;
            var b=sec.quads().duplicate().order(ByteOrder.nativeOrder());
            for(int i=0;i<sec.count();i++) {
                int start=i*100;
                int kind=b.getInt(start+96)&255;
                if(kind==0) opaque++;
                if(kind==3) water++;
                for(int j=0;j<4;++j) {
                    float u=b.getFloat(start+24*j+12),v=b.getFloat(start+24*j+16);
                    check(u>=-.001 && u<=1.001 && v>=-.001 && v<=1.001,"invalid UV");
                }
                if(kind==5 && sec.x()==(1065>>4) && sec.z()==(824>>4)) {
                    double x=sec.x()*16,y=sec.y()*16,z=sec.z()*16;
                    for(int j=0;j<4;++j) {
                        x+=b.getFloat(start+24*j)*.25; y+=b.getFloat(start+24*j+4)*.25; z+=b.getFloat(start+24*j+8)*.25;
                    }
                    if(x>=1065 && x<=1066 && y>=62 && y<=65 && z>=824 && z<=825) lights++;
                }
                quads++;
            }
        }
        System.out.printf("%s %d quads %d water %d lamp faces%n",p.getFileName(),quads,water,lights);
        check(water>100 && opaque>10000 && quads>50000,"incomplete geometry");
        check(lantern?lights>=10:lights==0,"stale or missing lamp");
        return quads;
    }
    public static void main(String[] args) throws Exception {
        leafPanels();
        codec();
        colors();
        for(String dir:args) {
            Path p=Path.of(dir);
            int a=inspect(p.resolve("lake.sgscene"),false);
            inspect(p.resolve("water.sgscene"),false);
            inspect(p.resolve("emitter.sgscene"),true);
            inspect(p.resolve("gone.sgscene"),false);
            int b=inspect(p.resolve("return.sgscene"),false);
            check(Math.abs(a-b)<a/10,"missing chunks after move");
            System.out.println("PASS updates in "+dir);
        }
    }
}
