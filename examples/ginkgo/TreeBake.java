import dev.spectralgi.SceneSnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Stream garden sections from a snapshot, optionally including the whole scene. No game or GPU needed. */
public final class TreeBake {
    static void write(FileChannel channel, ByteBuffer bytes) throws java.io.IOException {
        while (bytes.hasRemaining()) channel.write(bytes);
    }

    public static void main(String[] args) throws Exception {
        var scene = SceneSnapshot.load(Path.of(args[0]));
        boolean all = args[args.length - 1].equals("--all");
        if (args.length == (all ? 4 : 3)) {
            try (var pixels = FileChannel.open(Path.of(args[2]), StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE_NEW)) {
                write(pixels, scene.atlas.duplicate().clear().limit(Math.multiplyExact(scene.atlasW * 4, scene.atlasH)));
            }
        }
        try (var out = FileChannel.open(Path.of(args[1]), StandardOpenOption.WRITE,
                StandardOpenOption.CREATE_NEW)) {
            var header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            int rows = scene.atlasUvRows > 0 ? scene.atlasUvRows : scene.atlasH;
            write(out, header.putInt(scene.atlasW).putInt(rows).flip());
            for (var section : scene.sections) {
                // World space, including one block of overhang at the section boundary.
                if (!all && (section.x() < 55 || section.x() > 61 || section.z() < 49 || section.z() > 54
                        || section.y() < 9 || section.y() > 11)) continue;
                int count = section.count();
                write(out, header.clear().putInt(section.x()).putInt(section.y())
                        .putInt(section.z()).putInt(count).flip());
                write(out, section.quads().duplicate().clear().limit(Math.multiplyExact(100, count)));
            }
        }
    }
}
