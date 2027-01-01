package dev.spectralgi;

import java.nio.ByteBuffer;
import java.util.*;

/** Distance to the nearest four-block cell using a sprite. This small CPU
 * index lets a moving camera reclaim distant detail without rescanning
 * meshes or ever changing the pixels of a referenced slot. */
final class DetailPriority {
    private record Cells(int x,int y,int z,int[] ids,long[] masks) {}
    private final Map<Long,Cells> sections=new HashMap<>();
    private final long[] work;
    private final float[] distances;
    private int lastX,lastY,lastZ;
    private boolean dirty=true;
    private DetailView evaluated;

    DetailPriority(int count) {
        work=new long[count];
        distances=new float[count];
    }
    static int cell(ByteBuffer b,int p) {
        float midpoint=(b.getFloat(p)+b.getFloat(p+48))*.5f;
        return Math.max(0,Math.min(3,(int)(midpoint*.25f)));
    }
    void face(int id,ByteBuffer b,int p) {
        int i=cell(b,p) | cell(b,p+4)<<2 | cell(b,p+8)<<4;
        work[id]|=1L<<i;
    }
    void put(long k,int x,int y,int z,BitSet ids) {
        if(ids.isEmpty()) { remove(k); return; }
        int n=ids.cardinality();
        int[] names=new int[n];
        long[] masks=new long[n];
        int at=0;
        for(int i=ids.nextSetBit(0);i>=0;i=ids.nextSetBit(i+1)) {
            names[at]=i;
            masks[at++]=work[i];
            work[i]=0;
        }
        sections.put(k,new Cells(x,y,z,names,masks));
        dirty=true;
    }
    void remove(long k) { if(sections.remove(k)!=null) dirty=true; }
    void clear() { sections.clear(); dirty=true; }

    float[] distances(int x,int y,int z) { return distances(x,y,z,null); }

    float[] distances(int x,int y,int z,DetailView view) {
        if(!dirty && (x>>1)==(lastX>>1) && (y>>1)==(lastY>>1) && (z>>1)==(lastZ>>1)
                && (view==evaluated || (view!=null && view.near(evaluated)))) return distances;
        evaluated=view;
        lastX=x; lastY=y; lastZ=z;
        dirty=false;
        Arrays.fill(distances,Float.POSITIVE_INFINITY);
        for(var s:sections.values()) {
            double dx=16.*s.x+2-x, dy=16.*s.y+2-y, dz=16.*s.z+2-z;
            for(int j=0;j<s.ids.length;j++) {
                int id=s.ids[j];
                float best=distances[id];
                for(long m=s.masks[j];m!=0;m&=m-1) {
                    int c=Long.numberOfTrailingZeros(m);
                    double u=dx+4*(c&3),v=dy+4*((c>>2)&3),w=dz+4*(c>>4);
                    float d2=(float)(u*u+v*v+w*w);
                    if (d2<best) best=view==null ? d2 :
                            Math.min(best,view.score(d2,(float)u,(float)v,(float)w));
                }
                distances[id]=best;
            }
        }
        return distances;
    }
}
