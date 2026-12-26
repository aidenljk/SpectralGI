package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

/** CPU regression for terrain capture. Optionally pass a local 1.21.1 client.jar
 * to verify the two stock sprite fingerprints. No game or GPU is required. */
public final class TorchCaptureTest {
    private static final int W = 1024, H = 512, NORMAL = 0x98005, SOUL = 0x95005;
    private static final TorchCapture.Sprite FIRE = new TorchCapture.Sprite(304, 464, true, true);
    private static final TorchCapture.Sprite BLUE = new TorchCapture.Sprite(144, 432, true, true);
    private static final TorchCapture ATLAS = TorchCapture.create(W, H, FIRE, BLUE);
    private static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("spectralgi.torchFlame", "true"));
    private static int cases;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static ByteBuffer mem(int bytes) {
        return ByteBuffer.allocate(bytes).order(ByteOrder.nativeOrder());
    }
    private record Quad(int face, int material, ByteBuffer vertices) {}

    // Independent parameterisation in the fixture's local orthogonal frame.
    // Face 0 is the exposed base, 1 the cap. Make every cyclic origin occur.
    private static List<Quad> model(int x, int y, int z, int pose, int material, int turn, int color, boolean inset) {
        int dx = switch (pose) { case 2 -> -1; case 3, 4 -> 0; default -> 1; };
        int dz = pose == 3 ? 1 : pose == 4 ? -1 : 0;
        double a = pose == 0 ? 0 : Math.PI / 8, c = Math.cos(a), s = Math.sin(a);
        double bx = x + .5 - (pose == 0 ? 0 : dx * .5), bz = z + .5 - (pose == 0 ? 0 : dz * .5);
        double by = y + (pose == 0 ? 0 : 3.5 / 16);
        var tile = material == SOUL ? BLUE : FIRE;
        List<Quad> model = new ArrayList<>();
        for (int face = 0; face < 6; ++face) {
            var q = mem(96);
            for (int i = 0; i < 4; ++i) {
                int corner = (i + face + turn) & 3, u = corner < 2 ? -1 : 1, v = corner == 0 || corner == 3 ? -1 : 1;
                int nx = face == 2 ? 1 : face == 3 ? -1 : 0, nz = face == 4 ? 1 : face == 5 ? -1 : 0;
                double l = face < 2 ? u : nx + 8 * u * nz;
                double h = face < 2 ? 10 * face : 8 * (1 - v);
                double r = face < 2 ? (face == 0 ? -v : v) : nz - 8 * u * nx;
                double along = l * c + h * s;
                q.putFloat((float)(bx + (dx * along - dz * r) / 16));
                q.putFloat((float)(by + (h * c - l * s) / 16));
                q.putFloat((float)(bz + (dz * along + dx * r) / 16));
                float radius = (face < 2 ? 1 : 8) * (inset ? 1 - 4f / W : 1);
                q.putFloat((tile.x() + 8 + u * radius) / W);
                q.putFloat((tile.y() + (face == 0 ? 14 : face == 1 ? 7 : 8) + v * radius) / H);
                q.putInt(color);
            }
            model.add(new Quad(face, material, q.flip()));
        }
        return model;
    }

    private static short uv(float sample, float centre) {
        boolean above = sample > centre;
        return (short)((Math.round(sample * 32768) + (above ? -1 : 1)) | (above ? 32768 : 0));
    }

    private static ByteBuffer encode(List<Quad> quads, boolean compact) {
        int stride = compact ? 20 : 32;
        ByteBuffer b = mem(8 + quads.size() * 4 * stride).putLong(-1);
        for (var quad : quads) {
            var q = quad.vertices;
            for (int at = 0; at < 96; at += 24) {
                if (!compact) {
                    b.put(q.array(), at, 12).putInt(q.getInt(at + 20)).put(q.array(), at + 12, 8).putLong(0);
                    continue;
                }
                int high = 0, low = 0;
                for (int axis = 0; axis < 3; ++axis) {
                    int p = (int)((q.getFloat(at + 4 * axis) + 8) * 32768f);
                    high |= (p >>> 10 & 1023) << (10 * axis);
                    low |= (p & 1023) << (10 * axis);
                }
                b.putInt(high).putInt(low).putInt(q.getInt(at + 20));
                b.putShort(uv(q.getFloat(at + 12), (q.getFloat(12) + q.getFloat(60)) / 2));
                b.putShort(uv(q.getFloat(at + 16), (q.getFloat(16) + q.getFloat(64)) / 2)).putInt(0);
            }
        }
        return b.flip().position(8);
    }

    private static byte[] decode(List<Quad> quads, ByteBuffer data, boolean compact, TorchCapture atlas) {
        int[] next = {0};
        TerrainCodec.Atlas lookup = (u, v, fallback) -> quads.get(next[0]++).material;
        return compact ? TerrainCodec.compact(data, 4, lookup, atlas)
                : TerrainCodec.vanilla(data, quads.size(), 32, 0, 16, 12, 4, lookup, atlas);
    }

    private static void verify(List<Quad> models, TorchCapture atlas, List<Quad> accepted, String message) {
        for (boolean compact : new boolean[]{false, true}) {
            ++cases;
            var data = encode(models, compact);
            var original = data.array().clone();
            byte[] raw = decode(models, data, compact, null);
            byte[] output = decode(models, data, compact, atlas);
            check(data.position() == 8 && Arrays.equals(data.array(), original), message + " disturbed source");
            int dest = 0;
            for (int i = 0; i < models.size(); i++) {
                var q = models.get(i);
                boolean changed = ENABLED && q.face != 0 && accepted.contains(q);
                boolean same = Arrays.equals(raw, 100 * i, 100 * i + 100, output, dest, dest + 100);
                check(changed != same, message + " compact=" + compact + " face=" + q.face + " q=" + i);
                dest += 100 * (changed && q.face == 1 ? TorchFlame.HEAD_QUADS : 1);
            }
            check(dest == output.length, message + " wrong face count");
        }
    }

    private static void mixed() {
        for (int turn = 0; turn < 4; ++turn) for (boolean inset : new boolean[]{false, true}) {
            var valid = new ArrayList<Quad>();
            for (int pose = 0; pose < 5; ++pose) {
                valid.addAll(model(0, 0, 3 * pose, pose, NORMAL, turn, -1, inset));
                valid.addAll(model(15, 15, 15 - 3 * pose, pose, SOUL, turn, 0xffe5e5e5, inset));
            }
            var layer = new ArrayList<>(valid);
            layer.addAll(model(3, 4, 5, 2, 0x92005, turn, -1, inset));   // redstone
            layer.addAll(model(4, 4, 5, 0, 0xb8005, turn, -1, inset));   // authored
            layer.addAll(model(5, 4, 5, 3, 0x1405, turn, -1, inset));    // lit solid
            Collections.shuffle(layer, new Random(57 + turn));
            verify(layer, ATLAS, valid, "shuffled models");
        }
    }

    private static List<Quad> fixture() { return model(3, 6, 7, 2, NORMAL, 0, -1, true); }
    private static void reject(List<Quad> bad, String message) {
        // A damaged model may share its layer with a complete one.
        var good = model(9, 6, 7, 4, SOUL, 2, -1, true);
        bad.addAll(good);
        Collections.shuffle(bad, new Random(200));
        verify(bad, ATLAS, good, message);
    }

    private static void damaged() {
        for (int f = 0; f < 6; ++f) {
            var missing = fixture();
            missing.remove(f);
            reject(missing, "partial " + f);
            var duplicate = fixture();
            duplicate.add(duplicate.get(f));
            reject(duplicate, "duplicate " + f);
            var mixed = fixture();
            mixed.set(f, model(3, 6, 7, 2, SOUL, 0, -1, true).get(f));
            reject(mixed, "mixed " + f);
            var shifted = fixture();
            shifted.get(f).vertices.putFloat(4, 6.123f);
            reject(shifted, "position " + f);
            var custom = fixture();
            var q = custom.get(f).vertices;
            q.putFloat(12, q.getFloat(12) + .25f / W);
            reject(custom, "UV " + f);
        }
        for (int color : new int[]{0xff0088ff, 0xff444444, 0x77ffffff, 0xffe5e5e5}) {
            var layer = fixture();
            layer.get(2).vertices.putInt(20, color);
            reject(layer, "tint " + color);
        }
        var extra = fixture();
        extra.add(new Quad(3, 4, extra.get(3).vertices));
        reject(extra, "extra foreign face");
        var displaced = fixture();
        displaced.set(4, model(3, 6, 7, 1, NORMAL, 0, -1, true).get(4));
        reject(displaced, "pose");
        var changed = fixture();
        changed.get(3).vertices.putFloat(0, Float.NaN);
        reject(changed, "non-finite");
        var replaced = new TorchCapture.Sprite(FIRE.x(), FIRE.y(), true, false);
        verify(fixture(), TorchCapture.create(W, H, replaced, BLUE), List.of(), "wall override");
        verify(fixture(), TorchCapture.create(W, H, null, BLUE), List.of(), "map override");
        verify(fixture(), TorchCapture.create(W, H, BLUE, FIRE), List.of(), "atlas reload");
    }

    private static void sprites(String path) throws Exception {
        ImageIO.setUseCache(false);
        try (var jar = new ZipFile(path)) {
            for (var name : List.of("torch", "soul_torch")) {
                String id = "minecraft:block/" + name;
                try (var stream = jar.getInputStream(jar.getEntry("assets/minecraft/textures/block/" + name + ".png"))) {
                    var image = ImageIO.read(stream);
                    int[] abgr = image.getRGB(0, 0, 16, 16, null, 0, 16);
                    for (int i = 0; i < abgr.length; ++i) {
                        int p = abgr[i];
                        abgr[i] = (p & 0xff00ff00) | (p & 255) << 16 | (p >>> 16 & 255);
                    }
                    java.util.function.IntBinaryOperator pixel = (x, y) -> abgr[x + 16 * y];
                    check(TorchCapture.stock(id, 16, 16, pixel), name);
                    check(!TorchCapture.stock("example:block/" + name, 16, 16, pixel), "namespace");
                    check(!TorchCapture.stock(id, 16, 32, pixel), "animated strip");
                    abgr[0] ^= 0xeac834;
                    check(TorchCapture.stock(id, 16, 16, pixel), "transparent padding");
                    abgr[7 + 16 * 6] ^= 1;
                    check(!TorchCapture.stock(id, 16, 16, pixel), "altered colour");
                    abgr[7 + 16 * 6] ^= 0x01000001;
                    check(!TorchCapture.stock(id, 16, 16, pixel), "altered alpha");
                }
            }
        }
        System.out.println("PASS stock sprites, colour, alpha, dimensions and namespace");
    }

    public static void main(String[] args) throws Exception {
        check((ATLAS != null) == ENABLED, "property");
        check(!TorchCapture.stock("minecraft:block/torch", 16, 16, (x, y) -> -1), "custom sprite");
        if (args.length != 0) sprites(args[0]);
        mixed();
        damaged();
        System.out.println("PASS " + cases + " terrain checks, torchFlame=" + ENABLED);
    }
}
