package dev.spectralgi;

import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.WaterExclusion;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Random;

/** A headless substitute for the untextured cuboids dispatched by the game.
 * Vary face order, starting corner, yaw, roll, position and dimensions. */
public final class WaterPatchTest {
    static void check(boolean value) {
        if(!value) throw new AssertionError("unexpected exclusion");
    }

    static ArrayList<float[]> cube(Random rng) {
        double a=rng.nextDouble()*Math.PI*2, b=rng.nextDouble()*.4-.2;
        double x0=rng.nextDouble()*80-40,y0=rng.nextDouble()*2,z0=rng.nextDouble()*80-40;
        double r=.8+rng.nextDouble(),s=.06+rng.nextDouble()*.14,t=.4+rng.nextDouble()*.3;
        float[][] corner=new float[8][];
        for(int i=0;i<8;i++) {
            double x=(i&1)>0?r:-r,y=(i&2)>0?s:-s,z=(i&4)>0?t:-t;
            double u=Math.cos(b)*x-Math.sin(b)*y;
            corner[i]=new float[]{(float)(x0+u*Math.cos(a)+z*Math.sin(a)),
                    (float)(y0+Math.sin(b)*x+Math.cos(b)*y),
                    (float)(z0+z*Math.cos(a)-u*Math.sin(a))};
        }
        ArrayList<float[]> layer=new ArrayList<>();
        int offset=rng.nextInt(6);
        for(int j=0;j<6;j++) {
            int face=(j+offset)%6,axis=face/2;
            int p=(rng.nextInt(8)&~(1<<axis))|((face%2)<<axis);
            int u=1<<((axis+1)%3),v=1<<((axis+2)%3);
            for(int k:new int[]{p,p^u,p^u^v,p^v}) layer.add(corner[k].clone());
        }
        return layer;
    }

    public static void main(String[] args) {
        var rng=new Random(95846);
        var bytes=ByteBuffer.allocate(100).order(ByteOrder.nativeOrder());
        for(int trial=0;trial<4096;trial++) {
            var layer=cube(rng);
            var box=WaterPatch.box(layer,0);
            check(box!=null);
            box.put(bytes.clear());
            check(bytes.position()==100 && bytes.getInt(96)==WaterExclusion.TAG);
            int up=0;
            for(Vec3 v:new Vec3[]{box.u(),box.v(),box.w()}) {
                if(Math.abs(v.unit().y())>.707f) {
                    up++;
                    check(Math.sqrt(v.dot(v))>.37 && Math.sqrt(v.dot(v))<.53);
                }
            }
            check(up==1);
            if(trial==0) {
                var joined=new ArrayList<>(layer);
                joined.addAll(cube(rng));
                var qs=new ArrayList<float[]>();
                var ms=new ArrayList<Integer>();
                WaterPatch.collect(joined,qs,ms);
                check(qs.size()==2 && ms.get(1)==WaterExclusion.TAG);
                joined.remove(0);
                WaterPatch.collect(joined,qs,ms);
                check(qs.size()==2);
            }
            layer.get(18)[1]+=.5f;
            check(WaterPatch.box(layer,0)==null);
        }
        var x=new Vec3(1,0,0);
        var y=new Vec3(0,1,0);
        var z=new Vec3(0,0,1);
        for(Vec3 edge:new Vec3[]{new Vec3(0,0,0),x,new Vec3(0,0,40),new Vec3(Float.NaN,0,1)}) {
            try { new WaterExclusion(z,x,y,edge); throw new AssertionError("accepted invalid mask"); }
            catch(IllegalArgumentException expected) { /* rejected */ }
        }
        System.out.println("PASS 4096 animated water masks, malformed models, metadata and multiple vessels");
    }
}
