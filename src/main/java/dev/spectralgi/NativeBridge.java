package dev.spectralgi;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** JNI entry points. All OpenGL interop calls belong on the thread owning the GL context. */
public final class NativeBridge {
    private static final String RESOURCE = "/native/windows-x86_64/";
    private static boolean libraryLoaded;
    private NativeBridge() {}

    public static synchronized void load() {
        try {
            if (!libraryLoaded) {
                byte[] library = resource("spectralgi.dll");
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(library);
                Path cache = Path.of(".spectralgi", "native", HexFormat.of().formatHex(digest)).toAbsolutePath();
                Files.createDirectories(cache);
                Path dll = cache.resolve("spectralgi.dll");
                if (!Files.isRegularFile(dll) || !MessageDigest.isEqual(digest,
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dll)))) {
                    Path stage = Files.createTempFile(cache, "staging-", ".dll");
                    try {
                        Files.write(stage, library);
                        Files.move(stage, dll, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(stage);
                    }
                }
                System.load(dll.toString());
                libraryLoaded = true;
            }
            init(resource("pathtrace.ptx"));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not load the SpectralGI native renderer", e);
        }
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = NativeBridge.class.getResourceAsStream(RESOURCE + name)) {
            if (in == null) throw new IOException("Missing mod resource " + RESOURCE + name);
            return in.readAllBytes();
        }
    }

    public static native void init(byte[] ptx);
    public static native void atlas(int width, int height, ByteBuffer rgba);
    public static native void section(int sx, int sy, int sz, ByteBuffer quads, int count);
    public static native void remove(int sx, int sy, int sz);
    public static native void reset();
    public static native double render(int glPbo, int width, int height, float[] camera,
                                       int flags, int bounces, int photonGrid);
    public static native void readback(ByteBuffer rgba);
    public static native void readLinear(ByteBuffer linearRgba);
    public static native void releasePbo(int glPbo);
    public static native void close();
}
