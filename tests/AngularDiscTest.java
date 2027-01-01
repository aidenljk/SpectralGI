import dev.spectralgi.api.AngularDisc;
import dev.spectralgi.api.Lens;

/** Cross-check the analytic perspective ellipse by projecting a sampled
 * circle on the unit sphere. The polygon is intentionally not clipped. */
public final class AngularDiscTest {
    static void near(double a,double b,double tolerance) {
        if (!(Math.abs(a-b)<=tolerance)) throw new AssertionError(a+" vs "+b);
    }
    static double polygon(double angle,double tilt,double f) {
        double r=Math.toRadians(angle*.5),a=Math.toRadians(tilt);
        double area=0,px=0,py=0;
        int count=16384;
        for(int k=0;k<=count;k++) {
            double phase=2*Math.PI*k/count;
            double x=Math.sin(r)*Math.cos(phase),y=Math.sin(r)*Math.sin(phase),z=Math.cos(r);
            double d=z*Math.cos(a)-x*Math.sin(a);
            double u=f*(x*Math.cos(a)+z*Math.sin(a))/d,v=f*y/d;
            if(k>0) area+=px*v-py*u;
            px=u;py=v;
        }
        return .5*area;
    }
    static void rejects(Runnable f) {
        try { f.run(); } catch(IllegalArgumentException expected) { return; }
        throw new AssertionError("Invalid disc or projection accepted");
    }
    public static void main(String[] args) {
        double half=Math.tan(Math.toRadians(35));
        var earth=new AngularDisc(.52);
        near(earth.solidAngle(),.0000646919971231,1e-15);
        near(earth.diameterPixels(1080,half),6.99923653,1e-8);
        near(earth.areaPixels(1080,half,0),38.47611567,1e-8);
        near(earth.areaPixels(2160,half,0)/earth.areaPixels(1080,half,0),4,1e-9);
        var balanced=new AngularDisc(3.2);
        near(balanced.diameterPixels(1080,half),43.08312877,1e-8);
        near(balanced.areaPixels(1080,half,0),1457.82150109,1e-8);
        near(balanced.solidAngle(),.00244971944994,1e-14);
        var game=new AngularDisc(5.72);
        near(game.diameterPixels(1080,half),77.05508205,1e-8);
        near(game.areaPixels(1080,half,0),4663.29034001,1e-8);
        near(game.solidAngle(),.00782611988684,1e-14);
        for(double diameter:new double[]{.1,.52,1.25,3.2,4.0,5.72,6.5})
            for(double degrees:new double[]{0,5,25,45,60,83}) {
                var moon=new AngularDisc(diameter);
                double area=polygon(diameter,degrees,540/half);
                near(moon.areaPixels(1080,half,degrees)/area,1,1e-7);
            }
        rejects(()->new AngularDisc(Double.NaN));
        rejects(()->earth.areaPixels(1080,half,90));
        rejects(()->earth.diameterPixels(0,half));
        var lens=new Lens(8.3f,3.2f,36,0,0,1);
        double fov=Math.tan(Math.toRadians(19.5/2.));
        near(lens.infinityRadius(fov,16./9.),.001101443,1.e-9);
        near(lens.aperture(5,90,4).infinityRadius(fov,16./9.),2*lens.infinityRadius(fov,16./9.),1e-14);
        near(Lens.PINHOLE.infinityRadius(fov,16./9.),0,0);
        System.out.println("PASS solid angle, centred diameter, 42 oblique areas and thin-lens spread");
    }
}
