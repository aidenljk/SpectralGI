/** Verify spatial noise diagnostics independently of the renderer. */
public final class FootprintTest {
    static void close(double got,double expected) {
        if(Math.abs(got-expected)>1.e-8 || !Double.isFinite(got)) throw new AssertionError(got+" vs "+expected);
    }
    public static void main(String[] args) {
        var p=new TransportVariance.Footprint(3,3,1);
        for (int t=0;t<16;t++) {
            for (int i=0;i<9;i++) {
                // Nonconstant columns of a Walsh matrix are orthogonal.
                p.y[i]=1.e6*i+((Integer.bitCount(t&(i+1))&1)==1?1:-1);
                p.b[i]=(t&1)==1?1:-1; // all nine pixels agree
            }
            p.end();
        }
        for (var level=p;level!=null;level=level.next) close(level.totalY/p.totalY,1);
        close(p.totalY,9*16);
        close(p.next.totalB/p.totalB,25./9); // odd right/bottom edges
        close(p.next.next.totalB/p.totalB,9);
        p.report(16);
        var pixel=new LiveStability.Stability(3,3,1);
        var patch=new LiveStability.Stability(3,3,2);
        float[] a={1, -1, 1, -1, 1, -1, 2, 2, -3};
        pixel.add(a);
        patch.add(a);
        for(int i=0;i<9;i++) a[i]=-a[i];
        pixel.add(a);
        patch.add(a);
        close(pixel.variance(),2.*(6+8+9)/9.);
        close(patch.variance(),2.*(8+9)/9.);
        // A step followed by a constant has a closed-form transient.
        var q=new TransportVariance.Footprint(8,8,1);
        double sum=0,sq=0;
        for(int t=1;t<=125;t++) {
            q.y[8]=t<=80?0:1;
            q.b[55]=3;
            q.end();
            if(t>80) {
                double u=1-Math.pow(15./16,t-80);
                sum+=u; sq+=u*u;
            }
        }
        var h=q.next.next.next.histories[1];
        close(h.totalB,0);
        close(h.totalY,sq-sum*sum/45.);
        q.report(125);
        System.out.println("PASS spatial variance for independent and coherent pixels");
    }
}