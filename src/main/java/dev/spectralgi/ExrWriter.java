package dev.spectralgi;

import java.io.EOFException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.FloatBuffer;
import java.nio.file.Path;

/** Minimal OpenEXR writer: scanline, uncompressed, 32-bit float B/G/R or A/B/G/R (raw HDR, linear). */
final class ExrWriter {
    private ExrWriter() {}

    /** rgb: width*height*3 floats, row 0 = bottom (renderer order); EXR rows are written top first. */
    static void write(Path file, int width, int height, float[] rgb) throws IOException {
        write(file, width, height, FloatBuffer.wrap(rgb), 3);
    }

    static void writeWaterPath(Path file, int width, int height, float[] water) throws IOException {
        write(file, width, height, FloatBuffer.wrap(water), 1);
    }

    static void writeReconstruction(Path file, int width, int height) throws IOException {
        var pixels = ByteBuffer.allocateDirect(RenderIO.bytes(width, height, 12)).order(ByteOrder.nativeOrder());
        NativeBridge.readReconstructed(pixels, width, height);
        write(file, width, height, pixels.asFloatBuffer(), 3);
    }

    static void writeRgba(Path file, int width, int height, FloatBuffer rgba) throws IOException {
        write(file, width, height, rgba, 4);
    }

    private static void write(Path file, int width, int height, FloatBuffer data, int channels) throws IOException {
        write(file, width, height, data, channels, null, false);
    }

    static void writeColor(Path file, int width, int height, float[] rgb, boolean create) throws IOException {
        writeColor(file, width, height, LinearRgb.image(width, height, rgb), create);
    }

    static void writeColor(Path file, int width, int height, LinearRgb.Rows rows, boolean create) throws IOException {
        write(file, width, height, null, 3, rows, create);
    }

    private static void write(Path file, int width, int height, FloatBuffer data, int channels,
                              LinearRgb.Rows convert, boolean create) throws IOException {
        int values = RenderIO.bytes(width, height, channels);
        if (convert == null && data.remaining() != values) throw new IOException("EXR pixel count");
        ByteBuffer h = header(width, height, channels).data();
        final int headerBytes = h.position();
        final long rowBytes = 8L + channels * 4L * width;
        final long first = headerBytes + 8L * height;
        RenderIO.Writer writer = out -> {
            out.write(h.array(), 0, headerBytes);
            ByteBuffer table = ByteBuffer.allocate(8 * height).order(ByteOrder.LITTLE_ENDIAN);
            for (int y = 0; y < height; ++y) table.putLong(first + y * rowBytes);
            out.write(table.array());
            ByteBuffer row = ByteBuffer.allocate((int)rowBytes).order(ByteOrder.LITTLE_ENDIAN);
            float[] mapped = convert == null ? null : new float[3 * width];
            for (int y = 0; y < height; ++y) {
                row.clear(); row.putInt(y); row.putInt(channels * 4 * width);
                int src = (height - 1 - y) * width;
                if (mapped != null) convert.map(y, mapped);
                for (int c = channels - 1; c >= 0; --c)
                    for (int x = 0; x < width; ++x)
                        row.putFloat(mapped == null ? data.get(data.position() + channels * (src + x) + c)
                                                   : mapped[3 * x + c]);
                out.write(row.array());
            }
        };
        if (create) RenderIO.create(file, writer);
        else RenderIO.replace(file, false, writer);
    }

    private record Header(ByteBuffer data, int dimensions) {}

    private static Header header(int width, int height, int channels) {
        ByteBuffer h = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(20000630).putInt(2);
        attribute(h, "channels", "chlist", channels * 18 + 1);
        for (int c = channels - 1; c >= 0; --c) {
            h.put((byte)(channels == 1 ? 'Y' : "RGBA".charAt(c))).put((byte)0).putInt(2).putInt(0).putInt(1).putInt(1);
        }
        h.put((byte)0);
        attribute(h, "compression", "compression", 1); h.put((byte)0);
        attribute(h, "dataWindow", "box2i", 16);
        int dimensions = h.position() + 8;
        h.putInt(0).putInt(0).putInt(width - 1).putInt(height - 1);
        attribute(h, "displayWindow", "box2i", 16); h.putInt(0).putInt(0).putInt(width - 1).putInt(height - 1);
        attribute(h, "lineOrder", "lineOrder", 1); h.put((byte)0);
        attribute(h, "pixelAspectRatio", "float", 4); h.putFloat(1f);
        attribute(h, "screenWindowCenter", "v2f", 8); h.putFloat(0f).putFloat(0f);
        attribute(h, "screenWindowWidth", "float", 4); h.putFloat(1f);
        h.put((byte)0);
        return new Header(h, dimensions);
    }

