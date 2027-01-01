package dev.spectralgi;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;

/** Output conversion for linear RGB with Rec.709 primaries. Never apply to guide layers or path samples. */
final class LinearRgb {
    private LinearRgb() {}

    // Intersect the segment from neutral (Y,Y,Y) to this pixel with the boundary of the positive octant.
    // Doing the subtraction in double avoids overflow even when channels have opposite signs near FLT_MAX.
    // Y <= 0 has no non-black solution with all components nonnegative.
    static void convert(float[] source, int first, float[] target, int pixels) {
        for (int i = 0, j = first; i < 3 * pixels; i += 3, j += 3) {
            float r = source[j], g = source[j + 1], b = source[j + 2];
            if (!Float.isFinite(r) || !Float.isFinite(g) || !Float.isFinite(b))
                throw new IllegalArgumentException("Nonfinite RGB at pixel " + j / 3);
            double min = Math.min(r, Math.min(g, b));
            if (min < 0) {
                double y = .2126 * r + .7152 * g + .0722 * b;
                double scale = y > 0 ? y / (y - min) : 0;
                r = (float)((r - min) * scale);
                g = (float)((g - min) * scale);
                b = (float)((b - min) * scale);
            }
            target[i] = r;
            target[i + 1] = g;
            target[i + 2] = b;
        }
    }

    // NPY 1.0, C-contiguous, with a short ASCII dictionary. Shape is
    // (height,width,3) and the first element is red at the top left.
    private static byte[] arrayHeader(int w, int h) {
        String spec = "{'descr': '<f4', 'fortran_order': False, 'shape': (" + h + ", " + w + ", 3), }";
        int total = (10 + spec.length() + 1 + 63) & ~63;
        ByteBuffer header = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        header.put((byte)0x93).put("NUMPY".getBytes(StandardCharsets.US_ASCII)).put((byte)1).put((byte)0);
        header.putShort((short)(total - 10)).put(spec.getBytes(StandardCharsets.US_ASCII));
        while (header.remaining() > 1) header.put((byte)' ');
        return header.put((byte)'\n').array();
    }

    @FunctionalInterface
    interface Rows {
        /** Fill one converted row. Row zero is at the top, as in the source EXR. */
        void map(int y, float[] output) throws IOException;
    }

    static Rows image(int w, int h, float[] rgb) throws IOException {
        if (rgb.length != RenderIO.bytes(w, h, 3)) throw new IOException("RGB pixel count");
        return (y, data) -> convert(rgb, (h - 1 - y) * 3 * w, data, w);
    }

    static void save(Path path, int w, int h, Rows rows) throws IOException {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".exr")) {
            ExrWriter.writeColor(path, w, h, rows, true);
            return;
        }
        // Both are little-endian interleaved float RGB. PFM starts at the bottom.
        boolean numpy = name.endsWith(".npy");
        if (!numpy && !name.endsWith(".pfm"))
            throw new IllegalArgumentException("Expected .exr, .pfm or .npy for linear RGB");
        RenderIO.create(path, out -> {
            if (numpy) out.write(arrayHeader(w,h));
            else out.write(("PF\n" + w + " " + h + "\n-1.0\n").getBytes(StandardCharsets.US_ASCII));
            ByteBuffer bytes = ByteBuffer.allocate(12 * w).order(ByteOrder.LITTLE_ENDIAN);
            FloatBuffer row = bytes.asFloatBuffer();
            float[] data = new float[3 * w];
            for (int y = 0; y < h; ++y) {
                rows.map(numpy ? y : h - 1 - y, data);
                row.put(0, data);
                out.write(bytes.array());
            }
        });
    }
}
