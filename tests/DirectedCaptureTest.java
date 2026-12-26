package dev.spectralgi;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Replay audit for a completed camera-rail take. No game or GPU required.
 * Pass control/done/NAME.shot, optionally -Dfps=24 and -Dtransport=1037.
 * For shots with deliberate view shake, omit the rail test or raise the
 * position tolerance with -DcameraTolerance (blocks).
 */
public final class DirectedCaptureTest {
    private static final int FPS = Integer.getInteger("fps", 24);
    private static final int MASK = Integer.getInteger("transport", -1);

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static void verify(Path path) throws Exception {
        var shot = FilmScript.parse(path, FPS);
        Path out = path.toAbsolutePath().getParent().getParent().resolve("out").resolve(shot.name);
        var rows = Files.readAllLines(out.resolve("frames.csv"));
        check(rows.size() == shot.frames + 1, "wrong number of frames");
        var header = List.of(rows.getFirst().split(","));
        int mode = header.indexOf("transport");
        check(mode >= 0, "missing transport column");
        for (int i = 0; i < shot.frames; ++i) {
            String[] row = rows.get(i + 1).split(",");
            check(row.length == header.size() && Integer.parseInt(row[0]) == i &&
                    Math.abs(Double.parseDouble(row[1]) - i / (double) FPS) <= .000051, "wrong time at frame " + i);
            if (MASK != -1) check(Integer.parseInt(row[mode]) == MASK, "wrong transport at frame " + i);
            if (shot.png && i % shot.every == 0)
                check(Files.size(out.resolve(String.format(Locale.ROOT, "f-%05d.png", i))) > 0, "missing still " + i);
        }
        if (shot.video) {
            check(Files.size(out.resolve(shot.name + ".mkv")) > 0 &&
                    Files.readString(out.resolve("summary.txt")).contains("ffmpeg_exit=0"), "incomplete video");
        }
        double tolerance = Double.parseDouble(System.getProperty("cameraTolerance", ".001"));
        double degrees = Double.parseDouble(System.getProperty("angleTolerance", ".01"));
        for (var request : shot.snapshots) {
            int frame = (int) Math.ceil((request.t() - 1e-9) * FPS);
            check(frame < shot.frames, "snapshot beyond end of take");
            var scene = SceneSnapshot.load(out.resolve(request.name() + ".sgscene"));
            if (Boolean.getBoolean("display")) check(scene.liveDisplay != null,"missing captured display");
            if (frame < 0) continue;
            String[] row = rows.get(frame + 1).split(",");
            double gain = Double.parseDouble(row[header.indexOf("exposure")]);
            check(gain > 0 && Math.abs(scene.exposure/gain - 1) <= 5.1e-6, "mismatched exposure " + request.name());
            if (shot.keys.isEmpty()) continue;
            double yaw = Math.toRadians(Double.parseDouble(row[header.indexOf("cam_yaw")]));
            double pitch = Math.toRadians(Double.parseDouble(row[header.indexOf("cam_pitch")]));
            double x = scene.camera[3], y = scene.camera[4], z = scene.camera[5];
            double dot = (z*Math.cos(yaw) - x*Math.sin(yaw))*Math.cos(pitch) - y*Math.sin(pitch);
            double angle = Math.toDegrees(Math.acos(Math.clamp(dot / Math.sqrt(x*x+y*y+z*z),-1,1)));
            double dx = scene.originX + scene.camera[0] - Double.parseDouble(row[header.indexOf("cam_x")]);
            double dy = scene.camera[1] - Double.parseDouble(row[header.indexOf("cam_y")]);
            double dz = scene.originZ + scene.camera[2] - Double.parseDouble(row[header.indexOf("cam_z")]);
            double error = Math.sqrt(dx * dx + dy * dy + dz * dz);
            System.out.printf(Locale.ROOT, "%s frame %d position error %.7g blocks, angle %.7g deg%n",
                    request.name(), frame, error, angle);
            check(angle <= degrees, "mismatched orientation " + request.name());
            check(error <= tolerance, "mismatched snapshot " + request.name());
        }
        System.out.println("PASS " + shot.name + ", " + shot.frames + " frames and " + shot.snapshots.size() + " snapshots");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || FPS < 1 || FPS > 240) throw new IllegalArgumentException("Expected one or more completed .shot files");
        for (String arg : args) verify(Path.of(arg));
    }
}
