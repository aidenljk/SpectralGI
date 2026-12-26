package dev.spectralgi;

public final class FrameBudgetTest {
    static void check(boolean condition) { if (!condition) throw new AssertionError(); }
    private static void rasterFallback() {
        // One slow trace and a minute of raster frames must not fill a timing window.
        FrameBudget idle = new FrameBudget(7);
        idle.reset(0, false);
        check(idle.choose(0, 1, 95, 15, 1.1, false, true, 0) == 1);
        for (int i = 1; i <= 3600; i++)
            check(idle.choose(0, 1, 0, 15, 1.1, false, true, i * 16_666_667L) == 1);
        check(idle.average() == 0);
    }

    public static void main(String[] args) {
        check(FrameBudget.timingSample(250, 15) == 45);
        check(FrameBudget.timingSample(11, 15) == 11);
        check(FrameBudget.timingSample(-1, 15) == 0);
        check(FrameBudget.timingSample(Double.POSITIVE_INFINITY, 15) == 0);
        FrameBudget b = new FrameBudget(7);
        b.reset(0, true);
        long t = 0;
        int next = 0;
        for (int i=1;i<=18;i++) {
            t+=30_000_000;
            next=b.choose(0,0,30,15,1,false,false,t);
            if (i<18) check(next==0);
        }
        check(next==1);
        rasterFallback();
        b.reset(t,false);
        for (int i=1;i<=100;i++) {
            t+=30_000_000;
            next=b.choose(0,1,30,15,1.1,false,true,t);
            if (t<2_000_000_000L) check(next==1);
            if(next==2) break;
        }
        check(next==2);
        b.reset(t,true);
        for (int i=0;i<1200;i++) {
            t+=16_000_000;
            check(b.choose(0,2,i==766?500:8,15,1.2,true,false,t)==2);
        }
        check(b.choose(0,2,Double.NaN,15,1.2,true,false,t)==2);
        t+=65_000_000_000L;
        check(b.choose(0,2,8,15,1.2,true,false,t)==1);
        b.reset(t,false);
        for(int i=0;i<300;i++) {
            t+=16_000_000;
            check(b.choose(1,3,i==200?400:14.9,15,1.2,false,false,t)==3);
        }
        b.reset(t,true);
        for (int i=1; i<=150; ++i) {
            t+=20_000_000;
            // Below the emergency threshold, but a whole flight at 16-18 ms
            // should not have to wait ten seconds for the next resolution.
            check(b.choose(1,4,i%2==0?16:18,15,1.2,false,true,t)==(i<150?4:5));
        }
        b.reset(t,true);
        for (int i=1; i<=500; ++i) {
            t+=20_000_000;
            check(b.choose(1,5,15.4,15,1.2,true,true,t)==(i<500?5:6));
        }
        System.out.println("PASS urgent, sustained and marginal overload, blocked upgrade, stall and invalid timing");
    }
}
