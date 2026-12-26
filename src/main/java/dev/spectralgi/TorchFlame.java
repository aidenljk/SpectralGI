package dev.spectralgi;

import java.nio.ByteBuffer;

/** Closed, faceted flame on the stock torch. Layers rise vertically even on
 * wall-mounted torches. Keep the four atlas colours and the integrated
 * radiance of each, without any special case in the ray or light sampler. */
final class TorchFlame {
    private TorchFlame() {}
    static final int HEAD_QUADS = 17;
    private static final float PIXEL = 1f / 16;

    // Radius, height and offset in sprite pixels. The slope breaks the
    // horizontal seam between the bright core and the coloured mantle.
    private record Ring(float radius, float y, float u, float v, float du, float dv, float gain) {}
    private static final Ring[] PROFILE = {
        new Ring(1.16f, 1.29f, .04f, -.02f, .08f, -.04f, 1),
        new Ring(1.09f, 2.12f, .02f, -.015f, .05f, .02f, 1.74f),
        new Ring(.39f, 3.03f, -.225f, -.20f, .17f, -.02f, 1.17f),
        new Ring(.095f, 3.98f, .135f, .06f, 0, 0, .32f)
    };

    private record Point(float x, float y, float z) {
        Point plus(Point a) { return new Point(x+a.x, y+a.y, z+a.z); }
        Point minus(Point a) { return new Point(x-a.x, y-a.y, z-a.z); }
        Point times(float a) { return new Point(x*a, y*a, z*a); }
        Point cross(Point a) { return new Point(y*a.z-z*a.y, z*a.x-x*a.z, x*a.y-y*a.x); }
        float length() { return (float)Math.sqrt(x*x+y*y+z*z); }
        Point unit() { return times(1/length()); }
        Point horizontal() { return new Point(x, 0, z).unit(); }
    }

    private static Point point(ByteBuffer src, int at) {
        return new Point(src.getFloat(at), src.getFloat(at+4), src.getFloat(at+8));
    }
    private static void vertex(ByteBuffer out, Point p, float u, float v, int rgba) {
        out.putFloat(p.x).putFloat(p.y).putFloat(p.z).putFloat(u).putFloat(v).putInt(rgba);
    }

    // The lower half of the 16x16 sprite holds the handle. Cut in
    // texture space so swaps, rotations and reversed windings survive.
    static void handle(ByteBuffer src, int at, ByteBuffer dst) {
        float bottom = Math.max(src.getFloat(at+16), src.getFloat(at+64));
        for (int i=at; i<at+96; i+=24) {
            float v = src.getFloat(i+16);
            if (v == bottom) {
                dst.putLong(src.getLong(i)).putLong(src.getLong(i+8)).putLong(src.getLong(i+16));
            } else {
                float u = src.getFloat(i+12);
                int j = at + ((i-at+24) % 96);
                if (src.getFloat(j+12) != u) j = at + ((i-at+72) % 96);
                vertex(dst, point(src,i).plus(point(src,j)).times(.5f), u, (v+bottom)*.5f, src.getInt(i+20));
            }
        }
        dst.putInt(src.getInt(at+96));
    }

    private static final class Face {
        final Point a,b,c,d;
        final float gain, area, split;
        int code;

        Face(Point a, Point b, Point c, Point d, float gain) {
            this.a=a; this.b=b; this.c=c; this.d=d; this.gain=gain;
            Point diagonal = c.minus(a);
            float p = b.minus(a).cross(diagonal).length();
            float q = diagonal.cross(d.minus(a)).length();
            area = .5f*(p+q);
            // For U = (0,1,1,0) the two triangles cover fractions s^2
            // and 2s-s^2 to the left of s. Invert their combined CDF
            // so exactly half the physical area samples each texel.
            split = (p+q) / (2*(q+(float)Math.sqrt(.5f*(p*p+q*q))));
        }

        void write(ByteBuffer dst, float mid, float span, float v, float dv, int colour, int material) {
            float lo = mid-span*split, hi = mid+span*(1-split);
            vertex(dst,a,lo,v+dv,colour);
            vertex(dst,b,hi,v+dv,colour);
            vertex(dst,c,hi,v-dv,colour);
            vertex(dst,d,lo,v-dv,colour);
            dst.putInt((material & ~0xff00) | (code<<8));
        }
    }

