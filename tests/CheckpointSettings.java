import java.io.*;
import java.nio.file.*;
import java.util.zip.GZIPInputStream;

/** Prints the settings stored in a checkpoint's signature (RenderCheckpoint: "{k=v, ...}@WxH") and its counters. */
public final class CheckpointSettings {
    public static void main(String[] a) throws Exception {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(Path.of(a[0])), 1 << 16)))) {
            int magic = in.readInt(), version = in.readInt();
            String sig = in.readUTF();
            int pass = in.readInt(), iteration = in.readInt(); double seconds = in.readDouble();
            System.out.printf("magic %08x version %d pass %d iteration %d seconds %.1f%n", magic, version, pass, iteration, seconds);
            if (version >= 2) System.out.printf("CPU passes %d%n", in.readInt());
            if (version >= 3) System.out.printf("CPU next seed %d GPU passes %d%n", in.readInt(), in.readInt());
            System.out.println(sig);
        }
    }
}
