import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.TerrainCodec;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.Pigment;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.VertexNormals;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Random;

public final class VertexNormalsTest {
    static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    static void require(boolean valid) {
        if (!valid) throw new AssertionError();
    }
    static void invalid(Runnable op) {
        try { op.run(); throw new AssertionError(); }
        catch (IllegalArgumentException expected) {}
    }
    static void codec() {
        require(!VertexNormals.present(0) && !VertexNormals.present(4));
        int oak = Pigment.OAK.apply(4);
        require(Pigment.attached(VertexNormals.material(oak))==Pigment.OAK);
        require(VertexNormals.present(VertexNormals.material(oak)));
        invalid(()->VertexNormals.material(3));
        invalid(()->VertexNormals.material(5));
        invalid(()->VertexNormals.material(0x704));
        invalid(()->VertexNormals.material(MaterialTexture.withSheen(0,.3f)));
        invalid(()->MaterialTexture.withGrain(VertexNormals.material(0), MaterialTexture.GrainAxis.U,.6f));
        invalid(()->VertexNormals.pack(0,0,0));
        invalid(()->VertexNormals.pack(1,Double.NaN,1));
        invalid(()->VertexNormals.pack(1,1,Double.POSITIVE_INFINITY));
        require(VertexNormals.pack(1,0,0)==VertexNormals.pack(Double.MIN_VALUE,0,0));
        require(VertexNormals.pack(1,1,1)==VertexNormals.pack(Double.MAX_VALUE,Double.MAX_VALUE,Double.MAX_VALUE));
        Random random=new Random(4321);
        for (int i=0;i<100000;i++) {
            double x=random.nextGaussian(), y=random.nextGaussian(), z=random.nextGaussian();
            int code=VertexNormals.pack(x,y,z);
            require(code>>>30==3);
            int u=(code&1023)-511, v=(code>>>10&1023)-511, w=(code>>>20&1023)-511;
            double cosine=(x*u+y*v+z*w)/Math.sqrt((x*x+y*y+z*z)*(u*u+v*v+w*w));
            require(cosine>Math.cos(Math.toRadians(.1)));
        }
    }
    // A real block vertex stride. Put arbitrary bytes in both the prefix
    // and the byte following the signed normal. Neither belongs to XYZ.
    static ByteBuffer model(int offset) {
        var b=bytes(5+4*32).position(5);
        for(int j=0;j<4;j++) {
            int x=j<2?0:1,z=j==1 || j==2?1:0;
            b.putFloat(x+offset).putFloat(0).putFloat(z).putInt(0xffdddddd);
            b.putFloat((.75f*x+.125f)*.25f).putFloat(z).putInt(0xf000f0);
            b.put((byte)(x==0?-75:75)).put((byte)100).put((byte)0).put((byte)(j+123));
        }
        return b.flip().position(5);
    }
    static byte[] capture(ByteBuffer b,int material) {
        return TerrainCodec.vanilla(b,1,32,0,16,12,28,4,(u,v,d)->material);
    }
    static void flat(ByteBuffer b,int material) {
        var old=TerrainCodec.vanilla(b,1,32,0,16,12,4,(u,v,d)->material);
        require(java.util.Arrays.equals(old,capture(b,material)));
        require(b.position()==5 && b.limit()==5+4*32);
    }
    static void authored() {
        int oak=Pigment.OAK.apply(4);
        var b=model(0);
        var q=ByteBuffer.wrap(capture(b,oak)).order(ByteOrder.nativeOrder());
        require(q.getInt(96)==VertexNormals.material(oak));
        for(int i=0;i<4;i++) require(q.getInt(i*24+20)==VertexNormals.pack(i<2?-3:3,4,0));
        require(b.position()==5 && b.limit()==5+4*32);
        for(int m:new int[]{1,2,3,5,6,9,0x704,MaterialTexture.withSheen(0,.5f)}) flat(b,m);
        for(int i=0;i<4;i++) {
            int p=5+32*i;
            flat(model(0).putInt(p+12,0xff77ee33),0); // biome tint
            flat(model(0).putInt(p+12,0x7fdddddd),4); // vertex alpha
            flat(model(0).putInt(p+28,0),0);         // missing normal
            flat(model(0).put(p+29,(byte)-60),0);    // inward corner
            var copy=model(0);
            for(int j=0;j<3;j++) copy.putFloat(p+4*j,copy.getFloat(5+32*((i+1)%4)+4*j));
            flat(copy,0);
        }
        var hard=model(0);
        for(int i=0;i<4;i++) hard.put(5+32*i+28,(byte)0);
        flat(hard,0);
        invalid(()->TerrainCodec.vanilla(b,1,32,0,16,12,30,4,(u,v,d)->0));
    }

