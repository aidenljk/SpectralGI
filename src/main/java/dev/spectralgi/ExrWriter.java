package dev.spectralgi;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Minimal OpenEXR writer: scanline, uncompressed, 32-bit float B/G/R (raw HDR, linear). */
final class ExrWriter {
    private ExrWriter() {}

    /** rgb: width*height*3 floats, row 0 = bottom (renderer order); EXR rows are written top first. */
    static void write(Path file, int width, int height, float[] rgb) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        ByteBuffer h = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(20000630).putInt(2);
        attribute(h, "channels", "chlist", 3 * 18 + 1);
        for (String c : new String[]{"B", "G", "R"}) { h.put(c.getBytes(StandardCharsets.US_ASCII)).put((byte)0).putInt(2).putInt(0).putInt(1).putInt(1); }
        h.put((byte)0);
        attribute(h, "compression", "compression", 1); h.put((byte)0);
        attribute(h, "dataWindow", "box2i", 16); h.putInt(0).putInt(0).putInt(width - 1).putInt(height - 1);
        attribute(h, "displayWindow", "box2i", 16); h.putInt(0).putInt(0).putInt(width - 1).putInt(height - 1);
        attribute(h, "lineOrder", "lineOrder", 1); h.put((byte)0);
        attribute(h, "pixelAspectRatio", "float", 4); h.putFloat(1f);
        attribute(h, "screenWindowCenter", "v2f", 8); h.putFloat(0f).putFloat(0f);
        attribute(h, "screenWindowWidth", "float", 4); h.putFloat(1f);
        h.put((byte)0);
        final int headerBytes = h.position();
        final long rowBytes = 8L + 3L * 4 * width;
        final long first = headerBytes + 8L * height;
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(file), 1 << 20)) {
            out.write(h.array(), 0, headerBytes);
            ByteBuffer table = ByteBuffer.allocate(8 * height).order(ByteOrder.LITTLE_ENDIAN);
            for (int y = 0; y < height; ++y) table.putLong(first + y * rowBytes);
            out.write(table.array());
            ByteBuffer row = ByteBuffer.allocate((int)rowBytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int y = 0; y < height; ++y) {
                row.clear(); row.putInt(y); row.putInt(3 * 4 * width);
                int src = (height - 1 - y) * width;
                for (int c = 2; c >= 0; --c) for (int x = 0; x < width; ++x) row.putFloat(rgb[3 * (src + x) + c]);
                out.write(row.array());
            }
        }
    }

    private static void attribute(ByteBuffer h, String name, String type, int size) {
        h.put(name.getBytes(StandardCharsets.US_ASCII)).put((byte)0).put(type.getBytes(StandardCharsets.US_ASCII)).put((byte)0).putInt(size);
    }
}
