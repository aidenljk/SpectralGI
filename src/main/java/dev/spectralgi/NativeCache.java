package dev.spectralgi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;

/** Windows libraries must be siblings. A cache entry identifies the entire
 * set, including optional dependencies that may change between builds. */
final class NativeCache {
    private static final String MAIN = "spectralgi.dll";
    private static final List<String> NAMES = List.of(MAIN, "ngxbridge.dll", "nvngx_dlssd.dll", "tbb12.dll",
            "OpenImageDenoise_core.dll", "OpenImageDenoise_device_cpu.dll", "OpenImageDenoise_device_cuda.dll",
            "OpenImageDenoise.dll", "embree4.dll");
    private NativeCache() {}

    interface Source {
        InputStream open(String name) throws IOException;
    }

    static void load(Source source) throws IOException, NoSuchAlgorithmException {
        String shared = System.getProperty("spectralgi.nativeCache", System.getenv("SPECTRALGI_NATIVE_CACHE"));
        boolean local = shared == null || shared.isBlank();
        Path root = local ? Path.of(".spectralgi", "native") : Path.of(shared);
        Path dll = extract(root.toAbsolutePath().normalize(), source);
        System.load(dll.toString());
        if (local) prune(dll.getParent());
    }

    static Path extract(Path root, Source source) throws IOException, NoSuchAlgorithmException {
        var set = MessageDigest.getInstance("SHA-256");
        var digest = MessageDigest.getInstance("SHA-256");
        var files = new LinkedHashMap<String, byte[]>();
        for (String name : NAMES) {
            try (InputStream in = source.open(name)) {
                if (in == null) {
                    if (name.equals(MAIN)) throw new IOException("Missing native resource " + name);
                    continue;
                }
                byte[] hash = hash(in, digest);
                files.put(name, hash);
                set.update(name.getBytes(StandardCharsets.UTF_8));
                set.update((byte) 0);
                set.update(hash);
            }
        }
        Path cache = root.resolve(HexFormat.of().formatHex(set.digest()));
        Files.createDirectories(cache);
        if (!Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid native cache " + cache);
        for (var item : files.entrySet()) {
            String name = item.getKey();
            Path dst = cache.resolve(name);
            if (matches(dst, item.getValue(), digest)) continue;
            Path stage = Files.createTempFile(cache, "staging-", ".dll");
            try {
                try (InputStream in = source.open(name)) {
                    if (in == null) throw new IOException("Disappeared during extraction " + name);
                    Files.copy(new DigestInputStream(in, digest), stage, StandardCopyOption.REPLACE_EXISTING);
                }
                if (!MessageDigest.isEqual(item.getValue(), digest.digest()))
                    throw new IOException("Native resource changed during extraction " + name);
                try {
                    Files.move(stage, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException failure) {
                    // Another JVM can finish extraction and load (lock) the identical library first.
                    if (!matches(dst, item.getValue(), digest)) throw failure;
                }
            } finally {
                Files.deleteIfExists(stage);
            }
        }
        return cache.resolve(MAIN);
    }

    private static boolean matches(Path file, byte[] expected, MessageDigest digest) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        try (InputStream in = Files.newInputStream(file)) {
            return MessageDigest.isEqual(expected, hash(in, digest));
        }
    }

    private static byte[] hash(InputStream in, MessageDigest digest) throws IOException {
        new DigestInputStream(in, digest).transferTo(OutputStream.nullOutputStream());
        return digest.digest();
    }

    /** The default per-game directory keeps its current build. Never walk or
     * prune an explicitly shared cache, another JVM may still need its files. */
    private static void prune(Path current) {
        Thread t = new Thread(() -> {
            try (var list = Files.list(current.getParent())) {
                for (Path dir : (Iterable<Path>) list::iterator) {
                    if (dir.equals(current) || !dir.getFileName().toString().matches("[0-9a-f]{64}")
                            || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                    for (String name : NAMES) {
                        Path file = dir.resolve(name);
                        try {
                            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.delete(file);
                        } catch (IOException ignored) {}
                    }
                    try { Files.deleteIfExists(dir); } catch (IOException ignored) {}
                }
            } catch (IOException | RuntimeException ignored) {}
        }, "SpectralGI native cache");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }
}
