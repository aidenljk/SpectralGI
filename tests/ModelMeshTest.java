package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Byte layout, local coordinates and history must agree for moving and still models. */
public final class ModelMeshTest {
    static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    static void packing() {
        var faces = new ModelMesh.Vertices();
        var region = new EntityAtlas(4096, 2048, 512);
        int[] at = {32, 8, 128, 128};
        var mesh = new ModelMesh().begin(-2, 4, 3);
        int n = 1025;
        var expected = ByteBuffer.allocate(n * 100).order(ByteOrder.nativeOrder());
        faces.color(3, 4, 5, 6);
        faces.texture(1, 1);
        for (int q = 0; q < n; q++) {
            for (int k = 0; k < 4; k++) {
                float x = (float)Math.sin(q + k), y = k * .5f, z = (q - k) * .125f;
                faces.add(x, y, z);
                int c = q % 256;
                faces.color(c, 255 - c, 178, 0);
                float u = k * .5f - .2f, v = 1 - u;
                faces.texture(u, v);
                expected.putFloat((float)(-25.3 + x + 32)).putFloat((float)(68.5 + y - 64)).putFloat((float)(52.2 + z - 48));
                expected.putFloat((32 + Math.clamp(u, 0f, .99999f) * 128) / 4096);
                expected.putFloat((2056 + Math.clamp(v, 0f, .99999f) * 128) / 2048);
                expected.putInt(0xffb20000 | (255-c) << 8 | c);
            }
            expected.putInt(q + 4);
            mesh.append(faces.data(), q * 36, q + 4, -25.3, 68.5, 52.2, at, region);
        }
        var encoded = mesh.bytes();
        check(mesh.count() == n && encoded.isDirect() && encoded.capacity() == 100 * n, "packed view");
        check(expected.flip().mismatch(encoded) < 0, "changed corner layout");
        check(faces.positions().size() == n * 4, "boat layer");
        check(faces.positions().get(17)[2] == .375f, "boat coordinate");
        mesh.truncate(5);
        check(mesh.count() == 5 && mesh.bytes().remaining() == 500, "rollback incomplete model");
        mesh.truncate(0);
        check(mesh.count() == 0, "empty");
    }

    static void motion() {
        final int sx = 1_860_001, sy = -3, sz = -1_860_001;
        final double x = 16.0 * sx + 7, y = 16.0 * sy + 9, z = 16.0 * sz + 2;
        var mesh = new ModelMesh().begin(sx, sy, sz);
        float[] local = { .125f,.75f,.5f, 0,0,1,1,1,1, .25f,.75f,.5f, 1,0,1,1,1,1,
                          .25f,.875f,.5f, 1,1,1,1,1,1, .125f,.875f,.5f, 0,1,1,1,1,1 };
        mesh.append(local, 0, 4, x, y, z, null, null);
        double[] still = mesh.motion(0, null);
        mesh.append(local, 0, 4, x + 1, y, z, null, null);
        double[] lid = mesh.motion(1, null);
        check(mesh.previous() == null, "new models should use camera motion");
        byte[] saved = new byte[200];
        mesh.bytes().get(saved);
        for (int i = 0; i < 128; i++) {
            mesh.begin(sx, sy, sz);
            mesh.append(local, 0, 4, x, y, z, null, null);
            check(still == mesh.motion(0, still), "reused history");
            mesh.append(local, 0, 4, x + 1, y, z, null, null);
            lid = mesh.motion(1, lid);
            check(mesh.previous() == null && mesh.bytes().mismatch(ByteBuffer.wrap(saved)) < 0, "stable model");
        }
        mesh.begin(sx + 1, sy - 1, sz + 1);
        mesh.append(local, 0, 4, x, y, z, null, null);
        still = mesh.motion(0, still);
        check(mesh.previous() == null, "camera section change was treated as motion");
        mesh.append(local, 0, 4, x + 1, y + .25, z, null, null);
        lid = mesh.motion(1, lid);
        var previous = mesh.previous();
        check(previous != null && previous.remaining() == 96, "one moving part needs all previous corners");
        check(previous.getFloat(0) == -8.875f && previous.getFloat(4) == 25.75f && previous.getFloat(8) == -13.5f, "previous origin");
        check(previous.getFloat(48) == -7.875f && previous.getFloat(52) == 25.75f && lid[1] == y + 1, "lid rose");
        mesh.begin(sx, sy, sz);
        for (int i = 0; i < 128; i++) mesh.append(local, 0, 4, x + i, y, z, null, null);
        var replaced = mesh.motion(0, lid);
        check(replaced.length == 128*12 && mesh.previous() == null, "changed topology starts still");
        mesh.append(local, 0, 4, x, y + 1, z, null, null);
        mesh.motion(128, still);
        check(mesh.previous().remaining() == 129 * 48 && mesh.previous().getFloat(128 * 48 + 4) == 9.75f, "growing motion stream");
    }

    public static void main(String[] args) {
        packing();
        motion();
        System.out.println("PASS model positions, material words, rollback and motion history");
    }
}
