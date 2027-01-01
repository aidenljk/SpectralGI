package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.Random;

public final class MaterialTilesTest {
    static void check(boolean ok) { if (!ok) throw new AssertionError("Incorrect material tiles"); }
    static MaterialTiles tiles(int w,int h,int fill) {
        return new MaterialTiles(w,h,fill,ByteBuffer::allocateDirect,p -> {});
    }

    public static void main(String[] args) {
        Random rng = new Random(711911);
        for (int w : new int[]{1,7,16,17,31,257}) {
            int h = w*2/3 + 5, fill = rng.nextInt();
            try (var map = tiles(w,h,fill)) {
                IntBuffer out = IntBuffer.allocate(w*h);
                int[] expected = new int[w*h];
                Arrays.fill(expected,fill);
                for (int e = 0; e < 420; ++e) {
                    int x = rng.nextInt(w), y = rng.nextInt(h);
                    int sx = rng.nextInt(w-x)+1, sy = rng.nextInt(h-y)+1;
                    IntBuffer input = IntBuffer.allocate(sx*sy);
                    for (int j = 0; j < sy; ++j) for (int i = 0; i < sx; ++i) {
                        int pixel = e%17 == 1 ? fill : rng.nextInt();
                        input.put(j*sx+i,pixel);
                        expected[(y+j)*w+x+i] = pixel;
                    }
                    map.put(x,y,sx,sy,input.asReadOnlyBuffer());
                    if (e%10 == 9) {
                        map.get(0,0,w,h,out);
                        check(Arrays.equals(out.array(),expected));
                    }
                }
                try {
                    map.put(1,0,w,h,out);
                    throw new AssertionError("Accepted oversized rectangle");
                } catch (IllegalArgumentException good) {}
            }
        }
        // Force a collision in Arrays.hashCode. Offsets use the complete tile as the key.
        try (var map = tiles(32,16,0)) {
            IntBuffer data = IntBuffer.allocate(256), out = IntBuffer.allocate(256);
            data.put(0,1).put(1,-31);
            map.put(16,0,16,16,data);
            check(map.pageCount() == 2);
            map.get(0,0,16,16,out);
            check(out.get(0) == 0 && out.get(1) == 0);
            map.get(16,0,16,16,out);
            check(out.equals(data));
        }
        // 256 instances of one authored megapixel map, no dense 1 GiB backing store.
        try (var map = tiles(16384,16384,0)) {
            IntBuffer image = IntBuffer.allocate(1024*1024), out = IntBuffer.allocate(1024*1024);
            for (int i = 0; i < image.limit(); ++i) image.put(i,rng.nextInt());
            for (int j = 0; j < 16; ++j) for (int i = 0; i < 16; ++i) map.put(i*1024,j*1024,1024,1024,image);
            check(map.pageCount() == 4097 && map.directory().length == 1<<20 && map.slabs().length == 5);
            map.get(15360,15360,1024,1024,out);
            check(out.equals(image));
        }
        System.out.println("PASS lossless material builder, arbitrary rectangles, hash collision and 256 x 1024^2");
    }
}
