package dev.spectralgi;

import java.nio.ByteBuffer;
import java.util.Random;

/** Run with tools/qa/validate.py java. */
public final class HorizonTileTest {
    private static final int BROWN = 0x85512c;
    private static final ByteBuffer mesh = HorizonTile.staging();
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    private static HorizonTile patch(int x, int height, int color, boolean tree) {
        HorizonTile t = new HorizonTile(x, 8);
        for (int z = 0; z < HorizonTile.SIZE; z++) for (int u = 0; u < HorizonTile.SIZE; u++) {
            if (tree && z == 3 && u == 4) t.put(u, z, height, color, 77, 80, 0x538035);
            else t.put(u, z, height, color, 0, HorizonTile.EMPTY, 0);
        }
        return t;
    }
    private static float area(int at) {
        float norm = 0;
        for (int i = 0; i < 3; i++) {
            int j = at + (i + 1) % 3 * 4, k = at + (i + 2) % 3 * 4;
            float a = (mesh.getFloat(j + 24) - mesh.getFloat(j)) * (mesh.getFloat(k + 72) - mesh.getFloat(k));
            float b = (mesh.getFloat(j + 72) - mesh.getFloat(j)) * (mesh.getFloat(k + 24) - mesh.getFloat(k));
            norm += Math.abs(a - b);
        }
        check(norm > 0);
        return norm;
    }
    private static void cliff() {
        HorizonTile column = new HorizonTile(0, 0), other = new HorizonTile(0, 0);
        for (var t : new HorizonTile[]{column, other}) {
            t.put(1, 1, 110, 0x539438, 0, HorizonTile.EMPTY, 0);
            t.put(2, 1, 80, 0x997a67, 90, 94, 0x335532);
        }
        check(column.same(other));
        column.wall(1, 1, false, 0x585858, 0xababab);
        check(!column.same(other) && column.color(1, 1) == 0x539438);
        // A neighbouring crown and detailed geometry both cut holes in
        // the wall. Neither opening should produce a second top layer.
        int n = column.write(mesh, (x,z) -> null, 98, 101);
        float cap = 0, rock = 0;
        for (int q = 0; q < n; q++) {
            int at = q*100, color = mesh.getInt(at+20);
            if (color == 0xff585858) cap += area(at);
            if (color == 0xffababab) rock += area(at);
        }
        check(cap == 2 && rock == 20);
    }
    private static void bridges() {
        for (int y : new int[]{-62, 0, 208, 302}) for (int depth = 1; depth <= 17; depth++) {
            int height = y + depth;
            int bounded = HorizonTile.underside(height, -64, k -> {
                check(k >= -64 && k < height - 1);
                return k < y;
            });
            check(bounded == (depth <= 16 ? y : height));
        }
        check(HorizonTile.underside(-63, -64, y -> { throw new AssertionError(); }) == -63);
        check(HorizonTile.underside(120, -64, y -> y == 113) == 120);

        HorizonTile deck = new HorizonTile(61, 46);
        HorizonTile canopy = new HorizonTile(61, 46);
        int river = HorizonTile.WATER | 0x22557a;
        for (int v = 0; v < 16; ++v) for (int u = 0; u < 16; ++u) {
            deck.overhang(u, v, 63, river, 208, 209, 0xccddff);
            canopy.put(u, v, 63, river, 208, 209, 0xccddff);
        }
        check(!deck.same(canopy));
        check(canopy.height(0, 0) == 209 && deck.height(0, 0) == 63);
        DistantTile outer = new DistantTile(61, 46, false, deck);
        for (int l = 0; l < 4; ++l) {
            check(outer.height(l, 7, 7) == 62.875f && outer.color(l, 7, 7) == river);
        }
        HorizonTile west = patch(60, 66, BROWN, false);
        // Below the cap of the exact box, no phantom wall may be left.
        deck.write(mesh, (x, z) -> x == 60 && z == 46 ? west : null, -64, 191);
        float sum = 0;
        for (int q = 0; q < mesh.limit(); q += 100) {
            sum += area(q);
            for (int j = 0; j < 4; ++j) {
                float h = mesh.getFloat(q + 24 * j + 4);
                check(h == 208 || h == 209);
            }
        }
        check(sum == 256 * 2 + 4 * 16);
        check(!HorizonTile.useLower(100, HorizonTile.EMPTY) && !HorizonTile.useLower(100, 85));
        check(HorizonTile.useLower(100, 84));
    }

