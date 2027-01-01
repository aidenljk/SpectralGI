package dev.spectralgi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Properties;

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

    private static String override() {
        return System.getProperty("spectralgi.nativeCache", System.getenv("SPECTRALGI_NATIVE_CACHE"));
    }

    private static Path directory(String shared) {
        return shared == null || shared.isBlank() ? Path.of(".spectralgi", "native") : Path.of(shared);
    }

    static void load(Source source) throws IOException, NoSuchAlgorithmException {
        String shared = override();
        Path root = directory(shared);
        Path dll = extract(root.toAbsolutePath().normalize(), source);
        System.load(dll.toString());
        if (shared == null || shared.isBlank()) prune(dll.getParent(),NAMES);
    }

    static Path extract(Path root, Source source) throws IOException, NoSuchAlgorithmException {
        return extract(root,source,NAMES,MAIN);
    }

    // Program images change independently from the DLLs. A separate key
    // avoids copying the denoiser and DLSS every time a kernel changes.
    static ByteBuffer mapProgram(Source source,String name,int limit) throws IOException, NoSuchAlgorithmException {
        if (!name.equals("pathtrace.sgm") && !name.equals("offline.sgm"))
            throw new IllegalArgumentException("Invalid device archive name");
        String shared = override();
        Path root = directory(shared).resolve("programs").resolve(name).toAbsolutePath().normalize();
        Path file = extract(root,source,List.of(name),name);
        try (FileChannel input = FileChannel.open(file,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            long size = input.size();
            if (size < 1 || size >= limit) throw new IOException("Invalid program size for " + name);
            ByteBuffer data = input.map(FileChannel.MapMode.READ_ONLY,0,size);
            if (shared == null || shared.isBlank()) prune(file.getParent(),List.of(name));
            return data;
        }
    }

    private static Properties index(Source source) throws IOException {
        var index = new Properties();
        try (InputStream in = source.open("cache.properties")) {
            if (in != null) index.load(in);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid native resource index",invalid);
        }
        return index;
    }

    private static byte[] expected(Properties index,String name) throws IOException {
        String text=index.getProperty(name);
        if(text==null) return null;
        if(!text.matches("[0-9a-f]{64}")) throw new IOException("Invalid checksum for "+name);
        return HexFormat.of().parseHex(text);
    }

    // Also enforce the indexed bytes if mapping is unavailable or disabled.
    // The array is fed directly to the original copying JNI entry points.
    static byte[] readProgram(Source source,String name,int limit) throws IOException, NoSuchAlgorithmException {
        if (!name.equals("pathtrace.sgm") && !name.equals("offline.sgm"))
            throw new IllegalArgumentException("Invalid device archive name");
        byte[] expected=expected(index(source),name);
        try (var in=source.open(name)) {
            if(in==null) throw new IOException("Missing native resource "+name);
            byte[] bytes=in.readNBytes(limit);
            if(bytes.length<1 || bytes.length>=limit) throw new IOException("Invalid program size for "+name);
            if(expected!=null && !MessageDigest.isEqual(expected,MessageDigest.getInstance("SHA-256").digest(bytes)))
                throw new IOException("Native resource changed during extraction "+name);
            return bytes;
        }
    }

    private static Path extract(Path root, Source source,List<String> names,String main)
            throws IOException, NoSuchAlgorithmException {
        var set = MessageDigest.getInstance("SHA-256");
        var digest = MessageDigest.getInstance("SHA-256");
        var index = index(source);
        var files = new LinkedHashMap<String, byte[]>();
        for (String name : names) {
            byte[] hash=expected(index,name);
            if (hash==null) try (InputStream in = source.open(name)) {
                if (in == null) {
                    if (name.equals(main)) throw new IOException("Missing native resource " + name);
                    continue;
                }
                hash = hash(in, digest);
            }
            files.put(name, hash);
            set.update(name.getBytes(StandardCharsets.UTF_8));
            set.update((byte) 0);
            set.update(hash);
        }
        Path cache = root.resolve(HexFormat.of().formatHex(set.digest()));
        Files.createDirectories(cache);
        if (!Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid native cache " + cache);
        for (var item : files.entrySet()) {
            String name = item.getKey();
            Path dst = cache.resolve(name);
            if (matches(dst, item.getValue(), digest)) continue;
            Path stage = Files.createTempFile(cache, "staging-", ".part");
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
        return cache.resolve(main);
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
    private static void prune(Path current,List<String> names) {
        Thread t = new Thread(() -> {
            try (var list = Files.list(current.getParent())) {
                for (Path dir : (Iterable<Path>) list::iterator) {
                    if (dir.equals(current) || !dir.getFileName().toString().matches("[0-9a-f]{64}")
                            || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                    for (String name : names) {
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
