import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Radiance footprint of a collimated beam refracted onto a rough floor.
 * The analytic integral is over the entrance aperture, so compression
 * of the beam changes its position but conserves transmitted power. */
public final class PrismEnergyTest {
    static final int W=240,H=160,ROWS=H*2/3-H/3;
    static final double PIXEL=14*.86/H;
    static final double[] INDEX={1.51432,1.51852,1.52238};
    static final double[] LOSS={.008,.003,.005},SUN={13.5,12.6,11.4};
    static ByteBuffer buffer(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }

    static void plate(ByteBuffer mesh,float x0,float x1,float y,float slope,float half,int material) {
        for(int i=0;i<4;i++) {
            int corner=slope==0?i:3-i;
            float x=corner<2?x0:x1;
            float z=corner==0 || corner==3?-half:half;
            mesh.putFloat(x).putFloat(y+slope*x).putFloat(z)
                    .putFloat(material==0?.75f:.25f).putFloat(.5f).putInt(-1);
        }
        mesh.putInt(material);
    }
    static void install() {
        NativeBridge.reset();
        ByteBuffer mesh=buffer(500);
        plate(mesh,-62,62,0,0,62,0);
        plate(mesh,-55,-.4f,32,0,55,0);
        plate(mesh,.4f,55,32,0,55,0);
        plate(mesh,-4,4,30,0,22,1);
        plate(mesh,-4,4,24,.6f,22,1);
        NativeBridge.section(0,0,0,mesh.flip(),5);
    }
    static double square(double v) { return v*v; }
    static double fresnel(double ratio,double ci,double ct) {
        return .5*(square((ci-ratio*ct)/(ci+ratio*ct))+square((ratio*ci-ct)/(ratio*ci+ct)));
    }

    static double brdf(double x,double z,double vertical,double horizontal) {
        double f0=10./255, a2=Math.pow(1-40./255,4);
        double albedo=Math.pow((187./255+.055)/1.055,2.4);
        double nv=7/Math.sqrt(49+square(x+8)+square(z));
        double vl=nv*(vertical-(x+8)*horizontal/7);
        double vh=Math.sqrt(.5+.5*vl),nh=(nv+vertical)/(2*vh);
        double D=a2/(Math.PI*square(1-(1-a2)*square(nh)));
        double V=.5/(nv*Math.sqrt(square(vertical)*(1-a2)+a2)+vertical*Math.sqrt(square(nv)*(1-a2)+a2));
        double F=f0+(1-f0)*Math.pow(1-vh,5);
        double diffuse=albedo*(1-f0)*28/(23*Math.PI)*(1-Math.pow(1-nv/2,5))*(1-Math.pow(1-vertical/2,5));
        return D*V*F+diffuse;
    }
    record Integral(double power,double center) {}
    static Integral expected(int channel) {
        final int intervals=1024;
        double n=INDEX[channel],ci=1/Math.sqrt(1+.36),si=.6*ci,ct=Math.sqrt(1-square(n*si));
        double horizontal=si*(n*ci-ct),vertical=n-ci*(n*ci-ct);
        double transmit=(1-fresnel(n,1,1))*(1-fresnel(1/n,ci,ct));
        double sum=0,moment=0;
        for(int i=0;i<intervals;i++) {
            double entry=.8*((i+.5)/intervals-.5);
            double x=entry-(24+.6*entry)*horizontal/vertical;
            double E=SUN[channel]*transmit*Math.exp(-LOSS[channel]*(6-.6*entry));
            for(int y=H/3;y<H*2/3;y++) {
                double L=E*brdf(x,(y+.5-H/2)*PIXEL,vertical,horizontal);
                sum+=L;
                moment+=x*L;
            }
        }
        return new Integral(.8*sum/(intervals*ROWS),moment/sum);
    }
    public static void main(String[] args) {
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(8).putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2,1,atlas);
            ByteBuffer p=buffer(16*W*H);
            float[] previous=new float[3*W*H];
            float[] camera=new float[24];
            camera[0]=-8; camera[1]=7; camera[4]=-1; camera[6]=1; camera[11]=-1;
            camera[12]=.86f; camera[13]=1.5f; camera[15]=1; camera[17]=1; camera[18]=-1; camera[23]=100;
            double[] center=new double[3],flux=new double[3];
            double peak=0;
            int blocks=Integer.getInteger("blocks",3);
            for(int block=0;block<blocks;block++) {
                install();
                // Reconstruct individual measurements from the unfiltered
                // running means. 64 is the static history limit.
                for(int i=1;i<=64;i++) {
                    NativeBridge.render(0,W,H,camera,2|4|16,5,480);
                    NativeBridge.readLinear(p);
                    for(int y=H/3;y<H*2/3;y++) for(int x=0;x<W;x++) {
                        double pos=-8+(x+.5-W/2)*PIXEL;
                        if(pos < -15 || pos > -2) continue;
                        int pixel=y*W+x;
                        for(int k=0;k<3;k++) {
                            double v=p.getFloat(16*pixel+4*k);
                            int address=3*pixel+k;
                            double raw=v*i-previous[address]*(i-1);
                            if(!Double.isFinite(raw) || raw<-.0001) throw new AssertionError("invalid radiance");
                            previous[address]=(float)v;
                            peak=Math.max(peak,raw);
                            if(i==64) {
                                center[k]+=pos*v;
                                flux[k]+=v;
                            }
                        }
                    }
                }
            }
            System.out.printf(Locale.ROOT,"%d frames, maximum single-frame radiance %.6f%n",blocks*64,peak);
            for(int k=0;k<3;k++) {
                Integral ref=expected(k);
                center[k]/=flux[k];
                flux[k]*=PIXEL/(blocks*ROWS);
                double ratio=flux[k]/ref.power;
                System.out.printf(Locale.ROOT,"band %d energy %.7f / %.7f = %.6f centroid %.6f / %.6f%n",
                        k,flux[k],ref.power,ratio,center[k],ref.center);
                if(!(Math.abs(ratio-1)<.015 && Math.abs(center[k]-ref.center)<.003))
                    throw new AssertionError("aperture integral");
            }
            if(peak>12) throw new AssertionError("unmatched glossy hit");
            System.out.println("PASS directional caustic energy and peak");
        } finally { NativeBridge.close(); }
    }
}
