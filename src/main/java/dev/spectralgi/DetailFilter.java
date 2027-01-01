package dev.spectralgi;

import java.nio.IntBuffer;

/** Downsample static sRGB block sprites in linear light, weighted by opacity.
 * For binary cutouts, cover each complete square in Morton order. The
 * cumulative rounding error stays below one proxy pixel at every scale.
 * No screen-space phase, clock, texture neighbours or random seed. */
final class DetailFilter {
    private static final float[] LIGHT=new float[256];
    private static final int[] SRGB=new int[8193];
    static {
        for(int i=0;i<LIGHT.length;i++) {
            double s=i/255.;
            LIGHT[i]=(float)(s<=.04045?s/12.92:Math.pow((s+.055)/1.055,2.4));
        }
        for(int i=0;i<SRGB.length;i++) {
            double f=i/8192.;
            SRGB[i]=(int)Math.round(255*(f<=.0031308?12.92*f:1.055*Math.pow(f,1/2.4)-.055));
        }
    }
    private static int encode(float value,float scale) {
        return SRGB[(int)(value*scale+.5f)];
    }
    static int axis(int index) {
        index&=0x5555;
        index=(index|index>>1)&0x3333;
        index=(index|index>>2)&0xf0f;
        return (index|index>>4)&255;
    }
    static boolean reduce(IntBuffer in,int full,IntBuffer out,int side) {
        if(side<1 || side>256 || Integer.bitCount(side)!=1 || full<=side || full>1024 || full>side*8 ||
                Integer.bitCount(full)!=1 || in.limit()<full*full || out.limit()<side*side)
            throw new IllegalArgumentException("Invalid detail sprite");
        int scale=full/side, area=scale*scale;
        boolean binary=true,opaque=true;
        byte[] counts=null;
        for(int y=0;y<side;y++) for(int x=0;x<side;x++) {
            float r=0,g=0,b=0;
            int sum=0;
            for(int j=0,p=y*scale*full+x*scale;j<scale;j++,p+=full) {
                for(int i=0;i<scale;i++) {
                    int c=in.get(p+i),a=c>>>24;
                    if(a!=0 && a!=255) binary=false;
                    r+=a*LIGHT[c&255]; g+=a*LIGHT[(c>>8)&255]; b+=a*LIGHT[(c>>16)&255];
                    sum+=a;
                }
            }
            int at=y*side+x;
            if(sum!=area*255) opaque=false;
            if(binary && sum>0 && sum<area*255) {
                if(counts==null) counts=new byte[side*side];
                counts[at]=(byte)(sum/255);
            }
            // Keep the material's own colour in completely transparent blocks.
            if(sum==0) out.put(at,in.get((y*full+x)*scale)&0xffffff);
            else {
                float f=8192.f/sum;
                int c=encode(r,f)|(encode(g,f)<<8)|(encode(b,f)<<16);
                out.put(at,c|((sum+area/2)/area)<<24);
            }
        }
        if(!binary || counts==null) return !opaque;
        int remainder=area/2;
        for(int i=0;i<side*side;i++) {
            int at=axis(i)+side*axis(i>>1);
            if(counts[at]==0) continue;
            remainder+=counts[at];
            boolean keep=remainder>=area;
            if(keep) remainder-=area;
            out.put(at,(out.get(at)&0xffffff)|(keep?0xff000000:0));
        }
        return true;
    }
}
