package dev.spectralgi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** A job and its scene travel together. The import staging directory is
 * on the destination volume, so even a large recording is installed by
 * renaming its folder without writing a second copy. */
final class JobArchive implements AutoCloseable {
    private static final long MAX_BYTES = 32L << 30;
    private static final int MAX_ENTRIES = 200_000;
    private static final String JOB = "job.properties", STILL = "scene.sgscene", MOVIE = "scene";
    private final Path staging;
    private Path input;
    final Properties properties = new Properties();
    String type;

    private JobArchive(Path staging) { this.staging = staging; }

    static void write(RenderQueue.Job job, Path target) throws IOException {
        Path scene = job.scene.toRealPath();
        Files.createDirectories(target.toAbsolutePath().getParent());
        Path parent = target.toAbsolutePath().getParent().toRealPath();
        if (parent.startsWith(scene) || (Files.exists(target) && Files.isSameFile(scene,target)))
            throw new IOException("Choose an export path outside the source scene");
        Properties props = job.settings.save();
        props.setProperty("type",job.type);
        props.setProperty("id",job.id);
        RenderIO.replace(target,false,out -> {
            try (var zip = new ZipOutputStream(out)) {
                zip.putNextEntry(new ZipEntry(JOB));
                props.store(zip,"SpectralGI exported render job");
                zip.closeEntry();
                if (Files.isDirectory(scene)) {
                    try (var files = Files.walk(scene)) {
                        var list = files.filter(p -> Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)).iterator();
                        while (list.hasNext()) {
                            Path f = list.next();
                            zip.putNextEntry(new ZipEntry(MOVIE + "/" + scene.relativize(f).toString().replace('\\','/')));
                            Files.copy(f,zip);
                            zip.closeEntry();
                        }
                    }
                } else {
                    zip.putNextEntry(new ZipEntry(STILL));
                    Files.copy(scene,zip);
                    zip.closeEntry();
                }
            }
        });
    }

    static JobArchive open(Path source, Path root) throws IOException {
        Files.createDirectories(root);
        Path dir = Files.createTempDirectory(root.toRealPath(),".sgi-import-");
        var archive = new JobArchive(dir);
        try {
            long available = Files.getFileStore(dir).getUsableSpace();
            archive.unpack(source,Math.min(MAX_BYTES,available));
            return archive;
        } catch (IOException | RuntimeException error) {
            try { archive.close(); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
    }

    /** Unknown-size ZIP entries are common. Check the budget before each
     * write. On overflow read at most one byte beyond the budget. */
    static long copy(InputStream in, OutputStream out, byte[] buffer, long remaining) throws IOException {
        if (remaining < 0 || buffer.length == 0) throw new IllegalArgumentException("Invalid copy budget");
        long count = 0;
        for (;;) {
            int requested = remaining >= buffer.length ? buffer.length : (int)remaining + 1;
            int n = in.read(buffer,0,requested);
            if (n < 0) return count;
            if (n > remaining) throw new IOException("Job exceeds the import limit or available disk space");
            out.write(buffer,0,n);
            count += n;
            remaining -= n;
        }
    }

    private void unpack(Path source, long remaining) throws IOException {
        int entries = 0;
        byte[] buffer = new byte[RenderIO.CHUNK];
        try (var zip = new ZipInputStream(Files.newInputStream(source))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null;) {
                if (++entries > MAX_ENTRIES) throw new IOException("Too many entries in job archive");
                if (e.isDirectory()) {
                    if (zip.read() != -1) throw new IOException("Folder with data in job archive");
                    continue;
                }
                String name = e.getName();
                if (!(name.equals(JOB) || name.equals(STILL) || name.startsWith(MOVIE+"/"))
                        || name.indexOf('\\')>=0 || name.indexOf(':')>=0)
                    throw new IOException("Unexpected job entry " + name);
                Path out = staging.resolve(name).normalize();
                if (!out.startsWith(staging) || !staging.relativize(out).toString().replace('\\','/').equals(name))
                    throw new IOException("Invalid job path " + name);
                long limit = name.equals(JOB) ? Math.min(remaining,1L<<20) : remaining;
                if (e.getSize()>limit) throw new IOException("Job entry too large " + name);
                Files.createDirectories(out.getParent());
                try (var file = Files.newOutputStream(out,StandardOpenOption.CREATE_NEW)) {
                    remaining -= copy(zip,file,buffer,limit);
                }
            }
        }
        try (var in = Files.newBufferedReader(staging.resolve(JOB))) { properties.load(in); }
        boolean movie = Files.isDirectory(staging.resolve(MOVIE));
        type = properties.getProperty("type",movie ? "cinema" : "photo");
        if (!type.equals(movie ? "cinema" : "photo") || movie == Files.exists(staging.resolve(STILL)))
            throw new IOException("Job type and scene disagree");
        input = staging.resolve(movie ? MOVIE : STILL);
        if (!Files.isRegularFile(movie ? input.resolve("base.sgscene") : input))
            throw new IOException("Missing scene in job archive");
    }

    Path install(Path root, String id) throws IOException {
        if (!id.equals(RenderQueue.safeId(id))) throw new IOException("Invalid job id");
        Path destination = root.resolve(type.equals("cinema") ? id : id + ".sgscene");
        if (!root.toRealPath().equals(staging.getParent())) throw new IOException("Import destination changed");
        return Files.move(input,destination);
    }

    @Override public void close() throws IOException {
        Files.walkFileTree(staging,new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path path,BasicFileAttributes attr) throws IOException {
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path path,IOException error) throws IOException {
                if (error!=null) throw error;
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
