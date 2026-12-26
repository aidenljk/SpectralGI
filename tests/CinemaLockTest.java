package dev.spectralgi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Exercise the OS lock as well as the JVM's overlap detection. */
public final class CinemaLockTest {
    private static void probe(Path take, boolean expectBusy) throws IOException {
        try (var lock = CinemaIndex.lock(take)) {
            if (expectBusy || !lock.isOpen()) throw new AssertionError("concurrent writer admitted");
        } catch (IOException busy) {
            if (!expectBusy || !busy.getMessage().startsWith("A renderer is already writing ")) throw busy;
        }
    }

    private static void child(Path take, boolean busy) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                CinemaLockTest.class.getName(), take.toString(), Boolean.toString(busy)).inheritIO().start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor();
            throw new AssertionError("child blocked on a busy writer");
        }
        if (process.exitValue() != 0) throw new AssertionError("lock probe failed");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2) {
            probe(Path.of(args[0]), Boolean.parseBoolean(args[1]));
            return;
        }
        Path take = Files.createTempDirectory(Path.of("."), "cinema-lock-");
        try {
            try (var lock = CinemaIndex.lock(take)) {
                child(take, true);
                probe(take, true);
                child(take, true);
            }
            child(take, false);
            probe(take, false);
        } finally {
            Files.deleteIfExists(take.resolve(".render.lock"));
            Files.delete(take);
        }
        System.out.println("PASS cinema lock prevents concurrent writers in two JVMs and allows reuse");
    }
}
