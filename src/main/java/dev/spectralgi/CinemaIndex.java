package dev.spectralgi;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32C;

/**
 * Resume only frames published in full by this take. The index is tiny even for long
 * shots. Entries record lengths and CRC32C for each completed plane.
 * Frame numbers and paths are generated locally, never resolved from index contents.
 */
final class CinemaIndex {
    private static final String FILE = "frames.index";
    // Append only. Stable bit positions keep existing unstyled SGI2 takes resumable.
    enum Plane {
        RAW(".exr"), PNG(".png"), AOV(".aov"), DENOISED("-denoised.exr"),
        WEATHER("-weather.exr"), COMPOSITE("-composite.exr"), STARS(".sgstars"), POST("-post.png"),
        WATER_PATH("-water-path.exr"), COLOR("-color.exr");
        final String suffix;
        Plane(String suffix) { this.suffix = suffix; }
        int bit() { return 1 << ordinal(); }
    }
    private static final Plane[] FILES = Plane.values();
    private final Path dir;
    private final Map<String, String> done = new HashMap<>();

    private final byte[] buffer = new byte[128 << 10];
    private final java.util.Set<String> verified = new java.util.HashSet<>();

    private final int required;

    private CinemaIndex(Path dir, CinemaPlan plan, FilmPost post, boolean color) {
        this.dir = dir;
        required = (plan.exr() ? Plane.RAW.bit() : 0) | (plan.png() ? Plane.PNG.bit() : 0)
                | (plan.exr() && color ? Plane.COLOR.bit() : 0)
                | (plan.aov() ? Plane.AOV.bit() : 0) | (post.enabled() ? Plane.POST.bit() : 0);
    }

