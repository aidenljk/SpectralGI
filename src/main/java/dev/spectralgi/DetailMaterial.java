package dev.spectralgi;

import java.nio.IntBuffer;
import java.util.Arrays;

/** LabPBR filtering for the 128 px fallback. The resident full maps are never
 * filtered. Integer names, linear optical quantities and directions have
 * different reduction rules. Input buffers are little-endian RGBA words. */
final class DetailMaterial {
    private DetailMaterial() {}

    private static void check(IntBuffer in,int full,IntBuffer out,int side,byte[] coverage) {
        if(side<1 || side>256 || Integer.bitCount(side)!=1 ||
                full<=side || full>1024 || full>side*8 || Integer.bitCount(full)!=1 ||
                in.limit()<full*full || out.limit()<side*side ||
                (coverage!=null && coverage.length<full*full))
            throw new IllegalArgumentException("Invalid material reduction");
    }

    // Keep the dielectric with porosity, dielectric with SSS, each named
    // conductor and the artistic metal separate. Neither a mix of silver
    // and gold nor transparent padding should introduce a new metal ID.
    private static int group(int g,int b) {
        return g>=230?2+Math.min(8,g-230):b>=65?1:0;
    }
    static void specular(IntBuffer in,int full,IntBuffer out,int side,byte[] coverage) {
        check(in,full,out,side,coverage);
        int scale=full/side;
        final int groups=11;
        int[] counts=new int[groups],f0=new int[groups],blue=new int[groups];
        float[] width=new float[groups];
        long[] residue=new long[groups];
        double carry=0;
        // Carry fractional class coverage between adjacent Morton cells.
        // A repeated 50/50 metal pattern does not collapse to just one ID.
        for(int k=0;k<side*side;k++) {
            int x=DetailFilter.axis(k),y=DetailFilter.axis(k>>1);
            int at=y*side+x, base=(y*full+x)*scale;
            int total=0,emit=0,first=-1;
            boolean same=true;
            Arrays.fill(counts,0);
            for(int j=0,p=base;j<scale;j++,p+=full) for(int i=p;i<p+scale;i++) {
                int weight=coverage==null?1:coverage[i]&255;
                if(weight==0) continue;
                int s=MaterialMap.canonicalSpec(in.get(i));
                if(total==0) first=s;
                else if(s!=first) same=false;
                int rough=255-(s&255),g=s>>>8&255,b=s>>>16&255,a=s>>>24;
                int bin=group(g,b);
                if(counts[bin]==0) {
                    f0[bin]=blue[bin]=0;
                    width[bin]=0;
                }
                counts[bin]+=weight;
                f0[bin]+=g*weight;
                blue[bin]+=b*weight;
                width[bin]+=rough*rough*weight;
                if(a!=255) emit+=a*weight;
                total+=weight;
            }
            if(total==0 || same) {
                out.put(at,total==0?MaterialMap.canonicalSpec(in.get(base)):first);
                continue;
            }
            int pick=-1;
            for(int i=0;i<groups;i++) if(counts[i]>0) {
                residue[i]+=counts[i];
                if(pick<0 || residue[i]>residue[pick]) pick=i;
            }
            residue[pick]-=total;
            int n=counts[pick];
            int r=255-Math.round((float)Math.sqrt(width[pick]/n));
            int g=(f0[pick]+n/2)/n, b=(blue[pick]+n/2)/n;
            // Fractional radiance from sub-texel filaments is accounted
            // for at the next emitting footprint. Never light a dark one.
            int a=0;
            if(emit>0) {
                carry+=emit/(double)total;
                a=Math.min(254,(int)(carry+.5));
                carry-=a;
            }
            out.put(at,r|g<<8|b<<16|(a==0?255:a)<<24);
        }
    }

    // Treat the almost neutral directions flattened by the walk as the
    // same direction. Ignore AO and thickness in the vote.
    private static int direction(int pixel) {
        int distance=Math.abs(2*(pixel&255)-255)+Math.abs(2*(pixel>>>8&255)-255);
        return distance<=5?0x8080:pixel&65535;
    }

