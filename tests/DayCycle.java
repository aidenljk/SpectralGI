import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

import static dev.spectralgi.api.RayBatch.Vec3;

/** Integrate direct and diffuse daylight on a horizontal white card
 * using the public ray API. The observer has signed RGB weights. No
 * camera exposure, reconstruction, background grade or offset light.
 * Each sample uses a stratified wavelength and a low-discrepancy pair
 * of spherical coordinates, held fixed across time of day. */
public final class DayCycle {
    static final int N=32768;
    static final double TWOPI=2*Math.PI;
    static final double TILT=Math.toRadians(Double.parseDouble(System.getProperty("tilt","30")));
    static final float DIAMETER=Float.parseFloat(System.getProperty("moon","1.25"));
    static final int PHASE=Integer.getInteger("phase",0);
    static final boolean STARS=Boolean.getBoolean("stars");

    static double radical(int i,int base) {
        double v=0,scale=1;
        for(;i>0;i/=base) { scale/=base; v+=(i%base)*scale; }
        return v;
    }
    static final class Sensor {
        double r,g,b;
        void add(double weight,Vec3 response) {
            r+=weight*response.x(); g+=weight*response.y(); b+=weight*response.z();
        }
        double y() { return r*.2126+g*.7152+b*.0722; }
        String csv() { return String.format(Locale.ROOT,"%.8g,%.8g,%.8g,%.8g",r,g,b,y()); }
    }
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static SceneSnapshot scene(float x,float y,float z,float noon) {
        var s=new SceneSnapshot();
        s.atlasW=s.atlasUvRows=s.atlasH=1;
        s.atlas=bytes(4).putInt(0,-1);
        var q=bytes(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?0:16).putFloat(9).putFloat(i==0||i==3?0:16)
                .putFloat(.5f).putFloat(.5f).putInt(0xffffff);
        s.sections.add(new SceneSnapshot.Section(0,4,0,1,q.putInt(0).flip()));
        var c=s.camera;
        c[0]=c[2]=8; c[1]=75; c[5]=1; c[6]=-1; c[10]=1;
        c[12]=.7f; c[13]=16/9f; c[23]=256; c[27]=1;
        float moon=.15f+.85f*Math.abs(PHASE-4)/4.f;
        s.camera=Environment.from(c).sky(true,2.2f).sun(x,y,z,Math.clamp(5*noon,0,1),Math.clamp(-5*noon,0,1)*moon)
                .night(STARS?1:0,0).stellarSky(STARS).moonPhase(PHASE).moonDiameter(DIAMETER)
                .ground(.14f,.17f,.11f).aerialPerspective(true).snapshot();
        return s;
    }
    static Vec3 normal(double x,double y,double z) {
        return new Vec3((float)x,(float)y,(float)z).unit();
    }
    static void time(int tick) {
        double f=Math.floorMod(tick-6000,24000)/24000.;
        double angle=TWOPI*(2*f+.5-.5*Math.cos(Math.PI*f))/3;
        double noon=Math.cos(angle),x=-Math.sin(angle),y=noon*Math.cos(TILT),z=noon*Math.sin(TILT);
        double sign=y>0?1:-1;
        double h=y>0?1.105e-5:1-Math.cos(Math.toRadians(DIAMETER*.5));
        var s=scene((float)x,(float)y,(float)z,(float)noon);
        var sky=new Sensor();
        var key=new Sensor();
        var side=new Sensor();
        var rays=new RayBatch(2*N);
        try(var source=RayScene.open(s)) {
            double u=Math.hypot(x,y);
            for(int i=0;i<N;++i) {
                float nm=(float)(360+470*(i+.5)/N);
                double v=radical(i+1,2),t=TWOPI*radical(i+1,3);
                double a=Math.cos(t),b=Math.sin(t),r=Math.sqrt(1-v*v);
                source.primary(rays,normal(a*r,v,b*r),nm,i,0);
                double cost=(1-v*h)*sign,sint=Math.sqrt(v*h*(2-v*h));
                var d=normal(cost*x+sint*(a*y+b*x*z)/u,cost*y+sint*(-a*x+b*y*z)/u,cost*z-sint*b*u);
                source.primary(rays,d,nm,i,0);
            }
            source.trace(rays);
            for(int i=0;i<N;++i) {
                double v=radical(i+1,2),scale=TWOPI*470/N;
                var a=rays.get(2*i);
                sky.add(a.radiance()*scale*v,a.observer());
                double dz=Math.sin(TWOPI*radical(i+1,3))*Math.sqrt(1-v*v);
                side.add(a.radiance()*scale*Math.max(0,-dz),a.observer());
                var b=rays.get(2*i+1);
                key.add(b.keyRadiance()*scale*h*Math.abs(y),b.observer());
            }
        }
        if(!(sky.y()>=0 && key.y()>=0 && side.y()>=0 && Double.isFinite(sky.y()+key.y()+side.y())))
            throw new AssertionError("sky integration at "+tick);
        System.out.printf(Locale.ROOT,"%d,%.5f,%d,%s,%s,%s,%.7g%n",tick,Math.toDegrees(Math.asin(y)),PHASE,
                          key.csv(),sky.csv(),side.csv(),.18*(key.y()+sky.y())/Math.PI);
    }
    public static void main(String[] args) {
        NativeBridge.load();
        try {
            System.out.println("tick,altitude,phase,beam_r,beam_g,beam_b,beam_y,sky_r,sky_g,sky_b,sky_y,north_r,north_g,north_b,north_y,grey_Y");
            if(args.length>0) for(String s:args) time(Integer.parseInt(s));
            else for(int tick:new int[]{0,3000,5400,5990,6000,6010,6600,9000,12000,12500,12700,12800,12900,13000,13250,14000,15600,17990,18000,18010,22000,23100,23600})
                time(tick);
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}