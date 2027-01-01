package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

public final class PanelPackingTest {
    // Front/back copies from vanilla and compact builders can start on
    // any corner. Keep every non-panel byte and the exact first winding.
    private static void sheets() {
        for (int corner = 0; corner < 4; ++corner) {
            byte[] pair = new byte[200];
            ByteBuffer b = ByteBuffer.wrap(pair).order(ByteOrder.nativeOrder());
            b.putInt(96, 0x00050704).putInt(196, 0x00050704);
            for (int i = 0; i < 4; ++i) {
                float u = i == 1 || i == 2 ? .75f : .25f, v = i >= 2 ? .625f : .375f;
                b.position(i * 24).putFloat(3 + u).putFloat(9 - v).putFloat(15 - u + v * .5f);
                b.putFloat(u).putFloat(v).putInt(0xff9a2c7a);
                System.arraycopy(pair, i * 24, pair, 100 + 24 * ((corner - i) & 3), 24);
            }
            if (!Arrays.equals(TerrainCodec.singleSheets(pair.clone()), Arrays.copyOf(pair, 100)))
                throw new AssertionError("backface corner " + corner);
            for (int i = 0; i < 200; ++i) {
                byte[] distinct = pair.clone();
                distinct[i] ^= 1;
                if (TerrainCodec.singleSheets(distinct) != distinct) throw new AssertionError("lost byte " + i);
            }
            for (int key : new int[]{0, 4, 0x104, 0x204, 0x304}) {
                byte[] complex = pair.clone();
                ByteBuffer q = ByteBuffer.wrap(complex).order(ByteOrder.nativeOrder());
                q.putInt(96, key).putInt(196, key);
                if (key == 0x304 || key == 0x204) {
                    for (int k : new int[]{0, 8, 12, 16, 20}) {
                        byte[] bent = complex.clone();
                        bent[k] ^= 1;
                        bent[100 + 24 * corner + k] ^= 1;
                        if (TerrainCodec.singleSheets(bent) != bent) throw new AssertionError("bent " + k);
                    }
                } else if (TerrainCodec.singleSheets(complex) != complex) throw new AssertionError("ordinary " + key);
            }
            for (int markers=1; markers<4; ++markers) {
                ByteBuffer marked = ByteBuffer.wrap(pair.clone()).order(ByteOrder.nativeOrder());
                marked.putInt(96, (markers & 1) == 0 ? 0x704 : 0x8704);
                marked.putInt(196, (markers & 2) == 0 ? 0x704 : 0x8704);
                TerrainCodec.groupPanels(marked);
                if (marked.remaining() != (markers == 1 ? 100 : 200)
                        || marked.getInt(96) != ((markers & 1) == 0 ? 0x704 : 0x8704))
                    throw new AssertionError("model boundary " + markers);
            }
            // Include intervening solid and water geometry and long adjacent runs.
            var source = new java.io.ByteArrayOutputStream();
            var expected = new java.io.ByteArrayOutputStream();
            var rng = new Random(1019 + corner);
            for (int k = 0; k < 160; ++k) {
                if (rng.nextInt(3) != 0) {
                    source.writeBytes(pair);
                    expected.write(pair, 0, 100);
                } else {
                    byte[] ordinary = new byte[100];
                    rng.nextBytes(ordinary);
                    ByteBuffer.wrap(ordinary).order(ByteOrder.nativeOrder()).putInt(96, k % 4);
                    source.writeBytes(ordinary);
                    expected.writeBytes(ordinary);
                }
            }
            if (!Arrays.equals(TerrainCodec.singleSheets(source.toByteArray()), expected.toByteArray()))
                throw new AssertionError("section run");
            // A custom sprite can be classified by the world after upload
            // staging, when the source mesh and contact indices are immutable.
            // Shrink only the writable view and keep its prefix and suffix.
            byte[] input = source.toByteArray();
            var order = new java.io.ByteArrayOutputStream();
            byte[] result = expected.toByteArray();
            for (int pass = 0; pass < 2; ++pass) {
                for (int at = 0; at < result.length; at += 100) {
                    int kind = ByteBuffer.wrap(result).order(ByteOrder.nativeOrder()).getInt(at + 96);
                    if (((kind & 1023) == 0x304) == (pass == 1)) order.write(result, at, 100);
                }
            }
            for (boolean direct : new boolean[]{false, true}) {
                int n = input.length + 19;
                var view = (direct ? ByteBuffer.allocateDirect(n) : ByteBuffer.allocate(n)).order(ByteOrder.nativeOrder());
                view.put(6, (byte)19).put(n - 12, (byte)25).position(7).put(input).flip().position(7);
                TerrainCodec.groupPanels(view);
                var got = new byte[view.remaining()];
                if (view.position() != 7 || view.get(6) != 19) throw new AssertionError("prefix");
                view.get(got).clear();
                if (!Arrays.equals(got, order.toByteArray()) || view.get(n - 12) != 25)
                    throw new AssertionError("late classification");
            }
        }
    }