    /** One writer per take. Closing the channel, including on process
     * exit, releases the lock. Keep the file so its identity is stable. */
    static FileChannel lock(Path dir) throws IOException {
        Files.createDirectories(dir);
        var channel = FileChannel.open(dir.resolve(".render.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        try {
            if (channel.tryLock() != null) return channel;
        } catch (OverlappingFileLockException busy) {
            // Same process as the other render. Report the same error.
        } catch (IOException | RuntimeException failure) {
            try { channel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        channel.close();
        throw new IOException("A renderer is already writing " + dir);
    }

    boolean finished(int first, int end) throws IOException {
        if (done.size() < end - first || !Files.isRegularFile(dir.resolve("render.txt"))) return false;
        for (int i = first; i < end; ++i)
            if (!complete(stem(i))) return false;
        return true;
    }

    static String stem(int frame) { return String.format(java.util.Locale.ROOT, "frame-%05d", frame); }

    static void reserve(Path dir, boolean resume) throws IOException {
        Files.createDirectories(dir.getParent());
        if (Files.notExists(dir)) Files.createDirectory(dir);
        else if (!resume || !Files.isRegularFile(dir.resolve(FILE)))
            throw new IOException("Choose a new movie name or resume an indexed take " + dir);
    }

    static CinemaIndex open(Path source, Path out, CinemaPlan plan, OfflineSettings settings,
                            SceneSnapshot base, int width, int height, int count, FrameStream.Summary summary, FilmPost post) throws IOException {
        CinemaIndex result = new CinemaIndex(out, plan, post, settings.cinemaColorExr);
        Path file = out.resolve(FILE);
        String header = "SGI2 " + signature(source, plan, settings, base, width, height, count, summary, post);
        if (Files.isRegularFile(file)) {
            if (!plan.resume()) throw new IOException("An indexed take already exists at " + out);
            try (BufferedReader reader = Files.newBufferedReader(file)) {
                if (!header.equals(reader.readLine()))
                    throw new IOException("Cinema settings or recording changed. Choose a fresh movie output.");
                String line;
                while ((line = reader.readLine()) != null) {
                    int split = line.indexOf(' ');
                    // An interrupted append without the trailing marker is ignored.
                    if (split > 0 && line.endsWith("!")) result.done.put(line.substring(0, split), line.substring(split));
                }
            }
        } else {
            try (var files = Files.newDirectoryStream(out, "frame-*")) {
                if (files.iterator().hasNext()) throw new IOException("Existing frames have no cinema index. Choose a fresh movie output.");
            }
            RenderIO.replace(file, false, stream -> stream.writeBytes(header + "\n"));
        }
        return result;
    }

    private static String signature(Path source, CinemaPlan plan, OfflineSettings s, SceneSnapshot base,
                                    int w, int h, int count, FrameStream.Summary summary, FilmPost post) throws IOException {
        MessageDigest hash = SceneSnapshot.digest();
        var job = RenderCheckpoint.start(s, w, h, base.filmKey());
        // The scene key includes any view or pack overrides. Also include display,
        // output planes, stopping policy and provider revision. Ranges can change.
        String key = job.signature + "\n" + summary.views() + "\n" + new TreeMap<>(s.save()) + "\n" + count + " " + plan.aov()
                + " " + Cinema.RR_SCALE + " " + Cinema.RR_FILTER
                + " " + plan.shutter().angle() + " " + plan.shutter().samples() + " " + plan.interpolate();
        // A feature may appear after the base frame. Keep the resume
        // identity of movies unaffected by these model changes.
        int weather = WeatherLayer.features(base.camera) | summary.weather();
        if ((weather & WeatherLayer.AIRBORNE) != 0)
            key += "\nweather window-pupil-1";
        if (plan.shutter().active() && weather != 0)
            key += "\nweather subframe-1";
        if (s.freshCinemaStreams()) key += "\nadaptive exposure-streams-1";
        if (post.enabled()) key += "\nshader " + post.key();
        hash.update(key.getBytes(StandardCharsets.UTF_8));
        try (var sink = new DigestOutputStream(OutputStream.nullOutputStream(), hash)) {
            for (String name : new String[]{"track.txt","focus.txt","weather.txt","frames.bin.gz","textures.bin.gz"}) {
                Path path = plan.file(source, name);
                boolean present = Files.exists(path);
                String field = "\n" + name + " " + (present ? Files.size(path) : -1) + "\n";
                hash.update(field.getBytes(StandardCharsets.UTF_8));
                if (present) Files.copy(path, sink);
            }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    // Files produced later by another tool (such as the RR worker)
    // are not part of the renderer's receipt for this frame.
    private String receipt(String stem, int mask) throws IOException {
        var record = new StringBuilder();
        int observed = 0;
        for (int i=0;i<FILES.length;i++) {
            if ((mask & (1 << i)) == 0) continue;
            Path path = dir.resolve(stem + FILES[i].suffix);
            if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            long length = 0;
            var crc = new CRC32C();
            try (var stream = Files.newInputStream(path)) {
                for (int n; (n = stream.read(buffer)) != -1;) {
                    length += n;
                    crc.update(buffer,0,n);
                }
            }
            if (length == 0) continue;
            observed |= 1 << i;
            record.append(' ').append(length).append('/').append(Long.toHexString(crc.getValue()));
        }
        return observed == 0 || observed != mask ? null : " " + observed + record.append('!');
    }

    boolean complete(String stem) throws IOException {
        if (verified.contains(stem)) return true;
        String expected = done.get(stem);
        if (expected == null) return false;
        int end = expected.indexOf(' ',1);
        if (end <= 1) return false;
        int mask;
        try { mask = Integer.parseInt(expected,1,end,10); }
        catch (NumberFormatException incomplete) { return false; }
        if ((mask & required) != required || mask >= 1 << FILES.length || !expected.equals(receipt(stem,mask)))
            return false;
        verified.add(stem);
        return true;
    }

    void publish(String stem, int planes) throws IOException {
        String record = receipt(stem, planes | required);
        if (record == null) throw new IOException("Missing or empty frame plane for " + stem);
        Files.writeString(dir.resolve(FILE), "\n" + stem + record, StandardOpenOption.APPEND);
        done.put(stem,record);
    }

    static void text(Path file, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        RenderIO.replace(file, false, stream -> stream.write(bytes));
    }
}