    // The legacy five 2x2 faces contributed 10 square texels per row.
    // Fit the existing quarter-unit material encoding using actual
    // triangle areas. Absorb the rounding residue on a pair of faces.
    private static void balance(Face[] faces, int from, int end, float target) {
        float mass = 0;
        for (int i=from; i<end; i++) mass += faces[i].area * faces[i].gain;
        float residual = target;
        for (int i=from; i<end; i++) {
            Face f = faces[i];
            f.code = Math.clamp(Math.round(target * f.gain / mass), 1, 255);
            residual -= f.code * f.area;
        }
        int ai=from, bi=from, ad=0, bd=0;
        float best = Math.abs(residual);
        for (int i=from; i<end; i++) {
            for (int j=i+1; j<end; j++) {
                Face a=faces[i], b=faces[j];
                for (int x=-2; x<=2; x++) {
                    float left = residual-x*a.area;
                    int y = Math.clamp(Math.round(left/b.area), -2, 2);
                    float err = Math.abs(left-y*b.area);
                    if (err < best && a.code+x>=1 && a.code+x<=255 && b.code+y>=1 && b.code+y<=255) {
                        best=err; ai=i; bi=j; ad=x; bd=y;
                    }
                }
            }
        }
        faces[ai].code+=ad;
        faces[bi].code+=bd;
    }

    static void head(ByteBuffer src, int at, ByteBuffer dst) {
        // Chunk meshers can cyclically permute the cap. Anchor the
        // bend to the atlas corner, never to their diagonal choice.
        int start = 0;
        for (int i=24; i<96; i+=24) {
            if (src.getFloat(at+i+12)<=src.getFloat(at+start+12) &&
                    src.getFloat(at+i+16)<=src.getFloat(at+start+16)) start=i;
        }
        Point a = point(src,at+start), b = point(src,at+(start+24)%96);
        Point c = point(src,at+(start+48)%96), d = point(src,at+(start+72)%96);
        Point ab = b.minus(a), ad = d.minus(a);
        Point drop = ab.cross(ad).unit().times(2*PIXEL);
        Point cap = a.plus(b).plus(c).plus(d).times(.25f);
        Point base = cap.minus(drop);
        Point x = ab.horizontal(), z = ad.horizontal();
        Point along = ab.unit(), across = ad.unit();
        Point[] p = {a.minus(drop), b.minus(drop), c.minus(drop), d.minus(drop)};
        Face[] faces = new Face[HEAD_QUADS];
        int n = 0;
        for (Ring r : PROFILE) {
            Point[] next = new Point[4];
            for (int i=0; i<4; i++) {
                float u = i==1 || i==2 ? 1 : -1;
                float v = i>=2 ? 1 : -1;
                float du = r.u+u*r.radius, dv = r.v+v*r.radius, height = r.y+u*r.du+v*r.dv;
                if (n < 8) {
                    // The composite still tests vanilla depth. Enclose the stock
                    // head, including all four corners of a tilted wall cap.
                    Point offset = along.times(du).plus(across.times(dv));
                    next[i] = base.plus(drop.times(.5f*height)).plus(offset.times(PIXEL));
                } else {
                    Point offset = x.times(du).plus(z.times(dv));
                    next[i] = cap.plus(new Point(offset.x,height-2,offset.z).times(PIXEL));
                }
            }
            for (int i=0; i<4; i++) {
                int j = (i+1)&3;
                faces[n++] = new Face(p[i],p[j],next[j],next[i],r.gain);
            }
            p = next;
        }
        faces[n] = new Face(p[0],p[1],p[2],p[3],.12f);

        int m = src.getInt(at+96), rgba = src.getInt(at+20);
        float power = ((m>>8)&255) * (10*PIXEL*PIXEL);
        balance(faces, 0, 4, power);
        balance(faces, 4, HEAD_QUADS, power);
        float u0 = src.getFloat(at+12), v0 = src.getFloat(at+16);
        float u1 = src.getFloat(at+60), v1 = src.getFloat(at+64);
        float span = Math.abs(u1-u0)*.64f, dv = Math.abs(v1-v0)*.25f;
        for (int i=0; i<HEAD_QUADS; i++) {
            float v = .5f*(v0+v1) + (i<4 ? dv : -dv);
            boolean mirror = ((i^(i>>2))&1) != 0;
            faces[i].write(dst, .5f*(u0+u1), mirror ? -span : span, v, .75f*dv, rgba, m);
        }
    }
}
