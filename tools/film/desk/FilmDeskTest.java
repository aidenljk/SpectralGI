package dev.spectralgi.desk;

import dev.spectralgi.FilmImage;
import java.awt.Component;
import java.awt.Container;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import static java.awt.event.MouseEvent.*;

/** Offscreen test, using a full local SpectralGI film. Output goes only
 * to a fresh temporary directory. A second argument keeps the UI proofs. */
public final class FilmDeskTest {
    private FilmDeskTest() {}
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static <T> T ui(Callable<T> call) throws Exception {
        var next = new FutureTask<>(call);
        SwingUtilities.invokeAndWait(next);
        return next.get();
    }
    private static void action(Runnable r) throws Exception { ui(() -> { r.run(); return null; }); }
    private static void layout(Component c) {
        if (c instanceof Container pane) {
            pane.doLayout();
            for (var child : pane.getComponents()) layout(child);
        }
    }
    private static void still(FilmDesk desk, Path at, int w, int h) throws Exception {
        var screen = ui(() -> {
            desk.setSize(w,h);
            layout(desk);
            check(desk.canvas.getWidth() > 500 && desk.canvas.getHeight() > 350, "workspace too small");
            var reset = desk.controls.reset;
            var bounds = SwingUtilities.convertRectangle(reset.getParent(),reset.getBounds(),desk.controls);
            check(bounds.y+bounds.height <= desk.controls.getHeight(), "inspector overflow " + bounds);
            var image = new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
            var graphics = image.createGraphics();
            try { desk.printAll(graphics); } finally { graphics.dispose(); }
            return image;
        });
        if (at != null) try (var out = Files.newOutputStream(at, java.nio.file.StandardOpenOption.CREATE_NEW)) {
            check(ImageIO.write(screen,"png",out),"UI proof");
        }
    }
    private static FilmTake.Proof finish(FilmDesk desk) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (!ui(desk.session::idle)) {
            if (System.nanoTime() > end) throw new AssertionError("UI job stalled");
            Thread.sleep(25);
        }
        return ui(desk.session::current);
    }

    private static void stats() {
        float[] a = {1,2,3, 2,3,4, -4,0,0, 13,22,33};
        var image = new FilmImage(2,2,3,a);
        var s = FrameStats.of(image);
        check(s.negative() == 1 && Arrays.stream(s.bins()).sum() == 4, "signed histogram");
        check(s.bins()[0] == 1 && s.peak()>20, "histogram bounds");
        check(FrameStats.sample(image,0,0,0).red() == -4, "top row");
        check(FrameStats.sample(image,1,1,0).blue() == 4, "bottom row");
        var average = FrameStats.sample(image,0,0,1);
        check(average.count() == 4 && average.red() == 3 && average.green() == 6.75, "clipped region");
        var proof = new BufferedImage(3,1,BufferedImage.TYPE_INT_RGB);
        proof.setRGB(0,0,0x00ff00);
        proof.setRGB(1,0,0xfefefe);
        var limits = FrameStats.inspect(null,proof,true);
        check(limits.black()==1 && limits.saturated()==1 && limits.match()==null,"display counts");
        check(limits.limits().getRGB(0,0)==0xf4ff477a && limits.limits().getRGB(1,0)==0
                && limits.limits().getRGB(2,0)==0xf44198ff,"display mask");
        a[5] = Float.NaN;
        try { FrameStats.of(image); throw new AssertionError("NaN accepted"); }
        catch (IllegalArgumentException expected) { }
    }

    private static void work() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var value = new AtomicInteger();
        try (var jobs = new DeskJobs()) {
            action(() -> jobs.submit(() -> {
                started.countDown();
                if (!release.await(4,TimeUnit.SECONDS)) throw new IOException("timeout");
                return 1;
            },value::addAndGet,e -> value.set(-1000)));
            check(started.await(5,TimeUnit.SECONDS),"worker");
            action(() -> {
                jobs.submit(() -> { value.addAndGet(100); return 2; },value::addAndGet,e -> value.set(-2));
                jobs.submit(() -> 3, n -> { value.addAndGet(n); done.countDown(); },e -> value.set(-3));
            });
            release.countDown();
            check(done.await(5,TimeUnit.SECONDS) && value.get() == 3,"stale result");
        }
    }

    private static void gesture(FilmDesk desk) throws Exception {
        action(() -> {
            var c = desk.canvas;
            desk.actual.doClick(0);
            check(!c.fitted() && c.nativeScale() == 1, "native zoom");
            int x = c.getWidth()/2, y = c.getHeight()/2;
            c.dispatchEvent(new MouseWheelEvent(c,MouseEvent.MOUSE_WHEEL,12,0,x,y,0,false,
                    MouseWheelEvent.WHEEL_UNIT_SCROLL,1,-3));
            check(c.nativeScale() > 1.9, "wheel zoom");
            Rectangle before = c.boundsOnScreen();
            mouse(c,MOUSE_PRESSED,x,y);
            mouse(c,MOUSE_DRAGGED,x-36,y+7);
            mouse(c,MOUSE_RELEASED,x-36,y+7);
            if (before.width > c.getWidth()) check(c.boundsOnScreen().x < before.x, "pan");
            desk.fit.doClick(0);
            desk.radius.doClick(0);
            check(c.fitted() && desk.radius.getText().startsWith("3"), "fit and probe");
            desk.reference.doClick(0);
            check(c.mode() == FilmCanvas.Mode.REFERENCE, "PNG view");
            desk.split.doClick(0);
            check(c.mode() == FilmCanvas.Mode.SPLIT, "split view");
            mouse(c,MOUSE_PRESSED,x,y);
            mouse(c,MOUSE_DRAGGED,x-64,y);
            mouse(c,MOUSE_RELEASED,x-64,y);
        });
    }
    private static void mouse(FilmCanvas canvas, int what, int x, int y) {
        canvas.dispatchEvent(new MouseEvent(canvas,what,1L,BUTTON1_DOWN_MASK,x,y,1,false,BUTTON1));
    }

    private static void corrupt(Path folder, Path source) throws Exception {
        var take = folder.resolve("incomplete");
        Files.createDirectory(take);
        Files.copy(source.resolve("beauty.exr"),take.resolve("beauty.exr"));
        String film = "resolution=1x1\nexposure=2\n";
        String bytes = "bytes.beauty.exr="+Files.size(take.resolve("beauty.exr"))+"\nbytes.composite.exr=127\n";
        var file = take.resolve("render.txt");
        for (String row : List.of(film+bytes, film+"exposure=3\n", film+"bytes.beauty.exr=2\n",
                "resolution=1x1\nexposure=NaN\n", "resolution=1x1\nexposure=-4\n")) {
            Files.writeString(file,row);
            try { FilmTake.open(take); throw new AssertionError("invalid receipt accepted"); }
            catch (IOException expected) { }
        }
        Files.writeString(file,film);
        var f = FilmTake.open(take);
        try { f.read(FilmTake.Layer.RAW); throw new AssertionError("invalid dimensions accepted"); }
        catch (IOException expected) { }
    }

    private static void session(FilmDesk desk, Path source, Path folder, Path proofs) throws Exception {
        String lang = DeskStyle.ZH ? "zh" : "en";
        still(desk,proofs == null ? null : proofs.resolve(lang+"-empty.png"),1024,680);
        action(() -> desk.session.open(source));
        var first = finish(desk);
        check(first != null,ui(desk.status::getText));
        check(first.match() != null && first.match().changed() == 0,"original PNG mismatch");
        System.out.printf(Locale.ROOT,"PASS original %d x %d, %,d identical pixels (%s)%n",
                first.display().getWidth(),first.display().getHeight(),first.match().pixels(),first.settings().layer());
        still(desk,proofs == null ? null : proofs.resolve(lang+"-open.png"),1360,800);
        var copy = folder.resolve("proof.png");
        action(() -> {
            for (int i=-16; i<=12; ++i) desk.controls.exposure.setValue(i);
            check(!desk.save.isEnabled() && !desk.session.save(copy),"premature save");
        });
        var bright = finish(desk);
        check(bright.settings().steps() == 12 && bright.exposure() == 2*first.exposure(), "last grade");
        check(bright.match().changed() > bright.match().pixels()/20 && bright.plane() == first.plane(),"exposure");
        gesture(desk);
        still(desk,proofs == null ? null : proofs.resolve(lang+"-split.png"),1280,770);
        still(desk,proofs == null ? null : proofs.resolve(lang+"-compact.png"),980,668);
        action(() -> desk.limits.doClick(0));
        check(ui(desk.canvas::limits),"display codes");
        still(desk,proofs == null ? null : proofs.resolve(lang+"-limits.png"),1200,760);
        action(() -> check(desk.session.save(copy),"save"));
        finish(desk);
        check(FrameStats.compare(bright.display(), ImageIO.read(copy.toFile())).changed() == 0, "export changed pixels");
        var data = Files.readAllBytes(copy);
        check(new String(data,StandardCharsets.ISO_8859_1).contains("ev_twelfths=12"),"PNG recipe");
        action(() -> {
            desk.controls.reset.doClick(0);
            desk.limits.doClick(0);
            desk.custom.doClick(0);
        });
        check(finish(desk).match().changed() == 0,"reset");
        action(() -> check(desk.session.save(copy),"request second save"));
        finish(desk);
        check(ui(() -> desk.status.getForeground().equals(DeskStyle.ERROR)) &&
                Arrays.equals(data,Files.readAllBytes(copy)), "no overwrite");
        action(() -> desk.controls.legacy.doClick(0));
        check(!finish(desk).settings().perceptual(), "legacy");
        action(() -> desk.controls.look.doClick(0));
        check(finish(desk).settings().look() != first.settings().look(), "look");
        for (var layer : first.plane().take().layers()) {
            action(() -> desk.controls.layers.get(layer).doClick(0));
            check(finish(desk).plane().layer() == layer, "layer");
        }
        action(() -> desk.controls.reset.doClick(0));
        check(finish(desk).match().changed()==0,"reset after layer");
        var pack = folder.resolve("test.sgi");
        Files.writeString(pack,"spectralgi 1\npost = value * vec3(0.32, 1.1, 0.68)\n");
        action(() -> desk.session.attach(pack,false));
        var graded = finish(desk);
        check(graded.settings().post() != null && graded.match().changed() > 0,"post stage "+ui(desk.status::getText));
        still(desk,proofs == null ? null : proofs.resolve(lang+"-post.png"),1140,720);
        for (String text : List.of("spectralgi 1\npost = unknown(\n","spectralgi 1\nsky = value\n")) {
            Files.writeString(pack,text);
            action(desk::reload);
            check(finish(desk) == graded && ui(() -> desk.status.getForeground().equals(DeskStyle.ERROR)),"bad stage");
        }
        action(() -> desk.controls.clearPost.doClick(0));
        check(finish(desk).settings().post() == null,"bypass");
        action(() -> desk.controls.recorded.doClick(0));
        var restored = finish(desk);
        check(restored.match().changed() == 0,"recorded post");
        action(() -> desk.session.open(folder.resolve("missing.exr")));
        check(finish(desk) == restored && ui(desk.save::isEnabled),"failed open");
        check(FilmDesk.completed(source.getParent()).contains(source), "library");
        System.out.println("PASS development, display modes, layer switching, post and malformed reload, "
                + "gestures, export, provenance and overwrite guard");
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2) throw new IllegalArgumentException("FilmDeskTest TAKE [UI_PROOF_DIR]");
        stats();
        work();
        Path input = Path.of(args[0]).toAbsolutePath().normalize();
        var folder = Files.createTempDirectory("sgi-desk-test-");
        var proofs = args.length == 1 ? null : Files.createDirectories(Path.of(args[1]));
        FilmDesk desk = ui(() -> new FilmDesk(List.of(input.getParent()),folder));
        try {
            corrupt(folder,input);
            session(desk,input,folder,proofs);
        } finally {
            action(desk::close);
            try (var files = Files.walk(folder)) {
                for (var item : files.sorted(java.util.Comparator.reverseOrder()).toList())
                    if (item.startsWith(folder)) Files.delete(item);
            }
        }
        System.out.println("PASS CPU film desk");
    }
}