    /** Foreign attributes, compressed and tiled EXRs need an EXR library. */
    static FilmImage read(Path path, int channels) throws IOException {
        try (FileChannel file = FileChannel.open(path)) {
            Scanlines rows = new Scanlines(file, path, channels);
            int stride = rows.w * channels;
            float[] data = new float[stride * rows.h];
            for (int y = 0; y < rows.h; y++)
                rows.read(y, data, (rows.h - 1 - y) * stride);
            return new FilmImage(rows.w, rows.h, channels, data);
        }
    }

    static void convertRgb(Path path, Path out) throws IOException {
        try (FileChannel file = FileChannel.open(path)) {
            Scanlines rows = new Scanlines(file, path, 3);
            LinearRgb.save(out, rows.w, rows.h, (y, data) -> {
                rows.read(y, data, 0);
                LinearRgb.convert(data, 0, data, rows.w);
            });
        }
    }

    /** Bound memory by one row and the offset table. Validate every
     * offset before allowing PFM to consume scanlines bottom first. */
    private static final class Scanlines {
        final FileChannel file;
        final int w, h, channels;
        private final long first;
        private final ByteBuffer row;
        private int next;

        Scanlines(FileChannel file, Path path, int channels) throws IOException {
            this.file = file;
            this.channels = channels;
            Header layout = header(1, 1, channels);
            int length = layout.data().position();
            ByteBuffer buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
            fill(file, buffer);
            w = buffer.getInt(layout.dimensions()) + 1;
            h = buffer.getInt(layout.dimensions() + 4) + 1;
            RenderIO.bytes(w, h, 16);
            if (!buffer.equals(header(w, h, channels).data().flip()))
                throw new IOException("Expected a SpectralGI " + (channels == 1 ? "Y" : channels == 3 ? "RGB" : "RGBA") + " EXR: " + path);

            int rowBytes = 8 + 4 * channels * w;
            first = length + 8L * h;
            if (file.size() != first + (long)rowBytes * h) throw new IOException("Invalid EXR file length");
            ByteBuffer table = ByteBuffer.allocate(8 * h).order(ByteOrder.LITTLE_ENDIAN);
            fill(file, table);
            for (int y = 0; y < h; y++)
                if (table.getLong() != first + (long)y * rowBytes) throw new IOException("Invalid EXR offset " + y);

            row = ByteBuffer.allocate(rowBytes).order(ByteOrder.LITTLE_ENDIAN);
        }

        void read(int y, float[] data, int start) throws IOException {
            if (y != next) file.position(first + (long)y * row.capacity());
            fill(file, row);
            next = y + 1;
            if (row.getInt() != y || row.getInt() != row.capacity() - 8)
                throw new IOException("Invalid EXR scanline " + y);
            for (int c = channels - 1; c >= 0; c--) for (int x = 0; x < w; x++) {
                float v = row.getFloat();
                if (!Float.isFinite(v)) throw new IOException("Nonfinite EXR value at " + x + "," + y);
                data[start + channels * x + c] = v;
            }
        }
    }

    private static void fill(FileChannel input, ByteBuffer buffer) throws IOException {
        buffer.clear();
        while (buffer.hasRemaining()) if (input.read(buffer) < 0) throw new EOFException("Truncated EXR");
        buffer.flip();
    }

    private static void attribute(ByteBuffer h, String name, String type, int size) {
        h.put(name.getBytes(StandardCharsets.US_ASCII)).put((byte)0).put(type.getBytes(StandardCharsets.US_ASCII)).put((byte)0).putInt(size);
    }
}
