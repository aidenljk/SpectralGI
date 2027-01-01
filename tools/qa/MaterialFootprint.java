package dev.spectralgi;

import dev.spectralgi.api.CameraTrack;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.MaterialTexture;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import static java.lang.Math.*;
import static dev.spectralgi.NativeBridge.*;

/**
 * Resolve up to eight by eight high-resolution texels per output pixel under
 * a small sun and the sky. Record the same 128x128 optical measurement
 * with the full map, old point sampling, filtered normals alone, and the
 * complete fallback. No noise filter, lens, exposure or display transform.
 * Run from a fresh scratch directory. Requires an RTX GPU. Pass material
 * names as arguments and optionally set -Dfull=256/512/1024, -DsunX,
 * -DsunZ, -Dsamples, -Dseed or -Dgrain for independent runs.
 */
public final class MaterialFootprint {
    static final int FULL=Integer.getInteger("full",1024), SIDE=128;
    static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.LITTLE_ENDIAN);
    }
    record Maps(int side,ByteBuffer albedo,ByteBuffer spec,ByteBuffer normal) {
        Maps(int n) { this(n,bytes(4*n*n),bytes(4*n*n),bytes(4*n*n)); }
        void upload() {
            offlineReset();
            offlineAtlas(side,side,albedo);
            offlinePbr(side,side,spec,normal);
            var q=bytes(100);
            for(int i=0;i<4;i++) {
                int u=i==1 || i==2?1:0, v=i<2?1:0;
                q.putFloat(6+u*4).putFloat(0).putFloat(6+v*4).putFloat(u).putFloat(v).putInt(-1);
            }
            offlineSection(0,4,0,q.putInt(0).flip(),1);
        }
    }

    static Maps source(String material) {
        Maps maps=new Maps(FULL);
        Random random=new Random(Integer.getInteger("grain",2931));
        for(int y=0;y<FULL;y++) for(int x=0;x<FULL;x++) {
            double u=(x+.5)/FULL,v=(y+.5)/FULL;
            double a=0,b=0,rough=.28;
            int type=230;
            switch(material) {
                case "satin" -> {
                    a=.052*random.nextGaussian(); b=.052*random.nextGaussian();
                    rough=.19+.17*v;
                }
                case "hammered" -> {
                    a=.09*sin(84*u)+.031*sin(1701*u+4*v)+.035*random.nextGaussian();
                    b=.09*cos(84*v)+.031*cos(1701*v+4*u)+.035*random.nextGaussian();
                    rough=.25;
                }
                case "ridges" -> {
                    a=.094*sin(x*.25*PI)+.009*random.nextGaussian();
                    b=.029*cos(17*u+22*v);
                }
                case "linen" -> {
                    a=.045*sin(4.7*x+1.3*y);
                    b=.13*cos(27.*u+31.*v)+.016*random.nextGaussian();
                    rough=.25+.3*u;
                    type=17;
                }
                case "patina" -> {
                    a=.06*sin(21*u-62*v)+.07*random.nextGaussian();
                    b=.082*sin(57.*u+4*v)+.048*random.nextGaussian();
                    rough=.24+.1*v;
                    type=233;
                }
                case "cast" -> {
                    a=.15*sin(76*u)+.23*sin(1861*u+v)+.068*random.nextGaussian();
                    b=.10*cos(148*v)+.16*cos(744*v+u);
                    rough=.23+.22*u;
                    type=231;
                }
                case "spun" -> {
                    double c=u-.41,d=v-.58;
                    double r=max(.001,hypot(c,d));
                    double t=.087*cos(3308*r)+.026*random.nextGaussian();
                    a=c*t/r;
                    b=d*t/r;
                    rough=.16+.28*r;
                    type=234;
                }
                case "weave" -> {
                    double f=.13*cos(147*u-52*v);
                    a=f+.053*sin(1.5*x-.5*y);
                    b=.21*f+.075*cos(.5*x+1.5*y);
                    rough=.34;
                    type=11;
                }
                case "scales" -> {
                    a=.064*sin(.55*x+1.11*y)+.07*sin(96*u);
                    b=.11*sin(.41*y+.93*x)-.113*cos(68*v);
                    rough=.135+.11*u;
                    type=232;
                }
                case "grit" -> {
                    if(random.nextDouble()<.12) {
                        a=.26*random.nextGaussian();
                        b=.26*random.nextGaussian();
                    }
                    rough=.24+.11*v;
                    type=231;
                }
                case "inlay" -> {
                    type=(x%(FULL/SIDE))<FULL/(2*SIDE)?230:231;
                    rough=.4+.16*u;
                }
                default -> throw new AssertionError(material);
            }
            int offset=(y*FULL+x)*4;
            maps.albedo.putInt(offset,MaterialTexture.rgba(236,222,212,255));
            maps.spec.putInt(offset,MaterialTexture.spec((float)rough,type,8,0));
            maps.normal.putInt(offset,MaterialTexture.rgba(
                    (int)round(127.5*(1+clamp(a,-1,1))),(int)round(127.5*(1+clamp(b,-1,1))),255,255));
        }
        return maps;
    }

    static Maps fallback(Maps source,int mode) {
        Maps small=new Maps(SIDE);
        DetailFilter.reduce(source.albedo.asIntBuffer(),FULL,small.albedo.asIntBuffer(),SIDE);
        if(mode==0) {
            for(int i=0;i<SIDE*SIDE;i++) {
                int at=4*(i/SIDE*FULL+i%SIDE)*(FULL/SIDE);
                small.spec.putInt(i*4,source.spec.getInt(at));
                small.normal.putInt(i*4,source.normal.getInt(at));
            }
        } else {
            DetailMaterial.specular(source.spec.asIntBuffer(),FULL,small.spec.asIntBuffer(),SIDE,null);
            byte[] slope=DetailMaterial.normals(source.normal.asIntBuffer(),FULL,small.normal.asIntBuffer(),SIDE,null);
            if(mode>1) DetailMaterial.composite(small.spec.asIntBuffer(),slope);
        }
        return small;
    }
    static float[] camera() {
        float[] c=new float[32];
        new CameraTrack.Key(0,8,68,8,180,90,toDegrees(2*atan(.5))).apply(c,0,0);
        c[13]=1; c[18]=700; c[23]=256; c[29]=1;
        float x=Float.parseFloat(System.getProperty("sunX",".07"));
        float z=Float.parseFloat(System.getProperty("sunZ","-.12"));
        return Environment.from(c).sky(true,2.3f).sun(x,1,z,1,0).snapshot();
    }
    static float[] render(Maps maps,String tag,int samples) throws Exception {
        var p=new Properties();
        p.setProperty("mode","PATH");
        p.setProperty("strict","true");
        p.setProperty("manifold","false");
        p.setProperty("seed",System.getProperty("seed","7223"));
        var s=OfflineSettings.load(p);
        maps.upload();
        offlineBegin(SIDE,SIDE,s.toNative(0),camera(),null,true);
        for(int i=0;i<samples;i+=32) offlineRender(min(samples-i,32),0,0,SIDE,SIDE);
        ByteBuffer sum=bytes(16*SIDE*SIDE);
        offlineRead(sum,null,null,null,null);
        float[] rgb=new float[3*SIDE*SIDE];
        for(int i=0;i<SIDE*SIDE;i++) {
            if(sum.getFloat(16*i+12)!=samples) throw new AssertionError("Sample count");
            for(int c=0;c<3;c++) {
                float value=sum.getFloat(16*i+4*c)/samples;
                if(!Float.isFinite(value)) throw new AssertionError("Nonfinite radiance");
                rgb[3*i+c]=value;
            }
        }
        LinearRgb.save(Path.of(tag+".npy"),SIDE,SIDE,LinearRgb.image(SIDE,SIDE,rgb));
        return rgb;
    }
    static void compare(String tag,float[] reference,float[] image) {
        double sum=0,bias=0,error=0,square=0,energy=0;
        for(int i=0;i<image.length;i++) {
            double delta=image[i]-reference[i];
            sum+=reference[i]; bias+=delta; error+=abs(delta);
            square+=delta*delta; energy+=reference[i]*reference[i];
        }
        if(!(sum>0)) throw new AssertionError("No illumination");
        System.out.printf(Locale.ROOT,"%-24s mean=%8.4f bias=%9.4f%% relMAE=%8.5f relRMSE=%8.5f%n",
                tag,sum/reference.length,100*bias/sum,error/sum,sqrt(square/energy));
    }
    public static void main(String[] args)throws Exception {
        int samples=Integer.getInteger("samples",512);
        if(samples<1 || samples>65536) throw new IllegalArgumentException("Invalid sample count");
        if(FULL!=256 && FULL!=512 && FULL!=1024) throw new IllegalArgumentException("Invalid map size");
        loadOffline();
        try {
            for(String name:args.length==0?List.of("satin","hammered","ridges","inlay"):Arrays.asList(args)) {
                Maps source=source(name);
                float[] ref=render(source,name+"-full",samples);
                int mode=0;
                for(String filter:List.of("point","mean","composite")) {
                    String tag=name+"-"+filter;
                    compare(tag,ref,render(fallback(source,mode++),tag,samples));
                }
            }
        } finally { offlineClose(); }
    }
}
