import dev.spectralgi.SceneSnapshot.Section;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

/**
 * Showcase scenes for the promo video, built without the game (see README.md in this directory).
 * java -cp <jar> Showcase.java compare <commands file> <reference .sgscene> [min section y]
 *      bakes a fill / setblock command file and compares its quads with a scene the game captured
 */
public final class Showcase {
    static final Path REPO = Path.of(System.getProperty("repo", ".")).toAbsolutePath().normalize();

    static Path directory(String key, Path fallback) {
        String configured = System.getProperty(key, System.getenv("SPECTRALGI_" + key.toUpperCase(Locale.ROOT)));
        return configured == null || configured.isBlank() ? fallback : Path.of(configured);
    }

    static Path clientJar() {
        Path client = directory("deps", REPO.resolve(".deps")).resolve("java/client.jar");
        if (Files.isRegularFile(client)) return client;
        throw new IllegalStateException("client.jar not found: pass -Ddeps=<deps dir>");
    }

    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        switch (a[0]) {
            case "compare" -> compare(Path.of(a[1]), Path.of(a[2]), a.length > 3 ? Integer.parseInt(a[3]) : -1000);
            case "bake-commands" -> {     // <commands> <reference .sgscene> <out .sgscene>: the reference's camera and exposure
                try (var baker = new Baker(clientJar(), Path.of(a[2]))) {
                    baker.bakeCommands(new Voxel().commands(Path.of(a[1])));
                    baker.replay().save(Path.of(a[3]));
                    System.out.println("baked " + baker.quadCount + " quads -> " + a[3]);
                }
            }
            case "build" -> {             // build <scene|all> [reference .sgscene]: recordings + preview stills under <data>/scenes/showcase
                Path ref = a.length > 2 ? Path.of(a[2]) : Path.of(DATA, "scenes", "promo1", "rec-overview", "base.sgscene");
                try (var baker = new Baker(clientJar(), ref)) {
                    for (String n : a[1].equals("all") ? Scenes.names() : List.of(a[1].split(","))) build(baker, Scenes.build(n));
                }
            }
            default -> throw new IllegalArgumentException("unknown command " + a[0]);
        }
    }

    static final String DATA = directory("data", REPO.resolveSibling("data")).toString();
    static final Path OUT = Path.of(DATA, "scenes", "showcase");
    static final Path BASE_JOB = REPO.resolve("tools/promo/jobs/video-nowd.job");

    /** camera block (SpectralClient lens layout, scene.cuh C_*) for a pose and the scene's light */
    static float[] camera(Scenes.Def d, Track.Pose p) {
        float[] c = new float[32];
        double yaw = Math.toRadians(p.yaw()), pitch = Math.toRadians(p.pitch());
        double fx = -Math.sin(yaw) * Math.cos(pitch), fy = -Math.sin(pitch), fz = Math.cos(yaw) * Math.cos(pitch);
        double rx = -Math.cos(yaw), rz = -Math.sin(yaw);
        double ux = -rz * fy, uy = rz * fx - rx * fz, uz = rx * fy;
        float[] v = {(float) p.x(), (float) p.y(), (float) p.z(), (float) fx, (float) fy, (float) fz, (float) rx, 0, (float) rz, (float) ux, (float) uy, (float) uz};
        System.arraycopy(v, 0, c, 0, 12);
        c[12] = (float) Math.tan(Math.toRadians(p.fov()) * .5); c[13] = 16f / 9f;
        double n = Math.sqrt(d.toSun[0] * d.toSun[0] + d.toSun[1] * d.toSun[1] + d.toSun[2] * d.toSun[2]);
        c[14] = (float) (d.toSun[0] / n); c[15] = (float) (d.toSun[1] / n); c[16] = (float) (d.toSun[2] / n);
        c[17] = d.daylight; c[18] = d.time; c[19] = 0;
        c[20] = d.sky[0]; c[21] = d.sky[1]; c[22] = d.sky[2];
        c[23] = 192; c[24] = d.moon; c[25] = 0; c[26] = 0; c[27] = 0; c[28] = 8e-4f; c[29] = 1; c[30] = 0; c[31] = 0;
        return c;
    }

    /** material word of the water (Baker.fluid) when the pose is below a water surface, else 0 (air) */
    static int cameraMedium(Scenes.Def d, Track.Pose p) {
        int x = (int) Math.floor(p.x()), y = (int) Math.floor(p.y()), z = (int) Math.floor(p.z());
        String s = d.w.get(x, y, z);
        if (s == null || !(Voxel.base(s).equals("water") || Baker.wet(s))) return 0;
        String above = d.w.get(x, y + 1, z);
        boolean full = above != null && (Voxel.base(above).equals("water") || Baker.wet(above));
        if (!full && p.y() - y > 8 / 9.0) return 0;
        int t = d.water;
        return 3 | ((t >> 16 & 255) << 16 | (t & 0xff00) | (t & 255)) << 8;
    }

    static void build(Baker baker, Scenes.Def d) throws Exception {
        long t0 = System.nanoTime();
        baker.grass = d.grass; baker.foliage = d.foliage; baker.water = d.water;
        baker.bake(d.w);
        System.out.printf("%s: %d blocks -> %d quads in %d sections (%.1f s)%n", d.name, d.w.blocks.size(), baker.quadCount, baker.sections.size(), (System.nanoTime() - t0) * 1e-9);
        java.util.Properties job = new java.util.Properties();
        try (var in = Files.newBufferedReader(BASE_JOB)) { job.load(in); }
        job.putAll(d.job);
        for (var shot : d.shots.entrySet()) {
            Track t = shot.getValue();
            Path dir = OUT.resolve(d.name + "-" + shot.getKey());
            Files.createDirectories(dir.resolve("stills"));
            var snap = baker.snapshot(camera(d, t.poseAt(0)), d.exposure, 1280, 720);
            snap.setCameraMedium(cameraMedium(d, t.poseAt(0)));
            snap.save(dir.resolve("base.sgscene"));
            t.write(dir.resolve("track.txt"), d.title + " / " + shot.getKey());
            try (var out = Files.newBufferedWriter(dir.resolve("shot.job"))) { job.store(out, d.title + " / " + shot.getKey()); }
            int seconds = shot.getKey().equals("reef") ? 3 * d.frameSeconds : d.frameSeconds;
            Files.writeString(dir.resolve("frame-seconds.txt"), seconds + System.lineSeparator());     // render-shot.ps1: final seconds per frame
            double dur = t.duration();
            double[] times = d.stillTimes.getOrDefault(shot.getKey(), new double[]{0, dur / 2, dur});
            for (int i = 0; i < times.length; ++i) {
                Track.Pose p = t.poseAt(times[i]);
                // Photo starts in the saved medium. Cinema finds it per frame.
                snap.camera = camera(d, p);
                snap.setCameraMedium(cameraMedium(d, p));
                snap.save(dir.resolve("stills").resolve(String.format("t%02d.sgscene", (int) Math.round(times[i]))));
            }
            System.out.printf("  shot %s: %.1f s, %d keys -> %s%n", shot.getKey(), dur, t.keys.size(), dir);
        }
    }

    static String quadKey(ByteBuffer b, int q, boolean withAlpha) {
        // vertices as a rotation-independent set (start vertex may differ), material, uv
        String[] v = new String[4];
        for (int i = 0; i < 4; ++i) {
            int at = q * 100 + i * 24;
            v[i] = String.format("%.3f,%.3f,%.3f|%.4f,%.4f|%06x%s", b.getFloat(at), b.getFloat(at + 4), b.getFloat(at + 8),
                    b.getFloat(at + 12), b.getFloat(at + 16), b.getInt(at + 20) & 0xffffff, withAlpha ? "/" + (b.getInt(at + 20) >>> 24) : "");
        }
        Arrays.sort(v);
        return String.join(" ", v) + " m" + Integer.toHexString(b.getInt(q * 100 + 96));
    }

    static void compare(Path commands, Path reference, int minY) throws Exception {
        List<Section> baked;
        Map<String, Section> refBy = new HashMap<>();
        try (var baker = new Baker(clientJar(), reference)) {
            baker.bakeCommands(new Voxel().commands(commands));
            baked = baker.sectionRecords();
            for (var s : baker.reference.sections) refBy.put(id(s), s);
        }
        int totalBaked = 0, totalRef = 0, common = 0, commonAlpha = 0;
        Map<String, Integer> onlyBaked = new TreeMap<>(), onlyRef = new TreeMap<>();
        for (var s : baked) {
            if (s.y() < minY) continue;
            Section r = refBy.get(id(s));
            ByteBuffer bb = buf(s), rb = r == null ? null : buf(r);
            int nb = s.count(), nr = r == null ? 0 : r.count();
            Map<String, Integer> mb = new HashMap<>(), mr = new HashMap<>(), mba = new HashMap<>(), mra = new HashMap<>();
            for (int q = 0; q < nb; ++q) { mb.merge(quadKey(bb, q, false), 1, Integer::sum); mba.merge(quadKey(bb, q, true), 1, Integer::sum); }
            for (int q = 0; q < nr; ++q) { mr.merge(quadKey(rb, q, false), 1, Integer::sum); mra.merge(quadKey(rb, q, true), 1, Integer::sum); }
            int c = 0, ca = 0;
            for (var e : mb.entrySet()) c += Math.min(e.getValue(), mr.getOrDefault(e.getKey(), 0));
            for (var e : mba.entrySet()) ca += Math.min(e.getValue(), mra.getOrDefault(e.getKey(), 0));
            for (var e : mb.entrySet()) { int d = e.getValue() - mr.getOrDefault(e.getKey(), 0); if (d > 0) onlyBaked.merge(e.getKey().substring(e.getKey().lastIndexOf(" m")), d, Integer::sum); }
            for (var e : mr.entrySet()) { int d = e.getValue() - mb.getOrDefault(e.getKey(), 0); if (d > 0) onlyRef.merge(e.getKey().substring(e.getKey().lastIndexOf(" m")), d, Integer::sum); }
            totalBaked += nb; totalRef += nr; common += c; commonAlpha += ca;
            if (Boolean.getBoolean("dump") && r != null) {
                for (int q = 0; q < Math.min(nb, 3); ++q) System.out.println("  baked    " + quadKey(bb, q, true));
                for (int q = 0; q < Math.min(nr, 3); ++q) System.out.println("  captured " + quadKey(rb, q, true));
            }
            System.out.printf("section %s: baked %d, captured %d, identical %d (with vertex alpha %d)%n", id(s), nb, nr, c, ca);
        }
        System.out.printf("TOTAL baked %d captured %d identical %d (%.1f%% of captured), with alpha %d%n", totalBaked, totalRef, common, 100.0 * common / Math.max(1, totalRef), commonAlpha);
        System.out.println("only baked, by material: " + onlyBaked);
        System.out.println("only captured, by material: " + onlyRef);
        if (Boolean.getBoolean("verify") && (commonAlpha == 0 || commonAlpha != totalBaked || commonAlpha != totalRef))
            throw new AssertionError("Baked and captured quads differ in the sections under test");
    }
    static String id(Section s) { return s.x() + "," + s.y() + "," + s.z(); }
    static ByteBuffer buf(Section s) { return s.quads().duplicate().order(ByteOrder.nativeOrder()); }
}
