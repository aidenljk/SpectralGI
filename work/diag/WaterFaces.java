import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/** Lists the water quads of a snapshot: horizontal faces by world height and winding (normal up / down), and others. */
public final class WaterFaces {
    static void skip(DataInputStream in) throws IOException { int n = in.readInt(); if (n > 0) in.skipNBytes(n); }
    public static void main(String[] a) throws Exception {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(Path.of(a[0])), 1 << 16)))) {
            in.readInt(); int version = in.readInt();
            in.readDouble(); in.readDouble(); in.readFloat(); in.readInt(); in.readInt();
            float[] cam = new float[32]; for (int i = 0; i < 32; ++i) cam[i] = in.readFloat();
            if (version >= 2) in.readInt();
            if (version >= 3) { in.readInt(); int hw = in.readInt(), hh = in.readInt(); in.skipNBytes(12L * hw * hh); }
            in.readInt(); in.readInt(); skip(in); in.readInt(); in.readInt(); skip(in); in.readInt(); in.readInt(); skip(in);
            System.out.printf("camera %.2f %.2f %.2f%n", cam[0], cam[1], cam[2]);
            TreeMap<String, Integer> faces = new TreeMap<>();
            int n = in.readInt();
            for (int s = 0; s < n; ++s) {
                int sx = in.readInt(), sy = in.readInt(), sz = in.readInt(), count = in.readInt();
                int len = in.readInt(); byte[] b = new byte[len]; in.readFully(b);
                ByteBuffer q = ByteBuffer.wrap(b).order(ByteOrder.nativeOrder());
                for (int i = 0; i < count; ++i) {
                    int base = i * 100;
                    if ((q.getInt(base + 96) & 255) != 3) continue;
                    float[] p = new float[12];
                    for (int v = 0; v < 4; ++v) for (int k = 0; k < 3; ++k) p[3 * v + k] = q.getFloat(base + 24 * v + 4 * k);
                    double ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2], bx = p[6] - p[0], by = p[7] - p[1], bz = p[8] - p[2];
                    double nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx, l = Math.sqrt(nx * nx + ny * ny + nz * nz);
                    if (l < 1e-9) continue;
                    ny /= l;
                    String key;
                    if (Math.abs(ny) > .92) {
                        double y = sy * 16 + (p[1] + p[4] + p[7] + p[10]) / 4;
                        boolean flat = Math.abs(p[1] - p[4]) < 1e-4 && Math.abs(p[1] - p[7]) < 1e-4 && Math.abs(p[1] - p[10]) < 1e-4;
                        key = String.format(Locale.ROOT, "horizontal y=%.4f normal %s%s", y, ny > 0 ? "up  " : "down", flat ? "" : " (sloped)");
                    } else key = String.format(Locale.ROOT, "side ny=%.2f", ny);
                    faces.merge(key, 1, Integer::sum);
                }
            }
            faces.forEach((k, v) -> System.out.println(v + "  " + k));
        }
    }
}