    static void geometry() throws Exception {
        var scene=new SceneSnapshot();
        scene.width=192; scene.height=128; scene.exposure=1;
        scene.camera[1]=2; scene.camera[4]=-1; scene.camera[6]=1; scene.camera[11]=-1;
        scene.camera[12]=.5f; scene.camera[13]=1.5f; scene.camera[15]=scene.camera[17]=1;
        scene.camera[18]=-1; scene.camera[23]=60; scene.camera[27]=1;
        scene.pbrW=scene.atlasW=4;
        scene.pbrH=scene.atlasH=scene.atlasUvRows=1;
        scene.atlas=bytes(16); scene.spec=bytes(16); scene.normal=bytes(16);
        for(int i=0;i<4;i++) {
            scene.atlas.putInt(4*i, i==3 ? 0 : 0xff905050);
            scene.spec.putInt(4*i,0x00000a1a);
            scene.normal.putInt(4*i,0xffff8000 | (i==1?191:i==2?255:128));
        }
        var faces=bytes(800);
        var rays=new RayBatch(32);
        for(int i=0;i<8;i++) {
            int column=i==4?1:i==5?2:i==6?3:0;
            for(int j=0;j<4;j++) {
                int x=j<2?0:1, z=j==1 || j==2?1:0;
                int data=switch(i) {
                    case 0 -> -1;
                    case 3 -> VertexNormals.pack(0,-1,0);
                    case 4,5 -> VertexNormals.pack(.6,.8,0);
                    case 7 -> VertexNormals.pack(1,0,0);
                    default -> VertexNormals.pack(x==0?-.6:.6,.8,0);
                };
                faces.putFloat(x+i).putFloat(0).putFloat(z)
                        .putFloat((column+.75f*x+.125f)*.25f).putFloat(z).putInt(data);
            }
            faces.putInt(i==0?0:VertexNormals.material(i==2 || i==6?4:0));
            if(i==1 || i==2) {
                byte[] decoded=capture(model(i),i==1?0:4);
                for(int k=0;k<100;k++) require(decoded[k]==faces.get(i*100+k));
                faces.put(i*100,decoded);
            }
            for(int j=0;j<4;j++)
                rays.intersect(new Vec3(i+.25f+.5f*(j&1),.5f,(j&2)==0?.88f:.12f),
                        new Vec3(0,-1,0),554,0,RayBatch.LOOK);
        }
        scene.sections.add(new SceneSnapshot.Section(0,0,0,8,faces.flip()));
        Path file=Path.of("corners.sgscene");
        scene.save(file);
        try(var world=RayScene.open(SceneSnapshot.load(file))) {
            world.trace(rays);
            for(int j=0;j<rays.size();j++) {
                int i=j/4;
                var h=rays.get(j);
                if (i==6) {
                    require(h.event()!=RayBatch.Event.SURFACE);
                    continue;
                }
                require(h.event()==RayBatch.Event.SURFACE && h.quad()==i);
                require(h.geometricNormal().y()==1);
                require(h.albedo().equals(rays.get(0).albedo()));
                Vec3 correct=switch(i) {
                    case 1,2 -> new Vec3((j&1)==0?-.3f:.3f,.8f,0).unit();
                    case 4 -> new Vec3(.6f*.867f+.8f*.498f,.8f*.867f-.6f*.498f,.00392f).unit();
                    case 5 -> new Vec3(.6f,.8f,0);
                    default -> new Vec3(0,1,0);
                };
                if(!(h.shadingNormal().dot(correct)>=.99999f))
                    throw new AssertionError("face "+i+" got "+h.shadingNormal()+", expected "+correct);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        codec();
        authored();
        geometry();
        System.out.println("PASS vertex normals, quantization, two triangles, shading, cutouts and tangent space");
    }
}