    private static void owners() {
        Object oak = new Object(), birch = new Object();
        for (int offset : new int[]{-1, 0, 1}) for (int turn = 0; turn < 4; ++turn)
            for (int winding : new int[]{1,-1}) for (boolean compact : new boolean[]{false,true}) {
                var index = new CanopyFaces();
                int[] data = new int[32];
                var bytes = ByteBuffer.allocateDirect(124).order(ByteOrder.LITTLE_ENDIAN);
                // A centre at the bucket tie, including compact quantisation
                // and an overhang beyond the origin or far section wall.
                float x = offset + .031249f;
                int ox = offset < 0 ? 0 : 15, oy=12, oz=6;
                int origin = ox | oy<<4 | oz<<8;
                int at = 9;
                for (int i=0; i<4; ++i) {
                    float u = i==1 || i==2 ? 1 : 0, v = i>1 ? 1 : 0;
                    float[] fields = {x+u-.5f, .813f-v*.66f, .125f+.5f*u, 0,
                                      .317f+.13f*u, .087f+.061f*v};
                    int pos = at + 24*((turn+winding*i)&3);
                    for (int j=0;j<fields.length;++j) if (j != 3) {
                        float f = fields[j];
                        data[8*i+j] = Float.floatToIntBits(f);
                        f += j==0 ? ox : j==1 ? oy : j==2 ? oz : 0;
                        if (compact) f = Math.round(f*32768)/32768f;
                        bytes.putFloat(pos + 4*(j<3?j:j-1), f);
                    }
                }
                index.add(oak,data,false);
                index.add(birch,data,true);
                index.add(oak,new int[4],true);
                if (!index.maybeSupport(bytes,at) || index.size()!=2 ||
                    index.find(bytes,at,k -> k==origin ? oak : null)!=origin ||
                    index.find(bytes,at,k -> k==origin ? birch : null)!=(origin | CanopyFaces.SUPPORT | 2<<CanopyFaces.ORDER_SHIFT) ||
                    index.find(bytes,at,k -> k!=origin ? oak : null)!=-1)
                    throw new AssertionError("owner " + offset + "/" + turn + "/" + winding + "/" + compact);
                TerrainCodec.restoreTint(bytes, at, 4, (i,j,k,water) -> {
                    if (water || i!=ox || j!=oy || k!=oz) throw new AssertionError("wrong tint cell");
                    return 0x271951;
                }, origin);
                if ((bytes.getInt(at+20)&0xffffff)!=0x511927) throw new AssertionError("owner tint");
                for (int k : new int[]{0,12,16,48,72}) {
                    float v=bytes.getFloat(at+k);
                    bytes.putFloat(at+k, v+.0005f);
                    if (index.find(bytes,at,i -> oak)!=-1) throw new AssertionError("false match " + k);
                    bytes.putFloat(at+k,v);
                }
                if (bytes.position()!=0) throw new AssertionError("cursor changed");
            }
        for (int m : new int[]{4, 0x104, 0x50204, 0x00400204, 0x6e6004})
            if (BlockMaterial.panel(m)) throw new AssertionError("unrelated material " + m);
    }