    public static void main(String[] args) {
        cliff();
        bridges();
        HorizonTile floor = patch(-1, 66, BROWN, false);
        HorizonTile tree = patch(-1, 66, BROWN, true);
        HorizonTile water = patch(0, 63, HorizonTile.WATER | 0x357dcc, false);
        HorizonTile.Neighbours none = (x, z) -> null;
        check(floor.same(patch(-1, 66, BROWN, false)) && !floor.same(tree));
        check(floor.write(mesh, none) == 1 && area(0) == 256);
        check(mesh.getInt(20) == 0xff2c5185 && mesh.getInt(96) == 8);
        check(floor.overlaps(65, 65) && !floor.overlaps(66, 100));
        check(tree.write(mesh, none) == 7);
        float sum = 0;
        for (int at = 0; at < mesh.limit(); at += 100) {
            sum += area(at);
            // The ten-block air gap under the leaves stays empty.
            for (int j = 0; j < 4; j++) {
                float h = mesh.getFloat(at + 24 * j + 4);
                check(h == 66 || h == 77 || h == 80);
            }
        }
        check(sum == 256 + 2 + 4 * 3);
        check(water.write(mesh, none) == 1 && mesh.getFloat(4) == 62.875f && mesh.getInt(96) == 264);
        check(floor.write(mesh, (x, z) -> x == 0 && z == 8 ? water : null) == 17);
        sum = 0;
        for (int at = 0; at < mesh.limit(); at += 100) sum += area(at);
        check(sum == 256 + 16 * (66 - 62.875f));
        // The middle crown is shorter and starts higher. Their shared two square
        // units of foliage must not generate faces on either of the two sides.
        HorizonTile interlocked = new HorizonTile(-1, 8);
        for (int v = 0; v < HorizonTile.SIZE; ++v) for (int u = 0; u < HorizonTile.SIZE; ++u) {
            if (v == 3 && u == 4) interlocked.put(u, v, 66, BROWN, 77, 83, 0x538035);
            else if (v == 3 && u == 5) interlocked.put(u, v, 66, BROWN, 79, 81, 0x538035);
            else interlocked.put(u, v, 66, BROWN, 0, HorizonTile.EMPTY, 0);
        }
        interlocked.write(mesh, none);
        sum = 0;
        for (int at = 0; at < mesh.limit(); at += 100) sum += area(at);
        check(sum == 256 + 4 + 4 * (6 + 2) - 2 * 2);

        // View at y=224, exact sections begin at 80. Omit the top of one
        // crown, preserving all of the ground and the other 255 columns.
        interlocked.write(mesh, none, 80, 255);
        sum = 0;
        for (int at = 0; at < mesh.limit(); at += 100) {
            for (int k = 0; k < 4; ++k) check(mesh.getFloat(at + k * 24 + 4) <= 80);
            sum += area(at);
        }
        check(sum == 256 + 2 + 4 * (3 + 1) - 2);
        check(interlocked.write(mesh, none, 0, 255) == 0);
        double[] mean = new double[4];
        floor.reflectance(mean);
        check(mean[0] > mean[1] && mean[1] > mean[2] && mean[3] == 256);

        Random rng = new Random(4573);
        long count = 0;
        for (int n = 0; n < 500; ++n) {
            HorizonTile t = new HorizonTile(-1875000, 1874999);
            for (int v = 0; v < HorizonTile.SIZE; v++) for (int u = 0; u < HorizonTile.SIZE; u++) {
                int h = rng.nextInt(-64, 301);
                t.put(u, v, h, rng.nextInt(1 << 25), h + 3, h + rng.nextInt(0, 10), 0x579638);
                t.wall(u, v, false, BROWN, 0x747474);
                t.wall(u, v, true, BROWN, 0x929292);
            }
            int quads = t.write(mesh, (x, z) -> floor);
            check(mesh.limit() == quads * 100);
            for (int q = 0; q < quads; ++q) area(100 * q);
            count += quads;
        }
        System.out.println("PASS measured tile boundaries, water, forest and " + count + " random quads");
    }
}
