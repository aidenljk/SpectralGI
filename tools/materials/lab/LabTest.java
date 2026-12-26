package dev.spectralgi.material;

import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import javax.swing.TransferHandler;

import static dev.spectralgi.material.LabPreview.*;
import static dev.spectralgi.material.LabStyle.*;

/** Test real Swing controls using a memory surface and only a temporary output directory. */
public final class LabTest {
    private final MaterialLab panel;
    private final Path examples, scratch, proofs;

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static <T> T ui(Callable<T> task) throws Exception {
        FutureTask<T> f = new FutureTask<>(task);
        SwingUtilities.invokeAndWait(f);
        return f.get();
    }

    private LabTest(Path examples, Path scratch, Path proofs) throws Exception {
        this.examples = examples;
        this.scratch = scratch;
        this.proofs = proofs;
        panel = ui(() -> {
            install();
            return new MaterialLab(examples, scratch);
        });
    }

    private boolean drop(Path path) {
        var payload = new Transferable() {
            @Override public DataFlavor[] getTransferDataFlavors() {
                return new DataFlavor[]{DataFlavor.javaFileListFlavor};
            }
            @Override public boolean isDataFlavorSupported(DataFlavor flavor) {
                return DataFlavor.javaFileListFlavor.equals(flavor);
            }
            @Override public Object getTransferData(DataFlavor flavor) { return List.of(path.toFile()); }
        };
        var request = new TransferHandler.TransferSupport(panel.view, payload);
        return panel.view.getTransferHandler().importData(request);
    }

