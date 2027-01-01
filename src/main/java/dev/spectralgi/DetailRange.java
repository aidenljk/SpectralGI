package dev.spectralgi;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Screen-space selection for an oversubscribed block atlas. Bind a whole
 * section if any part of it is close enough to resolve a 128 px block face.
 * The camera can cross a boundary without dropping a slot every other frame. */
final class DetailRange {
    private record Region(int x,int y,int z,boolean active) {}
    private final Map<Long,Region> regions=new HashMap<>();
    private int eyeX,eyeY,eyeZ,radius;

    // Focal length in display pixels is height * |projection[1][1]| / 2.
    // Double the nominal range for oblique views and the edge of a wide lens.
    // Quantize the limit so a smooth zoom doesn't continuously invalidate it.
    static int distance(int setting,int lines,float projection) {
        if(setting>=0) return setting;
        if(lines<=0 || !Float.isFinite(projection) || projection==0) return 0;
        double blocks=lines*(double)Math.abs(projection)/128;
        return 8*Math.clamp((long)Math.ceil(blocks/8),4,64);
    }

    private static double gap(int section,int eye) {
        double d=section*16.0-eye;
        return Math.max(0,Math.max(d,-d-16));
    }
    private boolean within(int x,int y,int z,boolean wasActive) {
        if(radius==0) return true;
        double u=gap(x,eyeX),v=gap(y,eyeY),w=gap(z,eyeZ);
        double reach=radius+(wasActive?12:0);
        return u*u+v*v+w*w<=reach*reach;
    }
    void move(int x,int y,int z,int reach,Set<Long> dirty) {
        if(x==eyeX && y==eyeY && z==eyeZ && radius==reach) return;
        eyeX=x; eyeY=y; eyeZ=z; radius=reach;
        for(var pair:regions.entrySet()) {
            var s=pair.getValue();
            if(s.active!=within(s.x,s.y,s.z,s.active)) dirty.add(pair.getKey());
        }
    }
    boolean active(long key,int x,int y,int z) {
        var old=regions.get(key);
        return within(x,y,z,old!=null && old.active);
    }
    // Record the actual submitted state. Publishing an intention here would
    // let a tile be reused while queued sections still refer to its old UVs.
    void bind(long key,int x,int y,int z,boolean active) {
        var old=regions.get(key);
        if(old==null || old.active!=active || old.x!=x || old.y!=y || old.z!=z)
            regions.put(key,new Region(x,y,z,active));
    }
    void clear() { regions.clear(); }
    void remove(long key) { regions.remove(key); }
}
