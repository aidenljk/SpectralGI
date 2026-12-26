package dev.spectralgi;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), "cache-test-");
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
        System.out.println("PASS DLL reuse, repair, versioning, missing/changed inputs and concurrent readers");
    }
}
