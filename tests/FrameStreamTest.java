package dev.spectralgi;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.zip.GZIPOutputStream;

/** 125 MiB of uncompressed changes, with a 12 MiB direct-memory limit. */
public final class FrameStreamTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    private static void record(Path file, int count, boolean legacy, int invalid) throws IOException {
        try (var out = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(Files.newOutputStream(file), 65536)))) {
            if (!legacy) out.writeInt(FrameStream.V2);
            byte[] bytes = new byte[1024 * 100];
            for (int i = 0; i < count; ++i) {
                out.writeFloat(invalid == 1 && i == 2 ? 0 : i / 128f);
                if (!legacy) out.writeInt(32);
                for (int k = 0; k < 32; ++k) out.writeFloat(k == 0 ? i : 0);
                out.writeDouble(i);
                out.writeDouble(-i);
                out.writeFloat(1);
                out.writeInt(1);
                out.writeInt(i & 3);
                out.writeInt(4);
                out.writeInt(5);
                int size = i == count - 1 ? 0 : bytes.length;
                out.writeInt(invalid == 2 ? -1 : size / 100);
                out.writeInt(size);
                bytes[0] = (byte)i;
                out.write(bytes, 0, size);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), "capture-");
        Path file = dir.resolve("frames.bin.gz");
        SceneEdits.CameraEdit edit = (camera, ox, oz) -> {
            check(ox == camera[0] && oz == -camera[0], "wrong frame origin in camera edit");
            camera[1] = 10f;
            return camera;
        };
        check(FrameStream.inspect(dir, edit).frames() == 0, "absent");
        for (boolean legacy : new boolean[]{true, false}) {
            int n = legacy ? 32 : 1281;
            record(file, n, legacy, 0);
            var info = FrameStream.inspect(dir, edit);
            check(info.frames() == n && info.duration() == (n - 1) / 128f, "duration");
            if (legacy) check(!info.views().equals(FrameStream.inspect(dir, SceneEdits.CameraEdit.IDENTITY).views()), "view identity");
            try (var frames = new FrameStream(dir, edit)) {
                var uploads = new ArrayList<Integer>();
                for (int first = 0; first < n; first += 16) {
                    int last = Math.min(first + 15, n - 1);
                    uploads.clear();
                    var view = frames.advance(last / 128f, section -> {
                        int id = section.count() == 0 ? -1 : section.quads().get(0) & 255;
                        uploads.add(id);
                        check(section.count() == 0 || (id & 3) == section.x(), "key");
                    });
                    check(view.camera()[0] == last && view.camera()[1] == 10 && view.originZ() == -last, "view");
                    check(uploads.size() == Math.min(4, last - first + 1), "coalescing");
                    check(uploads.getLast() == (last == n - 1 ? -1 : last & 255), "last change");
                }
                check(frames.advance(1e3f, c -> { throw new AssertionError("extra section"); })
                        .camera()[0] == n - 1, "hold");
            }
        }
        for (int invalid : new int[]{1, 2}) {
            record(file, 3, false, invalid);
            try { FrameStream.inspect(dir, edit); throw new AssertionError("invalid recording"); }
            catch (IOException expected) { }
        }
        System.out.println("PASS frame stream, legacy, coalescing and deletion");
    }
}