    private static void compactRuns() {
        Random rng = new Random(6814);
        for (boolean direct : new boolean[]{true,false}) for (int trial=0; trial<60; ++trial) {
            int n = trial==0 ? 0 : rng.nextInt(3000);
            byte[] input = new byte[100*n+15];
            rng.nextBytes(input);
            byte[] expected = input.clone();
            var reference = ByteBuffer.wrap(expected).order(ByteOrder.nativeOrder());
            var tagged = new TerrainCodec.ModelRuns(n);
            var groups = new java.util.TreeMap<Integer, java.util.ArrayList<Integer>>();
            for (int i=0;i<n;++i) {
                int cell = switch(rng.nextInt(9)) {
                    case 0 -> 0;
                    case 1 -> 4095;
                    case 2,3 -> rng.nextInt(64);
                    default -> -1;
                };
                if (cell>=0) {
                    tagged.add(i,cell,i%2==0 ? 32768-i%23 : 0);
                    ByteBuffer.wrap(input).order(ByteOrder.nativeOrder())
                            .putInt(7+100*i+96, i%2==0 ? 0x200 : 0x704);
                }
                groups.computeIfAbsent(cell,k->new java.util.ArrayList<>()).add(i);
            }
            int out = 7;
            for (var g:groups.entrySet()) {
                boolean first = g.getKey()>=0;
                if (first) g.getValue().sort(java.util.Comparator.comparingInt(
                        i -> i%2==0 ? 32768-i%23 : 0));
                for (int i:g.getValue()) {
                    System.arraycopy(input,7+100*i,expected,out,100);
                    if(first) reference.putInt(out+96,reference.getInt(out+96)|0x8000);
                    first=false;
                    out+=100;
                }
            }
            var b = (direct ? ByteBuffer.allocateDirect(input.length) : ByteBuffer.allocate(input.length))
                    .order(ByteOrder.nativeOrder());
            b.put(input).position(7).limit(7+100*n);
            tagged.gather(b);
            if(b.position()!=7 || b.limit()!=7+100*n) throw new AssertionError("altered slice");
            byte[] got = new byte[input.length];
            b.clear().get(got);
            if(!Arrays.equals(expected,got)) throw new AssertionError("compact sort "+trial);
        }
    }

    public static void main(String[] args) {
        compactRuns();
        owners();
        sheets();
        var rng = new Random(9219);
        for (int test = 0; test < 100; ++test) {
            boolean direct = test%2==1;
            int n = 64+test, prefix = test%11;
            byte[] src = new byte[prefix+100*n+17];
            rng.nextBytes(src);
            var buf = ByteBuffer.wrap(src).order(ByteOrder.LITTLE_ENDIAN);
            int count = 0;
            for (int p = prefix; p < prefix+100*n; p += 100) {
                int m = rng.nextInt(100)<test ? (rng.nextBoolean()?0x704:0x204) : rng.nextBoolean()?0x104:3;
                if (m==0x704 || m==0x204) ++count;
                buf.putInt(p+96,m);
            }
            byte[] after = src.clone();
            ByteBuffer dst = direct ? ByteBuffer.allocateDirect(src.length).put(src) : ByteBuffer.wrap(after);
            dst.order(ByteOrder.LITTLE_ENDIAN).position(prefix).limit(prefix+100*n);
            TerrainCodec.groupPanels(dst);
            if (dst.position()!=prefix || dst.limit()!=prefix+100*n) throw new AssertionError("Buffer state changed");
            dst.clear().get(after);
            byte[] expected = src.clone();
            int to = prefix;
            if (count>=8) for (int m = 0; m < 2; m++)
                for (int p = prefix; p < prefix+100*n; p += 100)
                    if ((buf.getInt(p+96)==0x704 || buf.getInt(p+96)==0x204)==(m==1)) {
                        System.arraycopy(src,p,expected,to,100);
                        to += 100;
                    }
            if (!Arrays.equals(after,expected)) throw new AssertionError("Partition changed packed vertices");
        }
        System.out.println("PASS model ownership, two-sided sheets and stable partition of annotated sections, direct and heap");
    }
}
