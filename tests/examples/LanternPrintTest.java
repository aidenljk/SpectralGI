import java.util.Arrays;

/** Check the foreground response independently of the film and of the GPU. */
public final class LanternPrintTest {
    private static void require(boolean b) { if (!b) throw new AssertionError(); }

    public static void main(String[] args) {
        float[] rgb={72,48,14, .25f,.25f,.25f, 102,40,-1, 102,40,-1};
        float[] depth={0,0,0, 3,3,3, 10,10,10, 20,20,20};
        float[] saved=rgb.clone();
        LanternPrint.compress(rgb,depth,2,.8,.65);
        require(Arrays.equals(rgb,0,6,saved,0,6));
        require(rgb[6]>0 && rgb[6]<saved[6] && rgb[8]<0);
        require(Arrays.equals(rgb,6,9,rgb,9,12));
        for (int i=7;i<=8;++i) require(Math.abs(rgb[i]/saved[i]-rgb[6]/saved[6])<1e-6f);
        float last=-1;
        for (int i=0;i<8192;i++) {
            float level=i*.001f;
            float[] neutral={level,level,level};
            LanternPrint.compress(neutral,new float[]{1,1,1},1,.8,.65);
            require(neutral[0]>last && neutral[0]<=level);
            if (level<=.8f) require(neutral[0]==level);
            if (i==801) require(neutral[0]-last>.00099f);
            last=neutral[0];
        }
        for (double invalid:new double[]{0,-1,Double.NaN,Double.POSITIVE_INFINITY}) {
            try {
                LanternPrint.compress(rgb,depth,2,.8,invalid);
                throw new AssertionError();
            } catch (IllegalArgumentException expected) {}
        }
        System.out.println("PASS lantern print, sky, hue and response curve");
    }
}