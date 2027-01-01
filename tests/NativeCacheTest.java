package dev.spectralgi;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ReadOnlyBufferException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/** No GPU or dynamic loading. Two builds with identical core DLLs can
 * contain different or missing companions. */
public final class NativeCacheTest {
    static final String LIB = "spectralgi.dll", DEP = "embree4.dll";
    static final byte[] A = {1, 3, 4}, B = {2, 4, 8};
    static NativeCache.Source jar(Map<String, byte[]> entries) {
        return name -> entries.containsKey(name) ? new ByteArrayInputStream(entries.get(name)) : null;
    }
    static void require(boolean condition) {
        if (!condition) throw new AssertionError();
    }
    static void programs(Path dir) throws Exception {
        String key = "spectralgi.nativeCache", before = System.getProperty(key);
        try {
            System.setProperty(key,dir.toString());
            var source = jar(Map.of("offline.sgm",A,"pathtrace.sgm",B));
            require(Arrays.equals(NativeCache.readProgram(source,"offline.sgm",32),A));
            String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(A));
            byte[] info=("offline.sgm="+sha).getBytes(StandardCharsets.US_ASCII);
            try {
                NativeCache.readProgram(jar(Map.of("cache.properties",info,"offline.sgm",B)),"offline.sgm",32);
                throw new AssertionError("wrong in-memory program image");
            } catch(IOException expected) {
                require(expected.getMessage().contains("changed"));
            }
            try {
                NativeCache.readProgram(source,"offline.sgm",A.length);
                throw new AssertionError("oversized in-memory archive");
            } catch(IOException expected) {
                require(expected.getMessage().contains("size"));
            }
            try {
                NativeCache.mapProgram(source,"offline.sgm",A.length);
                throw new AssertionError("oversized archive");
            } catch (IOException expected) {
                require(expected.getMessage().contains("size"));
            }
            // The size check populated the cache but retained no mapping.
            Path stale;
            try (var files = Files.walk(dir.resolve("programs"))) {
                stale = files.filter(Files::isRegularFile).findFirst().orElseThrow();
            }
            Files.write(stale,B);
            var initial = NativeCache.mapProgram(source,"offline.sgm",32);
            require(initial.isDirect() && initial.isReadOnly() && initial.get(1) == A[1]);
            try {
                initial.put(0,(byte)0);
                throw new AssertionError("writable program archive");
            } catch (ReadOnlyBufferException expected) {}
            var live = NativeCache.mapProgram(source,"pathtrace.sgm",32);
            var later = NativeCache.mapProgram(jar(Map.of("offline.sgm",B)),"offline.sgm",32);
            require(live.get(1) == B[1] && later.get(1) == B[1] && initial.get(1) == A[1]);
            try {
                NativeCache.mapProgram(source,"../offline.sgm",32);
                throw new AssertionError("invalid program archive name");
            } catch (IllegalArgumentException expected) {}
        } finally {
            if (before == null) System.clearProperty(key);
            else System.setProperty(key,before);
        }
    }
    static void indexed(Path dir) throws Exception {
        String file = "cache.properties";
        String sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(A));
        byte[] index = (LIB + "=" + sum + "\n").getBytes(StandardCharsets.US_ASCII);
        AtomicInteger reads = new AtomicInteger();
        var source = jar(Map.of(file,index,LIB,A));
        NativeCache.Source tracked = name -> {
            if (name.equals(LIB)) reads.incrementAndGet();
            return source.open(name);
        };
        Path first = NativeCache.extract(dir,tracked);
        require(reads.get() == 1);
        require(first.equals(NativeCache.extract(dir,tracked)) && reads.get() == 1);
        require(first.equals(NativeCache.extract(dir,jar(Map.of(LIB,A)))));
        Files.write(first,B);
        require(first.equals(NativeCache.extract(dir,tracked)) && reads.get() == 2);
        require(Arrays.equals(Files.readAllBytes(first),A));
        for (var bad : java.util.List.of(jar(Map.of(file,index,LIB,B)),
                jar(Map.of(file,(LIB+"=wrong").getBytes(StandardCharsets.US_ASCII),LIB,A)))) {
            try {
                NativeCache.extract(dir.resolve("bad"),bad);
                throw new AssertionError("accepted a mismatched index");
            } catch (IOException expected) {
                require(expected.getMessage().contains("changed") || expected.getMessage().contains("checksum"));
            }
        }
    }
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), "cache-test-");
        programs(dir.resolve("程序 01"));
        indexed(dir.resolve("indexed"));
        var full = jar(Map.of(LIB, A, DEP, B));
        Path first = NativeCache.extract(dir, full);
        Path second = NativeCache.extract(dir, jar(Map.of(LIB, A, DEP, A)));
        Path third = NativeCache.extract(dir, jar(Map.of(LIB, A)));
        require(!first.equals(second) && !second.equals(third) && !first.equals(third));
        require(!Files.exists(third.resolveSibling(DEP)));
        require(Arrays.equals(Files.readAllBytes(second.resolveSibling(DEP)), A));
        Files.write(first.resolveSibling(DEP), A);
        Files.write(first, B);
        require(NativeCache.extract(dir, full).equals(first));
        require(Arrays.equals(Files.readAllBytes(first), A));
        require(Arrays.equals(Files.readAllBytes(first.resolveSibling(DEP)), B));
        try {
            NativeCache.extract(dir, jar(Map.of(DEP, A)));
            throw new AssertionError("accepted missing library");
        } catch (IOException expected) {
            require(expected.getMessage().contains("Missing native"));
        }
        var count = new AtomicInteger();
        try {
            NativeCache.extract(dir.resolve("changing"), name -> !name.equals(LIB) ? null :
                    new ByteArrayInputStream(count.incrementAndGet() == 1 ? A : B));
            throw new AssertionError("accepted a different DLL");
        } catch (IOException expected) {
            require(expected.getMessage().contains("changed during extraction"));
        }
        try (var pool = Executors.newFixedThreadPool(4)) {
            var work = IntStream.range(0, 16).mapToObj(i -> pool.submit(() ->
                    NativeCache.extract(dir.resolve("together"), full))).toList();
            for (var result : work) {
                Path path = result.get();
                require(Arrays.equals(Files.readAllBytes(path), A));
                require(Arrays.equals(Files.readAllBytes(path.resolveSibling(DEP)), B));
            }
        }
        try (var files = Files.walk(dir)) {
            require(files.noneMatch(path -> path.getFileName().toString().startsWith("staging-")));
        }
        System.out.println("PASS read-only program mapping, DLL reuse, repair, versioning, missing/changed inputs and concurrent readers");
    }
}
