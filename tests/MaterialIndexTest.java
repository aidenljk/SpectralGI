package dev.spectralgi;

import java.util.Arrays;
import java.util.Random;

public final class MaterialIndexTest {
    private static void check(boolean value) {
        if (!value) throw new AssertionError("Incorrect material index");
    }

    public static void main(String[] args) {
        Random rng = new Random(55193);
        for (int w : new int[]{1, 7, 16, 31, 129, 257}) {
            int h = w * 5 / 8 + 1;
            MaterialIndex m = new MaterialIndex(w, h);
            int[] dense = new int[w*h];
            for (int i = 0; i < 2000; ++i) {
                int x = rng.nextInt(w+1), y = rng.nextInt(h+1);
                int endX = x + rng.nextInt(w-x+1), endY = y + rng.nextInt(h-y+1);
                int id = i % 6 == 0 ? 0 : rng.nextInt();
                m.fill(x, y, endX, endY, id);
                for (int py = y; py < endY; ++py) Arrays.fill(dense, py*w+x, py*w+endX, id);
                if (i%50 == 49) for (y = -1; y <= h; y++) for (x = -1; x <= w; x++) {
                    int pixel = Math.clamp(y,0,h-1)*w + Math.clamp(x,0,w-1);
                    check(m.at((x+.5f)/w, (y+.5f)/h) == dense[pixel]);
                }
            }
            m.fill(0, 0, w, h, -1);
            check(m.at(0,1) == -1 && m.at(.5f,.5f) == -1);
            try {
                m.fill(0, 0, w+1, h, 1);
                throw new AssertionError("Outside sprite accepted");
            } catch (IllegalArgumentException expected) {}
        }
        // This aligned atlas would require a 1 GiB pixel table. Run with -Xmx32m.
        MaterialIndex large = new MaterialIndex(16384, 16384);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++)
            large.fill(x*1024,y*1024,(x+1)*1024,(y+1)*1024,(y*16+x)|Integer.MIN_VALUE);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++)
            check(large.at(x/16f,y/16f) == ((y*16+x)|Integer.MIN_VALUE));
        System.out.println("PASS sized material tiles");
    }
}
