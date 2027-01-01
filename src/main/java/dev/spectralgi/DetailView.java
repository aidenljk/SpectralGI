package dev.spectralgi;

/**
 * Soft view preference for the bounded detail pool. Estimates distance to
 * the sides of a rectangular perspective frustum, in world units. Never
 * culls a cell. An off-screen surface may still be visible in a reflection.
 */
final class DetailView {
    private final float fx,fy,fz,ux,uy,uz,rx,ry,rz;
    private final float horizontal,vertical,nx,ny;

    private DetailView(float fx,float fy,float fz,float ux,float uy,float uz,
                       float rx,float ry,float rz,float horizontal,float vertical) {
        this.fx=fx; this.fy=fy; this.fz=fz;
        this.ux=ux; this.uy=uy; this.uz=uz;
        this.rx=rx; this.ry=ry; this.rz=rz;
        this.horizontal=horizontal; this.vertical=vertical;
        nx=1/(float)Math.hypot(1,horizontal);
        ny=1/(float)Math.hypot(1,vertical);
    }

    static DetailView from(float[] camera) {
        if (camera == null || camera.length < 14) return null;
        return of(camera[3],camera[4],camera[5],camera[9],camera[10],camera[11],
                camera[12]*camera[13],camera[12]);
    }

    static DetailView of(float x,float y,float z,float ux,float uy,float uz,float tanX,float tanY) {
        if (!(tanX>0 && tanY>0) || !Float.isFinite(tanX+tanY)) return null;
        float len=(float)Math.sqrt(x*x+y*y+z*z);
        if (!(len>1e-6f) || !Float.isFinite(len)) return null;
        x/=len; y/=len; z/=len;
        float rx=y*uz-z*uy, ry=z*ux-x*uz, rz=x*uy-y*ux;
        len=(float)Math.sqrt(rx*rx+ry*ry+rz*rz);
        if (!(len>1e-6f) || !Float.isFinite(len)) return null;
        rx/=len; ry/=len; rz/=len;
        return new DetailView(x,y,z,ry*z-rz*y,rz*x-rx*z,rx*y-ry*x,rx,ry,rz,tanX,tanY);
    }

    // A short turn or a changing sprint FOV should not rescan every
    // occupied cell. Compare against the last *evaluated* frame.
    boolean near(DetailView other) {
        if (other == null) return false;
        float limit=Math.clamp(.16f*Math.min(horizontal,vertical),.005f,.08f);
        float dot=1-.5f*limit*limit;
        return fx*other.fx+fy*other.fy+fz*other.fz>=dot
            && ux*other.ux+uy*other.uy+uz*other.uz>=dot
            && Math.abs(horizontal-other.horizontal)<=.06f*horizontal
            && Math.abs(vertical-other.vertical)<=.06f*vertical;
    }

    float score(float d2,float x,float y,float z) {
        float depth=fx*x+fy*y+fz*z;
        float u=Math.abs(rx*x+ry*y+rz*z);
        float v=Math.abs(ux*x+uy*y+uz*z);
        float outside=Math.max(-depth,Math.max((u-horizontal*depth)*nx,(v-vertical*depth)*ny));
        // Penalty starts softly. A grazing cell and small head motion
        // keep their detail. Directly behind, at most triple the distance.
        float gap=Math.max(0,outside-1);
        return d2+8*gap*gap;
    }
}