    private LabTake change(Runnable edit) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        java.beans.PropertyChangeListener finish = ev -> {
            if (Boolean.TRUE.equals(ev.getNewValue())) done.countDown();
        };
        LabTake before = ui(() -> {
            panel.export.addPropertyChangeListener("enabled", finish);
            var old = panel.result;
            edit.run();
            return old;
        });
        check(done.await(45, TimeUnit.SECONDS), "preview timeout");
        return ui(() -> {
            panel.export.removePropertyChangeListener("enabled", finish);
            check(panel.result != null && panel.result != before, "no new result");
            return panel.result;
        });
    }

    private static void layout(Container component) {
        component.doLayout();
        for (Component c : component.getComponents()) if (c instanceof Container child) layout(child);
    }

    private void shot(String name, int w, int h) throws IOException {
        panel.setSize(w, h);
        for (int i = 0; i < 3; i++) layout(panel);
        var out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = out.createGraphics();
        smooth(g);
        panel.printAll(g);
        g.dispose();
        check(panel.view.getWidth() >= 393 && panel.view.getHeight() >= 427, "picture area");
        check(panel.view.sampleBounds().height >= 238, "sample size");
        if (panel.editor.isVisible()) check(panel.editor.text.getWidth() >= 280, "code width");
        else {
            Point xy = SwingUtilities.convertPoint(panel.controls.material, 0, 0, panel);
            int pixel = out.getRGB(xy.x + 4, xy.y + 4);
            for (var slider : List.of(panel.controls.rough, panel.controls.fill, panel.controls.direction)) {
                Point start = SwingUtilities.convertPoint(slider, 0, 0, panel);
                int white = 0;
                for (int x = 0; x < slider.getWidth(); x++)
                    if (out.getRGB(start.x + x, start.y + slider.getHeight() / 2) == TEXT.getRGB()) white++;
                check(white >= 6 && white <= 12, "thumb on visible track");
            }
            check((pixel & 255) < 120 && (pixel >>> 8 & 255) < 120, "light text on dark field");
        }
        if (proofs != null) {
            Files.createDirectories(proofs);
            try (var target = Files.newOutputStream(proofs.resolve(name + ".png"), java.nio.file.StandardOpenOption.CREATE_NEW)) {
                check(ImageIO.write(out, "png", target), "PNG writer");
            }
        }
    }

    private void click(int event, int x, int y) {
        panel.view.dispatchEvent(new MouseEvent(panel.view, event, 100, 0, x, y, 1, false));
    }

    private void exercise() throws Exception {
        Path film = examples.resolve("temper.sgi");
        var r = new LabTake.Recipe(Setup.defaults(230), LabTake.load(List.of(film)), Quality.DRAFT, 0, .5, .5);
        var take = change(() -> panel.start(r, List.of(film)));
        check(take.edited().bands() == SAMPLES && take.base().bands() == SAMPLES, "full film response");
        check(!Arrays.equals(take.base().linear(), take.edited().linear()), "film on iron");
        check(take.edited().program().unused(r.setup()).isEmpty(), "supported program");
        check(take.edited().program().unused(Setup.defaults(0)).equals("film"), "conditional stage");
        ui(() -> {
            shot("iron", 1112, 802);
            panel.split.doClick();
            shot("compact", 852, 582);
            panel.script.doClick();
            shot("editor", 1300, 844);
            panel.editor.text.setText("spectralgi 1\nroughness = lambda\n");
            panel.editor.apply.doClick();
            check(panel.editor.pending() && panel.result == take, "bad edit must retain the receipt");
            check(panel.editor.text.getCaretPosition() > 12, "compiler location");
            panel.editor.text.setText(r.program().text());
            panel.studio.doClick();
            int seam = panel.view.divider();
            Rectangle box = panel.view.sampleBounds();
            click(MouseEvent.MOUSE_PRESSED, seam, box.y + 19);
            click(MouseEvent.MOUSE_DRAGGED, seam + 54, box.y + 19);
            click(MouseEvent.MOUSE_RELEASED, seam + 54, box.y + 19);
            check(panel.view.divider() == seam + 54, "drag divider");
            return null;
        });
        var picked = change(() -> {
            var rect = panel.view.sampleBounds();
            click(MouseEvent.MOUSE_PRESSED, rect.x + rect.width / 4, rect.y + rect.height / 2);
        });
        check(Math.abs(picked.point().x() - take.edited().size() / 4) <= 2 && picked.edited() == take.edited(), "pick");
        ui(() -> {
            panel.controls.exposure.setValue(16);
            panel.series.setSelectedIndex(1);
            check(panel.result == picked, "display only");
            panel.export.doClick();
            return null;
        });
        Path folder;
        try (var files = Files.list(scratch)) { folder = files.findFirst().orElseThrow(); }
        var replay = LabTake.Recipe.read(folder);
        check(replay.ev() == 16 && replay.quality() == Quality.DRAFT && replay.program().text().equals(r.program().text()), "saved pack");
        var again = LabTake.expose(replay.setup(), replay.program(), replay.quality(), null, replay.u(), replay.v());
        check(Arrays.equals(picked.edited().linear(), again.edited().linear()) &&
                Arrays.equals(picked.point().samples(), again.point().samples()), "exact replay");
        var next = again.save(scratch, 16);
        check(!folder.equals(next), "fresh destination");
        for (String file : List.of("original.png", "edited.png", "probe.csv", "key.csv", "graphics.sgi", "material.properties"))
            check(Files.mismatch(folder.resolve(file), next.resolve(file)) == -1, "comparison " + file);
        check(Files.readAllLines(next.resolve("probe.csv")).size() == SAMPLES + 1, "CSV rows");
        var lampRows = Files.readAllLines(next.resolve("key.csv"));
        check(lampRows.size() == SAMPLES + 1 && lampRows.get(0).equals("nm,power"), "light CSV");
        for (int i = 0; i < SAMPLES; i++)
            check(lampRows.get(1 + i).equals((FIRST + i) + "," + picked.point().channel(0, i)), "light round trip");
        try {
            LabTake.writePack(folder.resolve("graphics.sgi"), Program.compile(LabTake.EMPTY));
            throw new AssertionError("overwrite");
        } catch (FileAlreadyExistsException expected) { /* keep the comparison */ }
        Files.writeString(next.resolve("graphics.sgi"), LabTake.EMPTY);
        try {
            LabTake.Recipe.read(next);
            throw new AssertionError("replayed stale program");
        } catch (IOException expected) { /* mismatch */ }
        var restored = change(() -> {
            panel.controls.exposure.setValue(-21);
            panel.controls.water.setValue(73);
            panel.controls.material.setSelectedIndex(8);
            check(drop(folder), "drop a saved comparison");
        });
        check(restored.edited().setup().equals(picked.edited().setup()) &&
                Arrays.equals(restored.point().samples(), picked.point().samples()) &&
                ui(() -> panel.controls.exposure.getValue()) == 16, "restore complete setup");
        ui(() -> {
            check(!drop(next), "reject a stale program");
            check(!panel.editor.open(List.of(folder, examples.resolve("brushed.sgi")), false), "reject mixed inputs");
            check(!panel.editor.open(List.of(folder), true), "do not append a comparison");
            check(panel.result == restored && !panel.editor.dirty() && !panel.editor.pending(), "retain good preview");
            return null;
        });
        var marker = change(() -> {
            panel.controls.direction.setValue(31);
            check(panel.editor.open(List.of(folder.resolve("material.properties")), false), "open the marker file");
        });
        check(marker.edited().setup().equals(picked.edited().setup()), "restore light direction");
        var reopened = change(() -> {
            panel.controls.exposure.setValue(0);
            panel.editor.reload();
        });
        check(Arrays.equals(reopened.point().samples(), picked.point().samples()) &&
                ui(() -> panel.controls.exposure.getValue()) == 16, "reload the comparison");
        var combined = change(() -> panel.editor.open(List.of(examples.resolve("brushed.sgi")), true));
        check(combined.edited().program().code().usage().size() == 4 && ui(panel.editor::dirty), "pack composition");
        var brick = change(() -> {
            panel.controls.quality.setSelectedItem(Quality.FULL);
            panel.controls.material.setSelectedIndex(8);
            panel.controls.grain.setValue(78);
            panel.controls.pile.setValue(25);
            panel.controls.water.setValue(60);
            panel.controls.direction.setValue(26);
            panel.controls.shape.setSelectedIndex(1);
            panel.controls.quality.setSelectedItem(Quality.DRAFT);
            panel.editor.text.setText("spectralgi 1\nilluminant = blackbody(3000)\n");
            panel.editor.apply.doClick();
        });
        var s = brick.edited().setup();
        check(s.id() == 8 && s.plane() && s.grain() == 0 && s.pile() == 25 && s.water() == 60 &&
                s.azimuth() == 26 && brick.edited().size() == Quality.DRAFT.size, "latest setup");
        check(!Arrays.equals(brick.point().samples(), brick.reference().samples()), "source change");
        ui(() -> {
            panel.series.setSelectedIndex(0);
            shot("lighting", 1060, 770);
            return null;
        });
        System.out.println("PASS material lab " + (CHINESE ? "zh" : "en") +
                " UI, measurement, bad edit, composition, stale requests, drop/open/reload, 6 replay files");
    }

    public static void main(String[] args) throws Exception {
        System.load(Path.of(args[0]).toAbsolutePath().toString());
        var test = new LabTest(Path.of(args[1]), Files.createDirectory(Path.of(args[2])),
                args.length > 3 ? Path.of(args[3]) : null);
        try { test.exercise(); }
        finally { ui(() -> { test.panel.close(); return null; }); }
    }
}
