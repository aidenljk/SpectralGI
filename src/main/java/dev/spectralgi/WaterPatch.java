package dev.spectralgi;

import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.WaterExclusion;
import java.util.List;

/** Decode a cuboid from the game's untextured water mask layer.
 * Derive the dimensions and pose from the dispatched model, including
 * rocking, damage animation and the entity's interpolated position. */
final class WaterPatch {
    private WaterPatch() {}

    private static Vec3 point(float[] v) { return new Vec3(v[0],v[1],v[2]); }
    private static Vec3 delta(Vec3 p, Vec3 q) { return new Vec3(p.x()-q.x(),p.y()-q.y(),p.z()-q.z()); }
    private static Vec3 scale(Vec3 p, float k) { return new Vec3(p.x()*k,p.y()*k,p.z()*k); }

    static WaterExclusion box(List<float[]> layer, int start) {
        double x=0,y=0,z=0;
        for (int i=0;i<24;i++) {
            float[] v=layer.get(start+i);
            x+=v[0]; y+=v[1]; z+=v[2];
        }
        Vec3 c=new Vec3((float)(x/24),(float)(y/24),(float)(z/24));
        Vec3 a=point(layer.get(start));
        Vec3 u=scale(delta(point(layer.get(start+1)),a),.5f);
        Vec3 v=scale(delta(point(layer.get(start+3)),a),.5f);
        Vec3 w=delta(delta(delta(c,a),u),v);
        Vec3[] axes={u,v,w};
        // A custom water layer may contain unrelated quads. All six
        // faces must meet at the eight corners of the same closed box.
        int[] seen=new int[8];
        for (int i=0;i<24;i++) {
            Vec3 d=delta(point(layer.get(start+i)),c);
            int id=0;
            for (int j=0;j<3;j++) {
                Vec3 e=axes[j];
                float dot=d.dot(e),length2=e.dot(e);
                if (!(length2>0 && Math.abs(Math.abs(dot)-length2)<.003f*length2)) return null;
                if (dot>0) id |= 1<<j;
            }
            if (++seen[id]>3) return null;
        }
        // The game's mask is near the gunwale, above the waterline.
        // Span the freeboard and a 0.11 m wave trough. Leave the exact
        // horizontal footprint and the rotation of the hull intact.
        for (int i=0;i<3;i++) {
            Vec3 e=axes[i];
            if (e.y()*e.y()>.5f*e.dot(e)) axes[i]=scale(e,1+.32f/(float)Math.sqrt(e.dot(e)));
        }
        try { return new WaterExclusion(c,axes[0],axes[1],axes[2]); }
        catch (IllegalArgumentException malformed) { return null; }
    }

    static void collect(List<float[]> layer,List<float[]> quads,List<Integer> materials) {
        if (layer.size()%24!=0) return;
        for (int i=0;i<layer.size();i+=24) {
            var box=box(layer,i);
            if (box==null) continue;
            float[] flat=new float[36];
            for (int k=0;k<4;k++) {
                Vec3 v=box.point(k);
                flat[9*k]=v.x(); flat[9*k+1]=v.y(); flat[9*k+2]=v.z();
                for (int j=5;j<9;j++) flat[9*k+j]=1;
            }
            quads.add(flat);
            materials.add(WaterExclusion.TAG);
        }
    }
}