    // A tangent normal stores two components, AO and a height. Reconstruct
    // the positive Z component with the same domain as the shader. The
    // length of the mean normal measures how much orientation is lost.
    static byte[] normals(IntBuffer in,int full,IntBuffer out,int side,byte[] coverage) {
        check(in,full,out,side,coverage);
        int scale=full/side;
        byte[] slope=null;
        for(int y=0;y<side;y++) for(int x=0;x<side;x++) {
            int at=y*side+x,base=(y*full+x)*scale;
            double nx=0,ny=0,nz=0;
            int ao=0,height=0,total=0,first=0,candidate=0,votes=0;
            boolean same=true;
            for(int j=0,p=base;j<scale;j++,p+=full) for(int i=p;i<p+scale;i++) {
                int weight=coverage==null?1:coverage[i]&255;
                if(weight==0) continue;
                int v=in.get(i);
                if(total==0) first=v;
                else if(v!=first) same=false;
                // Weighted majority vote. A few steep grooves in a
                // polished plate must not turn the entire plate matte.
                int dir=direction(v);
                votes+=candidate==dir?weight:-weight;
                if(votes<0) { candidate=dir; votes=-votes; }
                double a=(v&255)*(2./255)-1, b=(v>>>8&255)*(2./255)-1;
                if(dir==0x8080) a=b=0;
                double square=a*a+b*b;
                if(square>1) {
                    double inv=weight/Math.sqrt(square);
                    nx+=a*inv; ny+=b*inv;
                } else {
                    nx+=a*weight; ny+=b*weight; nz+=Math.sqrt(1-square)*weight;
                }
                ao+=(v>>>16&255)*weight;
                height+=(v>>>24)*weight;
                total+=weight;
            }
            if(total==0 || same) {
                out.put(at,total==0?MaterialMap.NORMAL:first);
                continue;
            }
            // For unit vectors trace(covariance) = 1 - |mean|^2.
            double len2=nx*nx+ny*ny+nz*nz;
            double variance=Math.max(0,1-len2/((double)total*total));
            if(votes>0 && variance>1.e-10) {
                int support=0;
                for(int j=0,p=base;j<scale;j++,p+=full) for(int i=p;i<p+scale;i++)
                    if(direction(in.get(i))==candidate) support+=coverage==null?1:coverage[i]&255;
                if(2*support>total) {
                    // Blend towards the dominant specular direction
                    // continuously from 50 to 100% coverage. Scale the
                    // width with the remaining fraction, not its square.
                    double focus=(2.*support-total)/total, keep=1-focus;
                    double a=(candidate&255)*(2./255)-1, b=(candidate>>>8)*(2./255)-1;
                    if(candidate==0x8080) a=b=0;
                    double square=a*a+b*b;
                    double scaleFocus=focus*total/Math.sqrt(Math.max(1,square));
                    nx=keep*nx+scaleFocus*a;
                    ny=keep*ny+scaleFocus*b;
                    nz=keep*nz+scaleFocus*Math.sqrt(Math.max(0,1-square));
                    len2=nx*nx+ny*ny+nz*nz;
                    variance*=keep*keep;
                }
            }
            double inv=len2<1.e-15?0:1/Math.sqrt(len2);
            int r=(int)Math.round(127.5*(1+nx*inv)),g=(int)Math.round(127.5*(1+ny*inv));
            out.put(at,r|g<<8|((ao+total/2)/total)<<16|((height+total/2)/total)<<24);
            // Match a single isotropic GGX lobe to the footprint. The
            // stored quantity is perceptual roughness, alpha = roughness^2.
            int floor=(int)Math.round(255*Math.sqrt(Math.sqrt(variance)));
            if(floor>0) {
                if(slope==null) slope=new byte[side*side];
                slope[at]=(byte)floor;
            }
        }
        return slope;
    }

    static void composite(IntBuffer spec,byte[] slope) {
        if(slope==null) return;
        if(spec.limit()<slope.length) throw new IllegalArgumentException("Truncated specular map");
        for(int i=0;i<slope.length;i++) if(slope[i]!=0) {
            int s=spec.get(i),r=255-(s&255),detail=slope[i]&255;
            // Add the two squared GGX widths with a bounded residual at
            // the rough end. Constant normals leave even a mirror intact.
            double d=(double)detail*detail/(255*255),v=d*d;
            double width=r*r;
            int next=(int)Math.round(Math.sqrt(Math.sqrt(width*width*(1-v)+v*255*255*255*255)));
            spec.put(i,(s&~255)|(255-next));
        }
    }
}
