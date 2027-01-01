package dev.spectralgi;

import dev.spectralgi.api.*;
import java.util.Arrays;

/** A developed image must preserve occlusion and the colour of the
 * source. Blurred direct light at the limb must not escape correction. */
public final class LunarPrintTest {
    static final int D=257,mid=D/2*D+D/2;
    static float[] develop(float[] rgb,float[] camera,byte[] mask,float blur) {
        var out=new float[rgb.length];
        NativeBridge.developLensImage(rgb,D,D,12,0,0,out,camera,null,mask,blur);
        return out;
    }
    static void check(boolean ok,String name) { if(!ok) throw new AssertionError(name); }
    public static void main(String[] args) {
        NativeBridge.loadProcessing();
        float[] c=new float[32];
        c[4]=1;c[6]=1;c[11]=1;c[12]=.08f;c[13]=1;c[23]=256;c[27]=12;
        c=Environment.from(c).sky(true,2.2f).sun(0,-1,0,0,1).moonPhase(0).moonDiameter(.52f)
                .night(1,0).highlights(1).snapshot();
        c=GraphicsProgram.compile("spectralgi 1\nsky = value * .5").apply(c);
        float[] rgb=new float[D*D*3];
        int[] probes={mid,mid+10,mid+40,mid-D};
        for(int i:probes) {
            rgb[3*i]=300;rgb[3*i+1]=250;rgb[3*i+2]=200;
        }
        float[] keep=rgb.clone();
        byte[] mask=new byte[(D*D+7)/8];
        int covered=mid-D;
        mask[covered>>3]|=(byte)(1<<(covered&7));
        float[] sharp=develop(rgb,c,mask,0);
        float[] blur=develop(rgb,c,mask,.003f);
        check(Arrays.equals(keep,rgb),"signed film mutated");
        check(blur[mid*3]>0 && blur[mid*3]<sharp[(mid+40)*3],"key exposure");
        check(Math.abs(blur[mid*3]-blur[(mid+10)*3])<1.e-5f,"uncorrected annulus");
        check(sharp[(mid+10)*3]>blur[(mid+10)*3],"blur support");
        check(blur[covered*3]==blur[(mid+40)*3] && blur[covered*3]>blur[mid*3],"foreground silhouette");
        check(Math.abs(blur[mid*3]/blur[mid*3+2]-1.5f)<.001f,"channel ratios");
        check(blur[0]==0,"added light");
        System.out.println("PASS preserved lunar film, dome, defocus, occlusion and chromaticity");
    }
}
